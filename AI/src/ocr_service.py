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

# Nhóm ký tự tiếng Nhật (Kanji, Hiragana, Katakana, dấu kéo dài ー)
_JP_CHAR_RE = re.compile(r"[\u3040-\u309F\u30A0-\u30FF\u4E00-\u9FFF\u3400-\u4DBFー]+")
_KANJI_COMPOUND_RE = re.compile(r"[\u4E00-\u9FFF\u3400-\u4DBF]{2,}")
_KATAKANA_WORD_RE = re.compile(r"[\u30A0-\u30FFー]{2,}")
_SINGLE_KANJI_RE = re.compile(r"[\u4E00-\u9FFF\u3400-\u4DBF]")


def extract_japanese_candidates(lines: List[str], max_items: int = 24) -> List[str]:
    """
    Tách danh sách từ/cụm/Kanji gợi ý để người dùng bấm 1 chạm tra từ điển:
    Ưu tiên: từng dòng gốc -> cụm Kanji ghép & từ Katakana -> cụm tiếng Nhật -> từng Kanji đơn.
    """
    candidates: List[str] = []
    seen = set()

    def add(item: str) -> None:
        cleaned = item.strip()
        if not cleaned or cleaned in seen or len(candidates) >= max_items:
            return
        seen.add(cleaned)
        candidates.append(cleaned)

    # 1. Từng dòng OCR ngắn gọn (<= 24 ký tự) — tiện tra cả cụm/câu ngắn
    for line in lines:
        cleaned = re.sub(r"\s+", "", line).strip()
        if cleaned and len(cleaned) <= 24:
            add(cleaned)

    # 2. Cụm Kanji ghép (vd 日本語, 図書館) và từ Katakana (vd コンピュータ)
    for line in lines:
        for m in _KANJI_COMPOUND_RE.findall(line):
            add(m)
        for m in _KATAKANA_WORD_RE.findall(line):
            add(m)

    # 3. Các đoạn tiếng Nhật liền mạch (bỏ dấu câu / khoảng trắng)
    for line in lines:
        for m in _JP_CHAR_RE.findall(line):
            if len(m) >= 2:
                add(m)

    # 4. Từng chữ Kanji đơn lẻ để tiện tra mục Kanji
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
            raw_texts.append(cleaned)
            lines.append({
                "text": cleaned,
                "confidence": round(conf, 4),
            })

        full_text = "\n".join(raw_texts)
        candidates = extract_japanese_candidates(raw_texts)
        return {
            "success": True,
            "full_text": full_text,
            "lines": lines,
            "candidates": candidates,
            "message": "Nhận diện thành công" if raw_texts else "Không phát hiện chữ tiếng Nhật trong ảnh",
        }
