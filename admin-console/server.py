#!/usr/bin/env python3
"""
Buddy Mobile AI - Laptop Admin Telemetry & Trace Console
Zero-dependency HTTP + SSE server for real-time ESP32-S3 <-> Phone <-> AI traces.
Run: python server.py [--port 8787] [--esp-host 192.168.18.163] [--esp-port 8765]
"""

from __future__ import annotations

import argparse
import base64
from collections import deque
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import math
import os
from pathlib import Path
import queue
import socket
import struct
import threading
import time
from urllib.parse import parse_qs, urlparse

MAX_TRACES = 1000
STATIC_DIR = Path(__file__).resolve().parent / "static"


class TelemetryStore:
    def __init__(self, esp_host: str, esp_port: int) -> None:
        self._lock = threading.Lock()
        self._traces: deque[dict] = deque(maxlen=MAX_TRACES)
        self._snapshot: dict = {
            "ws_state": "WAITING_FOR_PHONE",
            "ble_state": "UNKNOWN",
            "audio_state": "IDLE",
            "audio_source": "ROBOT_MIC_WIFI",
            "audio_sink": "ROBOT_SPEAKER_WIFI",
            "language": "en-US",
            "web_grounding": True,
            "active_model": "unknown",
            "active_robot_id": None,
            "robot_wifi_rssi": None,
            "robot_battery": None,
            "robot_ai_mode": None,
            "paired_count": 0,
            "last_probe": None,
        }
        self._esp_host = esp_host
        self._esp_port = esp_port
        self._last_mic_wav: bytes | None = None
        self._subscribers: list[queue.Queue[str]] = []

    def add_events(self, events: list[dict], snapshot: dict | None = None) -> None:
        now_ms = int(time.time() * 1000)
        normalized: list[dict] = []
        with self._lock:
            if isinstance(snapshot, dict):
                self._snapshot.update(snapshot)
                self._snapshot["last_phone_seen_ms"] = now_ms
            for ev in events:
                if not isinstance(ev, dict):
                    continue
                item = {
                    "id": ev.get("id") or f"srv-{now_ms}-{len(self._traces)}",
                    "timestamp_ms": ev.get("timestamp_ms") or now_ms,
                    "category": ev.get("category", "SYSTEM"),
                    "level": ev.get("level", "INFO"),
                    "robot_id": ev.get("robot_id"),
                    "title": ev.get("title", ""),
                    "detail": ev.get("detail", ""),
                    "metadata": ev.get("metadata") or {},
                }
                self._traces.append(item)
                normalized.append(item)
            payload = json.dumps({"events": normalized, "snapshot": self._snapshot})
            dead: list[queue.Queue[str]] = []
            for q in self._subscribers:
                try:
                    q.put_nowait(payload)
                except queue.Full:
                    dead.append(q)
            for q in dead:
                if q in self._subscribers:
                    self._subscribers.remove(q)

    def clear(self) -> None:
        with self._lock:
            self._traces.clear()
            payload = json.dumps({"cleared": True, "snapshot": self._snapshot})
            for q in list(self._subscribers):
                try:
                    q.put_nowait(payload)
                except queue.Full:
                    pass

    def subscribe(self) -> queue.Queue[str]:
        q: queue.Queue[str] = queue.Queue(maxsize=128)
        with self._lock:
            self._subscribers.append(q)
        return q

    def unsubscribe(self, q: queue.Queue[str]) -> None:
        with self._lock:
            if q in self._subscribers:
                self._subscribers.remove(q)

    def query(self, category: str = "", level: str = "", search: str = "") -> dict:
        cat_u = category.strip().upper()
        lvl_u = level.strip().upper()
        q_l = search.strip().lower()
        with self._lock:
            rows = list(self._traces)
            snap = dict(self._snapshot)
        if cat_u and cat_u != "ALL":
            rows = [r for r in rows if (r.get("category") or "").upper() == cat_u]
        if lvl_u and lvl_u != "ALL":
            rows = [r for r in rows if (r.get("level") or "").upper() == lvl_u]
        if q_l:
            rows = [
                r
                for r in rows
                if q_l in (r.get("title") or "").lower()
                or q_l in (r.get("detail") or "").lower()
                or q_l in (r.get("robot_id") or "").lower()
            ]
        return {
            "snapshot": snap,
            "traces": rows[-400:],
            "total": len(rows),
            "esp_host": self._esp_host,
            "esp_port": self._esp_port,
            "server_time_iso": datetime.now(timezone.utc).astimezone().isoformat(),
        }


def _ws_send(sock: socket.socket, data: bytes | str, opcode: int = 1) -> None:
    raw = data.encode("utf-8") if isinstance(data, str) else data
    hdr = bytearray([0x80 | opcode])
    n = len(raw)
    if n < 126:
        hdr.append(0x80 | n)
    elif n < 65536:
        hdr.append(0x80 | 126)
        hdr.extend(struct.pack(">H", n))
    else:
        hdr.append(0x80 | 127)
        hdr.extend(struct.pack(">Q", n))
    mask = os.urandom(4)
    hdr.extend(mask)
    masked = bytes(raw[i] ^ mask[i % 4] for i in range(n))
    sock.sendall(bytes(hdr) + masked)


def _ws_recv(sock: socket.socket) -> tuple[int, bytes]:
    def exact(k: int) -> bytes:
        buf = bytearray()
        while len(buf) < k:
            chunk = sock.recv(k - len(buf))
            if not chunk:
                raise EOFError("WebSocket closed")
            buf.extend(chunk)
        return bytes(buf)

    h = exact(2)
    op = h[0] & 0x0F
    n = h[1] & 0x7F
    if n == 126:
        n = struct.unpack(">H", exact(2))[0]
    elif n == 127:
        n = struct.unpack(">Q", exact(8))[0]
    if h[1] & 0x80:
        exact(4)
    return op, exact(n)


def build_wav_bytes(pcm16_bytes: bytes, sample_rate: int = 16000, channels: int = 1) -> bytes:
    data_size = len(pcm16_bytes)
    byte_rate = sample_rate * channels * 2
    block_align = channels * 2
    header = struct.pack(
        "<4sI4s4sIHHIIHH4sI",
        b"RIFF",
        36 + data_size,
        b"WAVE",
        b"fmt ",
        16,
        1,
        channels,
        sample_rate,
        byte_rate,
        block_align,
        16,
        b"data",
        data_size,
    )
    return header + pcm16_bytes


def test_esp32_mic_ws(host: str, port: int, duration_s: float = 2.0) -> tuple[dict, bytes]:
    t0 = time.time()
    s = socket.create_connection((host, port), timeout=4.0)
    try:
        key = base64.b64encode(os.urandom(16)).decode("ascii")
        req = (
            f"GET / HTTP/1.1\r\nHost: {host}:{port}\r\n"
            f"Upgrade: websocket\r\nConnection: Upgrade\r\n"
            f"Sec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n\r\n"
        )
        s.sendall(req.encode("ascii"))
        resp = b""
        while b"\r\n\r\n" not in resp:
            chunk = s.recv(1024)
            if not chunk:
                raise RuntimeError("Handshake failed")
            resp += chunk

        ts = max(1, int(time.time()))
        stream_id = f"admin-mic-{ts}"
        start_msg = {
            "protocol_version": 1,
            "robot_id": "buddy-esp32s3-01",
            "session_id": "laptop-admin-mic",
            "message_id": f"m0-{ts}",
            "sequence": 1,
            "type": "audio.start",
            "timestamp": ts,
            "payload": {
                "stream_id": stream_id,
                "direction": "robot_to_phone",
                "sample_rate_hz": 16000,
                "channels": 1,
                "codec": "pcm16",
            },
        }
        _ws_send(s, json.dumps(start_msg), opcode=1)

        s.settimeout(0.35)
        pcm_buf = bytearray()
        frames = 0
        deadline = time.time() + max(0.5, min(duration_s, 4.0))
        while time.time() < deadline:
            try:
                op, data = _ws_recv(s)
                if op == 2 and len(data) > 16 and data[:2] == b"BD":
                    frames += 1
                    pcm_buf.extend(data[16:])
            except Exception:
                pass

        end_msg = {
            "protocol_version": 1,
            "robot_id": "buddy-esp32s3-01",
            "session_id": "laptop-admin-mic",
            "message_id": f"m1-{ts}",
            "sequence": 2,
            "type": "audio.end",
            "timestamp": ts + 1,
            "payload": {"stream_id": stream_id, "reason": "admin_mic_test"},
        }
        _ws_send(s, json.dumps(end_msg), opcode=1)

        sample_count = len(pcm_buf) // 2
        if sample_count > 0:
            samples = struct.unpack("<" + "h" * sample_count, bytes(pcm_buf[: sample_count * 2]))
            mean_val = sum(samples) / sample_count
            rms = math.sqrt(sum(x * x for x in samples) / sample_count)
            peak_abs = max(abs(x) for x in samples)
        else:
            mean_val = 0.0
            rms = 0.0
            peak_abs = 0

        wav = build_wav_bytes(bytes(pcm_buf))
        res = {
            "ok": frames > 0,
            "host": host,
            "port": port,
            "frames": frames,
            "pcm_bytes": len(pcm_buf),
            "samples": sample_count,
            "duration_ms": int((sample_count / 16000.0) * 1000),
            "dc_mean": round(mean_val, 2),
            "rms": round(rms, 1),
            "peak_abs": int(peak_abs),
            "signal_detected": rms >= 80.0 and peak_abs >= 200,
            "elapsed_ms": int((time.time() - t0) * 1000),
            "wav_url": f"/api/esp32/last-mic.wav?t={int(time.time() * 1000)}" if frames > 0 else None,
        }
        return res, wav
    finally:
        s.close()


def probe_esp32_ws(host: str, port: int, play_tone: bool = False) -> dict:
    t0 = time.time()
    s = socket.create_connection((host, port), timeout=3.5)
    try:
        key = base64.b64encode(os.urandom(16)).decode("ascii")
        req = (
            f"GET / HTTP/1.1\r\nHost: {host}:{port}\r\n"
            f"Upgrade: websocket\r\nConnection: Upgrade\r\n"
            f"Sec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n\r\n"
        )
        s.sendall(req.encode("ascii"))
        resp = b""
        while b"\r\n\r\n" not in resp:
            chunk = s.recv(1024)
            if not chunk:
                raise RuntimeError("Handshake failed")
            resp += chunk
        if b"101" not in resp.split(b"\r\n")[0]:
            raise RuntimeError(f"Unexpected WS response: {resp[:80]!r}")

        ts = max(1, int(time.time()))
        hb = {
            "protocol_version": 1,
            "robot_id": "admin-probe",
            "session_id": "laptop-admin-probe",
            "message_id": f"probe-{ts}",
            "sequence": 1,
            "type": "connection.heartbeat",
            "timestamp": ts,
            "payload": {"client_time_ms": int(time.time() * 1000)},
        }
        _ws_send(s, json.dumps(hb), opcode=1)
        s.settimeout(2.5)
        reply = {}
        deadline = time.time() + 2.5
        while time.time() < deadline:
            op, data = _ws_recv(s)
            if op == 1:
                reply = json.loads(data.decode("utf-8", "replace"))
                break

        if play_tone:
            stream_id = f"admin-tone-{ts}"
            start_msg = {
                "protocol_version": 1,
                "robot_id": "buddy-esp32s3-01",
                "session_id": "laptop-admin-probe",
                "message_id": f"t0-{ts}",
                "sequence": 2,
                "type": "audio.start",
                "timestamp": ts,
                "payload": {"stream_id": stream_id, "direction": "phone_to_robot", "sample_rate_hz": 16000, "channels": 1},
            }
            _ws_send(s, json.dumps(start_msg), opcode=1)
            stream_hash = 0x12345678
            for blk in range(15):
                freq = 523.25 if blk < 7 else 659.25
                pcm = bytearray()
                for i in range(320):
                    val = int(9000 * math.sin(2 * math.pi * freq * ((blk * 320 + i) / 16000.0)))
                    pcm.extend(struct.pack("<h", val))
                flags = 0x01 if blk == 14 else 0x00
                hdr = struct.pack(">2sBBIII", b"BD", 1, flags, stream_hash, blk, blk * 20)
                _ws_send(s, hdr + bytes(pcm), opcode=2)
                time.sleep(0.018)
            end_msg = {
                "protocol_version": 1,
                "robot_id": "buddy-esp32s3-01",
                "session_id": "laptop-admin-probe",
                "message_id": f"t1-{ts}",
                "sequence": 3,
                "type": "audio.end",
                "timestamp": ts + 1,
                "payload": {"stream_id": stream_id, "reason": "admin_probe_chime"},
            }
            _ws_send(s, json.dumps(end_msg), opcode=1)

        rtt_ms = int((time.time() - t0) * 1000)
        return {
            "ok": True,
            "host": host,
            "port": port,
            "rtt_ms": rtt_ms,
            "tone_played": play_tone,
            "robot_id": reply.get("robot_id"),
            "payload": reply.get("payload", {}),
        }
    finally:
        s.close()


def make_handler(store: TelemetryStore):
    class AdminHandler(BaseHTTPRequestHandler):
        def log_message(self, format: str, *args) -> None:
            return

        def _send_cors(self) -> None:
            self.send_header("Access-Control-Allow-Origin", "*")
            self.send_header("Access-Control-Allow-Headers", "Content-Type")
            self.send_header("Access-Control-Allow-Methods", "GET,POST,OPTIONS")

        def _send_json(self, code: int, obj: dict) -> None:
            body = json.dumps(obj).encode("utf-8")
            self.send_response(code)
            self._send_cors()
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(body)

        def do_OPTIONS(self) -> None:
            self.send_response(204)
            self._send_cors()
            self.end_headers()

        def do_GET(self) -> None:
            parsed = urlparse(self.path)
            if parsed.path == "/" or parsed.path == "/index.html":
                html_path = STATIC_DIR / "index.html"
                data = html_path.read_bytes()
                self.send_response(200)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)
                return

            if parsed.path == "/api/esp32/last-mic.wav":
                wav = store._last_mic_wav
                if not wav:
                    self._send_json(404, {"error": "No mic recording captured yet"})
                    return
                self.send_response(200)
                self._send_cors()
                self.send_header("Content-Type", "audio/wav")
                self.send_header("Content-Length", str(len(wav)))
                self.send_header("Connection", "close")
                self.end_headers()
                self.wfile.write(wav)
                return

            if parsed.path == "/api/traces":
                qs = parse_qs(parsed.query)
                res = store.query(
                    category=qs.get("category", [""])[0],
                    level=qs.get("level", [""])[0],
                    search=qs.get("q", [""])[0],
                )
                self._send_json(200, res)
                return

            if parsed.path == "/api/stream":
                self.send_response(200)
                self._send_cors()
                self.send_header("Content-Type", "text/event-stream")
                self.send_header("Cache-Control", "no-cache")
                self.send_header("Connection", "keep-alive")
                self.end_headers()
                q = store.subscribe()
                try:
                    initial = json.dumps({"init": store.query()})
                    self.wfile.write(f"data: {initial}\n\n".encode("utf-8"))
                    self.wfile.flush()
                    while True:
                        try:
                            msg = q.get(timeout=10.0)
                            self.wfile.write(f"data: {msg}\n\n".encode("utf-8"))
                            self.wfile.flush()
                        except queue.Empty:
                            self.wfile.write(b": keepalive\n\n")
                            self.wfile.flush()
                except Exception:
                    pass
                finally:
                    store.unsubscribe(q)
                return

            self._send_json(404, {"error": "Not found"})

        def do_POST(self) -> None:
            parsed = urlparse(self.path)
            length = int(self.headers.get("Content-Length", "0") or 0)
            raw = self.rfile.read(length) if length > 0 else b"{}"
            body = json.loads(raw.decode("utf-8", "replace") or "{}")

            if parsed.path == "/api/esp32/last-mic.wav":
                wav = store._last_mic_wav
                if not wav:
                    self._send_json(404, {"error": "No mic recording captured yet"})
                    return
                self.send_response(200)
                self._send_cors()
                self.send_header("Content-Type", "audio/wav")
                self.send_header("Content-Length", str(len(wav)))
                self.send_header("Connection", "close")
                self.end_headers()
                self.wfile.write(wav)
                return

            if parsed.path == "/api/traces":
                events = body.get("events") or []
                snapshot = body.get("snapshot")
                store.add_events(events, snapshot)
                self._send_json(200, {"ok": True, "ingested": len(events)})
                return

            if parsed.path == "/api/clear":
                store.clear()
                self._send_json(200, {"ok": True})
                return

            if parsed.path == "/api/esp32/mic-test":
                host = str(body.get("host") or store._esp_host)
                port = int(body.get("port") or store._esp_port)
                duration_s = float(body.get("duration_s") or 2.0)
                try:
                    res, wav = test_esp32_mic_ws(host, port, duration_s=duration_s)
                    if res["ok"]:
                        store._last_mic_wav = wav
                    store.add_events(
                        [
                            {
                                "category": "AUDIO_MIC",
                                "level": "INFO" if res["ok"] else "WARN",
                                "robot_id": "buddy-esp32s3-01",
                                "title": "Laptop Admin ESP32 Mic Test " + ("OK" if res["ok"] else "NO FRAMES"),
                                "detail": f"frames={res['frames']} bytes={res['pcm_bytes']} rms={res['rms']} peak={res['peak_abs']} mean={res['dc_mean']}",
                                "metadata": res,
                            }
                        ]
                    )
                    self._send_json(200 if res["ok"] else 502, res)
                except Exception as exc:
                    err = {"ok": False, "host": host, "port": port, "error": str(exc)}
                    store.add_events(
                        [
                            {
                                "category": "AUDIO_MIC",
                                "level": "ERROR",
                                "robot_id": "buddy-esp32s3-01",
                                "title": "Laptop Admin ESP32 Mic Test Failed",
                                "detail": str(exc),
                            }
                        ]
                    )
                    self._send_json(502, err)
                return

            if parsed.path == "/api/esp32/probe":
                host = str(body.get("host") or store._esp_host)
                port = int(body.get("port") or store._esp_port)
                tone = bool(body.get("tone", False))
                try:
                    res = probe_esp32_ws(host, port, play_tone=tone)
                    heap = res.get("payload", {}).get("free_heap_bytes")
                    store.add_events(
                        [
                            {
                                "category": "WS",
                                "level": "INFO",
                                "robot_id": res.get("robot_id") or "buddy-esp32s3-01",
                                "title": "Laptop Admin ESP32 Probe OK" + (" + Tone" if tone else ""),
                                "detail": f"host={host}:{port} rtt={res['rtt_ms']}ms heap={heap}",
                                "metadata": res,
                            }
                        ],
                        {"last_probe": res},
                    )
                    self._send_json(200, res)
                except Exception as exc:
                    err = {"ok": False, "host": host, "port": port, "error": str(exc)}
                    store.add_events(
                        [
                            {
                                "category": "WS",
                                "level": "ERROR",
                                "robot_id": "buddy-esp32s3-01",
                                "title": "Laptop Admin ESP32 Probe Failed",
                                "detail": f"host={host}:{port} err={exc}",
                            }
                        ],
                        {"last_probe": err},
                    )
                    self._send_json(502, err)
                return

            self._send_json(404, {"error": "Not found"})

    return AdminHandler


def main() -> None:
    parser = argparse.ArgumentParser(description="Buddy Mobile AI Admin Telemetry Server")
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=8787)
    parser.add_argument("--esp-host", default="192.168.18.163")
    parser.add_argument("--esp-port", type=int, default=8765)
    args = parser.parse_args()

    store = TelemetryStore(args.esp_host, args.esp_port)
    store.add_events(
        [
            {
                "category": "SYSTEM",
                "level": "INFO",
                "title": "Admin Telemetry Server started",
                "detail": f"Listening on http://0.0.0.0:{args.port} (ESP32 target {args.esp_host}:{args.esp_port})",
            }
        ]
    )
    server = ThreadingHTTPServer((args.host, args.port), make_handler(store))
    print(f"[BuddyAdmin] Dashboard: http://localhost:{args.port}")
    print(f"[BuddyAdmin] Phone trace endpoint: http://<laptop-lan-ip>:{args.port}/api/traces")
    server.serve_forever()


if __name__ == "__main__":
    main()
