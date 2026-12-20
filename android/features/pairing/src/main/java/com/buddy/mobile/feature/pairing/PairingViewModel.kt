package com.buddy.mobile.feature.pairing

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.qualifiers.ApplicationContext
import com.buddy.mobile.ai.conversation.RobotConnectionMode
import com.buddy.mobile.ai.conversation.RobotManager
import com.buddy.mobile.connectivity.ble.BleConnectionState
import com.buddy.mobile.connectivity.ble.BuddyBleClient
import com.buddy.mobile.connectivity.ble.DiscoveredRobot
import com.buddy.mobile.connectivity.websocket.BuddyWebSocketClient
import com.buddy.mobile.connectivity.websocket.WebSocketConnectionState
import com.buddy.mobile.connectivity.websocket.WebSocketEndpointConfig
import com.buddy.mobile.connectivity.wifi.DiscoveredWifiRobot
import com.buddy.mobile.connectivity.wifi.WifiDiscoveryManager
import com.buddy.mobile.connectivity.wifi.WifiProvisionConfig
import com.buddy.mobile.connectivity.wifi.WifiProvisioningCoordinator
import com.buddy.mobile.core.common.BuddyLimits
import com.buddy.mobile.core.network.BuddyCloudApi
import com.buddy.mobile.core.network.PairRobotRequestDto
import com.buddy.mobile.core.security.Sha256Digest
import com.buddy.mobile.core.security.TokenVault
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.nio.charset.StandardCharsets
import javax.inject.Inject

data class PairingUiState(
    val bleState: BleConnectionState = BleConnectionState.DISCONNECTED,
    val webSocketState: WebSocketConnectionState = WebSocketConnectionState.DISCONNECTED,
    val isScanningBle: Boolean = false,
    val isDiscoveringWifi: Boolean = false,
    val discoveredBleRobots: List<DiscoveredRobot> = emptyList(),
    val discoveredWifiRobots: List<DiscoveredWifiRobot> = emptyList(),
    val pairedCount: Int = 0,
    val maxPairedRobots: Int = BuddyLimits.MAX_PAIRED_ROBOTS,
    val selectedRobotId: String = "buddy-esp32s3-01",
    val displayName: String = "MAVI Mini 1",
    val wifiSsid: String = "",
    val wifiPsk: String = "",
    val wsHost: String = "",
    val wsPort: String = "8765",
    val useTls: Boolean = false,
    val wifiProvisioned: Boolean = false,
    val pendingPairDevice: DiscoveredRobot? = null,
    val pairingSecretInput: String = "",
    val physicalConfirmationChecked: Boolean = false,
    val hasSavedRobotSecret: Boolean = false,
    val hasSavedRobotConfig: Boolean = false,
    val statusMessage: String? = null,
    val errorMessage: String? = null
)

@HiltViewModel
class PairingViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val bleClient: BuddyBleClient,
    private val wifiDiscoveryManager: WifiDiscoveryManager,
    private val wifiProvisioningCoordinator: WifiProvisioningCoordinator,
    private val webSocketClient: BuddyWebSocketClient,
    private val robotManager: RobotManager,
    private val tokenVault: TokenVault,
    private val cloudApi: BuddyCloudApi
) : ViewModel() {

    private val _uiState = MutableStateFlow(PairingUiState())
    val uiState: StateFlow<PairingUiState> = _uiState.asStateFlow()

    private val savedPrefs = context.getSharedPreferences("mavi_saved_robot", Context.MODE_PRIVATE)

    private var bleScanJob: Job? = null
    private var wifiScanJob: Job? = null
    private var activeBleSessionKey: ByteArray? = null

    private fun saveRobotConfig(robotId: String, displayName: String, wsHost: String, wsPort: String, useTls: Boolean) {
        if (wsHost.isBlank()) return
        savedPrefs.edit()
            .putString("robot_id", robotId)
            .putString("display_name", displayName)
            .putString("ws_host", wsHost.trim())
            .putString("ws_port", wsPort.trim().ifBlank { "8765" })
            .putBoolean("use_tls", useTls)
            .apply()
        _uiState.update { it.copy(hasSavedRobotConfig = true) }
    }

    fun reconnectSavedRobot() {
        registerAndConnectWifiRobot(allowDevPlaintextWs = !_uiState.value.useTls)
    }

    init {
        val savedHost = savedPrefs.getString("ws_host", "") ?: ""
        if (savedHost.isNotBlank()) {
            _uiState.update {
                it.copy(
                    selectedRobotId = savedPrefs.getString("robot_id", it.selectedRobotId) ?: it.selectedRobotId,
                    displayName = savedPrefs.getString("display_name", it.displayName) ?: it.displayName,
                    wsHost = savedHost,
                    wsPort = savedPrefs.getString("ws_port", "8765") ?: "8765",
                    useTls = savedPrefs.getBoolean("use_tls", false),
                    hasSavedRobotConfig = true
                )
            }
        }
        viewModelScope.launch {
            bleClient.connectionState.collect { state ->
                _uiState.update { it.copy(bleState = state) }
            }
        }
        viewModelScope.launch {
            webSocketClient.connectionState.collect { wsState ->
                _uiState.update { it.copy(webSocketState = wsState) }
                // Release bootstrap BLE GATT once Wi-Fi WebSocket is active so ESP32-S3 avoids 2.4GHz coexistence drops.
                if (wsState == WebSocketConnectionState.CONNECTED) {
                    if (bleClient.connectionState.value != BleConnectionState.DISCONNECTED) {
                        bleClient.disconnect()
                    }
                    _uiState.update { cur ->
                        saveRobotConfig(cur.selectedRobotId, cur.displayName, cur.wsHost, cur.wsPort, cur.useTls)
                        cur.copy(
                            errorMessage = null,
                            statusMessage = "Connected to ${cur.displayName} over Wi-Fi (${cur.wsHost}:${cur.wsPort})"
                        )
                    }
                }
            }
        }
        viewModelScope.launch {
            robotManager.robots.collect { map ->
                val selectedId = _uiState.value.selectedRobotId
                val acct = tokenVault.getActiveAccountId() ?: "local"
                val hasSecret = !tokenVault.getRobotSecret(acct, selectedId).isNullOrBlank()
                _uiState.update { it.copy(pairedCount = map.size, hasSavedRobotSecret = hasSecret) }
            }
        }
    }

    fun updateField(
        robotId: String? = null,
        displayName: String? = null,
        wifiSsid: String? = null,
        wifiPsk: String? = null,
        wsHost: String? = null,
        wsPort: String? = null,
        useTls: Boolean? = null
    ) {
        _uiState.update { cur ->
            val nextRobotId = robotId ?: cur.selectedRobotId
            val acct = tokenVault.getActiveAccountId() ?: "local"
            val hasSecret = !tokenVault.getRobotSecret(acct, nextRobotId).isNullOrBlank()
            cur.copy(
                selectedRobotId = nextRobotId,
                displayName = displayName ?: cur.displayName,
                wifiSsid = wifiSsid ?: cur.wifiSsid,
                wifiPsk = wifiPsk ?: cur.wifiPsk,
                wsHost = wsHost ?: cur.wsHost,
                wsPort = wsPort ?: cur.wsPort,
                useTls = useTls ?: cur.useTls,
                hasSavedRobotSecret = hasSecret,
                errorMessage = null
            )
        }
    }

    fun openBlePairingConfirmation(device: DiscoveredRobot) {
        val acct = tokenVault.getActiveAccountId() ?: "local"
        val candidateRobotId = device.robotIdHint ?: device.name ?: _uiState.value.selectedRobotId
        val savedSecret = tokenVault.getRobotSecret(acct, candidateRobotId)
            ?: tokenVault.getRobotSecret(acct, _uiState.value.selectedRobotId)
        _uiState.update {
            it.copy(
                pendingPairDevice = device,
                pairingSecretInput = savedSecret.orEmpty(),
                physicalConfirmationChecked = false,
                hasSavedRobotSecret = !savedSecret.isNullOrBlank(),
                errorMessage = null
            )
        }
    }

    fun dismissBlePairingConfirmation() {
        _uiState.update {
            it.copy(
                pendingPairDevice = null,
                pairingSecretInput = "",
                physicalConfirmationChecked = false
            )
        }
    }

    fun updatePairingConfirmationFields(
        secretInput: String? = null,
        physicalConfirmed: Boolean? = null
    ) {
        _uiState.update { cur ->
            cur.copy(
                pairingSecretInput = secretInput ?: cur.pairingSecretInput,
                physicalConfirmationChecked = physicalConfirmed ?: cur.physicalConfirmationChecked,
                errorMessage = null
            )
        }
    }

    fun confirmAndPairPendingBle() {
        val state = _uiState.value
        val device = state.pendingPairDevice ?: return
        if (!state.physicalConfirmationChecked) {
            _uiState.update { it.copy(errorMessage = "Confirm the physical robot is ready before BLE pairing") }
            return
        }
        val secret = state.pairingSecretInput.trim()
        if (secret.isEmpty()) {
            _uiState.update { it.copy(errorMessage = "Enter the robot's pairing secret") }
            return
        }
        _uiState.update { it.copy(pendingPairDevice = null) }
        connectAndPairBle(device = device, sharedSecretInput = secret, physicalConfirmed = true)
    }

    fun clearSavedRobotSecret(robotId: String = _uiState.value.selectedRobotId) {
        val acct = tokenVault.getActiveAccountId() ?: "local"
        tokenVault.removeRobotSecret(acct, robotId)
        _uiState.update {
            it.copy(
                hasSavedRobotSecret = false,
                statusMessage = "Removed saved pairing secret for $robotId from SecureTokenVault"
            )
        }
    }

    fun startBleScan() {
        bleScanJob?.cancel()
        _uiState.update { it.copy(isScanningBle = true, errorMessage = null, discoveredBleRobots = emptyList()) }
        bleScanJob = viewModelScope.launch {
            bleClient.scanForRobots()
                .catch { err ->
                    _uiState.update {
                        it.copy(isScanningBle = false, errorMessage = "BLE scan error: ${err.message}")
                    }
                }
                .collect { found ->
                    _uiState.update { cur ->
                        val updated = (cur.discoveredBleRobots.filterNot { it.address == found.address } + found)
                        cur.copy(discoveredBleRobots = updated)
                    }
                }
        }
    }

    fun stopBleScan() {
        bleScanJob?.cancel()
        bleScanJob = null
        _uiState.update { it.copy(isScanningBle = false) }
    }

    fun connectAndPairBle(
        device: DiscoveredRobot,
        sharedSecretInput: String? = null,
        physicalConfirmed: Boolean = true
    ) {
        stopBleScan()
        if (!physicalConfirmed) {
            openBlePairingConfirmation(device)
            return
        }
        viewModelScope.launch {
            val connectResult = bleClient.connect(device.address)
            if (connectResult.isFailure) {
                _uiState.update {
                    it.copy(errorMessage = "BLE connect failed: ${connectResult.exceptionOrNull()?.message}")
                }
                return@launch
            }
            val info = bleClient.readDeviceInfo().getOrElse { err ->
                _uiState.update { it.copy(errorMessage = "Read device info failed: ${err.message}") }
                return@launch
            }
            val accountId = tokenVault.getActiveAccountId() ?: "local"
            val resolvedSecret = sharedSecretInput?.trim()?.takeIf { it.isNotEmpty() }
                ?: tokenVault.getRobotSecret(accountId, info.robotId)
            if (resolvedSecret.isNullOrBlank()) {
                _uiState.update {
                    it.copy(
                        pendingPairDevice = device,
                        errorMessage = "No pairing secret stored for ${info.robotId}; enter secret to pair"
                    )
                }
                return@launch
            }

            val secretBytes = resolvedSecret.toByteArray(StandardCharsets.UTF_8)
            val pairing = bleClient.performPairingChallenge(info.robotId, secretBytes).getOrElse { err ->
                _uiState.update { it.copy(errorMessage = "BLE pairing challenge failed: ${err.message}") }
                return@launch
            }
            if (!pairing.authenticated) {
                _uiState.update { it.copy(errorMessage = "BLE pairing authentication rejected") }
                return@launch
            }

            // Persist per-robot secret in encrypted SecureTokenVault so future reconnects never rely on dev defaults
            tokenVault.saveRobotSecret(accountId, info.robotId, resolvedSecret)
            activeBleSessionKey = pairing.sessionKeyBytes
            val pairResult = robotManager.pairRobot(
                robotId = pairing.robotId,
                displayName = device.name ?: pairing.robotId,
                accountId = accountId
            )
            pairResult.fold(
                onSuccess = { session ->
                    robotManager.updateConnectionAndTelemetry(
                        robotId = session.robotId,
                        connectionMode = RobotConnectionMode.BLE_BOOTSTRAP
                    )
                    val proofHex = Sha256Digest().hashString(resolvedSecret)
                    val cloudSynced = registerRobotWithCloudIfSignedIn(
                        robotUid = session.robotId,
                        displayName = session.displayName,
                        firmwareVersion = info.firmwareVersion,
                        pairingProof = proofHex
                    )
                    val cloudNote = if (cloudSynced) " & registered on MAVI Cloud" else ""
                    _uiState.update {
                        it.copy(
                            selectedRobotId = session.robotId,
                            displayName = session.displayName,
                            hasSavedRobotSecret = true,
                            pairingSecretInput = "",
                            statusMessage = "Paired ${session.displayName} over BLE (${info.firmwareVersion}) & vaulted secret$cloudNote"
                        )
                    }
                },
                onFailure = { err ->
                    _uiState.update { it.copy(errorMessage = err.message) }
                }
            )
        }
    }

    fun provisionWifiOverBle() {
        val sessionKey = activeBleSessionKey
        if (sessionKey == null) {
            _uiState.update { it.copy(errorMessage = "Pair via BLE first to obtain an encrypted session key") }
            return
        }
        val state = _uiState.value
        val port = state.wsPort.toIntOrNull()
        if (state.wifiSsid.isBlank() || port == null || port !in 1..65535) {
            _uiState.update { it.copy(errorMessage = "Enter a valid Wi-Fi SSID and WebSocket port") }
            return
        }
        viewModelScope.launch {
            val payload = wifiProvisioningCoordinator.buildEncryptedProvisionPayload(
                config = WifiProvisionConfig(
                    ssid = state.wifiSsid.trim(),
                    psk = state.wifiPsk,
                    wsPort = port,
                    useTls = state.useTls
                ),
                bleSessionKey32 = sessionKey
            )
            bleClient.sendWifiProvisioning(payload).fold(
                onSuccess = {
                    _uiState.update {
                        it.copy(
                            wifiProvisioned = true,
                            statusMessage = "Wi-Fi credentials sent to ${state.selectedRobotId}. Discovering robot IP on Wi-Fi..."
                        )
                    }
                    // Auto-discover the ESP32-S3's newly assigned Wi-Fi IP over mDNS
                    startWifiDiscovery()
                },
                onFailure = { err ->
                    _uiState.update { it.copy(errorMessage = "Wi-Fi provisioning failed: ${err.message}") }
                }
            )
        }
    }

    fun startWifiDiscovery() {
        wifiScanJob?.cancel()
        _uiState.update { it.copy(isDiscoveringWifi = true, discoveredWifiRobots = emptyList(), errorMessage = null) }
        wifiScanJob = viewModelScope.launch {
            wifiDiscoveryManager.discoverRobots()
                .catch { err ->
                    _uiState.update {
                        it.copy(isDiscoveringWifi = false, errorMessage = "mDNS discovery failed: ${err.message}")
                    }
                }
                .collect { wifiRobot ->
                    _uiState.update { cur ->
                        val next = cur.discoveredWifiRobots.filterNot {
                            it.hostAddress == wifiRobot.hostAddress && it.port == wifiRobot.port
                        } + wifiRobot
                        val shouldAutoFill = cur.wsHost.isBlank() ||
                            cur.wsHost == "192.168.1.50" ||
                            wifiRobot.serviceName.contains(cur.selectedRobotId, ignoreCase = true) ||
                            cur.wifiProvisioned
                        cur.copy(
                            discoveredWifiRobots = next,
                            wsHost = if (shouldAutoFill) wifiRobot.hostAddress else cur.wsHost,
                            wsPort = if (shouldAutoFill) wifiRobot.port.toString() else cur.wsPort,
                            statusMessage = "Found robot on Wi-Fi: ${wifiRobot.hostAddress}:${wifiRobot.port}"
                        )
                    }
                }
        }
    }

    fun stopWifiDiscovery() {
        wifiScanJob?.cancel()
        wifiScanJob = null
        _uiState.update { it.copy(isDiscoveringWifi = false) }
    }

    fun registerAndConnectWifiRobot(allowDevPlaintextWs: Boolean = false) {
        val state = _uiState.value
        val robotId = state.selectedRobotId.trim()
        val port = state.wsPort.toIntOrNull()
        if (robotId.isBlank() || state.wsHost.isBlank() || port == null || port !in 1..65535) {
            _uiState.update { it.copy(errorMessage = "Provide robotId, host, and valid port") }
            return
        }

        val scheme = if (state.useTls) "wss" else "ws"
        val url = "$scheme://${state.wsHost.trim()}:$port"
        saveRobotConfig(robotId, state.displayName, state.wsHost, state.wsPort, state.useTls)
        val pairResult = robotManager.pairRobot(robotId, state.displayName)
        if (pairResult.isFailure) {
            _uiState.update { it.copy(errorMessage = pairResult.exceptionOrNull()?.message) }
            return
        }
        val session = pairResult.getOrThrow()

        runCatching {
            webSocketClient.connect(
                WebSocketEndpointConfig(
                    url = url,
                    robotId = session.robotId,
                    sessionId = session.sessionId,
                    clientId = "android-buddy-app",
                    authToken = "session-${session.sessionId}",
                    allowPlaintextWsForDev = allowDevPlaintextWs || !state.useTls
                )
            )
        }.fold(
            onSuccess = {
                robotManager.updateConnectionAndTelemetry(
                    robotId = session.robotId,
                    connectionMode = RobotConnectionMode.WIFI_WEBSOCKET
                )
                robotManager.selectActiveRobot(session.robotId)
                viewModelScope.launch {
                    val acct = tokenVault.getActiveAccountId() ?: "local"
                    val proofSource = tokenVault.getRobotSecret(acct, session.robotId) ?: "wifi-${session.robotId}"
                    val proofHex = Sha256Digest().hashString(proofSource)
                    registerRobotWithCloudIfSignedIn(
                        robotUid = session.robotId,
                        displayName = session.displayName,
                        firmwareVersion = "1.0.0",
                        pairingProof = proofHex
                    )
                }
                _uiState.update {
                    it.copy(statusMessage = "Registered ${session.displayName} & connecting to $url")
                }
            },
            onFailure = { err ->
                _uiState.update { it.copy(errorMessage = err.message) }
            }
        )
    }

    fun disconnectWifiRobot() {
        webSocketClient.disconnect("user_disconnected")
        val robotId = _uiState.value.selectedRobotId.trim()
        if (robotId.isNotBlank()) {
            robotManager.updateConnectionAndTelemetry(
                robotId = robotId,
                connectionMode = RobotConnectionMode.DISCONNECTED
            )
        }
        _uiState.update { it.copy(statusMessage = "Disconnected from robot WebSocket") }
    }

    private suspend fun registerRobotWithCloudIfSignedIn(
        robotUid: String,
        displayName: String,
        firmwareVersion: String,
        pairingProof: String
    ): Boolean {
        if (tokenVault.getAccessToken().isNullOrBlank()) return false
        val safeProof = if (pairingProof.length >= 8) pairingProof else pairingProof.padEnd(8, '0')
        val res = cloudApi.pairRobot(
            PairRobotRequestDto(
                robotUid = robotUid,
                name = displayName.ifBlank { robotUid },
                firmwareVersion = firmwareVersion.ifBlank { "1.0.0" },
                pairingProof = safeProof
            )
        )
        return res.onSuccess { remote ->
            val acct = tokenVault.getActiveAccountId() ?: remote.accountId
            tokenVault.saveCloudRobotId(acct, robotUid, remote.robotId)
        }.isSuccess
    }

    override fun onCleared() {
        bleScanJob?.cancel()
        wifiScanJob?.cancel()
        super.onCleared()
    }
}
