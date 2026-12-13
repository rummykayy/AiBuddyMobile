"""Phase 10 security tests: JWT replay/tampering, rate-limit abuse, signature tampering, isolation."""

from __future__ import annotations

import base64
import json

import httpx
import pytest

from conftest import pair_test_robot, register_user
from core.config import reset_settings_cache
from core.rate_limit import rate_limiter
from core.security import (
    create_access_token,
    create_cloud_ai_session_jwt,
    verify_manifest_ed25519,
)


@pytest.mark.asyncio
async def test_expired_and_tampered_jwt_rejected(client: httpx.AsyncClient):
    user = await register_user(client, "jwt_abuse@example.com")
    account_id = user["account"]["account_id"]
    valid_token = user["access_token"]

    # 1. Expired access token rejected across protected endpoints
    expired_token, _ = create_access_token(account_id=account_id, ttl_seconds=-30)
    for path in ("/api/v1/auth/me", "/api/v1/memory", "/api/v1/devices/robots"):
        resp = await client.get(path, headers={"Authorization": f"Bearer {expired_token}"})
        assert resp.status_code == 401

    # 2. Tampered signature rejected
    parts = valid_token.split(".")
    tampered_sig = parts[2][:-4] + ("AAAA" if parts[2][-4:] != "AAAA" else "BBBB")
    tampered_token = f"{parts[0]}.{parts[1]}.{tampered_sig}"
    resp_tampered = await client.get("/api/v1/auth/me", headers={"Authorization": f"Bearer {tampered_token}"})
    assert resp_tampered.status_code == 401

    # 3. Wrong token type (cloud_ai_session JWT used as user Bearer token) rejected
    cloud_tok, _, _ = create_cloud_ai_session_jwt(
        account_id=account_id,
        robot_id="rob-x",
        session_id="sess-x",
        ttl_seconds=120,
    )
    resp_wrong_type = await client.get("/api/v1/auth/me", headers={"Authorization": f"Bearer {cloud_tok}"})
    assert resp_wrong_type.status_code == 401


@pytest.mark.asyncio
async def test_rate_limiting_abuse_protection(client: httpx.AsyncClient, monkeypatch: pytest.MonkeyPatch):
    user = await register_user(client, "rl_abuse@example.com")
    tok = user["access_token"]

    monkeypatch.setenv("BUDDY_RATE_LIMIT_RPM", "4")
    reset_settings_cache()
    rate_limiter.reset()

    for _ in range(4):
        ok = await client.get("/api/v1/memory", headers={"Authorization": f"Bearer {tok}"})
        assert ok.status_code == 200

    blocked = await client.get("/api/v1/memory", headers={"Authorization": f"Bearer {tok}"})
    assert blocked.status_code == 429
    assert blocked.json()["code"] == "RATE_LIMIT_EXCEEDED"
    assert int(blocked.headers["Retry-After"]) >= 1
    assert blocked.headers["X-RateLimit-Remaining"] == "0"

    metrics = await client.get("/metrics")
    assert metrics.status_code == 200
    assert "buddy_rate_limit_rejections_total" in metrics.text


@pytest.mark.asyncio
async def test_invalid_model_signature_metadata_rejected(client: httpx.AsyncClient, test_env):
    forged_sig = base64.b64encode(b"\x00" * 64).decode("ascii")
    bad_publish = await client.post(
        "/api/v1/models/catalogue",
        headers={"X-Admin-Secret": test_env["admin_secret"]},
        json={
            "model_id": "qwen2.5-forged-q4",
            "name": "Forged Model",
            "version": "1.0.0",
            "format": "gguf",
            "ram_tier_gb": 4,
            "min_ram_gb": 4,
            "max_context_tokens": 1024,
            "size_bytes": 123456,
            "sha256": "f" * 64,
            "object_key": "qwen/forged.gguf",
            "signature_b64": forged_sig,
            "license_name": "Apache-2.0",
        },
    )
    assert bad_publish.status_code == 400

    # Verify client-side check detects tampered sha256 in canonical manifest
    cat = await client.get("/api/v1/models/catalogue")
    assert cat.status_code == 200
    data = cat.json()
    first = data["models"][0]
    pub_b64 = data["public_key_b64"]
    manifest_obj = json.loads(first["canonical_manifest"])
    manifest_obj["sha256"] = "0" * 64
    tampered_bytes = json.dumps(manifest_obj, separators=(",", ":"), sort_keys=True).encode("utf-8")
    assert not verify_manifest_ed25519(tampered_bytes, first["signature_b64"], pub_b64)


@pytest.mark.asyncio
async def test_cross_robot_and_cross_account_isolation(client: httpx.AsyncClient):
    alice = await register_user(client, "alice_multi@example.com")
    bob = await register_user(client, "bob_multi@example.com")
    alice_tok = alice["access_token"]
    bob_tok = bob["access_token"]

    r1 = await pair_test_robot(client, alice_tok, "esp32-a1", "Alice Bot 1")
    r2 = await pair_test_robot(client, alice_tok, "esp32-a2", "Alice Bot 2")
    r1_id, r2_id = r1["robot_id"], r2["robot_id"]

    await client.post(
        "/api/v1/memory",
        headers={"Authorization": f"Bearer {alice_tok}"},
        json={"memory_id": "m-r1", "robot_id": r1_id, "category": "SHORT_TERM", "content": "Bot1 only secret"},
    )
    await client.post(
        "/api/v1/memory",
        headers={"Authorization": f"Bearer {alice_tok}"},
        json={"memory_id": "m-r2", "robot_id": r2_id, "category": "SHORT_TERM", "content": "Bot2 only secret"},
    )

    # Same account: per-robot queries isolate Bot 1 vs Bot 2 contexts
    list_r1 = await client.get(f"/api/v1/memory?robot_id={r1_id}", headers={"Authorization": f"Bearer {alice_tok}"})
    assert list_r1.status_code == 200
    assert [m["memory_id"] for m in list_r1.json()] == ["m-r1"]

    changes_r2 = await client.get(
        f"/api/v1/memory/changes?since_revision=0&robot_id={r2_id}",
        headers={"Authorization": f"Bearer {alice_tok}"},
    )
    assert changes_r2.status_code == 200
    assert [m["memory_id"] for m in changes_r2.json()["changes"]] == ["m-r2"]

    # Cross-account: Bob is denied access to Alice's robot across all endpoints
    for method, url, body in [
        ("GET", f"/api/v1/devices/robots/{r1_id}", None),
        ("GET", f"/api/v1/memory?robot_id={r1_id}", None),
        ("GET", f"/api/v1/memory/changes?since_revision=0&robot_id={r1_id}", None),
        ("GET", f"/api/v1/usage/summary?robot_id={r1_id}", None),
        ("POST", "/api/v1/cloud-ai/session-token", {"robot_id": r1_id, "consent_confirmed": True}),
    ]:
        if method == "GET":
            res = await client.get(url, headers={"Authorization": f"Bearer {bob_tok}"})
        else:
            res = await client.post(url, headers={"Authorization": f"Bearer {bob_tok}"}, json=body)
        assert res.status_code == 403, f"Expected 403 for {method} {url}, got {res.status_code}"
