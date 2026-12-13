# ESP32-S3 Mini Integration Guide

## Current Status of Your Wired ESP32-S3 (`COM7`)
Serial inspection (`COM7`, `115200` baud) showed your board currently boots **Pixel AI Robot (`ESP32-S3-N16R8`)** with:
- Free Internal SRAM: `~331 KB`, Free PSRAM: `~2.09 MB`
- Wi-Fi target: `'VeeRaVilla 2.4Ghz'`
- `INMP441` I2S0 mic at `16 kHz` and `MAX98357A` I2S1 speaker at `24 kHz`
- Existing local Qwen/Mavi HTTP endpoint (`192.168.18.9:8000`) + Gemini/SAM fallback.

Because the `Pixel AI Robot` sketch source is not located on this PC, **do not overwrite `COM7`** blindly.

## What `buddy_esp32s3_bridge.ino` Now Supports
- **Full BLE GATT Pairing & Encrypted Wi-Fi Provisioning:** Implements all 7 Buddy characteristics (`CHAR_DEVICE_INFO`, `CHAR_PAIRING_CHALLENGE` HMAC-SHA256 via `mbedtls`, `CHAR_WIFI_PROVISION` AES-256-GCM decrypt, `CHAR_ROBOT_STATUS`, `CHAR_COMMAND`, `CHAR_EVENT`, `CHAR_SESSION_CONTROL`) plus persistent `Preferences` Wi-Fi storage.
- **Automatic mDNS Wi-Fi Discovery:** Advertises `_buddy-robot._tcp` on port `8765` so tapping **Discover Wi-Fi** in the Android Pairing screen finds your ESP32-S3 IP automatically.
- **Two-Way 16 kHz PCM16 WebSocket Audio:** Receives `phone_to_robot` TTS frames (`onBuddySpeakerPcm16`), streams `robot_to_phone` mic frames (`sendBuddyMicPcm16`), and includes an optional standalone ESP32-S3 I2S driver (`#define BUDDY_ENABLE_I2S_AUDIO 1`) plus `upsample16kTo24kMono(...)` for `24 kHz` `MAX98357A` sketches.

## How to Integrate Without Losing Your Working Firmware
1. Open your original `Pixel AI Robot` Arduino/ESP-IDF project (or enable `BUDDY_ENABLE_I2S_AUDIO 1` in [buddy_esp32s3_bridge.ino](./buddy_esp32s3_bridge.ino) with your board's pins for standalone bridge mode).
2. Merge the BLE GATT service (`BuddyBleUuids`), `MDNS` setup, and WebSocket handler (`buddyWs` on port `8765`) into your sketch:
   - Wire `onBuddyAllowlistedCommand(...)` to your motor driver + ultrasonic obstacle stop.
   - Wire `onBuddySpeakerPcm16(...)` to your `MAX98357A` I2S output (using `upsample16kTo24kMono(...)` if your I2S TX runs at `24 kHz`, or switch I2S TX to `16 kHz` during `onBuddyAudioStart`).
   - Wire `onBuddyAudioStart(...)` / `onBuddyAudioEnd(...)` to start/stop your `INMP441` I2S mic capture loop and call `sendBuddyMicPcm16(pcm, len, isLastFrame)` when `direction == "robot_to_phone"` (`robotMicStreaming == true`).
   - Wire `onBuddyFallbackToEsp32Offline()` back to your existing local Qwen/Gemini/SAM loop whenever the phone disconnects (`15s` heartbeat timeout or `session.end`).
3. **Memory Note (512 KB SRAM / 2 MB PSRAM):** If simultaneous BLE + Wi-Fi WebSocket tightens free SRAM below ~80 KB, call `BLEDevice::deinit(false)` after Wi-Fi `session.start` succeeds and re-init BLE on Wi-Fi loss.
4. Once flashed, open the **Pairing** tab in the Android app, tap **Scan BLE Robots** or **Discover Wi-Fi** (or enter your ESP32-S3's IP on port `8765` with Dev LAN `ws://`), and tap **Pair & Connect Wi-Fi WebSocket**.
