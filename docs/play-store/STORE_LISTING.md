# Google Play Store Listing — Buddy Mobile AI

## App Identity
- **App Name:** Buddy Mobile AI
- **Package Name:** `com.buddy.mobile.ai`
- **Category:** Tools / Productivity (Companion Hardware)
- **Target Audience:** Ages 13+ (Hardware Companion / Robotics Enthusiasts & Consumers)

## Short Description (<= 80 chars)
On-device AI brain and multi-robot controller for Buddy ESP32-S3-N16R8 robots.

## Full Description
**Buddy Mobile AI** turns your Android smartphone into a private, high-capacity local AI host for up to 5 paired Buddy ESP32-S3-N16R8 physical robots.

### Key Capabilities
- **Local-First On-Device AI (Qwen GGUF):** Run quantized Qwen models directly on your `arm64-v8a` Android device via `llama.cpp` — works without internet and never bundles large weights in the APK.
- **Adaptive Hardware Profiling:** Automatically selects a model tier and context window (1024–4096 tokens) suited to your phone's RAM tier (4 GB to 12 GB+) and responds to thermal and OS memory pressure.
- **Multi-Robot Command Center:** Pair and manage up to 5 Buddy robots over BLE and Wi-Fi WebSockets with strictly isolated conversation context and memory namespaces per robot.
- **Explicit Audio Routing & Barge-In:** Choose between your robot's Wi-Fi microphone/speaker or your phone's microphone/speaker, with local Voice Activity Detection and instant TTS barge-in interruption.
- **Safety-First Motor Control:** Emergency **STOP** commands bypass AI inference queues immediately and map strictly through allowlisted robot actions bounded by ESP32-S3 firmware safety limits.
- **Optional Cloud & Memory Sync:** Sign in to Buddy Cloud for encrypted cross-device memory synchronization and authorized Gemini Live complex reasoning, with full in-app memory inspection and account deletion.

## Required Store Graphics & Assets (Pre-Submission)
- App Icon: 512 x 512 PNG (32-bit, no alpha)
- Feature Graphic: 1024 x 500 PNG/JPG
- Phone Screenshots (minimum 2, 16:9 or 9:16): Dashboard, Pairing, Conversation & Voice Routing, Models & Capability Profile, Memory Management
- Tablet / 7-inch & 10-inch Screenshots (showing adaptive `NavigationRail` layout)
