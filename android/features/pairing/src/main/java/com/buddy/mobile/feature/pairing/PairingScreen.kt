package com.buddy.mobile.feature.pairing

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BluetoothConnected
import androidx.compose.material.icons.filled.BluetoothSearching
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Router
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.WifiFind
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.buddy.mobile.connectivity.ble.BleConnectionState
import com.buddy.mobile.connectivity.ble.BlePermissionHelper
import com.buddy.mobile.connectivity.ble.DiscoveredRobot
import com.buddy.mobile.connectivity.websocket.WebSocketConnectionState

@Composable
fun PairingRoute(
    onOpenConversation: () -> Unit = {},
    modifier: Modifier = Modifier,
    viewModel: PairingViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsState()
    PairingScreen(
        state = state,
        onFieldChange = { rId, name, ssid, psk, host, port, tls ->
            viewModel.updateField(rId, name, ssid, psk, host, port, tls)
        },
        onToggleBleScan = {
            if (state.isScanningBle) viewModel.stopBleScan() else viewModel.startBleScan()
        },
        onPairBle = viewModel::openBlePairingConfirmation,
        onUpdatePairConfirmation = viewModel::updatePairingConfirmationFields,
        onConfirmBlePair = viewModel::confirmAndPairPendingBle,
        onDismissBlePair = viewModel::dismissBlePairingConfirmation,
        onClearSavedSecret = { viewModel.clearSavedRobotSecret() },
        onProvisionWifi = viewModel::provisionWifiOverBle,
        onToggleWifiDiscovery = {
            if (state.isDiscoveringWifi) viewModel.stopWifiDiscovery() else viewModel.startWifiDiscovery()
        },
        onSelectWifiHost = { host, port, name ->
            val guessedId = name.takeIf { it.startsWith("buddy-", ignoreCase = true) }
            viewModel.updateField(robotId = guessedId, wsHost = host, wsPort = port.toString())
        },
        onConnectWifiRobot = { viewModel.registerAndConnectWifiRobot(allowDevPlaintextWs = !state.useTls) },
        onReconnectSaved = viewModel::reconnectSavedRobot,
        onDisconnectWifiRobot = viewModel::disconnectWifiRobot,
        onOpenConversation = onOpenConversation,
        modifier = modifier
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PairingScreen(
    state: PairingUiState,
    onFieldChange: (
        robotId: String?,
        displayName: String?,
        wifiSsid: String?,
        wifiPsk: String?,
        wsHost: String?,
        wsPort: String?,
        useTls: Boolean?
    ) -> Unit,
    onToggleBleScan: () -> Unit,
    onPairBle: (DiscoveredRobot) -> Unit,
    onUpdatePairConfirmation: (secretInput: String?, physicalConfirmed: Boolean?) -> Unit = { _, _ -> },
    onConfirmBlePair: () -> Unit = {},
    onDismissBlePair: () -> Unit = {},
    onClearSavedSecret: () -> Unit = {},
    onProvisionWifi: () -> Unit,
    onToggleWifiDiscovery: () -> Unit,
    onSelectWifiHost: (String, Int, String) -> Unit,
    onConnectWifiRobot: () -> Unit,
    onReconnectSaved: () -> Unit = {},
    onDisconnectWifiRobot: () -> Unit = {},
    onOpenConversation: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var blePermissionError by remember { mutableStateOf<String?>(null) }
    var showManualWifiStep by rememberSaveable { mutableStateOf(false) }
    var showSetupWhenConnected by rememberSaveable { mutableStateOf(false) }
    var revealPairingSecret by rememberSaveable { mutableStateOf(false) }
    var revealWifiPsk by rememberSaveable { mutableStateOf(false) }

    val blePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val required = BlePermissionHelper.requiredBlePermissions()
        val allGranted = required.all { perm -> grants[perm] == true } ||
            BlePermissionHelper.hasAllPermissions(context)
        if (allGranted) {
            blePermissionError = null
            onToggleBleScan()
        } else {
            blePermissionError = "Bluetooth permissions are required to scan for MAVI robots."
        }
    }

    val bleConnected = state.bleState == BleConnectionState.CONNECTED
    val wsConnected = state.webSocketState == WebSocketConnectionState.CONNECTED
    val showWifiSection = bleConnected || state.wifiProvisioned || state.discoveredWifiRobots.isNotEmpty() || showManualWifiStep
    val wsScheme = if (state.useTls) "wss" else "ws"
    val wsUrl = "$wsScheme://${state.wsHost.ifBlank { "—" }}:${state.wsPort.ifBlank { "8765" }}"

    LazyColumn(
        modifier = modifier
            .fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Header + 3-step visual progress bar
        item {
            OutlinedCard(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(22.dp),
                colors = CardDefaults.outlinedCardColors(containerColor = Color.Transparent),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            Brush.linearGradient(
                                listOf(
                                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                                    MaterialTheme.colorScheme.surface
                                )
                            )
                        )
                        .padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (wsConnected) "${state.displayName} Ready" else "Connect MAVI Robot",
                                style = MaterialTheme.typography.headlineSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = if (wsConnected) {
                                    "Robot IP: ${state.wsHost}:${state.wsPort}"
                                } else if (bleConnected) {
                                    "BLE connected • Configure Wi-Fi next"
                                } else {
                                    "Step 1: Scan BLE robots nearby"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        PairingBadge(
                            text = "${state.pairedCount}/${state.maxPairedRobots}",
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }

                    // Step pills
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        StepPill(
                            number = "1",
                            label = "BLE Scan",
                            done = bleConnected || wsConnected,
                            active = !bleConnected && !wsConnected,
                            modifier = Modifier.weight(1f)
                        )
                        StepPill(
                            number = "2",
                            label = "Wi-Fi Setup",
                            done = state.wifiProvisioned || wsConnected,
                            active = showWifiSection && !wsConnected && !state.wifiProvisioned,
                            modifier = Modifier.weight(1f)
                        )
                        StepPill(
                            number = "3",
                            label = "Talk IP",
                            done = wsConnected,
                            active = (state.wifiProvisioned || state.discoveredWifiRobots.isNotEmpty() || showManualWifiStep) && !wsConnected,
                            modifier = Modifier.weight(1f)
                        )
                    }

                    // Status badges
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        PairingBadge(
                            text = if (wsConnected && !bleConnected) "BLE: HANDED OFF" else "BLE: ${state.bleState.name}",
                            containerColor = when {
                                bleConnected || wsConnected -> MaterialTheme.colorScheme.tertiaryContainer
                                state.bleState == BleConnectionState.ERROR && !wsConnected -> MaterialTheme.colorScheme.errorContainer
                                else -> MaterialTheme.colorScheme.surfaceVariant
                            },
                            contentColor = when {
                                bleConnected || wsConnected -> MaterialTheme.colorScheme.onTertiaryContainer
                                state.bleState == BleConnectionState.ERROR && !wsConnected -> MaterialTheme.colorScheme.onErrorContainer
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                        PairingBadge(
                            text = "WS: ${state.webSocketState.name}",
                            containerColor = if (wsConnected) {
                                MaterialTheme.colorScheme.tertiaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            },
                            contentColor = if (wsConnected) {
                                MaterialTheme.colorScheme.onTertiaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }

                    // Connected summary & actions
                    if (wsConnected) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.45f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.5f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = "CONNECTED ROBOT WI-FI ADDRESS",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.tertiary
                                )
                                Text(
                                    text = wsUrl,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(onClick = onOpenConversation) {
                                Icon(Icons.AutoMirrored.Filled.Chat, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Start Talking")
                            }
                            OutlinedButton(onClick = onDisconnectWifiRobot) {
                                Icon(Icons.Default.LinkOff, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Disconnect")
                            }
                            OutlinedButton(onClick = { showSetupWhenConnected = !showSetupWhenConnected }) {
                                Text(if (showSetupWhenConnected) "Hide Setup" else "Reconfigure")
                                Spacer(Modifier.width(4.dp))
                                Icon(
                                    if (showSetupWhenConnected) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        // Alerts
        (state.errorMessage ?: blePermissionError)?.let { err ->
            item {
                OutlinedCard(
                    colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(err, modifier = Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onErrorContainer)
                }
            }
        }

        state.statusMessage?.let { msg ->
            item {
                OutlinedCard(
                    colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(msg, modifier = Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onTertiaryContainer)
                }
            }
        }

        if (!wsConnected && (state.pairedCount > 0 || state.hasSavedRobotConfig)) {
            val savedIpLabel = if (state.wsHost.isNotBlank()) wsUrl else "Tap Discover or enter IP"
            item {
                OutlinedCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.outlinedCardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                    ),
                    border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.6f))
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                            Text(
                                text = "Known Robot • ${state.displayName}",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "$savedIpLabel (${state.selectedRobotId})",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Button(onClick = {
                            if (state.wsHost.isBlank()) {
                                showManualWifiStep = true
                                onToggleWifiDiscovery()
                            } else {
                                onReconnectSaved()
                            }
                        }) {
                            Text(if (state.wsHost.isBlank()) "Find IP" else "Reconnect")
                        }
                    }
                }
            }
        }

        if (!wsConnected || showSetupWhenConnected) {
            // STEP 1: SCAN BLE ROBOTS (always shown first)
            item {
                OutlinedCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(
                        1.dp,
                        if (bleConnected) MaterialTheme.colorScheme.tertiary.copy(alpha = 0.5f)
                        else MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
                    )
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = if (bleConnected) Icons.Default.BluetoothConnected else Icons.Default.BluetoothSearching,
                                contentDescription = null,
                                tint = if (bleConnected) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = "Step 1 • Scan BLE Robots",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        Text(
                            text = if (bleConnected) {
                                "Connected to ${state.displayName} over BLE. Configure Wi-Fi below to enable voice streaming."
                            } else {
                                "Power on your ESP32-S3 robot and tap Scan to find it over Bluetooth."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Button(onClick = {
                                if (state.isScanningBle) {
                                    onToggleBleScan()
                                } else if (BlePermissionHelper.hasAllPermissions(context)) {
                                    blePermissionError = null
                                    onToggleBleScan()
                                } else {
                                    blePermissionLauncher.launch(
                                        BlePermissionHelper.requiredBlePermissions().toTypedArray()
                                    )
                                }
                            }) {
                                if (state.isScanningBle) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.onPrimary
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text("Stop BLE Scan")
                                } else {
                                    Icon(Icons.Default.BluetoothSearching, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Scan BLE Robots")
                                }
                            }
                            if (!bleConnected) {
                                TextButton(onClick = { showManualWifiStep = !showManualWifiStep }) {
                                    Text(if (showManualWifiStep) "Hide Wi-Fi" else "Already on Wi-Fi?")
                                }
                            }
                        }
                    }
                }
            }

            // Discovered BLE robots list
            items(state.discoveredBleRobots, key = { it.address }) { ble ->
                OutlinedCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(ble.name ?: "MAVI Robot", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "${ble.address} • Signal ${ble.rssi} dBm",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Button(onClick = { onPairBle(ble) }) {
                            Text("Connect BLE")
                        }
                    }
                }
            }

            // STEP 2: WI-FI SETTINGS (revealed automatically once BLE is connected or skipped!)
            item {
                AnimatedVisibility(
                    visible = showWifiSection,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically()
                ) {
                    OutlinedCard(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp),
                        colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.5f))
                    ) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(Icons.Default.Wifi, contentDescription = null, tint = MaterialTheme.colorScheme.secondary)
                                Text(
                                    text = "Step 2 • Wi-Fi Settings",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                            Text(
                                text = if (bleConnected) {
                                    "Enter your 2.4 GHz Wi-Fi credentials to connect ${state.displayName}. Once sent, the app auto-discovers its Wi-Fi IP."
                                } else {
                                    "Connect via BLE first to push Wi-Fi credentials, or discover an already-connected robot on your LAN."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            if (bleConnected) {
                                OutlinedTextField(
                                    value = state.wifiSsid,
                                    onValueChange = { onFieldChange(null, null, it, null, null, null, null) },
                                    label = { Text("2.4 GHz Wi-Fi SSID") },
                                    modifier = Modifier.fillMaxWidth(),
                                    singleLine = true
                                )
                                OutlinedTextField(
                                    value = state.wifiPsk,
                                    onValueChange = { onFieldChange(null, null, null, it, null, null, null) },
                                    label = { Text("Wi-Fi Password") },
                                    visualTransformation = if (revealWifiPsk) VisualTransformation.None else PasswordVisualTransformation(),
                                    trailingIcon = {
                                        IconButton(onClick = { revealWifiPsk = !revealWifiPsk }) {
                                            Icon(
                                                if (revealWifiPsk) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                                contentDescription = "Toggle password"
                                            )
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    singleLine = true
                                )
                                Button(
                                    onClick = onProvisionWifi,
                                    enabled = state.wifiSsid.isNotBlank(),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Connect Robot to Wi-Fi")
                                }
                            }

                            OutlinedButton(
                                onClick = onToggleWifiDiscovery,
                                modifier = Modifier.fillMaxWidth(),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.6f))
                            ) {
                                if (state.isDiscoveringWifi) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                    Spacer(Modifier.width(8.dp))
                                    Text("Scanning Wi-Fi (mDNS)...")
                                } else {
                                    Icon(Icons.Default.WifiFind, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Discover Robot IP on Wi-Fi")
                                }
                            }

                            if (state.hasSavedRobotSecret) {
                                TextButton(
                                    onClick = onClearSavedSecret,
                                    modifier = Modifier.align(Alignment.End)
                                ) {
                                    Text("Forget Vaulted Pairing Secret", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            }

            // Discovered Wi-Fi robots (shows IP prominently!)
            items(state.discoveredWifiRobots, key = { "${it.hostAddress}:${it.port}" }) { wifi ->
                OutlinedCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.55f))
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(wifi.serviceName, style = MaterialTheme.typography.titleSmall)
                            Text(
                                text = "IP: ${wifi.hostAddress}:${wifi.port}",
                                style = MaterialTheme.typography.bodyMedium,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.tertiary
                            )
                        }
                        Button(onClick = { onSelectWifiHost(wifi.hostAddress, wifi.port, wifi.serviceName) }) {
                            Text("Use IP")
                        }
                    }
                }
            }

            // STEP 3: ROBOT WI-FI IP & WEBSOCKET CONNECT
            item {
                AnimatedVisibility(
                    visible = showWifiSection,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically()
                ) {
                    OutlinedCard(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp),
                        colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
                    ) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(Icons.Default.Router, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Text(
                                    text = "Step 3 • Robot IP & WebSocket",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }

                            // Highlighted IP preview box
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(12.dp)) {
                                    Text(
                                        text = "WEBSOCKET ENDPOINT",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    Text(
                                        text = wsUrl,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }

                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                OutlinedTextField(
                                    value = state.wsHost,
                                    onValueChange = { onFieldChange(null, null, null, null, it, null, null) },
                                    label = { Text("Robot IP / Host") },
                                    modifier = Modifier.weight(2f),
                                    singleLine = true
                                )
                                OutlinedTextField(
                                    value = state.wsPort,
                                    onValueChange = { onFieldChange(null, null, null, null, null, it, null) },
                                    label = { Text("Port") },
                                    modifier = Modifier.weight(1f),
                                    singleLine = true
                                )
                            }
                            OutlinedTextField(
                                value = state.selectedRobotId,
                                onValueChange = { onFieldChange(it, null, null, null, null, null, null) },
                                label = { Text("Robot ID") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true
                            )
                            OutlinedTextField(
                                value = state.displayName,
                                onValueChange = { onFieldChange(null, it, null, null, null, null, null) },
                                label = { Text("Display Name") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = if (state.useTls) "Secure TLS (wss://)" else "Local LAN Mode (ws://)",
                                    color = if (state.useTls) MaterialTheme.colorScheme.tertiary else Color(0xFFF59E0B),
                                    modifier = Modifier.weight(1f)
                                )
                                Switch(
                                    checked = state.useTls,
                                    onCheckedChange = { onFieldChange(null, null, null, null, null, null, it) }
                                )
                            }
                            Button(onClick = onConnectWifiRobot, modifier = Modifier.fillMaxWidth()) {
                                Icon(Icons.AutoMirrored.Filled.Chat, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(if (wsConnected) "Reconnect WebSocket" else "Connect WebSocket & Talk")
                            }
                        }
                    }
                }
            }
        }
    }

    // Physical BLE pairing confirmation dialog
    state.pendingPairDevice?.let { pendingDevice ->
        AlertDialog(
            onDismissRequest = onDismissBlePair,
            title = { Text("Confirm Physical Robot Pairing") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "${pendingDevice.name ?: "MAVI Robot"} (${pendingDevice.address}, RSSI ${pendingDevice.rssi} dBm)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Checkbox(
                            checked = state.physicalConfirmationChecked,
                            onCheckedChange = { checked -> onUpdatePairConfirmation(null, checked) }
                        )
                        Text(
                            text = "I verified the physical robot is powered on and ready to pair.",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(start = 4.dp)
                        )
                    }
                    OutlinedTextField(
                        value = state.pairingSecretInput,
                        onValueChange = { onUpdatePairConfirmation(it, null) },
                        label = {
                            Text(
                                if (state.hasSavedRobotSecret) {
                                    "Robot Pairing Secret (Loaded from Vault)"
                                } else {
                                    "Robot Pairing Secret"
                                }
                            )
                        },
                        visualTransformation = if (revealPairingSecret) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        trailingIcon = {
                            IconButton(onClick = { revealPairingSecret = !revealPairingSecret }) {
                                Icon(
                                    if (revealPairingSecret) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                    contentDescription = "Toggle secret visibility"
                                )
                            }
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (!state.hasSavedRobotSecret && state.pairingSecretInput.isBlank()) {
                        TextButton(
                            onClick = { onUpdatePairConfirmation("buddy-dev-secret", null) }
                        ) {
                            Text("Fill bench dev secret (buddy-dev-secret)")
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = onConfirmBlePair,
                    enabled = state.physicalConfirmationChecked && state.pairingSecretInput.isNotBlank()
                ) {
                    Text("Verify & Pair")
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissBlePair) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun StepPill(
    number: String,
    label: String,
    done: Boolean,
    active: Boolean,
    modifier: Modifier = Modifier
) {
    val bg = when {
        done -> MaterialTheme.colorScheme.tertiaryContainer
        active -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
    }
    val fg = when {
        done -> MaterialTheme.colorScheme.onTertiaryContainer
        active -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = bg,
        border = if (active) BorderStroke(1.dp, MaterialTheme.colorScheme.primary) else null
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            if (done) {
                Icon(
                    imageVector = Icons.Default.CheckCircle,
                    contentDescription = null,
                    tint = fg,
                    modifier = Modifier.size(14.dp)
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(16.dp)
                        .clip(CircleShape)
                        .background(fg.copy(alpha = 0.18f)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(number, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = fg)
                }
            }
            Spacer(Modifier.width(4.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = if (active || done) FontWeight.SemiBold else FontWeight.Medium,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun PairingBadge(
    text: String,
    containerColor: Color,
    contentColor: Color
) {
    Surface(shape = RoundedCornerShape(50), color = containerColor) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }
}
