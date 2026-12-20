# ESP32-S3-N16R8 Car & Audio Companion — Firmware & Wiring Guide

This firmware ([buddy_esp32s3_bridge.ino](./buddy_esp32s3_bridge.ino)) runs the **Buddy Mobile AI** robot car on **ESP32-S3-N16R8 (16 MB Flash + 8 MB Octal PSRAM)** with a dual-core FreeRTOS architecture, dual-slot OTA rollback safety, and 100% protocol compatibility with the Android app (`BuddyBleUuids`, `BuddyProtocolEnvelope` v1, and `BinaryAudioFrame` `0x4244`).

---

## 1. Architecture Overview (Dual-Core FreeRTOS, Zero Loop Stalls)

| Task | Core | Priority | Responsibilities |
|---|---|---|---|
| **Audio Task** (`buddyAudioTask`) | **Core 1** | 5 (High) | Full-duplex `I2S_NUM_0` RX (`INMP441`, 16 kHz) & `I2S_NUM_1` TX (`MAX98357A`, 16 kHz) backed by **PSRAM ring/jitter buffers** (`64 KB` TX / `32 KB` RX), local synth chimes, quadratic volume curve `(vol/100)^2`, and smart mic echo gating + 40 ms fade-in |
| **Motion & Expression Task** (`buddyMotionOledTask`) | **Core 1** | 2 (~55–60 Hz) | Smooth 20 ms PWM motor ramping (stop bypasses ramp), non-blocking `HC-SR04` GPIO edge ISR, optional ADC battery monitor, and **100 kHz Hardware I2C** Cozmo-style vector eye engine with dirty-page diffing & live audio-reactive voice mouth |
| **Connectivity Task** (`buddyConnectivityTask`) | **Core 0** | 3 | Non-blocking Wi-Fi state machine + async scan, mDNS (`_buddy-robot._tcp`), WebSocket (`ws://` / `wss://` TLS), `DuplicateMessageGuard` (256-entry LRU), `auth_token` validation, NimBLE GATT (`CHAR_SESSION_CONTROL`, `CHAR_EVENT`), BLE advertising pause during active Wi-Fi WS, and OTA confirmation/pull |
| **Arduino `loop()`** | **Core 1** | 1 | USB Serial CLI diagnostics only (`vTaskDelay(50 ms)`) |

---

## 2. Complete ESP32-S3-N16R8 Pin Map

All pins are guarded at compile time (`static_assert`) against N16R8 Octal PSRAM/Flash (`GPIO 26–37`), native USB (`GPIO 19–20`), UART0 (`GPIO 43–44`), critical strapping pins (`GPIO 45–46`, `GPIO 0` except `BOOT`), and duplicate pin collisions.

### A. INMP441 Microphone (`I2S0 RX`)
| INMP441 Pin | ESP32-S3-N16R8 Pin | Power / Notes |
|---|---|---|
| `SCK` | **`GPIO 4`** | I2S0 Bit Clock |
| `WS` | **`GPIO 5`** | I2S0 Word Select (LRCLK) |
| `SD` | **`GPIO 6`** | I2S0 Serial Data In |
| `VDD` | **`3V3`** | **3.3V ONLY** (never connect INMP441 to 5V) |
| `GND` | **`GND`** | Common ground |
| `L/R` | **`GND`** | Left channel (firmware auto-reads both L & R slots) |

### B. MAX98357A Amplifier -> Speaker (`I2S1 TX`)
| MAX98357A Pin | ESP32-S3-N16R8 Pin | Power / Notes |
|---|---|---|
| `BCLK` | **`GPIO 7`** | I2S1 Bit Clock |
| `LRC` | **`GPIO 10`** | I2S1 Left/Right Clock |
| `DIN` | **`GPIO 11`** | I2S1 Serial Data Out |
| `VIN` | **`5V` rail** | Dedicated 5V buck rail recommended |
| `GND` | **`GND`** | Common ground |
| `SD` / `GAIN` | Check breakout schematic | SD low shuts the amp down. Floating pin behavior depends on the breakout resistors. |
| `Speaker + / -` | **4Ω / 8Ω 3W Speaker** | Connect directly to amp `+` and `-` terminals |

#### Silent speaker check

With motor power isolated, use USB serial at 115200 baud. Run `status`, then `beep`, wait one second and run `status` again. On the diagnostic build, compare the two I2S1 lines.

- If `ready=0`, inspect the boot log for channel allocation or initialization failure.
- If `write_errors` increases, record `last_error`. If neither counter advances, inspect the chime queue and audio task.
- An increase in `nonzero_frames` means the driver accepted samples. It does not confirm physical pin signals, power, or audible output.
- Disconnect power before inspecting connections. Check the speaker is across the amplifier's two output terminals. Verify SD configuration against the specific breakout's schematic and the [MAX98357A shutdown specification](https://www.analog.com/media/en/technical-documentation/data-sheets/MAX98357A-MAX98357B.pdf#page=17).

### C. 1.3" OLED Display (`128x64` Hardware `Wire` I2C0 @ `100 kHz`)
| 1.3" OLED Pin | ESP32-S3-N16R8 Pin | Power / Notes |
|---|---|---|
| `SDA` | **`GPIO 8`** | ESP32-S3 Hardware I2C0 `SDA` (100 kHz Standard Mode) |
| `SCL` (`SCK`) | **`GPIO 9`** | ESP32-S3 Hardware I2C0 `SCL` (100 kHz Standard Mode) |
| `VCC` (`VDD`) | **`3V3`** | 3.3V logic & power |
| `GND` | **`GND`** | Common ground |

> **Note:** 1.3" OLED modules almost always use the **SH1106** controller (2-pixel column offset at address `0x3C`). `BUDDY_OLED_IS_SH1106` is `1` by default; set to `0` if using a 0.96" SSD1306.

### D. L298N Motor Driver (2WD / 4WD Car Chassis, `1 kHz` LEDC PWM + 20 ms Ramp)
> **IMPORTANT:** Remove the **two black jumper caps** on `ENA` and `ENB` on the L298N board so the ESP32-S3 controls wheel speed with **1 kHz PWM** (`BUDDY_MOTOR_PWM_HZ = 1000`) and smooth 20 ms acceleration/deceleration ramping (`BUDDY_MOTOR_RAMP_STEP = 28`). `stop` and `BOOT` E-STOP bypass the ramp without a programmed delay. Physical stopping distance and latency are unverified.

| L298N Pin | ESP32-S3-N16R8 Pin | Function |
|---|---|---|
| `ENA` | **`GPIO 1`** | **Left Motors** PWM Speed (1 kHz LEDC, 8-bit) |
| `IN1` | **`GPIO 2`** | **Left Motors** Direction A (`OUT1`) |
| `IN2` | **`GPIO 3`** | **Left Motors** Direction B (`OUT2`) — output only (JTAG strap safe default) |
| `ENB` | **`GPIO 12`** | **Right Motors** PWM Speed (1 kHz LEDC, 8-bit) |
| `IN3` | **`GPIO 13`** | **Right Motors** Direction A (`OUT3`) |
| `IN4` | **`GPIO 21`** | **Right Motors** Direction B (`OUT4`) |
| `OUT1` / `OUT2` | Left DC Motor(s) | Wire left-front & left-rear motors in parallel |
| `OUT3` / `OUT4` | Right DC Motor(s) | Wire right-front & right-rear motors in parallel |
| `+12V` (`VMS`) | **Battery `+` (7.4V – 11.1V)** | 2S (`7.4–8.4V`) or 3S (`11.1V`) 18650 Li-ion pack via power switch |
| `GND` | **Battery `-` + ESP32 `GND`** | **MANDATORY:** Tie Battery `-`, L298N `GND`, and ESP32-S3 `GND` together! |

### E. Optional Sensors, Battery ADC & E-STOP Button
| Peripheral | Signal | ESP32-S3-N16R8 Pin | Notes |
|---|---|---|---|
| Front `HC-SR04` Ultrasonic | `TRIG` / `ECHO` | **`GPIO 18`** / **`GPIO 38`** | Set `#define BUDDY_ENABLE_ULTRASONIC 1`. Non-blocking `CHANGE` ISR. **Must** use `1kΩ / 2kΩ` voltage divider on `ECHO` (`5V -> 3.3V`) |
| Battery Voltage Sense | `VBAT` | **`GPIO 14`** | Set `#define BUDDY_ENABLE_BATTERY_ADC 1`. Wire via voltage divider (`<= 3.3V` at ADC); warns at `<= 15%`, locks motors at `<= 5%` |
| Head `SG90` Servos | `PAN` / `TILT` | **`GPIO 1` / `GPIO 2`** | Disabled by default (`BUDDY_ENABLE_SERVOS 0`; shares pins with L298N) |
| Onboard `BOOT` Button | `BTN` | **`GPIO 0`** | `FALLING` ISR requests a stop during motion. A separate press while latched clears the stop. Otherwise toggles the mic when idle |

---

## 3. Power Distribution Rules (Prevents Motor Brownout Resets)

```text
2S 18650 Battery (7.4V - 8.4V) ──► Main Switch ─┬──► L298N "+12V" terminal (+ 470µF–1000µF capacitor across +12V & GND)
                                                └──► 5V 3A Buck Converter ──► 5V Rail ──┬──► ESP32-S3 5V / VBUS
                                                                                        └──► MAX98357A VIN (+ optional HC-SR04)

ESP32-S3 3V3 Pin ──┬──► INMP441 VDD
                   └──► 1.3" OLED VCC

COMMON GROUND: Battery (-) ═══ L298N GND ═══ Buck GND ═══ ESP32-S3 GND ═══ MAX98357A GND ═══ OLED GND ═══ INMP441 GND
```
- **Do NOT power the ESP32-S3 from the L298N's onboard `5V` terminal** if your battery sags under motor stall. Use a dedicated 5V 3A buck converter with **shared `GND`**.
- If one side's wheels spin backward on `forward`, set `#define BUDDY_MOTOR_FLIP_LEFT true` or `#define BUDDY_MOTOR_FLIP_RIGHT true`.

---

## 4. Flashing & Build Settings (`ESP32-S3-N16R8`)

### Arduino IDE 2.x / `arduino-cli`
- **Arduino ESP32 Core:** `4.0.x` (Espressif `esp32:esp32`)
- **Required Libraries:** `ArduinoJson` (`7.x`), `WebSockets` (`Links2004/arduinoWebSockets 2.x`)
- **Board:** `ESP32S3 Dev Module` (`esp32:esp32:esp32s3`)
- **Flash Size:** `16MB (128Mb)` (`FlashSize=16M`)
- **Flash Mode:** `QIO 80MHz` (`FlashMode=qio`)
- **PSRAM:** `OPI PSRAM` (`PSRAM=opi`) *(mandatory for N16R8 — compile-time `#error` enforces `BOARD_HAS_PSRAM`)*
- **Partition Scheme:** `16M Flash (3MB APP/9.9MB FATFS)` (`PartitionScheme=app3M_fat9M_16MB`) — provides dual-slot OTA (`ota_0` 3 MB + `ota_1` 3 MB + `otadata` rollback)
- **USB CDC On Boot:** `Enabled` (`CDCOnBoot=cdc`)
- **USB Mode:** `Hardware CDC and JTAG` (`USBMode=hwcdc`)
- **CPU Frequency:** `240MHz (WiFi)` (`CPUFreq=240`)
- **Upload Speed:** `921600`

*(Note: Arduino IDE requires the `.ino` file to sit inside a folder named `buddy_esp32s3_bridge` when opening directly, or compile with `arduino-cli` from a matching folder.)*

### ESP-IDF Equivalent (`sdkconfig`)
- `CONFIG_IDF_TARGET_ESP32S3=y`
- `CONFIG_ESPTOOLPY_FLASHSIZE_16MB=y`
- `CONFIG_SPIRAM=y`, `CONFIG_SPIRAM_MODE_OCT=y`, `CONFIG_SPIRAM_SPEED_80M=y`
- `CONFIG_BOOTLOADER_APP_ROLLBACK_ENABLE=y`
- `CONFIG_BT_NIMBLE_ENABLED=y`
- `CONFIG_HTTPD_WS_SUPPORT=y`, `CONFIG_ESP_HTTPS_SERVER_ENABLE=y`
- Partition table with `ota_0` (3 MB), `ota_1` (3 MB), `otadata` (`0x2000`), `nvs` (`0x5000`).

---

## 5. Serial Monitor Bench Commands (`115200` baud)
- `status` — prints HW/FW version, active OTA slot, Wi-Fi/TLS state, battery %, motor PWM, heap & OPI PSRAM stats
- `pins` — prints the full ESP32-S3-N16R8 GPIO wiring map
- `i2c` — scans the 100 kHz Hardware I2C bus (`GPIO 8/9`)
- `oled` — re-initializes the OLED and displays an animated test frame
- `beep` — queues the local synth startup chime through MAX98357A
- `vol <0..100>` — adjusts speaker volume (quadratic curve)
- `f` / `b` / `l` / `r` / `s` — test Forward, Backward, Turn Left (with 100 ms anticipatory gaze), Turn Right, and instant Safety Stop
- `wifi <ssid> <pass>` — provisions Wi-Fi non-blockingly and saves to NVS
- `ota <http(s)://...bin>` — triggers safe OTA firmware download into standby `ota_0`/`ota_1` slot
- `ota_rollback` — rolls back to previous OTA partition and reboots
