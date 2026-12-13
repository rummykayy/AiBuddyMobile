/*
 * Buddy Mobile AI — ESP32-S3 Car & Companion Sketch
 * (BLE GATT + Wi-Fi Provisioning + mDNS + WebSocket 16 kHz Audio + 1.3" SH1106/SSD1306 OLED + L298N Motor Driver)
 *
 * Complete ESP32-S3 Pin Configuration (conflict-free with USB-JTAG, Octal PSRAM, Strapping, I2S0 & I2S1):
 *   1. INMP441 Digital Mic     (I2S0 RX) : SCK = GPIO4,  WS  = GPIO5,  SD  = GPIO6  (VDD=3V3, GND=GND, L/R=GND)
 *   2. MAX98357A Amp -> Spk    (I2S1 TX) : BCLK= GPIO7,  LRC = GPIO10, DIN = GPIO11 (VIN=5V,  GND=GND)
 *   3. 1.3" OLED Display       (I2C0)    : SDA = GPIO8,  SCL = GPIO9                (VCC=3V3, GND=GND, Addr=0x3C, SH1106 128x64)
 *   4. L298N Motor Driver      (LEDC+IO) : ENA = GPIO12, IN1 = GPIO13, IN2 = GPIO14 (Left Motors  -> OUT1/OUT2, remove ENA jumper!)
 *                                          ENB = GPIO15, IN3 = GPIO16, IN4 = GPIO17 (Right Motors -> OUT3/OUT4, remove ENB jumper!)
 *   5. Optional HC-SR04 Front  (Safety)  : TRIG= GPIO18, ECHO= GPIO21               (ECHO via 1k/2k 5V->3.3V voltage divider)
 *   6. Optional SG90 Servos    (LEDC)    : Pan = GPIO1,  Tilt= GPIO2
 *   7. Onboard BOOT Button               : BTN = GPIO0
 *
 * Reserved / Do Not Use on ESP32-S3 N16R8 / Mini:
 *   - GPIO19, GPIO20         : Native USB D- / D+ (Serial & Flashing)
 *   - GPIO26 .. GPIO37       : SPI Flash & Octal PSRAM (N16R8 crashes if touched!)
 *   - GPIO3, GPIO45, GPIO46  : Boot / Strapping pins
 *   - GPIO43, GPIO44         : UART0 TX / RX
 *
 * Required Arduino Core & Libraries:
 *   - Espressif ESP32 Arduino Core 4.0.x (WiFi, BLE, Wire, ESPmDNS, Preferences, psa/crypto, driver/i2s_std.h)
 *   - ArduinoJson 7.x (Benoit Blanchon)
 *   - WebSocketsServer (Links2004/arduinoWebSockets)
 *   - Zero extra display library required (built-in fast 400 kHz I2C SH1106 / SSD1306 128x64 driver included!)
 */

#include <WiFi.h>
#include <Wire.h>
#include <esp_wifi.h>
#include <ESPmDNS.h>
#include <Preferences.h>
#include <BLE.h>
#include <ArduinoJson.h>      // ArduinoJson 7.x
#include <WebSocketsServer.h> // Links2004/arduinoWebSockets
#include <psa/crypto.h>

// ============================================================================
//  FEATURE TOGGLES
// ============================================================================
#define BUDDY_ENABLE_I2S_AUDIO  1   // INMP441 Mic (I2S0) + MAX98357A Amplifier->Speaker (I2S1)
#define BUDDY_ENABLE_OLED       1   // 1.3" SH1106 (or 0.96" SSD1306) 128x64 I2C OLED Eyes & Status
#define BUDDY_ENABLE_L298N      1   // L298N Dual H-Bridge DC Car Motor Driver (4WD / 2WD)
#define BUDDY_ENABLE_ULTRASONIC 0   // Set to 1 if front HC-SR04 obstacle sensor is wired on GPIO18/21
#define BUDDY_ENABLE_SERVOS     1   // Optional SG90 Pan/Tilt head servos on GPIO1/GPIO2

// ============================================================================
//  COMPLETE ESP32-S3 PIN CONFIGURATION
// ============================================================================

// 1) INMP441 Microphone (I2S_NUM_0 RX)
#if BUDDY_ENABLE_I2S_AUDIO
#include <driver/i2s_std.h>
#define BUDDY_MIC_I2S_PORT     I2S_NUM_0
#define BUDDY_MIC_SCK_PIN      ((gpio_num_t)4)   // INMP441 SCK
#define BUDDY_MIC_WS_PIN       ((gpio_num_t)5)   // INMP441 WS
#define BUDDY_MIC_SD_PIN       ((gpio_num_t)6)   // INMP441 SD

// 2) MAX98357A Amplifier -> Speaker (I2S_NUM_1 TX)
#define BUDDY_SPK_I2S_PORT     I2S_NUM_1
#define BUDDY_SPK_BCLK_PIN     ((gpio_num_t)7)   // MAX98357A BCLK
#define BUDDY_SPK_LRC_PIN      ((gpio_num_t)10)  // MAX98357A LRC
#define BUDDY_SPK_DIN_PIN      ((gpio_num_t)11)  // MAX98357A DIN
#endif

// 3) 1.3" OLED Display 128x64 I2C (SH1106 default for 1.3" modules; set SH1106=0 for 0.96" SSD1306)
#if BUDDY_ENABLE_OLED
#define BUDDY_OLED_SDA_PIN     8                 // OLED SDA (ESP32-S3 default I2C SDA)
#define BUDDY_OLED_SCL_PIN     9                 // OLED SCL (ESP32-S3 default I2C SCL)
#define BUDDY_OLED_I2C_ADDR    0x3C              // Standard 0x3C (some modules use 0x3D)
#define BUDDY_OLED_IS_SH1106   1                 // 1 = 1.3" SH1106 (2-col offset), 0 = 0.96" SSD1306
#endif

// 4) L298N Dual H-Bridge Car Motor Driver (REMOVE the ENA & ENB jumper caps for PWM speed control!)
#if BUDDY_ENABLE_L298N
#define BUDDY_MOTOR_ENA_PIN    12                // Left motors PWM speed  (L298N ENA)
#define BUDDY_MOTOR_IN1_PIN    13                // Left motors direction A (L298N IN1 -> OUT1)
#define BUDDY_MOTOR_IN2_PIN    14                // Left motors direction B (L298N IN2 -> OUT2)

#define BUDDY_MOTOR_ENB_PIN    15                // Right motors PWM speed (L298N ENB)
#define BUDDY_MOTOR_IN3_PIN    16                // Right motors direction A (L298N IN3 -> OUT3)
#define BUDDY_MOTOR_IN4_PIN    17                // Right motors direction B (L298N IN4 -> OUT4)

#define BUDDY_MOTOR_PWM_HZ     20000             // 20 kHz silent ultrasonic PWM (no motor whine in mic!)
#define BUDDY_MOTOR_PWM_BITS   8                 // 0..255 duty resolution
#define BUDDY_MOTOR_FLIP_LEFT  false             // Set true if left wheels spin backward on "forward"
#define BUDDY_MOTOR_FLIP_RIGHT false             // Set true if right wheels spin backward on "forward"

#define BUDDY_SPEED_DEFAULT    190               // Default cruise PWM (0..255) when speed==0.5
#define BUDDY_SPEED_TURN       215               // Skid-steer turn PWM (4WD chassis needs higher torque to pivot)
#define BUDDY_SPEED_MIN_MOVE   125               // Minimum PWM to overcome L298N ~2V drop & gearbox friction
#define BUDDY_DEFAULT_MOVE_MS  800               // Default timed move duration if duration_ms == 0
#define BUDDY_DEFAULT_TURN_MS  550               // Default timed turn duration if duration_ms == 0
#define BUDDY_MAX_MOVE_MS      6000              // Hard safety cap per single movement command
#endif

// 5) Optional Front HC-SR04 Ultrasonic Obstacle Stop (ECHO must use 1k/2k divider to 3.3V!)
#if BUDDY_ENABLE_ULTRASONIC
#define BUDDY_ULTRA_TRIG_PIN   18
#define BUDDY_ULTRA_ECHO_PIN   21
#define BUDDY_ULTRA_STOP_CM    22                // Auto-stop forward motion if obstacle < 22 cm
#endif

// 6) Optional Head Pan/Tilt Servos (SG90 50 Hz)
#if BUDDY_ENABLE_SERVOS
#define BUDDY_SERVO_PAN_PIN    1
#define BUDDY_SERVO_TILT_PIN   2
#endif

// 7) Onboard Boot Button
#define BUDDY_BOOT_BTN_PIN     0

// ============================================================================
//  BLE & WEBSOCKET PROTOCOL CONSTANTS
// ============================================================================
// Central Buddy BLE UUIDs (must match Android BuddyBleUuids.kt)
static const BLEUUID BUDDY_SERVICE_UUID         ("b0dd1000-7a3e-4c19-9b4a-1e8f2c000000");
static const BLEUUID CHAR_DEVICE_INFO_UUID      ("b0dd1001-7a3e-4c19-9b4a-1e8f2c000000");
static const BLEUUID CHAR_PAIRING_CHALLENGE_UUID("b0dd1002-7a3e-4c19-9b4a-1e8f2c000000");
static const BLEUUID CHAR_SESSION_CONTROL_UUID  ("b0dd1003-7a3e-4c19-9b4a-1e8f2c000000");
static const BLEUUID CHAR_ROBOT_STATUS_UUID     ("b0dd1004-7a3e-4c19-9b4a-1e8f2c000000");
static const BLEUUID CHAR_COMMAND_UUID          ("b0dd1005-7a3e-4c19-9b4a-1e8f2c000000");
static const BLEUUID CHAR_EVENT_UUID            ("b0dd1006-7a3e-4c19-9b4a-1e8f2c000000");
static const BLEUUID CHAR_WIFI_PROVISION_UUID   ("b0dd1007-7a3e-4c19-9b4a-1e8f2c000000");

static const char *BUDDY_ROBOT_ID      = "buddy-esp32s3-01";
static const char *BUDDY_FW_VER        = "0.2.0-car-s3";
// Must match the shared secret entered during BLE pairing in Android (default dev secret: "buddy-dev-secret")
static const char *BUDDY_SHARED_SECRET = "buddy-dev-secret";

// Optional fallback Wi-Fi if not provisioned via BLE and not already in ESP32 NVS
static const char *FALLBACK_WIFI_SSID  = "";
static const char *FALLBACK_WIFI_PASS  = "";

Preferences buddyPrefs;
WebSocketsServer buddyWs(8765);
uint16_t buddyWsPort = 8765;

bool phoneSessionActive = false;
uint8_t activePhoneClientNum = 0;
uint8_t micTargetClientNum = 0;
bool adminMicStreaming = false;
uint8_t adminMicClientNum = 0;
uint32_t adminMicStreamIdHash = 0;
String activeSessionId = "unknown";
bool robotMicStreaming = false;
uint32_t micFrameSeq = 0;
uint32_t micStreamIdHash = 0x42444D49; // "BDMI"
unsigned long micStreamStartMs = 0;
unsigned long lastPhoneHeartbeatMs = 0;
unsigned long lastSpeakerAudioMs = 0;
bool speakerStreamActive = false;
uint32_t speakerRxFrames = 0;
uint32_t speakerRxBytes = 0;
uint32_t outboundSeq = 1;
bool mdnsStarted = false;
bool wsStarted = false;
bool safetyStopLatched = false;

BLEServer buddyBleServer;
bool bleServerReady = false;
bool bleAuthenticated = false;
uint8_t bleSessionKey32[32] = {0};
BLECharacteristic charPairingChallenge;
BLECharacteristic charRobotStatus;
BLECharacteristic charEvent;

#if BUDDY_ENABLE_I2S_AUDIO
static i2s_chan_handle_t buddyRxChan = nullptr;
static i2s_chan_handle_t buddyTxChan = nullptr;
#endif

// ============================================================================
//  CAR MOTION & OLED EYE STATE
// ============================================================================
enum CarMotionState : uint8_t {
    CAR_IDLE = 0,
    CAR_FORWARD,
    CAR_BACKWARD,
    CAR_LEFT,
    CAR_RIGHT,
    CAR_DANCE_NOD,
    CAR_DANCE_SHAKE
};

static CarMotionState carState = CAR_IDLE;
static unsigned long carMotionStartMs = 0;
static unsigned long carMotionEndMs = 0;
static int currentLeftPwm = 0;
static int currentRightPwm = 0;
static int targetMovePwm = 190;
static int frontDistanceCm = 999;

// Eye expressions: 'n'=neutral, 'h'=happy, 'l'=listening, 't'=talking, 'u'=surprised/stop, 'z'=sleepy/offline
static char oledFlashEmotion = 0;
static unsigned long oledFlashUntilMs = 0;
static String oledBannerText = "";
static unsigned long oledBannerUntilMs = 0;
static int eyeLookX = 0;
static int eyeLookY = 0;

// Forward declarations
void onBuddyAllowlistedCommand(const char *action, int durationMs, float speed, bool isSafetyStop);
void onBuddyFallbackToEsp32Offline();
void onBuddySpeakerPcm16(const uint8_t *pcm, size_t len);
void onBuddyAudioStart(const char *streamId, const char *direction, int sampleRateHz, int channels);
void onBuddyAudioEnd(const char *streamId, const char *reason);
void onBuddyWifiProvisioned(const char *ssid, const char *psk, int wsPort, bool useTls);
static void stopCarMotors(bool latchSafety = false);
static void setOledBanner(const char *msg, unsigned long durationMs = 1800UL);
static void triggerOledEmotion(char emo, unsigned long durationMs = 1500UL);

// ============================================================================
//  1.3" SH1106 / SSD1306 128x64 I2C OLED DRIVER (BUILT-IN, NO EXTRA LIBS)
// ============================================================================
#if BUDDY_ENABLE_OLED
static bool oledReady = false;
static uint8_t oledFb[128 * 8]; // 1024-byte framebuffer (128x64 monochrome)

// Compact 5x7 ASCII font (0x20..0x7E)
static const uint8_t FONT5X7[][5] PROGMEM = {
    {0x00,0x00,0x00,0x00,0x00}, // ' '
    {0x00,0x00,0x5F,0x00,0x00}, // '!'
    {0x00,0x07,0x00,0x07,0x00}, // '"'
    {0x14,0x7F,0x14,0x7F,0x14}, // '#'
    {0x24,0x2A,0x7F,0x2A,0x12}, // '$'
    {0x23,0x13,0x08,0x64,0x62}, // '%'
    {0x36,0x49,0x55,0x22,0x50}, // '&'
    {0x00,0x05,0x03,0x00,0x00}, // '''
    {0x00,0x1C,0x22,0x41,0x00}, // '('
    {0x00,0x41,0x22,0x1C,0x00}, // ')'
    {0x14,0x08,0x3E,0x08,0x14}, // '*'
    {0x08,0x08,0x3E,0x08,0x08}, // '+'
    {0x00,0x50,0x30,0x00,0x00}, // ','
    {0x08,0x08,0x08,0x08,0x08}, // '-'
    {0x00,0x60,0x60,0x00,0x00}, // '.'
    {0x20,0x10,0x08,0x04,0x02}, // '/'
    {0x3E,0x51,0x49,0x45,0x3E}, // '0'
    {0x00,0x42,0x7F,0x40,0x00}, // '1'
    {0x42,0x61,0x51,0x49,0x46}, // '2'
    {0x21,0x41,0x45,0x4B,0x31}, // '3'
    {0x18,0x14,0x12,0x7F,0x10}, // '4'
    {0x27,0x45,0x45,0x45,0x39}, // '5'
    {0x3C,0x4A,0x49,0x49,0x30}, // '6'
    {0x01,0x71,0x09,0x05,0x03}, // '7'
    {0x36,0x49,0x49,0x49,0x36}, // '8'
    {0x06,0x49,0x49,0x29,0x1E}, // '9'
    {0x00,0x36,0x36,0x00,0x00}, // ':'
    {0x00,0x56,0x36,0x00,0x00}, // ';'
    {0x08,0x14,0x22,0x41,0x00}, // '<'
    {0x14,0x14,0x14,0x14,0x14}, // '='
    {0x00,0x41,0x22,0x14,0x08}, // '>'
    {0x02,0x01,0x51,0x09,0x06}, // '?'
    {0x32,0x49,0x79,0x41,0x3E}, // '@'
    {0x7E,0x11,0x11,0x11,0x7E}, // 'A'
    {0x7F,0x49,0x49,0x49,0x36}, // 'B'
    {0x3E,0x41,0x41,0x41,0x22}, // 'C'
    {0x7F,0x41,0x41,0x22,0x1C}, // 'D'
    {0x7F,0x49,0x49,0x49,0x41}, // 'E'
    {0x7F,0x09,0x09,0x09,0x01}, // 'F'
    {0x3E,0x41,0x49,0x49,0x7A}, // 'G'
    {0x7F,0x08,0x08,0x08,0x7F}, // 'H'
    {0x00,0x41,0x7F,0x41,0x00}, // 'I'
    {0x20,0x40,0x41,0x3F,0x01}, // 'J'
    {0x7F,0x08,0x14,0x22,0x41}, // 'K'
    {0x7F,0x40,0x40,0x40,0x40}, // 'L'
    {0x7F,0x02,0x0C,0x02,0x7F}, // 'M'
    {0x7F,0x04,0x08,0x10,0x7F}, // 'N'
    {0x3E,0x41,0x41,0x41,0x3E}, // 'O'
    {0x7F,0x09,0x09,0x09,0x06}, // 'P'
    {0x3E,0x41,0x51,0x21,0x5E}, // 'Q'
    {0x7F,0x09,0x19,0x29,0x46}, // 'R'
    {0x46,0x49,0x49,0x49,0x31}, // 'S'
    {0x01,0x01,0x7F,0x01,0x01}, // 'T'
    {0x3F,0x40,0x40,0x40,0x3F}, // 'U'
    {0x1F,0x20,0x40,0x20,0x1F}, // 'V'
    {0x3F,0x40,0x38,0x40,0x3F}, // 'W'
    {0x63,0x14,0x08,0x14,0x63}, // 'X'
    {0x07,0x08,0x70,0x08,0x07}, // 'Y'
    {0x61,0x51,0x49,0x45,0x43}, // 'Z'
    {0x00,0x7F,0x41,0x41,0x00}, // '['
    {0x02,0x04,0x08,0x10,0x20}, // '\'
    {0x00,0x41,0x41,0x7F,0x00}, // ']'
    {0x04,0x02,0x01,0x02,0x04}, // '^'
    {0x40,0x40,0x40,0x40,0x40}, // '_'
    {0x00,0x01,0x02,0x04,0x00}, // '`'
    {0x20,0x54,0x54,0x54,0x78}, // 'a'
    {0x7F,0x48,0x44,0x44,0x38}, // 'b'
    {0x38,0x44,0x44,0x44,0x20}, // 'c'
    {0x38,0x44,0x44,0x48,0x7F}, // 'd'
    {0x38,0x54,0x54,0x54,0x18}, // 'e'
    {0x08,0x7E,0x09,0x01,0x02}, // 'f'
    {0x0C,0x52,0x52,0x52,0x3E}, // 'g'
    {0x7F,0x08,0x04,0x04,0x78}, // 'h'
    {0x00,0x44,0x7D,0x40,0x00}, // 'i'
    {0x20,0x40,0x44,0x3D,0x00}, // 'j'
    {0x7F,0x10,0x28,0x44,0x00}, // 'k'
    {0x00,0x41,0x7F,0x40,0x00}, // 'l'
    {0x7C,0x04,0x18,0x04,0x78}, // 'm'
    {0x7C,0x08,0x04,0x04,0x78}, // 'n'
    {0x38,0x44,0x44,0x44,0x38}, // 'o'
    {0x7C,0x14,0x14,0x14,0x08}, // 'p'
    {0x08,0x14,0x14,0x18,0x7C}, // 'q'
    {0x7C,0x08,0x04,0x04,0x08}, // 'r'
    {0x48,0x54,0x54,0x54,0x20}, // 's'
    {0x04,0x3F,0x44,0x40,0x20}, // 't'
    {0x3C,0x40,0x40,0x20,0x7C}, // 'u'
    {0x1C,0x20,0x40,0x20,0x1C}, // 'v'
    {0x3C,0x40,0x30,0x40,0x3C}, // 'w'
    {0x44,0x28,0x10,0x28,0x44}, // 'x'
    {0x0C,0x50,0x50,0x50,0x3C}, // 'y'
    {0x44,0x64,0x54,0x4C,0x44}, // 'z'
    {0x00,0x08,0x36,0x41,0x00}, // '{'
    {0x00,0x00,0x7F,0x00,0x00}, // '|'
    {0x00,0x41,0x36,0x08,0x00}, // '}'
    {0x10,0x08,0x08,0x10,0x08}  // '~'
};

static uint8_t oledAddr = BUDDY_OLED_I2C_ADDR;

static void oledCmd(uint8_t c) {
    Wire.beginTransmission(oledAddr);
    Wire.write(0x00);
    Wire.write(c);
    Wire.endTransmission();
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
    const uint8_t colOffset = BUDDY_OLED_IS_SH1106 ? 2 : 0;
    for (uint8_t page = 0; page < 8; page++) {
        oledCmd((uint8_t)(0xB0 | page));
        oledCmd((uint8_t)(0x00 | (colOffset & 0x0F)));
        oledCmd((uint8_t)(0x10 | ((colOffset >> 4) & 0x0F)));

        const uint8_t *row = &oledFb[page * 128];
        // Transfer 128 bytes per page in 4 x 32-byte I2C bursts (fits ESP32 Wire buffer cleanly)
        for (uint8_t chunk = 0; chunk < 128; chunk += 32) {
            Wire.beginTransmission(oledAddr);
            Wire.write(0x40);
            Wire.write(row + chunk, 32);
            Wire.endTransmission();
        }
    }
}

static void setupBuddyOled() {
    Wire.begin(BUDDY_OLED_SDA_PIN, BUDDY_OLED_SCL_PIN, 400000UL);
    delay(40);

    // Auto-probe 0x3C then 0x3D
    Wire.beginTransmission(BUDDY_OLED_I2C_ADDR);
    if (Wire.endTransmission() == 0) {
        oledAddr = BUDDY_OLED_I2C_ADDR;
        oledReady = true;
    } else {
        Wire.beginTransmission(0x3D);
        if (Wire.endTransmission() == 0) {
            oledAddr = 0x3D;
            oledReady = true;
        }
    }

    if (!oledReady) {
        Serial.printf("[BuddyOLED] 1.3\" OLED not detected on SDA=GPIO%d SCL=GPIO%d (0x3C/0x3D)\n",
                      BUDDY_OLED_SDA_PIN, BUDDY_OLED_SCL_PIN);
        return;
    }

    // Init sequence compatible with both 1.3" SH1106 and 0.96" SSD1306
    const uint8_t initSeq[] = {
        0xAE,       // Display OFF
        0xD5, 0x80, // Clock divide
        0xA8, 0x3F, // Multiplex 1/64
        0xD3, 0x00, // Display offset 0
        0x40,       // Start line 0
        0x8D, 0x14, // Charge pump ON (SSD1306; ignored safely on SH1106)
        0xAD, 0x8B, // DC-DC ON (SH1106)
        0x20, 0x02, // Page addressing mode
        0xA1,       // Segment remap
        0xC8,       // COM scan descending
        0xDA, 0x12, // COM pins hardware config
        0x81, 0xCF, // Contrast
        0xD9, 0xF1, // Pre-charge
        0xDB, 0x40, // VCOMH
        0xA4,       // Entire display ON from RAM
        0xA6,       // Normal display
        0xAF        // Display ON
    };
    for (size_t i = 0; i < sizeof(initSeq); i++) {
        oledCmd(initSeq[i]);
    }

    oledClear();
    oledDrawStr(14, 14, "BUDDY AI ROBOT");
    oledDrawStr(14, 30, "ESP32-S3 CAR");
    oledDrawStr(14, 46, "BOOTING...");
    oledFlush();
    Serial.printf("[BuddyOLED] 1.3\" %s OLED ready at 0x%02X (SDA=GPIO%d, SCL=GPIO%d)\n",
                  BUDDY_OLED_IS_SH1106 ? "SH1106" : "SSD1306",
                  oledAddr, BUDDY_OLED_SDA_PIN, BUDDY_OLED_SCL_PIN);
}

static void updateBuddyOled(unsigned long now) {
    if (!oledReady) return;

    static unsigned long lastRefreshMs = 0;
    static unsigned long nextBlinkMs = 2800;
    static bool blinking = false;

    // 20 FPS max (~2.5 ms I2C burst at 400 kHz) so Wi-Fi WebSocket I2S mic streaming never stalls
    if (now - lastRefreshMs < 50UL) return;
    lastRefreshMs = now;

    if (now >= nextBlinkMs) {
        blinking = !blinking;
        nextBlinkMs = now + (blinking ? 120UL : (unsigned long)random(2400, 5200));
    }

    // Determine active emotion
    char emo = 'n';
    if (oledFlashEmotion && now < oledFlashUntilMs) {
        emo = oledFlashEmotion;
    } else {
        oledFlashEmotion = 0;
        if (safetyStopLatched) {
            emo = 'u';
        } else if (speakerStreamActive) {
            emo = 't';
        } else if (carState != CAR_IDLE) {
            emo = 'h';
        } else if (phoneSessionActive && robotMicStreaming) {
            emo = 'l';
        } else if (!phoneSessionActive) {
            emo = (WiFi.status() == WL_CONNECTED) ? 'n' : 'z';
        }
    }

    // Eye gaze tracks car turning direction
    if (carState == CAR_LEFT)       eyeLookX = -10;
    else if (carState == CAR_RIGHT) eyeLookX = 10;
    else                            eyeLookX = 0;
    eyeLookY = (carState == CAR_FORWARD) ? -2 : ((carState == CAR_BACKWARD) ? 3 : 0);

    oledClear();

    // Top status bar (y = 0..7)
    char topBar[24];
    if (WiFi.status() == WL_CONNECTED) {
        if (phoneSessionActive) {
            snprintf(topBar, sizeof(topBar), "AI:ON %s",
                     speakerStreamActive ? "SPK" : (robotMicStreaming ? "MIC" : "RDY"));
        } else {
            String ip = WiFi.localIP().toString();
            snprintf(topBar, sizeof(topBar), "%s", ip.c_str());
        }
    } else {
        snprintf(topBar, sizeof(topBar), "BLE PAIR: %s", BUDDY_ROBOT_ID);
    }
    oledDrawStr(2, 0, topBar);

    // Eyes area (y = 11..51)
    int w = 34, h = 32, y = 14 + eyeLookY;
    int lx = 18 + eyeLookX;
    int rx = 76 + eyeLookX;

    if (emo == 'l') { h = 36; y = 12 + eyeLookY; } // taller attentive eyes when listening
    if (emo == 'u') { w = 36; h = 36; y = 12; lx = 16; rx = 76; }

    bool closed = (blinking && emo != 'u' && emo != 't') || (emo == 'z');
    if (closed) {
        oledFillRoundRect(lx, y + 14, w, 5, 2, true);
        oledFillRoundRect(rx, y + 14, w, 5, 2, true);
        if (emo == 'z') {
            oledDrawStr(110, 10, "zZ");
        }
    } else if (emo == 'u') {
        oledFillCircle(lx + w / 2, y + h / 2, 16, true);
        oledFillCircle(rx + w / 2, y + h / 2, 16, true);
        oledFillCircle(lx + w / 2, y + h / 2, 6, false);
        oledFillCircle(rx + w / 2, y + h / 2, 6, false);
    } else {
        oledFillRoundRect(lx, y, w, h, 8, true);
        oledFillRoundRect(rx, y, w, h, 8, true);
        if (emo == 'h') {
            // Happy ^ ^ curved eyes
            oledFillCircle(lx + w / 2, y + h + 8, 20, false);
            oledFillCircle(rx + w / 2, y + h + 8, 20, false);
        }
    }

    // Animated mouth while speaking or bottom banner
    if (oledBannerText.length() > 0 && now < oledBannerUntilMs) {
        oledDrawStr(2, 56, oledBannerText.c_str());
    } else if (emo == 't') {
        int mouthH = 3 + ((now / 110UL) % 3) * 3;
        oledFillRoundRect(52, 57 - mouthH / 2, 24, mouthH, 2, true);
    } else if (carState != CAR_IDLE) {
        const char *mLbl =
            (carState == CAR_FORWARD)  ? ">> FORWARD >>" :
            (carState == CAR_BACKWARD) ? "<< REVERSE <<" :
            (carState == CAR_LEFT)     ? "<< TURN LEFT"  :
            (carState == CAR_RIGHT)    ? "TURN RIGHT >>" : "MOVING";
        oledDrawStr(22, 56, mLbl);
    } else if (!phoneSessionActive && WiFi.status() == WL_CONNECTED) {
        oledDrawStr(16, 56, "WS PORT 8765 RDY");
    }

    oledFlush();
}
#endif // BUDDY_ENABLE_OLED

static void setOledBanner(const char *msg, unsigned long durationMs) {
    oledBannerText = msg ? String(msg) : String("");
    oledBannerUntilMs = millis() + durationMs;
}

static void triggerOledEmotion(char emo, unsigned long durationMs) {
    oledFlashEmotion = emo;
    oledFlashUntilMs = millis() + durationMs;
}

// ============================================================================
//  L298N DUAL H-BRIDGE CAR MOTOR DRIVER + OBSTACLE SAFETY
// ============================================================================
#if BUDDY_ENABLE_L298N
static void setupBuddyMotors() {
    pinMode(BUDDY_MOTOR_IN1_PIN, OUTPUT);
    pinMode(BUDDY_MOTOR_IN2_PIN, OUTPUT);
    pinMode(BUDDY_MOTOR_IN3_PIN, OUTPUT);
    pinMode(BUDDY_MOTOR_IN4_PIN, OUTPUT);
    digitalWrite(BUDDY_MOTOR_IN1_PIN, LOW);
    digitalWrite(BUDDY_MOTOR_IN2_PIN, LOW);
    digitalWrite(BUDDY_MOTOR_IN3_PIN, LOW);
    digitalWrite(BUDDY_MOTOR_IN4_PIN, LOW);

    // Core 3.x / 4.x LEDC API: attach 20 kHz 8-bit PWM to ENA and ENB
    ledcAttach(BUDDY_MOTOR_ENA_PIN, BUDDY_MOTOR_PWM_HZ, BUDDY_MOTOR_PWM_BITS);
    ledcAttach(BUDDY_MOTOR_ENB_PIN, BUDDY_MOTOR_PWM_HZ, BUDDY_MOTOR_PWM_BITS);
    ledcWrite(BUDDY_MOTOR_ENA_PIN, 0);
    ledcWrite(BUDDY_MOTOR_ENB_PIN, 0);

#if BUDDY_ENABLE_ULTRASONIC
    pinMode(BUDDY_ULTRA_TRIG_PIN, OUTPUT);
    pinMode(BUDDY_ULTRA_ECHO_PIN, INPUT);
    digitalWrite(BUDDY_ULTRA_TRIG_PIN, LOW);
#endif

    Serial.printf("[BuddyCar] L298N ready: Left(ENA=%d,IN1=%d,IN2=%d) Right(ENB=%d,IN3=%d,IN4=%d)\n",
                  BUDDY_MOTOR_ENA_PIN, BUDDY_MOTOR_IN1_PIN, BUDDY_MOTOR_IN2_PIN,
                  BUDDY_MOTOR_ENB_PIN, BUDDY_MOTOR_IN3_PIN, BUDDY_MOTOR_IN4_PIN);
}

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

static void driveCarWheels(int leftPwm, int rightPwm) {
    currentLeftPwm = constrain(leftPwm, -255, 255);
    currentRightPwm = constrain(rightPwm, -255, 255);
    applyWheelSide(BUDDY_MOTOR_ENA_PIN, BUDDY_MOTOR_IN1_PIN, BUDDY_MOTOR_IN2_PIN, currentLeftPwm, BUDDY_MOTOR_FLIP_LEFT);
    applyWheelSide(BUDDY_MOTOR_ENB_PIN, BUDDY_MOTOR_IN3_PIN, BUDDY_MOTOR_IN4_PIN, currentRightPwm, BUDDY_MOTOR_FLIP_RIGHT);
}

static int speedFloatToPwm(float normSpeed, int defaultPwm) {
    if (normSpeed <= 0.01f) return defaultPwm;
    if (normSpeed > 1.0f) normSpeed = 1.0f;
    // Map normalized speed (0.1 .. 1.0) -> (BUDDY_SPEED_MIN_MOVE .. 255) so L298N never stalls/hums
    int pwm = BUDDY_SPEED_MIN_MOVE + (int)((255 - BUDDY_SPEED_MIN_MOVE) * normSpeed);
    return constrain(pwm, BUDDY_SPEED_MIN_MOVE, 255);
}
#endif // BUDDY_ENABLE_L298N

static void stopCarMotors(bool latchSafety) {
    carState = CAR_IDLE;
    carMotionEndMs = 0;
    safetyStopLatched = latchSafety;
#if BUDDY_ENABLE_L298N
    driveCarWheels(0, 0);
#endif
}

#if BUDDY_ENABLE_ULTRASONIC
static void updateUltrasonicSafety(unsigned long now) {
    static unsigned long lastPingMs = 0;
    if (now - lastPingMs < 60UL) return;
    lastPingMs = now;

    digitalWrite(BUDDY_ULTRA_TRIG_PIN, LOW);
    delayMicroseconds(2);
    digitalWrite(BUDDY_ULTRA_TRIG_PIN, HIGH);
    delayMicroseconds(10);
    digitalWrite(BUDDY_ULTRA_TRIG_PIN, LOW);
    unsigned long us = pulseIn(BUDDY_ULTRA_ECHO_PIN, HIGH, 15000UL);
    frontDistanceCm = (us == 0) ? 999 : (int)(us / 58UL);

    if (carState == CAR_FORWARD && frontDistanceCm < BUDDY_ULTRA_STOP_CM) {
        stopCarMotors(true);
        triggerOledEmotion('u', 1500UL);
        setOledBanner("OBSTACLE STOP!", 2000UL);
        Serial.printf("[BuddyCar] Front obstacle at %d cm -> emergency stop!\n", frontDistanceCm);
    }
}
#endif

static void updateCarMotion(unsigned long now) {
#if BUDDY_ENABLE_ULTRASONIC
    updateUltrasonicSafety(now);
#endif
    if (carState == CAR_IDLE) return;

    if ((long)(now - carMotionEndMs) >= 0) {
        stopCarMotors(false);
        return;
    }

#if BUDDY_ENABLE_L298N
    // Non-blocking wiggle/rock animations when no servos or alongside servos
    if (carState == CAR_DANCE_NOD) {
        int phase = (int)((now - carMotionStartMs) / 160UL);
        int p = (phase % 2 == 0) ? BUDDY_SPEED_MIN_MOVE + 25 : -(BUDDY_SPEED_MIN_MOVE + 25);
        driveCarWheels(p, p);
    } else if (carState == CAR_DANCE_SHAKE) {
        int phase = (int)((now - carMotionStartMs) / 160UL);
        int p = (phase % 2 == 0) ? BUDDY_SPEED_TURN : -BUDDY_SPEED_TURN;
        driveCarWheels(-p, p);
    }
#endif
}

// ============================================================================
//  SERVOS (OPTIONAL HEAD PAN / TILT)
// ============================================================================
#if BUDDY_ENABLE_SERVOS
static int panAngleDeg = 90;
static int tiltAngleDeg = 90;

static void writeServoAngle(uint8_t pin, int angleDeg) {
    if (angleDeg < 20) angleDeg = 20;
    if (angleDeg > 160) angleDeg = 160;
    uint32_t us = 500 + (uint32_t)angleDeg * 2000 / 180;
    uint32_t duty = (us * 16383UL) / 20000UL;
    ledcWrite(pin, duty);
}

static void setupBuddyServos() {
    ledcAttach(BUDDY_SERVO_PAN_PIN, 50, 14);
    ledcAttach(BUDDY_SERVO_TILT_PIN, 50, 14);
    writeServoAngle(BUDDY_SERVO_PAN_PIN, panAngleDeg);
    writeServoAngle(BUDDY_SERVO_TILT_PIN, tiltAngleDeg);
}
#endif

// ============================================================================
//  BUDDY PROTOCOL HELPERS (ALLOWLIST, BLE, WEBSOCKET, I2S)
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

static void updateBleStatusCharacteristic() {
    if (!charRobotStatus) return;
    JsonDocument doc;
    doc["battery"] = 100;
    doc["wifi"] = (WiFi.status() == WL_CONNECTED);
    doc["ai_mode"] = phoneSessionActive ? "android_primary" : "esp32_offline";
    doc["safety_stop"] = safetyStopLatched;
    String jsonStr;
    serializeJson(doc, jsonStr);
    charRobotStatus.setValue(jsonStr);
}

static void sendEnvelope(uint8_t clientNum, const char *sessionId, const char *type, JsonDocument &payloadDoc) {
    JsonDocument doc;
    doc["protocol_version"] = 1;
    doc["robot_id"] = BUDDY_ROBOT_ID;
    doc["session_id"] = sessionId;
    doc["message_id"] = String(millis()) + "-" + String(outboundSeq);
    doc["sequence"] = outboundSeq++;
    doc["type"] = type;
    doc["timestamp"] = (millis() / 1000UL) + 1UL;
    doc["payload"] = payloadDoc.as<JsonVariant>();

    String out;
    serializeJson(doc, out);
    buddyWs.sendTXT(clientNum, out);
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

// Send 16 kHz mono PCM16 microphone audio to Android with the 16-byte "BD" v1 BinaryAudioFrame header.
bool sendBuddyMicPcm16(const uint8_t *pcm, size_t len, bool isLastFrame) {
    if (!robotMicStreaming && !adminMicStreaming) return false;
    if (len > 0 && pcm == nullptr) return false;

    const size_t totalLen = 16 + len;
    uint8_t stackBuf[16 + 1024];
    uint8_t *frame = (totalLen <= sizeof(stackBuf)) ? stackBuf : (uint8_t *)malloc(totalLen);
    if (frame == nullptr) return false;

    const uint32_t seq = micFrameSeq++;
    const uint32_t tsMs = (uint32_t)(millis() - micStreamStartMs);

    // Wire layout (Big Endian, 16-byte header): magic "BD", version=1, flags, streamIdHash, sequence, timestampMs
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
        ok |= buddyWs.sendBIN(micTargetClientNum, frame, totalLen);
    }
    if (adminMicStreaming) {
        frame[4] = (uint8_t)((adminMicStreamIdHash >> 24) & 0xFF);
        frame[5] = (uint8_t)((adminMicStreamIdHash >> 16) & 0xFF);
        frame[6] = (uint8_t)((adminMicStreamIdHash >> 8) & 0xFF);
        frame[7] = (uint8_t)(adminMicStreamIdHash & 0xFF);
        ok |= buddyWs.sendBIN(adminMicClientNum, frame, totalLen);
    }
    if (frame != stackBuf) {
        free(frame);
    }
    return ok;
}

static void handleWsEvent(uint8_t num, WStype_t type, uint8_t *payload, size_t length) {
    switch (type) {
        case WStype_CONNECTED:
            if (!phoneSessionActive) {
                activePhoneClientNum = num;
            }
            lastPhoneHeartbeatMs = millis();
            Serial.printf("[BuddyBridge] WebSocket client #%u connected\n", num);
            break;
        case WStype_DISCONNECTED:
            Serial.printf("[BuddyBridge] WebSocket client #%u disconnected (session=%d mic=%d)\n",
                          num, phoneSessionActive ? 1 : 0, robotMicStreaming ? 1 : 0);
            if (adminMicStreaming && num == adminMicClientNum) {
                adminMicStreaming = false;
            }
            if (robotMicStreaming && num == micTargetClientNum) {
                robotMicStreaming = false;
            }
            if (phoneSessionActive && num == activePhoneClientNum) {
                stopCarMotors(false); // Fail-safe: stop wheels immediately if phone disconnects!
                phoneSessionActive = false;
                robotMicStreaming = false;
                speakerStreamActive = false;
                updateBleStatusCharacteristic();
                if (bleServerReady) {
                    buddyBleServer.advertiseOnDisconnect(true);
                    BLE.startAdvertising();
                }
                onBuddyFallbackToEsp32Offline();
            }
            break;
        case WStype_BIN:
            // 16-byte BinaryAudioFrame header ("BD", version=1) + PCM16 payload
            if (length > 16 && payload[0] == 0x42 && payload[1] == 0x44 && payload[2] == 1) {
                speakerStreamActive = true;
                lastSpeakerAudioMs = millis();
                speakerRxFrames++;
                speakerRxBytes += (uint32_t)(length - 16);
                if (speakerRxFrames == 1) {
                    Serial.printf("[BuddyBridge] Speaker RX active (first payload=%u bytes)\n", (unsigned)(length - 16));
                }
                onBuddySpeakerPcm16(payload + 16, length - 16);
                if ((payload[3] & 0x01) != 0) {
                    speakerStreamActive = false;
                    Serial.printf("[BuddyBridge] Speaker RX stream done (frames=%u bytes=%u)\n",
                                  (unsigned)speakerRxFrames, (unsigned)speakerRxBytes);
                }
            }
            break;
        case WStype_TEXT: {
            lastPhoneHeartbeatMs = millis();
            JsonDocument env;
            if (deserializeJson(env, payload, length) != DeserializationError::Ok) return;
            if ((int)env["protocol_version"] != 1) return;

            const char *msgType = env["type"] | "";
            const char *sessionId = env["session_id"] | "unknown";
            const char *msgId = env["message_id"] | "";
            uint32_t seq = env["sequence"] | 0;

            if (strcmp(msgType, "session.start") == 0) {
                const bool isAdminProbe = (strncmp(sessionId, "laptop-admin", 12) == 0);
                if (!isAdminProbe) {
                    activePhoneClientNum = num;
                    activeSessionId = sessionId;
                    phoneSessionActive = true;
                    safetyStopLatched = false;
                    updateBleStatusCharacteristic();
                    // Pause BLE advertising during active Wi-Fi WebSocket session to prevent 2.4 GHz radio stalls.
                    if (bleServerReady) {
                        buddyBleServer.advertiseOnDisconnect(false);
                        BLE.stopAdvertising();
                    }
                    triggerOledEmotion('h', 1200UL);
                    setOledBanner("PHONE CONNECTED!", 1800UL);
                    Serial.printf("[BuddyBridge] Phone session active (session=%s)\n", sessionId);
                }
                JsonDocument status;
                status["battery_percent"] = 100;
                status["wifi_rssi"] = WiFi.RSSI();
                status["ai_mode"] = "android_primary";
                status["firmware_version"] = BUDDY_FW_VER;
                status["safety_stop_active"] = safetyStopLatched;
                sendEnvelope(num, sessionId, "robot.status", status);
            } else if (strcmp(msgType, "session.end") == 0) {
                if (num == activePhoneClientNum) {
                    stopCarMotors(false);
                    phoneSessionActive = false;
                    robotMicStreaming = false;
                    speakerStreamActive = false;
                    updateBleStatusCharacteristic();
                    if (bleServerReady) {
                        buddyBleServer.advertiseOnDisconnect(true);
                        BLE.startAdvertising();
                    }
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
                        micTargetClientNum = num;
                        micStreamIdHash = hashStreamId(streamId);
                        micFrameSeq = 0;
                        micStreamStartMs = millis();
                        robotMicStreaming = true;
                    }
                } else if (strcmp(direction, "phone_to_robot") == 0) {
                    speakerStreamActive = true;
                    lastSpeakerAudioMs = millis();
                    speakerRxFrames = 0;
                    speakerRxBytes = 0;
                }
                onBuddyAudioStart(streamId, direction, sampleRateHz, channels);
            } else if (strcmp(msgType, "audio.end") == 0) {
                const char *streamId = env["payload"]["stream_id"] | "";
                const char *reason = env["payload"]["reason"] | "completed";
                onBuddyAudioEnd(streamId, reason);
                if (speakerRxFrames > 0) {
                    Serial.printf("[BuddyBridge] Speaker RX ended (frames=%u bytes=%u)\n",
                                  (unsigned)speakerRxFrames, (unsigned)speakerRxBytes);
                    speakerRxFrames = 0;
                    speakerRxBytes = 0;
                }
                speakerStreamActive = false;
                if (adminMicStreaming && strncmp(streamId, "admin-mic-", 10) == 0) {
                    adminMicStreaming = false;
                } else if (robotMicStreaming && (strlen(streamId) == 0 || hashStreamId(streamId) == micStreamIdHash)) {
                    sendBuddyMicPcm16(nullptr, 0, true);
                    robotMicStreaming = false;
                }
            } else if (strcmp(msgType, "connection.heartbeat") == 0) {
                JsonDocument hb;
                hb["uptime_ms"] = millis();
                hb["free_heap_bytes"] = ESP.getFreeHeap();
                sendEnvelope(num, sessionId, "connection.heartbeat", hb);
            } else if (strcmp(msgType, "robot.command") == 0) {
                const char *action = env["payload"]["action"] | "";
                int durationMs = env["payload"]["duration_ms"] | 0;
                float speed = env["payload"]["speed"] | 0.0f;
                if (!isAllowlistedAction(action)) {
                    JsonDocument err;
                    err["code"] = "COMMAND_REJECTED";
                    err["message"] = "Action not allowlisted";
                    err["recoverable"] = true;
                    sendEnvelope(num, sessionId, "robot.error", err);
                    return;
                }
                bool isStop = strcmp(action, "stop") == 0;
                onBuddyAllowlistedCommand(action, durationMs, speed, isStop);

                JsonDocument ack;
                ack["acked_message_id"] = msgId;
                ack["acked_sequence"] = seq;
                ack["status"] = "ok";
                sendEnvelope(num, sessionId, "robot.ack", ack);
            }
            break;
        }
        default:
            break;
    }
}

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
        &attr,
        (const uint8_t *)BUDDY_SHARED_SECRET,
        strlen(BUDDY_SHARED_SECRET),
        &keyId
    );
    if (st == PSA_SUCCESS) {
        st = psa_mac_compute(
            keyId,
            PSA_ALG_HMAC(PSA_ALG_SHA_256),
            msgBuf,
            16 + idLen,
            expected,
            sizeof(expected),
            &macLen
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
    } else {
        bleAuthenticated = false;
    }
    charPairingChallenge.setValue(resp, 1);
    charPairingChallenge.notify();
}

static void handleBleWifiProvisionWrite(BLECharacteristic &chr, const BLEConnInfo &conn) {
    (void)conn;
    if (!bleAuthenticated) return;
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
            keyId,
            PSA_ALG_GCM,
            iv, 12,
            nullptr, 0,
            cipherAndTag, cipherAndTagLen,
            plain, cipherLen + 1,
            &plainLen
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
    }
    free(plain);
}

void setupBuddyBridgeBle() {
    BTStatus status = BLE.begin(BUDDY_ROBOT_ID);
    if (!status) {
        Serial.printf("[BuddyBridge] BLE.begin failed: %s\n", status.toString());
        return;
    }

    buddyBleServer = BLE.createServer();
    bleServerReady = true;
    buddyBleServer.onDisconnect([](BLEServer &s, const BLEConnInfo &conn, uint8_t reason) {
        (void)s;
        (void)conn;
        (void)reason;
        bleAuthenticated = false;
    });
    buddyBleServer.advertiseOnDisconnect(true);

    BLEService svc = buddyBleServer.createService(BUDDY_SERVICE_UUID);

    BLECharacteristic devInfo = svc.createCharacteristic(
        CHAR_DEVICE_INFO_UUID,
        BLEProperty::Read,
        BLEPermission::ReadOpen
    );
    String infoJson = String("{\"robot_id\":\"") + BUDDY_ROBOT_ID +
                      "\",\"hw_rev\":\"ESP32-S3-Car\",\"fw_ver\":\"" + BUDDY_FW_VER + "\",\"wifi_prov\":true}";
    devInfo.setValue(infoJson);

    charPairingChallenge = svc.createCharacteristic(
        CHAR_PAIRING_CHALLENGE_UUID,
        BLEProperty::Write | BLEProperty::Notify,
        BLEPermission::WriteOpen
    );
    charPairingChallenge.onWrite(handleBlePairingChallengeWrite);

    svc.createCharacteristic(
        CHAR_SESSION_CONTROL_UUID,
        BLEProperty::Write,
        BLEPermission::WriteOpen
    );

    charRobotStatus = svc.createCharacteristic(
        CHAR_ROBOT_STATUS_UUID,
        BLEProperty::Read | BLEProperty::Notify,
        BLEPermission::ReadOpen
    );
    updateBleStatusCharacteristic();

    BLECharacteristic cmdChar = svc.createCharacteristic(
        CHAR_COMMAND_UUID,
        BLEProperty::Write,
        BLEPermission::WriteOpen
    );
    cmdChar.onWrite([](BLECharacteristic &c, const BLEConnInfo &conn) {
        (void)conn;
        String val = c.getStringValue();
        JsonDocument doc;
        if (deserializeJson(doc, val) == DeserializationError::Ok) {
            const char *action = doc["action"] | "";
            if (isAllowlistedAction(action)) {
                onBuddyAllowlistedCommand(action, doc["duration_ms"] | 0, doc["speed"] | 0.0f, strcmp(action, "stop") == 0);
            }
        }
    });

    charEvent = svc.createCharacteristic(
        CHAR_EVENT_UUID,
        BLEProperty::Notify,
        BLEPermission::None
    );

    BLECharacteristic wifiProv = svc.createCharacteristic(
        CHAR_WIFI_PROVISION_UUID,
        BLEProperty::Write,
        BLEPermission::WriteOpen
    );
    wifiProv.onWrite(handleBleWifiProvisionWrite);

    buddyBleServer.start();
    BLEAdvertising adv = BLE.getAdvertising();
    adv.addServiceUUID(BUDDY_SERVICE_UUID);
    adv.setName(BUDDY_ROBOT_ID);
    adv.setScanResponse(true);
    BLE.startAdvertising();
}

static void startMdnsIfConnected() {
    if (!mdnsStarted && WiFi.status() == WL_CONNECTED) {
        if (MDNS.begin(BUDDY_ROBOT_ID)) {
            MDNS.addService("buddy-robot", "tcp", buddyWsPort);
            mdnsStarted = true;
            Serial.printf("[BuddyBridge] mDNS ready: %s.local (_buddy-robot._tcp:%u) IP=%s\n",
                          BUDDY_ROBOT_ID, buddyWsPort, WiFi.localIP().toString().c_str());
        }
    }
}

void setupBuddyBridgeWs() {
    if (!wsStarted) {
        buddyWs.begin();
        buddyWs.onEvent(handleWsEvent);
        wsStarted = true;
    }
    startMdnsIfConnected();
}

#if BUDDY_ENABLE_I2S_AUDIO
static void setupBuddyStandaloneI2s() {
    // I2S0 RX: INMP441 16 kHz, 32-bit stereo (reads both L & R slots so L/R=GND or L/R=VCC both work)
    i2s_chan_config_t rxChanCfg = I2S_CHANNEL_DEFAULT_CONFIG(BUDDY_MIC_I2S_PORT, I2S_ROLE_MASTER);
    rxChanCfg.dma_desc_num = 6;
    rxChanCfg.dma_frame_num = 320;
    if (i2s_new_channel(&rxChanCfg, nullptr, &buddyRxChan) == ESP_OK) {
        i2s_std_config_t rxStdCfg = {
            .clk_cfg = I2S_STD_CLK_DEFAULT_CONFIG(16000),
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
        if (i2s_channel_init_std_mode(buddyRxChan, &rxStdCfg) == ESP_OK &&
            i2s_channel_enable(buddyRxChan) == ESP_OK) {
            Serial.println("[BuddyBridge] INMP441 I2S0 RX initialized at 16 kHz (SCK=4, WS=5, SD=6)");
        } else {
            Serial.println("[BuddyBridge] INMP441 I2S0 RX init FAILED");
        }
    }

    // I2S1 TX: MAX98357A 16 kHz, 16-bit stereo
    i2s_chan_config_t txChanCfg = I2S_CHANNEL_DEFAULT_CONFIG(BUDDY_SPK_I2S_PORT, I2S_ROLE_MASTER);
    txChanCfg.dma_desc_num = 8;
    txChanCfg.dma_frame_num = 320;
    txChanCfg.auto_clear = true;
    if (i2s_new_channel(&txChanCfg, &buddyTxChan, nullptr) == ESP_OK) {
        i2s_std_config_t txStdCfg = {
            .clk_cfg = I2S_STD_CLK_DEFAULT_CONFIG(16000),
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
            Serial.println("[BuddyBridge] MAX98357A I2S1 TX initialized at 16 kHz (BCLK=7, LRC=10, DIN=11)");
        } else {
            Serial.println("[BuddyBridge] MAX98357A I2S1 TX init FAILED");
        }
    }
}

static void pumpBuddyMicFrame() {
    if (!buddyRxChan || (!robotMicStreaming && !adminMicStreaming)) return;
    // Suppress mic uplink while robot speaker is playing (prevents acoustic echo)
    if (speakerStreamActive || (millis() - lastSpeakerAudioMs < 350UL)) return;

    // 320 stereo frames = 20 ms at 16 kHz
    int32_t rawStereo[640];
    int16_t pcm16[320];
    size_t bytesRead = 0;
    if (i2s_channel_read(buddyRxChan, rawStereo, sizeof(rawStereo), &bytesRead, 25) == ESP_OK && bytesRead >= 8) {
        static float dcXPrev = 0.0f;
        static float dcYPrev = 0.0f;
        static uint32_t txCount = 0;
        static int32_t peakWindow = 0;

        size_t frames = bytesRead / (2 * sizeof(int32_t));
        if (frames > 320) frames = 320;
        for (size_t i = 0; i < frames; i++) {
            int32_t l = rawStereo[i * 2];
            int32_t r = rawStereo[i * 2 + 1];
            int32_t s = (l != 0) ? l : r;
            // Shift 24-bit INMP441 sample without clipping and apply 1st-order DC high-pass filter
            float x = (float)(s >> 14);
            float y = x - dcXPrev + 0.995f * dcYPrev;
            dcXPrev = x;
            dcYPrev = y;
            if (y > 32767.0f) y = 32767.0f;
            if (y < -32768.0f) y = -32768.0f;
            int16_t sample = (int16_t)y;
            pcm16[i] = sample;
            int32_t absSample = sample < 0 ? -sample : sample;
            if (absSample > peakWindow) peakWindow = absSample;
        }
        if (sendBuddyMicPcm16((const uint8_t *)pcm16, frames * sizeof(int16_t), false)) {
            txCount++;
            if (txCount == 1 || (txCount % 50) == 0) {
                Serial.printf("[BuddyBridge] Mic TX frames=%u peak=%d\n", (unsigned)txCount, (int)peakWindow);
                peakWindow = 0;
            }
        }
    }
}
#endif

static void printPinMapToSerial() {
    Serial.println("--- ESP32-S3 CAR PIN CONFIGURATION ---");
    Serial.println("  INMP441 Mic   (I2S0) : SCK=GPIO4,  WS=GPIO5,   SD=GPIO6");
    Serial.println("  MAX98357A Amp (I2S1) : BCLK=GPIO7, LRC=GPIO10, DIN=GPIO11");
    Serial.println("  1.3\" OLED     (I2C0) : SDA=GPIO8,  SCL=GPIO9   (SH1106 0x3C)");
    Serial.println("  L298N Left    (PWM)  : ENA=GPIO12, IN1=GPIO13, IN2=GPIO14");
    Serial.println("  L298N Right   (PWM)  : ENB=GPIO15, IN3=GPIO16, IN4=GPIO17");
    Serial.println("  HC-SR04 Opt.         : TRIG=GPIO18, ECHO=GPIO21 (via 5V->3.3V divider)");
    Serial.println("  Servos Opt.          : PAN=GPIO1,  TILT=GPIO2, BOOT=GPIO0");
    Serial.println("--------------------------------------");
}

static void handleBootButtonAndSerial() {
    static bool lastBtn = HIGH;
    static unsigned long lastDebounceMs = 0;
    bool btn = digitalRead(BUDDY_BOOT_BTN_PIN);
    if (btn == LOW && lastBtn == HIGH && (millis() - lastDebounceMs > 300UL)) {
        lastDebounceMs = millis();
        // Emergency stop if car is currently moving
        if (carState != CAR_IDLE) {
            stopCarMotors(true);
            setOledBanner("BTN STOP!", 1500UL);
            Serial.println("[BuddyCar] BOOT button -> Motors STOPPED");
        } else if (phoneSessionActive) {
            if (!robotMicStreaming) {
                micStreamIdHash = 0x42444D49;
                micFrameSeq = 0;
                micStreamStartMs = millis();
                robotMicStreaming = true;
                Serial.println("[BuddyBridge] BOOT button -> Robot mic streaming STARTED");
            } else {
                sendBuddyMicPcm16(nullptr, 0, true);
                robotMicStreaming = false;
                Serial.println("[BuddyBridge] BOOT button -> Robot mic streaming STOPPED");
            }
        } else {
            Serial.printf("[BuddyBridge] Status: WiFi=%s IP=%s Port=%u Heap=%u\n",
                          WiFi.status() == WL_CONNECTED ? "connected" : "disconnected",
                          WiFi.localIP().toString().c_str(), buddyWsPort, ESP.getFreeHeap());
        }
    }
    lastBtn = btn;

    if (Serial.available()) {
        String cmd = Serial.readStringUntil('\n');
        cmd.trim();
        if (cmd == "status") {
            Serial.printf("[BuddyBridge] ID=%s FW=%s WiFi=%s IP=%s WS=ws://%s:%u Session=%d Mic=%d Car=%d(L=%d,R=%d) Heap=%u PSRAM=%u\n",
                          BUDDY_ROBOT_ID,
                          BUDDY_FW_VER,
                          WiFi.status() == WL_CONNECTED ? "connected" : "disconnected",
                          WiFi.localIP().toString().c_str(),
                          WiFi.localIP().toString().c_str(),
                          buddyWsPort,
                          phoneSessionActive,
                          robotMicStreaming,
                          (int)carState,
                          currentLeftPwm,
                          currentRightPwm,
                          ESP.getFreeHeap(),
                          ESP.getFreePsram());
        } else if (cmd == "pins") {
            printPinMapToSerial();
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
        } else if (cmd == "scan") {
            WiFi.disconnect(false);
            delay(100);
            int n = WiFi.scanNetworks();
            Serial.printf("[BuddyBridge] Found %d Wi-Fi networks:\n", n);
            for (int i = 0; i < n; i++) {
                Serial.printf("  %d: %s (%d dBm)\n", i + 1, WiFi.SSID(i).c_str(), WiFi.RSSI(i));
            }
        } else if (cmd == "mic") {
#if BUDDY_ENABLE_I2S_AUDIO
            int32_t rawStereo[640];
            size_t bytesRead = 0;
            if (buddyRxChan && i2s_channel_read(buddyRxChan, rawStereo, sizeof(rawStereo), &bytesRead, 100) == ESP_OK && bytesRead >= 8) {
                size_t frames = bytesRead / (2 * sizeof(int32_t));
                long long sum = 0;
                int32_t minV = 32767, maxV = -32768;
                for (size_t i = 0; i < frames; i++) {
                    int32_t l = rawStereo[i * 2];
                    int32_t r = rawStereo[i * 2 + 1];
                    int32_t v = ((l != 0) ? l : r) >> 13;
                    sum += v;
                    if (v < minV) minV = v;
                    if (v > maxV) maxV = v;
                }
                Serial.printf("[BuddyBridge] INMP441 sample frames=%u mean=%lld min=%d max=%d\n",
                              (unsigned)frames, sum / (long long)(frames ? frames : 1), (int)minV, (int)maxV);
            } else {
                Serial.println("[BuddyBridge] INMP441 read failed or not initialized");
            }
#endif
        } else if (cmd == "beep") {
            Serial.println("[BuddyBridge] Playing 440Hz->660Hz speaker chime...");
            int16_t chime[320];
            for (int blk = 0; blk < 20; blk++) {
                float freq = (blk < 10) ? 440.0f : 660.0f;
                for (int i = 0; i < 320; i++) {
                    float t = (float)(blk * 320 + i) / 16000.0f;
                    chime[i] = (int16_t)(9000.0f * sinf(6.2831853f * freq * t));
                }
                onBuddySpeakerPcm16((const uint8_t *)chime, sizeof(chime));
            }
            Serial.println("[BuddyBridge] Speaker chime complete.");
        } else if (cmd.startsWith("wifi ")) {
            int sep = cmd.lastIndexOf(' ');
            if (sep > 5) {
                String s = cmd.substring(5, sep);
                String p = cmd.substring(sep + 1);
                s.trim();
                p.trim();
                onBuddyWifiProvisioned(s.c_str(), p.c_str(), buddyWsPort, false);
            }
        }
    }
}

void loopBuddyBridge() {
    unsigned long now = millis();
    buddyWs.loop();
    startMdnsIfConnected();
    updateCarMotion(now);
#if BUDDY_ENABLE_OLED
    updateBuddyOled(now);
#endif

    if (speakerStreamActive && (now - lastSpeakerAudioMs > 600UL)) {
        speakerStreamActive = false;
    }
    if (phoneSessionActive && (now - lastPhoneHeartbeatMs > 15000UL)) {
        stopCarMotors(false); // Fail-safe motor stop on 15s heartbeat loss
        phoneSessionActive = false;
        robotMicStreaming = false;
        speakerStreamActive = false;
        updateBleStatusCharacteristic();
        onBuddyFallbackToEsp32Offline();
    }
    handleBootButtonAndSerial();
}

// ============================================================================
//  HARDWARE ACTION & AUDIO CALLBACKS
// ============================================================================
void onBuddyAllowlistedCommand(const char *action, int durationMs, float speed, bool isSafetyStop) {
    Serial.printf("[BuddyCar] Command=%s duration=%d speed=%.2f stop=%d\n",
                  action, durationMs, speed, isSafetyStop);

    unsigned long now = millis();

    if (isSafetyStop || strcmp(action, "stop") == 0) {
        stopCarMotors(true);
        triggerOledEmotion('u', 1400UL);
        setOledBanner("SAFETY STOP!", 1600UL);
        updateBleStatusCharacteristic();
#if BUDDY_ENABLE_SERVOS
        panAngleDeg = 90;
        tiltAngleDeg = 90;
        writeServoAngle(BUDDY_SERVO_PAN_PIN, panAngleDeg);
        writeServoAngle(BUDDY_SERVO_TILT_PIN, tiltAngleDeg);
#endif
        return;
    }

    if (strcmp(action, "idle") == 0) {
        stopCarMotors(false);
        setOledBanner("STANDBY", 1000UL);
        updateBleStatusCharacteristic();
#if BUDDY_ENABLE_SERVOS
        panAngleDeg = 90;
        tiltAngleDeg = 90;
        writeServoAngle(BUDDY_SERVO_PAN_PIN, panAngleDeg);
        writeServoAngle(BUDDY_SERVO_TILT_PIN, tiltAngleDeg);
#endif
        return;
    }

    safetyStopLatched = false;

#if BUDDY_ENABLE_L298N
    if (strcmp(action, "forward") == 0) {
#if BUDDY_ENABLE_ULTRASONIC
        if (frontDistanceCm < BUDDY_ULTRA_STOP_CM) {
            stopCarMotors(true);
            triggerOledEmotion('u', 1500UL);
            setOledBanner("BLOCKED AHEAD!", 1800UL);
            return;
        }
#endif
        int ms = (durationMs > 0) ? constrain(durationMs, 200, BUDDY_MAX_MOVE_MS) : BUDDY_DEFAULT_MOVE_MS;
        targetMovePwm = speedFloatToPwm(speed, BUDDY_SPEED_DEFAULT);
        carState = CAR_FORWARD;
        carMotionStartMs = now;
        carMotionEndMs = now + (unsigned long)ms;
        driveCarWheels(targetMovePwm, targetMovePwm);
        triggerOledEmotion('h', (unsigned long)ms);
    } else if (strcmp(action, "backward") == 0) {
        int ms = (durationMs > 0) ? constrain(durationMs, 200, 2500) : BUDDY_DEFAULT_MOVE_MS;
        targetMovePwm = speedFloatToPwm(speed, BUDDY_SPEED_DEFAULT - 20);
        carState = CAR_BACKWARD;
        carMotionStartMs = now;
        carMotionEndMs = now + (unsigned long)ms;
        driveCarWheels(-targetMovePwm, -targetMovePwm);
    } else if (strcmp(action, "turn_left") == 0) {
        int ms = (durationMs > 0) ? constrain(durationMs, 150, 3000) : BUDDY_DEFAULT_TURN_MS;
        int turnPwm = speedFloatToPwm(speed, BUDDY_SPEED_TURN);
        if (turnPwm < BUDDY_SPEED_TURN - 25) turnPwm = BUDDY_SPEED_TURN;
        carState = CAR_LEFT;
        carMotionStartMs = now;
        carMotionEndMs = now + (unsigned long)ms;
        driveCarWheels(-turnPwm, turnPwm);
    } else if (strcmp(action, "turn_right") == 0) {
        int ms = (durationMs > 0) ? constrain(durationMs, 150, 3000) : BUDDY_DEFAULT_TURN_MS;
        int turnPwm = speedFloatToPwm(speed, BUDDY_SPEED_TURN);
        if (turnPwm < BUDDY_SPEED_TURN - 25) turnPwm = BUDDY_SPEED_TURN;
        carState = CAR_RIGHT;
        carMotionStartMs = now;
        carMotionEndMs = now + (unsigned long)ms;
        driveCarWheels(turnPwm, -turnPwm);
    } else if (strcmp(action, "nod") == 0) {
        int ms = (durationMs > 0) ? constrain(durationMs, 300, 1600) : 640;
        carState = CAR_DANCE_NOD;
        carMotionStartMs = now;
        carMotionEndMs = now + (unsigned long)ms;
        triggerOledEmotion('h', 1200UL);
    } else if (strcmp(action, "shake_head") == 0) {
        int ms = (durationMs > 0) ? constrain(durationMs, 300, 1600) : 640;
        carState = CAR_DANCE_SHAKE;
        carMotionStartMs = now;
        carMotionEndMs = now + (unsigned long)ms;
        triggerOledEmotion('h', 1200UL);
    }
#endif

#if BUDDY_ENABLE_SERVOS
    if (strcmp(action, "turn_left") == 0) {
        panAngleDeg = min(150, panAngleDeg + 25);
        writeServoAngle(BUDDY_SERVO_PAN_PIN, panAngleDeg);
    } else if (strcmp(action, "turn_right") == 0) {
        panAngleDeg = max(30, panAngleDeg - 25);
        writeServoAngle(BUDDY_SERVO_PAN_PIN, panAngleDeg);
    } else if (strcmp(action, "nod") == 0) {
        writeServoAngle(BUDDY_SERVO_TILT_PIN, 70);
    } else if (strcmp(action, "shake_head") == 0) {
        panAngleDeg = (panAngleDeg >= 90) ? 65 : 115;
        writeServoAngle(BUDDY_SERVO_PAN_PIN, panAngleDeg);
    }
#endif
}

void onBuddyFallbackToEsp32Offline() {
    stopCarMotors(false);
    setOledBanner("PHONE DISCONNECTED", 2000UL);
    Serial.println("[BuddyBridge] Phone disconnected -> motors stopped, standby/offline mode");
}

void onBuddySpeakerPcm16(const uint8_t *pcm, size_t len) {
#if BUDDY_ENABLE_I2S_AUDIO
    if (!buddyTxChan || !pcm || len < 2) return;
    const int16_t *mono = (const int16_t *)pcm;
    size_t sampleCount = len / sizeof(int16_t);
    int16_t stereo[640];
    size_t idx = 0;
    while (idx < sampleCount) {
        size_t chunk = sampleCount - idx;
        if (chunk > 320) chunk = 320;
        for (size_t i = 0; i < chunk; i++) {
            int16_t s = mono[idx + i];
            stereo[i * 2] = s;
            stereo[i * 2 + 1] = s;
        }
        size_t written = 0;
        i2s_channel_write(buddyTxChan, stereo, chunk * 2 * sizeof(int16_t), &written, 50);
        idx += chunk;
    }
#else
    (void)pcm;
    (void)len;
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
    (void)useTls;
    Serial.printf("[BuddyBridge] Wi-Fi configured SSID=%s port=%d\n", ssid, wsPort);
    setOledBanner("CONNECTING WIFI...", 3000UL);
    buddyPrefs.begin("buddy", false);
    buddyPrefs.putString("ssid", ssid);
    buddyPrefs.putString("psk", psk);
    buddyPrefs.putUShort("ws_port", (uint16_t)wsPort);
    buddyPrefs.end();

    WiFi.mode(WIFI_STA);
    WiFi.setSleep(false);
    WiFi.setAutoReconnect(true);
    esp_wifi_set_ps(WIFI_PS_NONE);
    WiFi.begin(ssid, psk);
    unsigned long start = millis();
    while (WiFi.status() != WL_CONNECTED && millis() - start < 15000UL) {
        delay(250);
    }
    if (WiFi.status() == WL_CONNECTED) {
        Serial.printf("[BuddyBridge] Wi-Fi connected IP=%s\n", WiFi.localIP().toString().c_str());
        setOledBanner("WIFI CONNECTED!", 2000UL);
        updateBleStatusCharacteristic();
        setupBuddyBridgeWs();
    }
}

void setup() {
    // Initialize motor pins FIRST so wheels stay completely still during ESP32-S3 boot
#if BUDDY_ENABLE_L298N
    setupBuddyMotors();
#endif

    Serial.begin(115200);
    delay(400);
    pinMode(BUDDY_BOOT_BTN_PIN, INPUT_PULLUP);

    Serial.println("================================================");
    Serial.println("  Buddy Mobile AI - ESP32-S3 Car & Audio Bridge");
    Serial.println("================================================");
    printPinMapToSerial();

#if BUDDY_ENABLE_OLED
    setupBuddyOled();
#endif
#if BUDDY_ENABLE_SERVOS
    setupBuddyServos();
#endif
#if BUDDY_ENABLE_I2S_AUDIO
    setupBuddyStandaloneI2s();
#endif

    buddyPrefs.begin("buddy", true);
    String savedSsid = buddyPrefs.getString("ssid", FALLBACK_WIFI_SSID);
    String savedPsk  = buddyPrefs.getString("psk", FALLBACK_WIFI_PASS);
    buddyWsPort      = buddyPrefs.getUShort("ws_port", 8765);
    buddyPrefs.end();

    String targetSsid = savedSsid;
    String targetPsk = savedPsk;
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
        Serial.printf("[BuddyBridge] Connecting to Wi-Fi '%s'...\n", targetSsid.c_str());
        WiFi.begin(targetSsid.c_str(), targetPsk.c_str());
    } else {
        Serial.println("[BuddyBridge] Connecting using ESP32 saved NVS Wi-Fi...");
        WiFi.begin();
    }

    unsigned long start = millis();
    while (WiFi.status() != WL_CONNECTED && millis() - start < 8000UL) {
        delay(250);
    }
    if (WiFi.status() != WL_CONNECTED && targetSsid.length() > 0) {
        // Retry with case-insensitive SSID match from nearby scan (e.g. 2.4Ghz vs 2.4GHz)
        WiFi.disconnect(false);
        delay(100);
        int found = WiFi.scanNetworks();
        for (int i = 0; i < found; i++) {
            if (WiFi.SSID(i).equalsIgnoreCase(targetSsid) && WiFi.SSID(i) != targetSsid) {
                Serial.printf("[BuddyBridge] Retrying matched SSID '%s'...\n", WiFi.SSID(i).c_str());
                WiFi.begin(WiFi.SSID(i).c_str(), targetPsk.c_str());
                unsigned long s2 = millis();
                while (WiFi.status() != WL_CONNECTED && millis() - s2 < 8000UL) {
                    delay(250);
                }
                break;
            }
        }
    }
    if (WiFi.status() == WL_CONNECTED) {
        Serial.printf("[BuddyBridge] Wi-Fi connected! IP=%s Port=%u\n",
                      WiFi.localIP().toString().c_str(), buddyWsPort);
        setOledBanner("WIFI READY!", 1800UL);
    } else {
        Serial.println("[BuddyBridge] Wi-Fi not connected yet; pair via BLE to provision or send 'wifi <ssid> <pass>'");
        setOledBanner("PAIR VIA BLE", 2500UL);
    }

    setupBuddyBridgeBle();
    setupBuddyBridgeWs();
    Serial.println("[BuddyBridge] BLE, WebSocket, 1.3\" OLED & L298N Car Driver ready.");
}

void loop() {
    loopBuddyBridge();
#if BUDDY_ENABLE_I2S_AUDIO
    pumpBuddyMicFrame();
#endif
}
