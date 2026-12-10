import io
import logging
import re
import threading
from typing import Any, Dict, List

from PIL import Image, ImageOps

logger = logging.getLogger("kanji_ai")

MAX_OCR_IMAGE_BYTES = 5 * 1024 * 1024  # 5 MB
MAX_OCR_PIXELS = 25_000_000  # 25 MP — chặn decompression bomb trước khi decode full RAM
MAX_OCR_DIMENSION = 2000

# Nhóm ký tự tiếng Nhật tổng quát (Kanji, dấu lặp 々, Hiragana, Katakana, dấu kéo dài ー)
_JP_CHAR_RE = re.compile(r"[\u3040-\u309F\u30A0-\u30FF\u4E00-\u9FFF\u3400-\u4DBF\u3005ー]+")
_HAS_REAL_JP_LETTER_RE = re.compile(r"[\u3040-\u309F\u30A0-\u30FF\u4E00-\u9FFF\u3400-\u4DBF]")
_KANJI_COMPOUND_RE = re.compile(r"[\u4E00-\u9FFF\u3400-\u4DBF][\u4E00-\u9FFF\u3400-\u4DBF\u3005]+")
_KATAKANA_WORD_RE = re.compile(r"[\u30A0-\u30FF][\u30A0-\u30FFー]+")
_SINGLE_KANJI_RE = re.compile(r"[\u4E00-\u9FFF\u3400-\u4DBF]")


# Token từ vựng theo đúng thứ tự xuất hiện: cụm Kanji ghép (gồm 々) | từ Katakana (gồm ー)
_WORD_TOKEN_RE = re.compile(
    r"[\u4E00-\u9FFF\u3400-\u4DBF][\u4E00-\u9FFF\u3400-\u4DBF\u3005]+"
    r"|[\u30A0-\u30FF][\u30A0-\u30FFー]+"
)


def extract_japanese_candidates(lines: List[str], max_items: int = 40) -> List[str]:
    """
    Trích xuất tổng quát các từ/cụm/Kanji tiếng Nhật theo ĐÚNG THỨ TỰ ĐỌC (trên → dưới, trái → phải),
    lọc bỏ chữ Latin/tiếng Việt/số/dấu câu.
    - Mỗi đoạn ngắn (<= 8 ký tự) hoặc từ ghép Kanji / Katakana được xuất đúng vị trí trong dòng.
    - Nếu còn chỗ trống, bổ sung thêm các chữ Kanji đơn lẻ (cũng theo đúng thứ tự xuất hiện).
    """
    candidates: List[str] = []
    seen = set()

    def add(item: str) -> None:
        # Chỉ bỏ dấu ー/々 nếu đứng lẻ ở đầu chuỗi; giữ nguyên ở cuối vì từ thật có 時々, 人々, コーヒー
        cleaned = item.strip().lstrip("ー々")
        if not cleaned or not _HAS_REAL_JP_LETTER_RE.search(cleaned):
            return
        if cleaned in seen or len(candidates) >= max_items:
            return
        seen.add(cleaned)
        candidates.append(cleaned)

    # 1. Duyệt 1 lượt đúng thứ tự đọc (trên -> dưới, trái -> phải)
    for line in lines:
        for seg_match in _JP_CHAR_RE.finditer(line):
            seg = seg_match.group(0)
            word_tokens = [m.group(0) for m in _WORD_TOKEN_RE.finditer(seg)]
            if len(seg) <= 8:
                # Cụm ngắn (vd 今, いま, すぐ, もうすぐ, 最近, 図書館): giữ nguyên cụm trước
                add(seg)
                for tok in word_tokens:
                    add(tok)
            elif word_tokens:
                # Cụm dài (câu trong đoạn văn): trích các từ ghép Kanji / Katakana đúng thứ tự trái -> phải
                for tok in word_tokens:
                    add(tok)
            elif len(seg) <= 24:
                # Cụm dài thuần Hiragana không có Kanji/Katakana
                add(seg)

    # 2. Bổ sung từng chữ Kanji đơn lẻ (theo đúng thứ tự xuất hiện) nếu vẫn còn chỗ
    for line in lines:
        for ch in _SINGLE_KANJI_RE.findall(line):
            add(ch)

    return candidates


def _flatten_to_rgb(img: Image.Image) -> Image.Image:
    """Ghép ảnh có kênh trong suốt (PNG alpha) lên nền trắng để chữ tối không bị mất trên nền đen."""
    if img.mode in ("RGBA", "LA") or (img.mode == "P" and "transparency" in img.info):
        rgba = img.convert("RGBA")
        background = Image.new("RGBA", rgba.size, (255, 255, 255, 255))
        return Image.alpha_composite(background, rgba).convert("RGB")
    if img.mode != "RGB":
        return img.convert("RGB")
    return img


class JapaneseOcrService:
    """Singleton OCR tiếng Nhật 100% offline dùng RapidOCR (ONNX Runtime, LangRec.JAPAN)."""

    _instance = None
    _lock = threading.Lock()

    def __init__(self) -> None:
        from rapidocr import LangRec, RapidOCR

        logger.info("⏳ Đang khởi tạo RapidOCR tiếng Nhật (ONNX offline)...")
        self._engine = RapidOCR(params={"Rec.lang_type": LangRec.JAPAN})
        self._infer_lock = threading.Lock()
        logger.info("✅ RapidOCR tiếng Nhật sẵn sàng!")

    @classmethod
    def get_instance(cls) -> "JapaneseOcrService":
        if cls._instance is None:
            with cls._lock:
                if cls._instance is None:
                    cls._instance = cls()
        return cls._instance

    def recognize_bytes(self, image_bytes: bytes) -> Dict[str, Any]:
        if not image_bytes:
            raise ValueError("Ảnh tải lên bị rỗng.")
        if len(image_bytes) > MAX_OCR_IMAGE_BYTES:
            raise OverflowError("Ảnh vượt quá giới hạn 5MB.")

        try:
            with Image.open(io.BytesIO(image_bytes)) as opened:
                if opened.width * opened.height > MAX_OCR_PIXELS:
                    raise OverflowError("Độ phân giải ảnh quá lớn (tối đa 25MP).")
                # Tự động xoay đúng chiều ảnh chụp từ điện thoại theo EXIF
                img = ImageOps.exif_transpose(opened)
                img = _flatten_to_rgb(img)
                if max(img.size) > MAX_OCR_DIMENSION:
                    img.thumbnail((MAX_OCR_DIMENSION, MAX_OCR_DIMENSION), Image.Resampling.LANCZOS)
                # Copy ra ảnh độc lập sau khi đóng file buffer; truyền PIL.Image để RapidOCR tự chuyển RGB->BGR chuẩn
                prepared_img = img.copy()
        except OverflowError:
            raise
        except Exception as exc:
            raise ValueError(f"Không thể đọc file ảnh: {exc}") from exc

        # RapidOCR mutates preprocess_op bên trong TextDetector mỗi lần gọi -> cần lock chống race giữa nhiều request
        with self._infer_lock:
            output = self._engine(prepared_img)

        txts = list(getattr(output, "txts", None) or [])
        scores = list(getattr(output, "scores", None) or [])

        lines: List[Dict[str, Any]] = []
        raw_texts: List[str] = []
        for idx, text in enumerate(txts):
            cleaned = str(text).strip()
            if not cleaned:
                continue
            conf = float(scores[idx]) if idx < len(scores) and scores[idx] is not None else 0.0
            # Bỏ qua kết quả nhiễu độ tin cậy quá thấp (< 0.5)
            if conf < 0.5:
                continue
            raw_texts.append(cleaned)
            lines.append({
                "text": cleaned,
                "confidence": round(conf, 4),
            })

        candidates = extract_japanese_candidates(raw_texts)
        jp_lines = [t for t in raw_texts if _JP_CHAR_RE.search(t)]
        full_text = "\n".join(jp_lines)
        return {
            "success": True,
            "full_text": full_text,
            "lines": lines,
            "candidates": candidates,
            "message": "Nhận diện thành công" if candidates else "Không phát hiện chữ tiếng Nhật trong ảnh",
        }
