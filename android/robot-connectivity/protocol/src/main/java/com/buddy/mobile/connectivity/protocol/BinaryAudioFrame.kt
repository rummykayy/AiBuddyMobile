package com.buddy.mobile.connectivity.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Compact 16-byte binary header + raw audio payload for WebSocket binary frames.
 * Avoids JSON/base64 overhead for real-time audio streaming.
 *
 * Wire layout (Big Endian, 16 bytes header):
 *  - [0..1]   magic: 0x4244 ("BD")
 *  - [2]      version: 1
 *  - [3]      flags: bit 0 = isLastFrame, bit 1 = opusEncoded (0 = PCM16)
 *  - [4..7]   streamIdHash (32-bit int)
 *  - [8..11]  sequence (32-bit unsigned int stored in Long)
 *  - [12..15] timestampMsDelta (32-bit unsigned int relative ms)
 *  - [16..]   audioBytes
 */
data class BinaryAudioFrame(
    val version: Int = VERSION_1,
    val flags: Int = 0,
    val streamIdHash: Int,
    val sequence: Long,
    val timestampMs: Long,
    val audioBytes: ByteArray
) {
    init {
        require(version == VERSION_1) { "Unsupported binary audio version: $version" }
        require(sequence in 0L..0xFFFFFFFFL) { "Sequence out of uint32 range: $sequence" }
        require(timestampMs in 0L..0xFFFFFFFFL) { "timestampMs out of uint32 range: $timestampMs" }
    }

    val isLastFrame: Boolean get() = (flags and FLAG_LAST_FRAME) != 0
    val isOpus: Boolean get() = (flags and FLAG_OPUS) != 0

    fun encode(): ByteArray {
        val buf = ByteBuffer.allocate(HEADER_SIZE + audioBytes.size).order(ByteOrder.BIG_ENDIAN)
        buf.putShort(MAGIC)
        buf.put(version.toByte())
        buf.put(flags.toByte())
        buf.putInt(streamIdHash)
        buf.putInt((sequence and 0xFFFFFFFFL).toInt())
        buf.putInt((timestampMs and 0xFFFFFFFFL).toInt())
        buf.put(audioBytes)
        return buf.array()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BinaryAudioFrame) return false
        return version == other.version &&
            flags == other.flags &&
            streamIdHash == other.streamIdHash &&
            sequence == other.sequence &&
            timestampMs == other.timestampMs &&
            audioBytes.contentEquals(other.audioBytes)
    }

    override fun hashCode(): Int {
        var result = version
        result = 31 * result + flags
        result = 31 * result + streamIdHash
        result = 31 * result + sequence.hashCode()
        result = 31 * result + timestampMs.hashCode()
        result = 31 * result + audioBytes.contentHashCode()
        return result
    }

    companion object {
        const val MAGIC: Short = 0x4244 // "BD"
        const val HEADER_SIZE: Int = 16
        const val VERSION_1: Int = 1
        const val FLAG_LAST_FRAME: Int = 0x01
        const val FLAG_OPUS: Int = 0x02

        fun decode(bytes: ByteArray): BinaryAudioFrame {
            require(bytes.size >= HEADER_SIZE) {
                "Binary audio frame too short: ${bytes.size} bytes"
            }
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            val magic = buf.short
            require(magic == MAGIC) { "Invalid binary audio magic: $magic" }
            val version = buf.get().toInt() and 0xFF
            require(version == VERSION_1) { "Unsupported binary audio version: $version" }
            val flags = buf.get().toInt() and 0xFF
            val streamIdHash = buf.int
            val sequence = buf.int.toLong() and 0xFFFFFFFFL
            val timestampMs = buf.int.toLong() and 0xFFFFFFFFL
            val payload = ByteArray(bytes.size - HEADER_SIZE)
            buf.get(payload)
            return BinaryAudioFrame(
                version = version,
                flags = flags,
                streamIdHash = streamIdHash,
                sequence = sequence,
                timestampMs = timestampMs,
                audioBytes = payload
            )
        }
    }
}
