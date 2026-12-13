package com.buddy.mobile.core.security

import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Streaming SHA-256 digest and constant-time verification utility for GGUF models and OTA packages.
 */
@Singleton
class Sha256Digest @Inject constructor() {

    fun hashBytes(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance(ALGORITHM).digest(bytes)
        return toHex(digest)
    }

    fun hashString(text: String): String = hashBytes(text.toByteArray(Charsets.UTF_8))

    fun hashStream(inputStream: InputStream): String {
        val md = MessageDigest.getInstance(ALGORITHM)
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        while (true) {
            val read = inputStream.read(buffer)
            if (read <= 0) break
            md.update(buffer, 0, read)
        }
        return toHex(md.digest())
    }

    fun hashFile(file: File): String {
        require(file.exists() && file.isFile) { "File does not exist: ${file.absolutePath}" }
        return FileInputStream(file).use { hashStream(it) }
    }

    fun verifyBytes(bytes: ByteArray, expectedHex: String): Boolean {
        val normalized = normalizeHex(expectedHex) ?: return false
        val actual = hashBytes(bytes)
        return constantTimeEquals(actual, normalized)
    }

    fun verifyFile(file: File, expectedHex: String): Boolean {
        if (!file.exists() || !file.isFile) return false
        val normalized = normalizeHex(expectedHex) ?: return false
        val actual = hashFile(file)
        return constantTimeEquals(actual, normalized)
    }

    private fun normalizeHex(hex: String): String? {
        val cleaned = hex.trim().lowercase()
        if (cleaned.length != SHA256_HEX_LENGTH) return null
        if (!cleaned.all { it in '0'..'9' || it in 'a'..'f' }) return null
        return cleaned
    }

    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.US_ASCII), b.toByteArray(Charsets.US_ASCII))

    private fun toHex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (byte in bytes) {
            val v = byte.toInt() and 0xFF
            append(HEX_CHARS[v ushr 4])
            append(HEX_CHARS[v and 0x0F])
        }
    }

    companion object {
        private const val ALGORITHM = "SHA-256"
        private const val STREAM_BUFFER_BYTES = 64 * 1024
        private const val SHA256_HEX_LENGTH = 64
        private val HEX_CHARS = charArrayOf(
            '0', '1', '2', '3', '4', '5', '6', '7',
            '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
        )
    }
}
