package com.buddy.mobile.core.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class CoreSecurityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val sha256 = Sha256Digest()
    private val verifier = SignatureVerifier(sha256)

    @Test
    fun sha256Digest_matchesKnownVectorAndVerifiesFile() {
        val abcHash = sha256.hashString("abc")
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            abcHash
        )
        assertTrue(sha256.verifyBytes("abc".toByteArray(), abcHash.uppercase()))
        assertFalse(sha256.verifyBytes("abd".toByteArray(), abcHash))

        val file = tempFolder.newFile("model.gguf")
        file.writeBytes(ByteArray(128 * 1024) { (it % 251).toByte() })
        val fileHash = sha256.hashFile(file)
        assertTrue(sha256.verifyFile(file, fileHash))
        assertFalse(sha256.verifyFile(file, "0".repeat(64)))
    }

    @Test
    fun signatureVerifier_verifiesEd25519ManifestAndRejectsTampering() {
        val kpg = KeyPairGenerator.getInstance("Ed25519")
        val keyPair = kpg.generateKeyPair()
        val pubB64 = Base64.getEncoder().encodeToString(keyPair.public.encoded)

        val artifact = tempFolder.newFile("qwen.gguf")
        artifact.writeText("GGUF-test-payload")
        val artifactSha = sha256.hashFile(artifact)

        val manifestPayload = """{"model_id":"qwen2.5-1.5b","sha256":"$artifactSha"}""".toByteArray()
        val sig = Signature.getInstance("Ed25519").apply {
            initSign(keyPair.private)
            update(manifestPayload)
        }.sign()
        val sigB64 = Base64.getEncoder().encodeToString(sig)

        val validResult = verifier.verifyManifest(
            canonicalPayload = manifestPayload,
            signatureBase64 = sigB64,
            publicKeyBase64 = pubB64,
            algorithm = SignatureAlgorithm.ED25519,
            expectedSha256Hex = artifactSha,
            artifactFile = artifact
        )
        assertTrue(validResult.isValid)
        assertTrue(validResult.signatureValid)
        assertEquals(true, validResult.sha256Valid)

        val tamperedManifest = """{"model_id":"qwen2.5-evil","sha256":"$artifactSha"}""".toByteArray()
        val tamperedResult = verifier.verifyManifest(
            canonicalPayload = tamperedManifest,
            signatureBase64 = sigB64,
            publicKeyBase64 = pubB64,
            algorithm = SignatureAlgorithm.ED25519
        )
        assertFalse(tamperedResult.isValid)
        assertFalse(tamperedResult.signatureValid)

        val badShaResult = verifier.verifyManifest(
            canonicalPayload = manifestPayload,
            signatureBase64 = sigB64,
            publicKeyBase64 = pubB64,
            algorithm = SignatureAlgorithm.ED25519,
            expectedSha256Hex = "f".repeat(64),
            artifactFile = artifact
        )
        assertFalse(badShaResult.isValid)
        assertTrue(badShaResult.signatureValid)
        assertEquals(false, badShaResult.sha256Valid)
    }

    @Test
    fun signatureVerifier_verifiesEcdsaP256OtaMetadataAndRejectsWrongKey() {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        val keyPair = kpg.generateKeyPair()
        val otherKeyPair = kpg.generateKeyPair()

        val pubB64 = Base64.getEncoder().encodeToString(keyPair.public.encoded)
        val otherPubB64 = Base64.getEncoder().encodeToString(otherKeyPair.public.encoded)

        val otaSha = sha256.hashString("esp32-s3-firmware-bin")
        val canonical = verifier.canonicalOtaPayload("1.2.0", "esp32-s3-mini", otaSha)
        val sig = Signature.getInstance("SHA256withECDSA").apply {
            initSign(keyPair.private)
            update(canonical)
        }.sign()
        val sigB64 = Base64.getEncoder().encodeToString(sig)

        assertTrue(
            verifier.verifyOtaMetadata(
                otaPackageVersion = "1.2.0",
                targetHardware = "esp32-s3-mini",
                sha256Hex = otaSha,
                signatureBase64 = sigB64,
                publicKeyBase64 = pubB64,
                algorithm = SignatureAlgorithm.ECDSA_P256
            )
        )

        assertFalse(
            verifier.verifyOtaMetadata(
                otaPackageVersion = "1.2.0",
                targetHardware = "esp32-s3-mini",
                sha256Hex = otaSha,
                signatureBase64 = sigB64,
                publicKeyBase64 = otherPubB64,
                algorithm = SignatureAlgorithm.ECDSA_P256
            )
        )
        assertFalse(
            verifier.verifySignature(
                payload = canonical,
                signatureBase64 = "not-valid-base64!!!",
                publicKeyBase64 = pubB64,
                algorithm = SignatureAlgorithm.ECDSA_P256
            )
        )
    }

    @Test
    fun secureTokenVault_isolatesRobotSecretsAndEnforcesExpiry() {
        val vault = SecureTokenVault(InMemoryEncryptedKeyValueStore())
        val tokens = AuthTokens(
            accountId = "acct-1",
            accessToken = "jwt-access",
            refreshToken = "jwt-refresh",
            accessTokenExpiresAtEpochMs = 100_000L
        )
        vault.saveAuthTokens(tokens)
        assertEquals(tokens, vault.getAuthTokens())
        assertEquals("acct-1", vault.getActiveAccountId())
        assertFalse(vault.isAccessTokenExpired(nowEpochMs = 50_000L, skewMs = 10_000L))
        assertTrue(vault.isAccessTokenExpired(nowEpochMs = 95_000L, skewMs = 10_000L))

        vault.saveRobotSecret("acct-1", "robot-a", "secret-a")
        vault.saveRobotSecret("acct-2", "robot-a", "secret-a-other-acct")
        assertEquals("secret-a", vault.getRobotSecret("acct-1", "robot-a"))
        assertEquals("secret-a-other-acct", vault.getRobotSecret("acct-2", "robot-a"))
        assertNull(vault.getRobotSecret("acct-1", "robot-b"))

        vault.saveCloudAiSessionToken("acct-1", "gemini-ephemeral", expiresAtEpochMs = 50_000L)
        assertEquals("gemini-ephemeral", vault.getCloudAiSessionToken("acct-1", nowEpochMs = 40_000L))
        assertNull(vault.getCloudAiSessionToken("acct-1", nowEpochMs = 60_000L))

        vault.clearAuthSession()
        assertNull(vault.getAccessToken())
        assertNull(vault.getRefreshToken())
        // Robot secret remains until full wipe or explicit removal
        assertEquals("secret-a", vault.getRobotSecret("acct-1", "robot-a"))

        vault.clearAll()
        assertNull(vault.getRobotSecret("acct-1", "robot-a"))
    }
}
