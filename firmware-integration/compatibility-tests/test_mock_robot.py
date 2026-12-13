import asyncio
import json
import sys
import uuid
from pathlib import Path

import pytest
import websockets

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "mock-robot"))
from mock_buddy_robot import (  # noqa: E402
    MockRobotState,
    decode_binary_audio,
    encode_binary_audio,
    handle_client,
    make_envelope,
)


@pytest.mark.asyncio
async def test_mock_robot_session_command_safety_and_binary_audio():
    state = MockRobotState(robot_id="buddy-sim-test")
    async with websockets.serve(lambda ws: handle_client(ws, state), "127.0.0.1", 0) as server:
        port = server.sockets[0].getsockname()[1]
        async with websockets.connect(f"ws://127.0.0.1:{port}") as ws:
            # 1. session.start -> receives robot.status
            await ws.send(
                make_envelope(
                    "buddy-sim-test",
                    "sess-1",
                    "session.start",
                    1,
                    {"supported_versions": [1], "client_id": "test-phone", "auth_token": "tok"},
                )
            )
            status = json.loads(await ws.recv())
            assert status["type"] == "robot.status"
            assert status["payload"]["ai_mode"] == "android_primary"

            # 2. Allowlisted command -> receives robot.ack
            cmd_env = make_envelope(
                "buddy-sim-test",
                "sess-1",
                "robot.command",
                2,
                {"action": "stop", "duration_ms": 0, "speed": 0.0, "priority": "safety"},
            )
            await ws.send(cmd_env)
            ack = json.loads(await ws.recv())
            assert ack["type"] == "robot.ack"
            assert ack["payload"]["status"] == "ok"
            assert state.safety_stop_active is True

            # 3. Duplicate message_id -> ignored (no duplicate execution)
            await ws.send(cmd_env)

            # 4. Disallowlisted command -> receives robot.error
            await ws.send(
                make_envelope(
                    "buddy-sim-test",
                    "sess-1",
                    "robot.command",
                    3,
                    {"action": "raw_gpio_hack", "duration_ms": 0, "speed": 1.0, "priority": "normal"},
                )
            )
            err = json.loads(await ws.recv())
            assert err["type"] == "robot.error"
            assert err["payload"]["code"] == "COMMAND_REJECTED"
            assert len(state.received_commands) == 1

            # 5. Binary audio frame roundtrip
            pcm = b"\x01\x02\x03\x04" * 80
            frame = encode_binary_audio(stream_hash=42, sequence=7, timestamp_ms=140, payload=pcm, flags=1)
            await ws.send(frame)
            echoed = await ws.recv()
            header, echoed_pcm = decode_binary_audio(echoed)
            assert header["sequence"] == 7
            assert header["flags"] == 1
            assert echoed_pcm == pcm
            assert state.received_audio_frames == 1
