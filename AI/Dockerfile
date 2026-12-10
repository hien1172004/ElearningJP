FROM python:3.11-slim

# Cài đặt ffmpeg (cho Whisper/xử lý audio) và curl (cho healthcheck)
RUN apt-get update && apt-get install -y --no-install-recommends \
    ffmpeg \
    curl \
    && rm -rf /var/lib/apt/lists/*

# Tạo user non-root UID 1000 và cấp quyền thư mục làm việc trước khi đổi USER
RUN useradd -m -u 1000 user && \
    mkdir -p /home/user/app/extracted_images \
             /home/user/app/extracted_audio/tts_cache \
             /home/user/app/cache/exam_extractions \
             /home/user/.cache/huggingface && \
    chown -R user:user /home/user

USER user

ENV HOME=/home/user \
    PATH="/home/user/.local/bin:$PATH" \
    HF_HOME=/home/user/.cache/huggingface \
    XDG_CACHE_HOME=/home/user/.cache \
    PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    PORT=7860

WORKDIR /home/user/app

# Cài Python dependencies trước để tận dụng Docker layer cache
COPY --chown=user:user requirements.txt ./
RUN pip install --no-cache-dir --upgrade pip && \
    pip install --no-cache-dir -r requirements.txt && \
    python -c "from rapidocr import RapidOCR, LangRec; RapidOCR(params={'Rec.lang_type': LangRec.JAPAN})"

# Copy mã nguồn, mô hình nhận dạng chữ viết tay và dữ liệu KanjiVG
COPY --chown=user:user src ./src
COPY --chown=user:user models ./models
COPY --chown=user:user data ./data

EXPOSE 7860

HEALTHCHECK --interval=30s --timeout=10s --start-period=60s --retries=3 \
    CMD curl -fsS "http://localhost:${PORT:-7860}/health" || exit 1

CMD ["sh", "-c", "exec uvicorn src.main:app --host 0.0.0.0 --port ${PORT:-7860}"]
