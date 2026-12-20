# Audio Pipeline Specification

## Design Goals
- Explicit audio source selection: **Robot Microphone (Wi-Fi binary stream)** or **Phone Microphone** (never assume phone mic is always active).
- Explicit playback routing: **Robot Speaker (Wi-Fi binary stream)** or **Phone Speaker**.
- Low-latency barge-in / cancellation: user interruption cancels active TTS playback, clears jitter buffer, and cancels active LLM generation.
- Privacy default: continuous microphone audio is NOT streamed to the cloud by default.
- Foreground service compliance (Android 14/15): `FOREGROUND_SERVICE_MICROPHONE` and `FOREGROUND_SERVICE_CONNECTED_DEVICE` start only from active user-initiated sessions.

## Offline Local Voice Pipeline (Required for Internet-Free Qwen Voice)
Because `llama.cpp` + Qwen GGUF models are text-in / text-out, offline voice interaction requires three local audio stages on Android:
1. **VAD (Voice Activity Detection):** Lightweight local frame detector (e.g., Silero VAD) for utterance start/end and barge-in interruption.
2. **On-Device STT:** Local speech-to-text (e.g., `whisper.cpp` / Sherpa-ONNX / Moonshine) converting PCM speech utterances into text prompts for Qwen.
3. **On-Device TTS:** Local speech synthesis (Android `TextToSpeech` synthesized to PCM buffer or local Piper/Sherpa-ONNX) producing PCM audio chunks streamed back to the ESP32-S3 speaker or played locally.

## Audio Format Contract (`ESP32-S3-N16R8`)
- Primary wire format: 16 kHz, 16-bit signed PCM mono (20 ms frames = 640 bytes/frame over `BinaryAudioFrame` magic `0x4244`), matching the ESP32-S3-N16R8 full-duplex `I2S_NUM_0` (`INMP441`) and `I2S_NUM_1` (`MAX98357A`) drivers.
- Optional Opus framing (`BinaryAudioFrame` flag `0x02`) is negotiated via `robot.status` (`supported_audio_codecs`) / `audio.start` with `AndroidMediaCodecOpusCodec` (API 29+) and automatic raw `pcm_s16le` fallback.
- Phone output (`AudioSink.PHONE_SPEAKER`) automatically routes TTS audio to connected wired or Bluetooth A2DP/HFP headphones via Android's audio stack.
