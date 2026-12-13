package com.buddy.mobile.connectivity.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import com.buddy.mobile.connectivity.protocol.BuddyBleUuids
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Production Android BLE GATT client for Buddy ESP32-S3 Mini discovery, pairing,
 * Wi-Fi provisioning, and control commands.
 */
@Singleton
class AndroidBleGattClient @Inject constructor(
    @ApplicationContext private val context: Context
) : BuddyBleClient {

    private val bluetoothManager: BluetoothManager? =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager

    private val _connectionState = MutableStateFlow(BleConnectionState.DISCONNECTED)
    override val connectionState: StateFlow<BleConnectionState> = _connectionState.asStateFlow()

    private val _events = MutableSharedFlow<ByteArray>(extraBufferCapacity = 64)
    override val events: Flow<ByteArray> = _events.asSharedFlow()

    private val gattOpMutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }

    @Volatile private var activeGatt: BluetoothGatt? = null
    @Volatile private var pendingConnect: CompletableDeferred<Unit>? = null
    @Volatile private var pendingRead: CompletableDeferred<ByteArray>? = null
    @Volatile private var pendingWrite: CompletableDeferred<Unit>? = null
    @Volatile private var pendingNotification: CompletableDeferred<ByteArray>? = null

    @SuppressLint("MissingPermission")
    override fun scanForRobots(): Flow<DiscoveredRobot> = callbackFlow {
        if (!BlePermissionHelper.hasAllPermissions(context)) {
            close(SecurityException("Missing runtime BLE permissions"))
            return@callbackFlow
        }
        val adapter = bluetoothManager?.adapter
        val scanner = adapter?.bluetoothLeScanner
        if (adapter == null || !adapter.isEnabled || scanner == null) {
            close(IllegalStateException("Bluetooth adapter is disabled or unavailable"))
            return@callbackFlow
        }

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val device = result.device ?: return
                trySend(
                    DiscoveredRobot(
                        address = device.address,
                        name = device.name ?: result.scanRecord?.deviceName,
                        rssi = result.rssi
                    )
                )
            }

            override fun onScanFailed(errorCode: Int) {
                close(IllegalStateException("BLE scan failed with errorCode=$errorCode"))
            }
        }

        val filters = listOf(
            ScanFilter.Builder()
                .setServiceUuid(ParcelUuid(BuddyBleUuids.SERVICE_BUDDY))
                .build()
        )
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        scanner.startScan(filters, settings, callback)
        awaitClose {
            if (BlePermissionHelper.hasAllPermissions(context)) {
                runCatching { scanner.stopScan(callback) }
            }
        }
    }

    @SuppressLint("MissingPermission")
    override suspend fun connect(deviceAddress: String): Result<Unit> = gattOpMutex.withLock {
        if (!BlePermissionHelper.hasAllPermissions(context)) {
            return Result.failure(SecurityException("Missing runtime BLE permissions"))
        }
        val adapter = bluetoothManager?.adapter
            ?: return Result.failure(IllegalStateException("Bluetooth adapter unavailable"))
        if (!adapter.isEnabled) {
            return Result.failure(IllegalStateException("Bluetooth is disabled"))
        }

        val device = runCatching { adapter.getRemoteDevice(deviceAddress) }.getOrElse {
            return Result.failure(IllegalArgumentException("Invalid Bluetooth address: $deviceAddress", it))
        }

        cleanupGatt()
        _connectionState.value = BleConnectionState.CONNECTING
        val deferred = CompletableDeferred<Unit>()
        pendingConnect = deferred

        val gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        if (gatt == null) {
            pendingConnect = null
            _connectionState.value = BleConnectionState.ERROR
            return Result.failure(IllegalStateException("connectGatt returned null"))
        }
        activeGatt = gatt

        return runCatching {
            withTimeout(CONNECT_TIMEOUT_MS) { deferred.await() }
            enableNotifications(gatt, BuddyBleUuids.CHAR_EVENT)
            enableNotifications(gatt, BuddyBleUuids.CHAR_PAIRING_CHALLENGE)
            _connectionState.value = BleConnectionState.CONNECTED
        }.onFailure {
            _connectionState.value = BleConnectionState.ERROR
            cleanupGatt()
        }
    }

    @SuppressLint("MissingPermission")
    override suspend fun disconnect() {
        gattOpMutex.withLock {
            cleanupGatt()
            _connectionState.value = BleConnectionState.DISCONNECTED
        }
    }

    override suspend fun readDeviceInfo(): Result<BleDeviceInfo> =
        readCharacteristic(BuddyBleUuids.CHAR_DEVICE_INFO).mapCatching { bytes ->
            val obj = json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
            BleDeviceInfo(
                robotId = obj["robot_id"]?.jsonPrimitive?.content
                    ?: error("Missing robot_id in DEVICE_INFO"),
                hardwareRevision = obj["hw_rev"]?.jsonPrimitive?.content ?: "unknown",
                firmwareVersion = obj["fw_ver"]?.jsonPrimitive?.content ?: "unknown",
                supportsWifiProvisioning = obj["wifi_prov"]?.jsonPrimitive?.booleanOrNull ?: true
            )
        }

    override suspend fun readRobotStatus(): Result<BleRobotStatus> =
        readCharacteristic(BuddyBleUuids.CHAR_ROBOT_STATUS).mapCatching { bytes ->
            val obj = json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
            BleRobotStatus(
                batteryPercent = obj["battery"]?.jsonPrimitive?.intOrNull,
                wifiConnected = obj["wifi"]?.jsonPrimitive?.booleanOrNull ?: false,
                aiMode = obj["ai_mode"]?.jsonPrimitive?.content ?: "unknown",
                safetyStopActive = obj["safety_stop"]?.jsonPrimitive?.booleanOrNull ?: false
            )
        }

    override suspend fun performPairingChallenge(
        robotId: String,
        sharedSecret: ByteArray
    ): Result<BlePairingResult> = gattOpMutex.withLock {
        val gatt = activeGatt ?: return Result.failure(IllegalStateException("Not connected"))
        _connectionState.value = BleConnectionState.PAIRING

        val nonce = BleSessionCrypto.generateNonce()
        val proof = BleSessionCrypto.computeChallengeProof(sharedSecret, nonce, robotId)
        val challengePayload = nonce + proof
        val notificationFuture = CompletableDeferred<ByteArray>()
        pendingNotification = notificationFuture

        return runCatching {
            writeCharacteristicWithRetry(gatt, BuddyBleUuids.CHAR_PAIRING_CHALLENGE, challengePayload, withResponse = true)
            val response = withTimeout(GATT_OP_TIMEOUT_MS) { notificationFuture.await() }
            if (response.isEmpty() || response[0] != 0x01.toByte()) {
                throw SecurityException("Robot rejected BLE pairing challenge")
            }
            _connectionState.value = BleConnectionState.CONNECTED
            BlePairingResult(
                robotId = robotId,
                sessionKeyBytes = sharedSecret.copyOf(32),
                authenticated = true
            )
        }.onFailure {
            pendingNotification = null
            _connectionState.value = BleConnectionState.ERROR
        }
    }

    override suspend fun sendCommand(commandJson: ByteArray, requireAck: Boolean): Result<Unit> =
        gattOpMutex.withLock {
            val gatt = activeGatt ?: return Result.failure(IllegalStateException("Not connected"))
            runCatching {
                writeCharacteristicWithRetry(gatt, BuddyBleUuids.CHAR_COMMAND, commandJson, withResponse = requireAck)
            }
        }

    override suspend fun sendWifiProvisioning(encryptedPayload: ByteArray): Result<Unit> =
        gattOpMutex.withLock {
            val gatt = activeGatt ?: return Result.failure(IllegalStateException("Not connected"))
            runCatching {
                writeCharacteristicWithRetry(gatt, BuddyBleUuids.CHAR_WIFI_PROVISION, encryptedPayload, withResponse = true)
            }
        }

    private suspend fun readCharacteristic(charUuid: UUID): Result<ByteArray> = gattOpMutex.withLock {
        if (!BlePermissionHelper.hasAllPermissions(context)) {
            return Result.failure(SecurityException("Missing runtime BLE permissions"))
        }
        val gatt = activeGatt ?: return Result.failure(IllegalStateException("Not connected"))
        val char = resolveCharacteristic(gatt, charUuid)
            ?: return Result.failure(IllegalStateException("Missing characteristic $charUuid"))

        return runCatching {
            val deferred = CompletableDeferred<ByteArray>()
            pendingRead = deferred
            @SuppressLint("MissingPermission")
            val started = gatt.readCharacteristic(char)
            if (!started) {
                pendingRead = null
                throw IllegalStateException("readCharacteristic($charUuid) returned false")
            }
            withTimeout(GATT_OP_TIMEOUT_MS) { deferred.await() }
        }.onFailure {
            pendingRead = null
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun writeCharacteristicWithRetry(
        gatt: BluetoothGatt,
        charUuid: UUID,
        payload: ByteArray,
        withResponse: Boolean,
        maxAttempts: Int = 3
    ) {
        val char = resolveCharacteristic(gatt, charUuid)
            ?: throw IllegalStateException("Missing characteristic $charUuid")

        var lastError: Throwable? = null
        repeat(maxAttempts) {
            try {
                val deferred = CompletableDeferred<Unit>()
                pendingWrite = deferred
                val writeType = if (withResponse) {
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                } else {
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                }
                val initiated = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeCharacteristic(char, payload, writeType) == BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    run {
                        char.writeType = writeType
                        char.value = payload
                        gatt.writeCharacteristic(char)
                    }
                }
                if (!initiated) {
                    pendingWrite = null
                    throw IllegalStateException("writeCharacteristic($charUuid) failed to initiate")
                }
                withTimeout(GATT_OP_TIMEOUT_MS) { deferred.await() }
                return
            } catch (t: Throwable) {
                pendingWrite = null
                lastError = t
            }
        }
        throw lastError ?: IllegalStateException("BLE write failed for $charUuid")
    }

    @SuppressLint("MissingPermission")
    private suspend fun enableNotifications(gatt: BluetoothGatt, charUuid: UUID) {
        val char = resolveCharacteristic(gatt, charUuid) ?: return
        gatt.setCharacteristicNotification(char, true)
        val cccd = char.getDescriptor(BuddyBleUuids.CCCD_DESCRIPTOR) ?: return
        val deferred = CompletableDeferred<Unit>()
        pendingWrite = deferred
        val initiated = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            run {
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                gatt.writeDescriptor(cccd)
            }
        }
        if (initiated) {
            runCatching { withTimeout(GATT_OP_TIMEOUT_MS) { deferred.await() } }
        }
        pendingWrite = null
    }

    private fun resolveCharacteristic(gatt: BluetoothGatt, charUuid: UUID): BluetoothGattCharacteristic? =
        gatt.getService(BuddyBleUuids.SERVICE_BUDDY)?.getCharacteristic(charUuid)

    @SuppressLint("MissingPermission")
    private fun cleanupGatt() {
        runCatching { activeGatt?.disconnect() }
        runCatching { activeGatt?.close() }
        activeGatt = null
        pendingConnect?.cancel()
        pendingRead?.cancel()
        pendingWrite?.cancel()
        pendingNotification?.cancel()
        pendingConnect = null
        pendingRead = null
        pendingWrite = null
        pendingNotification = null
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                pendingConnect?.completeExceptionally(
                    IllegalStateException("GATT connection failed with status=$status")
                )
                _connectionState.value = BleConnectionState.DISCONNECTED
                return
            }
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    _connectionState.value = BleConnectionState.DISCOVERING_SERVICES
                    if (!gatt.discoverServices()) {
                        pendingConnect?.completeExceptionally(
                            IllegalStateException("discoverServices() returned false")
                        )
                    }
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    _connectionState.value = BleConnectionState.DISCONNECTED
                    pendingConnect?.completeExceptionally(IllegalStateException("Disconnected"))
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS && gatt.getService(BuddyBleUuids.SERVICE_BUDDY) != null) {
                pendingConnect?.complete(Unit)
            } else {
                pendingConnect?.completeExceptionally(
                    IllegalStateException("Buddy BLE service not found (status=$status)")
                )
            }
            pendingConnect = null
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                pendingRead?.complete(value)
            } else {
                pendingRead?.completeExceptionally(IllegalStateException("Read failed status=$status"))
            }
            pendingRead = null
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            @Suppress("DEPRECATION")
            val bytes = characteristic.value ?: ByteArray(0)
            onCharacteristicRead(gatt, characteristic, bytes, status)
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                pendingWrite?.complete(Unit)
            } else {
                pendingWrite?.completeExceptionally(IllegalStateException("Write failed status=$status"))
            }
            pendingWrite = null
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                pendingWrite?.complete(Unit)
            } else {
                pendingWrite?.completeExceptionally(IllegalStateException("Descriptor write failed status=$status"))
            }
            pendingWrite = null
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid == BuddyBleUuids.CHAR_PAIRING_CHALLENGE) {
                pendingNotification?.complete(value)
                pendingNotification = null
            } else {
                _events.tryEmit(value)
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            @Suppress("DEPRECATION")
            val bytes = characteristic.value ?: ByteArray(0)
            onCharacteristicChanged(gatt, characteristic, bytes)
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 12_000L
        private const val GATT_OP_TIMEOUT_MS = 5_000L
    }
}
