/*
 * Buddy Mobile AI — ESP32-S3 Mini Bridge Sketch (BLE + Wi-Fi Provisioning + mDNS + WebSocket Audio)
 *
 * IMPORTANT:
 * - Do NOT erase your working Pixel AI Robot / offline Qwen / Gemini / SAM
 *   firmware without keeping a backup.
 * - Option A (Merge): Copy the BLE GATT + mDNS + WebSocket handlers into your
 *   existing ESP32-S3 sketch and wire the callbacks at the bottom to your
 *   existing motor driver, INMP441 mic, and MAX98357A speaker.
 * - Option B (Standalone Bridge): Set BUDDY_ENABLE_I2S_AUDIO to 1 and enter
 *   your board's INMP441 / MAX98357A pins below to run directly on an
 *   ESP32-S3-Mini / ESP32-S3-N16R8.
 *
 * Required Arduino Libraries:
 *   - Espressif ESP32 Arduino Core 2.x or 3.x (WiFi, BLEDevice, ESPmDNS, Preferences, mbedtls)
 *   - ArduinoJson 7.x (Benoit Blanchon)
 *   - WebSocketsServer (Links2004/arduinoWebSockets)
 */

#include <WiFi.h>
#include <ESPmDNS.h>
#include <Preferences.h>
#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLEUtils.h>
#include <BLE2902.h>
#include <ArduinoJson.h>      // ArduinoJson 7.x
#include <WebSocketsServer.h> // Links2004/arduinoWebSockets
#include <mbedtls/md.h>
#include <mbedtls/gcm.h>

// Set to 1 for standalone ESP32-S3 I2S mic/speaker driver (configure pins below).
// Keep 0 when merging into an existing sketch that already owns I2S0 / I2S1.
#define BUDDY_ENABLE_I2S_AUDIO 0

#if BUDDY_ENABLE_I2S_AUDIO
#include <driver/i2s.h>
// Configure these to match your ESP32-S3 board wiring before enabling BUDDY_ENABLE_I2S_AUDIO:
#define BUDDY_MIC_I2S_PORT   I2S_NUM_0
#define BUDDY_MIC_SCK_PIN    4
#define BUDDY_MIC_WS_PIN     5
#define BUDDY_MIC_SD_PIN     6

#define BUDDY_SPK_I2S_PORT   I2S_NUM_1
#define BUDDY_SPK_BCLK_PIN   15
#define BUDDY_SPK_LRC_PIN    16
#define BUDDY_SPK_DIN_PIN    7
#endif

// Central Buddy BLE UUIDs (must match Android BuddyBleUuids.kt)
#define BUDDY_SERVICE_UUID          "b0dd1000-7a3e-4c19-9b4a-1e8f2c000000"
#define CHAR_DEVICE_INFO_UUID       "b0dd1001-7a3e-4c19-9b4a-1e8f2c000000"
#define CHAR_PAIRING_CHALLENGE_UUID "b0dd1002-7a3e-4c19-9b4a-1e8f2c000000"
#define CHAR_SESSION_CONTROL_UUID   "b0dd1003-7a3e-4c19-9b4a-1e8f2c000000"
#define CHAR_ROBOT_STATUS_UUID      "b0dd1004-7a3e-4c19-9b4a-1e8f2c000000"
#define CHAR_COMMAND_UUID           "b0dd1005-7a3e-4c19-9b4a-1e8f2c000000"
#define CHAR_EVENT_UUID             "b0dd1006-7a3e-4c19-9b4a-1e8f2c000000"
#define CHAR_WIFI_PROVISION_UUID    "b0dd1007-7a3e-4c19-9b4a-1e8f2c000000"

static const char *BUDDY_ROBOT_ID      = "buddy-esp32s3-01";
static const char *BUDDY_FW_VER        = "0.1.0-bridge";
// Must match the shared secret entered during BLE pairing in Android (default dev secret: "buddy-dev-secret")
static const char *BUDDY_SHARED_SECRET = "buddy-dev-secret";

// Optional fallback Wi-Fi if not yet provisioned via BLE
static const char *FALLBACK_WIFI_SSID  = "";
static const char *FALLBACK_WIFI_PASS  = "";

Preferences buddyPrefs;
WebSocketsServer buddyWs(8765);
uint16_t buddyWsPort = 8765;

bool phoneSessionActive = false;
uint8_t activePhoneClientNum = 0;
bool robotMicStreaming = false;
uint32_t micFrameSeq = 0;
uint32_t micStreamIdHash = 0x42444D49; // "BDMI"
unsigned long micStreamStartMs = 0;
unsigned long lastPhoneHeartbeatMs = 0;
uint32_t outboundSeq = 1;

bool bleAuthenticated = false;
uint8_t bleSessionKey32[32] = {0};
BLECharacteristic *charPairingChallenge = nullptr;
BLECharacteristic *charRobotStatus = nullptr;
BLECharacteristic *charEvent = nullptr;

// Forward declarations — connect these to your existing Pixel AI Robot handlers
void onBuddyAllowlistedCommand(const char *action, int durationMs, float speed, bool isSafetyStop);
void onBuddyFallbackToEsp32Offline();
void onBuddySpeakerPcm16(const uint8_t *pcm, size_t len);
void onBuddyAudioStart(const char *streamId, const char *direction, int sampleRateHz, int channels);
void onBuddyAudioEnd(const char *streamId, const char *reason);
void onBuddyWifiProvisioned(const char *ssid, const char *psk, int wsPort, bool useTls);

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
    doc["safety_stop"] = false;
    String jsonStr;
    serializeJson(doc, jsonStr);
    charRobotStatus->setValue((uint8_t *)jsonStr.c_str(), jsonStr.length());
}

static void sendEnvelope(uint8_t clientNum, const char *sessionId, const char *type, JsonDocument &payloadDoc) {
    JsonDocument doc;
    doc["protocol_version"] = 1;
    doc["robot_id"] = BUDDY_ROBOT_ID;
    doc["session_id"] = sessionId;
    doc["message_id"] = String(millis()) + "-" + String(outboundSeq);
    doc["sequence"] = outboundSeq++;
    doc["type"] = type;
    doc["timestamp"] = millis() / 1000UL;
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

// Helper for 24 kHz MAX98357A sketches: upsamples 16 kHz mono PCM16 -> 24 kHz mono PCM16 (3:2 ratio).
static size_t upsample16kTo24kMono(const int16_t *inSamples, size_t inCount, int16_t *outSamples, size_t outCapacity) {
    size_t outCount = 0;
    for (size_t i = 0; i < inCount && outCount < outCapacity; i++) {
        int16_t s0 = inSamples[i];
        int16_t s1 = (i + 1 < inCount) ? inSamples[i + 1] : s0;
        if ((i & 1) == 0) {
            outSamples[outCount++] = s0;
            if (outCount < outCapacity) {
                outSamples[outCount++] = (int16_t)(((int32_t)s0 + (int32_t)s1 * 2) / 3);
            }
        } else {
            outSamples[outCount++] = (int16_t)(((int32_t)s0 * 2 + (int32_t)s1) / 3);
        }
    }
    return outCount;
}

// Send 16 kHz mono PCM16 microphone audio to Android with the 16-byte "BD" v1 BinaryAudioFrame header.
bool sendBuddyMicPcm16(const uint8_t *pcm, size_t len, bool isLastFrame) {
    if (!phoneSessionActive || !robotMicStreaming) return false;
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

    frame[4] = (uint8_t)((micStreamIdHash >> 24) & 0xFF);
    frame[5] = (uint8_t)((micStreamIdHash >> 16) & 0xFF);
    frame[6] = (uint8_t)((micStreamIdHash >> 8) & 0xFF);
    frame[7] = (uint8_t)(micStreamIdHash & 0xFF);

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

    bool ok = buddyWs.sendBIN(activePhoneClientNum, frame, totalLen);
    if (frame != stackBuf) {
        free(frame);
    }
    if (isLastFrame) {
        robotMicStreaming = false;
    }
    return ok;
}

static void handleWsEvent(uint8_t num, WStype_t type, uint8_t *payload, size_t length) {
    switch (type) {
        case WStype_CONNECTED:
            activePhoneClientNum = num;
            lastPhoneHeartbeatMs = millis();
            break;
        case WStype_DISCONNECTED:
            phoneSessionActive = false;
            robotMicStreaming = false;
            updateBleStatusCharacteristic();
            onBuddyFallbackToEsp32Offline();
            break;
        case WStype_BIN:
            // 16-byte BinaryAudioFrame header ("BD", version=1) + PCM16 payload
            if (length > 16 && payload[0] == 0x42 && payload[1] == 0x44 && payload[2] == 1) {
                onBuddySpeakerPcm16(payload + 16, length - 16);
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
                activePhoneClientNum = num;
                phoneSessionActive = true;
                updateBleStatusCharacteristic();
                JsonDocument status;
                status["battery_percent"] = 100; // TODO: hook your real ADC battery reader
                status["wifi_rssi"] = WiFi.RSSI();
                status["ai_mode"] = "android_primary";
                status["firmware_version"] = BUDDY_FW_VER;
                status["safety_stop_active"] = false;
                sendEnvelope(num, sessionId, "robot.status", status);
            } else if (strcmp(msgType, "session.end") == 0) {
                phoneSessionActive = false;
                robotMicStreaming = false;
                updateBleStatusCharacteristic();
                onBuddyFallbackToEsp32Offline();
            } else if (strcmp(msgType, "audio.start") == 0) {
                const char *streamId = env["payload"]["stream_id"] | "";
                const char *direction = env["payload"]["direction"] | "";
                int sampleRateHz = env["payload"]["sample_rate_hz"] | 16000;
                int channels = env["payload"]["channels"] | 1;
                if (strcmp(direction, "robot_to_phone") == 0) {
                    micStreamIdHash = hashStreamId(streamId);
                    micFrameSeq = 0;
                    micStreamStartMs = millis();
                    robotMicStreaming = true;
                }
                onBuddyAudioStart(streamId, direction, sampleRateHz, channels);
            } else if (strcmp(msgType, "audio.end") == 0) {
                const char *streamId = env["payload"]["stream_id"] | "";
                const char *reason = env["payload"]["reason"] | "completed";
                onBuddyAudioEnd(streamId, reason);
                if (robotMicStreaming && (strlen(streamId) == 0 || hashStreamId(streamId) == micStreamIdHash)) {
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

class BuddyServerCallbacks : public BLEServerCallbacks {
    void onDisconnect(BLEServer *pServer) override {
        bleAuthenticated = false;
        BLEDevice::startAdvertising();
    }
};

class BuddyPairingCallback : public BLECharacteristicCallbacks {
    void onWrite(BLECharacteristic *pChar) override {
        String val = pChar->getValue();
        // Expect 16-byte nonce + 32-byte HMAC-SHA256(secret, nonce || robotId)
        if (val.length() < 48 || !charPairingChallenge) {
            uint8_t fail[1] = {0x00};
            if (charPairingChallenge) {
                charPairingChallenge->setValue(fail, 1);
                charPairingChallenge->notify();
            }
            return;
        }
        const uint8_t *raw = (const uint8_t *)val.c_str();
        const uint8_t *nonce = raw;
        const uint8_t *receivedProof = raw + 16;

        uint8_t expected[32];
        mbedtls_md_context_t ctx;
        mbedtls_md_init(&ctx);
        mbedtls_md_setup(&ctx, mbedtls_md_info_from_type(MBEDTLS_MD_SHA256), 1);
        mbedtls_md_hmac_starts(&ctx, (const unsigned char *)BUDDY_SHARED_SECRET, strlen(BUDDY_SHARED_SECRET));
        mbedtls_md_hmac_update(&ctx, nonce, 16);
        mbedtls_md_hmac_update(&ctx, (const unsigned char *)BUDDY_ROBOT_ID, strlen(BUDDY_ROBOT_ID));
        mbedtls_md_hmac_finish(&ctx, expected);
        mbedtls_md_free(&ctx);

        uint8_t diff = 0;
        for (int i = 0; i < 32; i++) {
            diff |= (expected[i] ^ receivedProof[i]);
        }

        uint8_t resp[1] = {0x00};
        if (diff == 0) {
            bleAuthenticated = true;
            deriveAesKey32FromSecret(BUDDY_SHARED_SECRET, bleSessionKey32);
            resp[0] = 0x01;
        } else {
            bleAuthenticated = false;
        }
        charPairingChallenge->setValue(resp, 1);
        charPairingChallenge->notify();
    }
};

class BuddyWifiProvisionCallback : public BLECharacteristicCallbacks {
    void onWrite(BLECharacteristic *pChar) override {
        if (!bleAuthenticated) return;
        String val = pChar->getValue();
        // Payload format from Android BleSessionCrypto: [12-byte IV || ciphertext || 16-byte GCM tag]
        if (val.length() <= 12 + 16) return;

        const uint8_t *raw = (const uint8_t *)val.c_str();
        const uint8_t *iv = raw;
        const size_t cipherLen = val.length() - 12 - 16;
        const uint8_t *ciphertext = raw + 12;
        const uint8_t *tag = raw + 12 + cipherLen;

        uint8_t *plain = (uint8_t *)malloc(cipherLen + 1);
        if (!plain) return;

        mbedtls_gcm_context gcm;
        mbedtls_gcm_init(&gcm);
        int rc = mbedtls_gcm_setkey(&gcm, MBEDTLS_CIPHER_ID_AES, bleSessionKey32, 256);
        if (rc == 0) {
            rc = mbedtls_gcm_auth_decrypt(
                &gcm, cipherLen, iv, 12, nullptr, 0, tag, 16, ciphertext, plain
            );
        }
        mbedtls_gcm_free(&gcm);

        if (rc == 0) {
            plain[cipherLen] = '\0';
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
            Serial.printf("[BuddyBridge] Wi-Fi provision GCM decrypt failed rc=%d\n", rc);
        }
        free(plain);
    }
};

class BuddyCommandCharCallback : public BLECharacteristicCallbacks {
    void onWrite(BLECharacteristic *pChar) override {
        String val = pChar->getValue();
        JsonDocument doc;
        if (deserializeJson(doc, val) == DeserializationError::Ok) {
            const char *action = doc["action"] | "";
            if (isAllowlistedAction(action)) {
                onBuddyAllowlistedCommand(action, doc["duration_ms"] | 0, doc["speed"] | 0.0f, strcmp(action, "stop") == 0);
            }
        }
    }
};

void setupBuddyBridgeBle() {
    BLEDevice::init(BUDDY_ROBOT_ID);
    BLEServer *server = BLEDevice::createServer();
    server->setCallbacks(new BuddyServerCallbacks());
    BLEService *service = server->createService(BLEUUID(BUDDY_SERVICE_UUID), 24);

    BLECharacteristic *devInfo = service->createCharacteristic(CHAR_DEVICE_INFO_UUID, BLECharacteristic::PROPERTY_READ);
    String infoJson = String("{\"robot_id\":\"") + BUDDY_ROBOT_ID +
                      "\",\"hw_rev\":\"ESP32-S3-Mini\",\"fw_ver\":\"" + BUDDY_FW_VER + "\",\"wifi_prov\":true}";
    devInfo->setValue(infoJson.c_str());

    charPairingChallenge = service->createCharacteristic(
        CHAR_PAIRING_CHALLENGE_UUID,
        BLECharacteristic::PROPERTY_WRITE | BLECharacteristic::PROPERTY_NOTIFY
    );
    charPairingChallenge->addDescriptor(new BLE2902());
    charPairingChallenge->setCallbacks(new BuddyPairingCallback());

    service->createCharacteristic(CHAR_SESSION_CONTROL_UUID, BLECharacteristic::PROPERTY_WRITE);

    charRobotStatus = service->createCharacteristic(
        CHAR_ROBOT_STATUS_UUID,
        BLECharacteristic::PROPERTY_READ | BLECharacteristic::PROPERTY_NOTIFY
    );
    charRobotStatus->addDescriptor(new BLE2902());
    updateBleStatusCharacteristic();

    BLECharacteristic *cmdChar = service->createCharacteristic(CHAR_COMMAND_UUID, BLECharacteristic::PROPERTY_WRITE);
    cmdChar->setCallbacks(new BuddyCommandCharCallback());

    charEvent = service->createCharacteristic(CHAR_EVENT_UUID, BLECharacteristic::PROPERTY_NOTIFY);
    charEvent->addDescriptor(new BLE2902());

    BLECharacteristic *wifiProv = service->createCharacteristic(CHAR_WIFI_PROVISION_UUID, BLECharacteristic::PROPERTY_WRITE);
    wifiProv->setCallbacks(new BuddyWifiProvisionCallback());

    service->start();
    BLEAdvertising *adv = BLEDevice::getAdvertising();
    adv->addServiceUUID(BUDDY_SERVICE_UUID);
    adv->setScanResponse(true);
    adv->start();
}

void setupBuddyBridgeWs() {
    buddyWs.begin();
    buddyWs.onEvent(handleWsEvent);
    if (WiFi.status() == WL_CONNECTED) {
        if (MDNS.begin(BUDDY_ROBOT_ID)) {
            MDNS.addService("buddy-robot", "tcp", buddyWsPort);
            Serial.printf("[BuddyBridge] mDNS ready: %s.local (_buddy-robot._tcp:%u)\n",
                          BUDDY_ROBOT_ID, buddyWsPort);
        }
    }
}

void loopBuddyBridge() {
    buddyWs.loop();
    if (phoneSessionActive && (millis() - lastPhoneHeartbeatMs > 15000UL)) {
        phoneSessionActive = false;
        robotMicStreaming = false;
        updateBleStatusCharacteristic();
        onBuddyFallbackToEsp32Offline();
    }
}

#if BUDDY_ENABLE_I2S_AUDIO
static void setupBuddyStandaloneI2s() {
    i2s_config_t micCfg = {
        .mode = (i2s_mode_t)(I2S_MODE_MASTER | I2S_MODE_RX),
        .sample_rate = 16000,
        .bits_per_sample = I2S_BITS_PER_SAMPLE_32BIT,
        .channel_format = I2S_CHANNEL_FMT_ONLY_LEFT,
        .communication_format = I2S_COMM_FORMAT_STAND_I2S,
        .intr_alloc_flags = ESP_INTR_FLAG_LEVEL1,
        .dma_buf_count = 6,
        .dma_buf_len = 320,
        .use_apll = false,
        .tx_desc_auto_clear = false,
        .fixed_mclk = 0
    };
    i2s_pin_config_t micPins = {
        .bck_io_num = BUDDY_MIC_SCK_PIN,
        .ws_io_num = BUDDY_MIC_WS_PIN,
        .data_out_num = I2S_PIN_NO_CHANGE,
        .data_in_num = BUDDY_MIC_SD_PIN
    };
    i2s_driver_install(BUDDY_MIC_I2S_PORT, &micCfg, 0, nullptr);
    i2s_set_pin(BUDDY_MIC_I2S_PORT, &micPins);

    i2s_config_t spkCfg = {
        .mode = (i2s_mode_t)(I2S_MODE_MASTER | I2S_MODE_TX),
        .sample_rate = 16000,
        .bits_per_sample = I2S_BITS_PER_SAMPLE_16BIT,
        .channel_format = I2S_CHANNEL_FMT_RIGHT_LEFT,
        .communication_format = I2S_COMM_FORMAT_STAND_I2S,
        .intr_alloc_flags = ESP_INTR_FLAG_LEVEL1,
        .dma_buf_count = 8,
        .dma_buf_len = 320,
        .use_apll = false,
        .tx_desc_auto_clear = true,
        .fixed_mclk = 0
    };
    i2s_pin_config_t spkPins = {
        .bck_io_num = BUDDY_SPK_BCLK_PIN,
        .ws_io_num = BUDDY_SPK_LRC_PIN,
        .data_out_num = BUDDY_SPK_DIN_PIN,
        .data_in_num = I2S_PIN_NO_CHANGE
    };
    i2s_driver_install(BUDDY_SPK_I2S_PORT, &spkCfg, 0, nullptr);
    i2s_set_pin(BUDDY_SPK_I2S_PORT, &spkPins);
}

static void pumpBuddyMicFrame() {
    if (!phoneSessionActive || !robotMicStreaming) return;
    int32_t raw32[320];
    int16_t pcm16[320];
    size_t bytesRead = 0;
    if (i2s_read(BUDDY_MIC_I2S_PORT, raw32, sizeof(raw32), &bytesRead, 0) == ESP_OK && bytesRead > 0) {
        size_t samples = bytesRead / sizeof(int32_t);
        for (size_t i = 0; i < samples; i++) {
            pcm16[i] = (int16_t)(raw32[i] >> 14);
        }
        sendBuddyMicPcm16((const uint8_t *)pcm16, samples * sizeof(int16_t), false);
    }
}
#endif

// --- Stub hooks to wire into your existing Pixel AI Robot sketch ---
void onBuddyAllowlistedCommand(const char *action, int durationMs, float speed, bool isSafetyStop) {
    Serial.printf("[BuddyBridge] Command=%s duration=%d speed=%.2f stop=%d\n", action, durationMs, speed, isSafetyStop);
}

void onBuddyFallbackToEsp32Offline() {
    Serial.println("[BuddyBridge] Phone disconnected -> returning control to ESP32-S3 offline Qwen/Gemini mode");
}

void onBuddySpeakerPcm16(const uint8_t *pcm, size_t len) {
#if BUDDY_ENABLE_I2S_AUDIO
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
        i2s_write(BUDDY_SPK_I2S_PORT, stereo, chunk * 2 * sizeof(int16_t), &written, pdMS_TO_TICKS(50));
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
    Serial.printf("[BuddyBridge] BLE Wi-Fi provisioned SSID=%s port=%d\n", ssid, wsPort);
    buddyPrefs.begin("buddy", false);
    buddyPrefs.putString("ssid", ssid);
    buddyPrefs.putString("psk", psk);
    buddyPrefs.putUShort("ws_port", (uint16_t)wsPort);
    buddyPrefs.end();

    WiFi.mode(WIFI_STA);
    WiFi.begin(ssid, psk);
    unsigned long start = millis();
    while (WiFi.status() != WL_CONNECTED && millis() - start < 15000UL) {
        delay(250);
    }
    if (WiFi.status() == WL_CONNECTED) {
        Serial.printf("[BuddyBridge] Wi-Fi connected IP=%s\n", WiFi.localIP().toString().c_str());
        updateBleStatusCharacteristic();
        setupBuddyBridgeWs();
    }
}

void setup() {
    Serial.begin(115200);
#if BUDDY_ENABLE_I2S_AUDIO
    setupBuddyStandaloneI2s();
#endif
    buddyPrefs.begin("buddy", true);
    String savedSsid = buddyPrefs.getString("ssid", FALLBACK_WIFI_SSID);
    String savedPsk  = buddyPrefs.getString("psk", FALLBACK_WIFI_PASS);
    buddyPrefs.end();

    if (savedSsid.length() > 0) {
        WiFi.mode(WIFI_STA);
        WiFi.begin(savedSsid.c_str(), savedPsk.c_str());
        unsigned long start = millis();
        while (WiFi.status() != WL_CONNECTED && millis() - start < 10000UL) {
            delay(250);
        }
        if (WiFi.status() == WL_CONNECTED) {
            Serial.printf("[BuddyBridge] Wi-Fi connected IP=%s\n", WiFi.localIP().toString().c_str());
        }
    }

    setupBuddyBridgeBle();
    setupBuddyBridgeWs();
}

void loop() {
    loopBuddyBridge();
#if BUDDY_ENABLE_I2S_AUDIO
    pumpBuddyMicFrame();
#endif
}
