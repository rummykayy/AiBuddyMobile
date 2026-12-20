package com.buddy.mobile.ai.modelmanager

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class ModelManifestVerifierAndActivationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val verifier = ModelManifestVerifier()

    private fun createDummyGgufFile(name: String, magic: String = "GGUF", version: Int = 3): File {
        val file = tempFolder.newFile(name)
        val header = ByteArray(64)
        val magicBytes = magic.toByteArray(Charsets.US_ASCII)
        System.arraycopy(magicBytes, 0, header, 0, minOf(4, magicBytes.size))
        header[4] = (version and 0xFF).toByte()
        header[5] = ((version ushr 8) and 0xFF).toByte()
        header[6] = ((version ushr 16) and 0xFF).toByte()
        header[7] = ((version ushr 24) and 0xFF).toByte()
        for (i in 8 until header.size) {
            header[i] = (i * 13).toByte()
        }
        file.writeBytes(header)
        return file
    }

    private fun buildSignedManifest(
        modelId: String,
        file: File,
        keyPair: KeyPair,
        algorithm: String,
        commercialAllowed: Boolean = true
    ): ModelManifest {
        val sha = verifier.computeSha256Hex(file)
        val unsigned = ModelManifest(
            modelId = modelId,
            displayName = "Qwen2.5 Test",
            family = "Qwen2.5",
            parameterSizeB = 0.5,
            quantization = "Q4_K_M",
            fileName = file.name,
            fileSizeBytes = file.length(),
            sha256 = sha,
            downloadUrl = "https://cdn.buddy.example/models/${file.name}",
            minRamMb = 3200,
            recommendedContextSize = 1536,
            maxContextCap = 2048,
            licenseId = if (commercialAllowed) "Apache-2.0" else "Research-Only",
            commercialAllowed = commercialAllowed,
            signatureAlgorithm = algorithm,
            signatureBase64 = "",
            keyId = "test-key-1",
            version = "1.0.0"
        )
        val signer = Signature.getInstance(algorithm)
        signer.initSign(keyPair.private)
        signer.update(unsigned.canonicalSigningPayload().toByteArray(Charsets.UTF_8))
        val sigB64 = Base64.getEncoder().encodeToString(signer.sign())
        return unsigned.copy(signatureBase64 = sigB64)
    }

    @Test
    fun `verifies valid Ed25519 and ECDSA manifests with SHA256 and GGUF header`() {
        val ggufFile = createDummyGgufFile("qwen2.5-0.5b.gguf", magic = "GGUF", version = 3)

        // Ed25519
        val edKeys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val edPubB64 = Base64.getEncoder().encodeToString(edKeys.public.encoded)
        val edManifest = buildSignedManifest("qwen-ed", ggufFile, edKeys, "Ed25519")
        val edResult = verifier.verify(edManifest, ggufFile, edPubB64)
        assertTrue(edResult is ManifestVerificationResult.Verified)
        assertEquals(3, (edResult as ManifestVerificationResult.Verified).ggufVersion)

        // ECDSA P-256
        val ecGen = KeyPairGenerator.getInstance("EC")
        ecGen.initialize(ECGenParameterSpec("secp256r1"))
        val ecKeys = ecGen.generateKeyPair()
        val ecPubB64 = Base64.getEncoder().encodeToString(ecKeys.public.encoded)
        val ecManifest = buildSignedManifest("qwen-ec", ggufFile, ecKeys, "SHA256withECDSA")
        val ecResult = verifier.verify(ecManifest, ggufFile, ecPubB64)
        assertTrue(ecResult is ManifestVerificationResult.Verified)
    }

    @Test
    fun `rejects tampered signature sha256 mismatch and invalid GGUF magic`() {
        val ggufFile = createDummyGgufFile("valid.gguf")
        val edKeys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val edPubB64 = Base64.getEncoder().encodeToString(edKeys.public.encoded)
        val validManifest = buildSignedManifest("qwen-1", ggufFile, edKeys, "Ed25519")

        // Tampered metadata breaks signature
        val tampered = validManifest.copy(version = "9.9.9")
        val sigFail = verifier.verify(tampered, ggufFile, edPubB64) as ManifestVerificationResult.Failed
        assertEquals(VerificationFailureReason.INVALID_SIGNATURE, sigFail.reason)

        // Bad GGUF magic
        val badMagicFile = createDummyGgufFile("badmagic.gguf", magic = "NOPE", version = 3)
        val badMagicManifest = buildSignedManifest("qwen-badmagic", badMagicFile, edKeys, "Ed25519")
        val magicFail = verifier.verify(badMagicManifest, badMagicFile, edPubB64) as ManifestVerificationResult.Failed
        assertEquals(VerificationFailureReason.INVALID_GGUF_HEADER, magicFail.reason)

        // File content modified after signing -> SHA256 mismatch (keeping size equal)
        val modifiedBytes = ggufFile.readBytes()
        modifiedBytes[modifiedBytes.lastIndex] = (modifiedBytes.last().toInt() xor 0xFF).toByte()
        ggufFile.writeBytes(modifiedBytes)
        val shaFail = verifier.verify(validManifest, ggufFile, edPubB64) as ManifestVerificationResult.Failed
        assertEquals(VerificationFailureReason.SHA256_MISMATCH, shaFail.reason)
    }

    @Test
    fun `activation manager keeps previous working model and rolls back on smoke test failure`() = runTest {
        val edKeys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val edPubB64 = Base64.getEncoder().encodeToString(edKeys.public.encoded)

        val v1File = createDummyGgufFile("qwen-v1.gguf")
        val v1Manifest = buildSignedManifest("qwen-v1", v1File, edKeys, "Ed25519")

        val v2File = createDummyGgufFile("qwen-v2.gguf")
        val v2Manifest = buildSignedManifest("qwen-v2", v2File, edKeys, "Ed25519")

        val activationManager = ModelActivationManager(verifier)

        // Activate v1 successfully
        val res1 = activationManager.activateWithVerification(
            manifest = v1Manifest,
            candidateFile = v1File,
            publicKeyBase64 = edPubB64,
            contextSize = 1536,
            threads = 4
        ) { _, _, _ -> true }
        assertTrue(res1.isSuccess)
        assertEquals("qwen-v1", activationManager.state.value.activeSlot?.manifest?.modelId)

        // Attempt v2 with failing smoke test -> automatically preserves v1
        val res2Fail = activationManager.activateWithVerification(
            manifest = v2Manifest,
            candidateFile = v2File,
            publicKeyBase64 = edPubB64,
            contextSize = 2048,
            threads = 4
        ) { _, _, _ -> false }
        assertTrue(res2Fail.isFailure)
        assertEquals("qwen-v1", activationManager.state.value.activeSlot?.manifest?.modelId)
        assertTrue(activationManager.state.value.lastRollbackReason?.contains("Smoke benchmark failed") == true)

        // Activate v2 with passing smoke test, then trigger explicit instant rollback to v1
        val res2Pass = activationManager.activateWithVerification(
            manifest = v2Manifest,
            candidateFile = v2File,
            publicKeyBase64 = edPubB64,
            contextSize = 2048,
            threads = 4
        ) { _, _, _ -> true }
        assertTrue(res2Pass.isSuccess)
        assertEquals("qwen-v2", activationManager.state.value.activeSlot?.manifest?.modelId)
        assertEquals("qwen-v1", activationManager.state.value.previousSlot?.manifest?.modelId)

        val rolledBack = activationManager.rollbackToPrevious("Post-activation OOM crash")
        assertTrue(rolledBack.isSuccess)
        assertEquals("qwen-v1", activationManager.state.value.activeSlot?.manifest?.modelId)
    }

    @Test
    fun `verifies raw 32-byte Ed25519 public key and canonical JSON manifest from backend`() {
        val ggufFile = createDummyGgufFile("backend-qwen.gguf")
        val sha = verifier.computeSha256Hex(ggufFile)
        val edKeys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val spki = edKeys.public.encoded
        val raw32 = spki.copyOfRange(spki.size - 32, spki.size)
        val rawPubB64 = Base64.getEncoder().encodeToString(raw32)

        val canonicalJson = """{"format":"gguf","max_context_tokens":2048,"model_id":"qwen2.5-1.5b-instruct-q4_k_m","ram_tier_gb":6,"sha256":"$sha","size_bytes":${ggufFile.length()},"version":"1.0.0"}"""
        val signer = Signature.getInstance("Ed25519")
        signer.initSign(edKeys.private)
        signer.update(canonicalJson.toByteArray(Charsets.UTF_8))
        val sigB64 = Base64.getEncoder().encodeToString(signer.sign())

        val manifest = ModelManifest(
            modelId = "qwen2.5-1.5b-instruct-q4_k_m",
            displayName = "Qwen 2.5 1.5B",
            family = "Qwen",
            parameterSizeB = 1.5,
            quantization = "Q4_K_M",
            fileName = ggufFile.name,
            fileSizeBytes = ggufFile.length(),
            sha256 = sha,
            downloadUrl = "/api/v1/models/qwen2.5-1.5b-instruct-q4_k_m/download-url",
            minRamMb = 6144,
            recommendedContextSize = 2048,
            maxContextCap = 2048,
            licenseId = "Apache-2.0",
            commercialAllowed = true,
            signatureAlgorithm = "Ed25519",
            signatureBase64 = sigB64,
            keyId = "buddy-model-key-v1",
            version = "1.0.0",
            publicKeyBase64 = rawPubB64,
            canonicalManifest = canonicalJson
        )
        val res = verifier.verify(manifest, ggufFile, rawPubB64)
        assertTrue(res is ManifestVerificationResult.Verified)
    }
}
