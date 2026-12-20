# Privacy Policy — Buddy Mobile AI

**Effective Date:** 2026-12-13  
**Applies To:** Buddy Mobile AI (`com.buddy.mobile.ai`)

## 1. Overview
Buddy Mobile AI is a companion application for ESP32-S3-N16R8 Buddy robots. The app is designed around **local-first AI processing**: on-device Qwen GGUF models run locally on your smartphone via `llama.cpp`, and continuous microphone audio is **never** uploaded to cloud servers by default.

## 2. Information We Process

### 2.1 Account & Authentication Data (Optional Cloud Features)
If you create a Buddy Cloud account to enable cross-device memory sync or Gemini Live cloud AI:
- Email address and display name
- Authentication session tokens (stored locally in Android Keystore-backed `EncryptedSharedPreferences`)
- Subscription tier and cloud AI quota usage counters (request counts and audio seconds, not raw audio recordings)

### 2.2 Paired Robot Metadata & Local Memory
- Paired robot identifiers (`robot_id`), display names, and encrypted pairing secrets (up to 5 paired robots)
- Conversation turns and approved memory items (`SESSION`, `SHORT_TERM`, `LONG_TERM`, `USER_PREFERENCE`, `ROBOT_CONFIG`), strictly isolated per `(account_id, robot_id)`
- Stored locally in the app's Room database (`BuddyDatabase`) and optionally synchronized to Buddy Cloud if you sign in and enable sync

### 2.3 Microphone & Audio Data
- Audio input is explicitly routed either from your paired robot's microphone over local Wi-Fi or from your smartphone's microphone (`RECORD_AUDIO`) only during an active user-initiated session (`BuddyRobotSessionService`).
- Voice Activity Detection (VAD) and Speech-to-Text (STT) are designed for on-device processing.
- Raw microphone audio is **not** stored as memory items and is **not** streamed to cloud AI unless you explicitly grant consent and activate a cloud session.

### 2.4 Bluetooth & Local Network Data
- `BLUETOOTH_SCAN` (with `neverForLocation`) and `BLUETOOTH_CONNECT` (or legacy API 29–30 Bluetooth/Location permissions) are used strictly to discover, authenticate, and provision Wi-Fi credentials to your physical Buddy ESP32-S3-N16R8 robot.
- `ACCESS_WIFI_STATE` / `CHANGE_WIFI_STATE` are used for local mDNS (`_buddy-robot._tcp.`) discovery and LAN WebSocket connectivity.

## 3. Data Retention & User Deletion Rights
- **Memory Deletion:** You can inspect and delete individual memories or clear per-robot context directly in the **Memory** and **Conversation** screens. Deletions propagate to Buddy Cloud via `/api/v1/memory/{memory_id}` and `/api/v1/memory/sync`.
- **Account Deletion:** You can permanently delete your Buddy Cloud account and associated server-side records in **Onboarding / Account & Consent**, which calls `DELETE /api/v1/auth/account` and clears local `TokenVault` credentials.
- **Uninstalling the App:** Removes all local Room database records, Keystore-encrypted tokens, and downloaded GGUF model files.

## 4. Security Measures
- TLS (`https://` and `wss://`) enforced in release builds (`allowCleartextForDev = false`)
- Android Keystore AES-256-GCM encryption for stored credentials (`SecureTokenVault`)
- Cryptographic signature (Ed25519/ECDSA) and SHA-256 verification before activating downloaded GGUF models
- Physical motor safety commands (`AllowlistedRobotAction`) independently bounded by ESP32-S3 firmware
