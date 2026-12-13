package com.buddy.mobile.connectivity.ble

import com.buddy.mobile.connectivity.protocol.DuplicateMessageGuard
import com.buddy.mobile.connectivity.protocol.SequenceTracker
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * SIMULATED TEST DOUBLE — FOR DEVELOPMENT AND AUTOMATED TESTS ONLY.
 * Never wire this class as a production BLE transport.
 */
class MockBleRobotTransport(
    private val simulatedRobotId: String = "buddy-mock-ble-001",
    private val simulatedSharedSecret: ByteArray = "mock-device-secret-key-32-bytes!".toByteArray()
) : BuddyBleClient {

    private val _connectionState = MutableStateFlow(BleConnectionState.DISCONNECTED)
    override val connectionState: StateFlow<BleConnectionState> = _connectionState.asStateFlow()

    private val _events = MutableSharedFlow<ByteArray>(extraBufferCapacity = 32)
    override val events: Flow<ByteArray> = _events.asSharedFlow()

    private val sequenceTracker = SequenceTracker()
    private val duplicateGuard = DuplicateMessageGuard()
    private val json = Json { ignoreUnknownKeys = true }

    var lastProvisionedPlaintext: ByteArray? = null
        private set
    val receivedCommands: MutableList<String> = mutableListOf()

    override fun scanForRobots(): Flow<DiscoveredRobot> = flow {
        emit(
            DiscoveredRobot(
                address = "00:11:22:33:44:55",
                name = "Buddy-Mock-S3",
                rssi = -48,
                robotIdHint = simulatedRobotId
            )
        )
    }

    override suspend fun connect(deviceAddress: String): Result<Unit> {
        _connectionState.value = BleConnectionState.CONNECTED
        sequenceTracker.reset()
        duplicateGuard.reset()
        return Result.success(Unit)
    }

    override suspend fun disconnect() {
        _connectionState.value = BleConnectionState.DISCONNECTED
    }

    override suspend fun readDeviceInfo(): Result<BleDeviceInfo> {
        if (_connectionState.value != BleConnectionState.CONNECTED) {
            return Result.failure(IllegalStateException("Mock BLE not connected"))
        }
        return Result.success(
            BleDeviceInfo(
                robotId = simulatedRobotId,
                hardwareRevision = "MOCK-ESP32-S3-MINI",
                firmwareVersion = "0.1.0-mock",
                supportsWifiProvisioning = true
            )
        )
    }

    override suspend fun readRobotStatus(): Result<BleRobotStatus> {
        if (_connectionState.value != BleConnectionState.CONNECTED) {
            return Result.failure(IllegalStateException("Mock BLE not connected"))
        }
        return Result.success(
            BleRobotStatus(
                batteryPercent = 87,
                wifiConnected = true,
                aiMode = "esp32_offline",
                safetyStopActive = false
            )
        )
    }

    override suspend fun performPairingChallenge(
        robotId: String,
        sharedSecret: ByteArray
    ): Result<BlePairingResult> {
        if (_connectionState.value != BleConnectionState.CONNECTED) {
            return Result.failure(IllegalStateException("Mock BLE not connected"))
        }
        val nonce = BleSessionCrypto.generateNonce()
        val phoneProof = BleSessionCrypto.computeChallengeProof(sharedSecret, nonce, robotId)
        val verified = BleSessionCrypto.verifyChallengeProof(simulatedSharedSecret, nonce, robotId, phoneProof)
        return if (verified) {
            Result.success(
                BlePairingResult(
                    robotId = robotId,
                    sessionKeyBytes = simulatedSharedSecret.copyOf(32),
                    authenticated = true
                )
            )
        } else {
            Result.failure(SecurityException("Mock pairing challenge rejected"))
        }
    }

    override suspend fun sendCommand(commandJson: ByteArray, requireAck: Boolean): Result<Unit> {
        if (_connectionState.value != BleConnectionState.CONNECTED) {
            return Result.failure(IllegalStateException("Mock BLE not connected"))
        }
        val text = commandJson.toString(Charsets.UTF_8)
        val parsed = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
        val msgId = parsed?.get("message_id")?.jsonPrimitive?.content ?: "cmd-${sequenceTracker.nextSequence()}"
        val seq = parsed?.get("sequence")?.jsonPrimitive?.intOrNull?.toLong() ?: sequenceTracker.nextSequence()
        if (!duplicateGuard.accept(msgId, seq)) {
            return Result.failure(IllegalStateException("Duplicate or replayed BLE command rejected"))
        }
        receivedCommands.add(text)
        if (requireAck) {
            _events.tryEmit("""{"ack":"$msgId","sequence":$seq}""".toByteArray(Charsets.UTF_8))
        }
        return Result.success(Unit)
    }

    override suspend fun sendWifiProvisioning(encryptedPayload: ByteArray): Result<Unit> {
        if (_connectionState.value != BleConnectionState.CONNECTED) {
            return Result.failure(IllegalStateException("Mock BLE not connected"))
        }
        lastProvisionedPlaintext = BleSessionCrypto.decryptProvisioningPayload(
            simulatedSharedSecret.copyOf(32),
            encryptedPayload
        )
        return Result.success(Unit)
    }
}
