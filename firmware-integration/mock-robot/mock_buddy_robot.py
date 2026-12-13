"""
Mock ESP32-S3 Mini Robot (SIMULATED DEVELOPMENT & TEST SERVER ONLY).

Implements the Buddy Wi-Fi WebSocket Protocol v1 envelope, allowlisted motor safety
guards, duplicate message suppression, heartbeat responses, and 16-byte binary
audio frame round-tripping so Android connectivity can be tested locally without
hardware or Play Store deployment.
"""

from __future__ import annotations

import argparse
import asyncio
import json
import struct
import time
import uuid
from dataclasses import dataclass, field
from typing import Any, Set

import websockets
from websockets.server import ServerConnection

BINARY_MAGIC = 0x4244  # "BD"
BINARY_HEADER_FMT = ">HBBIII"
BINARY_HEADER_SIZE = struct.calcsize(BINARY_HEADER_FMT)
ALLOWLISTED_ACTIONS: Set[str] = {
    "stop",
    "forward",
    "backward",
    "turn_left",
    "turn_right",
    "nod",
    "shake_head",
    "idle",
}


@dataclass
class MockRobotState:
    robot_id: str = "buddy-mock-s3-001"
    firmware_version: str = "0.1.0-mock"
    battery_percent: int = 88
    ai_mode: str = "esp32_offline"
    safety_stop_active: bool = False
    seen_message_ids: Set[str] = field(default_factory=set)
    outbound_seq: int = 1
    received_commands: list[dict[str, Any]] = field(default_factory=list)
    received_audio_frames: int = 0

    def next_seq(self) -> int:
        seq = self.outbound_seq
        self.outbound_seq += 1
        return seq


def decode_binary_audio(data: bytes) -> tuple[dict[str, int], bytes]:
    if len(data) < BINARY_HEADER_SIZE:
        raise ValueError(f"Binary audio frame too short: {len(data)}")
    magic, version, flags, stream_hash, seq, ts_ms = struct.unpack(
        BINARY_HEADER_FMT, data[:BINARY_HEADER_SIZE]
    )
    if magic != BINARY_MAGIC or version != 1:
        raise ValueError(f"Invalid binary header magic={magic:#x} version={version}")
    return (
        {
            "version": version,
            "flags": flags,
            "stream_id_hash": stream_hash,
            "sequence": seq,
            "timestamp_ms": ts_ms,
        },
        data[BINARY_HEADER_SIZE:],
    )


def encode_binary_audio(
    stream_hash: int, sequence: int, timestamp_ms: int, payload: bytes, flags: int = 0
) -> bytes:
    header = struct.pack(
        BINARY_HEADER_FMT,
        BINARY_MAGIC,
        1,
        flags,
        stream_hash & 0xFFFFFFFF,
        sequence & 0xFFFFFFFF,
        timestamp_ms & 0xFFFFFFFF,
    )
    return header + payload


def make_envelope(
    robot_id: str, session_id: str, msg_type: str, sequence: int, payload: dict[str, Any]
) -> str:
    return json.dumps(
        {
            "protocol_version": 1,
            "robot_id": robot_id,
            "session_id": session_id,
            "message_id": str(uuid.uuid4()),
            "sequence": sequence,
            "type": msg_type,
            "timestamp": int(time.time()),
            "payload": payload,
        }
    )


async def handle_client(ws: ServerConnection, state: MockRobotState) -> None:
    session_id = "unauthenticated"
    async for raw in ws:
        if isinstance(raw, bytes):
            header, pcm = decode_binary_audio(raw)
            state.received_audio_frames += 1
            # Echo a short acknowledgment frame back to validate binary duplex streaming
            echo = encode_binary_audio(
                stream_hash=header["stream_id_hash"],
                sequence=header["sequence"],
                timestamp_ms=header["timestamp_ms"],
                payload=pcm,
                flags=header["flags"],
            )
            await ws.send(echo)
            continue

        env = json.loads(raw)
        if env.get("protocol_version") != 1:
            await ws.send(
                make_envelope(
                    state.robot_id,
                    session_id,
                    "robot.error",
                    state.next_seq(),
                    {"code": "UNSUPPORTED_VERSION", "message": "Only v1 supported", "recoverable": False},
                )
            )
            continue

        msg_id = env.get("message_id", "")
        if not msg_id or msg_id in state.seen_message_ids:
            # Duplicate protection: silently drop or report duplicate
            continue
        state.seen_message_ids.add(msg_id)

        msg_type = env.get("type", "")
        payload = env.get("payload", {})

        if msg_type == "session.start":
            session_id = env.get("session_id", "mock-session")
            state.ai_mode = "android_primary"
            await ws.send(
                make_envelope(
                    state.robot_id,
                    session_id,
                    "robot.status",
                    state.next_seq(),
                    {
                        "battery_percent": state.battery_percent,
                        "wifi_rssi": -45,
                        "ai_mode": state.ai_mode,
                        "firmware_version": state.firmware_version,
                        "safety_stop_active": state.safety_stop_active,
                    },
                )
            )
        elif msg_type == "session.end":
            state.ai_mode = "esp32_offline"
        elif msg_type == "connection.heartbeat":
            await ws.send(
                make_envelope(
                    state.robot_id,
                    session_id,
                    "connection.heartbeat",
                    state.next_seq(),
                    {"uptime_ms": int(time.monotonic() * 1000), "free_heap_bytes": 195000},
                )
            )
        elif msg_type == "robot.command":
            action = payload.get("action", "")
            if action not in ALLOWLISTED_ACTIONS:
                await ws.send(
                    make_envelope(
                        state.robot_id,
                        session_id,
                        "robot.error",
                        state.next_seq(),
                        {
                            "code": "COMMAND_REJECTED",
                            "message": f"Action '{action}' is not allowlisted",
                            "recoverable": True,
                        },
                    )
                )
                continue

            if action == "stop":
                state.safety_stop_active = True
            else:
                state.safety_stop_active = False

            state.received_commands.append(payload)
            await ws.send(
                make_envelope(
                    state.robot_id,
                    session_id,
                    "robot.ack",
                    state.next_seq(),
                    {
                        "acked_message_id": msg_id,
                        "acked_sequence": env.get("sequence", 0),
                        "status": "ok",
                        "detail": f"Executed mock action: {action}",
                    },
                )
            )


async def run_mock_server(host: str, port: int, robot_id: str) -> None:
    state = MockRobotState(robot_id=robot_id)
    print(f"[MockRobot] Listening on ws://{host}:{port} (robot_id={robot_id})")
    async with websockets.serve(lambda ws: handle_client(ws, state), host, port):
        await asyncio.Future()


def main() -> None:
    parser = argparse.ArgumentParser(description="Mock Buddy ESP32-S3 Mini WebSocket Robot")
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--robot-id", default="buddy-mock-s3-001")
    args = parser.parse_args()
    asyncio.run(run_mock_server(args.host, args.port, args.robot_id))


if __name__ == "__main__":
    main()
