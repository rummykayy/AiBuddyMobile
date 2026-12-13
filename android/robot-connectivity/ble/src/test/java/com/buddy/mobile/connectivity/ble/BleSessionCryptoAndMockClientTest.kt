package com.buddy.mobile.connectivity.ble

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BleSessionCryptoAndMockClientTest {

    @Test
    fun challengeProof_verifiesMatchingSecretAndRejectsMismatch() {
        val secret = "0123456789abcdef0123456789abcdef".toByteArray()
        val wrongSecret = "xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx".toByteArray()
        val nonce = BleSessionCrypto.generateNonce()

        val proof = BleSessionCrypto.computeChallengeProof(secret, nonce, "buddy-01")
        assertTrue(BleSessionCrypto.verifyChallengeProof(secret, nonce, "buddy-01", proof))
        assertFalse(BleSessionCrypto.verifyChallengeProof(wrongSecret, nonce, "buddy-01", proof))
        assertFalse(BleSessionCrypto.verifyChallengeProof(secret, nonce, "buddy-02", proof))
    }

    @Test
    fun aesGcmProvisioning_roundTrip() {
        val key = "0123456789abcdef0123456789abcdef".toByteArray()
        val payload = """{"ssid":"HomeNet","psk":"secret123"}""".toByteArray()
        val encrypted = BleSessionCrypto.encryptProvisioningPayload(key, payload)
        val decrypted = BleSessionCrypto.decryptProvisioningPayload(key, encrypted)
        assertArrayEquals(payload, decrypted)
    }

    @Test
    fun mockBleTransport_pairsProvisionsAndRejectsDuplicateCommand() = runTest {
        val secret = "mock-device-secret-key-32-bytes!".toByteArray()
        val client = MockBleRobotTransport(
            simulatedRobotId = "buddy-mock-ble-001",
            simulatedSharedSecret = secret
        )

        val discovered = client.scanForRobots().first()
        assertEquals("buddy-mock-ble-001", discovered.robotIdHint)

        assertTrue(client.connect(discovered.address).isSuccess)
        val info = client.readDeviceInfo().getOrThrow()
        assertEquals("buddy-mock-ble-001", info.robotId)

        val pairing = client.performPairingChallenge(info.robotId, secret).getOrThrow()
        assertTrue(pairing.authenticated)

        val encWifi = BleSessionCrypto.encryptProvisioningPayload(
            pairing.sessionKeyBytes,
            """{"ssid":"TestWiFi","psk":"pass"}""".toByteArray()
        )
        assertTrue(client.sendWifiProvisioning(encWifi).isSuccess)
        assertTrue(client.lastProvisionedPlaintext!!.toString(Charsets.UTF_8).contains("TestWiFi"))

        val cmd = """{"message_id":"cmd-1","sequence":1,"action":"nod"}""".toByteArray()
        assertTrue(client.sendCommand(cmd).isSuccess)
        assertTrue(client.sendCommand(cmd).isFailure) // duplicate rejected
    }
}
