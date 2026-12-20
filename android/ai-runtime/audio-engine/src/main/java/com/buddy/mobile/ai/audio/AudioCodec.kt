package com.buddy.mobile.ai.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import com.buddy.mobile.connectivity.protocol.BinaryAudioFrame
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Audio frame codec abstraction supporting raw PCM16 (`flags = 0`) and
 * low-bandwidth Opus (`BinaryAudioFrame.FLAG_OPUS = 0x02`) over Wi-Fi WebSocket.
 */
interface BuddyAudioCodec {
    val codecName: String
    val frameFlag: Int
    val isAvailable: Boolean

    fun encodeFrame(pcm16Bytes: ByteArray, sampleRateHz: Int, channels: Int): ByteArray?
    fun decodeFrame(encodedBytes: ByteArray, sampleRateHz: Int, channels: Int): ByteArray?
    fun release() {}
}

object Pcm16AudioCodec : BuddyAudioCodec {
    override val codecName: String = "pcm_s16le"
    override val frameFlag: Int = 0
    override val isAvailable: Boolean = true

    override fun encodeFrame(pcm16Bytes: ByteArray, sampleRateHz: Int, channels: Int): ByteArray = pcm16Bytes
    override fun decodeFrame(encodedBytes: ByteArray, sampleRateHz: Int, channels: Int): ByteArray = encodedBytes
}

/**
 * Low-bandwidth (~24-32 kbps) Opus frame codec backed by Android's platform `MediaCodec` (`audio/opus`, API 29+).
 * Gracefully reports `isAvailable = false` on JVM unit tests or devices without an Opus codec,
 * allowing [AudioPipeline] to fall back automatically to raw PCM16.
 */
class AndroidMediaCodecOpusCodec(
    private val bitrateBps: Int = DEFAULT_OPUS_BITRATE_BPS
) : BuddyAudioCodec {

    override val codecName: String = "opus"
    override val frameFlag: Int = BinaryAudioFrame.FLAG_OPUS

    private val lock = Any()
    private var encoder: MediaCodec? = null
    private var decoder: MediaCodec? = null
    private var configuredRate = 0
    private var configuredChannels = 0
    private var presentationUs = 0L

    override val isAvailable: Boolean by lazy {
        runCatching {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            val hasEnc = list.codecInfos.any { info ->
                info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_AUDIO_OPUS, true) }
            }
            val hasDec = list.codecInfos.any { info ->
                !info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_AUDIO_OPUS, true) }
            }
            hasEnc && hasDec
        }.getOrDefault(false)
    }

    override fun encodeFrame(pcm16Bytes: ByteArray, sampleRateHz: Int, channels: Int): ByteArray? {
        if (!isAvailable || pcm16Bytes.isEmpty()) return null
        return synchronized(lock) {
            runCatching {
                val enc = ensureEncoder(sampleRateHz, channels) ?: return@runCatching null
                val inIdx = enc.dequeueInputBuffer(CODEC_TIMEOUT_US)
                if (inIdx < 0) return@runCatching null
                val inBuf = enc.getInputBuffer(inIdx) ?: return@runCatching null
                inBuf.clear()
                inBuf.put(pcm16Bytes, 0, minOf(pcm16Bytes.size, inBuf.remaining()))
                val frameDurationUs = (pcm16Bytes.size.toLong() * 1_000_000L) / (sampleRateHz * channels * 2L).coerceAtLeast(1L)
                enc.queueInputBuffer(inIdx, 0, pcm16Bytes.size, presentationUs, 0)
                presentationUs += frameDurationUs

                val info = MediaCodec.BufferInfo()
                var outIdx = enc.dequeueOutputBuffer(info, CODEC_TIMEOUT_US)
                while (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED || outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    outIdx = enc.dequeueOutputBuffer(info, CODEC_TIMEOUT_US)
                }
                if (outIdx >= 0) {
                    val outBuf = enc.getOutputBuffer(outIdx)
                    val packet = if (outBuf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        ByteArray(info.size).also {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            outBuf.get(it)
                        }
                    } else null
                    enc.releaseOutputBuffer(outIdx, false)
                    packet
                } else {
                    null
                }
            }.getOrNull()
        }
    }

    override fun decodeFrame(encodedBytes: ByteArray, sampleRateHz: Int, channels: Int): ByteArray? {
        if (!isAvailable || encodedBytes.isEmpty()) return null
        return synchronized(lock) {
            runCatching {
                val dec = ensureDecoder(sampleRateHz, channels) ?: return@runCatching null
                val inIdx = dec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                if (inIdx < 0) return@runCatching null
                val inBuf = dec.getInputBuffer(inIdx) ?: return@runCatching null
                inBuf.clear()
                inBuf.put(encodedBytes, 0, minOf(encodedBytes.size, inBuf.remaining()))
                dec.queueInputBuffer(inIdx, 0, encodedBytes.size, presentationUs, 0)
                presentationUs += 20_000L

                val info = MediaCodec.BufferInfo()
                var outIdx = dec.dequeueOutputBuffer(info, CODEC_TIMEOUT_US)
                while (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    outIdx = dec.dequeueOutputBuffer(info, CODEC_TIMEOUT_US)
                }
                if (outIdx >= 0) {
                    val outBuf = dec.getOutputBuffer(outIdx)
                    val pcm = if (outBuf != null && info.size > 0) {
                        ByteArray(info.size).also {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            outBuf.get(it)
                        }
                    } else null
                    dec.releaseOutputBuffer(outIdx, false)
                    pcm
                } else {
                    null
                }
            }.getOrNull()
        }
    }

    override fun release() {
        synchronized(lock) {
            runCatching { encoder?.stop(); encoder?.release() }
            runCatching { decoder?.stop(); decoder?.release() }
            encoder = null
            decoder = null
            configuredRate = 0
            configuredChannels = 0
        }
    }

    private fun ensureEncoder(sampleRateHz: Int, channels: Int): MediaCodec? {
        if (encoder != null && configuredRate == sampleRateHz && configuredChannels == channels) {
            return encoder
        }
        runCatching { encoder?.stop(); encoder?.release() }
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, sampleRateHz, channels).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_COMPLEXITY, 5)
            setInteger(MediaFormat.KEY_PCM_ENCODING, android.media.AudioFormat.ENCODING_PCM_16BIT)
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        }
        return MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).apply {
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }.also {
            encoder = it
            configuredRate = sampleRateHz
            configuredChannels = channels
        }
    }

    private fun ensureDecoder(sampleRateHz: Int, channels: Int): MediaCodec? {
        if (decoder != null && configuredRate == sampleRateHz && configuredChannels == channels) {
            return decoder
        }
        runCatching { decoder?.stop(); decoder?.release() }
        val opusHead = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("OpusHead".toByteArray(Charsets.US_ASCII))
            put(1.toByte()) // version
            put(channels.toByte())
            putShort(0) // pre-skip
            putInt(sampleRateHz)
            putShort(0) // output gain
            put(0.toByte()) // channel mapping family
        }.array()
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, sampleRateHz, channels).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(opusHead))
        }
        return MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).apply {
            configure(format, null, null, 0)
            start()
        }.also {
            decoder = it
            configuredRate = sampleRateHz
            configuredChannels = channels
        }
    }

    companion object {
        const val DEFAULT_OPUS_BITRATE_BPS = 28_000
        private const val CODEC_TIMEOUT_US = 8_000L
    }
}
