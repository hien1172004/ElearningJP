"""Xác thực JWT của BE ở AI: chữ ký HS512, hạn dùng, quyền ADMIN/TEACHER, cách suy ra key giống Java."""
import base64
import hashlib
import hmac
import json
import time

import pytest
from fastapi import HTTPException
from fastapi.testclient import TestClient

from src import auth

KEY = "test-signer-key-for-ai-auth"


def _b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def make_token(scope="ROLE_USER", exp_offset=3600, key_bytes=None, alg="HS512"):
    """Tạo token giống AuthService.generateToken (nimbus, HS512, base64url không padding)."""
    key_bytes = key_bytes if key_bytes is not None else KEY.encode().ljust(64, b"\0")
    header = _b64url(json.dumps({"alg": alg}).encode())
    payload = _b64url(json.dumps({"sub": "a@gmail.com", "scope": scope, "userId": 6,
                                  "exp": int(time.time()) + exp_offset}).encode())
    sig = _b64url(hmac.new(key_bytes, f"{header}.{payload}".encode(), hashlib.sha512).digest())
    return f"Bearer {header}.{payload}.{sig}"


@pytest.fixture(autouse=True)
def signer_key(monkeypatch):
    monkeypatch.setenv("JWT_SIGNER_KEY", KEY)


def status_of(fn, *args):
    with pytest.raises(HTTPException) as e:
        fn(*args)
    return e.value.status_code


def test_token_hop_le_tra_claims():
    assert auth.require_user(make_token())["userId"] == 6


def test_admin_va_giao_vien_duoc_dung_api_staff():
    assert auth.require_staff(make_token("ROLE_ADMIN ROLE_USER ROLE_TEACHER"))
    assert auth.require_staff(make_token("ROLE_TEACHER ROLE_USER"))


def test_hoc_vien_bi_chan_api_staff():
    assert status_of(auth.require_staff, make_token("ROLE_USER")) == 403


@pytest.mark.parametrize("header", [
    None,
    "",
    "Basic abc",
    "Bearer abc.def",
    "Bearer a.b.c",
    "Bearer ###.###.###",
])
def test_thieu_hoac_hong_token_tra_401(header):
    assert status_of(auth.require_user, header) == 401


def test_token_het_han_tra_401():
    assert status_of(auth.require_user, make_token(exp_offset=-1)) == 401


def test_sai_chu_ky_tra_401():
    assert status_of(auth.require_user, make_token(key_bytes=b"khac".ljust(64, b"\0"))) == 401


def test_sua_payload_nang_quyen_tra_401():
    header, _, sig = make_token("ROLE_USER")[7:].split(".")
    forged = _b64url(json.dumps({"scope": "ROLE_ADMIN", "exp": int(time.time()) + 3600}).encode())
    assert status_of(auth.require_staff, f"Bearer {header}.{forged}.{sig}") == 401


def test_thuat_toan_none_bi_tu_choi():
    assert status_of(auth.require_user, make_token(alg="none")) == 401


def test_key_dang_base64_giai_ma_nhu_java(monkeypatch):
    raw = bytes(range(64))
    monkeypatch.setenv("JWT_SIGNER_KEY", base64.b64encode(raw).decode().rstrip("="))  # Java chấp nhận thiếu '='
    assert auth.require_user(make_token(key_bytes=raw))


def test_chua_cau_hinh_key_tra_503(monkeypatch):
    monkeypatch.delenv("JWT_SIGNER_KEY")
    assert status_of(auth.require_user, make_token()) == 503


def test_route_tach_de_khong_token_tra_401():
    from src.main import app
    client = TestClient(app)
    res = client.post("/api/v1/ai/parse-answer-key", files={"file": ("a.png", b"x", "image/png")})
    assert res.status_code == 401
    res = client.post("/api/v1/ai/parse-answer-key", files={"file": ("a.png", b"x", "image/png")},
                      headers={"Authorization": make_token("ROLE_USER")})
    assert res.status_code == 403
