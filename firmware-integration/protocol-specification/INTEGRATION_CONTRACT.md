# MAVI AI — ESP32-S3-N16R8 Firmware Integration Contract

## 1. Verified Target Hardware & Firmware Location

- **Firmware Source:** [buddy_esp32s3_bridge.ino](../esp32-integration/buddy_esp32s3_bridge.ino) (`fw_ver = "1.0.0-n16r8"`, `hw_rev = "ESP32-S3-N16R8"`)
- **Target Module:** **ESP32-S3-N16R8** (16 MB QIO Flash, 8 MB Octal OPI PSRAM, 512 KB internal SRAM)
- **Dual-Slot OTA:** `app3M_fat9M_16MB` (`ota_0` 3 MB + `ota_1` 3 MB + `otadata` rollback). Boot-time health check calls `esp_ota_mark_app_valid_cancel_rollback()` or triggers automatic rollback via `esp_ota_mark_app_invalid_rollback_and_reboot()`.
- **Mock Test Double:** [mock_buddy_robot.py](../mock-robot/mock_buddy_robot.py) + [test_mock_robot.py](../compatibility-tests/test_mock_robot.py)
- **Android Protocol Registry:** `BuddyBleUuids.kt`, `BuddyProtocolEnvelope.kt`, `ProtocolPayloads.kt`, `BinaryAudioFrame.kt`

---

## 2. Verified Hardware Pinout & Safety Constraints

- **Compile-Time N16R8 Guard:** `buddyIsAllowedN16R8Gpio` + `static_assert` forbids `GPIO 26–37` (Flash/Octal PSRAM), `GPIO 19–20` (Native USB), `GPIO 43–44` (UART0), `GPIO 45–46` (critical strapping), `GPIO 0` (reserved for `BOOT` E-STOP button only), and duplicate pin assignments. (`GPIO 3` is permitted for `BUDDY_MOTOR_IN2_PIN` unless `BUDDY_STRICT_FORBID_GPIO3 == 1`.)
- **INMP441 Mic (`I2S_NUM_0` RX, 16 kHz):** `SCK = GPIO 4`, `WS = GPIO 5`, `SD = GPIO 6`
- **MAX98357A Speaker (`I2S_NUM_1` TX, 16 kHz):** `BCLK = GPIO 7`, `LRC = GPIO 10`, `DIN = GPIO 11`
- **1.3" SH1106/SSD1306 OLED (Hardware `Wire` I2C0 @ 100 kHz):** `SDA = GPIO 8`, `SCL = GPIO 9`, Addr `0x3C`
- **L298N Dual H-Bridge (1 kHz LEDC PWM, 20 ms ramp):** Left `ENA = GPIO 1, IN1 = GPIO 2, IN2 = GPIO 3`; Right `ENB = GPIO 12, IN3 = GPIO 13, IN4 = GPIO 21`
- **Optional HC-SR04 Ultrasonic (`CHANGE` ISR):** `TRIG = GPIO 18`, `ECHO = GPIO 38` (via 5V->3.3V resistor divider)
- **Optional Battery Voltage ADC:** `VBAT = GPIO 14` (compile toggle `BUDDY_ENABLE_BATTERY_ADC`)
- **Onboard BOOT E-STOP (`FALLING` ISR):** `GPIO 0`

---

## 3. Contract Verification Matrix

| Item | Status | Contract Specification |
|---|---|---|
| **BLE Service & Characteristics** | **Verified** | Service `b0dd1000-7a3e-4c19-9b4a-1e8f2c000000`; `DEVICE_INFO` (`b0dd1001`, Read), `PAIRING_CHALLENGE` (`b0dd1002`, Write+Notify), `SESSION_CONTROL` (`b0dd1003`, Write), `ROBOT_STATUS` (`b0dd1004`, Read+Notify), `COMMAND` (`b0dd1005`, Write), `EVENT` (`b0dd1006`, Notify), `WIFI_PROVISION` (`b0dd1007`, Write). Matches `BuddyBleUuids.kt`. |
| **BLE Pairing & Provisioning Crypto** | **Verified** | Phone writes `[16B nonce \|\| 32B HMAC-SHA256(secret, nonce \|\| robot_id)]` to `b0dd1002`; firmware verifies in constant time and notifies `[0x01]`/`[0x00]`. Encrypted Wi-Fi JSON `{"ssid","psk","ws_port","use_tls"}` sent to `b0dd1007` using `[12B IV \|\| AES-256-GCM ciphertext+tag]`. |
| **BLE Session Control & Events** | **Verified** | `CHAR_SESSION_CONTROL` (`b0dd1003`) accepts authenticated JSON actions (`start`, `end`, `estop_reset`, `status`, `volume`). `CHAR_EVENT` (`b0dd1006`) emits JSON notifications (`ble_paired`, `wifi_connected`, `wifi_failed`, `safety_stop`, `obstacle_stop`, `low_battery`, `ble_command_ack`, `ota_confirmed`). |
| **Wi-Fi Discovery & TLS (`ws://` / `wss://`)** | **Verified** | mDNS advertises `_buddy-robot._tcp` on `ws_port` (default `8765`) with TXT records (`robot_id`, `hw`, `fw`, `tls`). `use_tls` is persisted in NVS; `esp_https_server` (`wss://`) activates when `use_tls=true` and PEM server cert/key are provisioned. BLE advertising pauses during active Wi-Fi WS sessions. |
| **WebSocket Envelope & Security** | **Verified** | `BuddyProtocolEnvelope` (`protocol_version = 1`). Bounded 256-entry LRU `DuplicateMessageGuard` drops duplicate/empty `message_id`s. `session.start` validates `auth_token` in constant time (`BUDDY_WS_AUTH_TOKEN`, `"session-<session_id>"`, BLE-issued token, or `BUDDY_SHARED_SECRET`). |
| **Binary Audio Frames (`0x4244`)** | **Verified** | 16-byte Big-Endian header (`magic=0x4244`, `version=1`, `flags` bit 0=`isLastFrame`, `streamIdHash`, `sequence`, `timestampMs`) + 16 kHz mono PCM16 (20 ms / 320 samples / 640 bytes per frame), buffered in PSRAM ring buffers (`64 KB` TX, `32 KB` RX) with speaker echo gating. |
| **Allowlisted Motor Commands & E-STOP** | **Verified** | Only `stop`, `forward`, `backward`, `turn_left`, `turn_right`, `nod`, `shake_head`, `idle` are accepted (`COMMAND_REJECTED` otherwise). Smooth 20 ms PWM ramp with ~100 ms anticipatory OLED gaze before turns; `stop`, `BOOT` button ISR, ultrasonic obstacle, and 25 s heartbeat timeout trigger instant 0 ms stop. |
| **Offline Fallback** | **Verified** | `session.end`, WebSocket disconnect, or 25 s heartbeat timeout immediately stops motors, switches `ai_mode` to `esp32_offline`, clears audio streams, and resumes BLE advertising. |
