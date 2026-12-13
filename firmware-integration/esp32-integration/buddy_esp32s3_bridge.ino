/*
 * Buddy Mobile AI — Additive ESP32-S3 Bridge Sketch (Reference / Integration)
 *
 * IMPORTANT:
 * - Do NOT erase your working Pixel AI Robot / offline Qwen / Gemini / SAM
 *   firmware without keeping a backup.
 * - Merge the BLE GATT service + Wi-Fi WebSocket handler below into your
 *   existing ESP32-S3 sketch so Android acts as the primary AI host while
 *   your existing offline Qwen/Gemini mode runs whenever Android disconnects.
 * - Pin assignments are intentionally NOT hardcoded here; wire your motor
 *   safety, I2S mic, and I2S speaker callbacks to your existing board pins.
 */

#include <WiFi.h>
#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLEUtils.h>
#include <BLE2902.h>
#include <ArduinoJson.h>      // ArduinoJson 7.x
#include <WebSocketsServer.h> // Links2004/arduinoWebSockets

// Central Buddy BLE UUIDs (must match Android BuddyBleUuids.kt)
#define BUDDY_SERVICE_UUID          "b0dd1000-7a3e-4c19-9b4a-1e8f2c000000"
#define CHAR_DEVICE_INFO_UUID       "b0dd1001-7a3e-4c19-9b4a-1e8f2c000000"
#define CHAR_PAIRING_CHALLENGE_UUID "b0dd1002-7a3e-4c19-9b4a-1e8f2c000000"
#define CHAR_SESSION_CONTROL_UUID   "b0dd1003-7a3e-4c19-9b4a-1e8f2c000000"
#define CHAR_ROBOT_STATUS_UUID      "b0dd1004-7a3e-4c19-9b4a-1e8f2c000000"
#define CHAR_COMMAND_UUID           "b0dd1005-7a3e-4c19-9b4a-1e8f2c000000"
#define CHAR_EVENT_UUID             "b0dd1006-7a3e-4c19-9b4a-1e8f2c000000"
#define CHAR_WIFI_PROVISION_UUID    "b0dd1007-7a3e-4c19-9b4a-1e8f2c000000"

static const char *BUDDY_ROBOT_ID = "buddy-esp32s3-01";
static const char *BUDDY_FW_VER   = "0.1.0-bridge";

WebSocketsServer buddyWs(8765);
bool phoneSessionActive = false;
uint8_t activePhoneClientNum = 0;
bool robotMicStreaming = false;
uint32_t micFrameSeq = 0;
uint32_t micStreamIdHash = 0x42444D49; // "BDMI"
unsigned long micStreamStartMs = 0;
unsigned long lastPhoneHeartbeatMs = 0;
uint32_t outboundSeq = 1;

// Forward declarations — connect these to your existing Pixel AI Robot handlers
void onBuddyAllowlistedCommand(const char *action, int durationMs, float speed, bool isSafetyStop);
void onBuddyFallbackToEsp32Offline();
void onBuddySpeakerPcm16(const uint8_t *pcm, size_t len);
void onBuddyAudioStart(const char *streamId, const char *direction, int sampleRateHz, int channels);
void onBuddyAudioEnd(const char *streamId, const char *reason);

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
    BLEService *service = server->createService(BUDDY_SERVICE_UUID);

    BLECharacteristic *devInfo = service->createCharacteristic(CHAR_DEVICE_INFO_UUID, BLECharacteristic::PROPERTY_READ);
    devInfo->setValue("{\"robot_id\":\"buddy-esp32s3-01\",\"hw_rev\":\"ESP32-S3\",\"fw_ver\":\"0.1.0-bridge\",\"wifi_prov\":true}");

    BLECharacteristic *cmdChar = service->createCharacteristic(CHAR_COMMAND_UUID, BLECharacteristic::PROPERTY_WRITE);
    cmdChar->setCallbacks(new BuddyCommandCharCallback());

    BLECharacteristic *statusChar = service->createCharacteristic(CHAR_ROBOT_STATUS_UUID, BLECharacteristic::PROPERTY_READ | BLECharacteristic::PROPERTY_NOTIFY);
    statusChar->addDescriptor(new BLE2902());

    service->start();
    BLEAdvertising *adv = BLEDevice::getAdvertising();
    adv->addServiceUUID(BUDDY_SERVICE_UUID);
    adv->start();
}

void setupBuddyBridgeWs() {
    buddyWs.begin();
    buddyWs.onEvent(handleWsEvent);
}

void loopBuddyBridge() {
    buddyWs.loop();
    if (phoneSessionActive && (millis() - lastPhoneHeartbeatMs > 15000UL)) {
        phoneSessionActive = false;
        robotMicStreaming = false;
        onBuddyFallbackToEsp32Offline();
    }
}

// --- Stub hooks to wire into your existing Pixel AI Robot sketch ---
void onBuddyAllowlistedCommand(const char *action, int durationMs, float speed, bool isSafetyStop) {
    Serial.printf("[BuddyBridge] Command=%s duration=%d speed=%.2f stop=%d\n", action, durationMs, speed, isSafetyStop);
}

void onBuddyFallbackToEsp32Offline() {
    Serial.println("[BuddyBridge] Phone disconnected -> returning control to ESP32-S3 offline Qwen/Gemini mode");
}

void onBuddySpeakerPcm16(const uint8_t *pcm, size_t len) {
    (void)pcm;
    (void)len;
}

void onBuddyAudioStart(const char *streamId, const char *direction, int sampleRateHz, int channels) {
    Serial.printf("[BuddyBridge] audio.start stream=%s dir=%s rate=%d ch=%d\n",
                  streamId, direction, sampleRateHz, channels);
}

void onBuddyAudioEnd(const char *streamId, const char *reason) {
    Serial.printf("[BuddyBridge] audio.end stream=%s reason=%s\n", streamId, reason);
}

void setup() {
    Serial.begin(115200);
    // Connect Wi-Fi in your existing sketch before calling setupBuddyBridgeWs()
    setupBuddyBridgeBle();
    setupBuddyBridgeWs();
}

void loop() {
    loopBuddyBridge();
}
