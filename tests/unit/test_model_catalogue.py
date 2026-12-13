"""Unit/API tests for signed model catalogue metadata and presigned download URLs."""

from __future__ import annotations

import httpx
import pytest

from conftest import register_user
from core.security import verify_manifest_ed25519


@pytest.mark.asyncio
async def test_catalogue_returns_verifiable_ed25519_signatures(client: httpx.AsyncClient, test_env):
    resp = await client.get("/api/v1/models/catalogue")
    assert resp.status_code == 200, resp.text
    data = resp.json()
    assert len(data["models"]) >= 3
    pub_b64 = data["public_key_b64"]
    assert pub_b64 == test_env["public_key_b64"]

    for model in data["models"]:
        assert model["signature_alg"] == "Ed25519"
        manifest_bytes = model["canonical_manifest"].encode("utf-8")
        assert verify_manifest_ed25519(manifest_bytes, model["signature_b64"], pub_b64)
        # Tampered manifest must fail Ed25519 verification
        assert not verify_manifest_ed25519(b"tampered" + manifest_bytes, model["signature_b64"], pub_b64)


@pytest.mark.asyncio
async def test_catalogue_ram_tier_filtering(client: httpx.AsyncClient):
    low_ram = await client.get("/api/v1/models/catalogue?ram_gb=4")
    assert low_ram.status_code == 200
    ids_4gb = [m["model_id"] for m in low_ram.json()["models"]]
    assert "qwen2.5-0.5b-instruct-q4_k_m" in ids_4gb
    assert "qwen2.5-3b-instruct-q4_k_m" not in ids_4gb

    high_ram = await client.get("/api/v1/models/catalogue?ram_gb=8")
    assert high_ram.status_code == 200
    ids_8gb = [m["model_id"] for m in high_ram.json()["models"]]
    assert "qwen2.5-3b-instruct-q4_k_m" in ids_8gb


@pytest.mark.asyncio
async def test_download_url_requires_auth_and_returns_signature_metadata(client: httpx.AsyncClient):
    unauth = await client.get("/api/v1/models/qwen2.5-0.5b-instruct-q4_k_m/download-url")
    assert unauth.status_code == 401

    user = await register_user(client, "models@example.com")
    auth = await client.get(
        "/api/v1/models/qwen2.5-0.5b-instruct-q4_k_m/download-url",
        headers={"Authorization": f"Bearer {user['access_token']}"},
    )
    assert auth.status_code == 200, auth.text
    payload = auth.json()
    assert payload["sha256"] == "a" * 64
    assert payload["signature_alg"] == "Ed25519"
    assert verify_manifest_ed25519(
        payload["canonical_manifest"].encode("utf-8"),
        payload["signature_b64"],
        payload["public_key_b64"],
    )


@pytest.mark.asyncio
async def test_admin_publish_requires_env_secret(client: httpx.AsyncClient, test_env):
    body = {
        "model_id": "qwen2.5-1b-custom-q4",
        "name": "Qwen 2.5 1B Custom",
        "version": "1.0.1",
        "format": "gguf",
        "ram_tier_gb": 6,
        "min_ram_gb": 6,
        "max_context_tokens": 2048,
        "size_bytes": 650_000_000,
        "sha256": "d" * 64,
        "object_key": "qwen/qwen2.5-1b-custom-q4.gguf",
        "license_name": "Apache-2.0",
    }

    denied = await client.post("/api/v1/models/catalogue", json=body)
    assert denied.status_code == 403

    wrong = await client.post(
        "/api/v1/models/catalogue",
        headers={"X-Admin-Secret": "wrong-secret"},
        json=body,
    )
    assert wrong.status_code == 403

    ok = await client.post(
        "/api/v1/models/catalogue",
        headers={"X-Admin-Secret": test_env["admin_secret"]},
        json=body,
    )
    assert ok.status_code == 201, ok.text
    published = ok.json()
    assert verify_manifest_ed25519(
        published["canonical_manifest"].encode("utf-8"),
        published["signature_b64"],
        published["public_key_b64"],
    )
