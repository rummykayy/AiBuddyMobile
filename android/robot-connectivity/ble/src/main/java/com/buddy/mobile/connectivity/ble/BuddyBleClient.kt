package com.buddy.mobile.connectivity.ble

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Contract for BLE communication with a Buddy ESP32-S3 Mini robot.
 */
interface BuddyBleClient {
    val connectionState: StateFlow<BleConnectionState>
    val events: Flow<ByteArray>

    fun scanForRobots(): Flow<DiscoveredRobot>
    suspend fun connect(deviceAddress: String): Result<Unit>
    suspend fun disconnect()
    suspend fun readDeviceInfo(): Result<BleDeviceInfo>
    suspend fun readRobotStatus(): Result<BleRobotStatus>
    suspend fun performPairingChallenge(robotId: String, sharedSecret: ByteArray): Result<BlePairingResult>
    suspend fun sendCommand(commandJson: ByteArray, requireAck: Boolean = true): Result<Unit>
    suspend fun sendWifiProvisioning(encryptedPayload: ByteArray): Result<Unit>
}
