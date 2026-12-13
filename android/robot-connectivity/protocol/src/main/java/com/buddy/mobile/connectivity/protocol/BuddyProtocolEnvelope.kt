package com.buddy.mobile.connectivity.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Versioned Wi-Fi WebSocket protocol envelope shared between Android and ESP32-S3.
 */
@Serializable
data class BuddyProtocolEnvelope(
    @SerialName("protocol_version") val protocolVersion: Int = PROTOCOL_VERSION_V1,
    @SerialName("robot_id") val robotId: String,
    @SerialName("session_id") val sessionId: String,
    @SerialName("message_id") val messageId: String,
    @SerialName("sequence") val sequence: Long,
    @SerialName("type") val type: String,
    @SerialName("timestamp") val timestamp: Long,
    @SerialName("payload") val payload: JsonObject
) {
    companion object {
        const val PROTOCOL_VERSION_V1 = 1
    }
}

object BuddyMessageTypes {
    const val SESSION_START = "session.start"
    const val SESSION_END = "session.end"
    const val AUDIO_START = "audio.start"
    const val AUDIO_CHUNK = "audio.chunk"
    const val AUDIO_END = "audio.end"
    const val TRANSCRIPT_PARTIAL = "transcript.partial"
    const val AI_TOKEN = "ai.token"
    const val AI_RESPONSE = "ai.response"
    const val ROBOT_COMMAND = "robot.command"
    const val ROBOT_ACK = "robot.ack"
    const val ROBOT_STATUS = "robot.status"
    const val ROBOT_ERROR = "robot.error"
    const val CONNECTION_HEARTBEAT = "connection.heartbeat"
}
