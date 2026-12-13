package com.buddy.mobile.feature.pairing

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BluetoothSearching
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.WifiFind
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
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
        onPairBle = viewModel::connectAndPairBle,
        onProvisionWifi = viewModel::provisionWifiOverBle,
        onToggleWifiDiscovery = {
            if (state.isDiscoveringWifi) viewModel.stopWifiDiscovery() else viewModel.startWifiDiscovery()
        },
        onSelectWifiHost = { host, port, name ->
            val guessedId = name.takeIf { it.startsWith("buddy-", ignoreCase = true) }
            viewModel.updateField(robotId = guessedId, wsHost = host, wsPort = port.toString())
        },
        onConnectWifiRobot = { viewModel.registerAndConnectWifiRobot(allowDevPlaintextWs = !state.useTls) },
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
    onProvisionWifi: () -> Unit,
    onToggleWifiDiscovery: () -> Unit,
    onSelectWifiHost: (String, Int, String) -> Unit,
    onConnectWifiRobot: () -> Unit,
    onDisconnectWifiRobot: () -> Unit = {},
    onOpenConversation: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var blePermissionError by remember { mutableStateOf<String?>(null) }
    var showBleWifiProvision by rememberSaveable { mutableStateOf(false) }
    var showSetupWhenConnected by rememberSaveable { mutableStateOf(false) }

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
            blePermissionError = "Bluetooth permissions are required to scan for Buddy robots."
        }
    }

    val wsConnected = state.webSocketState == WebSocketConnectionState.CONNECTED

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .imePadding(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            OutlinedCard(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = if (wsConnected) "${state.displayName} Connected" else "Pair & Connect ESP32-S3",
                        style = MaterialTheme.typography.headlineSmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (wsConnected) {
                            "${state.selectedRobotId} • ${state.wsHost}:${state.wsPort}"
                        } else {
                            "BLE Setup + Wi-Fi WebSocket Link"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        PairingBadge(
                            text = "${state.pairedCount}/${state.maxPairedRobots} Paired",
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        val bleConnected = state.bleState == BleConnectionState.CONNECTED
                        val bleError = state.bleState == BleConnectionState.ERROR && !wsConnected
                        PairingBadge(
                            text = if (wsConnected && !bleConnected) "BLE: HANDED OFF" else "BLE: ${state.bleState.name}",
                            containerColor = when {
                                bleConnected || wsConnected -> MaterialTheme.colorScheme.tertiaryContainer
                                bleError -> MaterialTheme.colorScheme.errorContainer
                                else -> MaterialTheme.colorScheme.surfaceVariant
                            },
                            contentColor = when {
                                bleConnected || wsConnected -> MaterialTheme.colorScheme.onTertiaryContainer
                                bleError -> MaterialTheme.colorScheme.onErrorContainer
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
                    if (wsConnected) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(onClick = onOpenConversation) {
                                Icon(Icons.Default.Chat, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Open Talk")
                            }
                            OutlinedButton(onClick = onDisconnectWifiRobot) {
                                Icon(Icons.Default.LinkOff, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Disconnect")
                            }
                            OutlinedButton(onClick = { showSetupWhenConnected = !showSetupWhenConnected }) {
                                Text(if (showSetupWhenConnected) "Hide Setup" else "Add / Reconfigure")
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

        if (!wsConnected || showSetupWhenConnected) {
        item {
            OutlinedCard(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "1. Find Your Robot (BLE & Wi-Fi mDNS)",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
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
                            Icon(Icons.Default.BluetoothSearching, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (state.isScanningBle) "Stop BLE Scan" else "Scan BLE Robots")
                        }
                        OutlinedButton(
                            onClick = onToggleWifiDiscovery,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.6f))
                        ) {
                            Icon(Icons.Default.WifiFind, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (state.isDiscoveringWifi) "Stop mDNS" else "Discover Wi-Fi")
                        }
                    }
                }
            }
        }

        items(state.discoveredBleRobots, key = { it.address }) { ble ->
            OutlinedCard(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(ble.name ?: "Buddy Robot", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "${ble.address} • RSSI ${ble.rssi} dBm",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Button(onClick = { onPairBle(ble) }) {
                        Text("Pair BLE")
                    }
                }
            }
        }

        items(state.discoveredWifiRobots, key = { "${it.hostAddress}:${it.port}" }) { wifi ->
            OutlinedCard(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.45f))
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(wifi.serviceName, style = MaterialTheme.typography.titleSmall)
                        Text(
                            "${wifi.hostAddress}:${wifi.port}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.tertiary
                        )
                    }
                    OutlinedButton(onClick = { onSelectWifiHost(wifi.hostAddress, wifi.port, wifi.serviceName) }) {
                        Text("Use Host")
                    }
                }
            }
        }

        item {
            OutlinedCard(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "2. Connect Wi-Fi WebSocket",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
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
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedTextField(
                            value = state.wsHost,
                            onValueChange = { onFieldChange(null, null, null, null, it, null, null) },
                            label = { Text("Robot Host / IP") },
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

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (state.useTls) "Require TLS (wss://)" else "Dev LAN Mode (ws://)",
                            color = if (state.useTls) {
                                MaterialTheme.colorScheme.tertiary
                            } else {
                                Color(0xFFF59E0B)
                            },
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = state.useTls,
                            onCheckedChange = { onFieldChange(null, null, null, null, null, null, it) }
                        )
                    }

                    Button(onClick = onConnectWifiRobot, modifier = Modifier.fillMaxWidth()) {
                        Text(if (wsConnected) "Reconnect Wi-Fi WebSocket" else "Pair & Connect Wi-Fi WebSocket")
                    }

                    OutlinedButton(
                        onClick = { showBleWifiProvision = !showBleWifiProvision },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("BLE Wi-Fi Provisioning (Optional)")
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            if (showBleWifiProvision) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    }

                    AnimatedVisibility(visible = showBleWifiProvision) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = state.wifiSsid,
                                onValueChange = { onFieldChange(null, null, it, null, null, null, null) },
                                label = { Text("Wi-Fi SSID") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true
                            )
                            OutlinedTextField(
                                value = state.wifiPsk,
                                onValueChange = { onFieldChange(null, null, null, it, null, null, null) },
                                label = { Text("Wi-Fi Password") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true
                            )
                            OutlinedButton(
                                onClick = onProvisionWifi,
                                modifier = Modifier.fillMaxWidth(),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.6f))
                            ) {
                                Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Send Encrypted Wi-Fi Credentials via BLE")
                            }
                        }
                    }
                }
            }
        }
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
