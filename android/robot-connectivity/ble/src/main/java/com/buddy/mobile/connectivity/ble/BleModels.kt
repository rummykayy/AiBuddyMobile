package com.buddy.mobile.connectivity.ble

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class DiscoveredRobot(
    val address: String,
    val name: String?,
    val rssi: Int,
    val robotIdHint: String? = null
)

enum class BleConnectionState {
    DISCONNECTED,
    CONNECTING,
    DISCOVERING_SERVICES,
    PAIRING,
    CONNECTED,
    ERROR
}

data class BleDeviceInfo(
    val robotId: String,
    val hardwareRevision: String,
    val firmwareVersion: String,
    val supportsWifiProvisioning: Boolean = true
)

data class BleRobotStatus(
    val batteryPercent: Int?,
    val wifiConnected: Boolean,
    val aiMode: String,
    val safetyStopActive: Boolean
)

data class BlePairingResult(
    val robotId: String,
    val sessionKeyBytes: ByteArray,
    val authenticated: Boolean
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BlePairingResult) return false
        return robotId == other.robotId &&
            sessionKeyBytes.contentEquals(other.sessionKeyBytes) &&
            authenticated == other.authenticated
    }

    override fun hashCode(): Int {
        var result = robotId.hashCode()
        result = 31 * result + sessionKeyBytes.contentHashCode()
        result = 31 * result + authenticated.hashCode()
        return result
    }
}

/**
 * Cryptographic helpers for BLE authenticated pairing bootstrap and encrypted Wi-Fi provisioning.
 */
object BleSessionCrypto {
    private const val HMAC_ALGO = "HmacSHA256"
    private const val AES_ALGO = "AES/GCM/NoPadding"
    private const val GCM_IV_BYTES = 12
    private const val GCM_TAG_BITS = 128

    private val secureRandom = SecureRandom()

    fun generateNonce(lengthBytes: Int = 16): ByteArray {
        require(lengthBytes in 16..64) { "Nonce must be 16..64 bytes" }
        return ByteArray(lengthBytes).also { secureRandom.nextBytes(it) }
    }

    fun computeChallengeProof(sharedSecret: ByteArray, nonce: ByteArray, robotId: String): ByteArray {
        val mac = Mac.getInstance(HMAC_ALGO)
        mac.init(SecretKeySpec(sharedSecret, HMAC_ALGO))
        mac.update(nonce)
        mac.update(robotId.toByteArray(Charsets.UTF_8))
        return mac.doFinal()
    }

    fun verifyChallengeProof(
        sharedSecret: ByteArray,
        nonce: ByteArray,
        robotId: String,
        receivedProof: ByteArray
    ): Boolean {
        val expected = computeChallengeProof(sharedSecret, nonce, robotId)
        if (expected.size != receivedProof.size) return false
        var diff = 0
        for (i in expected.indices) {
            diff = diff or (expected[i].toInt() xor receivedProof[i].toInt())
        }
        return diff == 0
    }

    /**
     * Encrypts Wi-Fi provisioning payload as: [12-byte IV || ciphertext+GCM tag].
     */
    fun encryptProvisioningPayload(aesKey32: ByteArray, plaintext: ByteArray): ByteArray {
        require(aesKey32.size == 32) { "AES-256 key must be 32 bytes" }
        val iv = ByteArray(GCM_IV_BYTES).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance(AES_ALGO)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey32, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
        val ciphertext = cipher.doFinal(plaintext)
        return iv + ciphertext
    }

    fun decryptProvisioningPayload(aesKey32: ByteArray, ivAndCiphertext: ByteArray): ByteArray {
        require(aesKey32.size == 32) { "AES-256 key must be 32 bytes" }
        require(ivAndCiphertext.size > GCM_IV_BYTES) { "Invalid encrypted payload" }
        val iv = ivAndCiphertext.copyOfRange(0, GCM_IV_BYTES)
        val ciphertext = ivAndCiphertext.copyOfRange(GCM_IV_BYTES, ivAndCiphertext.size)
        val cipher = Cipher.getInstance(AES_ALGO)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey32, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(ciphertext)
    }
}
