import importlib
import json
import struct
from pathlib import Path
from unittest.mock import MagicMock

import pytest


@pytest.fixture
def bench(monkeypatch):
    monkeypatch.syspath_prepend(str(Path(__file__).resolve().parents[2] / "admin-console"))
    return importlib.import_module("voice_bench")


def test_pcm_tail_is_padded_and_only_final_frame_marked(bench, monkeypatch):
    sent = []
    monkeypatch.setattr(bench, "_ws_connect_and_handshake", MagicMock())
    monkeypatch.setattr(bench, "_ws_send", lambda sock, data, opcode: sent.append((opcode, data)))
    bench.play("test", b"\x01\x02" * 321)
    assert [op for op, _ in sent] == [1, 2, 2, 1]
    start, end = (json.loads(sent[i][1]) for i in (0, -1))
    assert start["type"] == "audio.start"
    assert start["payload"]["direction"] == "phone_to_robot"
    assert end["type"] == "audio.end"
    assert end["payload"]["stream_id"] == start["payload"]["stream_id"]
    for i, (_, data) in enumerate(sent[1:3]):
        assert len(data) == 656
        assert struct.unpack(">2sBBIII", data[:16]) == (b"BD", 1, i, 0x12345678, i, i * 20)
    assert sent[2][1][16:] == b"\x01\x02" + bytes(638)


def test_whisper_temporary_audio_removed_after_failure(bench, monkeypatch):
    paths = []

    def fail(args, **kwargs):
        paths.append(args[-1])
        assert paths[0].read_bytes() == b"example"
        raise TimeoutError

    monkeypatch.setattr(bench.subprocess, "run", fail)
    with pytest.raises(TimeoutError):
        bench.recognize(b"example", Path("whisper"))
    assert not paths[0].exists()
