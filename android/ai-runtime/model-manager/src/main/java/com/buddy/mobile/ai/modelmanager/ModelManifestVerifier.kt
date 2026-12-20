package com.buddy.mobile.ai.modelmanager

import java.io.File
import java.io.FileInputStream
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

enum class VerificationFailureReason {
    INVALID_SIGNATURE,
    UNSUPPORTED_ALGORITHM,
    FILE_NOT_FOUND,
    FILE_SIZE_MISMATCH,
    SHA256_MISMATCH,
    INVALID_GGUF_HEADER,
    LICENSE_NOT_COMMERCIAL
}

sealed interface ManifestVerificationResult {
    data class Verified(
        val modelId: String,
        val sha256Hex: String,
        val ggufVersion: Int
    ) : ManifestVerificationResult

    data class Failed(
        val reason: VerificationFailureReason,
        val message: String
    ) : ManifestVerificationResult
}

/**
 * Verifies model manifest digital signatures (Ed25519 / ECDSA), SHA-256 digests,
 * commercial licensing, and GGUF binary header magic/version prior to activation.
 */
@Singleton
class ModelManifestVerifier @Inject constructor() {

    fun verify(
        manifest: ModelManifest,
        modelFile: File,
        publicKeyBase64: String,
        requireCommercialLicense: Boolean = true
    ): ManifestVerificationResult {
        if (requireCommercialLicense && !manifest.commercialAllowed) {
            return ManifestVerificationResult.Failed(
                VerificationFailureReason.LICENSE_NOT_COMMERCIAL,
                "Model ${manifest.modelId} (${manifest.licenseId}) is not cleared for commercial use"
            )
        }

        val sigResult = verifySignature(manifest, publicKeyBase64)
        if (sigResult != null) return sigResult

        if (!modelFile.exists() || !modelFile.isFile || !modelFile.canRead()) {
            return ManifestVerificationResult.Failed(
                VerificationFailureReason.FILE_NOT_FOUND,
                "Model file missing or unreadable: ${modelFile.absolutePath}"
            )
        }

        if (modelFile.length() != manifest.fileSizeBytes) {
            return ManifestVerificationResult.Failed(
                VerificationFailureReason.FILE_SIZE_MISMATCH,
                "File size ${modelFile.length()} does not match manifest ${manifest.fileSizeBytes}"
            )
        }

        val ggufVersion = readGgufVersion(modelFile)
            ?: return ManifestVerificationResult.Failed(
                VerificationFailureReason.INVALID_GGUF_HEADER,
                "File does not begin with a valid GGUF magic header and supported version (1..3)"
            )

        val actualShaBytes = computeSha256(modelFile)
        val expectedShaBytes = hexToBytes(manifest.sha256)
            ?: return ManifestVerificationResult.Failed(
                VerificationFailureReason.SHA256_MISMATCH,
                "Invalid manifest SHA-256 hex format"
            )

        if (!MessageDigest.isEqual(actualShaBytes, expectedShaBytes)) {
            return ManifestVerificationResult.Failed(
                VerificationFailureReason.SHA256_MISMATCH,
                "SHA-256 mismatch for ${manifest.fileName}"
            )
        }

        return ManifestVerificationResult.Verified(
            modelId = manifest.modelId,
            sha256Hex = bytesToHex(actualShaBytes),
            ggufVersion = ggufVersion
        )
    }

    fun verifySignature(manifest: ModelManifest, publicKeyBase64: String): ManifestVerificationResult.Failed? {
        val (keyAlg, sigAlg) = when (manifest.signatureAlgorithm.trim().lowercase()) {
            "ed25519" -> "Ed25519" to "Ed25519"
            "ecdsa", "sha256withecdsa", "ecdsa-p256" -> "EC" to "SHA256withECDSA"
            else -> return ManifestVerificationResult.Failed(
                VerificationFailureReason.UNSUPPORTED_ALGORITHM,
                "Unsupported signature algorithm: ${manifest.signatureAlgorithm}"
            )
        }

        if (publicKeyBase64.isBlank() || manifest.signatureBase64.isBlank()) {
            return ManifestVerificationResult.Failed(
                VerificationFailureReason.INVALID_SIGNATURE,
                "Missing public key or signature for ${manifest.modelId}"
            )
        }

        val valid = runCatching {
            val rawOrSpkiKey = Base64.getDecoder().decode(publicKeyBase64.trim())
            val keyBytes = if (keyAlg == "Ed25519" && rawOrSpkiKey.size == 32) {
                ED25519_SPKI_PREFIX + rawOrSpkiKey
            } else {
                rawOrSpkiKey
            }
            val sigBytes = Base64.getDecoder().decode(manifest.signatureBase64.trim())
            val publicKey = KeyFactory.getInstance(keyAlg).generatePublic(X509EncodedKeySpec(keyBytes))
            val verifier = Signature.getInstance(sigAlg)
            verifier.initVerify(publicKey)
            verifier.update(manifest.effectiveSigningPayload())
            verifier.verify(sigBytes)
        }.getOrDefault(false)

        return if (!valid) {
            ManifestVerificationResult.Failed(
                VerificationFailureReason.INVALID_SIGNATURE,
                "Manifest signature verification failed for ${manifest.modelId}"
            )
        } else {
            null
        }
    }

    fun readGgufVersion(modelFile: File): Int? {
        if (!modelFile.exists() || modelFile.length() < GGUF_HEADER_MIN_BYTES) return null
        val header = ByteArray(GGUF_HEADER_MIN_BYTES)
        FileInputStream(modelFile).use { input ->
            var offset = 0
            while (offset < header.size) {
                val read = input.read(header, offset, header.size - offset)
                if (read <= 0) return null
                offset += read
            }
        }
        if (header[0] != GGUF_MAGIC[0] ||
            header[1] != GGUF_MAGIC[1] ||
            header[2] != GGUF_MAGIC[2] ||
            header[3] != GGUF_MAGIC[3]
        ) {
            return null
        }
        val version = (header[4].toInt() and 0xFF) or
            ((header[5].toInt() and 0xFF) shl 8) or
            ((header[6].toInt() and 0xFF) shl 16) or
            ((header[7].toInt() and 0xFF) shl 24)
        return if (version in SUPPORTED_GGUF_VERSIONS) version else null
    }

    fun computeSha256Hex(file: File): String = bytesToHex(computeSha256(file))

    private fun computeSha256(file: File): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(IO_BUFFER_SIZE)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest()
    }

    private fun hexToBytes(hex: String): ByteArray? {
        val clean = hex.trim()
        if (clean.length != 64 || clean.length % 2 != 0) return null
        return runCatching {
            ByteArray(clean.length / 2) { idx ->
                clean.substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
            }
        }.getOrNull()
    }

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    private companion object {
        val GGUF_MAGIC = byteArrayOf('G'.code.toByte(), 'G'.code.toByte(), 'U'.code.toByte(), 'F'.code.toByte())
        val ED25519_SPKI_PREFIX = byteArrayOf(
            0x30, 0x2A, 0x30, 0x05, 0x06, 0x03, 0x2B, 0x65, 0x70, 0x03, 0x21, 0x00
        )
        const val GGUF_HEADER_MIN_BYTES = 8
        val SUPPORTED_GGUF_VERSIONS = 1..3
        const val IO_BUFFER_SIZE = 64 * 1024
    }
}
