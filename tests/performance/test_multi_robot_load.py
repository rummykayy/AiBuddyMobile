"""Phase 10 performance & isolation load test: 5 concurrent mock Buddy robots + FastAPI."""

from __future__ import annotations

import asyncio
import json
import sys
import time
from pathlib import Path

import httpx
import pytest
import websockets

from conftest import pair_test_robot, register_user

MOCK_ROBOT_DIR = Path(__file__).resolve().parents[2] / "firmware-integration" / "mock-robot"
if str(MOCK_ROBOT_DIR) not in sys.path:
    sys.path.insert(0, str(MOCK_ROBOT_DIR))

from mock_buddy_robot import (  # noqa: E402
    MockRobotState,
    decode_binary_audio,
    encode_binary_audio,
    handle_client,
    make_envelope,
)


async def _drive_robot_session(
    *,
    index: int,
    port: int,
    robot_uid: str,
    robot_id: str,
    access_token: str,
    client: httpx.AsyncClient,
) -> float:
    t0 = time.perf_counter()
    session_id = f"load-sess-{index}"
    context_marker = f"secret-ctx-robot-{index}"

    async with websockets.connect(f"ws://127.0.0.1:{port}") as ws:
        # 1. Start session with mock ESP32-S3 robot
        await ws.send(
            make_envelope(
                robot_uid,
                session_id,
                "session.start",
                1,
                {"supported_versions": [1], "client_id": "load-harness", "auth_token": "tok"},
            )
        )
        status_msg = json.loads(await ws.recv())
        assert status_msg["type"] == "robot.status"

        # 2. Send allowlisted command + safety stop
        await ws.send(
            make_envelope(
                robot_uid,
                session_id,
                "robot.command",
                2,
                {"action": "nod", "duration_ms": 250, "speed": 0.5, "priority": "normal"},
            )
        )
        ack1 = json.loads(await ws.recv())
        assert ack1["type"] == "robot.ack"

        # 3. Binary audio duplex frame roundtrip
        pcm = bytes([index + 1]) * 320
        await ws.send(encode_binary_audio(stream_hash=100 + index, sequence=1, timestamp_ms=20, payload=pcm, flags=1))
        echoed = await ws.recv()
        hdr, echoed_pcm = decode_binary_audio(echoed)
        assert hdr["sequence"] == 1
        assert echoed_pcm == pcm

    # 4. Sync isolated memory + request Cloud AI token + meter usage on FastAPI backend
    sync_resp = await client.post(
        "/api/v1/memory/sync",
        headers={"Authorization": f"Bearer {access_token}"},
        json={
            "mutations": [
                {
                    "mutation_id": f"load-mut-{index}",
                    "memory_id": f"mem-load-{index}",
                    "robot_id": robot_id,
                    "category": "SHORT_TERM",
                    "content": f"Robot {index} private memory: {context_marker}",
                    "version": 1,
                }
            ]
        },
    )
    assert sync_resp.status_code == 200, sync_resp.text

    tok_resp = await client.post(
        "/api/v1/cloud-ai/session-token",
        headers={"Authorization": f"Bearer {access_token}"},
        json={"robot_id": robot_id, "consent_confirmed": True},
    )
    assert tok_resp.status_code == 200, tok_resp.text

    usage_resp = await client.post(
        "/api/v1/usage/events",
        headers={"Authorization": f"Bearer {access_token}"},
        json={
            "robot_id": robot_id,
            "session_id": session_id,
            "duration_seconds": 15 + index,
            "request_count": 2,
            "audio_input_bytes": 6400,
            "audio_output_bytes": 9600,
            "idempotency_key": f"load-usage-{index}",
        },
    )
    assert usage_resp.status_code == 201, usage_resp.text

    return time.perf_counter() - t0


@pytest.mark.asyncio
async def test_five_concurrent_robots_load_and_zero_context_leakage(client: httpx.AsyncClient):
    user = await register_user(client, "multi_robot_load@example.com")
    tok = user["access_token"]

    # Upgrade to cloud_pro so all 5 robots can request Cloud AI session tokens concurrently
    sub_resp = await client.post(
        "/api/v1/subscriptions/plan",
        headers={"Authorization": f"Bearer {tok}"},
        json={"tier": "cloud_pro"},
    )
    assert sub_resp.status_code == 200

    robots: list[dict] = []
    states: list[MockRobotState] = []
    servers = []
    ports: list[int] = []

    try:
        for i in range(5):
            uid = f"buddy-load-s3-{i}"
            paired = await pair_test_robot(client, tok, uid, f"Buddy Load {i}")
            robots.append(paired)
            state = MockRobotState(robot_id=uid)
            states.append(state)
            srv = await websockets.serve(lambda ws, st=state: handle_client(ws, st), "127.0.0.1", 0)
            servers.append(srv)
            ports.append(srv.sockets[0].getsockname()[1])

        latencies = await asyncio.gather(
            *[
                _drive_robot_session(
                    index=i,
                    port=ports[i],
                    robot_uid=robots[i]["robot_uid"],
                    robot_id=robots[i]["robot_id"],
                    access_token=tok,
                    client=client,
                )
                for i in range(5)
            ]
        )

        assert len(latencies) == 5
        assert max(latencies) < 10.0

        # Verify each mock robot state independently received its command and audio frame
        for i, state in enumerate(states):
            assert len(state.received_commands) == 1
            assert state.received_commands[0]["action"] == "nod"
            assert state.received_audio_frames == 1

        # Verify ZERO cross-robot context leakage in Buddy Cloud memory queries
        for i, robot in enumerate(robots):
            mem_resp = await client.get(
                f"/api/v1/memory?robot_id={robot['robot_id']}",
                headers={"Authorization": f"Bearer {tok}"},
            )
            assert mem_resp.status_code == 200
            items = mem_resp.json()
            assert len(items) == 1
            assert items[0]["memory_id"] == f"mem-load-{i}"
            assert f"secret-ctx-robot-{i}" in items[0]["content"]
            for other in range(5):
                if other != i:
                    assert f"secret-ctx-robot-{other}" not in items[0]["content"]

        # Verify per-robot usage metering aggregation across all 5 robots
        summary = await client.get("/api/v1/usage/summary", headers={"Authorization": f"Bearer {tok}"})
        assert summary.status_code == 200
        s_data = summary.json()
        assert len(s_data["by_robot"]) == 5
        assert s_data["total_duration_seconds"] == sum(15 + i for i in range(5))
        assert s_data["total_requests"] == 10
    finally:
        for srv in servers:
            srv.close()
            await srv.wait_closed()
