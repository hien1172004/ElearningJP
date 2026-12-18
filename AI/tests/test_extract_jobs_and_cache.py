"""Tests cho Async Job + Polling, Listening Cache (N5-N1) và non-blocking event loop."""
import time

import pytest
from fastapi.testclient import TestClient

from src import main as ai_main
from tests.test_auth import KEY, make_token


@pytest.fixture(autouse=True)
def setup_env(monkeypatch, tmp_path):
    monkeypatch.setenv("JWT_SIGNER_KEY", KEY)
    monkeypatch.setenv("AI_PUBLIC_URL", "https://elearningjp.click/ai")
    monkeypatch.setattr(ai_main, "LISTENING_CACHE_DIR", tmp_path / "cache")
    monkeypatch.setattr(ai_main, "EXTRACTED_AUDIO_DIR", tmp_path / "audio")
    monkeypatch.setattr(ai_main, "EXTRACTED_IMAGES_DIR", tmp_path / "images")
    (tmp_path / "cache").mkdir(parents=True, exist_ok=True)
    (tmp_path / "audio").mkdir(parents=True, exist_ok=True)
    (tmp_path / "images").mkdir(parents=True, exist_ok=True)
    with ai_main._EXTRACT_JOBS_LOCK:
        ai_main._EXTRACT_JOBS.clear()


def test_async_job_completed_and_stage_progress(monkeypatch):
    def fake_sync(section_type, jlpt_level, pdf_inputs, audio_bytes, audio_filename, answer_bytes, answer_filename, progress_cb=None, force_refresh=False):
        if progress_cb:
            progress_cb("Đang phân tách mốc âm thanh (Whisper)...")
        time.sleep(0.05)
        return {
            "success": True,
            "section_type": section_type,
            "questions": [{"question_number": 1, "mondai_code": "TASK_BASED"}],
            "audio_url": "https://elearningjp.click/ai/static/extracted_audio/test.mp3",
        }

    monkeypatch.setattr(ai_main, "_run_extract_section_sync", fake_sync)
    client = TestClient(ai_main.app)
    headers = {"Authorization": make_token("ROLE_ADMIN ROLE_USER")}

    res = client.post(
        "/api/v1/ai/extract-section/jobs?section_type=LISTENING&jlpt_level=N3",
        headers=headers,
        files={"audio_file": ("n3.mp3", b"fake-mp3-bytes", "audio/mpeg")},
    )
    assert res.status_code == 200
    body = res.json()
    job_id = body["job_id"]
    assert body["status"] == "running"

    # Poll tới khi completed
    final = None
    for _ in range(40):
        poll = client.get(f"/api/v1/ai/extract-section/jobs/{job_id}", headers=headers)
        assert poll.status_code == 200
        data = poll.json()
        if data["status"] == "completed":
            final = data
            break
        time.sleep(0.05)

    assert final is not None
    assert final["result"]["success"] is True
    assert final["result"]["section_type"] == "LISTENING"
    assert len(final["result"]["questions"]) == 1


def test_async_job_failed_reports_error(monkeypatch):
    def fake_fail(*args, **kwargs):
        raise RuntimeError("Lỗi giả lập Gemini")

    monkeypatch.setattr(ai_main, "_run_extract_section_sync", fake_fail)
    client = TestClient(ai_main.app)
    headers = {"Authorization": make_token("ROLE_TEACHER")}

    res = client.post(
        "/api/v1/ai/extract-section/jobs?section_type=VOCABULARY&jlpt_level=N2",
        headers=headers,
        files={"pdf_file": ("n2.pdf", b"%PDF-1.4 fake", "application/pdf")},
    )
    assert res.status_code == 200
    job_id = res.json()["job_id"]

    final = None
    for _ in range(40):
        poll = client.get(f"/api/v1/ai/extract-section/jobs/{job_id}", headers=headers)
        assert poll.status_code == 200
        data = poll.json()
        if data["status"] == "failed":
            final = data
            break
        time.sleep(0.05)

    assert final is not None
    assert "Lỗi giả lập Gemini" in final["error"]


def test_async_job_validation_and_auth():
    client = TestClient(ai_main.app)
    # Không có token -> 401
    r_unauth = client.post("/api/v1/ai/extract-section/jobs?section_type=LISTENING&jlpt_level=N5")
    assert r_unauth.status_code == 401

    # Học viên thường -> 403
    r_forbidden = client.post(
        "/api/v1/ai/extract-section/jobs?section_type=LISTENING&jlpt_level=N5",
        headers={"Authorization": make_token("ROLE_USER")},
    )
    assert r_forbidden.status_code == 403

    # Thiếu cả audio & pdf cho LISTENING -> 400
    staff_headers = {"Authorization": make_token("ROLE_ADMIN")}
    r_bad = client.post(
        "/api/v1/ai/extract-section/jobs?section_type=LISTENING&jlpt_level=N5",
        headers=staff_headers,
    )
    assert r_bad.status_code == 400

    # GET job không có token -> 401; học viên -> 403
    assert client.get("/api/v1/ai/extract-section/jobs/any-id").status_code == 401
    assert client.get(
        "/api/v1/ai/extract-section/jobs/any-id",
        headers={"Authorization": make_token("ROLE_USER")},
    ).status_code == 403

    # Job không tồn tại -> 404
    r_missing = client.get("/api/v1/ai/extract-section/jobs/nonexistent-id", headers=staff_headers)
    assert r_missing.status_code == 404


def test_sanitize_audio_filename_and_cache_url_validation():
    safe = ai_main._sanitize_audio_filename("../../sondra-merged (2)#?.MP3")
    assert safe.startswith("audio_")
    assert safe.endswith(".mp3")
    assert ".." not in safe and "/" not in safe and "\\" not in safe and " " not in safe

    # Reject path traversal and mismatched host in cache asset check
    assert ai_main._cached_listening_assets_valid({
        "audio_url": "https://elearningjp.click/ai/static/extracted_audio/../secret.mp3",
        "questions": [{"question_number": 1}],
    }) is False
    assert ai_main._cached_listening_assets_valid({
        "audio_url": "http://localhost:8000/static/extracted_audio/a.mp3",
        "questions": [{"question_number": 1}],
    }) is False


@pytest.mark.parametrize("level", ["N5", "N4", "N3", "N2", "N1"])
def test_listening_cache_roundtrip_and_asset_validation(level):
    audio_file = ai_main.EXTRACTED_AUDIO_DIR / f"q_{level}_1.mp3"
    img_file = ai_main.EXTRACTED_IMAGES_DIR / f"img_{level}_1.png"
    audio_file.write_bytes(b"mp3")
    img_file.write_bytes(b"png")

    key = ai_main._compute_listening_cache_key(
        jlpt_level=level,
        audio_bytes=f"audio-{level}".encode(),
        pdf_inputs=[(f"{level}.pdf", f"pdf-{level}".encode())],
        answer_bytes=b"ans",
    )
    payload = {
        "success": True,
        "section_type": "LISTENING",
        "audio_url": f"https://elearningjp.click/ai/static/extracted_audio/{audio_file.name}",
        "questions": [
            {
                "question_number": 1,
                "audio_url": f"https://elearningjp.click/ai/static/extracted_audio/{audio_file.name}",
                "image_url": f"https://elearningjp.click/ai/static/extracted_images/{img_file.name}",
                "options": [{"option_key": 1, "option_image_url": f"https://elearningjp.click/ai/static/extracted_images/{img_file.name}"}],
            }
        ],
    }

    ai_main._save_listening_cache(key, payload)
    loaded = ai_main._load_listening_cache(key)
    assert loaded is not None
    assert loaded["questions"][0]["question_number"] == 1

    # Xóa file ảnh trên đĩa -> cache phải tự coi là không hợp lệ (miss)
    img_file.unlink()
    assert ai_main._load_listening_cache(key) is None


def test_static_image_and_poll_stay_responsive_while_extract_job_runs(monkeypatch):
    import threading
    from pathlib import Path
    release = threading.Event()
    started = threading.Event()

    def slow_sync(*args, **kwargs):
        started.set()
        release.wait(timeout=3.0)
        return {"success": True, "section_type": "LISTENING", "questions": []}

    monkeypatch.setattr(ai_main, "_run_extract_section_sync", slow_sync)
    # Tạo 1 ảnh tĩnh thật trong thư mục đang mount /static/extracted_images
    real_img_dir = Path(ai_main.__file__).resolve().parent.parent / "extracted_images"
    real_img_dir.mkdir(parents=True, exist_ok=True)
    probe_img = real_img_dir / "_probe_nonblocking_test.png"
    probe_img.write_bytes(b"\x89PNG\r\n\x1a\n")

    try:
        client = TestClient(ai_main.app)
        headers = {"Authorization": make_token("ROLE_ADMIN")}

        res = client.post(
            "/api/v1/ai/extract-section/jobs?section_type=LISTENING&jlpt_level=N4",
            headers=headers,
            files={"audio_file": ("n4.mp3", b"fake-mp3", "audio/mpeg")},
        )
        assert res.status_code == 200
        job_id = res.json()["job_id"]
        assert started.wait(timeout=2.0)

        # Trong khi job trích xuất đang chạy nặng trong worker thread, ảnh tĩnh và poll vẫn trả về tức thì (< 1s)
        t0 = time.monotonic()
        img_res = client.get(f"/static/extracted_images/{probe_img.name}")
        poll_res = client.get(f"/api/v1/ai/extract-section/jobs/{job_id}", headers=headers)
        elapsed = time.monotonic() - t0
        assert img_res.status_code == 200
        assert poll_res.status_code == 200
        assert poll_res.json()["status"] == "running"
        assert elapsed < 1.0

        release.set()
        for _ in range(40):
            poll = client.get(f"/api/v1/ai/extract-section/jobs/{job_id}", headers=headers)
            if poll.json()["status"] == "completed":
                break
            time.sleep(0.05)
        assert poll.json()["status"] == "completed"
    finally:
        if probe_img.exists():
            probe_img.unlink()


def test_gemini_fallback_stops_when_max_total_seconds_exceeded():
    import threading
    from src.exam.gemini_parser import GeminiExamParser

    parser = GeminiExamParser.__new__(GeminiExamParser)
    parser._model_name = "gemini-3-flash-preview"
    parser._fallback_models = ["gemini-3.8-flash", "gemini-3.7-flash", "gemini-3.6-flash"]
    parser._preferred_model = None
    parser._preferred_by_tier = {"heavy": None, "light": None}
    parser._dead_models = set()
    parser._no_thinking_level_models = set()
    parser._cooldown_models = {}
    parser._rate_lock = threading.Lock()
    parser._last_request_time = 0.0
    parser._min_request_interval = 0.0

    called = []

    class _Slow504Models:
        def generate_content(self, model, contents, config):
            called.append(model)
            time.sleep(0.06)
            raise RuntimeError("504 DEADLINE_EXCEEDED")

    parser._client = type("Client", (), {"models": _Slow504Models()})()
    parser._audio_client = parser._client

    with pytest.raises(RuntimeError, match="504"):
        parser._generate_with_fallback(
            contents=[],
            config=None,
            tier="heavy",
            use_audio_client=True,
            max_total_seconds=0.05,
        )
    # Chỉ thử đúng model đầu tiên rồi ngắt ngay khi vượt trần 0.05s, không thử tiếp 3 model còn lại
    assert called == ["gemini-3-flash-preview"]


def test_quiet_polling_access_log_filter():
    import logging

    flt = ai_main._QuietPollingAccessFilter()
    make_rec = lambda method, path, status: logging.LogRecord(
        name="uvicorn.access",
        level=logging.INFO,
        pathname="",
        lineno=0,
        msg='%s - "%s %s HTTP/%s" %d',
        args=("172.18.0.7:1234", method, path, "1.1", status),
        exc_info=None,
    )

    assert flt.filter(make_rec("GET", "/health", 200)) is False
    assert flt.filter(make_rec("GET", "/api/v1/ai/extract-section/jobs/abc123", 200)) is False
    # Lỗi 404/500 và POST tạo job vẫn phải log bình thường
    assert flt.filter(make_rec("GET", "/api/v1/ai/extract-section/jobs/abc123", 404)) is True
    assert flt.filter(make_rec("GET", "/health", 500)) is True
    assert flt.filter(make_rec("POST", "/api/v1/ai/extract-section/jobs", 200)) is True
