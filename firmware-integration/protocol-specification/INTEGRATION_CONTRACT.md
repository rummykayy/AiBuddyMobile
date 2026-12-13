# ESP32-S3 Mini Firmware Integration Contract

## 1. Workspace Inspection Findings

- **Active workspace (`d:\Project\AIBuddyRobot_Mobile`)**: Empty at project creation. No ESP32-S3 Mini firmware source code is located inside this workspace.
- **Sibling folders observed in `D:\Project\` (outside workspace, read-only)**:
  - Prototype Arduino/ESP32-CAM and ESP32-WROOM-32 sketches (`ai_buddy_robot`, `with llama`, `AIRobot`, `mavi_one`) use INMP441 (I2S 16 kHz mono 16-bit PCM) and MAX98357A (I2S speaker) communicating via HTTP to a laptop brain server.
  - Reference `xiaozhi-esp32` directory includes `sdkconfig.defaults.esp32s3`.
- **Unverified target firmware**: The commercial **ESP32-S3 Mini** (4MB Flash, 2MB PSRAM, 512KB SRAM, 384KB ROM) firmware with existing `llama.cpp`, Qwen, and Gemini Live integration is **NOT present in this workspace**.

## 2. Integration Policy (Mandatory)

1. Do **not** overwrite, modify, or rewrite existing ESP32 firmware.
2. Do **not** fabricate hardware pin assignments, I2S clock pins, ADC battery dividers, or undocumented GATT/WebSocket behavior.
3. All Android connectivity in Phase 2 MUST integrate against this explicit contract + a **Mock Robot** simulator until the actual ESP32-S3 Mini firmware repository/contract is inspected and verified.

## 3. Contract Verification Checklist (Required Before Hardware Testing)

| Item | Status | Notes |
|---|---|---|
| Exact ESP32-S3 Mini BLE Service & Characteristic UUIDs | Pending firmware inspection | Draft UUIDs defined in `BuddyBleUuids.kt` |
| BLE Pairing / Challenge-Response Cryptographic Scheme | Pending firmware inspection | ECDH/HMAC-SHA256 challenge proposed |
| Wi-Fi TLS Certificate / PSK / Provisioning Flow | Pending firmware inspection | Provisioned over encrypted BLE `WIFI_PROVISION`; verify if ESP32-S3 SRAM (512KB) supports concurrent mbedTLS `wss://` + BLE or requires BLE handoff disconnect |
| Audio Codec, Sample Rate, Frame Size over WebSocket | Pending firmware inspection | Draft: PCM 16kHz 16-bit mono or Opus; verify I2S hardware |
| Emergency Stop & Allowlisted Motor Command Mapping | Pending firmware inspection | `AllowlistedRobotAction` in `core:common` |
| Offline Fallback Handover Signal | Pending firmware inspection | `session.end` or heartbeat timeout triggers ESP32 local mode |
