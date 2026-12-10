"""
URL công khai của các file tĩnh (ảnh/audio trích xuất từ đề thi) mà AI trả về cho client.

Các URL này được lưu vào DB khi giáo viên lưu đề, nên phải trỏ đúng domain thật khi deploy.
Đọc biến môi trường tại thời điểm gọi (không đọc lúc import) để không phụ thuộc thứ tự load_dotenv.

- AI_PUBLIC_URL: địa chỉ công khai của AI service (cùng tên biến với .env.prod / docker-compose.prod.yml),
  vd https://yourdomain.com/ai
- APP_IMAGE_BASE_URL: (tùy chọn) ghi đè riêng đường dẫn ảnh, giữ tương thích cấu hình cũ
"""

import os

DEFAULT_PUBLIC_BASE_URL = "http://localhost:8000"


def public_base_url() -> str:
    return (os.environ.get("AI_PUBLIC_URL") or "").strip().rstrip("/") or DEFAULT_PUBLIC_BASE_URL


def image_base_url() -> str:
    override = (os.environ.get("APP_IMAGE_BASE_URL") or "").strip().rstrip("/")
    return override or f"{public_base_url()}/static/extracted_images"


def audio_base_url() -> str:
    return f"{public_base_url()}/static/extracted_audio"


def image_url(filename: str) -> str:
    return f"{image_base_url()}/{filename}"


def audio_url(filename: str) -> str:
    return f"{audio_base_url()}/{filename}"
