"""
Xác thực JWT do BE cấp cho các API tốn Gemini / CPU.

BE ký token HS512 bằng JWT_SIGNER_KEY (AuthService.generateToken); AI dùng chung key nên tự verify được,
không cần gọi BE. Giới hạn: AI không đọc blacklist Redis → token đã logout / tài khoản vừa bị khóa
vẫn dùng được ở AI tới khi hết hạn access token (tối đa valid-duration, mặc định 1 giờ).
"""
import base64
import binascii
import hashlib
import hmac
import json
import os
import time
from typing import Optional

from fastapi import Header, HTTPException

STAFF_ROLES = {"ROLE_ADMIN", "ROLE_TEACHER"}


def _signer_key() -> bytes:
    raw = os.environ.get("JWT_SIGNER_KEY", "")
    if not raw:
        raise HTTPException(status_code=503, detail="Dịch vụ AI chưa cấu hình JWT_SIGNER_KEY")
    # Phải giống AuthService.getSignerKey (Java): thử Base64 (Java không bắt buộc dấu '=' cuối),
    # lỗi thì dùng bytes UTF-8; thiếu 64 byte thì đệm 0 (Arrays.copyOf)
    try:
        key = base64.b64decode(raw + "=" * (-len(raw) % 4), validate=True)
    except (binascii.Error, ValueError):
        key = raw.encode("utf-8")
    return key.ljust(64, b"\0")


def _b64url(part: str) -> bytes:
    return base64.urlsafe_b64decode(part + "=" * (-len(part) % 4))


def decode_token(authorization: Optional[str]) -> dict:
    """Verify chữ ký HS512 + hạn dùng, trả claims. Sai bất kỳ điểm nào → 401."""
    if not authorization or not authorization.startswith("Bearer "):
        raise HTTPException(status_code=401, detail="Bạn cần đăng nhập để dùng chức năng này")
    key = _signer_key()
    invalid = HTTPException(status_code=401, detail="Phiên đăng nhập không hợp lệ hoặc đã hết hạn")
    try:
        header_b64, payload_b64, signature_b64 = authorization[7:].strip().split(".")
        header = json.loads(_b64url(header_b64))
        claims = json.loads(_b64url(payload_b64))
        signature = _b64url(signature_b64)
    except (ValueError, binascii.Error):  # sai số phần, base64 hỏng, JSON hỏng
        raise invalid
    if not isinstance(header, dict) or not isinstance(claims, dict) or header.get("alg") != "HS512":
        raise invalid
    expected = hmac.new(key, f"{header_b64}.{payload_b64}".encode("ascii"), hashlib.sha512).digest()
    if not hmac.compare_digest(signature, expected):
        raise invalid
    exp = claims.get("exp")
    if not isinstance(exp, (int, float)) or exp <= time.time():
        raise invalid
    return claims


def require_user(authorization: Optional[str] = Header(None)) -> dict:
    """Bất kỳ ai đã đăng nhập."""
    return decode_token(authorization)


def require_staff(authorization: Optional[str] = Header(None)) -> dict:
    """ADMIN hoặc TEACHER — khớp @PreAuthorize của AdminExamController bên BE."""
    claims = decode_token(authorization)
    if not STAFF_ROLES & set(str(claims.get("scope", "")).split()):
        raise HTTPException(status_code=403, detail="Chỉ quản trị viên hoặc giáo viên được dùng chức năng này")
    return claims
