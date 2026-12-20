package com.buddy.mobile.connectivity.protocol

import com.buddy.mobile.core.common.AllowlistedRobotAction
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

/**
 * Strongly-typed payloads for Buddy Wi-Fi WebSocket protocol messages.
 */
@Serializable
data class SessionStartPayload(
    @SerialName("supported_versions") val supportedVersions: List<Int> = listOf(BuddyProtocolEnvelope.PROTOCOL_VERSION_V1),
    @SerialName("client_id") val clientId: String,
    @SerialName("auth_token") val authToken: String,
    @SerialName("ai_host_mode") val aiHostMode: String = "android_primary"
)

@Serializable
data class SessionEndPayload(
    @SerialName("reason") val reason: String,
    @SerialName("fallback_to_esp32_local") val fallbackToEsp32Local: Boolean = true
)

@Serializable
data class AudioStartPayload(
    @SerialName("stream_id") val streamId: String,
    @SerialName("codec") val codec: String = "pcm_s16le",
    @SerialName("sample_rate_hz") val sampleRateHz: Int = 16000,
    @SerialName("channels") val channels: Int = 1,
    @SerialName("frame_duration_ms") val frameDurationMs: Int = 20,
    @SerialName("direction") val direction: String // "robot_to_phone" | "phone_to_robot"
)

@Serializable
data class AudioEndPayload(
    @SerialName("stream_id") val streamId: String,
    @SerialName("reason") val reason: String = "completed"
)

@Serializable
data class RobotCommandPayload(
    @SerialName("action") val action: String,
    @SerialName("duration_ms") val durationMs: Int = 0,
    @SerialName("speed") val speed: Float = 0.0f,
    @SerialName("priority") val priority: String = "normal" // "safety" | "normal"
) {
    init {
        val valid = AllowlistedRobotAction.entries.any { it.wireName == action }
        require(valid) { "Action '$action' is not in AllowlistedRobotAction" }
        require(durationMs >= 0) { "durationMs must be non-negative" }
        require(speed in 0.0f..1.0f) { "speed must be in [0.0, 1.0]" }
    }
}

@Serializable
data class RobotAckPayload(
    @SerialName("acked_message_id") val ackedMessageId: String,
    @SerialName("acked_sequence") val ackedSequence: Long,
    @SerialName("status") val status: String = "ok",
    @SerialName("detail") val detail: String? = null
)

@Serializable
data class RobotStatusPayload(
    @SerialName("battery_percent") val batteryPercent: Int? = null,
    @SerialName("wifi_rssi") val wifiRssi: Int? = null,
    @SerialName("ai_mode") val aiMode: String,
    @SerialName("firmware_version") val firmwareVersion: String,
    @SerialName("safety_stop_active") val safetyStopActive: Boolean = false,
    @SerialName("supported_audio_codecs") val supportedAudioCodecs: List<String> = listOf("pcm_s16le")
)

@Serializable
data class RobotErrorPayload(
    @SerialName("code") val code: String,
    @SerialName("message") val message: String,
    @SerialName("recoverable") val recoverable: Boolean = true
)

@Serializable
data class HeartbeatPayload(
    @SerialName("uptime_ms") val uptimeMs: Long,
    @SerialName("free_heap_bytes") val freeHeapBytes: Long? = null,
    @SerialName("wifi_rssi") val wifiRssi: Int? = null,
    @SerialName("safety_stop") val safetyStop: Boolean? = null,
    @SerialName("motor_pwm_ready") val motorPwmReady: Boolean? = null
)

@Serializable
data class AiResponsePayload(
    @SerialName("text") val text: String,
    @SerialName("source") val source: String, // "local_qwen" | "gemini_live" | "esp32_offline"
    @SerialName("is_final") val isFinal: Boolean = true
)

/**
 * Validated serializer for BuddyProtocolEnvelope.
 */
object ProtocolSerializer {
    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    fun encode(envelope: BuddyProtocolEnvelope): String {
        validateEnvelope(envelope)
        return json.encodeToString(envelope)
    }

    fun decode(rawJson: String): BuddyProtocolEnvelope {
        val envelope = json.decodeFromString<BuddyProtocolEnvelope>(rawJson)
        validateEnvelope(envelope)
        return envelope
    }

    inline fun <reified T> encodePayload(payload: T): JsonObject =
        json.encodeToJsonElement(payload).jsonObject

    inline fun <reified T> decodePayload(payload: JsonElement): T =
        json.decodeFromJsonElement(payload)

    fun validateEnvelope(envelope: BuddyProtocolEnvelope) {
        require(envelope.protocolVersion == BuddyProtocolEnvelope.PROTOCOL_VERSION_V1) {
            "Unsupported protocol_version: ${envelope.protocolVersion}"
        }
        require(envelope.robotId.isNotBlank()) { "robot_id must not be blank" }
        require(envelope.sessionId.isNotBlank()) { "session_id must not be blank" }
        require(envelope.messageId.isNotBlank()) { "message_id must not be blank" }
        require(envelope.sequence >= 0) { "sequence must be non-negative" }
        require(envelope.type.isNotBlank()) { "type must not be blank" }
        require(envelope.timestamp > 0) { "timestamp must be positive" }
    }
}
