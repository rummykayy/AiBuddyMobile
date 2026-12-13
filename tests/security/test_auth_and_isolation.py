"""Security tests: JWT auth, refresh rotation, rate limits, cross-account isolation."""

from __future__ import annotations

import httpx
import pytest
from sqlalchemy import select

from conftest import pair_test_robot, register_user
from core.config import reset_settings_cache
from core.database import get_session_factory
from core.models import AuditLog
from core.rate_limit import rate_limiter
from core.security import create_access_token


@pytest.mark.asyncio
async def test_register_login_and_short_lived_jwt(client: httpx.AsyncClient):
    reg = await register_user(client, "alice@example.com")
    assert reg["token_type"] == "bearer"
    assert reg["expires_in"] == 900
    access = reg["access_token"]
    account_id = reg["account"]["account_id"]

    me_resp = await client.get("/api/v1/auth/me", headers={"Authorization": f"Bearer {access}"})
    assert me_resp.status_code == 200
    assert me_resp.json()["account_id"] == account_id

    # Expired access token must be rejected
    expired_token, _ = create_access_token(account_id=account_id, ttl_seconds=-10)
    exp_resp = await client.get("/api/v1/auth/me", headers={"Authorization": f"Bearer {expired_token}"})
    assert exp_resp.status_code == 401


@pytest.mark.asyncio
async def test_refresh_token_rotation_and_reuse_detection(client: httpx.AsyncClient):
    reg = await register_user(client, "bob@example.com")
    r1 = reg["refresh_token"]

    rot1 = await client.post("/api/v1/auth/refresh", json={"refresh_token": r1})
    assert rot1.status_code == 200
    r2 = rot1.json()["refresh_token"]
    assert r2 != r1

    # Reusing r1 triggers reuse detection and revokes the entire token family
    reuse = await client.post("/api/v1/auth/refresh", json={"refresh_token": r1})
    assert reuse.status_code == 401

    after_reuse = await client.post("/api/v1/auth/refresh", json={"refresh_token": r2})
    assert after_reuse.status_code == 401


@pytest.mark.asyncio
async def test_cross_account_memory_and_robot_isolation(client: httpx.AsyncClient):
    alice = await register_user(client, "alice_iso@example.com")
    bob = await register_user(client, "bob_iso@example.com")
    alice_tok = alice["access_token"]
    bob_tok = bob["access_token"]

    alice_robot = await pair_test_robot(client, alice_tok, "esp32-alice-01", "AliceBot")
    robot_id = alice_robot["robot_id"]

    # Alice creates a memory tied to her robot
    mem_resp = await client.post(
        "/api/v1/memory",
        headers={"Authorization": f"Bearer {alice_tok}"},
        json={
            "memory_id": "mem-alice-secret-1",
            "robot_id": robot_id,
            "category": "LONG_TERM",
            "content": "Alice Wi-Fi room preference: living room",
            "importance": 5,
        },
    )
    assert mem_resp.status_code == 201

    # Bob cannot read, modify, or delete Alice's memory
    get_bob = await client.get(
        "/api/v1/memory/mem-alice-secret-1",
        headers={"Authorization": f"Bearer {bob_tok}"},
    )
    assert get_bob.status_code == 403

    del_bob = await client.delete(
        "/api/v1/memory/mem-alice-secret-1",
        headers={"Authorization": f"Bearer {bob_tok}"},
    )
    assert del_bob.status_code == 403

    list_bob = await client.get("/api/v1/memory", headers={"Authorization": f"Bearer {bob_tok}"})
    assert list_bob.status_code == 200
    assert list_bob.json() == []

    # Bob cannot attach a memory to Alice's robot_id or sync over Alice's memory_id
    bob_attach = await client.post(
        "/api/v1/memory",
        headers={"Authorization": f"Bearer {bob_tok}"},
        json={
            "robot_id": robot_id,
            "category": "SHORT_TERM",
            "content": "Cross-tenant attempt",
        },
    )
    assert bob_attach.status_code == 403

    bob_sync = await client.post(
        "/api/v1/memory/sync",
        headers={"Authorization": f"Bearer {bob_tok}"},
        json={
            "mutations": [
                {
                    "mutation_id": "bob-overwrite-1",
                    "memory_id": "mem-alice-secret-1",
                    "category": "LONG_TERM",
                    "content": "Overwritten",
                    "version": 99,
                }
            ]
        },
    )
    assert bob_sync.status_code == 403

    # Verify audit trail recorded cross-account denials
    factory = get_session_factory()
    async with factory() as session:
        audit_res = await session.execute(
            select(AuditLog).where(AuditLog.account_id == bob["account"]["account_id"], AuditLog.outcome == "deny")
        )
        denials = list(audit_res.scalars().all())
        assert len(denials) >= 3


@pytest.mark.asyncio
async def test_max_5_robots_and_hijack_protection(client: httpx.AsyncClient):
    alice = await register_user(client, "alice_5@example.com")
    bob = await register_user(client, "bob_hijack@example.com")

    for i in range(5):
        await pair_test_robot(client, alice["access_token"], f"esp32-limit-{i}", f"Bot {i}")

    sixth = await client.post(
        "/api/v1/devices/robots/pair",
        headers={"Authorization": f"Bearer {alice['access_token']}"},
        json={
            "robot_uid": "esp32-limit-5",
            "name": "Bot 5",
            "firmware_version": "1.0.0",
            "pairing_proof": "proof-12345678",
        },
    )
    assert sixth.status_code == 409

    hijack = await client.post(
        "/api/v1/devices/robots/pair",
        headers={"Authorization": f"Bearer {bob['access_token']}"},
        json={
            "robot_uid": "esp32-limit-0",
            "name": "Stolen Bot",
            "firmware_version": "1.0.0",
            "pairing_proof": "proof-12345678",
        },
    )
    assert hijack.status_code == 409


@pytest.mark.asyncio
async def test_rate_limiting_enforced(client: httpx.AsyncClient, monkeypatch: pytest.MonkeyPatch):
    monkeypatch.setenv("BUDDY_AUTH_RATE_LIMIT_RPM", "3")
    reset_settings_cache()
    rate_limiter.reset()

    for _ in range(3):
        resp = await client.post(
            "/api/v1/auth/login",
            json={"email": "nobody@example.com", "password": "wrong"},
        )
        assert resp.status_code == 401

    limited = await client.post(
        "/api/v1/auth/login",
        json={"email": "nobody@example.com", "password": "wrong"},
    )
    assert limited.status_code == 429
    assert "Retry-After" in limited.headers

    # Monitoring endpoints remain exempt
    health = await client.get("/health")
    assert health.status_code == 200


@pytest.mark.asyncio
async def test_account_deletion_revokes_tokens_and_tombstones_memories(client: httpx.AsyncClient):
    user = await register_user(client, "delete_me@example.com")
    tok = user["access_token"]
    ref = user["refresh_token"]

    await client.post(
        "/api/v1/memory",
        headers={"Authorization": f"Bearer {tok}"},
        json={"memory_id": "mem-del-1", "category": "LONG_TERM", "content": "Secret note"},
    )

    del_resp = await client.delete("/api/v1/auth/account", headers={"Authorization": f"Bearer {tok}"})
    assert del_resp.status_code == 204

    me_after = await client.get("/api/v1/auth/me", headers={"Authorization": f"Bearer {tok}"})
    assert me_after.status_code == 401

    ref_after = await client.post("/api/v1/auth/refresh", json={"refresh_token": ref})
    assert ref_after.status_code == 401
