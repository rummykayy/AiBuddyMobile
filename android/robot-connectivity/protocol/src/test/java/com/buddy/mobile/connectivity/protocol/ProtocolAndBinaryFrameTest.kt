package com.buddy.mobile.connectivity.protocol

import com.buddy.mobile.core.common.AllowlistedRobotAction
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolAndBinaryFrameTest {

    @Test
    fun envelopeRoundTrip_preservesFields() {
        val payload = ProtocolSerializer.encodePayload(
            RobotCommandPayload(
                action = AllowlistedRobotAction.FORWARD.wireName,
                durationMs = 1500,
                speed = 0.6f,
                priority = "normal"
            )
        )
        val env = BuddyProtocolEnvelope(
            protocolVersion = 1,
            robotId = "buddy-s3-001",
            sessionId = "sess-123",
            messageId = "msg-1",
            sequence = 42L,
            type = BuddyMessageTypes.ROBOT_COMMAND,
            timestamp = 1797100000L,
            payload = payload
        )

        val raw = ProtocolSerializer.encode(env)
        val decoded = ProtocolSerializer.decode(raw)

        assertEquals(env.robotId, decoded.robotId)
        assertEquals(env.sessionId, decoded.sessionId)
        assertEquals(env.messageId, decoded.messageId)
        assertEquals(42L, decoded.sequence)
        assertEquals(BuddyMessageTypes.ROBOT_COMMAND, decoded.type)

        val decodedCmd = ProtocolSerializer.decodePayload<RobotCommandPayload>(decoded.payload)
        assertEquals("forward", decodedCmd.action)
        assertEquals(1500, decodedCmd.durationMs)
    }

    @Test(expected = IllegalArgumentException::class)
    fun robotCommand_rejectsNonAllowlistedAction() {
        RobotCommandPayload(action = "motor_raw_pwm_999")
    }

    @Test
    fun binaryAudioFrame_roundTrip_preservesHeaderAndPcmBytes() {
        val pcm = byteArrayOf(0x01, 0x02, 0x7F, -128, 0x00, 0x55)
        val frame = BinaryAudioFrame(
            flags = BinaryAudioFrame.FLAG_LAST_FRAME,
            streamIdHash = 0x12345678,
            sequence = 999L,
            timestampMs = 45678L,
            audioBytes = pcm
        )

        val encoded = frame.encode()
        assertEquals(BinaryAudioFrame.HEADER_SIZE + pcm.size, encoded.size)

        val decoded = BinaryAudioFrame.decode(encoded)
        assertTrue(decoded.isLastFrame)
        assertFalse(decoded.isOpus)
        assertEquals(0x12345678, decoded.streamIdHash)
        assertEquals(999L, decoded.sequence)
        assertEquals(45678L, decoded.timestampMs)
        assertArrayEquals(pcm, decoded.audioBytes)
    }

    @Test
    fun duplicateMessageGuard_rejectsReplayedMessageIdAndStaleSequence() {
        val guard = DuplicateMessageGuard(maxRememberedIds = 4)
        assertTrue(guard.accept("m1", 1))
        assertFalse(guard.accept("m1", 2)) // duplicate id
        assertFalse(guard.accept("m2", 1)) // stale sequence
        assertTrue(guard.accept("m2", 2))
        assertTrue(guard.accept("m3", 3))
    }
}
