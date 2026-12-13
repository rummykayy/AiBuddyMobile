# Implementation Plan — Buddy Mobile AI

## Critical Proof-of-Concept Milestone
Before full commercial backend/subscription rollout, reach the end-to-end local AI POC:
> Android phone loads Qwen GGUF through JNI -> connects to ESP32-S3 over Wi-Fi -> receives robot audio/request -> generates local Qwen response -> streams audio/response back to robot speaker.

## Phased Roadmap

1. **Phase 1: Project Foundation (Current)**
   - Repository structure (`Buddy-Mobile-AI/`)
   - Multi-module Android Gradle project + `arm64-v8a` NDK/CMake shell
   - Initial architecture, setup, security, and firmware integration contract docs
2. **Phase 2: Robot Connectivity**
   - Central BLE UUID & GATT client (`DEVICE_INFO`, `PAIRING_CHALLENGE`, `SESSION_CONTROL`, `ROBOT_STATUS`, `COMMAND`, `EVENT`, `WIFI_PROVISION`)
   - Wi-Fi TLS WebSocket client + versioned envelope + binary audio framing
   - Mock ESP32-S3 robot server & GATT simulator for automated tests
3. **Phase 3: JNI & Local AI**
   - Vendor pinned `llama.cpp` release (`b4328` or verified release tag)
   - Implement `buddy_llama_jni.cpp` GGUF load, token streaming, cancellation, memory reporting
   - Verify real Qwen GGUF inference on single-thread native executor
4. **Phase 4: Adaptive AI & Multi-Robot Scheduler**
   - Device capability profiler (RAM, CPU, thermal, battery, storage)
   - `ModelSelector` + device benchmark registry
   - `RobotManager` supporting up to 5 paired robots, isolated contexts, priority safety commands
5. **Phase 5: Audio & Conversation Router**
   - Configurable audio source (robot mic over Wi-Fi vs phone mic)
   - AI router: Safety/Control -> Local Qwen -> Authenticated Gemini Live (if permitted & online) -> Offline Fallback
   - Cancellation / barge-in support
6. **Phase 6: Memory Architecture**
   - Room entities, sync queue, conflict resolution, memory deletion
   - FastAPI + PostgreSQL memory sync endpoints (`/api/v1/memory/*`)
7. **Phase 7: Security Hardening**
   - Authenticated BLE pairing, Android Keystore, short-lived tokens, signed manifests, audit logs
8. **Phase 8: Commercial Backend**
   - Identity, device registry, model catalogue, Gemini usage metering, subscription groundwork, Prometheus/Grafana
9. **Phase 9: Google Play Store Release**
   - App signing, AAB, R8, Data Safety, account/memory deletion UI, Foreground Service compliance
10. **Phase 10: Pilot & Qualification**
    - Multi-robot & multi-device-class benchmarking, offline resilience validation, cost validation
