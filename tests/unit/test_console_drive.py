import importlib
import json
from unittest.mock import MagicMock
from pathlib import Path

import pytest


@pytest.fixture
def console(monkeypatch):
    monkeypatch.syspath_prepend(str(Path(__file__).resolve().parents[2] / "admin-console"))
    module = importlib.import_module("server")
    monkeypatch.setattr(module, "_ws_connect_and_handshake", MagicMock())
    return module


@pytest.mark.parametrize("status,accepted", [("ok", True), ("rejected", False)])
def test_drive_requires_correlated_ack(console, monkeypatch, status, accepted):
    sent = {}
    monkeypatch.setattr(console, "_ws_send", lambda sock, data, opcode: sent.update(json.loads(data)))

    def messages():
        env = dict(type="robot.ack", robot_id=sent["robot_id"], session_id=sent["session_id"])
        payload = dict(status="ok", acked_sequence=1, acked_message_id=sent["message_id"])
        yield dict(env, payload=dict(payload, acked_message_id="old"))
        yield dict(env, payload=dict(payload, acked_sequence=2))
        yield dict(env, robot_id="other", payload=payload)
        yield dict(env, session_id="previous", payload=payload)
        yield dict(env, payload=dict(payload, status=status))

    replies = iter(messages())
    monkeypatch.setattr(console, "_ws_recv", lambda sock: (1, json.dumps(next(replies)).encode()))
    result = console.send_esp32_command_ws("mock", 8765, "forward")
    assert result["ok"] is accepted
    assert next(replies, None) is None


def test_probe_checks_identity(console, monkeypatch):
    monkeypatch.setattr(console, "_ws_send", MagicMock())
    hb = dict(type="connection.heartbeat", robot_id="buddy-esp32s3-01",
              session_id="laptop-admin-probe", payload={"motor_pwm_ready": False})
    replies = iter([{}, dict(hb, robot_id="other", payload={"motor_pwm_ready": True}), hb])
    monkeypatch.setattr(console, "_ws_recv", lambda sock: (1, json.dumps(next(replies)).encode()))
    result = console.probe_esp32_ws("mock", 8765)
    assert result["payload"]["motor_pwm_ready"] is False
    assert result["checked_ms"] > 0


def test_busy_usb_never_queues_a_movement(console, monkeypatch):
    exchange = MagicMock()
    monkeypatch.setattr(console, "_serial_exchange", exchange)
    with console._serial_busy:
        assert not console.run_serial_cli_command("COM12", "f")["ok"]
    exchange.assert_not_called()


def test_usb_errors_and_empty_reads_are_not_success(console, monkeypatch):
    exchange = MagicMock(side_effect=[
        {"ok": False, "error": "Access denied"},
        {"ok": True, "output": ""},
        {"ok": True, "output": "status received"},
    ])
    monkeypatch.setattr(console, "_serial_exchange", exchange)
    assert "monitor" in console.run_serial_cli_command("COM12", "status")["error"]
    assert not console.run_serial_cli_command("COM12", "status")["ok"]
    assert console.run_serial_cli_command("COM12", "status")["ok"]
