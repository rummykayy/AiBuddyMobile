# Test Plan — Buddy Mobile AI

## Verification Separation Rule
All test reports MUST clearly distinguish **Simulated / Mock Robot tests** from **Real ESP32-S3-N16R8 Hardware tests**.

## Test Pyramid
1. **Unit Tests:** `ModelSelector`, `ConversationRouter`, `MemoryManager`, `RobotSessionManager`, `ProtocolSerializer`, token/auth validation.
2. **Integration Tests:** Mock BLE GATT pairing, TLS WebSocket messaging, `llama.cpp` JNI load/stream/unload, Room + FastAPI memory sync, signed model download & verification, offline fallback transitions.
3. **Security Tests:** Cross-account isolation, cross-robot context isolation, replay/duplicate command suppression, invalid GGUF/signature rejection, expired token handling.
4. **Performance & Qualification Tests:** 3+ Android device classes (4GB / 6-8GB / 12GB+), TTFT, tokens/sec, peak RSS, thermal throttling, battery drain, reconnect latency, up to 5 paired robots.
