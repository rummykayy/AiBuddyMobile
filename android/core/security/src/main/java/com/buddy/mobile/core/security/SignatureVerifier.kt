package com.buddy.mobile.core.security

import java.io.File
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Supported asymmetric signature algorithms for signed model manifests and ESP32 OTA metadata.
 */
enum class SignatureAlgorithm(val jcaSignatureAlgorithm: String, val keyFactoryAlgorithm: String) {
    ED25519("Ed25519", "Ed25519"),
    ECDSA_P256("SHA256withECDSA", "EC");

    companion object {
        fun fromWireName(value: String): SignatureAlgorithm? = when (value.trim().lowercase()) {
            "ed25519" -> ED25519
            "ecdsa_p256", "ecdsa-p256", "sha256withecdsa", "p256" -> ECDSA_P256
            else -> null
        }
    }
}

data class ManifestVerificationResult(
    val isValid: Boolean,
    val signatureValid: Boolean,
    val sha256Valid: Boolean?,
    val failureReason: String? = null
)

/**
 * Verifies Ed25519 and ECDSA P-256 signatures over signed model manifests and OTA metadata,
 * optionally chaining streaming SHA-256 artifact verification.
 */
@Singleton
class SignatureVerifier @Inject constructor(
    private val sha256Digest: Sha256Digest
) {

    fun verifySignature(
        payload: ByteArray,
        signatureBase64: String,
        publicKeyBase64: String,
        algorithm: SignatureAlgorithm
    ): Boolean {
        if (payload.isEmpty() || signatureBase64.isBlank() || publicKeyBase64.isBlank()) {
            return false
        }
        return runCatching {
            val publicKey = decodePublicKey(publicKeyBase64, algorithm)
            val signatureBytes = decodeBase64Flexible(signatureBase64)
            val verifier = Signature.getInstance(algorithm.jcaSignatureAlgorithm)
            verifier.initVerify(publicKey)
            verifier.update(payload)
            verifier.verify(signatureBytes)
        }.getOrDefault(false)
    }

    fun verifyManifest(
        canonicalPayload: ByteArray,
        signatureBase64: String,
        publicKeyBase64: String,
        algorithm: SignatureAlgorithm,
        expectedSha256Hex: String? = null,
        artifactFile: File? = null
    ): ManifestVerificationResult {
        val signatureOk = verifySignature(
            payload = canonicalPayload,
            signatureBase64 = signatureBase64,
            publicKeyBase64 = publicKeyBase64,
            algorithm = algorithm
        )
        if (!signatureOk) {
            return ManifestVerificationResult(
                isValid = false,
                signatureValid = false,
                sha256Valid = null,
                failureReason = "Manifest signature verification failed"
            )
        }

        if (expectedSha256Hex != null && artifactFile != null) {
            val shaOk = sha256Digest.verifyFile(artifactFile, expectedSha256Hex)
            return if (shaOk) {
                ManifestVerificationResult(
                    isValid = true,
                    signatureValid = true,
                    sha256Valid = true
                )
            } else {
                ManifestVerificationResult(
                    isValid = false,
                    signatureValid = true,
                    sha256Valid = false,
                    failureReason = "Artifact SHA-256 digest mismatch"
                )
            }
        }

        return ManifestVerificationResult(
            isValid = true,
            signatureValid = true,
            sha256Valid = null
        )
    }

    fun canonicalOtaPayload(
        otaPackageVersion: String,
        targetHardware: String,
        sha256Hex: String
    ): ByteArray {
        val canonical = "ota|${otaPackageVersion.trim()}|${targetHardware.trim()}|${sha256Hex.trim().lowercase()}"
        return canonical.toByteArray(Charsets.UTF_8)
    }

    fun verifyOtaMetadata(
        otaPackageVersion: String,
        targetHardware: String,
        sha256Hex: String,
        signatureBase64: String,
        publicKeyBase64: String,
        algorithm: SignatureAlgorithm
    ): Boolean {
        if (otaPackageVersion.isBlank() || targetHardware.isBlank() || sha256Hex.isBlank()) {
            return false
        }
        val payload = canonicalOtaPayload(otaPackageVersion, targetHardware, sha256Hex)
        return verifySignature(
            payload = payload,
            signatureBase64 = signatureBase64,
            publicKeyBase64 = publicKeyBase64,
            algorithm = algorithm
        )
    }

    private fun decodePublicKey(publicKeyBase64: String, algorithm: SignatureAlgorithm): PublicKey {
        val stripped = publicKeyBase64
            .replace("-----BEGIN PUBLIC KEY-----", "")
            .replace("-----END PUBLIC KEY-----", "")
            .replace("\\s+".toRegex(), "")
        val keyBytes = decodeBase64Flexible(stripped)
        val keySpec = X509EncodedKeySpec(keyBytes)
        return KeyFactory.getInstance(algorithm.keyFactoryAlgorithm).generatePublic(keySpec)
    }

    private fun decodeBase64Flexible(encoded: String): ByteArray {
        val cleaned = encoded.trim()
        return try {
            Base64.getDecoder().decode(cleaned)
        } catch (_: IllegalArgumentException) {
            Base64.getUrlDecoder().decode(cleaned)
        }
    }
}
