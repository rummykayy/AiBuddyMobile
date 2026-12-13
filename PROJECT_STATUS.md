# Project Status — Buddy Mobile AI

**Last Updated:** 2026-12-13
**Current Phase:** Phases 1–10 Software Implementation Complete (Debug APK, Release AAB + R8, 63 Android Unit Tests, and 21 Backend/Mock-Robot Tests Passing; Physical Hardware Pilot Pending Device Attachment)

## 1. Completed Phases

### Phases 1–2 — Foundation & Robot Connectivity
- Multi-module Android Gradle project (23 modules, AGP `8.7.3`, Kotlin `2.0.21`, Gradle `8.9`, NDK `27.0.12077973`, CMake `3.22.1`, target/compileSdk `35`, minSdk `29`, `arm64-v8a`).
- Protocol (`BuddyBleUuids`, `BuddyProtocolEnvelope` v1, `BinaryAudioFrame`, `DuplicateMessageGuard`), BLE (`AndroidBleGattClient`, `BleSessionCrypto`, `MockBleRobotTransport`), Wi-Fi (`WifiDiscoveryManager`, `WifiProvisioningCoordinator`), WebSocket (`BuddyWebSocketClient`), and Python Mock ESP32-S3 Robot (`firmware-integration/mock-robot/mock_buddy_robot.py`).

### Phases 3–4 — llama.cpp JNI & Adaptive AI
- Vendored pinned `llama.cpp` release tag `b9999` under `android/llama-jni/third_party/llama.cpp`.
- Implemented `buddy_llama_jni.cpp` / `BuddyLlama` / `BuddyLlamaManager` and `:ai-runtime:inference-engine` (`LocalInferenceEngine`).
- Implemented `:ai-runtime:inference-scheduler` (max 1 active local generation, max 3 queued requests, per-robot isolation) and `:ai-runtime:model-manager` (`DeviceCapabilityProfiler`, `ModelSelector`, `ModelManifestVerifier`, `ModelActivationManager`).

### Phases 5–8 — Audio, Multi-Robot Router, Memory, Security & Buddy Cloud
- `:ai-runtime:audio-engine` (`AudioPipeline`, `EnergyFrameVadDetector`, `SpeechToTextEngine`, `AndroidTextToSpeechEngine`, `BoundedAudioJitterBuffer`, barge-in cancellation) and `:ai-runtime:conversation-engine` (`RobotManager` up to 5 paired robots, `SafetyAndAllowlistCommandParser`, `ConversationRouter`).
- Compose UIs & Hilt ViewModels across all 8 `:features:*` modules and `:app` adaptive `NavigationBar`/`NavigationRail` shell.
- `:core:security` (`SecureTokenVault`, `Sha256Digest`, `SignatureVerifier`), `:core:database` (Room `BuddyDatabase`, `LocalFirstMemoryRepository`), `:core:network` (`OkHttpBuddyCloudClient`).
- `backend/` (FastAPI, PostgreSQL/SQLAlchemy 2.0 ORM, JWT + rotating refresh, `/api/v1/memory/*`, Ed25519-signed `/api/v1/models/*`, quota/consent-enforced `/api/v1/cloud-ai/session-token` & `/api/v1/usage/*`, audit logs, rate limiting, `/health`, `/ready`, `/metrics`) and `infrastructure/` (Docker Compose for FastAPI, PostgreSQL, Redis, MinIO, Prometheus, Grafana).

### Phases 9–10 — Google Play Store Release Readiness & Pilot Qualification Framework
- **Foreground Service & Manifest:** `BuddyRobotSessionService` + `BuddyRobotSessionCoordinator` (`connectedDevice|microphone`, user-perceptible notification, Stop Session & E-STOP PendingIntents, permission-gated types).
- **Release Signing & R8:** `app/build.gradle.kts` release `signingConfigs` reading `BUDDY_KEYSTORE_*` from Gradle properties/env vars (no hardcoded secrets) + hardened `app/proguard-rules.pro`.
- **Play Store Docs:** `docs/play-store/PRIVACY_POLICY.md`, `DATA_SAFETY.md`, `STORE_LISTING.md`, `RELEASE_CHECKLIST.md`, `PLAY_STORE_RELEASE.md`.
- **Benchmarking & Pilot Qualification:** `ModelBenchmarkRunner`, `DeviceQualificationRegistry` (rejects `UNTESTED`/`DEGRADED`/`REJECTED` pairs), `models/benchmark-profiles/device-profiles.json`, `docs/testing/LOCAL_PILOT_RUNBOOK.md`, `infrastructure/deployment/PILOT_LOCAL_RUNBOOK.md`, and Phase 10 security/load tests (`tests/security/test_replay_and_abuse.py`, `tests/performance/test_multi_robot_load.py`).

## 2. Exact Build & Test Verification Results
- **Android Build (`.\gradlew.bat assembleDebug bundleRelease --no-daemon`):** **PASS** (`BUILD SUCCESSFUL in 5m 37s`, including `:app:minifyReleaseWithR8`, `:app:shrinkBundleReleaseResources`, `:app:packageReleaseBundle`, and `:llama-jni` `arm64-v8a` CMake Release build).
  - Debug APK: `android/app/build/outputs/apk/debug/app-debug.apk` (`81,711,760` bytes / `77.93 MB`)
  - Release AAB: `android/app/build/outputs/bundle/release/app-release.aab` (`18,998,174` bytes / `18.12 MB`)
- **Android Unit Tests (`.\gradlew.bat testDebugUnitTest --no-daemon`):** **PASS** (`63` tests across `19` suites, `0` failures, `0` errors, `0` skipped).
- **Backend & Mock Robot Pytest (`tests/` + `firmware-integration/compatibility-tests/test_mock_robot.py`):** **PASS** (`21 passed in 15.15s`, `0` failed, `0` skipped).

## 3. Hardware Validation Status (Remaining Physical Pilot)
- **Physical Android Phones (`adb devices -l`):** `0` devices attached to this host during verification. On-device Qwen GGUF benchmarks across 3 Android device classes (4 GB / 6–8 GB / 12 GB+ RAM) must be executed with a physical USB-debugged phone using `docs/testing/LOCAL_PILOT_RUNBOOK.md`.
- **Real ESP32-S3 Mini Hardware:** `0` hardware runs yet. Existing ESP32-S3 Mini firmware source is external to this workspace; align UUIDs, pairing crypto, and I2S audio parameters against [INTEGRATION_CONTRACT.md](./firmware-integration/protocol-specification/INTEGRATION_CONTRACT.md) before physical robot testing.
