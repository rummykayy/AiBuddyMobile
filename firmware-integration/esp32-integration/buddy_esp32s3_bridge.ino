/*
 * Buddy Mobile AI — Commercial-Grade ESP32-S3-N16R8 Companion & Car Firmware
 * (Dual-Core FreeRTOS + 8 MB OPI PSRAM Ring Buffers + Dual-Slot OTA + 100 kHz HW I2C Cozmo OLED
 *  + Full-Duplex 16 kHz I2S0/I2S1 + Synth Chimes + Smooth L298N Ramp + Non-Blocking HC-SR04 + BLE/WS/WSS)
 *
 * Target Hardware: ESP32-S3-N16R8 (16 MB Flash, 8 MB Octal PSRAM)
 *
 * Complete ESP32-S3-N16R8 Pin Configuration (100% conflict-free with USB-JTAG, Octal PSRAM, & Strapping):
 *   1. INMP441 Digital Mic     (I2S0 RX) : SCK = GPIO4,  WS  = GPIO5,  SD  = GPIO6  (VDD=3V3, GND=GND, L/R=GND)
 *   2. MAX98357A Amp -> Spk    (I2S1 TX) : BCLK= GPIO7,  LRC = GPIO10, DIN = GPIO11 (VIN=5V,  GND=GND)
 *   3. 1.3" OLED Display       (I2C0 HW) : SDA = GPIO8,  SCL = GPIO9                (VCC=3V3, GND=GND, 100 kHz, 0x3C)
 *   4. L298N Motor Driver      (LEDC+IO) : ENA = GPIO1,  IN1 = GPIO2,  IN2 = GPIO3  (Left Motors,  1 kHz PWM, no jumper)
 *                                          ENB = GPIO12, IN3 = GPIO13, IN4 = GPIO21 (Right Motors, 1 kHz PWM, no jumper)
 *   5. Optional HC-SR04 Front  (ISR)     : TRIG= GPIO18, ECHO= GPIO38               (ECHO via 1k/2k 5V->3.3V divider)
 *   6. Optional Battery ADC    (ADC2)    : VBAT= GPIO14                             (via resistor divider -> 3.3V max)
 *   7. Optional SG90 Servos    (LEDC)    : Disabled by default (GPIO1/GPIO2 used by L298N)
 *   8. Onboard BOOT Button     (ISR/IN)  : BTN = GPIO0                              (Instant E-STOP / Mic toggle)
 *
 * Reserved / Strictly Forbidden on ESP32-S3-N16R8:
 *   - GPIO19, GPIO20         : Native USB D- / D+ (Serial & Flashing)
 *   - GPIO26 .. GPIO37       : SPI Flash & Octal PSRAM (N16R8 crashes if touched!)
 *   - GPIO45, GPIO46         : Critical VDD_SPI / Boot Strapping pins
 *   - GPIO43, GPIO44         : UART0 TX / RX
 *   - GPIO0                  : Boot Strapping (reserved solely for BOOT E-STOP button input)
 *   - GPIO3                  : JTAG Strapping (allowed solely as L298N IN2 output; never set as input pull-up)
 *
 * Required Arduino Core & Libraries:
 *   - Espressif ESP32 Arduino Core 4.0.x (WiFi, Wire, BLE, ESPmDNS, Preferences, Update, HTTPClient, psa/crypto, IDF)
 *   - ArduinoJson 7.x (Benoit Blanchon)
 *   - WebSocketsServer (Links2004/arduinoWebSockets 2.x)
 */

#include <Arduino.h>
#include <WiFi.h>
#include <WiFiClientSecure.h>
#include <Wire.h>
#include <ESPmDNS.h>
#include <Preferences.h>
#include <BLE.h>
#include <Update.h>
#include <HTTPClient.h>
#include <ArduinoJson.h>      // ArduinoJson 7.x
#include <WebSocketsServer.h> // Links2004/arduinoWebSockets
#include <psa/crypto.h>
#include <esp_wifi.h>
#include <esp_heap_caps.h>
#include <esp_ota_ops.h>
#include <esp_partition.h>
#include <esp_https_server.h>
#include <driver/i2s_std.h>
#include <freertos/FreeRTOS.h>
#include <freertos/task.h>
#include <freertos/queue.h>
#include <math.h>
#include <string.h>

// ============================================================================
//  TARGET & N16R8 BOARD SANITY GUARDS
// ============================================================================
#if !defined(CONFIG_IDF_TARGET_ESP32S3)
#error "MAVI AI firmware targets ESP32-S3-N16R8 only. Select Board: ESP32S3 Dev Module."
#endif

#if !defined(BOARD_HAS_PSRAM)
#error "ESP32-S3-N16R8 requires OPI PSRAM enabled! In Arduino IDE: Tools -> PSRAM -> OPI PSRAM."
#endif

// ============================================================================
//  FEATURE TOGGLES
// ============================================================================
#define BUDDY_ENABLE_I2S_AUDIO          1   // INMP441 Mic (I2S0 RX) + MAX98357A Amp->Speaker (I2S1 TX)
#define BUDDY_ENABLE_OLED               1   // 1.3" SH1106 (or 0.96" SSD1306) 128x64 100 kHz HW I2C OLED
#define BUDDY_ENABLE_L298N              1   // L298N Dual H-Bridge DC Car Motor Driver (4WD / 2WD)
#define BUDDY_ENABLE_ULTRASONIC         0   // Set to 1 if front HC-SR04 obstacle sensor is wired (TRIG=18, ECHO=38)
#define BUDDY_ENABLE_BATTERY_ADC        0   // Set to 1 if battery voltage divider is wired to BUDDY_BATTERY_ADC_PIN
#define BUDDY_ENABLE_SERVOS             0   // Disabled by default (GPIO1/GPIO2 used by L298N ENA/IN1)
#define BUDDY_ENABLE_WSS_TLS            1   // Enable esp_https_server WSS support when use_tls=true & certs exist
#define BUDDY_ENABLE_OPUS_CODEC         0   // Set to 1 when esp_audio_codec/libopus is linked for 24-32 kbps Opus
#define BUDDY_ALLOW_WS_FALLBACK_NO_CERT 1   // Allow ws:// fallback if use_tls=true was requested before certs loaded
#define BUDDY_STRICT_FORBID_GPIO3       0   // Set to 1 if you rewire L298N IN2 away from JTAG strap GPIO3

// ============================================================================
//  COMPLETE ESP32-S3-N16R8 PIN CONFIGURATION
// ============================================================================

// 1) INMP441 Microphone (I2S_NUM_0 RX)
#define BUDDY_MIC_I2S_PORT              I2S_NUM_0
#define BUDDY_MIC_SCK_PIN_NUM           4
#define BUDDY_MIC_WS_PIN_NUM            5
#define BUDDY_MIC_SD_PIN_NUM            6
#define BUDDY_MIC_SCK_PIN               ((gpio_num_t)BUDDY_MIC_SCK_PIN_NUM)
#define BUDDY_MIC_WS_PIN                ((gpio_num_t)BUDDY_MIC_WS_PIN_NUM)
#define BUDDY_MIC_SD_PIN                ((gpio_num_t)BUDDY_MIC_SD_PIN_NUM)

// 2) MAX98357A Amplifier -> Speaker (I2S_NUM_1 TX)
#define BUDDY_SPK_I2S_PORT              I2S_NUM_1
#define BUDDY_SPK_BCLK_PIN_NUM          7
#define BUDDY_SPK_LRC_PIN_NUM           10
#define BUDDY_SPK_DIN_PIN_NUM           11
#define BUDDY_SPK_BCLK_PIN              ((gpio_num_t)BUDDY_SPK_BCLK_PIN_NUM)
#define BUDDY_SPK_LRC_PIN               ((gpio_num_t)BUDDY_SPK_LRC_PIN_NUM)
#define BUDDY_SPK_DIN_PIN               ((gpio_num_t)BUDDY_SPK_DIN_PIN_NUM)

// 3) 1.3" OLED Display 128x64 Hardware I2C0 @ 100 kHz
#define BUDDY_OLED_SDA_PIN              8
#define BUDDY_OLED_SCL_PIN              9
#define BUDDY_OLED_I2C_HZ               100000UL
#define BUDDY_OLED_I2C_ADDR             0x3C
#define BUDDY_OLED_IS_SH1106            1   // 1 = 1.3" SH1106 (2-col offset), 0 = 0.96" SSD1306

// 4) L298N Dual H-Bridge Car Motor Driver (remove ENA/ENB jumper caps for PWM speed control!)
#define BUDDY_MOTOR_ENA_PIN             1
#define BUDDY_MOTOR_IN1_PIN             2
#define BUDDY_MOTOR_IN2_PIN             3
#define BUDDY_MOTOR_ENB_PIN             12
#define BUDDY_MOTOR_IN3_PIN             13
#define BUDDY_MOTOR_IN4_PIN             21

#define BUDDY_MOTOR_PWM_HZ              1000 // 1 kHz crisp switching PWM for L298N H-bridge torque
#define BUDDY_MOTOR_PWM_BITS            8    // 0..255 duty resolution
#define BUDDY_MOTOR_RAMP_STEP           28   // Max PWM delta per 20 ms step (~180 ms 0->255 smooth ramp)
#define BUDDY_MOTOR_FLIP_LEFT           false
#define BUDDY_MOTOR_FLIP_RIGHT          false

#define BUDDY_SPEED_DEFAULT             210
#define BUDDY_SPEED_TURN                230
#define BUDDY_SPEED_MIN_MOVE            155
#define BUDDY_DEFAULT_MOVE_MS           800
#define BUDDY_DEFAULT_TURN_MS           550
#define BUDDY_MAX_MOVE_MS               6000
#define BUDDY_ANTICIPATORY_GAZE_MS      100  // Eyes glance left/right ~100 ms before turn wheels engage

// 5) Optional Front HC-SR04 Ultrasonic Obstacle Stop (ECHO must use 1k/2k divider 5V->3.3V!)
#define BUDDY_ULTRA_TRIG_PIN            18
#define BUDDY_ULTRA_ECHO_PIN            38
#define BUDDY_ULTRA_STOP_CM             22

// 6) Optional Battery Voltage Divider ADC (safe N16R8 GPIO 14)
#define BUDDY_BATTERY_ADC_PIN           14
#define BUDDY_BATT_DIVIDER_RATIO        3.128f // e.g. 100k top + 47k bottom for 2S 8.4V Li-ion -> 2.68V
#define BUDDY_BATT_FULL_MV              8400
#define BUDDY_BATT_EMPTY_MV             6400
#define BUDDY_BATT_LOW_PCT              15
#define BUDDY_BATT_CRIT_PCT             5

// 7) Optional Head Pan/Tilt Servos (SG90 50 Hz) - shares GPIO1/2 when L298N is disabled
#if BUDDY_ENABLE_SERVOS
#define BUDDY_SERVO_PAN_PIN             1
#define BUDDY_SERVO_TILT_PIN            2
#endif

// 8) Onboard BOOT Button (Instant E-STOP when moving, Mic toggle when idle)
#define BUDDY_BOOT_BTN_PIN              0

// ============================================================================
//  COMPILE-TIME N16R8 GPIO SAFETY VALIDATION
// ============================================================================
constexpr bool buddyIsAllowedN16R8Gpio(int pin, bool allowBootBtn, bool allowJtagIn2) {
    if (pin < 0 || pin > 48) return false;
    // Octal PSRAM + SPI Flash lines on ESP32-S3-N16R8: GPIO 26..37 MUST NEVER be touched
    if (pin >= 26 && pin <= 37) return false;
    // Native USB-OTG / CDC-JTAG: GPIO 19..20
    if (pin == 19 || pin == 20) return false;
    // UART0 TX/RX: GPIO 43..44
    if (pin == 43 || pin == 44) return false;
    // Critical boot / VDD_SPI strapping pins: GPIO 45..46
    if (pin == 45 || pin == 46) return false;
    // Boot mode strap GPIO 0: permitted ONLY for BUDDY_BOOT_BTN_PIN
    if (pin == 0 && !allowBootBtn) return false;
    // JTAG strap GPIO 3: permitted ONLY for legacy L298N IN2 output unless strict mode enabled
    if (pin == 3 && (!allowJtagIn2 || BUDDY_STRICT_FORBID_GPIO3)) return false;
    return true;
}

static_assert(buddyIsAllowedN16R8Gpio(BUDDY_BOOT_BTN_PIN, true, false), "BOOT button pin invalid");

#if BUDDY_ENABLE_I2S_AUDIO
static_assert(buddyIsAllowedN16R8Gpio(BUDDY_MIC_SCK_PIN_NUM, false, false), "INMP441 SCK pin forbidden on N16R8");
static_assert(buddyIsAllowedN16R8Gpio(BUDDY_MIC_WS_PIN_NUM, false, false), "INMP441 WS pin forbidden on N16R8");
static_assert(buddyIsAllowedN16R8Gpio(BUDDY_MIC_SD_PIN_NUM, false, false), "INMP441 SD pin forbidden on N16R8");
static_assert(buddyIsAllowedN16R8Gpio(BUDDY_SPK_BCLK_PIN_NUM, false, false), "MAX98357A BCLK pin forbidden on N16R8");
static_assert(buddyIsAllowedN16R8Gpio(BUDDY_SPK_LRC_PIN_NUM, false, false), "MAX98357A LRC pin forbidden on N16R8");
static_assert(buddyIsAllowedN16R8Gpio(BUDDY_SPK_DIN_PIN_NUM, false, false), "MAX98357A DIN pin forbidden on N16R8");
#endif

#if BUDDY_ENABLE_OLED
static_assert(buddyIsAllowedN16R8Gpio(BUDDY_OLED_SDA_PIN, false, false), "OLED SDA pin forbidden on N16R8");
static_assert(buddyIsAllowedN16R8Gpio(BUDDY_OLED_SCL_PIN, false, false), "OLED SCL pin forbidden on N16R8");
#endif

#if BUDDY_ENABLE_L298N
static_assert(buddyIsAllowedN16R8Gpio(BUDDY_MOTOR_ENA_PIN, false, false), "L298N ENA pin forbidden on N16R8");
static_assert(buddyIsAllowedN16R8Gpio(BUDDY_MOTOR_IN1_PIN, false, false), "L298N IN1 pin forbidden on N16R8");
static_assert(buddyIsAllowedN16R8Gpio(BUDDY_MOTOR_IN2_PIN, false, true),  "L298N IN2 pin forbidden on N16R8");
static_assert(buddyIsAllowedN16R8Gpio(BUDDY_MOTOR_ENB_PIN, false, false), "L298N ENB pin forbidden on N16R8");
static_assert(buddyIsAllowedN16R8Gpio(BUDDY_MOTOR_IN3_PIN, false, false), "L298N IN3 pin forbidden on N16R8");
static_assert(buddyIsAllowedN16R8Gpio(BUDDY_MOTOR_IN4_PIN, false, false), "L298N IN4 pin forbidden on N16R8");
#endif

#if BUDDY_ENABLE_ULTRASONIC
static_assert(buddyIsAllowedN16R8Gpio(BUDDY_ULTRA_TRIG_PIN, false, false), "HC-SR04 TRIG pin forbidden on N16R8");
static_assert(buddyIsAllowedN16R8Gpio(BUDDY_ULTRA_ECHO_PIN, false, false), "HC-SR04 ECHO pin forbidden on N16R8");
#endif

#if BUDDY_ENABLE_BATTERY_ADC
static_assert(buddyIsAllowedN16R8Gpio(BUDDY_BATTERY_ADC_PIN, false, false), "Battery ADC pin forbidden on N16R8");
#endif

#if BUDDY_ENABLE_L298N && BUDDY_ENABLE_SERVOS
#error "BUDDY_ENABLE_SERVOS cannot be enabled alongside BUDDY_ENABLE_L298N on shared GPIO1/GPIO2."
#endif

// Verify zero duplicate pins across all active peripherals
constexpr bool buddyVerifyNoPinCollisions() {
    const int pins[] = {
        BUDDY_BOOT_BTN_PIN,
#if BUDDY_ENABLE_I2S_AUDIO
        BUDDY_MIC_SCK_PIN_NUM, BUDDY_MIC_WS_PIN_NUM, BUDDY_MIC_SD_PIN_NUM,
        BUDDY_SPK_BCLK_PIN_NUM, BUDDY_SPK_LRC_PIN_NUM, BUDDY_SPK_DIN_PIN_NUM,
#endif
#if BUDDY_ENABLE_OLED
        BUDDY_OLED_SDA_PIN, BUDDY_OLED_SCL_PIN,
#endif
#if BUDDY_ENABLE_L298N
        BUDDY_MOTOR_ENA_PIN, BUDDY_MOTOR_IN1_PIN, BUDDY_MOTOR_IN2_PIN,
        BUDDY_MOTOR_ENB_PIN, BUDDY_MOTOR_IN3_PIN, BUDDY_MOTOR_IN4_PIN,
#endif
#if BUDDY_ENABLE_ULTRASONIC
        BUDDY_ULTRA_TRIG_PIN, BUDDY_ULTRA_ECHO_PIN,
#endif
#if BUDDY_ENABLE_BATTERY_ADC
        BUDDY_BATTERY_ADC_PIN,
#endif
    };
    const size_t n = sizeof(pins) / sizeof(pins[0]);
    for (size_t i = 0; i < n; i++) {
        for (size_t j = i + 1; j < n; j++) {
            if (pins[i] == pins[j]) return false;
        }
    }
    return true;
}
static_assert(buddyVerifyNoPinCollisions(), "Duplicate GPIO assignment detected across peripherals!");

// ============================================================================
//  PROTOCOL, CREDENTIALS & OPTIONAL TLS CERTIFICATES
// ============================================================================
static const BLEUUID BUDDY_SERVICE_UUID         ("b0dd1000-7a3e-4c19-9b4a-1e8f2c000000");
static const BLEUUID CHAR_DEVICE_INFO_UUID      ("b0dd1001-7a3e-4c19-9b4a-1e8f2c000000");
static const BLEUUID CHAR_PAIRING_CHALLENGE_UUID("b0dd1002-7a3e-4c19-9b4a-1e8f2c000000");
static const BLEUUID CHAR_SESSION_CONTROL_UUID  ("b0dd1003-7a3e-4c19-9b4a-1e8f2c000000");
static const BLEUUID CHAR_ROBOT_STATUS_UUID     ("b0dd1004-7a3e-4c19-9b4a-1e8f2c000000");
static const BLEUUID CHAR_COMMAND_UUID          ("b0dd1005-7a3e-4c19-9b4a-1e8f2c000000");
static const BLEUUID CHAR_EVENT_UUID            ("b0dd1006-7a3e-4c19-9b4a-1e8f2c000000");
static const BLEUUID CHAR_WIFI_PROVISION_UUID   ("b0dd1007-7a3e-4c19-9b4a-1e8f2c000000");

static const char *BUDDY_ROBOT_ID      = "buddy-esp32s3-01";
static const char *BUDDY_HW_REV        = "ESP32-S3-N16R8";
static const char *BUDDY_FW_VER        = "1.0.0-n16r8";
static const char *BUDDY_SHARED_SECRET = "buddy-dev-secret";

// Optional static WebSocket auth token override. Leave "" to validate dynamic Android
// session tokens ("session-<session_id>") or BLE CHAR_SESSION_CONTROL issued tokens.
static const char *BUDDY_WS_AUTH_TOKEN = "";

// Optional fallback Wi-Fi if not provisioned via BLE and not already in ESP32 NVS
static const char *FALLBACK_WIFI_SSID  = "";
static const char *FALLBACK_WIFI_PASS  = "";

// Optional PEM Server Certificate & Private Key for wss:// (or load into NVS "tls_cert"/"tls_key")
static const char *BUDDY_TLS_SERVER_CERT_PEM = "";
static const char *BUDDY_TLS_SERVER_KEY_PEM  = "";

// ============================================================================
//  AUDIO, RING BUFFERS & FREERTOS PRIMITIVES
// ============================================================================
static const uint32_t BUDDY_AUDIO_SAMPLE_RATE    = 16000;
static const size_t   BUDDY_AUDIO_FRAME_SAMPLES  = 320;   // 20 ms @ 16 kHz
static const size_t   BUDDY_AUDIO_FRAME_BYTES    = BUDDY_AUDIO_FRAME_SAMPLES * sizeof(int16_t);
static const size_t   BUDDY_SPK_RING_BYTES       = 65536; // ~2.04 s jitter buffer in PSRAM
static const size_t   BUDDY_MIC_RING_BYTES       = 32768; // ~1.02 s uplink ring buffer in PSRAM
static const size_t   BUDDY_SPK_PREBUF_BYTES     = 1280;  // 40 ms pre-buffer before playback starts
static const uint32_t BUDDY_ECHO_GATE_TAIL_MS    = 300;   // Echo suppression tail after speaker/chime
static const uint32_t BUDDY_MIC_FADE_IN_MS       = 40;    // Smooth fade-in after echo gate releases

struct BuddyRingBuffer {
    uint8_t *buf = nullptr;
    size_t capacity = 0;
    volatile size_t head = 0;
    volatile size_t tail = 0;
    volatile size_t count = 0;
    portMUX_TYPE mux = portMUX_INITIALIZER_UNLOCKED;

    bool init(size_t capBytes) {
        capacity = capBytes;
        head = 0;
        tail = 0;
        count = 0;
        buf = (uint8_t *)heap_caps_malloc(capBytes, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
        if (!buf) {
            buf = (uint8_t *)malloc(capBytes);
        }
        return buf != nullptr;
    }

    void clear() {
        portENTER_CRITICAL(&mux);
        head = 0;
        tail = 0;
        count = 0;
        portEXIT_CRITICAL(&mux);
    }

    size_t available() {
        portENTER_CRITICAL(&mux);
        size_t c = count;
        portEXIT_CRITICAL(&mux);
        return c;
    }

    size_t freeSpace() {
        portENTER_CRITICAL(&mux);
        size_t f = capacity - count;
        portEXIT_CRITICAL(&mux);
        return f;
    }

    size_t push(const uint8_t *data, size_t len, bool dropOldestOnFull = false) {
        if (!buf || !data || len == 0) return 0;
        portENTER_CRITICAL(&mux);
        if (len > capacity) {
            data += (len - capacity);
            len = capacity;
        }
        if (len > (capacity - count)) {
            if (!dropOldestOnFull) {
                len = capacity - count;
            } else {
                size_t drop = len - (capacity - count);
                tail = (tail + drop) % capacity;
                count -= drop;
            }
        }
        size_t first = capacity - head;
        if (first > len) first = len;
        memcpy(buf + head, data, first);
        if (len > first) {
            memcpy(buf, data + first, len - first);
        }
        head = (head + len) % capacity;
        count += len;
        portEXIT_CRITICAL(&mux);
        return len;
    }

    size_t pop(uint8_t *out, size_t maxLen) {
        if (!buf || !out || maxLen == 0) return 0;
        portENTER_CRITICAL(&mux);
        size_t n = (count < maxLen) ? count : maxLen;
        if (n > 0) {
            size_t first = capacity - tail;
            if (first > n) first = n;
            memcpy(out, buf + tail, first);
            if (n > first) {
                memcpy(out + first, buf, n - first);
            }
            tail = (tail + n) % capacity;
            count -= n;
        }
        portEXIT_CRITICAL(&mux);
        return n;
    }
};

enum BuddyChimeId : uint8_t {
    CHIME_NONE = 0,
    CHIME_BOOT,
    CHIME_BLE_PAIRED,
    CHIME_WAKE_LISTEN,
    CHIME_OBSTACLE_ESTOP,
    CHIME_LOW_BATT
};

enum CarMotionState : uint8_t {
    CAR_IDLE = 0,
    CAR_FORWARD,
    CAR_BACKWARD,
    CAR_LEFT,
    CAR_RIGHT,
    CAR_DANCE_NOD,
    CAR_DANCE_SHAKE
};

struct MotorCommandMsg {
    char action[24];
    int durationMs;
    float speed;
    bool isSafetyStop;
};

enum WifiProvisionEventType : uint8_t {
    WIFI_EVT_PROVISION = 1,
    WIFI_EVT_RECONNECT = 2,
    WIFI_EVT_OTA_URL   = 3
};

struct WifiProvisionMsg {
    WifiProvisionEventType type;
    char ssidOrUrl[192];
    char pskOrSha[96];
    uint16_t wsPort;
    bool useTls;
};

// FreeRTOS handles
static TaskHandle_t audioTaskHandle      = nullptr;
static TaskHandle_t connTaskHandle       = nullptr;
static TaskHandle_t motionOledTaskHandle = nullptr;
static QueueHandle_t motorCmdQueue       = nullptr;
static QueueHandle_t wifiProvQueue       = nullptr;
static QueueHandle_t chimeQueue          = nullptr;

static BuddyRingBuffer spkJitterRing;
static BuddyRingBuffer micUplinkRing;

// ============================================================================
//  DUPLICATE MESSAGE GUARD (BOUNDED LRU RING FOR WS PROTOCOL HARDENING)
// ============================================================================
class BuddyDuplicateMessageGuard {
public:
    static constexpr size_t CAPACITY = 256;
    static constexpr size_t MAX_ID_LEN = 48;

    void init() {
        entries_ = (Entry *)heap_caps_calloc(CAPACITY, sizeof(Entry), MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
        if (!entries_) {
            entries_ = (Entry *)calloc(CAPACITY, sizeof(Entry));
        }
        tick_ = 1;
    }

    void reset() {
        portENTER_CRITICAL(&mux_);
        if (entries_) memset(entries_, 0, CAPACITY * sizeof(Entry));
        tick_ = 1;
        portEXIT_CRITICAL(&mux_);
    }

    bool accept(const char *messageId) {
        if (!messageId || messageId[0] == '\0') return false;
        if (!entries_) return true;

        portENTER_CRITICAL(&mux_);
        uint32_t oldestIdx = 0;
        uint32_t oldestTick = UINT32_MAX;
        bool foundEmpty = false;

        for (size_t i = 0; i < CAPACITY; i++) {
            if (!entries_[i].used) {
                if (!foundEmpty) {
                    oldestIdx = (uint32_t)i;
                    foundEmpty = true;
                }
                continue;
            }
            if (strncmp(entries_[i].id, messageId, MAX_ID_LEN - 1) == 0) {
                entries_[i].lastTick = tick_++;
                portEXIT_CRITICAL(&mux_);
                return false; // Duplicate rejected!
            }
            if (!foundEmpty && entries_[i].lastTick < oldestTick) {
                oldestTick = entries_[i].lastTick;
                oldestIdx = (uint32_t)i;
            }
        }

        entries_[oldestIdx].used = true;
        strncpy(entries_[oldestIdx].id, messageId, MAX_ID_LEN - 1);
        entries_[oldestIdx].id[MAX_ID_LEN - 1] = '\0';
        entries_[oldestIdx].lastTick = tick_++;
        portEXIT_CRITICAL(&mux_);
        return true;
    }

private:
    struct Entry {
        bool used;
        uint32_t lastTick;
        char id[MAX_ID_LEN];
    };
    Entry *entries_ = nullptr;
    uint32_t tick_ = 1;
    portMUX_TYPE mux_ = portMUX_INITIALIZER_UNLOCKED;
};

static BuddyDuplicateMessageGuard buddyDupGuard;

// ============================================================================
//  SHARED STATE (ATOMIC / CRITICAL-SECTION PROTECTED ACROSS CORES)
// ============================================================================
Preferences buddyPrefs;
static WebSocketsServer *buddyWs = nullptr;
static uint16_t buddyWsPort = 8765;
static bool buddyUseTls = false;

// Optional WSS server state (esp_https_server)
static httpd_handle_t buddyWssServer = nullptr;
static int buddyWssClients[4] = {-1, -1, -1, -1};
static bool wssActive = false;

static volatile bool phoneSessionActive = false;
static char activeRobotMode[20] = "companion";
static volatile bool modeMotorsLocked = false;
static volatile uint8_t activePhoneClientNum = 0;
static volatile uint8_t micTargetClientNum = 0;
static volatile bool adminMicStreaming = false;
static volatile uint8_t adminMicClientNum = 0;
static volatile uint32_t adminMicStreamIdHash = 0;
static String activeSessionId = "unknown";
static String activeBleIssuedToken = "";
static portMUX_TYPE stateMux = portMUX_INITIALIZER_UNLOCKED;

static volatile bool robotMicStreaming = false;
// Phone renews this short lease while a hands-free conversation is active.
static volatile uint32_t voiceWindowUntil = 0;
static volatile bool voiceWindowOpen = false;
static volatile bool voiceStateKnown = false;
static bool listeningNow(uint32_t now) {
    return voiceWindowOpen && (int32_t)(voiceWindowUntil - now) > 0;
}
static uint32_t micFrameSeq = 0;
static volatile uint32_t micStreamIdHash = 0x42444D49; // "BDMI"
static volatile uint32_t micStreamStartMs = 0;
static volatile uint32_t lastPhoneHeartbeatMs = 0;
static volatile uint32_t lastSpeakerAudioMs = 0;
static volatile uint32_t spkStreamStartMs = 0;
static volatile bool speakerStreamActive = false;
static volatile bool spkPrebuffering = false;
static volatile bool spkFlushTail = false;
static volatile uint32_t spkStreamIdHash = 0;
static uint32_t speakerRxFrames = 0;
static uint32_t speakerRxBytes = 0;
static uint32_t outboundSeq = 1;
static volatile bool mdnsStarted = false;
static volatile bool wsStarted = false;
static volatile bool safetyStopLatched = false;
static volatile bool bleAdvertPausedForWs = false;

// Audio controls & reactive telemetry
static volatile uint8_t buddySpeakerVolume = 88; // 0..100 quadratic curve
static volatile uint8_t speakerLiveLevel = 0;    // 0..255 live speaker amplitude for OLED mouth
static volatile uint32_t lastSpkOutEndMs = 0;

// OTA status
static char buddyRunningSlot[16] = "factory";
static volatile bool buddyOtaPendingVerify = false;
static volatile bool buddyOtaInProgress = false;

// Battery telemetry
static volatile int buddyBatteryPercent = 100;
static volatile int buddyBatteryMv = 8400;
static volatile bool buddyLowBattWarned = false;
static volatile bool buddyCritBattLatched = false;

// BLE Server state
BLEServer buddyBleServer;
static volatile bool bleServerReady = false;
static volatile bool bleAuthenticated = false;
static uint8_t bleSessionKey32[32] = {0};
BLECharacteristic charPairingChallenge;
BLECharacteristic charSessionControl;
BLECharacteristic charRobotStatus;
BLECharacteristic charEvent;

#if BUDDY_ENABLE_I2S_AUDIO
static i2s_chan_handle_t buddyRxChan = nullptr;
static i2s_chan_handle_t buddyTxChan = nullptr;
// Audio task is the only writer. Serial status samples these counters without
// printing or allocating memory in the playback loop.
static volatile uint32_t speakerTxFrames = 0;
static volatile uint32_t speakerTxErrors = 0;
static volatile uint32_t speakerLastPeak = 0;
static volatile esp_err_t speakerLastError = ESP_OK;
#endif

// Car motion & OLED state
static volatile CarMotionState carState = CAR_IDLE;
static volatile uint32_t carMotionStartMs = 0;
static volatile uint32_t carMotionEndMs = 0;
static volatile uint32_t motorEngageAtMs = 0;
static volatile bool motorEngagePending = false;
static volatile bool motorPwmReady = false;
static volatile int targetLeftPwm = 0;
static volatile int targetRightPwm = 0;
static volatile int currentLeftPwm = 0;
static volatile int currentRightPwm = 0;
static volatile int targetMovePwm = 190;
static volatile int frontDistanceCm = 999;

// Non-blocking BOOT E-STOP ISR flag
static volatile bool bootEstopIsrFlag = false;

// Non-blocking HC-SR04 ISR state
static volatile uint32_t ultraEchoRiseUs = 0;
static volatile uint32_t ultraEchoPulseUs = 0;
static volatile bool ultraSampleReady = false;

// OLED expression state
static volatile char oledFlashEmotion = 0;
static volatile uint32_t oledFlashUntilMs = 0;
static char oledBannerBuf[32] = {0};
static volatile uint32_t oledBannerUntilMs = 0;
static volatile float oledTargetLookX = 0.0f;
static volatile float oledTargetLookY = 0.0f;

// Forward declarations
bool onBuddyAllowlistedCommand(const char *action, int durationMs, float speed, bool isSafetyStop);
void onBuddyFallbackToEsp32Offline();
void onBuddySpeakerPcm16(const uint8_t *pcm, size_t len, bool isLastFrame = false);
void onBuddyAudioStart(const char *streamId, const char *direction, int sampleRateHz, int channels);
void onBuddyAudioEnd(const char *streamId, const char *reason);
void onBuddyWifiProvisioned(const char *ssid, const char *psk, int wsPort, bool useTls);
static void stopCarMotors(bool latchSafety = false);
static void setOledBanner(const char *msg, uint32_t durationMs = 1800UL);
static void triggerOledEmotion(char emo, uint32_t durationMs = 1500UL);
static void queueChime(BuddyChimeId id);
static void updateBleStatusCharacteristic();
static void notifyBleEvent(const char *eventType, const char *detail = "");
static int getBuddyBatteryPercent();

// ============================================================================
//  SECURITY HELPERS & OTA HOOKS
// ============================================================================
static bool buddyConstTimeEq(const char *a, const char *b) {
    if (!a || !b) return false;
    size_t la = strlen(a);
    size_t lb = strlen(b);
    size_t maxLen = (la > lb) ? la : lb;
    uint8_t diff = (la == lb) ? 0 : 1;
    for (size_t i = 0; i < maxLen; i++) {
        uint8_t ca = (i < la) ? (uint8_t)a[i] : 0;
        uint8_t cb = (i < lb) ? (uint8_t)b[i] : 0;
        diff |= (ca ^ cb);
    }
    return diff == 0;
}

static bool validateSessionStartAuthToken(const char *sessionId, const char *authToken) {
    if (!authToken || authToken[0] == '\0') return false;

    // 1) If a static token is configured at compile time, enforce it strictly
    if (BUDDY_WS_AUTH_TOKEN[0] != '\0') {
        return buddyConstTimeEq(authToken, BUDDY_WS_AUTH_TOKEN);
    }

    // 2) Match Android PairingViewModel convention ("session-<session_id>")
    char expectedSessionToken[160];
    snprintf(expectedSessionToken, sizeof(expectedSessionToken), "session-%s", sessionId ? sessionId : "");
    if (buddyConstTimeEq(authToken, expectedSessionToken)) {
        return true;
    }

    // 3) Match token issued over authenticated BLE CHAR_SESSION_CONTROL
    bool matchedBleToken = false;
    portENTER_CRITICAL(&stateMux);
    if (activeBleIssuedToken.length() > 0 && buddyConstTimeEq(authToken, activeBleIssuedToken.c_str())) {
        matchedBleToken = true;
    }
    portEXIT_CRITICAL(&stateMux);
    if (matchedBleToken) return true;

    // 4) Match shared secret if used by a direct local client
    if (buddyConstTimeEq(authToken, BUDDY_SHARED_SECRET)) {
        return true;
    }

    return false;
}

static void initBuddyOtaState() {
    const esp_partition_t *running = esp_ota_get_running_partition();
    if (running) {
        strncpy(buddyRunningSlot, running->label, sizeof(buddyRunningSlot) - 1);
        buddyRunningSlot[sizeof(buddyRunningSlot) - 1] = '\0';
        esp_ota_img_states_t otaState = ESP_OTA_IMG_UNDEFINED;
        if (esp_ota_get_state_partition(running, &otaState) == ESP_OK &&
            otaState == ESP_OTA_IMG_PENDING_VERIFY) {
            buddyOtaPendingVerify = true;
            Serial.printf("[BuddyOTA] Running '%s' in PENDING_VERIFY state; running self-checks...\n",
                          buddyRunningSlot);
        } else {
            Serial.printf("[BuddyOTA] Running partition: '%s' (offset=0x%06X size=%u KB)\n",
                          buddyRunningSlot, (unsigned)running->address, (unsigned)(running->size / 1024));
        }
    }
    const esp_partition_t *nextOta = esp_ota_get_next_update_partition(nullptr);
    if (nextOta) {
        Serial.printf("[BuddyOTA] Standby OTA slot: '%s' (offset=0x%06X size=%u KB)\n",
                      nextOta->label, (unsigned)nextOta->address, (unsigned)(nextOta->size / 1024));
    } else {
        Serial.println("[BuddyOTA] WARNING: No dual-slot OTA partition found! Use 16MB dual-OTA scheme (app3M_fat9M_16MB).");
    }
}

static bool confirmBuddyOtaBootIfHealthy() {
    if (!buddyOtaPendingVerify) return true;
    // Health checks: OPI PSRAM operational, critical FreeRTOS tasks alive, no critical battery fault
    const bool healthy = psramFound() &&
                         (ESP.getPsramSize() >= 4 * 1024 * 1024) &&
#if BUDDY_ENABLE_I2S_AUDIO
                         (audioTaskHandle != nullptr) &&
#endif
                         (!buddyCritBattLatched) &&
                         (motionOledTaskHandle != nullptr);
    if (healthy) {
        if (esp_ota_mark_app_valid_cancel_rollback() == ESP_OK) {
            buddyOtaPendingVerify = false;
            Serial.printf("[BuddyOTA] Self-check PASSED -> confirmed '%s' valid (rollback cancelled)\n",
                          buddyRunningSlot);
            notifyBleEvent("ota_confirmed", buddyRunningSlot);
            return true;
        }
    } else {
        Serial.println("[BuddyOTA] Self-check FAILED -> triggering automatic rollback & reboot!");
        delay(200);
        esp_ota_mark_app_invalid_rollback_and_reboot();
    }
    return false;
}

static void executeBuddyOtaFromUrl(const char *url, const char *expectedSha256Hex) {
    if (!url || strncmp(url, "http", 4) != 0) return;
    if (buddyOtaInProgress) return;

    const esp_partition_t *nextOta = esp_ota_get_next_update_partition(nullptr);
    if (!nextOta) {
        Serial.println("[BuddyOTA] Aborted: no standby OTA partition.");
        notifyBleEvent("ota_failed", "no_ota_partition");
        return;
    }

    buddyOtaInProgress = true;
    stopCarMotors(true);
    setOledBanner("OTA UPDATING...", 15000UL);
    triggerOledEmotion('l', 15000UL);
    Serial.printf("[BuddyOTA] Downloading %s -> slot '%s'\n", url, nextOta->label);

    HTTPClient http;
    WiFiClient plainClient;
    WiFiClientSecure tlsClient;
    bool okConnect = false;
    if (strncmp(url, "https://", 8) == 0) {
        tlsClient.setInsecure(); // Replace with setCACert() in production signed OTA
        okConnect = http.begin(tlsClient, url);
    } else {
        okConnect = http.begin(plainClient, url);
    }

    if (!okConnect) {
        Serial.println("[BuddyOTA] HTTP begin failed");
        notifyBleEvent("ota_failed", "http_begin");
        buddyOtaInProgress = false;
        return;
    }

    int code = http.GET();
    if (code != HTTP_CODE_OK) {
        Serial.printf("[BuddyOTA] HTTP GET failed code=%d\n", code);
        http.end();
        notifyBleEvent("ota_failed", "http_status");
        buddyOtaInProgress = false;
        return;
    }

    int totalLen = http.getSize();
    if (!Update.begin(totalLen > 0 ? (size_t)totalLen : UPDATE_SIZE_UNKNOWN, U_FLASH)) {
        Serial.printf("[BuddyOTA] Update.begin failed err=%d\n", Update.getError());
        http.end();
        notifyBleEvent("ota_failed", "update_begin");
        buddyOtaInProgress = false;
        return;
    }

    WiFiClient *stream = http.getStreamPtr();
    psa_hash_operation_t hashOp = PSA_HASH_OPERATION_INIT;
    bool checkSha = (expectedSha256Hex && strlen(expectedSha256Hex) == 64);
    if (checkSha) {
        psa_crypto_init();
        psa_hash_setup(&hashOp, PSA_ALG_SHA_256);
    }

    uint8_t buf[2048];
    size_t writtenTotal = 0;
    uint32_t lastDataMs = millis();
    while (http.connected() && (totalLen <= 0 || writtenTotal < (size_t)totalLen)) {
        size_t avail = stream->available();
        if (avail > 0) {
            size_t toRead = (avail > sizeof(buf)) ? sizeof(buf) : avail;
            int r = stream->readBytes(buf, toRead);
            if (r > 0) {
                if (Update.write(buf, (size_t)r) != (size_t)r) {
                    Serial.printf("[BuddyOTA] Update.write error=%d\n", Update.getError());
                    Update.abort();
                    http.end();
                    if (checkSha) psa_hash_abort(&hashOp);
                    notifyBleEvent("ota_failed", "flash_write");
                    buddyOtaInProgress = false;
                    return;
                }
                if (checkSha) {
                    psa_hash_update(&hashOp, buf, (size_t)r);
                }
                writtenTotal += (size_t)r;
                lastDataMs = millis();
            }
        } else {
            if (millis() - lastDataMs > 15000UL) {
                Serial.println("[BuddyOTA] Stream timeout");
                Update.abort();
                http.end();
                if (checkSha) psa_hash_abort(&hashOp);
                notifyBleEvent("ota_failed", "timeout");
                buddyOtaInProgress = false;
                return;
            }
            vTaskDelay(pdMS_TO_TICKS(5));
        }
    }
    http.end();

    if (checkSha) {
        uint8_t digest[32];
        size_t digestLen = 0;
        psa_hash_finish(&hashOp, digest, sizeof(digest), &digestLen);
        char hexDigest[65];
        for (int i = 0; i < 32; i++) {
            snprintf(hexDigest + i * 2, 3, "%02x", digest[i]);
        }
        if (strcasecmp(hexDigest, expectedSha256Hex) != 0) {
            Serial.printf("[BuddyOTA] SHA-256 mismatch! got=%s\n", hexDigest);
            Update.abort();
            notifyBleEvent("ota_failed", "sha256_mismatch");
            buddyOtaInProgress = false;
            return;
        }
    }

    if (Update.end(true)) {
        Serial.printf("[BuddyOTA] Success (%u bytes). Rebooting into new slot...\n", (unsigned)writtenTotal);
        setOledBanner("OTA OK! REBOOT", 2000UL);
        notifyBleEvent("ota_rebooting", nextOta->label);
        vTaskDelay(pdMS_TO_TICKS(500));
        ESP.restart();
    } else {
        Serial.printf("[BuddyOTA] Update.end failed err=%d\n", Update.getError());
        notifyBleEvent("ota_failed", "update_end");
        buddyOtaInProgress = false;
    }
}

// ============================================================================
//  1.3" SH1106 / SSD1306 128x64 100 kHz HARDWARE I2C OLED + COZMO EYE ENGINE
// ============================================================================
#if BUDDY_ENABLE_OLED
static bool oledReady = false;
static uint8_t oledAddr = BUDDY_OLED_I2C_ADDR;
static uint8_t oledFb[128 * 8];
static uint8_t oledPrevFb[128 * 8];
static bool oledHasPrev = false;
static bool oledQuietProbe = false;

static const uint8_t FONT5X7[][5] PROGMEM = {
    {0x00,0x00,0x00,0x00,0x00},{0x00,0x00,0x5F,0x00,0x00},{0x00,0x07,0x00,0x07,0x00},
    {0x14,0x7F,0x14,0x7F,0x14},{0x24,0x2A,0x7F,0x2A,0x12},{0x23,0x13,0x08,0x64,0x62},
    {0x36,0x49,0x55,0x22,0x50},{0x00,0x05,0x03,0x00,0x00},{0x00,0x1C,0x22,0x41,0x00},
    {0x00,0x41,0x22,0x1C,0x00},{0x14,0x08,0x3E,0x08,0x14},{0x08,0x08,0x3E,0x08,0x08},
    {0x00,0x50,0x30,0x00,0x00},{0x08,0x08,0x08,0x08,0x08},{0x00,0x60,0x60,0x00,0x00},
    {0x20,0x10,0x08,0x04,0x02},{0x3E,0x51,0x49,0x45,0x3E},{0x00,0x42,0x7F,0x40,0x00},
    {0x42,0x61,0x51,0x49,0x46},{0x21,0x41,0x45,0x4B,0x31},{0x18,0x14,0x12,0x7F,0x10},
    {0x27,0x45,0x45,0x45,0x39},{0x3C,0x4A,0x49,0x49,0x30},{0x01,0x71,0x09,0x05,0x03},
    {0x36,0x49,0x49,0x49,0x36},{0x06,0x49,0x49,0x29,0x1E},{0x00,0x36,0x36,0x00,0x00},
    {0x00,0x56,0x36,0x00,0x00},{0x08,0x14,0x22,0x41,0x00},{0x14,0x14,0x14,0x14,0x14},
    {0x00,0x41,0x22,0x14,0x08},{0x02,0x01,0x51,0x09,0x06},{0x32,0x49,0x79,0x41,0x3E},
    {0x7E,0x11,0x11,0x11,0x7E},{0x7F,0x49,0x49,0x49,0x36},{0x3E,0x41,0x41,0x41,0x22},
    {0x7F,0x41,0x41,0x22,0x1C},{0x7F,0x49,0x49,0x49,0x41},{0x7F,0x09,0x09,0x09,0x01},
    {0x3E,0x41,0x49,0x49,0x7A},{0x7F,0x08,0x08,0x08,0x7F},{0x00,0x41,0x7F,0x41,0x00},
    {0x20,0x40,0x41,0x3F,0x01},{0x7F,0x08,0x14,0x22,0x41},{0x7F,0x40,0x40,0x40,0x40},
    {0x7F,0x02,0x0C,0x02,0x7F},{0x7F,0x04,0x08,0x10,0x7F},{0x3E,0x41,0x41,0x41,0x3E},
    {0x7F,0x09,0x09,0x09,0x06},{0x3E,0x41,0x51,0x21,0x5E},{0x7F,0x09,0x19,0x29,0x46},
    {0x46,0x49,0x49,0x49,0x31},{0x01,0x01,0x7F,0x01,0x01},{0x3F,0x40,0x40,0x40,0x3F},
    {0x1F,0x20,0x40,0x20,0x1F},{0x3F,0x40,0x38,0x40,0x3F},{0x63,0x14,0x08,0x14,0x63},
    {0x07,0x08,0x70,0x08,0x07},{0x61,0x51,0x49,0x45,0x43},{0x00,0x7F,0x41,0x41,0x00},
    {0x02,0x04,0x08,0x10,0x20},{0x00,0x41,0x41,0x7F,0x00},{0x04,0x02,0x01,0x02,0x04},
    {0x40,0x40,0x40,0x40,0x40},{0x00,0x01,0x02,0x04,0x00},{0x20,0x54,0x54,0x54,0x78},
    {0x7F,0x48,0x44,0x44,0x38},{0x38,0x44,0x44,0x44,0x20},{0x38,0x44,0x44,0x48,0x7F},
    {0x38,0x54,0x54,0x54,0x18},{0x08,0x7E,0x09,0x01,0x02},{0x0C,0x52,0x52,0x52,0x3E},
    {0x7F,0x08,0x04,0x04,0x78},{0x00,0x44,0x7D,0x40,0x00},{0x20,0x40,0x44,0x3D,0x00},
    {0x7F,0x10,0x28,0x44,0x00},{0x00,0x41,0x7F,0x40,0x00},{0x7C,0x04,0x18,0x04,0x78},
    {0x7C,0x08,0x04,0x04,0x78},{0x38,0x44,0x44,0x44,0x38},{0x7C,0x14,0x14,0x14,0x08},
    {0x08,0x14,0x14,0x18,0x7C},{0x7C,0x08,0x04,0x04,0x08},{0x48,0x54,0x54,0x54,0x20},
    {0x04,0x3F,0x44,0x40,0x20},{0x3C,0x40,0x40,0x20,0x7C},{0x1C,0x20,0x40,0x20,0x1C},
    {0x3C,0x40,0x30,0x40,0x3C},{0x44,0x28,0x10,0x28,0x44},{0x0C,0x50,0x50,0x50,0x3C},
    {0x44,0x64,0x54,0x4C,0x44},{0x00,0x08,0x36,0x41,0x00},{0x00,0x00,0x7F,0x00,0x00},
    {0x00,0x41,0x36,0x08,0x00},{0x10,0x08,0x08,0x10,0x08}
};

static uint8_t oledCmd(uint8_t c) {
    Wire.beginTransmission(oledAddr);
    Wire.write((uint8_t)0x00);
    Wire.write(c);
    return Wire.endTransmission();
}

static bool hwI2cProbeAddr(uint8_t addr) {
    Wire.beginTransmission(addr);
    return (Wire.endTransmission() == 0);
}

static void oledClear() {
    memset(oledFb, 0, sizeof(oledFb));
}

static inline void oledSetPixel(int x, int y, bool on = true) {
    if (x < 0 || x >= 128 || y < 0 || y >= 64) return;
    uint16_t idx = (uint16_t)((y >> 3) * 128 + x);
    uint8_t mask = (uint8_t)(1U << (y & 7));
    if (on) oledFb[idx] |= mask;
    else    oledFb[idx] &= (uint8_t)~mask;
}

static void oledFillRect(int x, int y, int w, int h, bool on = true) {
    for (int yy = y; yy < y + h; yy++) {
        for (int xx = x; xx < x + w; xx++) {
            oledSetPixel(xx, yy, on);
        }
    }
}

static void oledFillCircle(int cx, int cy, int r, bool on = true) {
    int r2 = r * r;
    for (int dy = -r; dy <= r; dy++) {
        for (int dx = -r; dx <= r; dx++) {
            if (dx * dx + dy * dy <= r2) {
                oledSetPixel(cx + dx, cy + dy, on);
            }
        }
    }
}

static void oledFillRoundRect(int x, int y, int w, int h, int r, bool on = true) {
    if (w <= 0 || h <= 0) return;
    if (r < 0) r = 0;
    if (r * 2 > w) r = w / 2;
    if (r * 2 > h) r = h / 2;
    oledFillRect(x + r, y, w - 2 * r, h, on);
    oledFillRect(x, y + r, r, h - 2 * r, on);
    oledFillRect(x + w - r, y + r, r, h - 2 * r, on);
    if (r > 0) {
        oledFillCircle(x + r, y + r, r, on);
        oledFillCircle(x + w - r - 1, y + r, r, on);
        oledFillCircle(x + r, y + h - r - 1, r, on);
        oledFillCircle(x + w - r - 1, y + h - r - 1, r, on);
    }
}

static void oledDrawChar(int x, int y, char c, bool on = true) {
    if (c < 0x20 || c > 0x7E) c = '?';
    const uint8_t *glyph = FONT5X7[c - 0x20];
    for (int col = 0; col < 5; col++) {
        uint8_t bits = pgm_read_byte(&glyph[col]);
        for (int row = 0; row < 7; row++) {
            if (bits & (1U << row)) {
                oledSetPixel(x + col, y + row, on);
            }
        }
    }
}

static void oledDrawStr(int x, int y, const char *s, bool on = true) {
    if (!s) return;
    int cx = x;
    while (*s && cx <= 123) {
        oledDrawChar(cx, y, *s++, on);
        cx += 6;
    }
}

static void oledFlush() {
    if (!oledReady) return;
    static uint8_t consecutiveFailCount = 0;
    static uint32_t lastDisplayHealMs = 0;
    const uint8_t colOffset = BUDDY_OLED_IS_SH1106 ? 2 : 0;

    // Periodic display register re-assertion when idle so brownout spikes never blank SH1106
    const uint32_t healNow = millis();
    if (!speakerStreamActive && (healNow - lastDisplayHealMs >= 10000UL)) {
        lastDisplayHealMs = healNow;
        oledCmd(0xAD); oledCmd(0x8B);
        oledCmd(0xA4);
        oledCmd(0xA6);
        oledCmd(0xAF);
        oledHasPrev = false;
    }

    for (uint8_t page = 0; page < 8; page++) {
        const uint8_t *row = &oledFb[page * 128];
        uint8_t *prev = &oledPrevFb[page * 128];
        if (oledHasPrev && memcmp(row, prev, 128) == 0) continue;

        oledCmd((uint8_t)(0xB0 | page));
        oledCmd((uint8_t)(0x00 | (colOffset & 0x0F)));
        oledCmd((uint8_t)(0x10 | ((colOffset >> 4) & 0x0F)));

        // Single 129-byte hardware I2C 100 kHz burst (requires Wire.setBufferSize(256))
        Wire.beginTransmission(oledAddr);
        Wire.write((uint8_t)0x40);
        Wire.write(row, 128);
        uint8_t err = Wire.endTransmission();
        if (err != 0) {
            consecutiveFailCount++;
            if (consecutiveFailCount >= 6) {
                consecutiveFailCount = 0;
                oledReady = false;
                oledHasPrev = false;
                Serial.printf("[BuddyOLED] HW-I2C error=%u x6 -> scheduled auto re-init\n", err);
                return;
            }
        } else {
            consecutiveFailCount = 0;
        }
        memcpy(prev, row, 128);
    }
    oledHasPrev = true;
}

static void setupBuddyOled() {
    Wire.end();
    Wire.setBufferSize(256);
    Wire.begin(BUDDY_OLED_SDA_PIN, BUDDY_OLED_SCL_PIN, BUDDY_OLED_I2C_HZ);
    Wire.setClock(BUDDY_OLED_I2C_HZ);
    Wire.setTimeOut(20);
    delay(oledQuietProbe ? 5 : 40);

    oledReady = false;
    const uint8_t candAddrs[2] = { BUDDY_OLED_I2C_ADDR, 0x3D };
    for (int attempt = 0; attempt < 3 && !oledReady; attempt++) {
        for (int a = 0; a < 2; a++) {
            bool ack = hwI2cProbeAddr(candAddrs[a]);
            if (!oledQuietProbe) {
                Serial.printf("[BuddyOLED] hw-i2c 400kHz probe attempt %d addr=0x%02X ack=%d\n",
                              attempt + 1, candAddrs[a], ack ? 1 : 0);
            }
            if (ack) {
                oledAddr = candAddrs[a];
                oledReady = true;
                break;
            }
        }
        if (!oledReady) delay(20);
    }

    if (!oledReady) {
        if (!oledQuietProbe) {
            Serial.printf("[BuddyOLED] OLED not detected on HW-I2C SDA=GPIO%d SCL=GPIO%d - auto-retrying every 3 s\n",
                          BUDDY_OLED_SDA_PIN, BUDDY_OLED_SCL_PIN);
        }
        return;
    }

    const uint8_t initSeq[] = {
        0xAE, 0xD5, 0x80, 0xA8, 0x3F, 0xD3, 0x00, 0x40,
        0x8D, 0x14, 0xAD, 0x8B, 0x20, 0x02, 0xA1, 0xC8,
        0xDA, 0x12, 0x81, 0xCF, 0xD9, 0xF1, 0xDB, 0x40,
        0xA4, 0xA6, 0xAF
    };
    for (size_t i = 0; i < sizeof(initSeq); i++) {
        oledCmd(initSeq[i]);
    }

    oledClear();
    oledHasPrev = false;
    oledDrawStr(18, 12, "MAVI AI ROBOT");
    oledDrawStr(14, 28, "ESP32-S3-N16R8");
    oledDrawStr(14, 44, "DUAL-CORE BOOT");
    oledFlush();
    Serial.printf("[BuddyOLED] %s 128x64 ready at 0x%02X (HW-I2C 100 kHz SDA=%d SCL=%d)\n",
                  BUDDY_OLED_IS_SH1106 ? "SH1106" : "SSD1306",
                  oledAddr, BUDDY_OLED_SDA_PIN, BUDDY_OLED_SCL_PIN);
}

// Critically-damped spring helper for 50-60 FPS Cozmo animations
static void stepSpring(float &val, float &vel, float target, float stiffness, float damping, float dt) {
    float force = (target - val) * stiffness;
    vel = (vel + force * dt) * expf(-damping * dt);
    val += vel * dt;
}

static void drawCozmoEye(int cx, int cy, int w, int h, int rad, float topLid, float botLid,
                         float browTilt, bool surprised, bool listening, uint32_t now) {
    if (w < 4) w = 4;
    if (h < 3) h = 3;
    int x0 = cx - w / 2;
    int y0 = cy - h / 2;

    if (surprised) {
        int r = (w < h ? w : h) / 2;
        oledFillCircle(cx, cy, r, true);
        oledFillCircle(cx, cy, 5, false);
        oledFillCircle(cx + 2, cy - 2, 2, true); // glint
        return;
    }

    oledFillRoundRect(x0, y0, w, h, rad, true);

    // Subtle iris/pupil glint when attentive/listening
    if (listening && h > 16) {
        int pulseR = 4 + (int)((sinf((float)now * 0.008f) + 1.0f) * 1.2f);
        oledFillCircle(cx, cy, pulseR, false);
        oledFillCircle(cx - 2, cy - 2, 2, true);
    }

    // Happy arched bottom eyelid cutout (^ ^)
    if (botLid > 0.05f) {
        int archR = (int)(w * 0.62f);
        int offset = (int)((1.0f - botLid) * (float)(h + archR / 2));
        oledFillCircle(cx, y0 + h + archR - (int)(botLid * (h * 0.72f)) + offset / 6, archR, false);
    }

    // Top eyelid / blink / sleepy / brow slant
    if (topLid > 0.02f || fabsf(browTilt) > 0.05f) {
        int lidPx = (int)(topLid * (float)h);
        for (int dx = 0; dx < w; dx++) {
            float u = ((float)dx / (float)(w - 1)) - 0.5f; // -0.5 .. +0.5
            int slant = (int)(browTilt * u * 10.0f);
            int cutY = y0 + lidPx + slant;
            if (cutY > y0) {
                int maxCut = (cutY < y0 + h) ? cutY : (y0 + h);
                for (int yy = y0; yy < maxCut; yy++) {
                    oledSetPixel(x0 + dx, yy, false);
                }
            }
        }
    }
}

static void renderBuddyOled55Fps(uint32_t now, float dt) {
    if (!oledReady) {
        static uint32_t lastProbeMs = 0;
        if (now - lastProbeMs >= 3000UL) {
            lastProbeMs = now;
            oledQuietProbe = true;
            setupBuddyOled();
            oledQuietProbe = false;
        }
        return;
    }

    // Spring-animated eye state (50-60 FPS)
    static float eyeX = 0.0f, eyeXV = 0.0f;
    static float eyeY = 0.0f, eyeYV = 0.0f;
    static float eyeW = 34.0f, eyeWV = 0.0f;
    static float eyeH = 30.0f, eyeHV = 0.0f;
    static float eyeTopLid = 0.0f, eyeTopLidV = 0.0f;
    static float eyeBotLid = 0.0f, eyeBotLidV = 0.0f;
    static float eyeBrowTilt = 0.0f, eyeBrowTiltV = 0.0f;
    static float smoothMouthLvl = 0.0f;

    // Organic blink & idle micro-saccade scheduler
    static uint32_t nextBlinkMs = 2600;
    static uint32_t blinkEndMs = 0;
    static uint8_t doubleBlinkPending = 0;
    static uint32_t nextSaccadeMs = 1500;
    static float idleSaccadeX = 0.0f;
    static float idleSaccadeY = 0.0f;

    // Determine active emotion
    char emo = 'n';
    if (oledFlashEmotion && (int32_t)(now - oledFlashUntilMs) < 0) {
        emo = oledFlashEmotion;
    } else {
        oledFlashEmotion = 0;
        if (safetyStopLatched || buddyCritBattLatched) {
            emo = 'u';
        } else if (speakerStreamActive || speakerLiveLevel > 8) {
            emo = 't';
        } else if (carState != CAR_IDLE) {
            emo = 'h';
        } else if (phoneSessionActive && robotMicStreaming && listeningNow(now)) {
            emo = 'l';
        } else if (!phoneSessionActive && WiFi.status() != WL_CONNECTED) {
            emo = 'z';
        }
    }

    // Organic blinking
    bool isBlinking = false;
    if (emo != 'u') {
        if (now >= nextBlinkMs) {
            blinkEndMs = now + 135UL;
            if (doubleBlinkPending == 0 && (esp_random() % 5 == 0)) {
                doubleBlinkPending = 1;
                nextBlinkMs = blinkEndMs + 140UL;
            } else {
                doubleBlinkPending = 0;
                nextBlinkMs = now + 2400UL + (esp_random() % 3200UL);
            }
        }
        isBlinking = ((int32_t)(now - blinkEndMs) < 0);
    }

    // Idle micro-saccades when neutral/listening and not turning
    if (carState == CAR_IDLE && !motorEngagePending && (emo == 'n' || emo == 'l')) {
        if (now >= nextSaccadeMs) {
            nextSaccadeMs = now + 1400UL + (esp_random() % 2200UL);
            idleSaccadeX = (float)((int)(esp_random() % 9) - 4);
            idleSaccadeY = (float)((int)(esp_random() % 5) - 2);
        }
    } else {
        idleSaccadeX = 0.0f;
        idleSaccadeY = 0.0f;
    }

    // Gaze targets (anticipatory gaze overrides idle saccade immediately!)
    float tgtX = (carState != CAR_IDLE || motorEngagePending) ? oledTargetLookX : idleSaccadeX;
    float tgtY = (carState != CAR_IDLE || motorEngagePending) ? oledTargetLookY : idleSaccadeY;
    float tgtW = 34.0f, tgtH = 30.0f, tgtTop = 0.0f, tgtBot = 0.0f, tgtTilt = 0.0f;

    if (emo == 'l') {
        tgtW = 34.0f; tgtH = 34.0f; tgtTilt = -0.15f; // attentive raised brows
    } else if (emo == 'h') {
        tgtW = 36.0f; tgtH = 28.0f; tgtBot = 0.78f;   // Cozmo happy ^ ^ smile eyes
    } else if (emo == 't') {
        tgtW = 34.0f; tgtH = 29.0f; tgtTilt = 0.12f;
    } else if (emo == 'u') {
        tgtW = 36.0f; tgtH = 36.0f; tgtX = 0.0f; tgtY = 0.0f;
    } else if (emo == 'z') {
        tgtW = 34.0f; tgtH = 22.0f; tgtTop = 0.68f;   // sleepy heavy lids
    }

    if (isBlinking) {
        tgtTop = 0.88f;
        tgtH = 10.0f;
    }

    // Step springs at ~55-60 Hz
    stepSpring(eyeX, eyeXV, tgtX, 260.0f, 18.0f, dt);
    stepSpring(eyeY, eyeYV, tgtY, 260.0f, 18.0f, dt);
    stepSpring(eyeW, eyeWV, tgtW, 220.0f, 17.0f, dt);
    stepSpring(eyeH, eyeHV, tgtH, 280.0f, 19.0f, dt);
    stepSpring(eyeTopLid, eyeTopLidV, tgtTop, 360.0f, 22.0f, dt);
    stepSpring(eyeBotLid, eyeBotLidV, tgtBot, 260.0f, 18.0f, dt);
    stepSpring(eyeBrowTilt, eyeBrowTiltV, tgtTilt, 180.0f, 16.0f, dt);

    // Smooth live speaker level for audio-reactive mouth
    float rawLvl = (float)speakerLiveLevel / 255.0f;
    smoothMouthLvl = smoothMouthLvl * 0.65f + rawLvl * 0.35f;

    oledClear();

    char topBar[24];
    if (phoneSessionActive) {
        const char *label = safetyStopLatched ? "SAFETY STOP" :
            speakerStreamActive ? "SPEAKING" :
            strcmp(activeRobotMode, "surveillance") == 0 ? "GUARDING" :
            strcmp(activeRobotMode, "sentry") == 0 ? "SENTRY" :
            strcmp(activeRobotMode, "patrol") == 0 ? "PATROL" :
            strcmp(activeRobotMode, "quiet") == 0 ? "SLEEP" :
            strcmp(activeRobotMode, "focus") == 0 ? "FOCUS" :
            !robotMicStreaming ? "MIC OFF" :
            !voiceStateKnown ? "MIC STREAMING" :
            listeningNow(now) ? "LISTENING" :
            strcmp(activeRobotMode, "talkative") == 0 ? "TALKATIVE" : "STANDBY";
        snprintf(topBar, sizeof(topBar), "%s", label);
    } else if (WiFi.status() == WL_CONNECTED) {
        snprintf(topBar, sizeof(topBar), "%s", WiFi.localIP().toString().c_str());
    } else {
        snprintf(topBar, sizeof(topBar), "WIFI OFFLINE");
    }
    oledDrawStr(2, 0, topBar);

    // Render left & right vector eyes (y center = 30)
    int cxL = 35 + (int)lroundf(eyeX);
    int cxR = 93 + (int)lroundf(eyeX);
    int cy  = 31 + (int)lroundf(eyeY);
    int iw  = (int)lroundf(eyeW);
    int ih  = (int)lroundf(eyeH);
    int irad = (ih > 20) ? 8 : 4;

    drawCozmoEye(cxL, cy, iw, ih, irad, eyeTopLid, eyeBotLid,  eyeBrowTilt, (emo == 'u'), (emo == 'l'), now);
    drawCozmoEye(cxR, cy, iw, ih, irad, eyeTopLid, eyeBotLid, -eyeBrowTilt, (emo == 'u'), (emo == 'l'), now);

    if (emo == 'z' && !isBlinking) {
        int floatY = 10 + (int)(sinf((float)now * 0.004f) * 2.0f);
        oledDrawStr(112, floatY, "zZ");
    }

    // Bottom area: Banner OR live audio-reactive waveform mouth OR motion status
    if (oledBannerBuf[0] != '\0' && (int32_t)(now - oledBannerUntilMs) < 0) {
        oledDrawStr(2, 56, oledBannerBuf);
    } else if (emo == 't') {
        // 7-bar symmetric audio-reactive voice waveform synced to speaker PCM amplitude
        const float weights[7] = {0.35f, 0.65f, 0.90f, 1.00f, 0.90f, 0.65f, 0.35f};
        for (int b = 0; b < 7; b++) {
            float wave = 0.5f + 0.5f * sinf((float)now * 0.022f + (float)b * 0.9f);
            float amp = smoothMouthLvl * weights[b] * (0.65f + 0.35f * wave);
            int bh = 2 + (int)(amp * 10.0f);
            if (bh > 11) bh = 11;
            int bx = 42 + b * 6;
            oledFillRoundRect(bx, 58 - bh / 2, 4, bh, 1, true);
        }
    } else if (carState != CAR_IDLE) {
        const char *mLbl =
            (carState == CAR_FORWARD)  ? ">> FORWARD >>" :
            (carState == CAR_BACKWARD) ? "<< REVERSE <<" :
            (carState == CAR_LEFT)     ? "<< TURN LEFT"  :
            (carState == CAR_RIGHT)    ? "TURN RIGHT >>" : "MOVING";
        oledDrawStr(22, 56, mLbl);
    } else if (phoneSessionActive && robotMicStreaming && voiceStateKnown && !safetyStopLatched) {
        oledDrawStr(20, 56, listeningNow(now) ? "SPEAK NOW" : "SAY HEY MAVI");
    } else if (!phoneSessionActive && WiFi.status() == WL_CONNECTED) {
        char wsLbl[24];
        snprintf(wsLbl, sizeof(wsLbl), "%s:%u RDY", buddyUseTls ? "WSS" : "WS", buddyWsPort);
        oledDrawStr(22, 56, wsLbl);
    }

    oledFlush();
}
#endif // BUDDY_ENABLE_OLED

static void setOledBanner(const char *msg, uint32_t durationMs) {
    portENTER_CRITICAL(&stateMux);
    if (msg) {
        strncpy(oledBannerBuf, msg, sizeof(oledBannerBuf) - 1);
        oledBannerBuf[sizeof(oledBannerBuf) - 1] = '\0';
    } else {
        oledBannerBuf[0] = '\0';
    }
    oledBannerUntilMs = millis() + durationMs;
    portEXIT_CRITICAL(&stateMux);
}

static void triggerOledEmotion(char emo, uint32_t durationMs) {
    oledFlashEmotion = emo;
    oledFlashUntilMs = millis() + durationMs;
}

// ============================================================================
//  L298N SMOOTH RAMPING MOTORS + NON-BLOCKING ULTRASONIC ISR + BATTERY ADC
// ============================================================================
#if BUDDY_ENABLE_ULTRASONIC
static void IRAM_ATTR onUltraEchoIsr() {
    if (digitalRead(BUDDY_ULTRA_ECHO_PIN) == HIGH) {
        ultraEchoRiseUs = micros();
    } else {
        uint32_t rise = ultraEchoRiseUs;
        if (rise != 0) {
            ultraEchoPulseUs = micros() - rise;
            ultraSampleReady = true;
        }
    }
}
#endif

static void IRAM_ATTR onBootBtnIsr() {
    bootEstopIsrFlag = true;
    BaseType_t woken = pdFALSE;
    if (motionOledTaskHandle) {
        vTaskNotifyGiveFromISR(motionOledTaskHandle, &woken);
        portYIELD_FROM_ISR(woken);
    }
}

#if BUDDY_ENABLE_L298N
static void applyWheelSide(uint8_t enPin, uint8_t inA, uint8_t inB, int signedPwm, bool flip) {
    int s = constrain(signedPwm, -255, 255);
    if (flip) s = -s;
    if (s > 0) {
        digitalWrite(inA, HIGH);
        digitalWrite(inB, LOW);
        ledcWrite(enPin, (uint32_t)s);
    } else if (s < 0) {
        digitalWrite(inA, LOW);
        digitalWrite(inB, HIGH);
        ledcWrite(enPin, (uint32_t)(-s));
    } else {
        digitalWrite(inA, LOW);
        digitalWrite(inB, LOW);
        ledcWrite(enPin, 0);
    }
}

static void applyMotorHardwareImmediate(int leftPwm, int rightPwm) {
    currentLeftPwm = constrain(leftPwm, -255, 255);
    currentRightPwm = constrain(rightPwm, -255, 255);
    applyWheelSide(BUDDY_MOTOR_ENA_PIN, BUDDY_MOTOR_IN1_PIN, BUDDY_MOTOR_IN2_PIN, currentLeftPwm, BUDDY_MOTOR_FLIP_LEFT);
    applyWheelSide(BUDDY_MOTOR_ENB_PIN, BUDDY_MOTOR_IN3_PIN, BUDDY_MOTOR_IN4_PIN, currentRightPwm, BUDDY_MOTOR_FLIP_RIGHT);
}

static void driveCarWheels(int leftPwm, int rightPwm) {
    targetLeftPwm = constrain(leftPwm, -255, 255);
    targetRightPwm = constrain(rightPwm, -255, 255);
}

static int stepPwmToward(int current, int target, int maxStep) {
    if (current == target) return current;
    // Cross zero cleanly if reversing sign to prevent H-bridge shoot-through / gearbox shock
    if ((current > 0 && target < 0) || (current < 0 && target > 0)) {
        int next = (current > 0) ? (current - maxStep) : (current + maxStep);
        if ((current > 0 && next <= 0) || (current < 0 && next >= 0)) return 0;
        return next;
    }
    int diff = target - current;
    if (diff > maxStep) return current + maxStep;
    if (diff < -maxStep) return current - maxStep;
    return target;
}

static void stepMotorRamp() {
    if (currentLeftPwm == targetLeftPwm && currentRightPwm == targetRightPwm) return;
    int nextL = stepPwmToward(currentLeftPwm, targetLeftPwm, BUDDY_MOTOR_RAMP_STEP);
    int nextR = stepPwmToward(currentRightPwm, targetRightPwm, BUDDY_MOTOR_RAMP_STEP);
    applyMotorHardwareImmediate(nextL, nextR);
}

static void setupBuddyMotors() {
    pinMode(BUDDY_MOTOR_IN1_PIN, OUTPUT);
    pinMode(BUDDY_MOTOR_IN2_PIN, OUTPUT);
    pinMode(BUDDY_MOTOR_IN3_PIN, OUTPUT);
    pinMode(BUDDY_MOTOR_IN4_PIN, OUTPUT);
    digitalWrite(BUDDY_MOTOR_IN1_PIN, LOW);
    digitalWrite(BUDDY_MOTOR_IN2_PIN, LOW);
    digitalWrite(BUDDY_MOTOR_IN3_PIN, LOW);
    digitalWrite(BUDDY_MOTOR_IN4_PIN, LOW);

    const bool leftReady = ledcAttach(BUDDY_MOTOR_ENA_PIN, BUDDY_MOTOR_PWM_HZ, BUDDY_MOTOR_PWM_BITS)
                        && ledcWrite(BUDDY_MOTOR_ENA_PIN, 0);
    const bool rightReady = ledcAttach(BUDDY_MOTOR_ENB_PIN, BUDDY_MOTOR_PWM_HZ, BUDDY_MOTOR_PWM_BITS)
                         && ledcWrite(BUDDY_MOTOR_ENB_PIN, 0);
    motorPwmReady = leftReady && rightReady;
    Serial.printf("[BuddyCar] PWM setup ENA=%d ENB=%d ready=%d\n", leftReady, rightReady, motorPwmReady);

#if BUDDY_ENABLE_ULTRASONIC
    pinMode(BUDDY_ULTRA_TRIG_PIN, OUTPUT);
    pinMode(BUDDY_ULTRA_ECHO_PIN, INPUT);
    digitalWrite(BUDDY_ULTRA_TRIG_PIN, LOW);
    attachInterrupt(digitalPinToInterrupt(BUDDY_ULTRA_ECHO_PIN), onUltraEchoIsr, CHANGE);
#endif

    Serial.printf("[BuddyCar] L298N ready (%d Hz PWM, 20ms ramp): L(ENA=%d,IN1=%d,IN2=%d) R(ENB=%d,IN3=%d,IN4=%d)\n",
                  BUDDY_MOTOR_PWM_HZ,
                  BUDDY_MOTOR_ENA_PIN, BUDDY_MOTOR_IN1_PIN, BUDDY_MOTOR_IN2_PIN,
                  BUDDY_MOTOR_ENB_PIN, BUDDY_MOTOR_IN3_PIN, BUDDY_MOTOR_IN4_PIN);
}

static int speedFloatToPwm(float normSpeed, int defaultPwm) {
    if (normSpeed <= 0.01f) return defaultPwm;
    if (normSpeed > 1.0f) normSpeed = 1.0f;
    int pwm = BUDDY_SPEED_MIN_MOVE + (int)((255 - BUDDY_SPEED_MIN_MOVE) * normSpeed);
    return constrain(pwm, BUDDY_SPEED_MIN_MOVE, 255);
}
#endif // BUDDY_ENABLE_L298N

// Instantaneous zero-ramp motor stop for E-STOP, obstacle stop, and disconnect fail-safe
static void stopCarMotors(bool latchSafety) {
    carState = CAR_IDLE;
    carMotionEndMs = 0;
    motorEngagePending = false;
    oledTargetLookX = 0.0f;
    oledTargetLookY = 0.0f;
    // Ordinary stops, idle and disconnect must never re-arm a safety stop.
    if (latchSafety) safetyStopLatched = true;
    if (motorCmdQueue) xQueueReset(motorCmdQueue);
    targetLeftPwm = 0;
    targetRightPwm = 0;
#if BUDDY_ENABLE_L298N
    applyMotorHardwareImmediate(0, 0);
#endif
}

static int getBuddyBatteryPercent() {
    return buddyBatteryPercent;
}

static void updateBatterySensing(uint32_t now) {
#if BUDDY_ENABLE_BATTERY_ADC
    static uint32_t lastAdcMs = 0;
    static float filteredMv = (float)BUDDY_BATT_FULL_MV;
    if (now - lastAdcMs < 500UL) return;
    lastAdcMs = now;

    uint32_t pinMv = analogReadMilliVolts(BUDDY_BATTERY_ADC_PIN);
    float vbatMv = (float)pinMv * BUDDY_BATT_DIVIDER_RATIO;
    filteredMv = filteredMv * 0.85f + vbatMv * 0.15f;
    int mv = (int)lroundf(filteredMv);
    buddyBatteryMv = mv;

    int pct = ((mv - BUDDY_BATT_EMPTY_MV) * 100) / (BUDDY_BATT_FULL_MV - BUDDY_BATT_EMPTY_MV);
    buddyBatteryPercent = constrain(pct, 0, 100);

    if (buddyBatteryPercent <= BUDDY_BATT_CRIT_PCT && !buddyCritBattLatched) {
        buddyCritBattLatched = true;
        stopCarMotors(true);
        triggerOledEmotion('u', 3000UL);
        setOledBanner("CRIT BATTERY!", 4000UL);
        queueChime(CHIME_LOW_BATT);
        notifyBleEvent("critical_battery", "motors_locked");
        Serial.printf("[BuddyBatt] CRITICAL %d mV (%d%%) -> motors locked\n", mv, buddyBatteryPercent);
    } else if (buddyBatteryPercent <= BUDDY_BATT_LOW_PCT && !buddyLowBattWarned) {
        buddyLowBattWarned = true;
        setOledBanner("LOW BATTERY!", 2500UL);
        queueChime(CHIME_LOW_BATT);
        notifyBleEvent("low_battery", "recharge_soon");
        Serial.printf("[BuddyBatt] LOW %d mV (%d%%)\n", mv, buddyBatteryPercent);
    } else if (buddyBatteryPercent > BUDDY_BATT_LOW_PCT + 5) {
        buddyLowBattWarned = false;
        buddyCritBattLatched = false;
    }
#else
    (void)now;
    buddyBatteryPercent = 100;
#endif
}

#if BUDDY_ENABLE_ULTRASONIC
static void updateUltrasonicNonBlocking(uint32_t now) {
    static uint32_t lastTrigMs = 0;
    static uint32_t pingSentUs = 0;
    static bool pingInFlight = false;

    if (pingInFlight) {
        if (ultraSampleReady) {
            uint32_t us = ultraEchoPulseUs;
            ultraSampleReady = false;
            pingInFlight = false;
            frontDistanceCm = (us == 0 || us > 23000UL) ? 999 : (int)(us / 58UL);
        } else if ((uint32_t)(micros() - pingSentUs) > 22000UL) {
            pingInFlight = false;
            frontDistanceCm = 999;
        }
    }

    if (carState == CAR_FORWARD && frontDistanceCm < BUDDY_ULTRA_STOP_CM) {
        stopCarMotors(true);
        triggerOledEmotion('u', 1500UL);
        setOledBanner("OBSTACLE STOP!", 2000UL);
        queueChime(CHIME_OBSTACLE_ESTOP);
        notifyBleEvent("obstacle_stop", "front_blocked");
        Serial.printf("[BuddyCar] Non-blocking HC-SR04 obstacle at %d cm -> emergency stop!\n", frontDistanceCm);
    }

    if (!pingInFlight && (now - lastTrigMs >= 60UL)) {
        lastTrigMs = now;
        ultraSampleReady = false;
        ultraEchoRiseUs = 0;
        digitalWrite(BUDDY_ULTRA_TRIG_PIN, LOW);
        delayMicroseconds(2);
        digitalWrite(BUDDY_ULTRA_TRIG_PIN, HIGH);
        delayMicroseconds(10);
        digitalWrite(BUDDY_ULTRA_TRIG_PIN, LOW);
        pingSentUs = micros();
        pingInFlight = true;
    }
}
#endif

static void executeMotorCommandNow(const char *action, int durationMs, float speed, bool isSafetyStop) {
    const uint32_t now = millis();
    Serial.printf("[BuddyCar] Command=%s duration=%d speed=%.2f stop=%d\n",
                  action, durationMs, speed, isSafetyStop ? 1 : 0);

    if (isSafetyStop || strcmp(action, "stop") == 0) {
        stopCarMotors(true);
        triggerOledEmotion('u', 1400UL);
        setOledBanner("SAFETY STOP!", 1600UL);
        queueChime(CHIME_OBSTACLE_ESTOP);
        updateBleStatusCharacteristic();
        notifyBleEvent("safety_stop", "command");
        return;
    }

    if (strcmp(action, "idle") == 0) {
        stopCarMotors(false);
        setOledBanner("STANDBY", 1000UL);
        updateBleStatusCharacteristic();
        return;
    }

    if (buddyCritBattLatched) {
        stopCarMotors(true);
        setOledBanner("CRIT BATTERY!", 1800UL);
        queueChime(CHIME_LOW_BATT);
        return;
    }

    if (safetyStopLatched || modeMotorsLocked || buddyOtaInProgress || digitalRead(BUDDY_BOOT_BTN_PIN) == LOW) return;

#if BUDDY_ENABLE_L298N
    if (strcmp(action, "forward") == 0) {
#if BUDDY_ENABLE_ULTRASONIC
        if (frontDistanceCm < BUDDY_ULTRA_STOP_CM) {
            stopCarMotors(true);
            triggerOledEmotion('u', 1500UL);
            setOledBanner("BLOCKED AHEAD!", 1800UL);
            queueChime(CHIME_OBSTACLE_ESTOP);
            notifyBleEvent("obstacle_stop", "blocked_ahead");
            return;
        }
#endif
        int ms = (durationMs > 0) ? constrain(durationMs, 200, BUDDY_MAX_MOVE_MS) : BUDDY_DEFAULT_MOVE_MS;
        targetMovePwm = speedFloatToPwm(speed, BUDDY_SPEED_DEFAULT);
        carState = CAR_FORWARD;
        carMotionStartMs = now;
        carMotionEndMs = now + (uint32_t)ms;
        motorEngagePending = false;
        oledTargetLookX = 0.0f;
        oledTargetLookY = -3.0f;
        driveCarWheels(targetMovePwm, targetMovePwm);
        triggerOledEmotion('h', (uint32_t)ms);
    } else if (strcmp(action, "backward") == 0) {
        int ms = (durationMs > 0) ? constrain(durationMs, 200, 2500) : BUDDY_DEFAULT_MOVE_MS;
        targetMovePwm = speedFloatToPwm(speed, BUDDY_SPEED_DEFAULT - 20);
        carState = CAR_BACKWARD;
        carMotionStartMs = now;
        carMotionEndMs = now + (uint32_t)ms;
        motorEngagePending = false;
        oledTargetLookX = 0.0f;
        oledTargetLookY = 4.0f;
        driveCarWheels(-targetMovePwm, -targetMovePwm);
    } else if (strcmp(action, "turn_left") == 0) {
        int ms = (durationMs > 0) ? constrain(durationMs, 150, 3000) : BUDDY_DEFAULT_TURN_MS;
        int turnPwm = speedFloatToPwm(speed, BUDDY_SPEED_TURN);
        if (turnPwm < BUDDY_SPEED_TURN - 25) turnPwm = BUDDY_SPEED_TURN;
        targetMovePwm = turnPwm;
        carState = CAR_LEFT;
        // Anticipatory gaze: eyes look left ~100 ms before motors spin
        oledTargetLookX = -14.0f;
        oledTargetLookY = 0.0f;
        motorEngageAtMs = now + BUDDY_ANTICIPATORY_GAZE_MS;
        motorEngagePending = true;
        carMotionStartMs = motorEngageAtMs;
        carMotionEndMs = motorEngageAtMs + (uint32_t)ms;
    } else if (strcmp(action, "turn_right") == 0) {
        int ms = (durationMs > 0) ? constrain(durationMs, 150, 3000) : BUDDY_DEFAULT_TURN_MS;
        int turnPwm = speedFloatToPwm(speed, BUDDY_SPEED_TURN);
        if (turnPwm < BUDDY_SPEED_TURN - 25) turnPwm = BUDDY_SPEED_TURN;
        targetMovePwm = turnPwm;
        carState = CAR_RIGHT;
        // Anticipatory gaze: eyes look right ~100 ms before motors spin
        oledTargetLookX = 14.0f;
        oledTargetLookY = 0.0f;
        motorEngageAtMs = now + BUDDY_ANTICIPATORY_GAZE_MS;
        motorEngagePending = true;
        carMotionStartMs = motorEngageAtMs;
        carMotionEndMs = motorEngageAtMs + (uint32_t)ms;
    } else if (strcmp(action, "nod") == 0) {
        int ms = (durationMs > 0) ? constrain(durationMs, 300, 1600) : 640;
        carState = CAR_DANCE_NOD;
        motorEngagePending = false;
        carMotionStartMs = now;
        carMotionEndMs = now + (uint32_t)ms;
        triggerOledEmotion('h', 1200UL);
    } else if (strcmp(action, "shake_head") == 0) {
        int ms = (durationMs > 0) ? constrain(durationMs, 300, 1600) : 640;
        carState = CAR_DANCE_SHAKE;
        motorEngagePending = false;
        carMotionStartMs = now;
        carMotionEndMs = now + (uint32_t)ms;
        triggerOledEmotion('h', 1200UL);
    }
#endif
}

static void updateCarMotion(uint32_t now) {
#if BUDDY_ENABLE_ULTRASONIC
    updateUltrasonicNonBlocking(now);
#endif

    if (motorEngagePending && (int32_t)(now - motorEngageAtMs) >= 0) {
        motorEngagePending = false;
        if (carState == CAR_LEFT)       driveCarWheels(-targetMovePwm, targetMovePwm);
        else if (carState == CAR_RIGHT) driveCarWheels(targetMovePwm, -targetMovePwm);
    }

    if (carState != CAR_IDLE && !motorEngagePending) {
        if ((int32_t)(now - carMotionEndMs) >= 0) {
            stopCarMotors(false);
        } else {
#if BUDDY_ENABLE_L298N
            if (carState == CAR_DANCE_NOD) {
                int phase = (int)((now - carMotionStartMs) / 160UL);
                int p = (phase % 2 == 0) ? BUDDY_SPEED_MIN_MOVE + 25 : -(BUDDY_SPEED_MIN_MOVE + 25);
                oledTargetLookY = (phase % 2 == 0) ? 4.0f : -4.0f;
                driveCarWheels(p, p);
            } else if (carState == CAR_DANCE_SHAKE) {
                int phase = (int)((now - carMotionStartMs) / 160UL);
                int p = (phase % 2 == 0) ? BUDDY_SPEED_TURN : -BUDDY_SPEED_TURN;
                oledTargetLookX = (phase % 2 == 0) ? -12.0f : 12.0f;
                driveCarWheels(-p, p);
            }
#endif
        }
    }

#if BUDDY_ENABLE_L298N
    stepMotorRamp();
#endif
}

// ============================================================================
//  AUDIO TASK (CORE 1, HIGH PRIO): FULL-DUPLEX I2S0/I2S1 + SYNTH + ECHO GATE
// ============================================================================
#if BUDDY_ENABLE_I2S_AUDIO
static void setupBuddyStandaloneI2s() {
    // I2S0 RX: INMP441 16 kHz, 32-bit stereo
    i2s_chan_config_t rxChanCfg = I2S_CHANNEL_DEFAULT_CONFIG(BUDDY_MIC_I2S_PORT, I2S_ROLE_MASTER);
    rxChanCfg.dma_desc_num = 6;
    rxChanCfg.dma_frame_num = BUDDY_AUDIO_FRAME_SAMPLES;
    if (i2s_new_channel(&rxChanCfg, nullptr, &buddyRxChan) == ESP_OK) {
        i2s_std_config_t rxStdCfg = {
            .clk_cfg = I2S_STD_CLK_DEFAULT_CONFIG(BUDDY_AUDIO_SAMPLE_RATE),
            .slot_cfg = I2S_STD_PHILIP_SLOT_DEFAULT_CONFIG(I2S_DATA_BIT_WIDTH_32BIT, I2S_SLOT_MODE_STEREO),
            .gpio_cfg = {
                .mclk = I2S_GPIO_UNUSED,
                .bclk = BUDDY_MIC_SCK_PIN,
                .ws = BUDDY_MIC_WS_PIN,
                .dout = I2S_GPIO_UNUSED,
                .din = BUDDY_MIC_SD_PIN,
                .invert_flags = { .mclk_inv = false, .bclk_inv = false, .ws_inv = false }
            }
        };
        rxStdCfg.slot_cfg.slot_mask = I2S_STD_SLOT_BOTH;
        // Weak pulldown on SD prevents floating-pin noise during the tri-stated INMP441 slot
        gpio_pulldown_en((gpio_num_t)BUDDY_MIC_SD_PIN);
        if (i2s_channel_init_std_mode(buddyRxChan, &rxStdCfg) == ESP_OK &&
            i2s_channel_enable(buddyRxChan) == ESP_OK) {
            Serial.println("[BuddyAudio] INMP441 I2S0 RX initialized @ 16 kHz (SCK=4, WS=5, SD=6)");
        } else {
            Serial.println("[BuddyAudio] INMP441 I2S0 RX init FAILED");
            i2s_del_channel(buddyRxChan);
            buddyRxChan = nullptr;
        }
    }

    // I2S1 TX: MAX98357A 16 kHz, 16-bit stereo
    i2s_chan_config_t txChanCfg = I2S_CHANNEL_DEFAULT_CONFIG(BUDDY_SPK_I2S_PORT, I2S_ROLE_MASTER);
    txChanCfg.dma_desc_num = 8;
    txChanCfg.dma_frame_num = BUDDY_AUDIO_FRAME_SAMPLES;
    txChanCfg.auto_clear = true;
    if (i2s_new_channel(&txChanCfg, &buddyTxChan, nullptr) == ESP_OK) {
        i2s_std_config_t txStdCfg = {
            .clk_cfg = I2S_STD_CLK_DEFAULT_CONFIG(BUDDY_AUDIO_SAMPLE_RATE),
            .slot_cfg = I2S_STD_PHILIP_SLOT_DEFAULT_CONFIG(I2S_DATA_BIT_WIDTH_16BIT, I2S_SLOT_MODE_STEREO),
            .gpio_cfg = {
                .mclk = I2S_GPIO_UNUSED,
                .bclk = BUDDY_SPK_BCLK_PIN,
                .ws = BUDDY_SPK_LRC_PIN,
                .dout = BUDDY_SPK_DIN_PIN,
                .din = I2S_GPIO_UNUSED,
                .invert_flags = { .mclk_inv = false, .bclk_inv = false, .ws_inv = false }
            }
        };
        if (i2s_channel_init_std_mode(buddyTxChan, &txStdCfg) == ESP_OK &&
            i2s_channel_enable(buddyTxChan) == ESP_OK) {
            Serial.println("[BuddyAudio] MAX98357A I2S1 TX initialized @ 16 kHz (BCLK=7, LRC=10, DIN=11)");
        } else {
            Serial.println("[BuddyAudio] MAX98357A I2S1 TX init FAILED");
            i2s_del_channel(buddyTxChan);
            buddyTxChan = nullptr;
        }
    } else {
        Serial.println("[BuddyAudio] MAX98357A I2S1 TX channel allocation FAILED");
    }
}

struct ChimeNote {
    float freqHz;
    uint16_t durationSamples;
    float amp;
};

struct ChimeSynthState {
    BuddyChimeId activeId = CHIME_NONE;
    uint8_t noteIdx = 0;
    uint8_t noteCount = 0;
    uint16_t noteSamplePos = 0;
    float phase = 0.0f;
    ChimeNote notes[4];

    void start(BuddyChimeId id) {
        activeId = id;
        noteIdx = 0;
        noteSamplePos = 0;
        phase = 0.0f;
        switch (id) {
            case CHIME_BOOT:
                noteCount = 3;
                notes[0] = {523.25f, 1280, 0.35f}; // C5
                notes[1] = {659.25f, 1280, 0.35f}; // E5
                notes[2] = {783.99f, 1920, 0.40f}; // G5
                break;
            case CHIME_BLE_PAIRED:
                noteCount = 2;
                notes[0] = {880.00f, 1120, 0.36f}; // A5
                notes[1] = {1108.73f, 1760, 0.40f}; // C#6
                break;
            case CHIME_WAKE_LISTEN:
                noteCount = 2;
                notes[0] = {520.00f, 800, 0.32f};
                notes[1] = {780.00f, 1280, 0.36f};
                break;
            case CHIME_OBSTACLE_ESTOP:
                noteCount = 2;
                notes[0] = {880.00f, 1440, 0.48f};
                notes[1] = {620.00f, 2080, 0.48f};
                break;
            case CHIME_LOW_BATT:
                noteCount = 2;
                notes[0] = {587.33f, 1600, 0.38f};
                notes[1] = {392.00f, 2400, 0.38f};
                break;
            default:
                noteCount = 0;
                activeId = CHIME_NONE;
                break;
        }
    }

    bool renderAndMix(int32_t *mixBuf, size_t samples) {
        if (activeId == CHIME_NONE || noteIdx >= noteCount) {
            activeId = CHIME_NONE;
            return false;
        }
        bool produced = false;
        for (size_t i = 0; i < samples; i++) {
            if (noteIdx >= noteCount) {
                activeId = CHIME_NONE;
                break;
            }
            const ChimeNote &n = notes[noteIdx];
            // 8 ms smooth attack/release envelope (128 samples @ 16 kHz)
            float env = 1.0f;
            if (noteSamplePos < 128) {
                env = (float)noteSamplePos / 128.0f;
            } else if (noteSamplePos + 128 > n.durationSamples) {
                env = (float)(n.durationSamples - noteSamplePos) / 128.0f;
                if (env < 0.0f) env = 0.0f;
            }
            float s = sinf(phase) * (n.amp * env * 22000.0f);
            mixBuf[i] += (int32_t)s;
            phase += 6.2831853f * n.freqHz / (float)BUDDY_AUDIO_SAMPLE_RATE;
            if (phase >= 6.2831853f) phase -= 6.2831853f;
            noteSamplePos++;
            produced = true;
            if (noteSamplePos >= n.durationSamples) {
                noteIdx++;
                noteSamplePos = 0;
            }
        }
        return produced;
    }
};

static void buddyAudioTask(void *arg) {
    (void)arg;
    ChimeSynthState synth;
    int32_t *rawStereo = (int32_t *)heap_caps_malloc(BUDDY_AUDIO_FRAME_SAMPLES * 2 * sizeof(int32_t), MALLOC_CAP_INTERNAL | MALLOC_CAP_8BIT);
    int16_t *micPcm16  = (int16_t *)heap_caps_malloc(BUDDY_AUDIO_FRAME_BYTES, MALLOC_CAP_INTERNAL | MALLOC_CAP_8BIT);
    int16_t *spkMono   = (int16_t *)heap_caps_malloc(BUDDY_AUDIO_FRAME_BYTES, MALLOC_CAP_INTERNAL | MALLOC_CAP_8BIT);
    int16_t *spkStereo = (int16_t *)heap_caps_malloc(BUDDY_AUDIO_FRAME_SAMPLES * 2 * sizeof(int16_t), MALLOC_CAP_INTERNAL | MALLOC_CAP_8BIT);
    int32_t *mixBuf    = (int32_t *)heap_caps_malloc(BUDDY_AUDIO_FRAME_SAMPLES * sizeof(int32_t), MALLOC_CAP_INTERNAL | MALLOC_CAP_8BIT);

    if (!rawStereo || !micPcm16 || !spkMono || !spkStereo || !mixBuf) {
        Serial.println("[BuddyAudio] CRITICAL: failed to allocate DMA work buffers!");
        vTaskDelete(nullptr);
        return;
    }

    float dcXPrev = 0.0f;
    float dcYPrev = 0.0f;
    float micFadeGain = 0.0f;
    uint32_t txLogCount = 0;
    int32_t peakWindow = 0;

    for (;;) {
        const uint32_t now = millis();

        // 1) Drain queued synth chimes
        BuddyChimeId nextChime = CHIME_NONE;
        if (chimeQueue && synth.activeId == CHIME_NONE && xQueueReceive(chimeQueue, &nextChime, 0) == pdTRUE) {
            synth.start(nextChime);
        }

        // 2) TX Path: pop from PSRAM jitter buffer + mix synth chime + quadratic volume
        memset(mixBuf, 0, BUDDY_AUDIO_FRAME_SAMPLES * sizeof(int32_t));
        bool hasSpkData = false;
        size_t availSpk = spkJitterRing.available();

        if (availSpk > 0) {
            bool readyToPlay = !spkPrebuffering ||
                               (availSpk >= BUDDY_SPK_PREBUF_BYTES) ||
                               spkFlushTail ||
                               ((now - spkStreamStartMs) > 45UL);
            if (readyToPlay) {
                spkPrebuffering = false;
                size_t popped = spkJitterRing.pop((uint8_t *)spkMono, BUDDY_AUDIO_FRAME_BYTES);
                size_t nSamp = popped / sizeof(int16_t);
                for (size_t i = 0; i < nSamp; i++) {
                    mixBuf[i] += spkMono[i];
                }
                if (nSamp > 0) hasSpkData = true;
            }
        } else if (spkFlushTail) {
            spkFlushTail = false;
            speakerStreamActive = false;
        }

        bool hasChimeData = synth.renderAndMix(mixBuf, BUDDY_AUDIO_FRAME_SAMPLES);
        bool txActiveNow = hasSpkData || hasChimeData;

        if (txActiveNow && buddyTxChan) {
            float vNorm = (float)buddySpeakerVolume / 100.0f;
            float quadGain = vNorm * vNorm; // Commercial quadratic perceptual volume curve
            int32_t framePeak = 0;
            for (size_t i = 0; i < BUDDY_AUDIO_FRAME_SAMPLES; i++) {
                int32_t scaled = (int32_t)lroundf((float)mixBuf[i] * quadGain);
                if (scaled > 32767) scaled = 32767;
                if (scaled < -32768) scaled = -32768;
                int16_t s = (int16_t)scaled;
                spkStereo[i * 2] = s;
                spkStereo[i * 2 + 1] = s;
                int32_t a = (s < 0) ? -s : s;
                if (a > framePeak) framePeak = a;
            }
            // Scale peak for responsive OLED mouth visualization
            uint8_t lvl = (uint8_t)constrain((framePeak * 255) / 14000, 0, 255);
            speakerLiveLevel = lvl;
            lastSpkOutEndMs = now;

            size_t written = 0;
            const size_t expectedBytes = BUDDY_AUDIO_FRAME_SAMPLES * 2 * sizeof(int16_t);
            const esp_err_t result = i2s_channel_write(buddyTxChan, spkStereo, expectedBytes,
                                                       &written, pdMS_TO_TICKS(25));
            if (result != ESP_OK || written != expectedBytes) {
                speakerLastError = result == ESP_OK ? ESP_ERR_INVALID_SIZE : result;
                speakerTxErrors++;
            } else if (framePeak > 0) {
                speakerLastPeak = (uint32_t)framePeak;
                speakerTxFrames++;
            }
        } else {
            // Smooth decay of OLED mouth level when idle + keep I2S1 clocked with silence to prevent MAX98357A hum
            uint8_t cur = speakerLiveLevel;
            speakerLiveLevel = (cur > 24) ? (uint8_t)(cur - 24) : 0;
            if (buddyTxChan) {
                memset(spkStereo, 0, BUDDY_AUDIO_FRAME_SAMPLES * 2 * sizeof(int16_t));
                size_t written = 0;
                i2s_channel_write(buddyTxChan, spkStereo, BUDDY_AUDIO_FRAME_SAMPLES * 2 * sizeof(int16_t),
                                  &written, pdMS_TO_TICKS(5));
            }
        }

        // 3) RX Path: INMP441 16 kHz I2S0 read + DC HPF + Smart Echo Gating
        if (buddyRxChan && (robotMicStreaming || adminMicStreaming)) {
            size_t bytesRead = 0;
            if (i2s_channel_read(buddyRxChan, rawStereo, BUDDY_AUDIO_FRAME_SAMPLES * 2 * sizeof(int32_t),
                                 &bytesRead, pdMS_TO_TICKS(25)) == ESP_OK && bytesRead >= 8) {
                size_t frames = bytesRead / (2 * sizeof(int32_t));
                if (frames > BUDDY_AUDIO_FRAME_SAMPLES) frames = BUDDY_AUDIO_FRAME_SAMPLES;

                const bool echoGateActive = speakerStreamActive ||
                                            txActiveNow ||
                                            (lastSpkOutEndMs != 0 && (now - lastSpkOutEndMs < BUDDY_ECHO_GATE_TAIL_MS));

                if (echoGateActive) {
                    // Keep DC filter gently tracking or reset fade-in, do NOT uplink speaker echo
                    micFadeGain = 0.0f;
                    for (size_t i = 0; i < frames; i++) {
                        int32_t s = rawStereo[i * 2];
                        float x = (float)(s >> 15);
                        float y = x - dcXPrev + 0.995f * dcYPrev;
                        dcXPrev = x;
                        dcYPrev = y;
                    }
                } else {
                    // Pick active slot once per frame (Left if L/R=GND, Right only if Left is completely dead)
                    bool useLeft = false;
                    for (size_t i = 0; i < frames; i++) {
                        if (rawStereo[i * 2] != 0) {
                            useLeft = true;
                            break;
                        }
                    }
                    const float fadeStep = (float)BUDDY_AUDIO_FRAME_SAMPLES / ((float)BUDDY_AUDIO_SAMPLE_RATE * ((float)BUDDY_MIC_FADE_IN_MS / 1000.0f));
                    const float stepPerSample = fadeStep / (float)frames;
                    for (size_t i = 0; i < frames; i++) {
                        int32_t s = useLeft ? rawStereo[i * 2] : rawStereo[i * 2 + 1];
                        float x = (float)(s >> 15);
                        float y = x - dcXPrev + 0.995f * dcYPrev;
                        dcXPrev = x;
                        dcYPrev = y;
                        if (micFadeGain < 1.0f) {
                            y *= micFadeGain;
                            micFadeGain += stepPerSample;
                            if (micFadeGain > 1.0f) micFadeGain = 1.0f;
                        }
                        if (y > 32767.0f) y = 32767.0f;
                        if (y < -32768.0f) y = -32768.0f;
                        int16_t sample = (int16_t)y;
                        micPcm16[i] = sample;
                        int32_t a = sample < 0 ? -sample : sample;
                        if (a > peakWindow) peakWindow = a;
                    }
                    if (micUplinkRing.push((const uint8_t *)micPcm16, frames * sizeof(int16_t), true) > 0) {
                        txLogCount++;
                        if (txLogCount == 1 || (txLogCount % 50) == 0) {
                            Serial.printf("[BuddyAudio] Mic PSRAM queued frames=%u peak=%d\n",
                                          (unsigned)txLogCount, (int)peakWindow);
                            peakWindow = 0;
                        }
                        if (connTaskHandle) xTaskNotifyGive(connTaskHandle);
                    }
                }
            }
        } else {
            // Wait up to 20 ms or wake immediately when speaker data or chime arrives
            if (!txActiveNow) {
                ulTaskNotifyTake(pdTRUE, pdMS_TO_TICKS(20));
            }
        }
    }
}
#endif // BUDDY_ENABLE_I2S_AUDIO

static void queueChime(BuddyChimeId id) {
#if BUDDY_ENABLE_I2S_AUDIO
    if (chimeQueue && id != CHIME_NONE) {
        xQueueSend(chimeQueue, &id, 0);
        if (audioTaskHandle) xTaskNotifyGive(audioTaskHandle);
    }
#else
    (void)id;
#endif
}

// ============================================================================
//  PROTOCOL ENVELOPE, TRANSPORT ABSTRACTION (WS / WSS) & BLE GATT
// ============================================================================
static bool isAllowlistedAction(const char *action) {
    return strcmp(action, "stop") == 0 ||
           strcmp(action, "forward") == 0 ||
           strcmp(action, "backward") == 0 ||
           strcmp(action, "turn_left") == 0 ||
           strcmp(action, "turn_right") == 0 ||
           strcmp(action, "nod") == 0 ||
           strcmp(action, "shake_head") == 0 ||
           strcmp(action, "idle") == 0;
}

static void deriveAesKey32FromSecret(const char *secret, uint8_t outKey[32]) {
    memset(outKey, 0, 32);
    size_t len = strlen(secret);
    if (len > 32) len = 32;
    memcpy(outKey, secret, len);
}

static uint32_t hashStreamId(const char *s) {
    uint32_t h = 2166136261u;
    if (!s) return h;
    while (*s) {
        h ^= (uint8_t)(*s++);
        h *= 16777619u;
    }
    return h;
}

static void updateBleStatusCharacteristic() {
    if (!charRobotStatus) return;
    JsonDocument doc;
    doc["battery"] = getBuddyBatteryPercent();
    doc["wifi"] = (WiFi.status() == WL_CONNECTED);
    doc["ai_mode"] = phoneSessionActive ? "android_primary" : "esp32_offline";
    doc["safety_stop"] = safetyStopLatched;
    String jsonStr;
    serializeJson(doc, jsonStr);
    charRobotStatus.setValue(jsonStr);
    if (bleServerReady && buddyBleServer.getConnectedCount() > 0) {
        charRobotStatus.notify();
    }
}

static void notifyBleEvent(const char *eventType, const char *detail) {
    if (!charEvent || !bleServerReady || buddyBleServer.getConnectedCount() == 0) return;
    JsonDocument ev;
    ev["event"] = eventType ? eventType : "info";
    if (detail && detail[0] != '\0') ev["detail"] = detail;
    ev["ts_ms"] = millis();
    ev["battery"] = getBuddyBatteryPercent();
    ev["safety_stop"] = safetyStopLatched;
    String out;
    serializeJson(ev, out);
    charEvent.setValue(out);
    charEvent.notify();
}

// Unified WS/WSS send helpers (called exclusively from Core 0 Connectivity / WSS worker)
struct WssAsyncSendWork {
    httpd_handle_t hd;
    int fd;
    httpd_ws_type_t type;
    size_t len;
    uint8_t data[1];
};

static void wssAsyncWorker(void *arg) {
    WssAsyncSendWork *work = (WssAsyncSendWork *)arg;
    if (!work) return;
    if (httpd_ws_get_fd_info(work->hd, work->fd) == HTTPD_WS_CLIENT_WEBSOCKET) {
        httpd_ws_frame_t frame = {};
        frame.final = true;
        frame.fragmented = false;
        frame.type = work->type;
        frame.payload = work->data;
        frame.len = work->len;
        httpd_ws_send_frame_async(work->hd, work->fd, &frame);
    }
    free(work);
}

static bool wsTransportSendText(uint8_t clientId, const String &text) {
    if (wssActive && buddyWssServer) {
        int fd = (clientId < 4) ? buddyWssClients[clientId] : -1;
        if (fd < 0) return false;
        size_t len = text.length();
        WssAsyncSendWork *work = (WssAsyncSendWork *)malloc(sizeof(WssAsyncSendWork) + len);
        if (!work) return false;
        work->hd = buddyWssServer;
        work->fd = fd;
        work->type = HTTPD_WS_TYPE_TEXT;
        work->len = len;
        memcpy(work->data, text.c_str(), len);
        if (httpd_queue_work(buddyWssServer, wssAsyncWorker, work) != ESP_OK) {
            free(work);
            return false;
        }
        return true;
    }
    if (!buddyWs) return false;
    return buddyWs->sendTXT(clientId, (const uint8_t *)text.c_str(), text.length());
}

static bool wsTransportSendBin(uint8_t clientId, const uint8_t *data, size_t len) {
    if (wssActive && buddyWssServer) {
        int fd = (clientId < 4) ? buddyWssClients[clientId] : -1;
        if (fd < 0) return false;
        WssAsyncSendWork *work = (WssAsyncSendWork *)malloc(sizeof(WssAsyncSendWork) + len);
        if (!work) return false;
        work->hd = buddyWssServer;
        work->fd = fd;
        work->type = HTTPD_WS_TYPE_BINARY;
        work->len = len;
        memcpy(work->data, data, len);
        if (httpd_queue_work(buddyWssServer, wssAsyncWorker, work) != ESP_OK) {
            free(work);
            return false;
        }
        return true;
    }
    if (!buddyWs) return false;
    return buddyWs->sendBIN(clientId, data, len);
}

static void sendEnvelope(uint8_t clientNum, const char *sessionId, const char *type, JsonDocument &payloadDoc) {
    JsonDocument doc;
    doc["protocol_version"] = 1;
    doc["robot_id"] = BUDDY_ROBOT_ID;
    doc["session_id"] = sessionId;
    uint32_t seq = outboundSeq++;
    doc["message_id"] = String(millis()) + "-" + String(seq);
    doc["sequence"] = seq;
    doc["type"] = type;
    doc["timestamp"] = (millis() / 1000UL) + 1UL;
    doc["payload"] = payloadDoc.as<JsonVariant>();

    String out;
    serializeJson(doc, out);
    wsTransportSendText(clientNum, out);
}

static void sendRobotError(uint8_t clientNum, const char *sessionId, const char *code,
                           const char *message, bool recoverable) {
    JsonDocument err;
    err["code"] = code;
    err["message"] = message;
    err["recoverable"] = recoverable;
    sendEnvelope(clientNum, sessionId, "robot.error", err);
}

bool sendBuddyMicPcm16(const uint8_t *pcm, size_t len, bool isLastFrame) {
    if (!robotMicStreaming && !adminMicStreaming) return false;
    if (len > 0 && pcm == nullptr) return false;

    const size_t totalLen = 16 + len;
    uint8_t stackBuf[16 + BUDDY_AUDIO_FRAME_BYTES];
    uint8_t *frame = (totalLen <= sizeof(stackBuf)) ? stackBuf : (uint8_t *)malloc(totalLen);
    if (frame == nullptr) return false;

    const uint32_t seq = micFrameSeq++;
    const uint32_t tsMs = (uint32_t)(millis() - micStreamStartMs);

    // Wire layout (Big Endian, 16-byte BinaryAudioFrame header): "BD", version=1, flags, streamIdHash, seq, tsMs
    frame[0] = 0x42; // 'B'
    frame[1] = 0x44; // 'D'
    frame[2] = 1;    // version = 1
    frame[3] = isLastFrame ? 0x01 : 0x00;

    frame[8]  = (uint8_t)((seq >> 24) & 0xFF);
    frame[9]  = (uint8_t)((seq >> 16) & 0xFF);
    frame[10] = (uint8_t)((seq >> 8) & 0xFF);
    frame[11] = (uint8_t)(seq & 0xFF);

    frame[12] = (uint8_t)((tsMs >> 24) & 0xFF);
    frame[13] = (uint8_t)((tsMs >> 16) & 0xFF);
    frame[14] = (uint8_t)((tsMs >> 8) & 0xFF);
    frame[15] = (uint8_t)(tsMs & 0xFF);

    if (len > 0) {
        memcpy(frame + 16, pcm, len);
    }

    bool ok = false;
    if (robotMicStreaming) {
        frame[4] = (uint8_t)((micStreamIdHash >> 24) & 0xFF);
        frame[5] = (uint8_t)((micStreamIdHash >> 16) & 0xFF);
        frame[6] = (uint8_t)((micStreamIdHash >> 8) & 0xFF);
        frame[7] = (uint8_t)(micStreamIdHash & 0xFF);
        ok |= wsTransportSendBin(micTargetClientNum, frame, totalLen);
    }
    if (adminMicStreaming) {
        frame[4] = (uint8_t)((adminMicStreamIdHash >> 24) & 0xFF);
        frame[5] = (uint8_t)((adminMicStreamIdHash >> 16) & 0xFF);
        frame[6] = (uint8_t)((adminMicStreamIdHash >> 8) & 0xFF);
        frame[7] = (uint8_t)(adminMicStreamIdHash & 0xFF);
        ok |= wsTransportSendBin(adminMicClientNum, frame, totalLen);
    }
    if (frame != stackBuf) {
        free(frame);
    }
    return ok;
}

static void pauseBleAdvertisingForWs() {
    if (bleServerReady && !bleAdvertPausedForWs) {
        buddyBleServer.advertiseOnDisconnect(false);
        BLE.stopAdvertising();
        bleAdvertPausedForWs = true;
    }
}

static void resumeBleAdvertisingAfterWs() {
    if (bleServerReady && bleAdvertPausedForWs) {
        buddyBleServer.advertiseOnDisconnect(true);
        BLE.startAdvertising();
        bleAdvertPausedForWs = false;
    }
}

static void handleWsClientConnected(uint8_t num) {
    if (!phoneSessionActive) {
        activePhoneClientNum = num;
    }
    Serial.printf("[BuddyBridge] WebSocket client #%u connected\n", num);
}

static void handleWsClientDisconnected(uint8_t num) {
    Serial.printf("[BuddyBridge] WebSocket client #%u disconnected (session=%d activeClient=%u mic=%d)\n",
                  num, phoneSessionActive ? 1 : 0, activePhoneClientNum, robotMicStreaming ? 1 : 0);
    if (adminMicStreaming && num == adminMicClientNum) {
        adminMicStreaming = false;
    }
    if (robotMicStreaming && num == micTargetClientNum) {
        robotMicStreaming = false;
    }
    if (phoneSessionActive && num == activePhoneClientNum) {
        stopCarMotors(false);
        phoneSessionActive = false;
        robotMicStreaming = false;
        speakerStreamActive = false;
        spkJitterRing.clear();
        micUplinkRing.clear();
        updateBleStatusCharacteristic();
        resumeBleAdvertisingAfterWs();
        onBuddyFallbackToEsp32Offline();
    }
}

static void handleWsBinaryPayload(uint8_t num, const uint8_t *payload, size_t length) {
    if (BUDDY_WS_AUTH_TOKEN[0] != 0 && (!phoneSessionActive || activePhoneClientNum != num)) return;
    // 16-byte BinaryAudioFrame header ("BD", version=1) + PCM16 or Opus payload
    if (length >= 16 && payload[0] == 0x42 && payload[1] == 0x44 && payload[2] == 1) {
        const bool isLast = (payload[3] & 0x01) != 0;
        const bool isOpus = (payload[3] & 0x02) != 0;
        const size_t pcmLen = length - 16;
        if (isOpus) {
#if !BUDDY_ENABLE_OPUS_CODEC
            if (speakerRxFrames == 0) {
                Serial.println("[BuddyBridge] Received Opus frame (flag 0x02) while BUDDY_ENABLE_OPUS_CODEC=0; ignoring");
            }
            return;
#endif
        }
        if (!speakerStreamActive && pcmLen > 0) {
            spkStreamStartMs = millis();
            spkPrebuffering = true;
            spkFlushTail = false;
        }
        if (pcmLen > 0) {
            speakerStreamActive = true;
            lastSpeakerAudioMs = millis();
            speakerRxFrames++;
            speakerRxBytes += (uint32_t)pcmLen;
            if (speakerRxFrames == 1) {
                Serial.printf("[BuddyBridge] Speaker RX active (first payload=%u bytes)\n", (unsigned)pcmLen);
            }
            onBuddySpeakerPcm16(payload + 16, pcmLen, isLast);
        }
        if (isLast) {
            spkFlushTail = true;
            Serial.printf("[BuddyBridge] Speaker RX end-of-stream flag (frames=%u bytes=%u)\n",
                          (unsigned)speakerRxFrames, (unsigned)speakerRxBytes);
        }
    }
}

static void handleWsTextPayload(uint8_t num, const uint8_t *payload, size_t length) {
    JsonDocument env;
    if (deserializeJson(env, payload, length) != DeserializationError::Ok) return;
    if ((int)env["protocol_version"] != 1) {
        sendRobotError(num, env["session_id"] | "unknown", "UNSUPPORTED_VERSION", "Only protocol_version 1 supported", false);
        return;
    }

    const char *msgType   = env["type"] | "";
    const char *sessionId = env["session_id"] | "";
    const char *msgId     = env["message_id"] | "";
    const char *robotId   = env["robot_id"] | "";
    long seq              = env["sequence"] | -1L;
    long ts               = env["timestamp"] | 0L;

    if (msgType[0] == '\0' || sessionId[0] == '\0' || robotId[0] == '\0' || seq < 0 || ts <= 0) {
        sendRobotError(num, sessionId[0] ? sessionId : "unknown", "INVALID_ENVELOPE", "Missing required envelope fields", true);
        return;
    }

    // Duplicate & replay suppression via bounded LRU guard
    if (!buddyDupGuard.accept(msgId)) {
        Serial.printf("[BuddySecurity] Dropped duplicate/empty message_id='%s'\n", msgId);
        return;
    }

    const bool isAdminClient = (strncmp(sessionId, "laptop-admin", 12) == 0);


    if (strcmp(msgType, "session.start") == 0) {
        const char *authToken = env["payload"]["auth_token"] | "";
        if (!validateSessionStartAuthToken(sessionId, authToken)) {
            Serial.printf("[BuddySecurity] Rejected session.start client=#%u invalid auth_token\n", num);
            sendRobotError(num, sessionId, "UNAUTHORIZED", "Invalid or missing auth_token", false);
            return;
        }
        if (!isAdminClient) {
            activePhoneClientNum = num;
            portENTER_CRITICAL(&stateMux);
            activeSessionId = sessionId;
            portEXIT_CRITICAL(&stateMux);
            lastPhoneHeartbeatMs = millis();
            voiceStateKnown = false;
            voiceWindowOpen = false;
            phoneSessionActive = true;
            updateBleStatusCharacteristic();
            pauseBleAdvertisingForWs();
            triggerOledEmotion('h', 1200UL);
            setOledBanner("PHONE CONNECTED!", 1800UL);
            queueChime(CHIME_WAKE_LISTEN);
            Serial.printf("[BuddyBridge] Authenticated phone session active (session=%s)\n", sessionId);
        }
        JsonDocument status;
        if (BUDDY_ENABLE_BATTERY_ADC) status["battery_percent"] = getBuddyBatteryPercent();
        status["wifi_rssi"] = WiFi.RSSI();
        status["ai_mode"] = "android_primary";
        status["firmware_version"] = BUDDY_FW_VER;
        status["safety_stop_active"] = safetyStopLatched;
        JsonArray codecs = status["supported_audio_codecs"].to<JsonArray>();
        codecs.add("pcm_s16le");
#if BUDDY_ENABLE_OPUS_CODEC
        codecs.add("opus");
#endif
        sendEnvelope(num, sessionId, "robot.status", status);
        return;
    }

    // Only session.start can establish phone ownership. Development console traffic
    // is disabled when a device token is configured.
    if (isAdminClient) {
        if (BUDDY_WS_AUTH_TOKEN[0] != 0 || strcmp(msgType, "ota.update") == 0) {
            sendRobotError(num, sessionId, "UNAUTHORIZED", "Console disabled", false);
            return;
        }
    } else {
        if (!phoneSessionActive || activePhoneClientNum != num || activeSessionId != sessionId) {
            sendRobotError(num, sessionId, "UNAUTHORIZED", "Start a session first", false);
            return;
        }
        lastPhoneHeartbeatMs = millis();
    }

    if (strcmp(msgType, "voice.window") == 0) {
        if (isAdminClient || !phoneSessionActive || activePhoneClientNum != num) return;
        const int remaining = env["payload"]["remaining_ms"] | 0;
        voiceWindowUntil = millis() + (uint32_t)constrain(remaining, 0, 6000);
        voiceWindowOpen = remaining > 0;
        voiceStateKnown = true;
        return;
    }
    if (strcmp(msgType, "session.end") == 0) {
        if (num == activePhoneClientNum) {
            stopCarMotors(false);
            phoneSessionActive = false;
            robotMicStreaming = false;
            speakerStreamActive = false;
            spkJitterRing.clear();
            micUplinkRing.clear();
            updateBleStatusCharacteristic();
            resumeBleAdvertisingAfterWs();
            onBuddyFallbackToEsp32Offline();
        }
    } else if (strcmp(msgType, "audio.start") == 0) {
        const char *streamId = env["payload"]["stream_id"] | "";
        const char *direction = env["payload"]["direction"] | "";
        int sampleRateHz = env["payload"]["sample_rate_hz"] | 16000;
        int channels = env["payload"]["channels"] | 1;
        if (strcmp(direction, "robot_to_phone") == 0) {
            if (strncmp(streamId, "admin-mic-", 10) == 0) {
                adminMicClientNum = num;
                adminMicStreamIdHash = hashStreamId(streamId);
                adminMicStreaming = true;
            } else {
                micUplinkRing.clear();
                micTargetClientNum = num;
                micStreamIdHash = hashStreamId(streamId);
                micFrameSeq = 0;
                micStreamStartMs = millis();
                robotMicStreaming = true;
                if (audioTaskHandle) xTaskNotifyGive(audioTaskHandle);
            }
        } else if (strcmp(direction, "phone_to_robot") == 0) {
            spkJitterRing.clear();
            spkStreamIdHash = strlen(streamId) > 0 ? hashStreamId(streamId) : 0;
            spkStreamStartMs = millis();
            spkPrebuffering = true;
            spkFlushTail = false;
            speakerStreamActive = true;
            lastSpeakerAudioMs = millis();
            speakerRxFrames = 0;
            speakerRxBytes = 0;
        }
        onBuddyAudioStart(streamId, direction, sampleRateHz, channels);
    } else if (strcmp(msgType, "audio.end") == 0) {
        const char *streamId = env["payload"]["stream_id"] | "";
        const char *reason = env["payload"]["reason"] | "completed";
        const uint32_t endHash = strlen(streamId) > 0 ? hashStreamId(streamId) : 0;
        const bool isAdminMicEnd = strncmp(streamId, "admin-mic-", 10) == 0;
        const bool isPhoneMicEnd = (endHash != 0 && endHash == micStreamIdHash) || strncmp(streamId, "mic-auto-", 9) == 0;
        onBuddyAudioEnd(streamId, reason);
        if (isAdminMicEnd && adminMicStreaming) {
            adminMicStreaming = false;
        } else if (isPhoneMicEnd && robotMicStreaming) {
            sendBuddyMicPcm16(nullptr, 0, true);
            micUplinkRing.clear();
            robotMicStreaming = false;
        } else if (robotMicStreaming && endHash == 0) {
            sendBuddyMicPcm16(nullptr, 0, true);
            micUplinkRing.clear();
            robotMicStreaming = false;
        } else if (!isAdminMicEnd && !isPhoneMicEnd &&
                   (endHash == 0 || spkStreamIdHash == 0 || endHash == spkStreamIdHash)) {
            if (speakerRxFrames > 0) {
                Serial.printf("[BuddyBridge] Speaker RX ended (frames=%u bytes=%u)\n",
                              (unsigned)speakerRxFrames, (unsigned)speakerRxBytes);
                speakerRxFrames = 0;
                speakerRxBytes = 0;
            }
            spkStreamIdHash = 0;
            spkFlushTail = true;
        }
    } else if (strcmp(msgType, "connection.heartbeat") == 0) {
        JsonDocument hb;
        hb["uptime_ms"] = millis();
        hb["free_heap_bytes"] = ESP.getFreeHeap();
        hb["psram_free_bytes"] = ESP.getFreePsram();
        hb["psram_size_bytes"] = ESP.getPsramSize();
        hb["wifi_rssi"] = WiFi.RSSI();
        if (BUDDY_ENABLE_BATTERY_ADC) {
            hb["battery_percent"] = getBuddyBatteryPercent();
            hb["battery_mv"] = buddyBatteryMv;
        }
        hb["motor_pwm_ready"] = motorPwmReady;
        hb["voice_window"] = listeningNow(millis()) && phoneSessionActive;
        hb["ultrasonic_enabled"] = (bool)BUDDY_ENABLE_ULTRASONIC;
        hb["battery_adc"] = (bool)(BUDDY_ENABLE_BATTERY_ADC != 0);
        hb["oled_ready"] =
#if BUDDY_ENABLE_OLED
            oledReady;
#else
            false;
#endif
        hb["oled_addr"] =
#if BUDDY_ENABLE_OLED
            (int)oledAddr;
#else
            0;
#endif
        hb["mic_streaming"] = robotMicStreaming;
        hb["speaker_active"] = speakerStreamActive;
        hb["phone_session"] = phoneSessionActive;
        hb["car_state"] = (int)carState;
        hb["left_pwm"] = currentLeftPwm;
        hb["right_pwm"] = currentRightPwm;
        hb["front_cm"] = frontDistanceCm;
        hb["safety_stop"] = safetyStopLatched;
        hb["use_tls"] = buddyUseTls;
        hb["wss_active"] = wssActive;
        hb["ota_slot"] = buddyRunningSlot;
        hb["fw_ver"] = BUDDY_FW_VER;
        hb["mode"] = activeRobotMode;
        sendEnvelope(num, sessionId, "connection.heartbeat", hb);
    } else if (strcmp(msgType, "robot.mode.set") == 0) {
        const char *mode = env["payload"]["mode"] | "companion";
        const bool validMode =
            strcmp(mode, "companion") == 0 ||
            strcmp(mode, "talkative") == 0 ||
            strcmp(mode, "surveillance") == 0 ||
            strcmp(mode, "patrol") == 0 ||
            strcmp(mode, "sentry") == 0 ||
            strcmp(mode, "focus") == 0 ||
            strcmp(mode, "quiet") == 0;
        if (!validMode) {
            sendRobotError(num, sessionId, "MODE_REJECTED", "Unknown robot mode", true);
            return;
        }
        strncpy(activeRobotMode, mode, sizeof(activeRobotMode) - 1);
        activeRobotMode[sizeof(activeRobotMode) - 1] = '\0';
        const bool lockNow =
            strcmp(mode, "sentry") == 0 ||
            strcmp(mode, "focus") == 0 ||
            strcmp(mode, "quiet") == 0;
        modeMotorsLocked = lockNow;
        if (lockNow) {
            stopCarMotors(false);
        }
        if (strcmp(mode, "surveillance") == 0) setOledBanner("GUARDING", 1800UL);
        else if (strcmp(mode, "talkative") == 0) { triggerOledEmotion('h', 1200UL); setOledBanner("TALKATIVE", 1500UL); }
        else if (strcmp(mode, "patrol") == 0) setOledBanner("PATROL MODE", 1500UL);
        else if (strcmp(mode, "sentry") == 0) setOledBanner("SENTRY LOCK", 1500UL);
        else if (strcmp(mode, "focus") == 0) setOledBanner("FOCUS MODE", 1500UL);
        else if (strcmp(mode, "quiet") == 0) { triggerOledEmotion('z', 1500UL); setOledBanner("QUIET MODE", 1500UL); }
        else setOledBanner("COMPANION", 1200UL);
        JsonDocument ack;
        ack["acked_message_id"] = msgId;
        ack["acked_sequence"] = seq;
        ack["status"] = "ok";
        ack["mode"] = activeRobotMode;
        ack["motors_locked"] = modeMotorsLocked;
        sendEnvelope(num, sessionId, "robot.ack", ack);
    } else if (strcmp(msgType, "robot.command") == 0) {
        const char *action = env["payload"]["action"] | "";
        int durationMs = env["payload"]["duration_ms"] | 0;
        float speed = env["payload"]["speed"] | 0.0f;
        if (!isAllowlistedAction(action)) {
            sendRobotError(num, sessionId, "COMMAND_REJECTED", "Action not allowlisted", true);
            return;
        }
        bool isStop = strcmp(action, "stop") == 0;
        const bool accepted = onBuddyAllowlistedCommand(action, durationMs, speed, isStop);

        JsonDocument ack;
        ack["acked_message_id"] = msgId;
        ack["acked_sequence"] = seq;
        ack["status"] = accepted ? "ok" : "rejected";
        if (!accepted) ack["detail"] = !motorPwmReady ? "Motor PWM unavailable" :
            safetyStopLatched ? "Safety stop active" : "Motion inhibited or queue full";
        sendEnvelope(num, sessionId, "robot.ack", ack);
    } else if (strcmp(msgType, "ota.update") == 0) {
        const char *url = env["payload"]["url"] | "";
        const char *sha = env["payload"]["sha256"] | "";
        if (!phoneSessionActive || url[0] == '\0') {
            sendRobotError(num, sessionId, "OTA_REJECTED", "Requires active authenticated session and valid URL", true);
            return;
        }
        WifiProvisionMsg otaMsg = {};
        otaMsg.type = WIFI_EVT_OTA_URL;
        strncpy(otaMsg.ssidOrUrl, url, sizeof(otaMsg.ssidOrUrl) - 1);
        strncpy(otaMsg.pskOrSha, sha, sizeof(otaMsg.pskOrSha) - 1);
        if (wifiProvQueue) xQueueSend(wifiProvQueue, &otaMsg, 0);
        JsonDocument ack;
        ack["acked_message_id"] = msgId;
        ack["acked_sequence"] = seq;
        ack["status"] = "accepted";
        sendEnvelope(num, sessionId, "robot.ack", ack);
    }
}

static void handleWsEvent(uint8_t num, WStype_t type, uint8_t *payload, size_t length) {
    switch (type) {
        case WStype_CONNECTED:
            handleWsClientConnected(num);
            break;
        case WStype_DISCONNECTED:
            handleWsClientDisconnected(num);
            break;
        case WStype_BIN:
            handleWsBinaryPayload(num, payload, length);
            break;
        case WStype_TEXT:
            handleWsTextPayload(num, payload, length);
            break;
        default:
            break;
    }
}

#if BUDDY_ENABLE_WSS_TLS
static int wssFindOrAllocSlot(int fd) {
    for (int i = 0; i < 4; i++) {
        if (buddyWssClients[i] == fd) return i;
    }
    for (int i = 0; i < 4; i++) {
        if (buddyWssClients[i] < 0) {
            buddyWssClients[i] = fd;
            handleWsClientConnected((uint8_t)i);
            return i;
        }
    }
    return -1;
}

static void wssOnCloseFd(httpd_handle_t hd, int fd) {
    (void)hd;
    for (int i = 0; i < 4; i++) {
        if (buddyWssClients[i] == fd) {
            buddyWssClients[i] = -1;
            handleWsClientDisconnected((uint8_t)i);
            break;
        }
    }
    close(fd);
}

static esp_err_t wssEndpointHandler(httpd_req_t *req) {
    int fd = httpd_req_to_sockfd(req);
    int slot = wssFindOrAllocSlot(fd);
    if (req->method == HTTP_GET) {
        return ESP_OK; // Handshake completed
    }
    if (slot < 0) return ESP_FAIL;

    httpd_ws_frame_t wsPkt = {};
    wsPkt.type = HTTPD_WS_TYPE_TEXT;
    esp_err_t ret = httpd_ws_recv_frame(req, &wsPkt, 0);
    if (ret != ESP_OK) return ret;

    if (wsPkt.len > 0) {
        uint8_t *buf = (uint8_t *)malloc(wsPkt.len + 1);
        if (!buf) return ESP_ERR_NO_MEM;
        wsPkt.payload = buf;
        ret = httpd_ws_recv_frame(req, &wsPkt, wsPkt.len);
        if (ret == ESP_OK) {
            buf[wsPkt.len] = '\0';
            if (wsPkt.type == HTTPD_WS_TYPE_TEXT) {
                handleWsTextPayload((uint8_t)slot, buf, wsPkt.len);
            } else if (wsPkt.type == HTTPD_WS_TYPE_BINARY) {
                handleWsBinaryPayload((uint8_t)slot, buf, wsPkt.len);
            } else if (wsPkt.type == HTTPD_WS_TYPE_CLOSE) {
                // httpd owns fd and invokes close_fn=wssOnCloseFd after close; do not double-close here.
                if (buddyWssClients[slot] == fd) {
                    buddyWssClients[slot] = -1;
                    handleWsClientDisconnected((uint8_t)slot);
                }
            }
        }
        free(buf);
    }
    return ret;
}

static bool tryStartWssServer() {
    buddyPrefs.begin("buddy", true);
    String certPem = buddyPrefs.getString("tls_cert", BUDDY_TLS_SERVER_CERT_PEM);
    String keyPem  = buddyPrefs.getString("tls_key", BUDDY_TLS_SERVER_KEY_PEM);
    buddyPrefs.end();

    if (certPem.length() < 64 || keyPem.length() < 64) {
        Serial.println("[BuddyTLS] use_tls=true requested, but no PEM server cert/key provisioned!");
        notifyBleEvent("tls_warning", "missing_server_cert");
        return false;
    }

    static String s_certHold, s_keyHold;
    s_certHold = certPem;
    s_keyHold = keyPem;

    httpd_ssl_config_t conf = HTTPD_SSL_CONFIG_DEFAULT();
    conf.httpd.core_id = 0;
    conf.httpd.max_open_sockets = 4;
    conf.httpd.close_fn = wssOnCloseFd;
    conf.port_secure = buddyWsPort;
    conf.servercert = (const uint8_t *)s_certHold.c_str();
    conf.servercert_len = s_certHold.length() + 1;
    conf.prvtkey_pem = (const uint8_t *)s_keyHold.c_str();
    conf.prvtkey_len = s_keyHold.length() + 1;

    if (httpd_ssl_start(&buddyWssServer, &conf) != ESP_OK) {
        Serial.println("[BuddyTLS] httpd_ssl_start failed!");
        buddyWssServer = nullptr;
        return false;
    }

    static const httpd_uri_t wsRoot = {
        .uri = "/", .method = HTTP_GET, .handler = wssEndpointHandler,
        .user_ctx = nullptr, .is_websocket = true, .handle_ws_control_frames = true, .supported_subprotocol = nullptr
    };
    static const httpd_uri_t wsPath = {
        .uri = "/ws", .method = HTTP_GET, .handler = wssEndpointHandler,
        .user_ctx = nullptr, .is_websocket = true, .handle_ws_control_frames = true, .supported_subprotocol = nullptr
    };
    httpd_register_uri_handler(buddyWssServer, &wsRoot);
    httpd_register_uri_handler(buddyWssServer, &wsPath);
    wssActive = true;
    wsStarted = true;
    Serial.printf("[BuddyTLS] WSS (TLS 1.2/1.3) server active on wss://%s:%u\n",
                  WiFi.localIP().toString().c_str(), buddyWsPort);
    return true;
}
#endif // BUDDY_ENABLE_WSS_TLS

// BLE GATT Handlers
static void handleBlePairingChallengeWrite(BLECharacteristic &chr, const BLEConnInfo &conn) {
    (void)conn;
    size_t valLen = 0;
    const uint8_t *raw = chr.getValue(&valLen);
    if (!raw || valLen < 48 || !charPairingChallenge) {
        uint8_t fail[1] = {0x00};
        if (charPairingChallenge) {
            charPairingChallenge.setValue(fail, 1);
            charPairingChallenge.notify();
        }
        return;
    }

    const uint8_t *nonce = raw;
    const uint8_t *receivedProof = raw + 16;

    uint8_t msgBuf[128];
    size_t idLen = strlen(BUDDY_ROBOT_ID);
    if (16 + idLen > sizeof(msgBuf)) return;
    memcpy(msgBuf, nonce, 16);
    memcpy(msgBuf + 16, BUDDY_ROBOT_ID, idLen);

    uint8_t expected[32] = {0};
    size_t macLen = 0;
    psa_crypto_init();
    psa_key_attributes_t attr = PSA_KEY_ATTRIBUTES_INIT;
    psa_set_key_usage_flags(&attr, PSA_KEY_USAGE_SIGN_MESSAGE);
    psa_set_key_algorithm(&attr, PSA_ALG_HMAC(PSA_ALG_SHA_256));
    psa_set_key_type(&attr, PSA_KEY_TYPE_HMAC);
    psa_key_id_t keyId = 0;
    psa_status_t st = psa_import_key(
        &attr, (const uint8_t *)BUDDY_SHARED_SECRET, strlen(BUDDY_SHARED_SECRET), &keyId
    );
    if (st == PSA_SUCCESS) {
        st = psa_mac_compute(
            keyId, PSA_ALG_HMAC(PSA_ALG_SHA_256),
            msgBuf, 16 + idLen, expected, sizeof(expected), &macLen
        );
        psa_destroy_key(keyId);
    }

    uint8_t diff = (st == PSA_SUCCESS && macLen == 32) ? 0 : 1;
    for (int i = 0; i < 32; i++) {
        diff |= (expected[i] ^ receivedProof[i]);
    }

    uint8_t resp[1] = {0x00};
    if (diff == 0) {
        bleAuthenticated = true;
        deriveAesKey32FromSecret(BUDDY_SHARED_SECRET, bleSessionKey32);
        resp[0] = 0x01;
        setOledBanner("BLE PAIRED!", 1500UL);
        triggerOledEmotion('h', 1500UL);
        queueChime(CHIME_BLE_PAIRED);
        notifyBleEvent("ble_paired", BUDDY_ROBOT_ID);
    } else {
        bleAuthenticated = false;
        notifyBleEvent("ble_auth_failed", "invalid_hmac");
    }
    charPairingChallenge.setValue(resp, 1);
    charPairingChallenge.notify();
}

static void handleBleSessionControlWrite(BLECharacteristic &chr, const BLEConnInfo &conn) {
    (void)conn;
    if (!bleAuthenticated) {
        notifyBleEvent("session_control_error", "unauthenticated");
        return;
    }
    String val = chr.getStringValue();
    JsonDocument doc;
    if (deserializeJson(doc, val) != DeserializationError::Ok) {
        notifyBleEvent("session_control_error", "invalid_json");
        return;
    }

    const char *action = doc["action"] | (doc["command"] | "");
    if (strcmp(action, "start") == 0 || strcmp(action, "session_start") == 0) {
        const char *tok = doc["auth_token"] | "";
        const char *sid = doc["session_id"] | "";
        portENTER_CRITICAL(&stateMux);
        if (tok[0] != '\0') activeBleIssuedToken = tok;
        if (sid[0] != '\0') activeSessionId = sid;
        portEXIT_CRITICAL(&stateMux);
        updateBleStatusCharacteristic();
        notifyBleEvent("session_control_ack", "started");
    } else if (strcmp(action, "end") == 0 || strcmp(action, "session_end") == 0) {
        onBuddyAllowlistedCommand("stop", 0, 0.0f, true);
        phoneSessionActive = false;
        robotMicStreaming = false;
        speakerStreamActive = false;
        updateBleStatusCharacteristic();
        notifyBleEvent("session_control_ack", "ended");
    } else if (strcmp(action, "estop_reset") == 0) {
        if (!buddyCritBattLatched && !buddyOtaInProgress && !bootEstopIsrFlag &&
            digitalRead(BUDDY_BOOT_BTN_PIN) == HIGH) {
            if (motorCmdQueue) xQueueReset(motorCmdQueue);
            safetyStopLatched = false;
            setOledBanner("ESTOP CLEARED", 1200UL);
            updateBleStatusCharacteristic();
            notifyBleEvent("session_control_ack", "estop_reset");
        } else {
            notifyBleEvent("session_control_error", buddyCritBattLatched ? "critical_battery" : "reset_blocked");
        }
    } else if (strcmp(action, "status") == 0) {
        updateBleStatusCharacteristic();
        notifyBleEvent("session_status", WiFi.status() == WL_CONNECTED ? WiFi.localIP().toString().c_str() : "offline");
    } else if (!doc["volume"].isNull()) {
        int vol = constrain((int)(doc["volume"] | 88), 0, 100);
        buddySpeakerVolume = (uint8_t)vol;
        notifyBleEvent("volume_updated", String(vol).c_str());
    } else {
        notifyBleEvent("session_control_error", "unknown_action");
    }
}

static void handleBleWifiProvisionWrite(BLECharacteristic &chr, const BLEConnInfo &conn) {
    (void)conn;
    if (!bleAuthenticated) {
        notifyBleEvent("wifi_error", "unauthenticated");
        return;
    }
    size_t valLen = 0;
    const uint8_t *raw = chr.getValue(&valLen);
    if (!raw || valLen <= 12 + 16) return;

    const uint8_t *iv = raw;
    const uint8_t *cipherAndTag = raw + 12;
    const size_t cipherAndTagLen = valLen - 12;
    const size_t cipherLen = cipherAndTagLen - 16;

    uint8_t *plain = (uint8_t *)malloc(cipherLen + 1);
    if (!plain) return;

    psa_crypto_init();
    psa_key_attributes_t attr = PSA_KEY_ATTRIBUTES_INIT;
    psa_set_key_usage_flags(&attr, PSA_KEY_USAGE_DECRYPT);
    psa_set_key_algorithm(&attr, PSA_ALG_GCM);
    psa_set_key_type(&attr, PSA_KEY_TYPE_AES);
    psa_set_key_bits(&attr, 256);

    psa_key_id_t keyId = 0;
    size_t plainLen = 0;
    psa_status_t status = psa_import_key(&attr, bleSessionKey32, 32, &keyId);
    if (status == PSA_SUCCESS) {
        status = psa_aead_decrypt(
            keyId, PSA_ALG_GCM, iv, 12, nullptr, 0,
            cipherAndTag, cipherAndTagLen, plain, cipherLen + 1, &plainLen
        );
        psa_destroy_key(keyId);
    }

    if (status == PSA_SUCCESS) {
        plain[plainLen] = '\0';
        JsonDocument doc;
        if (deserializeJson(doc, (const char *)plain) == DeserializationError::Ok) {
            const char *ssid = doc["ssid"] | "";
            const char *psk = doc["psk"] | "";
            int wsPort = doc["ws_port"] | 8765;
            bool useTls = doc["use_tls"] | false;
            if (strlen(ssid) > 0) {
                onBuddyWifiProvisioned(ssid, psk, wsPort, useTls);
            }
        }
    } else {
        Serial.printf("[BuddyBridge] Wi-Fi provision GCM decrypt failed status=%d\n", (int)status);
        notifyBleEvent("wifi_error", "gcm_decrypt_failed");
    }
    free(plain);
}

void setupBuddyBridgeBle() {
    static const char *MAVI_BLE_ADV_NAME = "MAVI-ESP32S3-01";
    BTStatus status = BLE.begin(MAVI_BLE_ADV_NAME);
    if (!status) {
        Serial.printf("[BuddyBridge] BLE.begin failed: %s\n", status.toString());
        return;
    }

    buddyBleServer = BLE.createServer();
    bleServerReady = true;
    buddyBleServer.onDisconnect([](BLEServer &s, const BLEConnInfo &conn, uint8_t reason) {
        (void)s; (void)conn; (void)reason;
        bleAuthenticated = false;
    });
    buddyBleServer.advertiseOnDisconnect(true);

    BLEService svc = buddyBleServer.createService(BUDDY_SERVICE_UUID);

    BLECharacteristic devInfo = svc.createCharacteristic(
        CHAR_DEVICE_INFO_UUID, BLEProperty::Read, BLEPermission::ReadOpen
    );
    String infoJson = String("{\"robot_id\":\"") + BUDDY_ROBOT_ID +
                      "\",\"hw_rev\":\"" + BUDDY_HW_REV +
                      "\",\"fw_ver\":\"" + BUDDY_FW_VER +
                      "\",\"ota_slot\":\"" + buddyRunningSlot +
                      "\",\"wifi_prov\":true}";
    devInfo.setValue(infoJson);

    charPairingChallenge = svc.createCharacteristic(
        CHAR_PAIRING_CHALLENGE_UUID, BLEProperty::Write | BLEProperty::Notify, BLEPermission::WriteOpen
    );
    charPairingChallenge.onWrite(handleBlePairingChallengeWrite);

    charSessionControl = svc.createCharacteristic(
        CHAR_SESSION_CONTROL_UUID, BLEProperty::Write, BLEPermission::WriteOpen
    );
    charSessionControl.onWrite(handleBleSessionControlWrite);

    charRobotStatus = svc.createCharacteristic(
        CHAR_ROBOT_STATUS_UUID, BLEProperty::Read | BLEProperty::Notify, BLEPermission::ReadOpen
    );
    updateBleStatusCharacteristic();

    BLECharacteristic cmdChar = svc.createCharacteristic(
        CHAR_COMMAND_UUID, BLEProperty::Write, BLEPermission::WriteOpen
    );
    cmdChar.onWrite([](BLECharacteristic &c, const BLEConnInfo &conn) {
        (void)conn;
        String val = c.getStringValue();
        JsonDocument doc;
        if (deserializeJson(doc, val) == DeserializationError::Ok) {
            const char *action = doc["action"] | "";
            const char *msgId = doc["message_id"] | "";
            if (isAllowlistedAction(action)) {
                if (!onBuddyAllowlistedCommand(action, doc["duration_ms"] | 0, doc["speed"] | 0.0f, strcmp(action, "stop") == 0)) {
                    notifyBleEvent("ble_command_error", "motion_inhibited_or_queue_full");
                    return;
                }
                if (msgId[0] != '\0') {
                    notifyBleEvent("ble_command_ack", msgId);
                }
            } else {
                notifyBleEvent("ble_command_rejected", action);
            }
        }
    });

    charEvent = svc.createCharacteristic(
        CHAR_EVENT_UUID, BLEProperty::Notify, BLEPermission::None
    );

    BLECharacteristic wifiProv = svc.createCharacteristic(
        CHAR_WIFI_PROVISION_UUID, BLEProperty::Write, BLEPermission::WriteOpen
    );
    wifiProv.onWrite(handleBleWifiProvisionWrite);

    buddyBleServer.start();
    BLEAdvertising adv = BLE.getAdvertising();
    adv.addServiceUUID(BUDDY_SERVICE_UUID);
    adv.setName("MAVI-ESP32S3-01");
    adv.setScanResponse(true);
    BLE.startAdvertising();
}

static void startMdnsIfConnected() {
    if (!mdnsStarted && WiFi.status() == WL_CONNECTED) {
        if (MDNS.begin(BUDDY_ROBOT_ID)) {
            MDNS.addService("buddy-robot", "tcp", buddyWsPort);
            MDNS.addServiceTxt("buddy-robot", "tcp", "robot_id", BUDDY_ROBOT_ID);
            MDNS.addServiceTxt("buddy-robot", "tcp", "hw", BUDDY_HW_REV);
            MDNS.addServiceTxt("buddy-robot", "tcp", "fw", BUDDY_FW_VER);
            MDNS.addServiceTxt("buddy-robot", "tcp", "tls", wssActive ? "1" : "0");
            mdnsStarted = true;
            Serial.printf("[BuddyBridge] mDNS ready: %s.local (_buddy-robot._tcp:%u tls=%d) IP=%s\n",
                          BUDDY_ROBOT_ID, buddyWsPort, wssActive ? 1 : 0, WiFi.localIP().toString().c_str());
        }
    }
}

static void stopBuddyBridgeServers() {
    if (buddyWs) {
        buddyWs->close();
        delete buddyWs;
        buddyWs = nullptr;
    }
#if BUDDY_ENABLE_WSS_TLS
    if (buddyWssServer) {
        httpd_ssl_stop(buddyWssServer);
        buddyWssServer = nullptr;
        for (int i = 0; i < 4; i++) buddyWssClients[i] = -1;
    }
#endif
    wssActive = false;
    wsStarted = false;
}

static void startBuddyBridgeServers() {
    if (WiFi.status() != WL_CONNECTED) return;
    if (!wsStarted) {
        bool startedTls = false;
#if BUDDY_ENABLE_WSS_TLS
        if (buddyUseTls) {
            startedTls = tryStartWssServer();
            if (!startedTls && !BUDDY_ALLOW_WS_FALLBACK_NO_CERT) {
                Serial.println("[BuddyTLS] Plaintext ws:// fallback disabled; waiting for TLS certs.");
                return;
            }
        }
#endif
        if (!startedTls) {
            wssActive = false;
            if (buddyWs) {
                buddyWs->close();
                delete buddyWs;
                buddyWs = nullptr;
            }
            buddyWs = new WebSocketsServer(buddyWsPort);
            buddyWs->begin();
            buddyWs->onEvent(handleWsEvent);
            wsStarted = true;
            Serial.printf("[BuddyBridge] WebSocket server listening on ws://%s:%u\n",
                          WiFi.localIP().toString().c_str(), buddyWsPort);
        }
    }
    startMdnsIfConnected();
}

// ============================================================================
//  CONNECTIVITY TASK (CORE 0): NON-BLOCKING WI-FI SM + WS + MIC TX + BLE
// ============================================================================
enum WifiSmState : uint8_t {
    WIFI_SM_IDLE = 0,
    WIFI_SM_CONNECTING,
    WIFI_SM_SCAN_WAIT,
    WIFI_SM_CONNECTED,
    WIFI_SM_RECONNECT_WAIT
};

static void buddyConnectivityTask(void *arg) {
    (void)arg;
    WifiSmState wifiSm = WIFI_SM_IDLE;
    uint32_t wifiStateEnteredMs = millis();
    uint32_t lastReconnectAttemptMs = 0;
    uint32_t bootAtMs = millis();
    String targetSsid = "";
    String targetPsk  = "";

    // Load saved Wi-Fi credentials non-blockingly
    buddyPrefs.begin("buddy", true);
    targetSsid  = buddyPrefs.getString("ssid", FALLBACK_WIFI_SSID);
    targetPsk   = buddyPrefs.getString("psk", FALLBACK_WIFI_PASS);
    buddyWsPort = buddyPrefs.getUShort("ws_port", 8765);
    buddyUseTls = buddyPrefs.getBool("use_tls", false);
    buddyPrefs.end();

    if (targetSsid.length() == 0) {
        wifi_config_t nvsCfg;
        memset(&nvsCfg, 0, sizeof(nvsCfg));
        if (esp_wifi_get_config(WIFI_IF_STA, &nvsCfg) == ESP_OK &&
            strlen((const char *)nvsCfg.sta.ssid) > 0) {
            targetSsid = String((const char *)nvsCfg.sta.ssid);
            targetPsk = String((const char *)nvsCfg.sta.password);
        }
    }

    WiFi.mode(WIFI_STA);
    WiFi.setSleep(false);
    WiFi.setAutoReconnect(true);
    esp_wifi_set_ps(WIFI_PS_NONE);

    if (targetSsid.length() > 0) {
        Serial.printf("[BuddyWifi] Non-blocking connect to '%s'...\n", targetSsid.c_str());
        WiFi.begin(targetSsid.c_str(), targetPsk.c_str());
        wifiSm = WIFI_SM_CONNECTING;
        wifiStateEnteredMs = millis();
    } else {
        Serial.println("[BuddyWifi] No SSID configured; advertising BLE for provisioning.");
        setOledBanner("PAIR VIA BLE", 2500UL);
        wifiSm = WIFI_SM_RECONNECT_WAIT;
        wifiStateEnteredMs = millis();
    }

    setupBuddyBridgeBle();

    uint8_t micTxBuf[BUDDY_AUDIO_FRAME_BYTES];

    for (;;) {
        const uint32_t now = millis();

        // 1) Process queued Wi-Fi provisioning / reconnect / OTA events (zero blocking in callbacks)
        WifiProvisionMsg msg;
        while (wifiProvQueue && xQueueReceive(wifiProvQueue, &msg, 0) == pdTRUE) {
            if (msg.type == WIFI_EVT_PROVISION) {
                const bool serverConfigChanged = (buddyWsPort != msg.wsPort || buddyUseTls != msg.useTls);
                targetSsid = msg.ssidOrUrl;
                targetPsk  = msg.pskOrSha;
                buddyWsPort = msg.wsPort;
                buddyUseTls = msg.useTls;

                buddyPrefs.begin("buddy", false);
                buddyPrefs.putString("ssid", targetSsid);
                buddyPrefs.putString("psk", targetPsk);
                buddyPrefs.putUShort("ws_port", buddyWsPort);
                buddyPrefs.putBool("use_tls", buddyUseTls);
                buddyPrefs.end();

                if (serverConfigChanged) {
                    stopBuddyBridgeServers();
                }
                setOledBanner("CONNECTING WIFI...", 3000UL);
                WiFi.disconnect(false);
                WiFi.begin(targetSsid.c_str(), targetPsk.c_str());
                wifiSm = WIFI_SM_CONNECTING;
                wifiStateEnteredMs = now;
                mdnsStarted = false;
            } else if (msg.type == WIFI_EVT_RECONNECT) {
                WiFi.reconnect();
                wifiSm = WIFI_SM_CONNECTING;
                wifiStateEnteredMs = now;
            } else if (msg.type == WIFI_EVT_OTA_URL) {
                executeBuddyOtaFromUrl(msg.ssidOrUrl, msg.pskOrSha);
            }
        }

        // 2) Non-blocking Wi-Fi State Machine
        wl_status_t wSt = WiFi.status();
        switch (wifiSm) {
            case WIFI_SM_CONNECTING:
                if (wSt == WL_CONNECTED) {
                    wifiSm = WIFI_SM_CONNECTED;
                    wifiStateEnteredMs = now;
                    Serial.printf("[BuddyWifi] Connected! IP=%s Port=%u TLS=%d\n",
                                  WiFi.localIP().toString().c_str(), buddyWsPort, buddyUseTls ? 1 : 0);
                    setOledBanner("WIFI READY!", 1800UL);
                    updateBleStatusCharacteristic();
                    notifyBleEvent("wifi_connected", WiFi.localIP().toString().c_str());
                    startBuddyBridgeServers();
                } else if (now - wifiStateEnteredMs >= 15000UL) {
                    if (targetSsid.length() > 0) {
                        Serial.println("[BuddyWifi] Connect timeout -> starting async SSID case-match scan...");
                        WiFi.disconnect(false);
                        WiFi.scanNetworks(true /* async */);
                        wifiSm = WIFI_SM_SCAN_WAIT;
                        wifiStateEnteredMs = now;
                    } else {
                        wifiSm = WIFI_SM_RECONNECT_WAIT;
                        wifiStateEnteredMs = now;
                    }
                }
                break;

            case WIFI_SM_SCAN_WAIT: {
                int scanRes = WiFi.scanComplete();
                if (scanRes >= 0) {
                    bool retried = false;
                    for (int i = 0; i < scanRes; i++) {
                        if (WiFi.SSID(i).equalsIgnoreCase(targetSsid) && WiFi.SSID(i) != targetSsid) {
                            Serial.printf("[BuddyWifi] Matched SSID '%s' -> connecting...\n", WiFi.SSID(i).c_str());
                            WiFi.begin(WiFi.SSID(i).c_str(), targetPsk.c_str());
                            retried = true;
                            break;
                        }
                    }
                    WiFi.scanDelete();
                    wifiSm = retried ? WIFI_SM_CONNECTING : WIFI_SM_RECONNECT_WAIT;
                    wifiStateEnteredMs = now;
                    if (!retried) notifyBleEvent("wifi_failed", "ssid_not_found");
                } else if (scanRes == WIFI_SCAN_FAILED || (now - wifiStateEnteredMs > 8000UL)) {
                    WiFi.scanDelete();
                    wifiSm = WIFI_SM_RECONNECT_WAIT;
                    wifiStateEnteredMs = now;
                }
                break;
            }

            case WIFI_SM_CONNECTED:
                if (wSt != WL_CONNECTED) {
                    Serial.println("[BuddyWifi] Wi-Fi lost -> entering reconnect wait");
                    wifiSm = WIFI_SM_RECONNECT_WAIT;
                    wifiStateEnteredMs = now;
                    updateBleStatusCharacteristic();
                } else {
                    startMdnsIfConnected();
                }
                break;

            case WIFI_SM_RECONNECT_WAIT:
                if (wSt == WL_CONNECTED) {
                    wifiSm = WIFI_SM_CONNECTED;
                    wifiStateEnteredMs = now;
                    startBuddyBridgeServers();
                    updateBleStatusCharacteristic();
                } else if (targetSsid.length() > 0 && (now - lastReconnectAttemptMs >= 12000UL)) {
                    lastReconnectAttemptMs = now;
                    Serial.println("[BuddyWifi] Periodic non-blocking reconnect...");
                    WiFi.reconnect();
                    wifiSm = WIFI_SM_CONNECTING;
                    wifiStateEnteredMs = now;
                }
                break;

            default:
                break;
        }

        // 3) Pump WebSocket server loop (ws://)
        if (!wssActive && wsStarted && buddyWs) {
            buddyWs->loop();
        }

        // 4) Drain PSRAM Mic Ring -> send 16-byte "BD" BinaryAudioFrames safely on Core 0
        while (micUplinkRing.available() >= BUDDY_AUDIO_FRAME_BYTES) {
            size_t got = micUplinkRing.pop(micTxBuf, BUDDY_AUDIO_FRAME_BYTES);
            if (got > 0) {
                sendBuddyMicPcm16(micTxBuf, got, false);
            }
        }

        // 5) Speaker timeout & Heartbeat loss fail-safe watchdog
        const uint32_t postLoopNow = millis();
        if (speakerStreamActive && postLoopNow >= lastSpeakerAudioMs &&
            (postLoopNow - lastSpeakerAudioMs > 700UL) && spkJitterRing.available() == 0) {
            speakerStreamActive = false;
        }
        if (phoneSessionActive && postLoopNow >= lastPhoneHeartbeatMs &&
            (postLoopNow - lastPhoneHeartbeatMs > 25000UL)) {
            stopCarMotors(false);
            phoneSessionActive = false;
            robotMicStreaming = false;
            speakerStreamActive = false;
            spkJitterRing.clear();
            micUplinkRing.clear();
            updateBleStatusCharacteristic();
            resumeBleAdvertisingAfterWs();
            onBuddyFallbackToEsp32Offline();
        }

        // 6) Confirm dual-slot OTA health after 6 seconds of stable operation
        if (buddyOtaPendingVerify && (postLoopNow - bootAtMs >= 6000UL)) {
            confirmBuddyOtaBootIfHealthy();
        }

        // Yield cleanly: wake immediately on mic uplink notification or at most 4 ms for WS polling
        ulTaskNotifyTake(pdTRUE, pdMS_TO_TICKS(4));
    }
}

// ============================================================================
//  MOTION & EXPRESSION TASK (CORE 1, ~55-60 HZ): MOTORS + ULTRASONIC + OLED
// ============================================================================
static void buddyMotionOledTask(void *arg) {
    (void)arg;
    TickType_t lastWake = xTaskGetTickCount();
    const TickType_t periodTicks = pdMS_TO_TICKS(18); // ~55.5 Hz deterministic cadence
    uint32_t prevMs = millis();

    for (;;) {
        const uint32_t now = millis();
        float dt = (float)(now - prevMs) / 1000.0f;
        if (dt <= 0.0f || dt > 0.1f) dt = 0.018f;
        prevMs = now;

        // 1) Immediate hardware BOOT E-STOP check (woken from ISR in microseconds)
        if (bootEstopIsrFlag) {
            bootEstopIsrFlag = false;
            static uint32_t lastBtnHandledMs = 0;
            // Debounce idle actions only. A second press during motion must still stop.
            const bool moving = carState != CAR_IDLE || motorEngagePending ||
                                currentLeftPwm != 0 || currentRightPwm != 0 ||
                                (motorCmdQueue && uxQueueMessagesWaiting(motorCmdQueue) > 0);
            if (moving || now - lastBtnHandledMs > 250UL) {
                lastBtnHandledMs = now;
                if (moving) {
                    stopCarMotors(true);
                    triggerOledEmotion('u', 1500UL);
                    setOledBanner("BTN E-STOP!", 1600UL);
                    queueChime(CHIME_OBSTACLE_ESTOP);
                    updateBleStatusCharacteristic();
                    notifyBleEvent("safety_stop", "boot_button");
                    Serial.println("[BuddyCar] BOOT E-STOP -> Motors STOPPED instantly");
                } else if (safetyStopLatched) {
                    // A separate press while stopped re-arms without resuming motion.
                    if (!buddyCritBattLatched && !buddyOtaInProgress) {
                        stopCarMotors(false);
                        safetyStopLatched = false;
                        setOledBanner("ESTOP CLEARED", 1200UL);
                        updateBleStatusCharacteristic();
                    }
                } else if (phoneSessionActive) {
                    if (!robotMicStreaming) {
                        micStreamIdHash = 0x42444D49;
                        micFrameSeq = 0;
                        micStreamStartMs = now;
                        robotMicStreaming = true;
                        queueChime(CHIME_WAKE_LISTEN);
                        if (audioTaskHandle) xTaskNotifyGive(audioTaskHandle);
                        Serial.println("[BuddyBridge] BOOT btn -> Robot mic streaming STARTED");
                    } else {
                        robotMicStreaming = false;
                        Serial.println("[BuddyBridge] BOOT btn -> Robot mic streaming STOPPED");
                    }
                }
            }
        }

        // 2) Drain queued motor commands cleanly
        MotorCommandMsg cmd;
        while (motorCmdQueue && xQueueReceive(motorCmdQueue, &cmd, 0) == pdTRUE) {
            executeMotorCommandNow(cmd.action, cmd.durationMs, cmd.speed, cmd.isSafetyStop);
        }

        // 3) Motor ramp, anticipatory gaze release, non-blocking ultrasonic, battery ADC
        updateCarMotion(now);
        updateBatterySensing(now);

        // 4) 55-60 FPS Cozmo-style OLED renderer (HW I2C 100 kHz + dirty-page diff)
#if BUDDY_ENABLE_OLED
        renderBuddyOled55Fps(now, dt);
#endif

        vTaskDelayUntil(&lastWake, periodTicks);
    }
}

// ============================================================================
//  CALLBACKS & SERIAL CLI
// ============================================================================
bool onBuddyAllowlistedCommand(const char *action, int durationMs, float speed, bool isSafetyStop) {
    if (isSafetyStop || strcmp(action, "stop") == 0) {
        stopCarMotors(true);
        isSafetyStop = true;
    } else if (safetyStopLatched || buddyCritBattLatched || buddyOtaInProgress || !motorPwmReady ||
               bootEstopIsrFlag || digitalRead(BUDDY_BOOT_BTN_PIN) == LOW) {
        return false;
    }
    MotorCommandMsg msg = {};
    strncpy(msg.action, action ? action : "stop", sizeof(msg.action) - 1);
    msg.durationMs = durationMs;
    msg.speed = speed;
    msg.isSafetyStop = isSafetyStop;
    if (motorCmdQueue) {
        if (msg.isSafetyStop) xQueueSendToFront(motorCmdQueue, &msg, 0);
        else if (xQueueSend(motorCmdQueue, &msg, 0) != pdTRUE) return false;
        if (motionOledTaskHandle) xTaskNotifyGive(motionOledTaskHandle);
    }
    return isSafetyStop || motorCmdQueue != nullptr;
}

void onBuddyFallbackToEsp32Offline() {
    stopCarMotors(false);
    setOledBanner("PHONE DISCONNECTED", 2000UL);
    Serial.println("[BuddyBridge] Phone disconnected -> motors stopped, standby/offline mode");
}

void onBuddySpeakerPcm16(const uint8_t *pcm, size_t len, bool isLastFrame) {
#if BUDDY_ENABLE_I2S_AUDIO
    if (!pcm) return;
    const size_t alignedLen = len & ~((size_t)1U);
    if (alignedLen >= 2) {
        spkJitterRing.push(pcm, alignedLen, true);
    }
    if (isLastFrame) {
        spkStreamIdHash = 0;
        spkFlushTail = true;
    }
    if (audioTaskHandle) xTaskNotifyGive(audioTaskHandle);
#else
    (void)pcm; (void)len; (void)isLastFrame;
#endif
}

void onBuddyAudioStart(const char *streamId, const char *direction, int sampleRateHz, int channels) {
    Serial.printf("[BuddyBridge] audio.start stream=%s dir=%s rate=%d ch=%d\n",
                  streamId, direction, sampleRateHz, channels);
}

void onBuddyAudioEnd(const char *streamId, const char *reason) {
    Serial.printf("[BuddyBridge] audio.end stream=%s reason=%s\n", streamId, reason);
}

void onBuddyWifiProvisioned(const char *ssid, const char *psk, int wsPort, bool useTls) {
    Serial.printf("[BuddyBridge] Enqueuing Wi-Fi provision SSID=%s port=%d tls=%d\n",
                  ssid, wsPort, useTls ? 1 : 0);
    WifiProvisionMsg msg = {};
    msg.type = WIFI_EVT_PROVISION;
    strncpy(msg.ssidOrUrl, ssid ? ssid : "", sizeof(msg.ssidOrUrl) - 1);
    strncpy(msg.pskOrSha, psk ? psk : "", sizeof(msg.pskOrSha) - 1);
    msg.wsPort = (uint16_t)wsPort;
    msg.useTls = useTls;
    if (wifiProvQueue) {
        xQueueSend(wifiProvQueue, &msg, 0);
        if (connTaskHandle) xTaskNotifyGive(connTaskHandle);
    }
}

static void printPinMapToSerial() {
    Serial.println("--- ESP32-S3-N16R8 CAR PIN CONFIGURATION ---");
    Serial.println("  INMP441 Mic   (I2S0) : SCK=GPIO4,  WS=GPIO5,   SD=GPIO6");
    Serial.println("  MAX98357A Amp (I2S1) : BCLK=GPIO7, LRC=GPIO10, DIN=GPIO11");
    Serial.println("  1.3\" OLED   (I2C0 HW): SDA=GPIO8,  SCL=GPIO9   (100 kHz, 0x3C)");
    Serial.println("  L298N Left  (1kHzPWM): ENA=GPIO1,  IN1=GPIO2,  IN2=GPIO3");
    Serial.println("  L298N Right (1kHzPWM): ENB=GPIO12, IN3=GPIO13, IN4=GPIO21");
    Serial.println("  HC-SR04 Opt.   (ISR) : TRIG=GPIO18, ECHO=GPIO38 (via 1k/2k divider)");
    Serial.println("  Battery ADC   (Opt.) : VBAT=GPIO14 (divider -> 3.3V max)");
    Serial.println("  BOOT E-STOP    (ISR) : GPIO0");
    Serial.println("--------------------------------------------");
}

static void handleSerialCli() {
    if (!Serial.available()) return;
    String cmd = Serial.readStringUntil('\n');
    cmd.trim();

    if (cmd == "status") {
        Serial.printf("[BuddyVoice] known=%d listening=%d mic=%d\n", voiceStateKnown, listeningNow(millis()), robotMicStreaming);
        Serial.printf("[BuddyCar] pwm_ready=%d stop_latched=%d boot_held=%d critical_battery=%d\n",
                      motorPwmReady, safetyStopLatched, digitalRead(BUDDY_BOOT_BTN_PIN) == LOW, buddyCritBattLatched);
        Serial.printf("[Buddy] ID=%s HW=%s FW=%s Slot=%s(pending=%d) WiFi=%s IP=%s Port=%u TLS=%d Session=%d Mic=%d Spk=%d Vol=%u%% Batt=%d%%(%dmV) Car=%d(L=%d,R=%d) Heap=%u PSRAM=%u/%u\n",
                      BUDDY_ROBOT_ID, BUDDY_HW_REV, BUDDY_FW_VER, buddyRunningSlot, buddyOtaPendingVerify ? 1 : 0,
                      WiFi.status() == WL_CONNECTED ? "connected" : "disconnected",
                      WiFi.localIP().toString().c_str(), buddyWsPort, wssActive ? 1 : 0,
                      phoneSessionActive ? 1 : 0, robotMicStreaming ? 1 : 0, speakerStreamActive ? 1 : 0,
                      (unsigned)buddySpeakerVolume, getBuddyBatteryPercent(), buddyBatteryMv,
                      (int)carState, currentLeftPwm, currentRightPwm,
                      ESP.getFreeHeap(), ESP.getFreePsram(), ESP.getPsramSize());
#if BUDDY_ENABLE_I2S_AUDIO
        Serial.printf("[BuddyAudio] I2S1 ready=%d nonzero_frames=%u last_peak=%u write_errors=%u last_error=%s\n",
                      buddyTxChan != nullptr, (unsigned)speakerTxFrames, (unsigned)speakerLastPeak,
                      (unsigned)speakerTxErrors, esp_err_to_name(speakerLastError));
#endif
    } else if (cmd == "pins") {
        printPinMapToSerial();
    } else if (cmd == "i2c") {
#if BUDDY_ENABLE_OLED
        int found = 0;
        Serial.println("[BuddyOLED] Scanning HW-I2C (100 kHz)...");
        for (uint8_t addr = 1; addr < 127; addr++) {
            if (hwI2cProbeAddr(addr)) {
                Serial.printf("  -> Found I2C device at 0x%02X\n", addr);
                found++;
            }
        }
        Serial.printf("[BuddyOLED] Scan done: %d device(s), ready=%d addr=0x%02X\n",
                      found, oledReady ? 1 : 0, oledAddr);
#endif
    } else if (cmd == "oled") {
#if BUDDY_ENABLE_OLED
        setupBuddyOled();
        triggerOledEmotion('h', 2500UL);
        setOledBanner("OLED 55FPS OK!", 2500UL);
#endif
    } else if (cmd == "forward" || cmd == "f") {
        onBuddyAllowlistedCommand("forward", 1000, 0.6f, false);
    } else if (cmd == "backward" || cmd == "b") {
        onBuddyAllowlistedCommand("backward", 900, 0.55f, false);
    } else if (cmd == "left" || cmd == "l") {
        onBuddyAllowlistedCommand("turn_left", 600, 0.65f, false);
    } else if (cmd == "right" || cmd == "r") {
        onBuddyAllowlistedCommand("turn_right", 600, 0.65f, false);
    } else if (cmd == "stop" || cmd == "s") {
        onBuddyAllowlistedCommand("stop", 0, 0.0f, true);
    } else if (cmd == "beep") {
        Serial.println("[BuddyAudio] Queuing local synth chime...");
        queueChime(CHIME_BOOT);
    } else if (cmd.startsWith("vol ")) {
        int v = constrain(cmd.substring(4).toInt(), 0, 100);
        buddySpeakerVolume = (uint8_t)v;
        Serial.printf("[BuddyAudio] Speaker volume set to %d%% (quadratic gain=%.3f)\n",
                      v, (v / 100.0f) * (v / 100.0f));
    } else if (cmd == "reconnect") {
        WifiProvisionMsg m = {};
        m.type = WIFI_EVT_RECONNECT;
        if (wifiProvQueue) xQueueSend(wifiProvQueue, &m, 0);
    } else if (cmd.startsWith("wifi ")) {
        int sep = cmd.lastIndexOf(' ');
        if (sep > 5) {
            String s = cmd.substring(5, sep);
            String p = cmd.substring(sep + 1);
            s.trim(); p.trim();
            onBuddyWifiProvisioned(s.c_str(), p.c_str(), buddyWsPort, buddyUseTls);
        }
    } else if (cmd.startsWith("ota ")) {
        String url = cmd.substring(4);
        url.trim();
        WifiProvisionMsg m = {};
        m.type = WIFI_EVT_OTA_URL;
        strncpy(m.ssidOrUrl, url.c_str(), sizeof(m.ssidOrUrl) - 1);
        if (wifiProvQueue) xQueueSend(wifiProvQueue, &m, 0);
    } else if (cmd == "ota_rollback") {
        Serial.println("[BuddyOTA] Manual rollback requested...");
        esp_ota_mark_app_invalid_rollback_and_reboot();
    }
}

void setup() {
    // 1) Initialize motor pins FIRST so wheels never twitch on ESP32-S3 reset
#if BUDDY_ENABLE_L298N
    setupBuddyMotors();
#endif
    pinMode(BUDDY_BOOT_BTN_PIN, INPUT_PULLUP);
    attachInterrupt(digitalPinToInterrupt(BUDDY_BOOT_BTN_PIN), onBootBtnIsr, FALLING);

    Serial.begin(115200);
    delay(250);

    Serial.println("=======================================================");
    Serial.println("  MAVI AI - ESP32-S3-N16R8 Dual-Core Firmware  ");
    Serial.println("=======================================================");
    printPinMapToSerial();

    if (!psramFound() || ESP.getPsramSize() < 4 * 1024 * 1024) {
        Serial.printf("[BuddyBoot] WARNING: Expected 8 MB Octal PSRAM (found %u bytes)\n",
                      (unsigned)ESP.getPsramSize());
    } else {
        Serial.printf("[BuddyBoot] OPI PSRAM verified: %u KB free / %u KB total\n",
                      (unsigned)(ESP.getFreePsram() / 1024), (unsigned)(ESP.getPsramSize() / 1024));
    }

    initBuddyOtaState();
    buddyDupGuard.init();
    spkJitterRing.init(BUDDY_SPK_RING_BYTES);
    micUplinkRing.init(BUDDY_MIC_RING_BYTES);

    motorCmdQueue = xQueueCreate(16, sizeof(MotorCommandMsg));
    wifiProvQueue = xQueueCreate(4, sizeof(WifiProvisionMsg));
    chimeQueue    = xQueueCreate(8, sizeof(BuddyChimeId));

#if BUDDY_ENABLE_OLED
    setupBuddyOled();
#endif
#if BUDDY_ENABLE_I2S_AUDIO
    setupBuddyStandaloneI2s();
#endif

    // Spawn pinned FreeRTOS tasks:
    // - Core 1 High Prio (5): Full-duplex I2S Audio + Synth + Echo Gate
    // - Core 0 Prio (3): Wi-Fi SM + mDNS + WS/WSS + BLE GATT
    // - Core 1 Prio (2): 55-60 Hz Motor Ramp + Ultrasonic ISR + Cozmo OLED
#if BUDDY_ENABLE_I2S_AUDIO
    xTaskCreatePinnedToCore(buddyAudioTask, "buddy_audio", 8192, nullptr, 5, &audioTaskHandle, 1);
#endif
    xTaskCreatePinnedToCore(buddyMotionOledTask, "buddy_motion_oled", 6144, nullptr, 2, &motionOledTaskHandle, 1);
    xTaskCreatePinnedToCore(buddyConnectivityTask, "buddy_conn", 10240, nullptr, 3, &connTaskHandle, 0);

    queueChime(CHIME_BOOT);
    Serial.println("[BuddyBoot] Dual-Core FreeRTOS tasks launched cleanly.");
}

void loop() {
    // All real-time subsystems run on pinned FreeRTOS tasks; loop() handles USB Serial CLI only
    handleSerialCli();
    vTaskDelay(pdMS_TO_TICKS(50));
}
