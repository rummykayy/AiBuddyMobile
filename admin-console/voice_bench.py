"""Windows offline bench. No cloud, movement commands or persistent audio recordings."""
import argparse
import base64
import io
import json
import math
import re
import struct
import subprocess
import time
import threading
import tempfile
import uuid
import wave
from pathlib import Path

from server import _ws_connect_and_handshake, _ws_send, test_esp32_mic_ws, transcribe_wav_bytes_sapi


MODEL = Path(__file__).resolve().parents[1] / "models/weights/qwen2.5-0.5b-instruct-q4_k_m.gguf"


def generate(exe, question):
    prompt = ("<|im_start|>system\nYou are Buddy, a friendly robot. Answer in one short spoken sentence."
              "<|im_end|>\n<|im_start|>user\n" + question.replace("<|", "")[:400] +
              "<|im_end|>\n<|im_start|>assistant\n")
    output = subprocess.run(
        [exe, "-m", str(MODEL), "-p", prompt, "-n", "48", "-c", "1024", "-no-cnv",
         "--no-display-prompt", "--no-warmup", "--temp", "0.2"],
        capture_output=True, timeout=90, check=True, encoding="utf-8", errors="replace"
    ).stdout
    reply = output.split("<|")[0].split("[end of text]")[0].strip()
    if not reply:
        raise ValueError("Qwen produced no reply")
    return reply


def synthesize(text):
    script = """
    $ErrorActionPreference='Stop'
    Add-Type -AssemblyName System.Speech
    $s=New-Object System.Speech.Synthesis.SpeechSynthesizer
    $m=New-Object System.IO.MemoryStream
    $s.Volume=65
    $fmt=New-Object System.Speech.AudioFormat.SpeechAudioFormatInfo(16000,16,1)
    $s.SetOutputToAudioStream($m,$fmt)
    $s.Speak([Text.Encoding]::UTF8.GetString([Convert]::FromBase64String([Console]::ReadLine())))
    $s.Dispose()
    [Convert]::ToBase64String($m.ToArray())
    """
    result = subprocess.run(["powershell.exe", "-NoProfile", "-NonInteractive", "-Command", script],
                            input=base64.b64encode(text.encode()) + b"\n", stdout=subprocess.PIPE,
                            timeout=30, check=True)
    pcm = base64.b64decode(result.stdout)
    if not pcm or len(pcm) % 2:
        raise ValueError("Invalid speech audio")
    buf = io.BytesIO()
    with wave.open(buf, "wb") as audio:
        audio.setparams((1, 2, 16000, 0, "NONE", "NONE"))
        audio.writeframes(pcm)
    return buf.getvalue(), pcm


def play(host, pcm):
    stream = "admin-voice-" + uuid.uuid4().hex[:12]
    with _ws_connect_and_handshake(host, 8765) as sock:
        def event(sequence, kind, **payload):
            _ws_send(sock, json.dumps(dict(protocol_version=1, robot_id="buddy-esp32s3-01",
                session_id="laptop-admin-voice", message_id=f"{stream}-{sequence}",
                sequence=sequence, type=kind, timestamp=int(time.time()),
                payload=dict(stream_id=stream, **payload))), opcode=1)

        event(1, "audio.start", direction="phone_to_robot", sample_rate_hz=16000,
              channels=1, codec="pcm_s16le")
        frames = math.ceil(len(pcm) / 640)
        start = time.monotonic()
        try:
            for index in range(frames):
                chunk = pcm[index * 640:(index + 1) * 640].ljust(640, b"\0")
                header = struct.pack(">2sBBIII", b"BD", 1, index == frames - 1,
                                     0x12345678, index, index * 20)
                _ws_send(sock, header + chunk, opcode=2)
                time.sleep(max(0, start + (index + 1) * .02 - time.monotonic()))
        finally:
            event(2, "audio.end", reason="bench_complete")
        time.sleep(.4)
        print(f"Sent {frames} speaker frames ({frames * .02:.2f} seconds)")


def recognize(wav, whisper):
    if not whisper:
        return transcribe_wav_bytes_sapi(wav)
    with tempfile.TemporaryDirectory(prefix="buddy-voice-") as folder:
        path = Path(folder) / "question.wav"
        path.write_bytes(wav)
        subprocess.run(
            [whisper / "Release/whisper-cli.exe", "-m", whisper / "ggml-tiny.en.bin",
             "-nt", "-np", "-l", "en", "-otxt", "-f", path],
            capture_output=True, check=True, timeout=45)
        text = path.with_suffix(".wav.txt").read_text(encoding="utf-8").strip()
    return {"text": "" if text.startswith(("[", "(")) else text}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("host")
    parser.add_argument("--llama", default="llama-completion.exe")
    parser.add_argument("--whisper", type=Path, help="Folder with Release/whisper-cli.exe and ggml-tiny.en.bin")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--text")
    mode.add_argument("--synthetic", help="Test speech recognition with a synthesized question")
    mode.add_argument("--acoustic", help="Play a question on the PC and listen through the robot")
    args = parser.parse_args()
    while True:
        question = args.text
        if not question:
            if args.synthetic:
                wav, _ = synthesize(args.synthetic)
            else:
                if not args.acoustic and input("Enter to talk for four seconds, q to quit > ").strip().lower() == "q":
                    return
                on_first_frame = None
                if args.acoustic:
                    import winsound
                    sample, _ = synthesize(args.acoustic)
                    def on_first_frame():
                        threading.Timer(.45, winsound.PlaySound, [sample, winsound.SND_MEMORY]).start()
                print("Listening...", flush=True)
                stats, wav = test_esp32_mic_ws(args.host, 8765, 4, on_first_frame=on_first_frame)
                print(f"Received {stats['duration_ms']} ms, peak {stats['peak_abs']}")
                if not stats["signal_detected"]:
                    if args.acoustic:
                        raise RuntimeError("No microphone signal")
                    print("No microphone signal. Check wiring and try again.")
                    continue
            heard = recognize(wav, args.whisper)
            question = heard.get("text", "").strip()
            if not question:
                if args.synthetic or args.acoustic:
                    raise RuntimeError(heard.get("error", "No speech recognized"))
                print("No speech recognized. Please try again.")
                continue
        if args.acoustic:
            def normalize(value):
                return re.sub("[^a-z0-9]", "", value.lower().replace("two", "2").replace("+", "plus"))
            if normalize(question) != normalize(args.acoustic):
                raise RuntimeError("The robot did not hear the expected question. Check distance and PC volume.")
        print("Question:", question)
        answer = generate(args.llama, question)
        print("Buddy:", answer)
        play(args.host, synthesize(answer)[1])
        if args.text or args.synthetic or args.acoustic:
            return


if __name__ == "__main__":
    main()
