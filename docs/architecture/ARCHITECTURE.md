# Architecture — Buddy Mobile AI

## 1. Three-Tier System Architecture

```
+-----------------------------+        BLE GATT (Bootstrap/Control)        +-----------------------------+
|     Android Smartphone      | <========================================> |      ESP32-S3-N16R8         |
|  (Primary Local AI Engine)  |                                            |    (16MB Flash / 8MB PSRAM) |
|                             |     Wi-Fi TLS WebSocket + Binary Audio     |                             |
| - Jetpack Compose UI        | <========================================> | - FreeRTOS Dual-Core Tasks  |
| - RobotManager (<=5 robots) |                                            | - L298N PWM + E-STOP (GPIO0)|
| - llama.cpp JNI (KV-reuse)  |                                            | - INMP441 I2S0 / MAX98357A  |
| - Gemini Live Client (WS)   |                                            | - 400kHz HW I2C Cozmo OLED  |
| - Room Local-First Memory   |                                            +-----------------------------+
+--------------+--------------+
               |
               | HTTPS REST (TLS 1.3, Short-lived JWT)
               v
+-----------------------------+
|        Buddy Cloud          |
|   (FastAPI + PostgreSQL)    |
|                             |
| - Identity & Device Reg     |
| - Memory Sync & Deletion    |
| - Signed Model Catalogue    |
| - Gemini Metering & Billing |
+-----------------------------+
```

## 2. Android Modular Structure

- `:app` — Application shell, DI root, top-level navigation, foreground services.
- `:core:common` — Domain invariants, concurrency limits (`BuddyLimits`), allowlisted robot actions.
- `:core:database` — Room database, entities, DAOs, local sync queue.
- `:core:network` — HTTPS/OkHttp clients, token refresh interceptors, TLS configuration.
- `:core:security` — Android Keystore, EncryptedSharedPreferences, signature & SHA-256 verifiers.
- `:features:*` — Onboarding, Dashboard, Pairing, Conversation, Models, Memory, Settings, Subscription.
- `:ai-runtime:*` — Model manager, inference engine, single-generation scheduler, conversation router, audio pipeline.
- `:robot-connectivity:*` — BLE GATT client, Wi-Fi provisioning/discovery, TLS WebSocket transport, shared protocol schemas.
- `:llama-jni` — C++/CMake NDK bridge (`arm64-v8a`) to pinned `llama.cpp`.

## 3. Architectural Guardrails

1. **Motor Safety Separation:** Motor control never waits on the LLM scheduler. Safety commands (`STOP`) bypass AI queues and are independently enforced by ESP32-S3 firmware.
2. **Thread Isolation:** Native `llama.cpp` inference runs exclusively on a dedicated background native thread (`buddy-llama-native`), never on the Android main/UI thread.
3. **Multi-Robot Isolation:** Each paired robot maintains its own `robot_id`, `session_id`, queue, audio stream state, and memory namespace.
4. **ESP32-S3-N16R8 Resilience:** `firmware-integration/esp32-integration/buddy_esp32s3_bridge.ino` provides deterministic dual-core audio buffering (OPI PSRAM), local reaction chimes, non-blocking ultrasonic safety, and offline acknowledgment alongside Android's local Qwen and cloud Gemini Live modes.
