# Security Policy — Buddy Mobile AI

## Mandatory Security Invariants

1. **No Embedded Secrets:** Never commit or bundle Gemini API keys, cloud admin credentials, database passwords, or private signing keys inside the Android APK, ESP32 firmware, or Git repository.
2. **Motor Safety Isolation:** LLM outputs MUST NEVER directly drive robot motors. All commands map to an allowlisted schema (`AllowlistedRobotAction`), and the ESP32-S3 firmware independently enforces physical safety bounds and emergency-stop priority.
3. **Account & Robot Isolation:** Every memory record, session ID, and conversation context is strictly scoped by `(account_id, robot_id)`. Cross-account or cross-robot leakage is treated as a critical security defect.
4. **Verified Models & OTA Only:** Never load GGUF models or flash firmware packages without verifying cryptographic signatures and SHA-256 checksums.
5. **Cloud Audio Minimization:** Do not upload continuous raw microphone audio to cloud services by default; require explicit user action/permission and short-lived backend-issued credentials for Gemini Live.

See [docs/security/SECURITY_DESIGN.md](./docs/security/SECURITY_DESIGN.md) for detailed architecture controls.
