"""Cryptographic helpers: password hashing, JWT tokens, and Ed25519 manifest signing."""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import secrets
import uuid
from datetime import datetime, timedelta, timezone
from typing import Any, Optional

import jwt
from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives.asymmetric.ed25519 import (
    Ed25519PrivateKey,
    Ed25519PublicKey,
)

from core.config import get_settings

_PBKDF2_ITERATIONS = 600_000


def hash_password(password: str) -> str:
    salt = secrets.token_bytes(16)
    digest = hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), salt, _PBKDF2_ITERATIONS)
    return f"pbkdf2_sha256${_PBKDF2_ITERATIONS}${base64.b64encode(salt).decode()}${base64.b64encode(digest).decode()}"


def verify_password(password: str, stored_hash: str) -> bool:
    try:
        alg, iter_str, salt_b64, digest_b64 = stored_hash.split("$", 3)
        if alg != "pbkdf2_sha256":
            return False
        iterations = int(iter_str)
        salt = base64.b64decode(salt_b64)
        expected = base64.b64decode(digest_b64)
        candidate = hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), salt, iterations)
        return hmac.compare_digest(candidate, expected)
    except Exception:
        return False


def hash_token(raw_token: str) -> str:
    return hashlib.sha256(raw_token.encode("utf-8")).hexdigest()


def create_access_token(
    account_id: str,
    role: str = "user",
    device_id: Optional[str] = None,
    ttl_seconds: Optional[int] = None,
) -> tuple[str, int]:
    settings = get_settings()
    ttl = ttl_seconds if ttl_seconds is not None else settings.access_token_ttl_seconds
    now = datetime.now(timezone.utc)
    payload: dict[str, Any] = {
        "sub": account_id,
        "type": "access",
        "role": role,
        "iss": settings.jwt_issuer,
        "iat": int(now.timestamp()),
        "exp": int((now + timedelta(seconds=ttl)).timestamp()),
        "jti": str(uuid.uuid4()),
    }
    if device_id:
        payload["device_id"] = device_id
    token = jwt.encode(payload, settings.jwt_secret_key, algorithm=settings.jwt_algorithm)
    return token, ttl


def decode_access_token(token: str) -> dict[str, Any]:
    settings = get_settings()
    payload = jwt.decode(
        token,
        settings.jwt_secret_key,
        algorithms=[settings.jwt_algorithm],
        issuer=settings.jwt_issuer,
    )
    if payload.get("type") != "access":
        raise jwt.InvalidTokenError("Invalid token type")
    return payload


def create_cloud_ai_session_jwt(
    account_id: str,
    robot_id: str,
    session_id: str,
    ttl_seconds: int,
) -> tuple[str, str, datetime]:
    settings = get_settings()
    now = datetime.now(timezone.utc)
    expires_at = now + timedelta(seconds=ttl_seconds)
    jti = str(uuid.uuid4())
    payload = {
        "sub": account_id,
        "robot_id": robot_id,
        "session_id": session_id,
        "type": "cloud_ai_session",
        "iss": settings.jwt_issuer,
        "iat": int(now.timestamp()),
        "exp": int(expires_at.timestamp()),
        "jti": jti,
    }
    token = jwt.encode(payload, settings.jwt_secret_key, algorithm=settings.jwt_algorithm)
    return token, jti, expires_at


def canonical_model_manifest_bytes(
    *,
    model_id: str,
    version: str,
    format: str,
    sha256: str,
    size_bytes: int,
    ram_tier_gb: int,
    max_context_tokens: int,
) -> bytes:
    """Deterministic canonical JSON payload signed by Ed25519 for model verification."""
    payload = {
        "format": format,
        "max_context_tokens": max_context_tokens,
        "model_id": model_id,
        "ram_tier_gb": ram_tier_gb,
        "sha256": sha256.lower(),
        "size_bytes": size_bytes,
        "version": version,
    }
    return json.dumps(payload, separators=(",", ":"), sort_keys=True).encode("utf-8")


def sign_manifest_ed25519(manifest_bytes: bytes, private_key_b64: str) -> str:
    raw = base64.b64decode(private_key_b64)
    key = Ed25519PrivateKey.from_private_bytes(raw)
    sig = key.sign(manifest_bytes)
    return base64.b64encode(sig).decode("ascii")


def verify_manifest_ed25519(manifest_bytes: bytes, signature_b64: str, public_key_b64: str) -> bool:
    try:
        raw_pub = base64.b64decode(public_key_b64)
        pub = Ed25519PublicKey.from_public_bytes(raw_pub)
        sig = base64.b64decode(signature_b64)
        pub.verify(sig, manifest_bytes)
        return True
    except (InvalidSignature, ValueError):
        return False


def verify_admin_secret(provided: Optional[str]) -> bool:
    settings = get_settings()
    if not settings.admin_secret or not provided:
        return False
    return hmac.compare_digest(provided, settings.admin_secret)
