#!/usr/bin/env python3
"""
MAVI AI - Laptop Admin Telemetry, Car Remote & USB/Wi-Fi ESP32-S3-N16R8 Console
Zero-dependency HTTP + SSE server for real-time ESP32-S3-N16R8 <-> Phone <-> AI traces,
live WebSocket robot control, audio benching, OTA hooks, and USB-Serial CLI bridging.

Run: python server.py [--port 8787] [--esp-host buddy-esp32s3-01.local] [--esp-port 8765] [--com-port COM10]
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
import re
import socket
import struct
import subprocess
import threading
import time
import uuid
from urllib.parse import parse_qs, urlparse

MAX_TRACES = 1000
STATIC_DIR = Path(__file__).resolve().parent / "static"


def get_laptop_lan_ips() -> list[str]:
    ips: list[str] = []
    try:
        hostname = socket.gethostname()
        for info in socket.getaddrinfo(hostname, None, socket.AF_INET):
            ip = info[4][0]
            if not ip.startswith("127.") and not ip.startswith("169.254.") and ip not in ips:
                ips.append(ip)
    except Exception:
        pass
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("8.8.8.8", 80))
            primary = s.getsockname()[0]
            if primary and not primary.startswith("127.") and primary not in ips:
                ips.insert(0, primary)
    except Exception:
        pass
    return ips or ["127.0.0.1"]


def list_serial_ports() -> list[str]:
    if os.name == "nt":
        try:
            proc = subprocess.run(
                ["powershell", "-NoProfile", "-Command", "[System.IO.Ports.SerialPort]::GetPortNames()"],
                capture_output=True,
                text=True,
                timeout=3.0,
            )
            if proc.returncode == 0:
                return sorted([ln.strip() for ln in proc.stdout.splitlines() if ln.strip()])
        except Exception:
            pass
    else:
        devs = sorted(
            [f"/dev/{name}" for name in os.listdir("/dev") if name.startswith(("ttyUSB", "ttyACM"))]
        )
        return devs
    return []


_serial_busy = threading.Lock()


def run_serial_cli_command(port_name: str, command: str, baud: int = 115200, wait_s: float = 0.75) -> dict:
    # Never queue movement behind a slow probe or retry a timed-out motor command.
    if not _serial_busy.acquire(blocking=False):
        return {"ok": False, "error": "USB busy. Command not sent."}
    try:
        result = _serial_exchange(port_name, command, baud, wait_s)
        if result.get("ok") and not result.get("output"):
            return {"ok": False, "error": "No ESP32 response. Command unconfirmed."}
        if "denied" in result.get("error", "").lower():
            return {"ok": False, "error": "USB port unavailable. Close other serial monitors and check access."}
        return result
    finally:
        _serial_busy.release()


def _serial_exchange(port_name: str, command: str, baud: int, wait_s: float) -> dict:
    port_name = (port_name or "").strip()
    command = (command or "").strip()
    if not port_name:
        return {"ok": False, "error": "Serial port is required (e.g., COM10)"}
    if not command:
        return {"ok": False, "error": "Command must not be empty"}

    # Try pyserial if installed, otherwise use .NET SerialPort on Windows cleanly
    try:
        import serial  # type: ignore

        with serial.Serial(port_name, baud, timeout=wait_s, write_timeout=1.2) as ser:
            ser.dtr = True
            time.sleep(0.2)
            ser.reset_input_buffer()
            ser.write((command + "\n").encode("utf-8"))
            ser.flush()
            time.sleep(wait_s)
            raw = ser.read_all() or b""
            output = raw.decode("utf-8", errors="replace").strip()
            return {"ok": True, "port": port_name, "command": command, "output": output}
    except ImportError:
        pass
    except Exception as exc:
        return {"ok": False, "port": port_name, "command": command, "error": str(exc)}

    if os.name != "nt":
        return {"ok": False, "port": port_name, "command": command, "error": "pyserial not installed"}

    safe_port = port_name.replace("'", "''")
    b64_cmd = base64.b64encode((command + "\n").encode("utf-8")).decode("ascii")
    wait_ms = max(250, min(int(wait_s * 1000), 4000))
    ps_script = (
        "$ErrorActionPreference = 'Stop';"
        f"$sp = New-Object System.IO.Ports.SerialPort('{safe_port}', {baud}, 'None', 8, 'One');"
        f"$sp.ReadTimeout = 1200; $sp.WriteTimeout = 1200; $sp.DtrEnable = $true; $sp.Open();"
        f"try {{ Start-Sleep -Milliseconds 200; $sp.DiscardInBuffer(); "
        f"$bytes = [Convert]::FromBase64String('{b64_cmd}'); $sp.Write($bytes, 0, $bytes.Length); "
        f"Start-Sleep -Milliseconds {wait_ms}; Write-Output $sp.ReadExisting() }} finally {{ $sp.Close() }}"
    )
    try:
        proc = subprocess.run(
            ["powershell", "-NoProfile", "-Command", ps_script],
            capture_output=True,
            text=True,
            timeout=8.0,
        )
        if proc.returncode != 0:
            err_txt = (proc.stderr or proc.stdout or "Serial error").strip()
            return {"ok": False, "port": port_name, "command": command, "error": err_txt}
        return {"ok": True, "port": port_name, "command": command, "output": proc.stdout.strip()}
    except subprocess.TimeoutExpired:
        return {"ok": False, "port": port_name, "error": "USB timeout. Check the cable and close other serial monitors. Command unconfirmed."}
    except Exception as exc:
        return {"ok": False, "port": port_name, "command": command, "error": str(exc)}


def parse_buddy_status_line(text: str) -> dict:
    parsed: dict = {}
    if not text:
        return parsed
    patterns = {
        "robot_id": r"ID=([^\s]+)",
        "hw": r"HW=([^\s]+)",
        "fw": r"FW=([^\s]+)",
        "ota_slot": r"Slot=([^\s(]+)",
        "wifi": r"WiFi=([^\s]+)",
        "ip": r"IP=([0-9.]+)",
        "ws_port": r"Port=(\d+)",
        "tls": r"TLS=(\d+)",
        "session": r"Session=(\d+)",
        "volume_pct": r"Vol=(\d+)%",
        "battery_pct": r"Batt=(\d+)%",
        "heap_bytes": r"Heap=(\d+)",
        "psram": r"PSRAM=([0-9/]+)",
    }
    for key, pat in patterns.items():
        m = re.search(pat, text)
        if m:
            val = m.group(1)
            if key in ("ws_port", "tls", "session", "volume_pct", "battery_pct", "heap_bytes"):
                parsed[key] = int(val)
            else:
                parsed[key] = val
    return parsed


class TelemetryStore:
    def __init__(self, esp_host: str, esp_port: int, com_port: str = "") -> None:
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
            "last_serial_status": None,
        }
        self._esp_host = esp_host
        self._esp_port = esp_port
        self._com_port = com_port
        self._last_mic_wav: bytes | None = None
        self._subscribers: list[queue.Queue[str]] = []

    def set_target(self, esp_host: str | None = None, esp_port: int | None = None, com_port: str | None = None) -> None:
        with self._lock:
            if esp_host:
                self._esp_host = esp_host
            if esp_port:
                self._esp_port = esp_port
            if com_port is not None:
                self._com_port = com_port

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
            esp_host = self._esp_host
            esp_port = self._esp_port
            com_port = self._com_port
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
            "esp_host": esp_host,
            "esp_port": esp_port,
            "com_port": com_port,
            "laptop_ips": get_laptop_lan_ips(),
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


def _ws_connect_and_handshake(host: str, port: int, timeout_s: float = 3.5) -> socket.socket:
    s = socket.create_connection((host, port), timeout=timeout_s)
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
            s.close()
            raise RuntimeError("WebSocket handshake failed")
        resp += chunk
    if b"101" not in resp.split(b"\r\n")[0]:
        s.close()
        raise RuntimeError(f"Unexpected WS response: {resp[:80]!r}")
    return s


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


def test_esp32_mic_ws(host: str, port: int, duration_s: float = 2.0, *, on_first_frame=None) -> tuple[dict, bytes]:
    t0 = time.time()
    s = _ws_connect_and_handshake(host, port, timeout_s=4.0)
    try:
        ts = max(1, int(time.time()))
        stream_id = f"admin-mic-{ts}"
        start_msg = {
            "protocol_version": 1,
            "robot_id": "buddy-esp32s3-01",
            "session_id": "laptop-admin-mic",
            "message_id": f"m0-{uuid.uuid4().hex[:12]}",
            "sequence": 1,
            "type": "audio.start",
            "timestamp": ts,
            "payload": {
                "stream_id": stream_id,
                "direction": "robot_to_phone",
                "sample_rate_hz": 16000,
                "channels": 1,
                "codec": "pcm_s16le",
            },
        }
        _ws_send(s, json.dumps(start_msg), opcode=1)

        s.settimeout(0.35)
        pcm_buf = bytearray()
        frames = 0
        duration = max(0.5, min(duration_s, 4.0))
        deadline = time.monotonic() + duration
        while time.monotonic() < deadline:
            try:
                op, data = _ws_recv(s)
            except socket.timeout:
                continue
            if op == 8:
                raise EOFError("Robot closed microphone stream")
            if op == 2 and len(data) > 16 and data[:2] == b"BD":
                if not frames and on_first_frame:
                    deadline = time.monotonic() + duration
                    on_first_frame()
                frames += 1
                pcm_buf.extend(data[16:])

        end_msg = {
            "protocol_version": 1,
            "robot_id": "buddy-esp32s3-01",
            "session_id": "laptop-admin-mic",
            "message_id": f"m1-{uuid.uuid4().hex[:12]}",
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
            clip_samples = sum(1 for x in samples if abs(x) >= 32000)
        else:
            mean_val = 0.0
            rms = 0.0
            peak_abs = 0
            clip_samples = 0

        if sample_count == 0 or peak_abs == 0:
            audio_quality = "disconnected_or_zero"
        elif clip_samples > max(10, sample_count // 100) or rms >= 6000.0:
            audio_quality = "clipping_or_loose_wire"
        elif rms < 80.0:
            audio_quality = "too_quiet"
        else:
            audio_quality = "clean"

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
            "clip_samples": int(clip_samples),
            "audio_quality": audio_quality,
            "signal_detected": rms >= 80.0 and peak_abs >= 200,
            "elapsed_ms": int((time.time() - t0) * 1000),
            "wav_url": f"/api/esp32/last-mic.wav?t={int(time.time() * 1000)}" if frames > 0 else None,
        }
        return res, wav
    finally:
        s.close()


def transcribe_wav_bytes_sapi(wav_bytes: bytes) -> dict:
    """Offline Windows System.Speech STT on captured 16 kHz WAV bytes."""
    import os
    import subprocess
    import tempfile

    if not wav_bytes or len(wav_bytes) <= 44:
        return {"ok": False, "text": "", "confidence": 0.0, "engine": "windows-sapi", "error": "empty_wav"}

    tmp_path = None
    try:
        with tempfile.NamedTemporaryFile(suffix=".wav", delete=False) as tf:
            tf.write(wav_bytes)
            tmp_path = tf.name

        ps_script = (
            "$ErrorActionPreference = 'Stop'; Add-Type -AssemblyName System.Speech; "
            "$r = New-Object System.Speech.Recognition.SpeechRecognitionEngine; "
            "$r.LoadGrammar((New-Object System.Speech.Recognition.DictationGrammar)); "
            f"$r.SetInputToWaveFile('{tmp_path.replace(chr(39), chr(39)*2)}'); "
            "$texts = @(); $confs = @(); "
            "$res = $r.Recognize([TimeSpan]::FromSeconds(5)); "
            "if ($null -ne $res) { "
            "  if ($res.Text) { $texts += $res.Text; $confs += [double]$res.Confidence } "
            "} "
            "$r.Dispose(); "
            "$avg = if ($confs.Count -gt 0) { ($confs | Measure-Object -Average).Average } else { 0.0 }; "
            "[PSCustomObject]@{ text = ($texts -join ' '); confidence = [Math]::Round($avg, 3) } | ConvertTo-Json -Compress"
        )
        proc = subprocess.run(
            ["powershell", "-NoProfile", "-Command", ps_script],
            capture_output=True,
            text=True,
            timeout=12,
        )
        out = (proc.stdout or "").strip()
        if proc.returncode != 0 or not out:
            return {
                "ok": False,
                "text": "",
                "confidence": 0.0,
                "engine": "windows-sapi",
                "error": (proc.stderr or f"exit_{proc.returncode}").strip()[:200],
            }
        parsed = json.loads(out)
        text = str(parsed.get("text") or "").strip()
        conf = float(parsed.get("confidence") or 0.0)
        return {"ok": True, "text": text, "confidence": conf, "engine": "windows-sapi"}
    except Exception as exc:
        return {"ok": False, "text": "", "confidence": 0.0, "engine": "windows-sapi", "error": str(exc)[:200]}
    finally:
        if tmp_path:
            try:
                os.remove(tmp_path)
            except OSError:
                pass


def probe_esp32_ws(host: str, port: int, play_tone: bool = False) -> dict:
    t0 = time.time()
    s = _ws_connect_and_handshake(host, port, timeout_s=3.5)
    try:
        ts = max(1, int(time.time()))
        session_id = "laptop-admin-probe"
        start_env = {
            "protocol_version": 1,
            "robot_id": "buddy-esp32s3-01",
            "session_id": session_id,
            "message_id": uuid.uuid4().hex,
            "sequence": 1,
            "type": "session.start",
            "timestamp": ts,
            "payload": {
                "client_id": "laptop-admin",
                "auth_token": f"session-{session_id}",
            },
        }
        _ws_send(s, json.dumps(start_env), opcode=1)

        status_reply = {}
        s.settimeout(1.5)
        try:
            op, data = _ws_recv(s)
            if op == 1:
                status_reply = json.loads(data.decode("utf-8", "replace"))
        except Exception:
            pass

        hb = {
            "protocol_version": 1,
            "robot_id": start_env["robot_id"],
            "session_id": session_id,
            "message_id": uuid.uuid4().hex,
            "sequence": 2,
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
                candidate = json.loads(data.decode("utf-8", "replace"))
                if (candidate.get("type") == "connection.heartbeat"
                        and candidate.get("session_id") == session_id
                        and candidate.get("robot_id") == start_env["robot_id"]
                        and isinstance(candidate.get("payload"), dict)):
                    reply = candidate
                    break
                if not status_reply:
                    status_reply = candidate

        if not reply:
            raise TimeoutError("No matching robot heartbeat")
        if play_tone:
            stream_id = f"admin-tone-{ts}"
            start_msg = {
                "protocol_version": 1,
                "robot_id": "buddy-esp32s3-01",
                "session_id": session_id,
                "message_id": f"t0-{uuid.uuid4().hex[:12]}",
                "sequence": 3,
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
                "session_id": session_id,
                "message_id": f"t1-{uuid.uuid4().hex[:12]}",
                "sequence": 4,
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
            "tone_sent": play_tone,
            "checked_ms": int(time.time() * 1000),
            "robot_id": reply.get("robot_id") or status_reply.get("robot_id"),
            "status_payload": status_reply.get("payload", {}),
            "payload": reply.get("payload", {}),
        }
    finally:
        s.close()


def send_esp32_command_ws(
    host: str, port: int, action: str, duration_ms: int = 800, speed: float = 0.7
) -> dict:
    t0 = time.time()
    s = _ws_connect_and_handshake(host, port, timeout_s=3.5)
    try:
        ts = max(1, int(time.time()))
        msg_id = uuid.uuid4().hex
        cmd_msg = {
            "protocol_version": 1,
            "robot_id": "buddy-esp32s3-01",
            "session_id": "laptop-admin-remote",
            "message_id": msg_id,
            "sequence": 1,
            "type": "robot.command",
            "timestamp": ts,
            "payload": {
                "action": action,
                "duration_ms": int(duration_ms),
                "speed": float(speed),
                "priority": "safety" if action == "stop" else "normal",
            },
        }
        _ws_send(s, json.dumps(cmd_msg), opcode=1)
        s.settimeout(2.5)
        reply = {}
        deadline = time.time() + 2.5
        while time.time() < deadline:
            op, data = _ws_recv(s)
            if op == 1:
                candidate = json.loads(data.decode("utf-8", "replace"))
                if (candidate.get("robot_id") != cmd_msg["robot_id"]
                        or candidate.get("session_id") != cmd_msg["session_id"]):
                    continue
                if candidate.get("type") == "robot.error":
                    reply = candidate
                    break
                ack = candidate.get("payload", {})
                if (candidate.get("type") == "robot.ack"
                        and ack.get("acked_message_id") == msg_id
                        and ack.get("acked_sequence") == cmd_msg["sequence"]):
                    reply = candidate
                    break

        rtt_ms = int((time.time() - t0) * 1000)
        ok = reply.get("type") == "robot.ack" and reply.get("payload", {}).get("status") == "ok"
        return {
            "ok": ok,
            "host": host,
            "port": port,
            "action": action,
            "duration_ms": duration_ms,
            "speed": speed,
            "rtt_ms": rtt_ms,
            "reply_type": reply.get("type"),
            "payload": reply.get("payload", {}),
        }
    finally:
        s.close()


def discover_esp32_network_and_serial(store: TelemetryStore) -> dict:
    ports = list_serial_ports()
    com_port = store._com_port or (ports[0] if ports else "")
    serial_info: dict = {"ports": ports, "selected_port": com_port}

    resolved_ip = None
    if com_port:
        res = run_serial_cli_command(com_port, "status", wait_s=0.65)
        serial_info["raw"] = res.get("output") or res.get("error") or ""
        parsed = parse_buddy_status_line(res.get("output", ""))
        serial_info["parsed"] = parsed
        if parsed.get("ip") and parsed["ip"] != "0.0.0.0":
            resolved_ip = parsed["ip"]
            store.set_target(esp_host=resolved_ip, esp_port=parsed.get("ws_port") or store._esp_port, com_port=com_port)
        elif com_port:
            store.set_target(com_port=com_port)

    mdns_ip = None
    try:
        mdns_ip = socket.gethostbyname("buddy-esp32s3-01.local")
        if mdns_ip and not resolved_ip:
            resolved_ip = mdns_ip
            store.set_target(esp_host=resolved_ip)
    except Exception:
        pass

    serial_info["mdns_ip"] = mdns_ip
    serial_info["resolved_esp_host"] = resolved_ip or store._esp_host
    serial_info["resolved_esp_port"] = store._esp_port
    serial_info["laptop_ips"] = get_laptop_lan_ips()
    return serial_info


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

            if parsed.path == "/api/serial/ports":
                self._send_json(200, {"ports": list_serial_ports(), "default_port": store._com_port})
                return

            if parsed.path == "/api/esp32/discover":
                info = discover_esp32_network_and_serial(store)
                store.add_events(
                    [
                        {
                            "category": "SYSTEM",
                            "level": "INFO",
                            "robot_id": "buddy-esp32s3-01",
                            "title": "ESP32 Discovery & USB Status Check",
                            "detail": f"COM={info.get('selected_port') or 'none'} IP={info.get('parsed', {}).get('ip', '0.0.0.0')} mDNS={info.get('mdns_ip') or 'n/a'}",
                            "metadata": info,
                        }
                    ],
                    {"last_serial_status": info.get("parsed")},
                )
                self._send_json(200, info)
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

            if parsed.path == "/api/camera/captures":
                cap_dir = Path(__file__).parent / "captures"
                cap_dir.mkdir(parents=True, exist_ok=True)
                files = sorted(cap_dir.glob("mavi_*.jpg"), key=lambda p: p.stat().st_mtime, reverse=True)[:40]
                items = [
                    {
                        "name": f.name,
                        "url": f"/api/camera/captures/{f.name}",
                        "size_bytes": f.stat().st_size,
                        "mtime_ms": int(f.stat().st_mtime * 1000),
                    }
                    for f in files
                ]
                self._send_json(200, {"ok": True, "captures": items})
                return

            if parsed.path.startswith("/api/camera/captures/"):
                import re
                fname = parsed.path.split("/api/camera/captures/", 1)[1]
                if not re.fullmatch(r"mavi_[0-9_]+\.jpg", fname):
                    self._send_json(400, {"error": "Invalid capture filename"})
                    return
                fpath = Path(__file__).parent / "captures" / fname
                if not fpath.is_file():
                    self._send_json(404, {"error": "Capture not found"})
                    return
                data = fpath.read_bytes()
                self.send_response(200)
                self._send_cors()
                self.send_header("Content-Type", "image/jpeg")
                self.send_header("Content-Length", str(len(data)))
                self.send_header("Connection", "close")
                self.end_headers()
                self.wfile.write(data)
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

            if parsed.path == "/api/esp32/target":
                host = str(body.get("host") or "").strip() or None
                port = int(body.get("port")) if body.get("port") else None
                com_port = str(body.get("com_port")) if body.get("com_port") is not None else None
                store.set_target(esp_host=host, esp_port=port, com_port=com_port)
                self._send_json(200, {"ok": True, "esp_host": store._esp_host, "esp_port": store._esp_port, "com_port": store._com_port})
                return

            if parsed.path == "/api/serial/command":
                com_port = str(body.get("port") or store._com_port).strip()
                cmd = str(body.get("command") or "").strip()
                wait_s = float(body.get("wait_s") or 0.75)
                res = run_serial_cli_command(com_port, cmd, wait_s=wait_s)
                if res.get("ok"):
                    store.set_target(com_port=com_port)
                    parsed_st = parse_buddy_status_line(res.get("output", ""))
                    if parsed_st:
                        res["parsed_status"] = parsed_st
                        if parsed_st.get("ip") and parsed_st["ip"] != "0.0.0.0":
                            store.set_target(esp_host=parsed_st["ip"], esp_port=parsed_st.get("ws_port") or store._esp_port)
                    store.add_events(
                        [
                            {
                                "category": "SYSTEM",
                                "level": "INFO",
                                "robot_id": "buddy-esp32s3-01",
                                "title": f"USB Serial ({com_port}) -> {cmd.split(' ')[0]}",
                                "detail": (res.get("output") or "(no output)")[:220],
                                "metadata": res,
                            }
                        ],
                        {"last_serial_status": parsed_st} if parsed_st else None,
                    )
                    self._send_json(200, res)
                else:
                    store.add_events(
                        [
                            {
                                "category": "SYSTEM",
                                "level": "ERROR",
                                "robot_id": "buddy-esp32s3-01",
                                "title": f"USB Serial ({com_port}) Failed",
                                "detail": str(res.get("error") or "serial error"),
                            }
                        ]
                    )
                    self._send_json(502, res)
                return

            if parsed.path == "/api/esp32/wifi":
                com_port = str(body.get("port") or store._com_port).strip()
                ssid = str(body.get("ssid") or "").strip()
                psk = str(body.get("psk") or "").strip()
                if not ssid:
                    self._send_json(400, {"ok": False, "error": "Wi-Fi SSID is required"})
                    return
                res = run_serial_cli_command(com_port, f"wifi {ssid} {psk}", wait_s=1.8)
                time.sleep(1.5)
                st_res = run_serial_cli_command(com_port, "status", wait_s=0.8)
                parsed_st = parse_buddy_status_line(st_res.get("output", ""))
                if parsed_st.get("ip") and parsed_st["ip"] != "0.0.0.0":
                    store.set_target(esp_host=parsed_st["ip"], esp_port=parsed_st.get("ws_port") or store._esp_port)
                combined = {
                    "ok": bool(res.get("ok")),
                    "port": com_port,
                    "ssid": ssid,
                    "wifi_output": res.get("output") or res.get("error"),
                    "status_output": st_res.get("output") or st_res.get("error"),
                    "parsed_status": parsed_st,
                }
                store.add_events(
                    [
                        {
                            "category": "SYSTEM",
                            "level": "INFO" if combined["ok"] else "ERROR",
                            "robot_id": "buddy-esp32s3-01",
                            "title": f"Wi-Fi Provision ({ssid}) -> IP {parsed_st.get('ip', 'connecting...')}",
                            "detail": combined["status_output"] or "",
                            "metadata": combined,
                        }
                    ],
                    {"last_serial_status": parsed_st} if parsed_st else None,
                )
                self._send_json(200 if combined["ok"] else 502, combined)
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
                    stt = {"ok": False, "text": "", "confidence": 0.0, "engine": "windows-sapi"}
                    if res["ok"] and res.get("signal_detected"):
                        stt = transcribe_wav_bytes_sapi(wav)
                    res["transcript"] = stt.get("text", "")
                    res["transcript_confidence"] = stt.get("confidence", 0.0)
                    res["stt_engine"] = stt.get("engine", "windows-sapi")

                    events = [
                        {
                            "category": "AUDIO_MIC",
                            "level": "INFO" if res["ok"] and res.get("audio_quality") == "clean" else "WARN",
                            "robot_id": "buddy-esp32s3-01",
                            "title": "Laptop Admin ESP32 Mic Test " + ("OK" if res["ok"] else "NO FRAMES"),
                            "detail": (
                                f"frames={res['frames']} bytes={res['pcm_bytes']} rms={res['rms']} "
                                f"peak={res['peak_abs']} clips={res.get('clip_samples', 0)} quality={res.get('audio_quality')}"
                            ),
                            "metadata": res,
                        }
                    ]
                    if res["ok"]:
                        heard = res["transcript"]
                        stt_level = "INFO" if heard else "WARN"
                        stt_title = (
                            f'ESP32 Mic Voice Interpreted: "{heard}"'
                            if heard
                            else f"ESP32 Mic No Speech Recognized ({res.get('audio_quality')})"
                        )
                        stt_detail = (
                            f'text="{heard}" conf={res["transcript_confidence"]} '
                            f'quality={res.get("audio_quality")} rms={res["rms"]} clips={res.get("clip_samples", 0)}'
                        )
                        events.append(
                            {
                                "category": "STT",
                                "level": stt_level,
                                "robot_id": "buddy-esp32s3-01",
                                "title": stt_title,
                                "detail": stt_detail,
                                "metadata": {
                                    "transcript": heard,
                                    "confidence": res["transcript_confidence"],
                                    "audio_quality": res.get("audio_quality"),
                                    "clip_samples": res.get("clip_samples", 0),
                                    "rms": res["rms"],
                                    "wav_url": res.get("wav_url"),
                                },
                            }
                        )
                    store.add_events(events)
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
                store.set_target(esp_host=host, esp_port=port)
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

            if parsed.path == "/api/esp32/mode":
                host = str(body.get("host") or store._esp_host)
                port = int(body.get("port") or store._esp_port)
                mode = str(body.get("mode") or "companion").strip().lower()
                allowed_modes = {"companion", "talkative", "surveillance", "patrol", "sentry", "focus", "quiet"}
                if mode not in allowed_modes:
                    self._send_json(400, {"ok": False, "error": f"Unsupported mode: {mode}"})
                    return
                store.set_target(esp_host=host, esp_port=port)
                try:
                    t0 = time.time()
                    ws = _ws_connect(host, port, timeout=4.0)
                    try:
                        sid = f"admin-mode-{uuid.uuid4().hex[:8]}"
                        _ws_send_text(
                            ws,
                            json.dumps({
                                "version": 1,
                                "type": "session.start",
                                "robot_id": "buddy-esp32s3-01",
                                "session_id": sid,
                                "sequence": 1,
                                "timestamp_ms": int(time.time() * 1000),
                                "message_id": str(uuid.uuid4()),
                                "payload": {"auth_token": "admin-mode", "client": "admin-console"},
                            }),
                        )
                        _ws_send_text(
                            ws,
                            json.dumps({
                                "version": 1,
                                "type": "robot.mode.set",
                                "robot_id": "buddy-esp32s3-01",
                                "session_id": sid,
                                "sequence": 2,
                                "timestamp_ms": int(time.time() * 1000),
                                "message_id": str(uuid.uuid4()),
                                "payload": {"mode": mode},
                            }),
                        )
                        rtt_ms = int((time.time() - t0) * 1000)
                        ack_payload = {}
                        for _ in range(5):
                            op, raw = _ws_recv_frame(ws)
                            if op == 1:
                                msg = json.loads(raw.decode("utf-8", errors="ignore"))
                                if msg.get("type") == "robot.ack":
                                    ack_payload = msg.get("payload", {})
                                    break
                        res = {"ok": True, "mode": mode, "rtt_ms": rtt_ms, "ack": ack_payload}
                    finally:
                        ws.close()
                    store.add_events([
                        {
                            "category": "SYSTEM",
                            "level": "INFO",
                            "robot_id": "buddy-esp32s3-01",
                            "title": f"Robot Mode -> {mode.upper()}",
                            "detail": f"host={host}:{port} rtt={rtt_ms}ms",
                            "metadata": res,
                        }
                    ])
                    self._send_json(200, res)
                except Exception as exc:
                    err = {"ok": False, "mode": mode, "error": str(exc)}
                    store.add_events([
                        {
                            "category": "SYSTEM",
                            "level": "ERROR",
                            "robot_id": "buddy-esp32s3-01",
                            "title": f"Robot Mode -> {mode.upper()} Failed",
                            "detail": str(exc),
                        }
                    ])
                    self._send_json(502, err)
                return

            if parsed.path == "/api/camera/capture":
                import urllib.request
                cam_url = str(body.get("cam_url") or "").strip()
                if not cam_url.startswith(("http://", "https://")):
                    self._send_json(400, {"ok": False, "error": "Enter ESP32-CAM snapshot URL (e.g. http://192.168.18.200/capture)"})
                    return
                try:
                    req = urllib.request.Request(cam_url, headers={"User-Agent": "MAVI-Admin/1.0"})
                    with urllib.request.urlopen(req, timeout=6.0) as resp:
                        jpeg = resp.read()
                    if len(jpeg) < 100 or not jpeg.startswith(b"\xff\xd8"):
                        self._send_json(502, {"ok": False, "error": f"URL did not return a JPEG image ({len(jpeg)} bytes)"})
                        return
                    cap_dir = Path(__file__).parent / "captures"
                    cap_dir.mkdir(parents=True, exist_ok=True)
                    fname = f"mavi_{time.strftime('%Y%m%d_%H%M%S')}_{int(time.time()*1000)%1000:03d}.jpg"
                    (cap_dir / fname).write_bytes(jpeg)
                    res = {
                        "ok": True,
                        "name": fname,
                        "url": f"/api/camera/captures/{fname}",
                        "size_bytes": len(jpeg),
                        "cam_url": cam_url,
                    }
                    store.add_events([
                        {
                            "category": "SYSTEM",
                            "level": "INFO",
                            "robot_id": "buddy-esp32s3-01",
                            "title": "Surveillance Snapshot Captured",
                            "detail": f"{fname} ({len(jpeg)} bytes)",
                            "metadata": res,
                        }
                    ])
                    self._send_json(200, res)
                except Exception as exc:
                    store.add_events([
                        {
                            "category": "SYSTEM",
                            "level": "ERROR",
                            "robot_id": "buddy-esp32s3-01",
                            "title": "Surveillance Capture Failed",
                            "detail": f"{cam_url} err={exc}",
                        }
                    ])
                    self._send_json(502, {"ok": False, "error": str(exc)})
                return

            if parsed.path == "/api/esp32/command":
                host = str(body.get("host") or store._esp_host)
                port = int(body.get("port") or store._esp_port)
                action = str(body.get("action") or "stop").strip()
                duration_ms = int(body.get("duration_ms") if body.get("duration_ms") is not None else 800)
                speed = float(body.get("speed") if body.get("speed") is not None else 0.7)
                store.set_target(esp_host=host, esp_port=port)
                try:
                    res = send_esp32_command_ws(host, port, action, duration_ms, speed)
                    store.add_events(
                        [
                            {
                                "category": "CMD",
                                "level": "INFO" if res["ok"] else "WARN",
                                "robot_id": "buddy-esp32s3-01",
                                "title": f"Admin Remote -> {action.upper()}" + (" (ACK)" if res["ok"] else " (REJECTED)"),
                                "detail": f"duration={duration_ms}ms speed={speed:.2f} rtt={res['rtt_ms']}ms",
                                "metadata": res,
                            }
                        ]
                    )
                    self._send_json(200 if res["ok"] else 400, res)
                except Exception as exc:
                    err = {"ok": False, "host": host, "port": port, "action": action, "error": str(exc)}
                    store.add_events(
                        [
                            {
                                "category": "CMD",
                                "level": "ERROR",
                                "robot_id": "buddy-esp32s3-01",
                                "title": f"Admin Remote -> {action.upper()} Failed",
                                "detail": f"host={host}:{port} err={exc}",
                            }
                        ]
                    )
                    self._send_json(502, err)
                return

            self._send_json(404, {"error": "Not found"})

    return AdminHandler


def main() -> None:
    ports = list_serial_ports()
    default_com = "COM10" if "COM10" in ports else (ports[0] if ports else "")

    parser = argparse.ArgumentParser(description="MAVI AI Admin Telemetry Server")
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=8787)
    parser.add_argument("--esp-host", default="buddy-esp32s3-01.local")
    parser.add_argument("--esp-port", type=int, default=8765)
    parser.add_argument("--com-port", default=default_com)
    args = parser.parse_args()

    store = TelemetryStore(args.esp_host, args.esp_port, com_port=args.com_port)
    lan_ips = get_laptop_lan_ips()
    store.add_events(
        [
            {
                "category": "SYSTEM",
                "level": "INFO",
                "title": "Admin Telemetry Server started",
                "detail": f"Dashboard http://{lan_ips[0]}:{args.port} (ESP32 target {args.esp_host}:{args.esp_port}, COM={args.com_port or 'none'})",
            }
        ]
    )
    server = ThreadingHTTPServer((args.host, args.port), make_handler(store))
    print(f"[MAVIAdmin] Local Dashboard:  http://localhost:{args.port}")
    for ip in lan_ips:
        print(f"[MAVIAdmin] LAN / Phone Trace: http://{ip}:{args.port}/api/traces")
    server.serve_forever()


if __name__ == "__main__":
    main()
