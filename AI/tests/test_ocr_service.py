import io
from fastapi.testclient import TestClient
from PIL import Image, ImageDraw, ImageFont

from src.main import app
from src.ocr_service import MAX_OCR_IMAGE_BYTES, extract_japanese_candidates


def _render_japanese_png(lines: list[str]) -> bytes:
    img = Image.new("RGB", (640, 200), "white")
    draw = ImageDraw.Draw(img)
    font = None
    for path in (
        r"C:\Windows\Fonts\meiryo.ttc",
        r"C:\Windows\Fonts\msgothic.ttc",
        r"C:\Windows\Fonts\YuGothR.ttc",
        "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc",
    ):
        try:
            font = ImageFont.truetype(path, 46)
            break
        except Exception:
            continue
    y = 28
    for line in lines:
        draw.text((28, y), line, fill="black", font=font)
        y += 72
    buf = io.BytesIO()
    img.save(buf, format="PNG")
    return buf.getvalue()


def test_extract_japanese_candidates_prioritizes_phrases_and_kanji():
    candidates = extract_japanese_candidates(["日本語の勉強", "図書館へ行きます"])
    assert "日本語の勉強" in candidates
    assert "日本語" in candidates
    assert "勉強" in candidates
    assert "図書館" in candidates
    assert "日" in candidates


def test_extract_japanese_candidates_filters_out_vietnamese_and_numbers():
    candidates = extract_japanese_candidates([
        "No.", "Phótù", "Hiragana", "1", "今", "いま", "Bâygiò", "2", "すぐ", "3", "もうすぐ",
    ])
    assert candidates == ["今", "いま", "すぐ", "もうすぐ"]


def test_extract_japanese_candidates_handles_iteration_mark_and_punctuation():
    candidates = extract_japanese_candidates([
        "時々、人々と話す",
        "今 (いま) / コンピュータ",
        "ーー",
    ])
    assert "時々" in candidates
    assert "人々" in candidates
    assert "今" in candidates
    assert "いま" in candidates
    assert "コンピュータ" in candidates
    assert "今いま" not in candidates
    assert "ーー" not in candidates


def test_ocr_endpoint_rejects_non_image():
    client = TestClient(app)
    res = client.post("/api/v1/ocr/image", files={"file": ("note.txt", b"hello", "text/plain")})
    assert res.status_code == 400


def test_ocr_endpoint_rejects_oversized_image():
    client = TestClient(app)
    oversized = b"\x89PNG" + b"0" * (MAX_OCR_IMAGE_BYTES + 10)
    res = client.post("/api/v1/ocr/image", files={"file": ("big.png", oversized, "image/png")})
    assert res.status_code == 413


def test_ocr_endpoint_recognizes_japanese_image():
    client = TestClient(app)
    png_bytes = _render_japanese_png(["日本語の勉強", "図書館"])
    res = client.post("/api/v1/ocr/image", files={"file": ("jp.png", png_bytes, "image/png")})
    assert res.status_code == 200
    data = res.json()
    assert data["success"] is True
    assert "日本語" in data["full_text"] or "図書館" in data["full_text"]
    assert len(data["candidates"]) > 0
