"""Integration tests: Gemini Live session tokens, quota metering, health & metrics."""

from __future__ import annotations

import httpx
import pytest

from conftest import pair_test_robot, register_user


@pytest.mark.asyncio
async def test_cloud_ai_session_token_requires_consent_and_paid_tier(client: httpx.AsyncClient):
    user = await register_user(client, "quota_tier@example.com")
    tok = user["access_token"]
    robot = await pair_test_robot(client, tok, "esp32-quota-1")
    robot_id = robot["robot_id"]

    # Default tier is local_free -> no Cloud AI entitlement
    free_resp = await client.post(
        "/api/v1/cloud-ai/session-token",
        headers={"Authorization": f"Bearer {tok}"},
        json={"robot_id": robot_id, "consent_confirmed": True},
    )
    assert free_resp.status_code == 403

    # Upgrade to cloud_pro
    up = await client.post(
        "/api/v1/subscriptions/plan",
        headers={"Authorization": f"Bearer {tok}"},
        json={"tier": "cloud_pro"},
    )
    assert up.status_code == 200
    assert up.json()["monthly_gemini_seconds_limit"] == 7200

    # Missing explicit consent is rejected even on paid tier
    no_consent = await client.post(
        "/api/v1/cloud-ai/session-token",
        headers={"Authorization": f"Bearer {tok}"},
        json={"robot_id": robot_id, "consent_confirmed": False},
    )
    assert no_consent.status_code == 403

    # Valid consent + paid tier -> issues short-lived token without exposing GEMINI_API_KEY
    ok = await client.post(
        "/api/v1/cloud-ai/session-token",
        headers={"Authorization": f"Bearer {tok}"},
        json={"robot_id": robot_id, "consent_confirmed": True},
    )
    assert ok.status_code == 200, ok.text
    data = ok.json()
    assert data["provider"] == "gemini_live"
    assert data["ttl_seconds"] <= 300
    assert "test-only-server-side-gemini-placeholder" not in ok.text


@pytest.mark.asyncio
async def test_idempotent_usage_events_and_quota_exhaustion(client: httpx.AsyncClient):
    user = await register_user(client, "quota_exhaust@example.com")
    tok = user["access_token"]
    robot1 = await pair_test_robot(client, tok, "esp32-meter-1", "Bot 1")
    robot2 = await pair_test_robot(client, tok, "esp32-meter-2", "Bot 2")

    # memory_plus grants 300 seconds / 60 requests per period
    up = await client.post(
        "/api/v1/subscriptions/plan",
        headers={"Authorization": f"Bearer {tok}"},
        json={"tier": "memory_plus"},
    )
    assert up.status_code == 200

    # Record usage event for robot 1
    ev1 = await client.post(
        "/api/v1/usage/events",
        headers={"Authorization": f"Bearer {tok}"},
        json={
            "robot_id": robot1["robot_id"],
            "session_id": "sess-a",
            "duration_seconds": 200,
            "request_count": 10,
            "audio_input_bytes": 32000,
            "audio_output_bytes": 48000,
            "idempotency_key": "usage-idem-1",
        },
    )
    assert ev1.status_code == 201
    assert ev1.json()["idempotent_replay"] is False

    # Replay same idempotency_key -> no double counting
    ev1_dup = await client.post(
        "/api/v1/usage/events",
        headers={"Authorization": f"Bearer {tok}"},
        json={
            "robot_id": robot1["robot_id"],
            "session_id": "sess-a",
            "duration_seconds": 200,
            "request_count": 10,
            "audio_input_bytes": 32000,
            "audio_output_bytes": 48000,
            "idempotency_key": "usage-idem-1",
        },
    )
    assert ev1_dup.status_code == 201
    assert ev1_dup.json()["idempotent_replay"] is True

    # Record remaining 100s on robot 2 (total 300s == limit)
    ev2 = await client.post(
        "/api/v1/usage/gemini",
        headers={"Authorization": f"Bearer {tok}"},
        json={
            "robot_id": robot2["robot_id"],
            "session_id": "sess-b",
            "duration_seconds": 100,
            "request_count": 5,
            "audio_input_bytes": 16000,
            "audio_output_bytes": 24000,
            "idempotency_key": "usage-idem-2",
        },
    )
    assert ev2.status_code == 201

    summary = await client.get("/api/v1/usage/summary", headers={"Authorization": f"Bearer {tok}"})
    assert summary.status_code == 200
    s = summary.json()
    assert s["total_duration_seconds"] == 300
    assert s["total_requests"] == 15
    assert s["remaining_seconds"] == 0
    assert s["remaining_requests"] == 45
    assert len(s["by_robot"]) == 2

    # Quota exhausted -> new session token denied with 429
    denied = await client.post(
        "/api/v1/cloud-ai/session-token",
        headers={"Authorization": f"Bearer {tok}"},
        json={"robot_id": robot1["robot_id"], "consent_confirmed": True},
    )
    assert denied.status_code == 429


@pytest.mark.asyncio
async def test_health_ready_and_prometheus_metrics(client: httpx.AsyncClient):
    h = await client.get("/health")
    assert h.status_code == 200
    assert h.json()["status"] == "ok"

    r = await client.get("/ready")
    assert r.status_code == 200
    assert r.json()["database"] == "ok"

    m = await client.get("/metrics")
    assert m.status_code == 200
    assert "buddy_http_requests_total" in m.text
