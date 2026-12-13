# ESP32-S3 Mini Additive Integration Guide

## Current Status of Your Wired ESP32-S3 (`COM7`)
Serial inspection (`COM7`, `115200` baud) showed your board currently boots **Pixel AI Robot (`ESP32-S3-N16R8`)** with:
- Free Internal SRAM: `~331 KB`, Free PSRAM: `~2.09 MB`
- Wi-Fi target: `'VeeRaVilla 2.4Ghz'`
- Existing local Qwen/Mavi HTTP endpoint (`192.168.18.9:8000`) + Gemini/SAM fallback.

Because the `Pixel AI Robot` sketch source is not located on this PC, **do not overwrite `COM7`** blindly.

## How to Integrate Without Losing Your Working Firmware
1. Open your original `Pixel AI Robot` Arduino/ESP-IDF project.
2. Merge the BLE GATT service (`BuddyBleUuids`) and WebSocket handler (`buddyWs` on port `8765`) from [buddy_esp32s3_bridge.ino](./buddy_esp32s3_bridge.ino) into your sketch:
   - Wire `onBuddyAllowlistedCommand(...)` to your motor driver + ultrasonic obstacle stop.
   - Wire `onBuddySpeakerPcm16(...)` to your existing MAX98357A I2S output.
   - Wire `onBuddyAudioStart(...)` / `onBuddyAudioEnd(...)` to start/stop your INMP441 I2S microphone capture loop and call `sendBuddyMicPcm16(pcm, len, isLastFrame)` when `direction == "robot_to_phone"` (`robotMicStreaming == true`).
   - Wire `onBuddyFallbackToEsp32Offline()` back to your existing local Qwen/Gemini/SAM loop whenever the phone disconnects (`15s` heartbeat timeout or `session.end`).
3. **Audio Contract (24 kHz MAX98357A vs 16 kHz PCM):**
   - Buddy's WebSocket `BinaryAudioFrame` ("BD" v1, 16-byte header) and `audio.start` contract use **16,000 Hz, mono (1 channel), 16-bit signed little-endian PCM (`pcm_s16le`), 20 ms frames (640 bytes/frame)** in both directions.
   - Android TTS automatically resamples WAV output (22.05 kHz / 24 kHz) down to **16 kHz mono PCM16** before streaming `phone_to_robot` frames.
   - If your existing `Pixel AI Robot` sketch runs its **MAX98357A I2S TX** output at **24 kHz**, either switch I2S TX to **16 kHz** inside `onBuddyAudioStart(..., "phone_to_robot", 16000, 1)` (e.g. `i2s_set_clk(..., 16000, ...)`), or upsample `onBuddySpeakerPcm16(pcm, len)` from 16 kHz to 24 kHz (3:2 interpolation) before writing to DMA—otherwise playback will sound 1.5x fast and high-pitched.
   - For `robot_to_phone`, capture/resample your I2S mic to **16 kHz mono PCM16** before passing chunks to `sendBuddyMicPcm16(...)`.
4. **Memory Note (512 KB SRAM / 2 MB PSRAM):** If simultaneous BLE + Wi-Fi WebSocket tightens free SRAM below ~80 KB, call `BLEDevice::deinit(false)` after Wi-Fi `session.start` succeeds and re-init BLE on Wi-Fi loss.
5. Once flashed, open the **Pairing** tab in the Android app, enter your ESP32-S3's IP (`port 8765`, TLS toggle off for local LAN dev unless TLS cert is provisioned), and tap **Connect**.
