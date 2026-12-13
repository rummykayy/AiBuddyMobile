"""Shared pytest fixtures for Buddy Cloud backend tests."""

from __future__ import annotations

import base64
import secrets
import sys
from pathlib import Path

import httpx
import pytest
import pytest_asyncio
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from cryptography.hazmat.primitives.serialization import Encoding, NoEncryption, PrivateFormat, PublicFormat

BACKEND_DIR = Path(__file__).resolve().parents[1] / "backend"
if str(BACKEND_DIR) not in sys.path:
    sys.path.insert(0, str(BACKEND_DIR))

from api.main import create_app  # noqa: E402
from core.config import reset_settings_cache  # noqa: E402
from core.database import dispose_db, get_session_factory, init_db  # noqa: E402
from core.module_loader import load_hyphen_submodule  # noqa: E402
from core.rate_limit import rate_limiter  # noqa: E402

model_catalogue_service = load_hyphen_submodule("model-catalogue", "service")


@pytest.fixture()
def ephemeral_admin_secret() -> str:
    return secrets.token_urlsafe(24)


@pytest_asyncio.fixture()
async def test_env(tmp_path: Path, monkeypatch: pytest.MonkeyPatch, ephemeral_admin_secret: str):
    db_file = tmp_path / "buddy_test.db"
    priv = Ed25519PrivateKey.generate()
    priv_b64 = base64.b64encode(
        priv.private_bytes(Encoding.Raw, PrivateFormat.Raw, NoEncryption())
    ).decode("ascii")
    pub_b64 = base64.b64encode(
        priv.public_key().public_bytes(Encoding.Raw, PublicFormat.Raw)
    ).decode("ascii")

    monkeypatch.setenv("BUDDY_ENV", "test")
    monkeypatch.setenv("DATABASE_URL", f"sqlite+aiosqlite:///{db_file.as_posix()}")
    monkeypatch.setenv("BUDDY_JWT_SECRET", secrets.token_urlsafe(48))
    monkeypatch.setenv("BUDDY_ADMIN_SECRET", ephemeral_admin_secret)
    monkeypatch.setenv("BUDDY_MODEL_SIGNING_PRIVATE_KEY", priv_b64)
    monkeypatch.setenv("BUDDY_MODEL_SIGNING_PUBLIC_KEY", pub_b64)
    monkeypatch.setenv("GEMINI_API_KEY", "test-only-server-side-gemini-placeholder")
    monkeypatch.setenv("BUDDY_RATE_LIMIT_RPM", "120")
    monkeypatch.setenv("BUDDY_AUTH_RATE_LIMIT_RPM", "60")

    reset_settings_cache()
    rate_limiter.reset()
    await dispose_db()
    await init_db()

    factory = get_session_factory()
    async with factory() as session:
        await model_catalogue_service.seed_default_catalogue(session)

    yield {
        "admin_secret": ephemeral_admin_secret,
        "public_key_b64": pub_b64,
    }

    await dispose_db()
    reset_settings_cache()
    rate_limiter.reset()


@pytest_asyncio.fixture()
async def client(test_env):
    app = create_app()
    transport = httpx.ASGITransport(app=app)
    async with httpx.AsyncClient(transport=transport, base_url="http://testserver") as ac:
        yield ac


async def register_user(
    client: httpx.AsyncClient,
    email: str,
    password: str = "StrongPass!123",
    display_name: str = "Buddy Tester",
) -> dict:
    resp = await client.post(
        "/api/v1/auth/register",
        json={
            "email": email,
            "password": password,
            "display_name": display_name,
            "device_id": "phone-test-1",
        },
    )
    assert resp.status_code == 201, resp.text
    return resp.json()


async def pair_test_robot(
    client: httpx.AsyncClient,
    access_token: str,
    robot_uid: str,
    name: str = "Buddy Alpha",
) -> dict:
    resp = await client.post(
        "/api/v1/devices/robots/pair",
        headers={"Authorization": f"Bearer {access_token}"},
        json={
            "robot_uid": robot_uid,
            "name": name,
            "firmware_version": "1.2.0",
            "pairing_proof": "hmac-proof-12345678",
        },
    )
    assert resp.status_code == 201, resp.text
    return resp.json()
