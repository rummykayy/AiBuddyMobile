# Architecture — Buddy Mobile AI

## 1. Three-Tier System Architecture

```
+-----------------------------+        BLE GATT (Bootstrap/Control)        +-----------------------------+
|     Android Smartphone      | <========================================> |       ESP32-S3 Mini         |
|  (Primary Local AI Engine)  |                                            |    (Robot Controller)       |
|                             |     Wi-Fi TLS WebSocket + Binary Audio     |                             |
| - Jetpack Compose UI        | <========================================> | - Motors / Safety Guards    |
| - RobotManager (<=5 robots) |                                            | - Sensors / Mic / Speaker   |
| - llama.cpp JNI (Qwen GGUF) |                                            | - Existing Local Qwen       |
| - Gemini Live Client        |                                            |   (Offline Fallback)        |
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
4. **ESP32-S3 Preservation:** Existing ESP32-S3 Mini local Qwen and Gemini Live capabilities remain intact as offline/standalone fallback; Android acts as an external high-capacity AI host.
