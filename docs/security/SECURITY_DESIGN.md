# Security Design — Buddy Mobile AI

## Threat Model & Controls

1. **Credential Storage:** Short-lived JWT access tokens and refresh tokens stored using Android Keystore-backed `EncryptedSharedPreferences`. No Gemini API keys or admin secrets in APK or firmware.
2. **Robot Pairing & Session Auth:** BLE authenticated pairing challenge binds `robot_id` and per-device secret; WebSocket sessions require signed session tokens.
3. **Motor & Safety Isolation:** AI responses cannot emit arbitrary motor voltages/pins. Only `AllowlistedRobotAction` commands are accepted, and ESP32-S3 enforces obstacle/safety stop autonomously.
4. **Model & OTA Integrity:** Ed25519/ECDSA manifest signature + SHA-256 verification before loading any GGUF or staging any ESP32 OTA package.
5. **Tenant & Robot Isolation:** Database keys and API queries enforce `(account_id, robot_id)` ownership on every request.
