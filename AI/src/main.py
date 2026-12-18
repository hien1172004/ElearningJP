import asyncio
import base64
import concurrent.futures
import hashlib
import logging
import os
import re
import json
import threading
import time
import uuid
from typing import Optional, Any, List, Dict, Union, Callable
from fastapi import FastAPI, File, UploadFile, Query, HTTPException, Body, Response, Depends
from fastapi.middleware.cors import CORSMiddleware
from pydantic import BaseModel

try:
    from dotenv import load_dotenv
    # Tìm file .env ở thư mục AI hoặc thư mục gốc
    load_dotenv(os.path.join(os.path.dirname(__file__), "..", ".env"))
    load_dotenv()  # load default .env nếu có
except ImportError:
    pass

try:
    from .schemas import (
        PredictionResponse,
        HealthResponse,
        Base64ImageRequest,
        StrokeAssessmentRequest,
        StrokeAssessmentResponse,
        KanjiCharacterDetailResponse,
        KanjiListResponse,
        ImageOcrResponse,
    )
    from .kanji_service import KanjiRecognitionService
    from .kanjivg_service import KanjiVGService
    from .stroke_evaluator import StrokeEvaluator
    from .ocr_service import JapaneseOcrService, MAX_OCR_IMAGE_BYTES
    from .auth import require_staff, require_user
except ImportError:
    try:
        from src.schemas import (
            PredictionResponse,
            HealthResponse,
            Base64ImageRequest,
            StrokeAssessmentRequest,
            StrokeAssessmentResponse,
            KanjiCharacterDetailResponse,
            KanjiListResponse,
            ImageOcrResponse,
        )
        from src.kanji_service import KanjiRecognitionService
        from src.kanjivg_service import KanjiVGService
        from src.stroke_evaluator import StrokeEvaluator
        from src.ocr_service import JapaneseOcrService, MAX_OCR_IMAGE_BYTES
        from src.auth import require_staff, require_user
    except ImportError:
        from schemas import (
            PredictionResponse,
            HealthResponse,
            Base64ImageRequest,
            StrokeAssessmentRequest,
            StrokeAssessmentResponse,
            KanjiCharacterDetailResponse,
            KanjiListResponse,
            ImageOcrResponse,
        )
        from kanji_service import KanjiRecognitionService
        from kanjivg_service import KanjiVGService
        from stroke_evaluator import StrokeEvaluator
        from ocr_service import JapaneseOcrService, MAX_OCR_IMAGE_BYTES
        from auth import require_staff, require_user

logger = logging.getLogger("kanji_ai")


class _QuietPollingAccessFilter(logging.Filter):
    """Ẩn access log 200 OK lặp lại của GET /health và GET /extract-section/jobs/* để docker logs gọn sạch."""

    def filter(self, record: logging.LogRecord) -> bool:
        args = record.args
        if isinstance(args, tuple) and len(args) >= 5:
            method, path, status = args[1], args[2], args[4]
            if method == "GET" and status == 200 and isinstance(path, str):
                if path == "/health" or path.startswith("/api/v1/ai/extract-section/jobs/"):
                    return False
            return True
        try:
            msg = record.getMessage()
        except Exception:
            return True
        is_ok_200 = msg.endswith('" 200') or '" 200 ' in msg
        if is_ok_200 and (
            '"GET /health ' in msg
            or '"GET /api/v1/ai/extract-section/jobs/' in msg
        ):
            return False
        return True


def _install_quiet_access_log_filter() -> None:
    access_logger = logging.getLogger("uvicorn.access")
    if not any(isinstance(f, _QuietPollingAccessFilter) for f in access_logger.filters):
        access_logger.addFilter(_QuietPollingAccessFilter())


_install_quiet_access_log_filter()

app = FastAPI(
    title="ElearningJP AI - Kanji Handwriting Recognition & Stroke Assessment API",
    description="Dịch vụ AI nhận dạng chữ viết tay tiếng Nhật (Kanji/Kana) và chấm điểm thứ tự nét vẽ KanjiVG",
    version="1.1.0"
)

# 1. CẤU HÌNH CORS CHO PHÉP FRONTEND REACT GỌI API
app.add_middleware(
    CORSMiddleware,
    # Domain FE được gọi AI, phân tách bằng dấu phẩy; deploy thì đặt domain thật (không dùng "*")
    allow_origins=[o.strip() for o in os.environ.get(
        "AI_CORS_ORIGINS", "http://localhost:5173,http://127.0.0.1:5173").split(",") if o.strip()],
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)

# 2. MOUNT TĨNH PHỤC VỤ HÌNH ẢNH TRÍCH XUẤT TỪ PDF ĐỀ THI
from fastapi.staticfiles import StaticFiles
from pathlib import Path

EXTRACTED_IMAGES_DIR = Path(__file__).resolve().parent.parent / "extracted_images"
os.makedirs(EXTRACTED_IMAGES_DIR, exist_ok=True)
app.mount("/static/extracted_images", StaticFiles(directory=str(EXTRACTED_IMAGES_DIR)), name="extracted_images")

EXTRACTED_AUDIO_DIR = Path(__file__).resolve().parent.parent / "extracted_audio"
os.makedirs(EXTRACTED_AUDIO_DIR, exist_ok=True)
app.mount("/static/extracted_audio", StaticFiles(directory=str(EXTRACTED_AUDIO_DIR)), name="extracted_audio")

LISTENING_CACHE_DIR = Path(__file__).resolve().parent.parent / "cache" / "exam_extractions"
os.makedirs(LISTENING_CACHE_DIR, exist_ok=True)

# Store theo dõi các job trích xuất đề thi chạy nền (chống timeout 100s của proxy/Cloudflare)
# Dùng ThreadPoolExecutor giới hạn max_workers=2 để vừa không chặn event loop (static/health luôn mượt),
# vừa tránh tràn RAM nếu nhiều request Faster-Whisper gửi đồng thời.
_EXTRACT_JOBS: Dict[str, Dict[str, Any]] = {}
_EXTRACT_JOBS_LOCK = threading.Lock()
_EXTRACT_JOB_EXECUTOR = concurrent.futures.ThreadPoolExecutor(max_workers=2, thread_name_prefix="jlpt-extract")
_EXTRACT_JOB_TTL_SECONDS = 3600.0
_EXTRACT_JOB_MAX_ENTRIES = 50


def _cleanup_extract_jobs_locked(now: float) -> None:
    expired = [
        jid for jid, info in _EXTRACT_JOBS.items()
        if info.get("status") in {"completed", "failed"}
        and (now - float(info.get("updated_at", now))) > _EXTRACT_JOB_TTL_SECONDS
    ]
    for jid in expired:
        _EXTRACT_JOBS.pop(jid, None)
    if len(_EXTRACT_JOBS) > _EXTRACT_JOB_MAX_ENTRIES:
        finished = sorted(
            (
                (float(info.get("updated_at", 0.0)), jid)
                for jid, info in _EXTRACT_JOBS.items()
                if info.get("status") in {"completed", "failed"}
            )
        )
        for _, jid in finished[: max(0, len(_EXTRACT_JOBS) - _EXTRACT_JOB_MAX_ENTRIES)]:
            _EXTRACT_JOBS.pop(jid, None)


def _compute_listening_cache_key(
    jlpt_level: str,
    audio_bytes: Optional[bytes],
    pdf_inputs: list[tuple[str, bytes]],
    answer_bytes: bytes,
) -> str:
    h = hashlib.sha256()
    h.update(b"listening_cache_v1|")
    h.update((jlpt_level or "").upper().encode("utf-8"))
    h.update(b"|audio:")
    if audio_bytes:
        h.update(hashlib.sha256(audio_bytes).hexdigest().encode("ascii"))
    h.update(b"|pdfs:")
    for fname, pbytes in pdf_inputs:
        h.update((fname or "").encode("utf-8"))
        h.update(b":")
        h.update(hashlib.sha256(pbytes).hexdigest().encode("ascii"))
        h.update(b";")
    h.update(b"|ans:")
    if answer_bytes:
        h.update(hashlib.sha256(answer_bytes).hexdigest().encode("ascii"))
    return h.hexdigest()[:32]


def _cached_listening_assets_valid(payload: dict) -> bool:
    """Đảm bảo mọi file audio/ảnh tham chiếu trong cache vẫn tồn tại trên đĩa và khớp base URL hiện tại."""
    cur_audio_base = audio_base_url().rstrip("/") + "/"
    cur_img_base = image_base_url().rstrip("/") + "/"

    def _check_url(url: Optional[str], expected_base: str, base_dir: Path) -> bool:
        if not url:
            return True
        if not isinstance(url, str):
            return False
        if not url.startswith(expected_base):
            return False
        rel_name = url[len(expected_base):]
        if not rel_name or "/" in rel_name or "\\" in rel_name or ".." in rel_name:
            return False
        return (base_dir / rel_name).is_file()

    if not _check_url(payload.get("audio_url"), cur_audio_base, EXTRACTED_AUDIO_DIR):
        return False
    questions = payload.get("questions")
    if not isinstance(questions, list) or not questions:
        return False
    for q in questions:
        if not isinstance(q, dict):
            return False
        if not _check_url(q.get("audio_url"), cur_audio_base, EXTRACTED_AUDIO_DIR):
            return False
        if not _check_url(q.get("image_url"), cur_img_base, EXTRACTED_IMAGES_DIR):
            return False
        for opt in q.get("options") or []:
            if isinstance(opt, dict) and not _check_url(opt.get("option_image_url"), cur_img_base, EXTRACTED_IMAGES_DIR):
                return False
    return True


def _load_listening_cache(cache_key: str) -> Optional[dict]:
    cache_path = LISTENING_CACHE_DIR / f"listening_{cache_key}.json"
    if not cache_path.is_file():
        return None
    try:
        data = json.loads(cache_path.read_text(encoding="utf-8"))
        if isinstance(data, dict) and _cached_listening_assets_valid(data):
            return data
    except Exception as e:
        logger.warning(f"Không đọc được cache listening {cache_path.name}: {e}")
    return None


def _save_listening_cache(cache_key: str, payload: dict) -> None:
    if not payload.get("questions"):
        return
    cache_path = LISTENING_CACHE_DIR / f"listening_{cache_key}.json"
    tmp_path = LISTENING_CACHE_DIR / f"listening_{cache_key}.{uuid.uuid4().hex[:6]}.tmp"
    try:
        tmp_path.write_text(json.dumps(payload, ensure_ascii=False), encoding="utf-8")
        os.replace(tmp_path, cache_path)
        logger.info(f"💾 [LISTENING-CACHE] Đã lưu cache trích xuất đề nghe: {cache_path.name}")
    except Exception as e:
        logger.warning(f"Không thể lưu cache listening: {e}")
        try:
            if tmp_path.exists():
                tmp_path.unlink()
        except Exception:
            pass


@app.on_event("startup")
async def startup_event():
    """Khởi động và nạp trước mô hình AI & cơ sở dữ liệu KanjiVG vào bộ nhớ RAM."""
    _install_quiet_access_log_filter()
    logger.info("Đang khởi động dịch vụ AI...")
    try:
        KanjiRecognitionService.get_instance()
        KanjiVGService.get_instance()
        get_kakasi()
        logger.info("✅ Dịch vụ AI, KanjiVG & PyKakasi sẵn sàng phục vụ!")
    except Exception as e:
        logger.error(f"❌ Không thể nạp mô hình hoặc dữ liệu KanjiVG: {e}", exc_info=True)


# ==============================================================================
# HEALTH CHECK
# ==============================================================================

@app.get("/health", response_model=HealthResponse, tags=["Health"])
@app.get("/api/v1/health", response_model=HealthResponse, tags=["Health"])
async def health_check():
    """Kiểm tra tình trạng hoạt động của dịch vụ AI và số lượng lớp nhận diện."""
    service = KanjiRecognitionService.get_instance()
    return HealthResponse(
        status="ok",
        service="ElearningJP AI Kanji Recognition",
        classes_count=len(service.labels)
    )


# ==============================================================================
# FURIGANA AUTO-SUGGESTION (PYKAKASI LOCAL ALGORITHM - 0% GEMINI, 0 TOKEN)
# ==============================================================================

_kakasi_instance = None

def get_kakasi():
    global _kakasi_instance
    if _kakasi_instance is None:
        import pykakasi
        _kakasi_instance = pykakasi.kakasi()
    return _kakasi_instance


@app.get("/api/v1/furigana/suggest", tags=["Furigana"])
def suggest_furigana(text: str = Query(..., min_length=1, description="Từ Hán tự cần tra cách đọc")):
    """Tự động phân tích từ Hán tự và trả về cách đọc Hiragana tương ứng bằng thuật toán Kakasi offline (chạy < 5ms)."""
    try:
        k = get_kakasi()
        result = k.convert(text)
        reading = "".join([item["hira"] for item in result])
        return {"text": text, "reading": reading, "success": True}
    except Exception as e:
        logger.warning(f"Lỗi gợi ý Furigana cho '{text}': {e}")
        return {"text": text, "reading": "", "success": False}


# ==============================================================================
# NEURAL TEXT-TO-SPEECH (MICROSOFT EDGE TTS - HIGH FIDELITY JAPANESE AI VOICE)
# ==============================================================================

TTS_CACHE_DIR = Path(__file__).resolve().parent.parent / "extracted_audio" / "tts_cache"
os.makedirs(TTS_CACHE_DIR, exist_ok=True)

VOICE_MAP = {
    "female": "ja-JP-NanamiNeural",
    "nanami": "ja-JP-NanamiNeural",
    "male": "ja-JP-KeitaNeural",
    "keita": "ja-JP-KeitaNeural",
    "ja": "ja-JP-NanamiNeural",
    "ja-jp": "ja-JP-NanamiNeural",
}

@app.api_route("/api/v1/tts/synthesize", methods=["GET", "POST", "HEAD"], tags=["Text-to-Speech"])
@app.api_route("/api/v1/tts/stream", methods=["GET", "HEAD"], tags=["Text-to-Speech"])
async def synthesize_speech(
    text: str = Query(..., min_length=1, description="Văn bản tiếng Nhật cần phát âm"),
    voice: Optional[str] = Query("ja-JP-NanamiNeural", description="Giọng đọc: ja-JP-NanamiNeural (Nữ), ja-JP-KeitaNeural (Nam)"),
    rate: Optional[str] = Query("+0%", description="Tốc độ nói (+0%, -10%, +10%)"),
    pitch: Optional[str] = Query("+0Hz", description="Cao độ giọng (+0Hz, +5Hz)")
):
    """
    Tạo giọng đọc AI tiếng Nhật cực chuẩn (Microsoft Neural Voice - 0% robot, có hơi thở và ngữ điệu tự nhiên).
    Kết quả trả về trực tiếp audio/mpeg (MP3) với cơ chế cache đĩa cực nhanh.
    """
    clean_text = text.strip()
    if not clean_text:
        raise HTTPException(status_code=400, detail="Văn bản không được để trống")

    voice_key = voice.lower() if voice else "ja-jp-nanamineural"
    chosen_voice = VOICE_MAP.get(voice_key, voice or "ja-JP-NanamiNeural")
    if not chosen_voice.startswith("ja-JP-"):
        chosen_voice = "ja-JP-NanamiNeural"

    safe_rate = rate.strip() if rate else "+0%"
    safe_pitch = pitch.strip() if pitch else "+0Hz"

    cache_key = hashlib.md5(f"{chosen_voice}:{safe_rate}:{safe_pitch}:{clean_text}".encode("utf-8")).hexdigest()
    cache_file = TTS_CACHE_DIR / f"{cache_key}.mp3"

    if cache_file.exists():
        try:
            with open(cache_file, "rb") as f:
                audio_bytes = f.read()
            if audio_bytes:
                return Response(
                    content=audio_bytes,
                    media_type="audio/mpeg",
                    headers={"Cache-Control": "public, max-age=604800, immutable", "X-Audio-Cache": "HIT"}
                )
        except Exception as e:
            logger.warning(f"Lỗi đọc file cache TTS {cache_file}: {e}")

    try:
        import edge_tts
        communicate = edge_tts.Communicate(text=clean_text, voice=chosen_voice, rate=safe_rate, pitch=safe_pitch)
        chunks = []
        async for chunk in communicate.stream():
            if chunk["type"] == "audio":
                chunks.append(chunk["data"])
        
        audio_bytes = b"".join(chunks)
        if not audio_bytes:
            raise HTTPException(status_code=500, detail="Không thể tạo âm thanh từ Edge TTS")

        try:
            with open(cache_file, "wb") as f:
                f.write(audio_bytes)
        except Exception as e:
            logger.warning(f"Lỗi ghi cache TTS {cache_file}: {e}")

        return Response(
            content=audio_bytes,
            media_type="audio/mpeg",
            headers={"Cache-Control": "public, max-age=604800, immutable", "X-Audio-Cache": "MISS"}
        )
    except Exception as e:
        logger.error(f"Lỗi tổng hợp giọng nói Edge TTS cho text '{clean_text}': {e}", exc_info=True)
        raise HTTPException(status_code=500, detail=f"Lỗi tạo âm thanh: {str(e)}")



# ==============================================================================
# KANJI RECOGNITION (CNN)
# ==============================================================================

@app.post("/api/v1/predict", response_model=PredictionResponse, tags=["Recognition"])
@app.post("/api/v1/imgreg", response_model=PredictionResponse, tags=["Recognition"])
async def predict_image_file(
    file: UploadFile = File(..., description="File ảnh nét vẽ PNG hoặc JPEG từ Canvas"),
    top_k: int = Query(10, ge=1, le=50, description="Số lượng chữ gợi ý hàng đầu cần trả về")
):
    """
    Nhận diện chữ Kanji từ file ảnh gửi lên dạng FormData (multipart/form-data)
    """
    if file.content_type not in ["image/png", "image/jpeg", "image/webp", "application/octet-stream"]:
        raise HTTPException(status_code=400, detail="Định dạng file không hợp lệ. Vui lòng gửi ảnh PNG hoặc JPEG.")

    contents = await file.read()
    if not contents:
        raise HTTPException(status_code=400, detail="File ảnh rỗng.")

    service = KanjiRecognitionService.get_instance()
    return service.predict(contents, top_k=top_k)


@app.post("/api/v1/predict-base64", response_model=PredictionResponse, tags=["Recognition"])
async def predict_base64_image(
    request: Base64ImageRequest = Body(..., description="Dữ liệu base64 trực tiếp từ canvas.toDataURL()")
):
    """
    Nhận diện chữ Kanji trực tiếp từ chuỗi Base64 DataURL (canvas.toDataURL)
    """
    try:
        data_str = request.image
        if "," in data_str:
            # Tách bỏ header "data:image/png;base64,"
            data_str = data_str.split(",", 1)[1]

        image_bytes = base64.b64decode(data_str)
        service = KanjiRecognitionService.get_instance()
        return service.predict(image_bytes, top_k=request.top_k or 10)
    except Exception as e:
        logger.error(f"Lỗi khi giải mã base64: {e}")
        raise HTTPException(status_code=400, detail=f"Không thể xử lý chuỗi base64: {str(e)}")


@app.post("/api/v1/ocr/image", response_model=ImageOcrResponse, tags=["Recognition"])
async def ocr_japanese_image(file: UploadFile = File(...)):
    """
    Nhận diện chữ tiếng Nhật trong ảnh (chữ in, sách, ảnh chụp màn hình, nhiều từ/câu)
    bằng RapidOCR (ONNX Runtime offline, không dùng Gemini).
    """
    if file.content_type and not file.content_type.startswith("image/"):
        raise HTTPException(status_code=400, detail="Vui lòng tải lên tệp hình ảnh hợp lệ (PNG, JPG, WEBP).")

    contents = await file.read(MAX_OCR_IMAGE_BYTES + 1)
    if not contents:
        raise HTTPException(status_code=400, detail="File ảnh rỗng.")
    if len(contents) > MAX_OCR_IMAGE_BYTES:
        raise HTTPException(status_code=413, detail="Ảnh quá lớn (tối đa 5MB).")

    from fastapi.concurrency import run_in_threadpool

    try:
        service = await run_in_threadpool(JapaneseOcrService.get_instance)
        return await run_in_threadpool(service.recognize_bytes, contents)
    except OverflowError as e:
        raise HTTPException(status_code=413, detail=str(e))
    except ValueError as e:
        raise HTTPException(status_code=400, detail=str(e))
    except Exception as e:
        logger.error(f"Lỗi OCR ảnh tiếng Nhật: {e}", exc_info=True)
        raise HTTPException(status_code=500, detail="Không thể xử lý nhận diện ảnh lúc này.")


# ==============================================================================
# STROKE ORDER & DIRECTION ASSESSMENT (KANJIVG)
# ==============================================================================

@app.post("/api/v1/evaluate-strokes", response_model=StrokeAssessmentResponse, tags=["Stroke Assessment"])
@app.post("/evaluate-strokes", response_model=StrokeAssessmentResponse, tags=["Stroke Assessment"])
async def evaluate_strokes_endpoint(
    request: StrokeAssessmentRequest = Body(..., description="Dữ liệu các nét vẽ của người dùng và nét chuẩn KanjiVG")
):
    """
    Đánh giá thứ tự nét và chiều nét viết Kanji/Kana:
    - So sánh với dữ liệu chuẩn KanjiVG (tự động tra cứu nếu không truyền nét chuẩn).
    - Phát hiện nét vẽ ngược chiều (ví dụ: từ dưới lên thay vì từ trên xuống).
    - Phát hiện nét vẽ sai thứ tự.
    - Đưa ra phản hồi sư phạm chi tiết cho từng nét và chấm điểm tổng thể thang điểm 100.
    """
    try:
        return StrokeEvaluator.evaluate(request)
    except Exception as e:
        logger.error(f"Lỗi khi đánh giá nét vẽ: {e}", exc_info=True)
        raise HTTPException(status_code=500, detail=f"Lỗi trong quá trình đánh giá nét vẽ: {str(e)}")


# ==============================================================================
# KANJIVG DATA API (2,353 Ký tự Kanji & Kana chuẩn)
# ==============================================================================

@app.get("/api/v1/kanji-strokes/{character}", response_model=KanjiCharacterDetailResponse, tags=["Kanji Data"])
async def get_kanji_strokes_endpoint(character: str):
    """
    Truy xuất thông tin nét vẽ chuẩn (KanjiVG) của một ký tự bất kỳ trong 2,353 chữ.
    """
    ch_data = KanjiVGService.get_instance().get_character(character)
    if not ch_data:
        raise HTTPException(status_code=404, detail=f"Chưa có dữ liệu nét chuẩn cho ký tự '{character}'.")
    return ch_data


@app.get("/api/v1/kanji-list", response_model=KanjiListResponse, tags=["Kanji Data"])
async def get_kanji_list_endpoint(
    level: Optional[str] = Query(None, description="Lọc theo cấp độ: N5, N4, N3, N2, N1, KANA"),
    limit: int = Query(250, ge=1, le=2500, description="Giới hạn số lượng ký tự trả về")
):
    """
    Lấy danh sách các ký tự mẫu theo cấp độ JLPT hoặc Kana.
    """
    items = KanjiVGService.get_instance().list_characters(level=level, limit=limit)
    return KanjiListResponse(total=len(items), items=items)


# ==============================================================================
# JLPT MOCK EXAM EXTRACTION (PDF & AUDIO) — Powered by Gemini Vision + Audio
# ==============================================================================

try:
    from .exam.schemas import ExamExtractedResponse
    from .exam.pdf_extractor import PDFExtractor
    from .exam.audio_processor import AudioProcessor
    from .exam.gemini_parser import GeminiExamParser, get_gemini_parser
    from .exam.public_urls import image_base_url, audio_base_url, audio_url
except ImportError:
    try:
        from src.exam.schemas import ExamExtractedResponse
        from src.exam.pdf_extractor import PDFExtractor
        from src.exam.audio_processor import AudioProcessor
        from src.exam.gemini_parser import GeminiExamParser, get_gemini_parser
        from src.exam.public_urls import image_base_url, audio_base_url, audio_url
    except ImportError:
        from exam.schemas import ExamExtractedResponse
        from exam.pdf_extractor import PDFExtractor
        from exam.audio_processor import AudioProcessor
        from exam.gemini_parser import GeminiExamParser, get_gemini_parser
        from exam.public_urls import image_base_url, audio_base_url, audio_url

_audio_processor_instance = None
_AUDIO_PROCESSOR_LOCK = threading.Lock()

def _get_audio_processor():
    global _audio_processor_instance
    if _audio_processor_instance is None:
        with _AUDIO_PROCESSOR_LOCK:
            if _audio_processor_instance is None:
                _audio_processor_instance = AudioProcessor()
    return _audio_processor_instance


def _is_gemini_configured() -> bool:
    """Kiểm tra xem Gemini API key đã được cấu hình chưa."""
    api_key = os.environ.get("GEMINI_API_KEY", "")
    if not api_key:
        return False
    try:
        from google import genai
        return True
    except ImportError:
        return False


@app.post("/api/v1/ai/process-audio", tags=["JLPT Exam Extraction"], dependencies=[Depends(require_staff)])
async def process_audio_endpoint(
    file: UploadFile = File(...),
    jlpt_level: str = Query("N3", description="Cấp độ JLPT"),
):
    """
    API phân tích file audio nghe JLPT:
    - Ưu tiên dùng Gemini Audio API để transcribe + parse mốc giây từng câu
    - Fallback sang WhisperX nếu có
    - Trả về danh sách câu hỏi với audio_start_time, audio_end_time, transcript, options
    """
    import shutil
    import tempfile

    suffix = os.path.splitext(file.filename)[1] if file.filename else ".mp3"
    with tempfile.NamedTemporaryFile(delete=False, suffix=suffix) as tmp:
        shutil.copyfileobj(file.file, tmp)
        tmp_path = tmp.name

    try:
        processor = _get_audio_processor()
        results = processor.process_listening_audio(tmp_path, jlpt_level=jlpt_level)
        return {"success": True, "total_questions": len(results), "data": results}
    except Exception as e:
        logger.error(f"Lỗi xử lý audio: {e}", exc_info=True)
        raise HTTPException(
            status_code=500,
            detail=f"Không thể xử lý file audio: {str(e)}. "
                   f"Hãy thiết lập biến môi trường GEMINI_API_KEY để sử dụng tính năng này."
        )
    finally:
        if os.path.exists(tmp_path):
            os.remove(tmp_path)


@app.post("/api/v1/ai/extract-pdf-images", tags=["JLPT Exam Extraction"], dependencies=[Depends(require_staff)])
async def extract_pdf_images_endpoint(file: UploadFile = File(...)):
    """API bóc tách toàn bộ hình ảnh nhúng (tờ rơi, biển quảng cáo, tranh nghe) từ file PDF đề thi"""
    contents = await file.read()
    images = PDFExtractor.extract_images_from_pdf(contents)
    return {"success": True, "total_images": len(images), "images": images}


async def _read_section_uploads(
    audio_file: Optional[UploadFile],
    pdf_file: Optional[UploadFile],
    pdf_files: Optional[list[UploadFile]],
    answer_file: Optional[UploadFile],
) -> tuple[list[tuple[str, bytes]], Optional[bytes], str, bytes, str]:
    """Đọc toàn bộ UploadFile bytes bất đồng bộ trước khi chuyển vào worker thread."""
    target_pdf_files: list[UploadFile] = []
    seen_filenames = set()
    if pdf_files:
        for f in pdf_files:
            if f and f.filename and f.filename not in seen_filenames:
                target_pdf_files.append(f)
                seen_filenames.add(f.filename)
    if pdf_file and pdf_file.filename and pdf_file.filename not in seen_filenames:
        target_pdf_files.append(pdf_file)
        seen_filenames.add(pdf_file.filename)

    pdf_inputs: list[tuple[str, bytes]] = []
    for p_file in target_pdf_files:
        p_bytes = await p_file.read()
        if p_bytes:
            pdf_inputs.append((p_file.filename or "", p_bytes))

    audio_bytes: Optional[bytes] = None
    audio_filename = ""
    if audio_file:
        audio_bytes = await audio_file.read()
        audio_filename = audio_file.filename or "listening.mp3"
        if not audio_bytes:
            audio_bytes = None

    answer_bytes = b""
    answer_filename = ""
    if answer_file:
        try:
            answer_bytes = await answer_file.read()
            answer_filename = answer_file.filename or ""
        except Exception as e:
            logger.error(f"Lỗi khi đọc bytes file đáp án: {e}")

    return pdf_inputs, audio_bytes, audio_filename, answer_bytes, answer_filename


_SAFE_AUDIO_EXTS = {".mp3", ".wav", ".m4a", ".ogg", ".aac", ".flac", ".webm"}


def _sanitize_audio_filename(raw_name: str) -> str:
    """Chuẩn hóa tên file audio tải lên (loại path traversal, dấu cách, ký tự đặc biệt)."""
    base = Path(raw_name or "listening.mp3").name
    stem, ext = os.path.splitext(base)
    ext_lower = ext.lower() if ext.lower() in _SAFE_AUDIO_EXTS else ".mp3"
    safe_stem = re.sub(r"[^A-Za-z0-9_-]+", "_", stem).strip("_-")[:48] or "listening"
    return f"audio_{uuid.uuid4().hex[:8]}_{safe_stem}{ext_lower}"


def _run_extract_section_sync(
    section_type: str,
    jlpt_level: str,
    pdf_inputs: list[tuple[str, bytes]],
    audio_bytes: Optional[bytes],
    audio_filename: str,
    answer_bytes: bytes,
    answer_filename: str,
    progress_cb: Optional[Callable[[str], None]] = None,
    force_refresh: bool = False,
) -> dict:
    """Chạy pipeline trích xuất đề thi JLPT đồng bộ trong worker thread (không chặn event loop)."""
    def _report(stage: str) -> None:
        if progress_cb:
            try:
                progress_cb(stage)
            except Exception:
                pass

    use_gemini = _is_gemini_configured()

    # ========== PHẦN NGHE (LISTENING) ==========
    if section_type == "LISTENING":
        if not audio_bytes and not pdf_inputs:
            raise HTTPException(
                status_code=400,
                detail="Vui lòng tải lên file Audio (.mp3) hoặc file PDF đề thi (.pdf) cho phần nghe hiểu."
            )

        # Kiểm tra cache kết quả Listening theo hash file (mọi cấp độ N5-N1)
        listening_cache_key: Optional[str] = None
        if audio_bytes:
            listening_cache_key = _compute_listening_cache_key(
                jlpt_level=jlpt_level,
                audio_bytes=audio_bytes,
                pdf_inputs=pdf_inputs,
                answer_bytes=answer_bytes,
            )
            if not force_refresh:
                cached_listening = _load_listening_cache(listening_cache_key)
                if cached_listening is not None:
                    logger.info(
                        f"⚡ [LISTENING-CACHE] Hit cache đề nghe ({jlpt_level}): "
                        f"{len(cached_listening.get('questions', []))} câu hỏi (bỏ qua Whisper & Gemini)"
                    )
                    _report("Đã khôi phục kết quả trích xuất đề nghe từ bộ nhớ đệm.")
                    return cached_listening

        # Theo dõi lỗi bán phần để không lưu vĩnh viễn kết quả khuyết vào cache
        listening_degraded = False

        # 1. Trích xuất từ PDF đề thi nghe (nếu có)
        pdf_questions: list[dict] = []
        listening_pdf_manifest: list[dict] = []
        cached_pdf_bytes: list[bytes] = []
        if pdf_inputs:
            _report("Đang bóc tách tranh ảnh từ PDF đề nghe...")
            try:
                from .exam.crop_jlpt import extract_images_from_pdf
            except ImportError:
                from exam.crop_jlpt import extract_images_from_pdf

            valid_listening_pdfs = pdf_inputs

            if use_gemini and valid_listening_pdfs:
                parser = get_gemini_parser()
                for p_filename, p_bytes in valid_listening_pdfs:
                    det_lvl = parser.detect_jlpt_level(p_bytes, filename=p_filename)
                    if det_lvl:
                        jlpt_level = det_lvl
                        break

            for p_filename, p_bytes in valid_listening_pdfs:
                cached_pdf_bytes.append(p_bytes)

                # 1.1. Tự động crop toàn bộ tranh ảnh (choices 2x2 & tranh minh hoạ single) bằng OpenCV layout
                try:
                    logger.info(f"🖼️ [CROP_JLPT] Đang quét và bóc tách tranh ảnh từ PDF: {p_filename}...")
                    manifest_data = extract_images_from_pdf(
                        pdf_input=p_bytes,
                        output_dir=str(EXTRACTED_IMAGES_DIR),
                        threshold=0,
                        margin=0.005,
                    )
                    if manifest_data:
                        listening_pdf_manifest.extend(manifest_data)
                        logger.info(f"✅ [CROP_JLPT] Đã bóc tách thành công {len(manifest_data)} nhóm ảnh tranh vẽ từ PDF.")
                except Exception as crop_err:
                    listening_degraded = True
                    logger.warning(f"Lỗi khi trích xuất tranh ảnh bằng crop_jlpt: {crop_err}")

                # 1.2. Bóc tách câu hỏi và nội dung đề qua Gemini nếu use_gemini bật
                # LƯU Ý ĐẶC THÙ JLPT: Với đề thi nghe (LISTENING), tờ đề PDF là tập tranh và lựa chọn in (聴解問題用紙).
                # Toàn bộ câu hỏi, lời thoại và mốc thời gian NẰM Ở FILE AUDIO.
                # Do đó: Khi có audio_bytes, KHÔNG cho Gemini parse PDF thành các câu hỏi độc lập (sẽ bị ảo giác ra các câu hỏi giả).
                # Chỉ parse PDF khi người dùng CHỈ TẢI PDF MÀ KHÔNG CÓ AUDIO.
                if use_gemini and not audio_bytes:
                    try:
                        parser = get_gemini_parser()
                        logger.info(f"📄 Trích xuất câu hỏi từ PDF đề thi nghe: {p_filename}...")
                        p_res = parser.parse_pdf_for_section(
                            pdf_bytes=p_bytes,
                            section_type="LISTENING",
                            jlpt_level=jlpt_level,
                            extracted_images_dir=str(EXTRACTED_IMAGES_DIR),
                            filename=p_filename,
                            is_partial_file=(len(valid_listening_pdfs) > 1),
                        )
                        if p_res.get("detected_jlpt_level"):
                            jlpt_level = p_res["detected_jlpt_level"]
                        if p_res.get("questions"):
                            pdf_questions.extend(p_res["questions"])
                    except Exception as e:
                        logger.error(f"Lỗi khi trích xuất PDF đề thi nghe qua Gemini: {e}")

        # 1.5. Đọc trước bảng đáp án chính thức (正答表) & text options PDF nghe (nếu có)
        # để vừa tái sử dụng (không gọi trùng) vừa suy ra số câu chuẩn mỗi Mondai (N5-N1) phục vụ tách câu bị gộp ở đuôi Mondai.
        pre_ans_bytes: bytes = answer_bytes
        pre_ans_filename: str = answer_filename
        pre_ans_data: Optional[dict] = None
        pre_booklet_opts_list: list[dict] = []
        expected_counts_by_mondai: Dict[str, int] = {}

        try:
            from .exam.jlpt_rules import get_expected_mondais
        except ImportError:
            from exam.jlpt_rules import get_expected_mondais
        l_specs = get_expected_mondais(jlpt_level, "LISTENING")
        max_count_by_code = {s.mondai_code: s.max_count for s in l_specs}

        if pre_ans_bytes and use_gemini:
            _report("Đang phân tích bảng đáp án chính thức (正答表)...")
            try:
                parser = get_gemini_parser()
                pre_ans_data = parser.parse_answer_sheet(pre_ans_bytes, pre_ans_filename, jlpt_level)
                listening_sec = (pre_ans_data or {}).get("sections", {}).get("LISTENING", {})
                if isinstance(listening_sec, dict):
                    for spec in l_specs:
                        m_bucket = listening_sec.get(f"mondai_{spec.mondai_number}")
                        if isinstance(m_bucket, dict) and m_bucket:
                            expected_counts_by_mondai[spec.mondai_code] = max(
                                expected_counts_by_mondai.get(spec.mondai_code, 0),
                                len(m_bucket),
                            )
            except Exception as e:
                logger.error(f"Lỗi khi đọc trước file đáp án nghe: {e}")

        if pdf_inputs and use_gemini and cached_pdf_bytes:
            _report("Đang bóc tách phương án chữ từ đề giấy nghe (PDF)...")
            try:
                parser = get_gemini_parser()
                for p_bytes in cached_pdf_bytes:
                    dynamic_opts = parser.extract_listening_booklet_text(p_bytes, jlpt_level=jlpt_level)
                    if dynamic_opts:
                        pre_booklet_opts_list.append(dynamic_opts)
                        for (m_code, rn) in dynamic_opts.keys():
                            max_allowed = max_count_by_code.get(m_code, 15) + 1
                            if m_code and isinstance(rn, int) and 1 <= rn <= max_allowed and rn > expected_counts_by_mondai.get(m_code, 0):
                                expected_counts_by_mondai[m_code] = rn
            except Exception as e:
                logger.warning(f"Lỗi khi đọc trước booklet text options từ PDF: {e}")

        if expected_counts_by_mondai:
            logger.info(f"📋 [LISTENING-HINT] Số câu dự kiến theo PDF/正答表 ({jlpt_level}): {expected_counts_by_mondai}")

        # 2. Trích xuất từ Audio ca nghe (nếu có)
        audio_questions: list[dict] = []
        section_audio_url: Optional[str] = None
        saved_audio_path: Optional[str] = None
        if audio_bytes:
            _report("Đang phân tách mốc âm thanh (Whisper) và trích xuất transcript (Gemini Audio)...")
            clean_filename = _sanitize_audio_filename(audio_filename)
            saved_audio_path = os.path.join(str(EXTRACTED_AUDIO_DIR), clean_filename)
            with open(saved_audio_path, "wb") as buffer:
                buffer.write(audio_bytes)

            section_audio_url = audio_url(clean_filename)
            logger.info(f"💾 Đã lưu file audio đề thi nghe vĩnh viễn: {section_audio_url}")

            try:
                processor = _get_audio_processor()
                audio_questions = processor.process_listening_audio(
                    saved_audio_path,
                    jlpt_level=jlpt_level,
                    expected_counts_by_mondai=expected_counts_by_mondai or None,
                )
                for aq in audio_questions:
                    aq["audio_url"] = section_audio_url
            except Exception as e:
                logger.error(f"Lỗi xử lý audio section: {e}")
                raise HTTPException(
                    status_code=500,
                    detail=f"Không thể xử lý audio: {str(e)}"
                )

        # 3. Kết hợp dữ liệu giữa PDF (tranh vẽ, câu hỏi, lựa chọn in) và Audio (mốc thời gian, kịch bản)
        def _is_example(q_item: Any) -> bool:
            if not isinstance(q_item, dict):
                return False
            txt = (str(q_item.get("question_text", "")) + " " + str(q_item.get("transcript_jp", "")) + " " + str(q_item.get("explanation_vi", ""))).lower()
            return any(k in txt for k in ["一番いいものは", "いちばんいいものは", "練習しましょう", "では練習", "例題"]) or (str(q_item.get("question_text", "")).strip() in ["例", "れい", "例（れい）"])

        def _to_pure_seconds(val: Any) -> float:
            if val is None:
                return 0.0
            if isinstance(val, (int, float)):
                # Nếu là số từ VAD/Whisper, giữ nguyên độ chính xác từng giây
                return round(float(val), 2)
            if isinstance(val, str):
                val = val.strip()
                if ":" in val:
                    parts = val.split(":")
                    if len(parts) == 2:
                        return round(float(parts[0]) * 60 + float(parts[1]), 2)
                    elif len(parts) == 3:
                        return round(float(parts[0]) * 3600 + float(parts[1]) * 60 + float(parts[2]), 2)
                try:
                    num = float(val)
                    return round(num, 2)
                except Exception:
                    return 0.0
            return 0.0

        # Sanitize và làm phẳng dữ liệu questions (tránh trường hợp lồng list trong list)
        flat_audio_questions = []
        for aq in audio_questions:
            if isinstance(aq, list):
                flat_audio_questions.extend([q for q in aq if isinstance(q, dict)])
            elif isinstance(aq, dict):
                flat_audio_questions.append(aq)
        audio_questions = flat_audio_questions

        for aq in audio_questions:
            if "audio_start_time" in aq:
                aq["audio_start_time"] = _to_pure_seconds(aq["audio_start_time"])
            if "audio_end_time" in aq:
                aq["audio_end_time"] = _to_pure_seconds(aq["audio_end_time"])

        flat_pdf_questions = []
        for pq in pdf_questions:
            if isinstance(pq, list):
                flat_pdf_questions.extend([q for q in pq if isinstance(q, dict)])
            elif isinstance(pq, dict):
                flat_pdf_questions.append(pq)
        pdf_questions = flat_pdf_questions

        clean_pdf_questions = [q for q in pdf_questions if isinstance(q, dict) and not _is_example(q)]
        clean_audio_questions = [q for q in audio_questions if isinstance(q, dict) and not _is_example(q)]

        if clean_pdf_questions and clean_audio_questions:
            # Nhóm PDF và Audio theo mondai_code để ghép chính xác tuyệt đối theo từng Mondai
            pdf_by_mondai: dict[str, list[dict]] = {}
            for pq in clean_pdf_questions:
                m_code = pq.get("mondai_code", "TASK_BASED")
                pdf_by_mondai.setdefault(m_code, []).append(pq)

            audio_by_mondai: dict[str, list[dict]] = {}
            for aq in clean_audio_questions:
                m_code = aq.get("mondai_code", "TASK_BASED")
                audio_by_mondai.setdefault(m_code, []).append(aq)

            # 3.1. Tự động sửa lỗi nuốt Mondai 2 vào câu 8 của TASK_BASED:
            tb_audio = audio_by_mondai.get("TASK_BASED", [])
            if tb_audio:
                last_tb = tb_audio[-1]
                t = str(last_tb.get("transcript_jp", ""))
                # Phát hiện ranh giới chuyển sang Mondai 2 dựa trên cấu trúc chuẩn JLPT (chữ 問題2 / もんだい2 / tín hiệu đọc đề giấy)
                m2_pattern = r'(?:そのあと|その後)\s*問題用紙|問題\s*[2２二]|もんだい\s*[2２二に]|(?:それでは|では|つぎは|次は)\s*問題'
                m = re.search(m2_pattern, t)
                if m:
                    logger.info(f"🔍 [AUTO-HEAL] Phát hiện câu cuối Mondai 1 bị dính nội dung Mondai 2 tại vị trí {m.start()}! Đang phân tách...")
                    last_tb["transcript_jp"] = t[:m.start()].strip()
                    st = float(last_tb.get("audio_start_time", 0))
                    et = float(last_tb.get("audio_end_time", st + 70))
                    if et - st > 80:
                        last_tb["audio_end_time"] = int(st + 68)

            # 3.2. Tự động sửa lỗi Mondai 4 (QUICK_RESPONSE) bị dính câu ví dụ '例' ở đầu:
            qr_audio = audio_by_mondai.get("QUICK_RESPONSE", [])
            if qr_audio:
                max_standard_qr = 8 if jlpt_level in ("N4", "N2") else (6 if jlpt_level == "N5" else 9)
                first_q = qr_audio[0]
                first_dur = float(first_q.get("audio_end_time", 0)) - float(first_q.get("audio_start_time", 0))
                txt_check = (str(first_q.get("question_text", "")) + " " + str(first_q.get("transcript_jp", "")) + " " + str(first_q.get("explanation_vi", ""))).lower()
                is_first_example = (
                    len(qr_audio) > max_standard_qr
                    and (
                        first_dur <= 26.0
                        or any(k in txt_check for k in ["例", "れい", "一番いいもの", "いちばんいいもの", "練習しましょう", "例題"])
                        or (str(first_q.get("question_text", "")).strip() in ["例", "れい"])
                    )
                )
                if is_first_example and len(qr_audio) > 1:
                    logger.info(f"🗑️ [AUTO-HEAL] Đã loại bỏ câu ví dụ mẫu '例' ở đầu QUICK_RESPONSE (độ dài {first_dur}s) để câu 1 khớp chuẩn 100%!")
                    qr_audio.pop(0)
                    audio_by_mondai["QUICK_RESPONSE"] = qr_audio

            # 3.3. Hợp nhất tất cả các Mondai có trong Audio HOẶC PDF (không bao giờ bỏ sót Mondai 2)
            merged_questions = []
            mondai_order = ["TASK_BASED", "KEY_POINT", "GENERAL_OUTLINE", "UTTERANCE_EXPRESSIONS", "QUICK_RESPONSE", "INTEGRATED_LISTENING"]
            all_available_mondais = set(audio_by_mondai.keys()) | set(pdf_by_mondai.keys())
            ordered_mondais = [m for m in mondai_order if m in all_available_mondais]
            for m in all_available_mondais:
                if m not in ordered_mondais:
                    ordered_mondais.append(m)

            for m_code in ordered_mondais:
                aq_list = audio_by_mondai.get(m_code, [])
                pq_list = pdf_by_mondai.get(m_code, [])

                # Map bằng raw_question_number (1..N) chuẩn xác theo từng Mondai
                # Tránh tuyệt đối lệch mảng khi một bên bị thiếu/thừa câu
                pq_by_num = {}
                for i, p_item in enumerate(pq_list):
                    rn = p_item.get("raw_question_number") or (i + 1)
                    try:
                        pq_by_num[int(rn)] = p_item
                    except (ValueError, TypeError):
                        pq_by_num[i + 1] = p_item

                aq_by_num = {}
                for i, a_item in enumerate(aq_list):
                    rn = a_item.get("raw_question_number") or (i + 1)
                    try:
                        aq_by_num[int(rn)] = a_item
                    except (ValueError, TypeError):
                        aq_by_num[i + 1] = a_item

                all_q_nums = sorted(set(pq_by_num.keys()) | set(aq_by_num.keys()))
                if not all_q_nums and max(len(aq_list), len(pq_list)) > 0:
                    all_q_nums = list(range(1, max(len(aq_list), len(pq_list)) + 1))

                # Tính toán mốc audio ước lượng an toàn nếu Mondai có trong PDF nhưng thiếu trong Audio
                fallback_base_start = 0
                fallback_step = 65
                if not aq_list and pq_list:
                    prev_end = merged_questions[-1]["audio_end_time"] if merged_questions else 480
                    next_mondai_start = None
                    curr_pos = ordered_mondais.index(m_code)
                    for remaining_m in ordered_mondais[curr_pos + 1:]:
                        if audio_by_mondai.get(remaining_m):
                            first_next = audio_by_mondai[remaining_m][0]
                            next_mondai_start = first_next.get("audio_start_time")
                            break
                    if next_mondai_start and next_mondai_start > prev_end + 30:
                        total_gap = (next_mondai_start - 10) - (prev_end + 20)
                        fallback_step = max(30, int(total_gap / len(pq_list)))
                        fallback_base_start = prev_end + 20
                    else:
                        fallback_base_start = prev_end + 15
                        fallback_step = 65

                for idx, q_num in enumerate(all_q_nums):
                    aq = aq_by_num.get(q_num, {})
                    pq = pq_by_num.get(q_num, {})
                    raw_options = pq.get("options") or aq.get("options") or []

                    # Đồng bộ đáp án đúng duy nhất
                    if aq.get("options") and raw_options:
                        for opt in raw_options:
                            opt["is_correct"] = False
                        for opt_idx, opt in enumerate(raw_options):
                            if opt_idx < len(aq["options"]):
                                if aq["options"][opt_idx].get("is_correct"):
                                    opt["is_correct"] = True

                    # Giữ nguyên is_correct (chỉ có True khi được nạp từ bảng đáp án 正答表 hoặc được chỉ định)
                    pass

                    q_start = aq.get("audio_start_time")
                    q_end = aq.get("audio_end_time")
                    if q_start is None:
                        q_start = fallback_base_start + idx * fallback_step
                        q_end = q_start + fallback_step - 5

                    merged_q = {
                        "question_number": len(merged_questions) + 1,
                        "raw_question_number": q_num,
                        "mondai_code": m_code,
                        "question_text": aq.get("question_text") or pq.get("question_text") or f"Câu hỏi nghe số {len(merged_questions) + 1}",
                        "image_url": pq.get("image_url") or aq.get("image_url"),
                        "audio_url": aq.get("audio_url") or section_audio_url,
                        "audio_start_time": round(float(q_start), 2),
                        "audio_end_time": round(float(q_end), 2),
                        "transcript_jp": aq.get("transcript_jp") or pq.get("transcript_jp") or "",
                        "explanation_vi": aq.get("explanation_vi") or pq.get("explanation_vi") or "Nghe đoạn hội thoại và chọn đáp án chính xác.",
                        "has_visual_options": pq.get("has_visual_options", False) or aq.get("has_visual_options", False),
                        "has_visual": pq.get("has_visual", False) or aq.get("has_visual", False),
                        "visual_type": pq.get("visual_type") or aq.get("visual_type"),
                        "source_page": pq.get("source_page") or pq.get("pdf_page") or aq.get("source_page") or aq.get("pdf_page"),
                        "pdf_page": pq.get("pdf_page") or pq.get("source_page") or aq.get("pdf_page") or aq.get("source_page"),
                        "needs_review": pq.get("needs_review") or aq.get("needs_review", False),
                        "options": raw_options,
                    }
                    merged_questions.append(merged_q)

            final_questions = merged_questions
        elif clean_audio_questions:
            final_questions = clean_audio_questions
            for q in final_questions:
                if section_audio_url and not q.get("audio_url"):
                    q["audio_url"] = section_audio_url
        else:
            final_questions = clean_pdf_questions
            for idx, q in enumerate(final_questions):
                q["question_number"] = idx + 1
                if section_audio_url and not q.get("audio_url"):
                    q["audio_url"] = section_audio_url
                if "audio_start_time" not in q:
                    q["audio_start_time"] = idx * 45
                    q["audio_end_time"] = (idx + 1) * 45

        # BƯỚC 1: Bóc tách 100% các lựa chọn in trên đề thi giấy (PDF Booklet) để đưa vào options
        # Làm trước để các câu thuần chữ (Mondai 1 Q2, Q7 và Mondai 2) có nội dung chữ, tránh bị gán nhầm tranh vẽ
        if pre_booklet_opts_list and final_questions:
            try:
                for dynamic_opts in pre_booklet_opts_list:
                    m_counters: Dict[str, int] = {}
                    for q in final_questions:
                        m_code = q.get("mondai_code")
                        m_counters[m_code] = m_counters.get(m_code, 0) + 1
                        rel_idx = m_counters[m_code]
                        raw_q = q.get("raw_question_number")

                        # Thử cả (m_code, raw_q) và (m_code, rel_idx)
                        texts = dynamic_opts.get((m_code, raw_q)) or dynamic_opts.get((m_code, rel_idx))
                        if texts:
                            if not q.get("options") or len(q["options"]) < len(texts):
                                q["options"] = [{"option_key": i+1, "option_text": t, "is_correct": False} for i, t in enumerate(texts)]
                            else:
                                for i, t in enumerate(texts):
                                    if i < len(q["options"]):
                                        q["options"][i]["option_text"] = t
                            logger.info(f"📖 [BOOKLET_FILL] Đã điền text options cho câu {q.get('question_number')} ({m_code} Q{raw_q or rel_idx}): {texts}")
            except Exception as e:
                logger.warning(f"Lỗi khi áp dụng booklet text options từ PDF: {e}")

        # BƯỚC 2: Tự động gán toàn bộ ảnh tranh vẽ (choices 2x2 & tranh tình huống single) từ crop_jlpt vào câu hỏi
        if listening_pdf_manifest and final_questions:
            try:
                from .exam.crop_jlpt import apply_manifest_to_questions
            except ImportError:
                from exam.crop_jlpt import apply_manifest_to_questions
            final_questions = apply_manifest_to_questions(
                questions=final_questions,
                manifest=listening_pdf_manifest,
                base_image_url=image_base_url(),
                jlpt_level=jlpt_level,
            )
            logger.info(f"🎨 [CROP_JLPT] Đã tự động gán ảnh đáp án (choices) và ảnh đề bài (single) vào {len(final_questions)} câu hỏi nghe!")

        # Mondai 3 (UTTERANCE_EXPRESSIONS) và Mondai 4 (QUICK_RESPONSE):
        # Phương án lựa chọn chỉ được đọc trong audio, KHÔNG in trên đề giấy.
        # Tuyệt đối không để lộ lời đọc thoại vào option_text trên giao diện thi!
        for q in final_questions:
            if q.get("mondai_code") in {"UTTERANCE_EXPRESSIONS", "QUICK_RESPONSE"}:
                for opt in q.get("options") or []:
                    opt_text = (opt.get("option_text") or "").strip()
                    if opt_text and opt_text not in {"1", "2", "3"}:
                        opt["option_text"] = "" 

        # Đảm bảo các câu hỏi thuộc mondai thuần chữ (KEY_POINT, QUICK_RESPONSE) không gán nhầm ảnh
        for q in final_questions:
            if q.get("mondai_code") in {"KEY_POINT", "QUICK_RESPONSE"}:
                q["image_url"] = None
                q["has_visual_options"] = False
                for o in q.get("options") or []:
                    o["option_image_url"] = None

        # Đánh lại số thứ tự và tự động cắt lát audio độc lập cho từng câu hỏi nghe
        if saved_audio_path and audio_bytes:
            _report("Đang cắt file audio riêng cho từng câu hỏi và khớp đáp án...")
            try:
                processor = _get_audio_processor()
                slice_prefix = uuid.uuid4().hex[:6]
                for idx, q in enumerate(final_questions):
                    q["question_number"] = idx + 1
                    s_t = q.get("audio_start_time")
                    e_t = q.get("audio_end_time")
                    if s_t is not None and e_t is not None:
                        s_t = round(max(0.0, float(s_t)), 2)
                        e_t = round(float(e_t), 2)
                        if e_t <= s_t:
                            e_t = round(s_t + 45.0, 2)
                        elif e_t - s_t > 240.0:
                            q["needs_review"] = True
                        q["audio_start_time"] = s_t
                        q["audio_end_time"] = e_t

                        sliced_filename = f"q_{slice_prefix}_{idx + 1}.mp3"
                        sliced_filepath = os.path.join(str(EXTRACTED_AUDIO_DIR), sliced_filename)
                        if processor.slice_audio_file(saved_audio_path, sliced_filepath, s_t, e_t):
                            q["audio_url"] = audio_url(sliced_filename)
                            logger.info(f"✂️ Đã cắt audio riêng câu {idx + 1}: {sliced_filename} ({s_t}s -> {e_t}s)")
                        else:
                            q["audio_url"] = section_audio_url
                    else:
                        q["audio_url"] = section_audio_url
            except Exception as slice_err:
                listening_degraded = True
                logger.warning(f"Không thể cắt lát audio riêng lẻ: {slice_err}")
                for idx, q in enumerate(final_questions):
                    q["question_number"] = idx + 1
                    if section_audio_url and not q.get("audio_url"):
                        q["audio_url"] = section_audio_url
        else:
            for idx, q in enumerate(final_questions):
                q["question_number"] = idx + 1
                if section_audio_url and not q.get("audio_url"):
                    q["audio_url"] = section_audio_url

        # Khớp đáp án nếu có file đáp án chính thức (tái sử dụng bytes/kết quả đã đọc trước, không đọc stream 2 lần)
        if pre_ans_data:
            try:
                parser = get_gemini_parser()
                final_questions = parser.apply_answer_sheet_to_questions(final_questions, pre_ans_data, "LISTENING")
            except Exception as e:
                logger.error(f"Lỗi khi khớp file đáp án nghe: {e}")
        elif pre_ans_bytes and use_gemini:
            try:
                parser = get_gemini_parser()
                ans_data = parser.parse_answer_sheet(pre_ans_bytes, pre_ans_filename, jlpt_level)
                final_questions = parser.apply_answer_sheet_to_questions(final_questions, ans_data, "LISTENING")
            except Exception as e:
                logger.error(f"Lỗi khi nạp file đáp án nghe: {e}")

        if pre_ans_bytes and not pre_ans_data:
            listening_degraded = True

        d_min = 35 if jlpt_level in ["N5", "N4"] else (40 if jlpt_level == "N3" else (60 if jlpt_level == "N1" else 50))
        listening_payload = {
            "success": True,
            "section_type": "LISTENING",
            "section_title": f"Phần thi Nghe hiểu ({jlpt_level})",
            "duration_minutes": d_min,
            "questions": final_questions,
            "audio_url": section_audio_url,
            "has_audio": bool(audio_bytes),
            "has_pdf": bool(pdf_inputs),
        }
        if listening_cache_key and final_questions and not listening_degraded:
            _save_listening_cache(listening_cache_key, listening_payload)
        return listening_payload

    # ========== PHẦN TỪ VỰNG / NGỮ PHÁP / ĐỌC HIỂU (PDF) ==========
    if pdf_inputs and use_gemini:
        _report("Đang trích xuất nội dung câu hỏi từ PDF bằng Gemini Vision...")
        try:
            parser = get_gemini_parser()
            combined_questions: list[dict] = []
            combined_passage = None
            pdf_manifest: list[dict] = []

            valid_pdfs = pdf_inputs

            for p_filename, pdf_bytes in valid_pdfs:
                det_lvl = parser.detect_jlpt_level(pdf_bytes, filename=p_filename)
                if det_lvl:
                    jlpt_level = det_lvl
                    break

            ans_bytes = answer_bytes
            ans_filename = answer_filename

            is_multi_pdf = len(valid_pdfs) > 1
            files_data_for_recovery: list[dict] = []

            # Chạy parse bảng đáp án (nếu có) SONG SONG với quá trình parse các file PDF đề thi
            with concurrent.futures.ThreadPoolExecutor(max_workers=1) as ans_executor:
                ans_future = (
                    ans_executor.submit(parser.parse_answer_sheet, ans_bytes, ans_filename, jlpt_level)
                    if (ans_bytes and valid_pdfs)
                    else None
                )

                for p_filename, pdf_bytes in valid_pdfs:
                    logger.info(f"📄 Đang xử lý file PDF: {p_filename} cho section {section_type}...")

                    # 1. Trích xuất tranh vẽ / hình ảnh lựa chọn (lưới 2x2) bằng OpenCV qua crop_jlpt
                    try:
                        from .exam.crop_jlpt import extract_images_from_pdf
                    except ImportError:
                        from exam.crop_jlpt import extract_images_from_pdf

                    # Tạo prefix_id an toàn theo tên file để tránh đè ảnh khi nạp nhiều file PDF (ví dụ N5_文法 và N5_読解)
                    clean_fname = re.sub(r'[^a-zA-Z0-9_]', '', p_filename.rsplit('.', 1)[0]) if p_filename else ''
                    c_prefix = clean_fname[:12] if clean_fname else None
                    c_manifest = []

                    try:
                        c_manifest = extract_images_from_pdf(
                            pdf_input=pdf_bytes,
                            output_dir=str(EXTRACTED_IMAGES_DIR),
                            threshold=0,
                            margin=0.005,
                            prefix_id=c_prefix,
                        )
                        if c_manifest:
                            pdf_manifest.extend(c_manifest)
                            logger.info(f"🖼️ [CROP_JLPT] Đã bóc tách {len(c_manifest)} nhóm ảnh từ PDF {p_filename}")
                    except Exception as crop_err:
                        logger.warning(f"Lỗi khi trích xuất tranh ảnh bằng crop_jlpt: {crop_err}")

                    result = parser.parse_pdf_for_section(
                        pdf_bytes=pdf_bytes,
                        section_type=section_type,
                        jlpt_level=jlpt_level,
                        extracted_images_dir=str(EXTRACTED_IMAGES_DIR),
                        filename=p_filename,
                        is_partial_file=is_multi_pdf,
                    )
                    if result.get("detected_jlpt_level"):
                        jlpt_level = result["detected_jlpt_level"]
                    file_qs = result.get("questions", [])
                    if c_manifest and file_qs:
                        try:
                            from .exam.crop_jlpt import apply_manifest_to_questions
                        except ImportError:
                            from exam.crop_jlpt import apply_manifest_to_questions
                        file_qs = apply_manifest_to_questions(
                            questions=file_qs,
                            manifest=c_manifest,
                            base_image_url=image_base_url(),
                            jlpt_level=jlpt_level,
                        )
                        logger.info(f"🎨 [CROP_JLPT] Đã tự động gán ảnh đáp án vào câu hỏi cho file {p_filename}!")

                    if file_qs:
                        combined_questions.extend(file_qs)
                    if result.get("passage") and not combined_passage:
                        combined_passage = result["passage"]

                    if result.get("audit"):
                        audit_result = result["audit"]

                    if is_multi_pdf:
                        files_data_for_recovery.append({
                            "pdf_bytes": pdf_bytes,
                            "filename": p_filename,
                            "questions": file_qs,
                        })

                # Khử trùng lặp và sắp xếp lại câu hỏi theo đúng chuẩn Mondai của JLPT
                # (đã bao gồm _inherit_passages_cross_questions bên trong deduplicate_and_sort_questions)
                combined_questions = parser.deduplicate_and_sort_questions(
                    combined_questions, jlpt_level=jlpt_level, section_type=section_type
                )

                # Rà soát cấu trúc tổng thể sau khi hợp nhất tất cả các file
                from .exam.jlpt_rules import audit_exam_section
                overall_audit = audit_exam_section(
                    combined_questions,
                    jlpt_level=jlpt_level,
                    section_type=section_type,
                )

                # Cứu trợ hậu-gộp nếu nạp nhiều file tách lẻ mà sau khi hợp nhất vẫn thiếu Mondai
                # hoặc bị khuyết câu ở ranh giới giữa các file (N5-N1)
                if is_multi_pdf and (overall_audit.get("missing_mondais") or overall_audit.get("missing_question_ranges")):
                    post_recovered = parser.recover_missing_mondais_across_files(
                        combined_questions=combined_questions,
                        missing_mondais=overall_audit.get("missing_mondais") or [],
                        files_data=files_data_for_recovery,
                        jlpt_level=jlpt_level,
                        section_type=section_type,
                        missing_question_ranges=overall_audit.get("missing_question_ranges"),
                    )
                    if post_recovered:
                        combined_questions.extend(post_recovered)
                        combined_questions = parser.deduplicate_and_sort_questions(
                            combined_questions, jlpt_level=jlpt_level, section_type=section_type
                        )
                        overall_audit = audit_exam_section(
                            combined_questions,
                            jlpt_level=jlpt_level,
                            section_type=section_type,
                        )

                # Thu kết quả bảng đáp án chính thức (正答表) đã chạy song song
                if ans_future is not None:
                    try:
                        ans_data = ans_future.result()
                        if ans_data:
                            combined_questions = parser.apply_answer_sheet_to_questions(
                                combined_questions, ans_data, section_type
                            )
                    except Exception as e:
                        logger.error(f"Lỗi khi nạp file đáp án chính thức: {e}")

            d_min_map = {
                "VOCABULARY": 25 if jlpt_level in ["N5", "N4"] else 30,
                "GRAMMAR_READING": 50 if jlpt_level == "N5" else (55 if jlpt_level == "N4" else 70),
                "KNOWLEDGE_READING": 110 if jlpt_level == "N1" else 105,
            }

            title_map = {
                "VOCABULARY": f"Phần thi Kiến thức ngôn ngữ (Từ vựng) ({jlpt_level})",
                "GRAMMAR_READING": f"Phần thi Ngữ pháp & Đọc hiểu ({jlpt_level})",
                "KNOWLEDGE_READING": f"Phần 1: Kiến thức ngôn ngữ & Đọc hiểu ({jlpt_level})",
            }

            return {
                "success": True,
                "section_type": section_type,
                "section_title": title_map.get(section_type, f"Phần thi ({jlpt_level})"),
                "duration_minutes": d_min_map.get(section_type, 60),
                "passage": combined_passage,
                "questions": combined_questions,
                "ai_powered": True,
                "total_extracted": len(combined_questions),
                "total_files_processed": len(valid_pdfs),
                "audit": overall_audit,
                "detected_jlpt_level": jlpt_level,
            }

        except Exception as e:
            logger.error(f"Gemini Vision lỗi khi trích xuất PDF: {e}", exc_info=True)
            raise HTTPException(
                status_code=500,
                detail=f"Lỗi trích xuất Gemini Vision: {str(e)}"
            )

    # ========== FALLBACK KHI KHÔNG CÓ GEMINI_API_KEY HOẶC KHÔNG CÓ FILE ==========
    images = []
    if pdf_inputs:
        images = PDFExtractor.extract_images_from_pdf(pdf_inputs[0][1])

    passage_img = images[0]["url"] if images else None

    if section_type == "GRAMMAR_READING":
        return {
            "success": True,
            "section_type": "GRAMMAR_READING",
            "section_title": f"Phần thi Ngữ pháp & Đọc hiểu ({jlpt_level})",
            "duration_minutes": 45,
            "ai_powered": False,
            "passage": {
                "title": f"Bài đọc hiểu JLPT {jlpt_level}",
                "content_jp": "⚠️ Chưa cấu hình GEMINI_API_KEY. Hãy thiết lập biến môi trường GEMINI_API_KEY để AI tự động trích xuất câu hỏi từ PDF.\n\nHiện tại bạn có thể thêm câu hỏi thủ công bằng nút '+ Thêm câu hỏi'.",
                "translation_vi": "Thiết lập GEMINI_API_KEY để kích hoạt tính năng AI trích xuất đề thi.",
                "image_url": passage_img,
            },
            "questions": [],
        }
    elif section_type == "KNOWLEDGE_READING":
        d_min = 110 if jlpt_level == "N1" else 105
        return {
            "success": True,
            "section_type": "KNOWLEDGE_READING",
            "section_title": f"Phần 1: Kiến thức ngôn ngữ & Đọc hiểu ({jlpt_level})",
            "duration_minutes": d_min,
            "ai_powered": False,
            "questions": [],
        }
    else:  # VOCABULARY
        return {
            "success": True,
            "section_type": "VOCABULARY",
            "section_title": f"Phần thi Kiến thức ngôn ngữ (Từ vựng) ({jlpt_level})",
            "duration_minutes": 25,
            "ai_powered": False,
            "questions": [],
        }


def _execute_extract_job_sync(
    job_id: str,
    section_type: str,
    jlpt_level: str,
    pdf_inputs: list[tuple[str, bytes]],
    audio_bytes: Optional[bytes],
    audio_filename: str,
    answer_bytes: bytes,
    answer_filename: str,
    force_refresh: bool = False,
) -> None:
    def _update_stage(stage: str) -> None:
        with _EXTRACT_JOBS_LOCK:
            job = _EXTRACT_JOBS.get(job_id)
            if job and job.get("status") == "running":
                job["stage"] = stage
                job["updated_at"] = time.time()

    try:
        result = _run_extract_section_sync(
            section_type,
            jlpt_level,
            pdf_inputs,
            audio_bytes,
            audio_filename,
            answer_bytes,
            answer_filename,
            _update_stage,
            force_refresh=force_refresh,
        )
        with _EXTRACT_JOBS_LOCK:
            job = _EXTRACT_JOBS.get(job_id)
            if job is not None:
                job["status"] = "completed"
                job["stage"] = "Hoàn tất trích xuất!"
                job["result"] = result
                job["updated_at"] = time.time()
            _cleanup_extract_jobs_locked(time.time())
    except HTTPException as http_err:
        with _EXTRACT_JOBS_LOCK:
            job = _EXTRACT_JOBS.get(job_id)
            if job is not None:
                job["status"] = "failed"
                job["error"] = str(http_err.detail)
                job["updated_at"] = time.time()
            _cleanup_extract_jobs_locked(time.time())
    except Exception as exc:
        logger.error(f"❌ [EXTRACT-JOB {job_id}] Lỗi trích xuất: {exc}", exc_info=True)
        with _EXTRACT_JOBS_LOCK:
            job = _EXTRACT_JOBS.get(job_id)
            if job is not None:
                job["status"] = "failed"
                job["error"] = str(exc)
                job["updated_at"] = time.time()
            _cleanup_extract_jobs_locked(time.time())


@app.post("/api/v1/ai/extract-section/jobs", tags=["JLPT Exam Extraction"], dependencies=[Depends(require_staff)])
async def start_extract_section_job(
    section_type: str = Query("LISTENING", description="VOCABULARY | GRAMMAR_READING | KNOWLEDGE_READING | LISTENING"),
    jlpt_level: str = Query("N5", description="Cấp độ JLPT: N5, N4, N3, N2, N1"),
    force_refresh: bool = Query(False, description="Bỏ qua cache đề nghe để trích xuất lại từ đầu"),
    audio_file: Optional[UploadFile] = File(None),
    pdf_file: Optional[UploadFile] = File(None),
    pdf_files: Optional[list[UploadFile]] = File(None),
    answer_file: Optional[UploadFile] = File(None),
):
    """Khởi tạo job trích xuất đề thi chạy nền và trả về job_id ngay lập tức (tránh timeout 100s của proxy/Cloudflare)."""
    pdf_inputs, audio_bytes, audio_filename, answer_bytes, answer_filename = await _read_section_uploads(
        audio_file, pdf_file, pdf_files, answer_file
    )
    if section_type == "LISTENING" and not audio_bytes and not pdf_inputs:
        raise HTTPException(
            status_code=400,
            detail="Vui lòng tải lên file Audio (.mp3) hoặc file PDF đề thi (.pdf) cho phần nghe hiểu.",
        )

    job_id = uuid.uuid4().hex
    now = time.time()
    with _EXTRACT_JOBS_LOCK:
        _cleanup_extract_jobs_locked(now)
        _EXTRACT_JOBS[job_id] = {
            "job_id": job_id,
            "status": "running",
            "stage": "Đang khởi tạo tiến trình trích xuất...",
            "created_at": now,
            "updated_at": now,
            "result": None,
            "error": None,
        }

    _EXTRACT_JOB_EXECUTOR.submit(
        _execute_extract_job_sync,
        job_id,
        section_type,
        jlpt_level,
        pdf_inputs,
        audio_bytes,
        audio_filename,
        answer_bytes,
        answer_filename,
        force_refresh,
    )
    return {
        "job_id": job_id,
        "status": "running",
        "stage": "Đang khởi tạo tiến trình trích xuất...",
    }


@app.get("/api/v1/ai/extract-section/jobs/{job_id}", tags=["JLPT Exam Extraction"], dependencies=[Depends(require_staff)])
async def get_extract_section_job(job_id: str):
    """Lấy trạng thái và kết quả của job trích xuất đề thi."""
    with _EXTRACT_JOBS_LOCK:
        now = time.time()
        _cleanup_extract_jobs_locked(now)
        job = _EXTRACT_JOBS.get(job_id)
        if not job:
            raise HTTPException(status_code=404, detail="Không tìm thấy phiên trích xuất (có thể đã hết hạn hoặc server vừa khởi động lại).")
        resp: Dict[str, Any] = {
            "job_id": job["job_id"],
            "status": job["status"],
            "stage": job["stage"],
            "elapsed_seconds": round(max(0.0, now - float(job["created_at"])), 1),
        }
        if job["status"] == "completed":
            resp["result"] = job["result"]
        elif job["status"] == "failed":
            resp["error"] = job["error"]
        return resp


@app.post("/api/v1/ai/extract-section", tags=["JLPT Exam Extraction"], dependencies=[Depends(require_staff)])
async def extract_section_endpoint(
    section_type: str = Query("LISTENING", description="VOCABULARY | GRAMMAR_READING | KNOWLEDGE_READING | LISTENING"),
    jlpt_level: str = Query("N5", description="Cấp độ JLPT: N5, N4, N3, N2, N1"),
    force_refresh: bool = Query(False, description="Bỏ qua cache đề nghe để trích xuất lại từ đầu"),
    audio_file: Optional[UploadFile] = File(None),
    pdf_file: Optional[UploadFile] = File(None),
    pdf_files: Optional[list[UploadFile]] = File(None),
    answer_file: Optional[UploadFile] = File(None),
):
    """
    API trích xuất chuyên biệt cho từng phần thi JLPT (chạy trong worker thread để không chặn static/health).
    """
    pdf_inputs, audio_bytes, audio_filename, answer_bytes, answer_filename = await _read_section_uploads(
        audio_file, pdf_file, pdf_files, answer_file
    )
    return await asyncio.to_thread(
        _run_extract_section_sync,
        section_type,
        jlpt_level,
        pdf_inputs,
        audio_bytes,
        audio_filename,
        answer_bytes,
        answer_filename,
        None,
        force_refresh,
    )


@app.post("/api/v1/ai/parse-answer-key", tags=["JLPT Exam Extraction"], dependencies=[Depends(require_staff)])
async def parse_answer_key_endpoint(
    file: UploadFile = File(..., description="Ảnh chụp hoặc PDF bảng đáp án chính thức (正答表)"),
    section_type: Optional[str] = Query(None, description="VOCABULARY | GRAMMAR_READING | LISTENING"),
    jlpt_level: str = Query("N5"),
):
    """API trích xuất bảng đáp án chính thức (正答表) từ ảnh/PDF và trả về map {question_number: correct_option}"""
    contents = await file.read()
    parser = get_gemini_parser()
    answer_data = await asyncio.to_thread(parser.parse_answer_sheet, contents, file.filename or "", jlpt_level)

    sec_map = answer_data.get("sections", {})
    flat_map = answer_data.get("flat_answers", {})

    target = {}
    if section_type:
        st = section_type.upper()
        if st in sec_map:
            target = sec_map[st]
    elif len(sec_map) == 1:
        target = next(iter(sec_map.values()))
    else:
        target = flat_map

    clean_target = {k: v for k, v in target.items() if isinstance(v, int)} if isinstance(target, dict) else {}

    return {
        "success": True,
        "sections": sec_map,
        "flat_answers": flat_map,
        "matched_answers": clean_target,
        "total_answers": len(clean_target) or len(flat_map),
    }


@app.post("/api/v1/ai/extract-exam", response_model=ExamExtractedResponse, tags=["JLPT Exam Extraction"],
          dependencies=[Depends(require_staff)])
async def extract_full_exam_endpoint(
    title: str = Query(..., description="Tiêu đề kỳ thi"),
    jlpt_level: str = Query("N3", description="Cấp độ JLPT: N5, N4, N3, N2, N1"),
    pdf_file: UploadFile = File(...),
    audio_file: Optional[UploadFile] = File(None),
    answer_file: Optional[UploadFile] = File(None),
):
    """
    API trích xuất toàn bộ cấu trúc đề thi từ file PDF + Audio:
    - Nếu có GEMINI_API_KEY: Gemini Vision parse PDF + Gemini Audio parse MP3
    - Nếu không: Bóc tách ảnh nhúng + cấu trúc khung mẫu để giáo viên bổ sung thủ công
    """
    pdf_bytes = await pdf_file.read()
    use_gemini = _is_gemini_configured()

    # ========================
    # BƯỚC 1: PARSE PDF
    # ========================
    pdf_questions = []
    images = []

    if use_gemini:
        try:
            parser = get_gemini_parser()
            pdf_result = parser.parse_pdf(
                pdf_bytes=pdf_bytes,
                jlpt_level=jlpt_level,
                extracted_images_dir=str(EXTRACTED_IMAGES_DIR),
            )
            pdf_questions = pdf_result["questions"]
            images = pdf_result["images"]
            logger.info(
                f"✅ Gemini Vision parse PDF thành công: {len(pdf_questions)} câu hỏi, "
                f"{len(images)} ảnh nhúng"
            )
        except Exception as e:
            logger.error(f"Gemini Vision parse PDF lỗi: {e}", exc_info=True)
            images = PDFExtractor.extract_images_from_pdf(pdf_bytes)
    else:
        images = PDFExtractor.extract_images_from_pdf(pdf_bytes)

    # ========================
    # BƯỚC 2: PARSE AUDIO
    # ========================
    listening_questions = []
    listening_audio_url = None
    if audio_file:
        import shutil, uuid
        clean_filename = f"audio_{uuid.uuid4().hex[:8]}_{audio_file.filename or 'listening.mp3'}"
        saved_audio_path = os.path.join(str(EXTRACTED_AUDIO_DIR), clean_filename)
        with open(saved_audio_path, "wb") as buffer:
            shutil.copyfileobj(audio_file.file, buffer)

        listening_audio_url = audio_url(clean_filename)
        try:
            processor = _get_audio_processor()
            listening_questions = processor.process_listening_audio(saved_audio_path, jlpt_level=jlpt_level)
            logger.info(f"✅ Audio parse thành công: {len(listening_questions)} câu nghe")
            for lq in listening_questions:
                lq["audio_url"] = listening_audio_url
        except Exception as e:
            logger.error(f"Audio parse lỗi: {e}", exc_info=True)

    # ========================
    # BƯỚC 3: PHÂN LOẠI CÂU HỎI VÀO SECTIONS
    # ========================
    vocab_mondais = {"KANJI_READING", "ORTHOGRAPHY", "CONTEXTUAL_USE", "SYNONYMS", "PROPER_USAGE"}
    grammar_reading_mondais = {
        "SENTENTIAL_GRAMMAR", "SENTENCE_COMPOSITION", "TEXT_GRAMMAR",
        "SHORT_PASSAGE", "MEDIUM_PASSAGE", "LONG_PASSAGE", "INFORMATION_RETRIEVAL",
    }
    listening_mondais = {"TASK_BASED", "KEY_POINT", "GENERAL_OUTLINE", "UTTERANCE_EXPRESSIONS", "QUICK_RESPONSE"}

    vocab_questions = [q for q in pdf_questions if q.get("mondai_code") in vocab_mondais]
    grammar_questions = [q for q in pdf_questions if q.get("mondai_code") in grammar_reading_mondais]
    # Câu nghe từ PDF (nếu Gemini phát hiện câu nghe trong PDF)
    pdf_listening_qs = [q for q in pdf_questions if q.get("mondai_code") in listening_mondais]
    # Ưu tiên listening questions từ audio, nếu không có thì dùng từ PDF
    if not listening_questions and pdf_listening_qs:
        listening_questions = pdf_listening_qs

    # Câu chưa phân loại → đẩy vào grammar_reading
    classified_codes = vocab_mondais | grammar_reading_mondais | listening_mondais
    unclassified = [q for q in pdf_questions if q.get("mondai_code") not in classified_codes]
    grammar_questions.extend(unclassified)

    # Đánh lại số thứ tự trong mỗi section
    for idx, q in enumerate(vocab_questions):
        q["question_number"] = idx + 1
    for idx, q in enumerate(grammar_questions):
        q["question_number"] = idx + 1
    for idx, q in enumerate(listening_questions):
        q["question_number"] = idx + 1

    # ========================
    # BƯỚC 4: TẠO CẤU TRÚC ĐỀ THI THEO CHUẨN JLPT
    # ========================
    if jlpt_level in ["N1", "N2"]:
        # N1, N2: 2 ca thi (Ca 1: Kiến thức + Đọc hiểu gộp, Ca 2: Nghe hiểu)
        d1 = 110 if jlpt_level == "N1" else 105
        d2 = 60 if jlpt_level == "N1" else 50
        knowledge_questions = vocab_questions + grammar_questions
        for idx, q in enumerate(knowledge_questions):
            q["question_number"] = idx + 1

        sections = [
            {
                "session_type": "KNOWLEDGE_READING",
                "section_title": f"Phần 1: Kiến thức ngôn ngữ (Từ vựng, Ngữ pháp) & Đọc hiểu - {jlpt_level}",
                "order_index": 1,
                "duration_minutes": d1,
                "questions": knowledge_questions,
            }
        ]
        if listening_questions:
            sections.append({
                "session_type": "LISTENING",
                "section_title": f"Phần 2: Nghe hiểu - {jlpt_level}",
                "order_index": 2,
                "duration_minutes": d2,
                "audio_url": listening_audio_url,
                "questions": listening_questions,
            })
        total_duration = d1 + (d2 if listening_questions else 0)
    else:
        # N3, N4, N5: 3 ca thi
        d1 = 30 if jlpt_level in ["N3", "N4"] else 25
        d2 = 70 if jlpt_level == "N3" else (60 if jlpt_level == "N4" else 50)
        d3 = 40 if jlpt_level == "N3" else (35 if jlpt_level == "N4" else 30)

        sections = [
            {
                "session_type": "VOCABULARY",
                "section_title": f"Phần 1: Kiến thức ngôn ngữ (Từ vựng) - {jlpt_level}",
                "order_index": 1,
                "duration_minutes": d1,
                "questions": vocab_questions,
            },
            {
                "session_type": "GRAMMAR_READING",
                "section_title": f"Phần 2: Ngữ pháp & Đọc hiểu - {jlpt_level}",
                "order_index": 2,
                "duration_minutes": d2,
                "questions": grammar_questions,
            },
        ]
        if listening_questions:
            sections.append({
                "session_type": "LISTENING",
                "section_title": f"Phần 3: Nghe hiểu - {jlpt_level}",
                "order_index": 3,
                "duration_minutes": d3,
                "audio_url": listening_audio_url,
                "questions": listening_questions,
            })
        total_duration = d1 + d2 + (d3 if listening_questions else 0)

    return ExamExtractedResponse(
        title=title,
        jlpt_level=jlpt_level,
        exam_type="JLPT_OFFICIAL_MOCK",
        total_duration_minutes=total_duration,
        sections=sections,
    )


# ==============================================================================
# AI SPEAKING CONTEXTUAL SUGGESTIONS (GEMINI FLASH)
# ==============================================================================

class SpeakingSuggestionItem(BaseModel):
    ja: str
    vi: str

class SpeakingSuggestionsRequest(BaseModel):
    last_ai_message: Optional[str] = None
    scenario_title: Optional[str] = None
    scenario_description: Optional[str] = None
    jlpt_level: Optional[str] = "N4"
    incomplete_tasks: Optional[List[str]] = []

class SpeakingSuggestionsResponse(BaseModel):
    suggestions: List[SpeakingSuggestionItem]


def _generate_smart_contextual_suggestions(last_ai: str, topic: str, level: str) -> List[SpeakingSuggestionItem]:
    topic_lower = (topic or "").lower()
    lvl = (level or "N4").upper()

    # 1. Câu hỏi về trường học / sinh viên
    if any(k in last_ai for k in ["学生", "大学", "学校", "学部"]):
        if lvl in ["N3", "N2", "N1"]:
            return [
                SpeakingSuggestionItem(ja="はい、大学で国際関係を専攻しております。よろしくお願いいたします。", vi="Vâng, tôi đang theo học chuyên ngành quan hệ quốc tế tại trường đại học. Rất mong được giúp đỡ."),
                SpeakingSuggestionItem(ja="今年入学したばかりで、まだ慣れないことも多いですが充実しています。", vi="Tôi vừa mới nhập học năm nay, dù còn nhiều điều chưa quen nhưng cuộc sống rất phong phú."),
                SpeakingSuggestionItem(ja="はい、経済学部で学んでいます。専攻について詳しくお話ししましょうか？", vi="Vâng, tôi đang học khoa kinh tế. Bạn có muốn trao đổi thêm về chuyên ngành không?"),
            ]
        return [
            SpeakingSuggestionItem(ja="はい、さくら大学の学生です。はじめまして！", vi="Vâng, tôi là sinh viên trường đại học Sakura. Rất vui được làm quen!"),
            SpeakingSuggestionItem(ja="そうです、今年からさくら大学に入学しました。", vi="Đúng vậy, tôi vừa nhập học trường đại học Sakura từ năm nay."),
            SpeakingSuggestionItem(ja="はい！経済学部で勉強しています。あなたは何学部ですか？", vi="Vâng! Tôi đang học tại khoa kinh tế. Bạn học khoa nào vậy?"),
        ]

    # 2. Câu hỏi về Anime / sở thích / phim ảnh
    if any(k in last_ai for k in ["アニメ", "映画", "趣味", "音楽", "スポーツ"]):
        return [
            SpeakingSuggestionItem(ja="はい、日常系やコメディのアニメが大好きです！", vi="Vâng, tôi rất thích các bộ anime đời thường và hài hước!"),
            SpeakingSuggestionItem(ja="最近は忙しくてあまり見ていませんが、おすすめはありますか？", vi="Dạo này tôi bận nên ít xem, bạn có bộ nào hay muốn gợi ý không?"),
            SpeakingSuggestionItem(ja="『SPY×FAMILY』や『鬼滅の刃』が好きでよく見ます。", vi="Tôi rất thích và hay xem 'SPY×FAMILY' hoặc 'Kimetsu no Yaiba'."),
        ]

    # 3. Câu hỏi về công việc / bận rộn
    if any(k in last_ai for k in ["忙し", "仕事", "会社", "勉強", "お疲れ"]):
        return [
            SpeakingSuggestionItem(ja="はい、最近は仕事が少し忙しいですが、頑張っています！", vi="Vâng, dạo này công việc hơi bận một chút, nhưng tôi vẫn đang cố gắng!"),
            SpeakingSuggestionItem(ja="お疲れ様です！週末はゆっくり休む予定です。", vi="Cảm ơn bạn! Cuối tuần này tôi dự định sẽ nghỉ ngơi thoải mái."),
            SpeakingSuggestionItem(ja="そうですね、でも日本語の勉強はとても楽しいです。", vi="Đúng vậy, nhưng việc học tiếng Nhật thì rất thú vị."),
        ]

    # 4. Khi theo chủ đề: Gọi món / Quán ăn / Nhà hàng
    if any(k in topic_lower for k in ["gọi món", "nhà hàng", "quán ăn", "ăn uống", "restaurant", "food", "注文", "料理"]):
        return [
            SpeakingSuggestionItem(ja="すみません、注文をお願いします。", vi="Xin lỗi, cho tôi gọi món với ạ."),
            SpeakingSuggestionItem(ja="おすすめの料理は何ですか？", vi="Ở quán có món gì ngon gợi ý không ạ?"),
            SpeakingSuggestionItem(ja="これを一つと、お水をいただけますか？", vi="Cho tôi xin một phần món này và một ly nước được không ạ?"),
        ]

    # 5. Khi theo chủ đề: Mua sắm / Siêu thị / Cửa hàng
    if any(k in topic_lower for k in ["mua sắm", "siêu thị", "cửa hàng", "shopping", "買い物", "店"]):
        return [
            SpeakingSuggestionItem(ja="すみません、これはいくらですか？", vi="Xin lỗi, cái này giá bao nhiêu vậy ạ?"),
            SpeakingSuggestionItem(ja="他の色やサイズはありますか？", vi="Món này còn màu hoặc kích cỡ khác không ạ?"),
            SpeakingSuggestionItem(ja="これを試着してもいいですか？", vi="Tôi có thể mặc thử món đồ này được không?"),
        ]

    # 6. Khi theo chủ đề: Du lịch / Khách sạn / Hỏi đường / Ga tàu
    if any(k in topic_lower for k in ["du lịch", "khách sạn", "hỏi đường", "sân bay", "ga", "travel", "hotel", "旅行", "道"]):
        return [
            SpeakingSuggestionItem(ja="すみません、駅への道を教えていただけますか？", vi="Xin lỗi, bạn có thể chỉ đường đến ga giúp tôi được không ạ?"),
            SpeakingSuggestionItem(ja="チェックインをお願いしたいのですが。", vi="Tôi muốn làm thủ tục nhận phòng ạ."),
            SpeakingSuggestionItem(ja="この近くでおすすめの観光地はどこですか？", vi="Gần đây có địa điểm tham quan nào hay không ạ?"),
        ]

    # 7. Khi theo chủ đề: Phỏng vấn xin việc / Part-time / Công sở
    if any(k in topic_lower for k in ["phỏng vấn", "xin việc", "baito", "interview", "面接", "アルバイト"]):
        return [
            SpeakingSuggestionItem(ja="私の強みは責任感があり、粘り強く取り組むところです。", vi="Điểm mạnh của tôi là có trách nhiệm và luôn kiên trì trong công việc."),
            SpeakingSuggestionItem(ja="一生懸命頑張りますので、よろしくお願いいたします。", vi="Tôi sẽ nỗ lực hết sức mình, rất mong nhận được sự giúp đỡ."),
            SpeakingSuggestionItem(ja="実践を通して日本語と業務スキルを磨きたいと考えております。", vi="Tôi muốn thông qua thực tế để trau dồi tiếng Nhật và kỹ năng nghiệp vụ."),
        ]

    # 8. Câu chào hỏi ban đầu (こんにちは、はじめまして、こんばんは)
    if any(k in last_ai for k in ["こんにちは", "はじめまして", "こんばんは", "おはよう"]):
        return [
            SpeakingSuggestionItem(ja="こんにちは！はじめまして、よろしくお願いします。", vi="Xin chào! Rất vui được làm quen, mong được bạn giúp đỡ."),
            SpeakingSuggestionItem(ja="はじめまして！お会いできて嬉しいです。", vi="Rất vui được gặp bạn! Tôi rất vui khi được trò chuyện cùng bạn."),
            SpeakingSuggestionItem(ja="こんにちは！今日はいい天気ですね。", vi="Xin chào! Hôm nay thời tiết đẹp nhỉ."),
        ]

    # 9. Câu hỏi có trợ từ nghi vấn か？
    if "か？" in last_ai or "ですか" in last_ai or "ますか" in last_ai:
        return [
            SpeakingSuggestionItem(ja="はい、そうです。あなたはどうですか？", vi="Vâng, đúng vậy. Còn bạn thì sao?"),
            SpeakingSuggestionItem(ja="いえ、そうではありませんが、興味があります。", vi="Không, không hẳn là như vậy, nhưng tôi rất có hứng thú."),
            SpeakingSuggestionItem(ja="とても面白いですね！詳しく教えてください。", vi="Thú vị quá nhỉ! Bạn có thể kể chi tiết hơn được không?"),
        ]

    # Mặc định tự nhiên theo cấp độ
    if lvl in ["N3", "N2", "N1"]:
        return [
            SpeakingSuggestionItem(ja="なるほど、その通りですね。大変勉強になります！", vi="Ra là vậy, đúng như vậy nhỉ. Tôi học hỏi được rất nhiều!"),
            SpeakingSuggestionItem(ja="恐れ入りますが、もう少し具体的に教えていただけますか？", vi="Xin thứ lỗi, bạn có thể giải thích cụ thể hơn một chút được không ạ?"),
            SpeakingSuggestionItem(ja="私も同感です。あなたのご意見もぜひお聞きしたいです。", vi="Tôi cũng đồng ý như vậy. Rất mong được lắng nghe thêm ý kiến từ bạn."),
        ]

    return [
        SpeakingSuggestionItem(ja="はい、そうですね。とても面白いです！", vi="Vâng, đúng vậy nhỉ. Thú vị thật đấy!"),
        SpeakingSuggestionItem(ja="すみません、もう少し詳しく教えていただけますか？", vi="Xin lỗi, bạn có thể nói rõ hơn một chút được không?"),
        SpeakingSuggestionItem(ja="私もそう思います。あなたはどうですか？", vi="Tôi cũng nghĩ như vậy. Còn bạn thì sao?"),
    ]


@app.post(
    "/api/v1/speaking/suggestions",
    response_model=SpeakingSuggestionsResponse,
    tags=["AI Speaking"],
    dependencies=[Depends(require_user)],  # gọi Gemini → bắt đăng nhập
)
async def get_speaking_suggestions(req: SpeakingSuggestionsRequest):
    """
    Sinh 2-3 gợi ý câu thoại thông minh theo ngữ cảnh hội thoại gần nhất và mục tiêu bài học (Gemini + Local Contextual Engine).
    """
    import asyncio
    api_key = os.environ.get("GEMINI_API_KEY", "").strip()
    model_name = os.environ.get("GEMINI_MODEL", "gemini-3.5-flash-lite")

    last_ai = (req.last_ai_message or "").strip()
    topic = req.scenario_title or "Giao tiếp hàng ngày"
    level = req.jlpt_level or "N4"

    # Gợi ý dự phòng tức thì nếu mất mạng / hết quota
    context_suggestions = _generate_smart_contextual_suggestions(last_ai, topic, level)

    # Ưu tiên số 1: Gọi trực tiếp mô hình AI Gemini để sinh gợi ý linh hoạt thời gian thực
    if api_key and len(api_key) > 10:
        try:
            from google import genai
            from google.genai import types as genai_types

            client = genai.Client(api_key=api_key)
            prompt = f"""
You are an expert Japanese conversation coach in an interactive speaking app.
Generate 3 natural, level-appropriate ({level}) Japanese response options to reply to: "{last_ai or 'こんにちは！'}".
Topic: {topic}

Return ONLY a JSON array of objects with keys "ja" and "vi".
Example:
[
  {{"ja": "はい、さくら大学の学生です。", "vi": "Vâng, tôi là sinh viên trường Sakura."}},
  {{"ja": "そうです、今年入学したばかりです。", "vi": "Đúng vậy, tôi vừa nhập học năm nay."}}
]
"""
            loop = asyncio.get_event_loop()
            response = await asyncio.wait_for(
                loop.run_in_executor(
                    None,
                    lambda: client.models.generate_content(
                        model=model_name,
                        contents=prompt,
                        config=genai_types.GenerateContentConfig(
                            temperature=0.7,
                            response_mime_type="application/json",
                        ),
                    ),
                ),
                timeout=4.0,
            )

            raw_text = (response.text or "").strip()
            if raw_text.startswith("```"):
                raw_text = re.sub(r"^```(?:json)?\s*", "", raw_text)
                raw_text = re.sub(r"\s*```$", "", raw_text)

            data = json.loads(raw_text)
            if isinstance(data, list) and len(data) > 0:
                items = []
                for item in data:
                    ja = item.get("ja", "").strip()
                    vi = item.get("vi", "").strip()
                    if ja:
                        items.append(SpeakingSuggestionItem(ja=ja, vi=vi or "Gợi ý trả lời"))
                if items:
                    return SpeakingSuggestionsResponse(suggestions=items)
        except Exception as e:
            logger.info(f"Gemini suggestions fallback to contextual engine: {e}")

    return SpeakingSuggestionsResponse(suggestions=context_suggestions)




