# Buddy Mobile AI

Commercial Android application and phone-powered AI compute platform for **Buddy** ESP32-S3 Mini robots.

## Architecture Summary

- **Android Smartphone (Primary Local AI Compute):** Hosts adaptive Qwen GGUF inference via `llama.cpp` + Android NDK/JNI (`arm64-v8a`), audio orchestration, multi-robot session management, local-first memory (Room), and authenticated Gemini Live cloud routing.
- **ESP32-S3 Mini (Robot Controller & Offline Fallback):** Preserves existing firmware responsibilities (motors, sensors, audio hardware, safety enforcement, and existing smaller-capability offline Qwen / Gemini fallback). Never rewritten unnecessarily; integrated via documented BLE + Wi-Fi WebSocket contracts.
- **Buddy Cloud (Backend):** Identity, device registry, memory synchronization, signed model catalogue, Gemini usage metering, and subscription management.

## Repository Layout

- `android/` — Multi-module Kotlin + Jetpack Compose + NDK/JNI Android Gradle project
- `backend/` — FastAPI + PostgreSQL + Redis Buddy Cloud services (Phase 6/8)
- `firmware-integration/` — ESP32-S3 Mini integration contracts, mock robot, compatibility tests
- `infrastructure/` — Docker Compose, database migrations, Prometheus/Grafana monitoring
- `models/` — Signed model manifests, licensing records, device benchmark profiles
- `docs/` — Architecture, protocol, security, setup, testing, and Play Store documentation
- `tests/` — Cross-system unit, integration, performance, security, and compatibility suites

## Current Phase

**Phase 1: Project Foundation** — Repository structure, multi-module Android Gradle + NDK shell, initial architecture and firmware integration contracts. See [PROJECT_STATUS.md](./PROJECT_STATUS.md) and [IMPLEMENTATION_PLAN.md](./IMPLEMENTATION_PLAN.md).
