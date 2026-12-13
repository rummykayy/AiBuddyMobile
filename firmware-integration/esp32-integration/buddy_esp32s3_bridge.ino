/*
 * Buddy Mobile AI — ESP32-S3 Mini Bridge Sketch (BLE + Wi-Fi Provisioning + mDNS + WebSocket Audio)
 *
 * Defaults match the wired ESP32-S3-Mini / N16R8 robot pinout:
 *   INMP441 Mic  (I2S0 RX): SCK=GPIO4, WS=GPIO5, SD=GPIO6
 *   MAX98357A Spk(I2S1 TX): BCLK=GPIO7, LRC=GPIO10, DIN=GPIO11
 *   SG90 Servos  (LEDC)   : Pan=GPIO1, Tilt=GPIO2
 *   BOOT Button           : GPIO0 (toggles robot mic streaming when phone is connected)
 *
 * Required Arduino Core & Libraries:
 *   - Espressif ESP32 Arduino Core 4.0.x (WiFi, BLE, ESPmDNS, Preferences, mbedtls, driver/i2s_std.h)
 *   - ArduinoJson 7.x (Benoit Blanchon)
 *   - WebSocketsServer (Links2004/arduinoWebSockets)
 */

#include <WiFi.h>
#include <esp_wifi.h>
#include <ESPmDNS.h>
#include <Preferences.h>
#include <BLE.h>
#include <ArduinoJson.h>      // ArduinoJson 7.x
#include <WebSocketsServer.h> // Links2004/arduinoWebSockets
#include <psa/crypto.h>

// Set to 1 for standalone ESP32-S3 I2S mic/speaker + servo driver.
// Set to 0 when merging into an existing sketch that already owns I2S0 / I2S1.
#define BUDDY_ENABLE_I2S_AUDIO 1
#define BUDDY_ENABLE_SERVOS    1

#if BUDDY_ENABLE_I2S_AUDIO
#include <driver/i2s_std.h>
#define BUDDY_MIC_I2S_PORT   I2S_NUM_0
#define BUDDY_MIC_SCK_PIN    ((gpio_num_t)4)
#define BUDDY_MIC_WS_PIN     ((gpio_num_t)5)
#define BUDDY_MIC_SD_PIN     ((gpio_num_t)6)

#define BUDDY_SPK_I2S_PORT   I2S_NUM_1
#define BUDDY_SPK_BCLK_PIN   ((gpio_num_t)7)
#define BUDDY_SPK_LRC_PIN    ((gpio_num_t)10)
#define BUDDY_SPK_DIN_PIN    ((gpio_num_t)11)
#endif

#if BUDDY_ENABLE_SERVOS
#define BUDDY_SERVO_PAN_PIN  1
#define BUDDY_SERVO_TILT_PIN 2
#endif

#define BUDDY_BOOT_BTN_PIN   0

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
static const char *BUDDY_FW_VER        = "0.1.0-bridge";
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

// Forward declarations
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
                    updateBleStatusCharacteristic();
                    // Pause BLE advertising during active Wi-Fi WebSocket session to prevent 2.4 GHz radio stalls.
                    if (bleServerReady) {
                        buddyBleServer.advertiseOnDisconnect(false);
                        BLE.stopAdvertising();
                    }
                    Serial.printf("[BuddyBridge] Phone session active (session=%s)\n", sessionId);
                }
                JsonDocument status;
                status["battery_percent"] = 100;
                status["wifi_rssi"] = WiFi.RSSI();
                status["ai_mode"] = "android_primary";
                status["firmware_version"] = BUDDY_FW_VER;
                status["safety_stop_active"] = false;
                sendEnvelope(num, sessionId, "robot.status", status);
            } else if (strcmp(msgType, "session.end") == 0) {
                if (num == activePhoneClientNum) {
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
                      "\",\"hw_rev\":\"ESP32-S3-Mini\",\"fw_ver\":\"" + BUDDY_FW_VER + "\",\"wifi_prov\":true}";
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
            Serial.println("[BuddyBridge] INMP441 I2S0 RX initialized at 16 kHz (stereo L/R auto)");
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
            Serial.println("[BuddyBridge] MAX98357A I2S1 TX initialized at 16 kHz");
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

static void handleBootButtonAndSerial() {
    static bool lastBtn = HIGH;
    static unsigned long lastDebounceMs = 0;
    bool btn = digitalRead(BUDDY_BOOT_BTN_PIN);
    if (btn == LOW && lastBtn == HIGH && (millis() - lastDebounceMs > 300UL)) {
        lastDebounceMs = millis();
        if (phoneSessionActive) {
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
            Serial.printf("[BuddyBridge] ID=%s WiFi=%s IP=%s WS=ws://%s:%u Session=%d Mic=%d Heap=%u PSRAM=%u\n",
                          BUDDY_ROBOT_ID,
                          WiFi.status() == WL_CONNECTED ? "connected" : "disconnected",
                          WiFi.localIP().toString().c_str(),
                          WiFi.localIP().toString().c_str(),
                          buddyWsPort,
                          phoneSessionActive,
                          robotMicStreaming,
                          ESP.getFreeHeap(),
                          ESP.getFreePsram());
        } else if (cmd == "scan") {
            WiFi.disconnect(false);
            delay(100);
            int n = WiFi.scanNetworks();
            Serial.printf("[BuddyBridge] Found %d Wi-Fi networks:\n", n);
            for (int i = 0; i < n; i++) {
                Serial.printf("  %d: %s (%d dBm)\n", i + 1, WiFi.SSID(i).c_str(), WiFi.RSSI(i));
            }
        } else if (cmd == "mic") {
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
    buddyWs.loop();
    startMdnsIfConnected();
    if (speakerStreamActive && (millis() - lastSpeakerAudioMs > 600UL)) {
        speakerStreamActive = false;
    }
    if (phoneSessionActive && (millis() - lastPhoneHeartbeatMs > 15000UL)) {
        phoneSessionActive = false;
        robotMicStreaming = false;
        speakerStreamActive = false;
        updateBleStatusCharacteristic();
        onBuddyFallbackToEsp32Offline();
    }
    handleBootButtonAndSerial();
}

// --- Hardware action & audio callbacks ---
void onBuddyAllowlistedCommand(const char *action, int durationMs, float speed, bool isSafetyStop) {
    Serial.printf("[BuddyBridge] Command=%s duration=%d speed=%.2f stop=%d\n", action, durationMs, speed, isSafetyStop);
#if BUDDY_ENABLE_SERVOS
    if (isSafetyStop || strcmp(action, "idle") == 0) {
        panAngleDeg = 90;
        tiltAngleDeg = 90;
        writeServoAngle(BUDDY_SERVO_PAN_PIN, panAngleDeg);
        writeServoAngle(BUDDY_SERVO_TILT_PIN, tiltAngleDeg);
    } else if (strcmp(action, "turn_left") == 0) {
        panAngleDeg = min(150, panAngleDeg + 25);
        writeServoAngle(BUDDY_SERVO_PAN_PIN, panAngleDeg);
    } else if (strcmp(action, "turn_right") == 0) {
        panAngleDeg = max(30, panAngleDeg - 25);
        writeServoAngle(BUDDY_SERVO_PAN_PIN, panAngleDeg);
    } else if (strcmp(action, "nod") == 0 || strcmp(action, "forward") == 0) {
        writeServoAngle(BUDDY_SERVO_TILT_PIN, 70);
        delay(150);
        writeServoAngle(BUDDY_SERVO_TILT_PIN, 105);
        delay(150);
        writeServoAngle(BUDDY_SERVO_TILT_PIN, 90);
    } else if (strcmp(action, "shake_head") == 0 || strcmp(action, "backward") == 0) {
        writeServoAngle(BUDDY_SERVO_PAN_PIN, 65);
        delay(140);
        writeServoAngle(BUDDY_SERVO_PAN_PIN, 115);
        delay(140);
        writeServoAngle(BUDDY_SERVO_PAN_PIN, 90);
    }
#endif
}

void onBuddyFallbackToEsp32Offline() {
    Serial.println("[BuddyBridge] Phone disconnected -> standby/offline mode");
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
        updateBleStatusCharacteristic();
        setupBuddyBridgeWs();
    }
}

void setup() {
    Serial.begin(115200);
    delay(400);
    pinMode(BUDDY_BOOT_BTN_PIN, INPUT_PULLUP);

    Serial.println("========================================");
    Serial.println("  Buddy Mobile AI - ESP32-S3-Mini Bridge");
    Serial.println("========================================");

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
    } else {
        Serial.println("[BuddyBridge] Wi-Fi not connected yet; pair via BLE to provision or send 'wifi <ssid> <pass>'");
    }

    setupBuddyBridgeBle();
    setupBuddyBridgeWs();
    Serial.println("[BuddyBridge] BLE & WebSocket ready.");
}

void loop() {
    loopBuddyBridge();
#if BUDDY_ENABLE_I2S_AUDIO
    pumpBuddyMicFrame();
#endif
}
