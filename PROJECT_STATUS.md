# Project Status — Buddy Mobile AI

**Last Updated:** 2026-12-15
**Release decision** — Hold for [physical and commercial qualification](docs/testing/SALE_READINESS.md).

**Previous milestone** — Phases 1–10 Software Implementation, Contract Alignment & Release Hardening Complete (Debug APK, `83` Android Unit Tests, `21` Backend/Mock-Robot Pytest Tests, and `ESP32-S3-N16R8` Firmware Compiling; Physical Hardware Bench Verification Pending Wiring)

## 1. Completed Phases

### Phases 1–2 — Foundation & Robot Connectivity
- Multi-module Android Gradle project (23 modules, AGP `8.7.3`, Kotlin `2.0.21`, Gradle `8.9`, NDK `27.0.12077973`, CMake `3.22.1`, target/compileSdk `35`, minSdk `29`, `arm64-v8a`).
- Protocol (`BuddyBleUuids`, `BuddyProtocolEnvelope` v1, `BinaryAudioFrame` `0x4244` including Opus `0x02` negotiation, `DuplicateMessageGuard`), BLE (`AndroidBleGattClient`, `BleSessionCrypto`, `MockBleRobotTransport`), Wi-Fi (`WifiDiscoveryManager`, `WifiProvisioningCoordinator`), WebSocket (`BuddyWebSocketClient`), and Python Mock ESP32-S3 Robot (`firmware-integration/mock-robot/mock_buddy_robot.py`).
- **ESP32-S3-N16R8 Firmware (`firmware-integration/esp32-integration/buddy_esp32s3_bridge.ino`):** Dual-core FreeRTOS tasks (Core 1 I2S0/I2S1 full-duplex audio with OPI PSRAM ring buffers + 55–60 Hz motor ramp/ultrasonic ISR/100 kHz HW I2C Cozmo OLED; Core 0 non-blocking Wi-Fi/mDNS/WebSocket/NimBLE/OTA), GPIO 26–37/USB/strapping `static_assert` guards, dual-slot OTA (`ota_0`/`ota_1`), and `BOOT` GPIO 0 instant E-STOP.

### Phases 3–4 — llama.cpp JNI & Adaptive AI
- Vendored pinned `llama.cpp` release tag `b9999` under `android/llama-jni/third_party/llama.cpp`.
- Implemented `buddy_llama_jni.cpp` / `BuddyLlama` / `BuddyLlamaManager` with cross-turn KV-cache prefix reuse (`cached_tokens` + `llama_memory_seq_rm`) and `:ai-runtime:inference-engine` (`LocalInferenceEngine`).
- Implemented `:ai-runtime:inference-scheduler` (max 1 active local generation, max 3 queued requests, per-robot isolation) and `:ai-runtime:model-manager` (`DeviceCapabilityProfiler`, `ModelSelector`, `ModelManifestVerifier` with Ed25519 + SHA-256 verification, `DeviceQualificationRegistry`, `ModelBenchmarkRunner`, `ModelActivationManager`).

### Phases 5–8 — Audio, Multi-Robot Router, Memory, Security & Buddy Cloud
- `:ai-runtime:audio-engine` (`AudioPipeline`, `SentenceChunker` + streaming TTS, live streaming `SpeechRecognizer` + API 29–32 fallback, `EnergyFrameVadDetector`, `AudioCodec` PCM16/Opus, `BoundedAudioJitterBuffer`, barge-in cancellation) and `:ai-runtime:conversation-engine` (`RobotManager` persisted in Room via `LocalFirstMemoryRepository` up to 5 paired robots, `SafetyAndAllowlistCommandParser`, `ConversationRouter`).
- Compose UIs & Hilt ViewModels across all 8 `:features:*` modules and `:app` adaptive `NavigationBar`/`NavigationRail` shell, including `POST /api/v1/devices/robots/pair` cloud robot registration, `GeminiLiveWebSocketClient` (bidirectional 16 kHz PCM16 + barge-in + ephemeral token + usage metering), and custom-secret BLE pairing confirmation dialog.
- `:core:security` (`SecureTokenVault` with per-robot BLE secret & cloud robot ID mapping, `Sha256Digest`, `SignatureVerifier`), `:core:database` (Room `BuddyDatabase`, `LocalFirstMemoryRepository`), `:core:network` (`OkHttpBuddyCloudClient` aligned 1:1 with FastAPI backend DTOs & quotas).
- `backend/` (FastAPI, PostgreSQL/SQLAlchemy 2.0 ORM, JWT + rotating refresh, `/api/v1/devices/*`, `/api/v1/memory/*`, Ed25519-signed `/api/v1/models/*`, `/api/v1/subscriptions/*`, quota/consent-enforced `/api/v1/cloud-ai/session-token` & `/api/v1/usage/*`, audit logs, rate limiting, `/health`, `/ready`, `/metrics`) and `infrastructure/`.

### Phases 9–10 — Release Security & Pilot Qualification Framework
- **Release Security & Manifest Hardening:** Removed `android:usesCleartextTraffic="true"` from `src/main/AndroidManifest.xml` (cleartext `network_security_config.xml` isolated strictly to `src/debug/`), disabled `BuddyTraceStreamer` (`:8787` LAN telemetry) and `allowDevPlaintextWs` by default in release builds, and enforced non-blank SHA-256 + Ed25519 signature verification + device qualification gates before activating GGUF models.
- **Foreground Service & R8:** `BuddyRobotSessionService` + `BuddyRobotSessionCoordinator` (`connectedDevice|microphone`, Stop Session & E-STOP PendingIntents), `app/build.gradle.kts` env/property release signing, and hardened `app/proguard-rules.pro`.
- **Play Store Docs & Qualification:** `docs/play-store/PRIVACY_POLICY.md`, `DATA_SAFETY.md`, `STORE_LISTING.md`, `RELEASE_CHECKLIST.md`, `PLAY_STORE_RELEASE.md`, `ModelBenchmarkRunner`, `DeviceQualificationRegistry`, `models/benchmark-profiles/device-profiles.json`, `docs/testing/LOCAL_PILOT_RUNBOOK.md`.

## 2. Historical Build & Test Verification Results
- **Android Build & Unit Tests (`.\gradlew.bat testDebugUnitTest assembleDebug --no-daemon`):** **PASS** (`BUILD SUCCESSFUL in 1m 20s`, `83` unit tests passed across `22` suites, `0` failures, `0` errors, `0` skipped).
- **Backend & Mock Robot Pytest (`pytest tests firmware-integration/compatibility-tests`):** **PASS** (`21 passed in 23.27s`, `0` failed, `0` skipped).

## 3. Hardware Validation Status (Remaining Physical Bench & Pilot)
- **Physical Android Phones (`adb devices -l`):** Pending physical device qualification run (`docs/testing/LOCAL_PILOT_RUNBOOK.md`).
- **Real ESP32-S3-N16R8 Hardware:** Sketch compiled cleanly for `esp32:esp32:esp32s3` (16 MB Flash, OPI PSRAM, `app3M_fat9M_16MB` dual-OTA); bare ESP32-S3-DevKitC-1 board powered over USB-C awaiting breadboard peripheral wiring (INMP441, MAX98357A, 1.3" SH1106 OLED, L298N chassis, optional HC-SR04). See [firmware-integration/esp32-integration/README.md](./firmware-integration/esp32-integration/README.md).
