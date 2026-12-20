package com.buddy.mobile.feature.dashboard

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.WorkspacePremium
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.buddy.mobile.ai.audio.AudioPipelineState
import com.buddy.mobile.ai.conversation.RobotConnectionMode
import com.buddy.mobile.ai.conversation.RobotSessionState
import com.buddy.mobile.core.common.AiExecutionMode
import com.buddy.mobile.core.common.BuddyLanguage

private val AmberAccent = Color(0xFFF59E0B)
private val AmberContainer = Color(0xFF452707)
private val AmberOnContainer = Color(0xFFFDE68A)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DashboardRoute(
    onOpenPairing: () -> Unit,
    onOpenConversation: () -> Unit,
    onOpenModels: () -> Unit,
    onOpenMemory: () -> Unit,
    onOpenSubscription: () -> Unit,
    onOpenOnboarding: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: DashboardViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsState()

    DashboardScreen(
        state = state,
        onSelectRobot = viewModel::selectActiveRobot,
        onSendRobotCommand = viewModel::sendRobotCommand,
        onEmergencyStop = viewModel::triggerEmergencyStop,
        onUnpairRobot = viewModel::unpairRobot,
        onToggleLanguage = viewModel::toggleLanguage,
        onOpenPairing = onOpenPairing,
        onOpenConversation = onOpenConversation,
        onOpenModels = onOpenModels,
        onOpenMemory = onOpenMemory,
        onOpenSubscription = onOpenSubscription,
        onOpenOnboarding = onOpenOnboarding,
        modifier = modifier
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DashboardScreen(
    state: DashboardUiState,
    onSelectRobot: (String) -> Unit,
    onSendRobotCommand: (String, String) -> Unit = { _, _ -> },
    onEmergencyStop: (String) -> Unit,
    onUnpairRobot: (String) -> Unit,
    onToggleLanguage: () -> Unit = {},
    onOpenPairing: () -> Unit,
    onOpenConversation: () -> Unit,
    onOpenModels: () -> Unit,
    onOpenMemory: () -> Unit,
    onOpenSubscription: () -> Unit,
    onOpenOnboarding: () -> Unit,
    modifier: Modifier = Modifier
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            OutlinedCard(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(22.dp),
                colors = CardDefaults.outlinedCardColors(
                    containerColor = Color.Transparent
                ),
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
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "My robots",
                                style = MaterialTheme.typography.headlineSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Manage connections and voice",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        StatusPill(
                            label = "${state.robots.size}/${state.maxRobots} Paired",
                            containerColor = if (state.robots.isNotEmpty()) {
                                MaterialTheme.colorScheme.tertiaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            },
                            contentColor = if (state.robots.isNotEmpty()) {
                                MaterialTheme.colorScheme.onTertiaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val audioColor = when (state.audioState) {
                            AudioPipelineState.SPEAKING -> MaterialTheme.colorScheme.secondary
                            AudioPipelineState.LISTENING,
                            AudioPipelineState.TRANSCRIBING -> MaterialTheme.colorScheme.tertiary
                            AudioPipelineState.BARGE_IN_INTERRUPTED -> MaterialTheme.colorScheme.error
                            AudioPipelineState.IDLE -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        StatusPill(
                            label = if (state.audioState == AudioPipelineState.LISTENING) {
                                if (state.activeAudioRouting?.source?.name == "ROBOT_MIC_WIFI") "Robot mic selected" else "Phone mic selected"
                            } else state.audioState.name.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() },
                            containerColor = MaterialTheme.colorScheme.surfaceVariant,
                            contentColor = audioColor,
                            borderColor = audioColor.copy(alpha = 0.5f)
                        )
                        state.activeAudioRouting?.let { route ->
                            StatusPill(
                                label = routeLabel(route.source.name, route.sink.name),
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                        AssistChip(
                            onClick = onToggleLanguage,
                            label = {
                                Text(if (state.language == BuddyLanguage.TAMIL) "Voice: தமிழ் (ta-IN)" else "Voice: English (en-US)")
                            }
                        )
                        if (state.currentDateLabel.isNotBlank()) {
                            StatusPill(
                                label = "${state.currentDateLabel} • Web ${if (state.webGroundingEnabled) "ON" else "OFF"}",
                                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                        }
                    }
                }
            }
        }

        state.statusBanner?.let { banner ->
            item {
                val isAlert = banner.contains("STOP", ignoreCase = true)
                OutlinedCard(
                    colors = CardDefaults.outlinedCardColors(
                        containerColor = if (isAlert) {
                            MaterialTheme.colorScheme.errorContainer
                        } else {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
                        }
                    ),
                    border = BorderStroke(
                        1.dp,
                        if (isAlert) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = banner,
                        modifier = Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (isAlert) {
                            MaterialTheme.colorScheme.onErrorContainer
                        } else {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        }
                    )
                }
            }
        }

        item {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(onClick = onOpenPairing) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Pair Robot")
                }
                OutlinedButton(
                    onClick = onOpenConversation,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.6f))
                ) {
                    Icon(Icons.Default.Chat, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Talk")
                }
                OutlinedButton(
                    onClick = onOpenModels,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.6f))
                ) {
                    Icon(Icons.Default.Memory, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Models")
                }
                AssistChip(
                    onClick = onOpenMemory,
                    leadingIcon = { Icon(Icons.Default.Psychology, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    label = { Text("Memory") },
                    colors = AssistChipDefaults.assistChipColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                        labelColor = MaterialTheme.colorScheme.onSurface
                    )
                )
                AssistChip(
                    onClick = onOpenSubscription,
                    leadingIcon = {
                        Icon(
                            Icons.Default.WorkspacePremium,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(16.dp)
                        )
                    },
                    label = { Text("Quota & Plan") },
                    colors = AssistChipDefaults.assistChipColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                        labelColor = MaterialTheme.colorScheme.onSurface
                    )
                )
                AssistChip(
                    onClick = onOpenOnboarding,
                    leadingIcon = {
                        Icon(
                            Icons.Default.Person,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.size(16.dp)
                        )
                    },
                    label = { Text("Account & Consent") },
                    colors = AssistChipDefaults.assistChipColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                        labelColor = MaterialTheme.colorScheme.onSurface
                    )
                )
            }
        }

        if (state.robots.isEmpty()) {
            item {
                OutlinedCard(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                Icons.Default.Hub,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Text("No paired robots yet", style = MaterialTheme.typography.titleMedium)
                        }
                        Text(
                            "Pair an ESP32-S3 Mini via BLE/Wi-Fi or connect a local simulator in Pairing to start isolated multi-robot conversations.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Button(onClick = onOpenPairing) {
                            Text("Go to Pairing")
                        }
                    }
                }
            }
        } else {
            items(state.robots, key = { it.robotId }) { robot ->
                RobotSessionCard(
                    robot = robot,
                    isActive = robot.robotId == state.activeRobotId,
                    onSelect = { onSelectRobot(robot.robotId) },
                    onQuickCommand = { cmd -> onSendRobotCommand(robot.robotId, cmd) },
                    onEmergencyStop = { onEmergencyStop(robot.robotId) },
                    onOpenConversation = {
                        onSelectRobot(robot.robotId)
                        onOpenConversation()
                    },
                    onUnpair = { onUnpairRobot(robot.robotId) }
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RobotSessionCard(
    robot: RobotSessionState,
    isActive: Boolean,
    onSelect: () -> Unit,
    onQuickCommand: (String) -> Unit,
    onEmergencyStop: () -> Unit,
    onOpenConversation: () -> Unit,
    onUnpair: () -> Unit
) {
    val borderColor = when {
        robot.safetyStopActive -> MaterialTheme.colorScheme.error
        isActive -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.outlineVariant
    }

    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        border = BorderStroke(if (isActive || robot.safetyStopActive) 1.5.dp else 1.dp, borderColor),
        colors = CardDefaults.outlinedCardColors(
            containerColor = if (isActive) {
                MaterialTheme.colorScheme.surface
            } else {
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
            }
        )
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (isActive) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        }
                    ) {
                        Icon(
                            Icons.Default.SmartToy,
                            contentDescription = null,
                            tint = if (isActive) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.padding(8.dp)
                        )
                    }
                    Column {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = robot.displayName,
                                style = MaterialTheme.typography.titleMedium
                            )
                            if (isActive) {
                                StatusPill(
                                    label = "ACTIVE",
                                    containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                                )
                            }
                        }
                        Text(
                            text = "${robot.robotId}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                AiModePill(robot.activeAiMode)
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val isConnected = robot.connectionMode == RobotConnectionMode.WIFI_WEBSOCKET ||
                    robot.connectionMode == RobotConnectionMode.BLE_BOOTSTRAP
                StatusPill(
                    label = if (isConnected) "Connected" else "Disconnected",
                    containerColor = if (isConnected) {
                        MaterialTheme.colorScheme.tertiaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                    contentColor = if (isConnected) {
                        MaterialTheme.colorScheme.onTertiaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
                StatusPill(
                    label = robot.batteryPercent?.let { "Battery $it%" } ?: "Battery unknown",
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    icon = {
                        Icon(
                            Icons.Default.BatteryChargingFull,
                            contentDescription = null,
                            modifier = Modifier.size(13.dp),
                            tint = MaterialTheme.colorScheme.tertiary
                        )
                    }
                )
                robot.wifiRssi?.let { rssi ->
                    StatusPill(
                        label = "Wi-Fi $rssi dBm",
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                        contentColor = MaterialTheme.colorScheme.primary,
                        icon = {
                            Icon(
                                Icons.Default.Wifi,
                                contentDescription = null,
                                modifier = Modifier.size(13.dp),
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    )
                }
                StatusPill(
                    label = "OLED 1.3\" + L298N",
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.tertiary,
                    icon = {
                        Icon(
                            Icons.Default.DirectionsCar,
                            contentDescription = null,
                            modifier = Modifier.size(13.dp),
                            tint = MaterialTheme.colorScheme.tertiary
                        )
                    }
                )
                StatusPill(
                    label = "Turns: ${robot.contextTurns.size}",
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                )
                StatusPill(
                    label = routeLabel(robot.preferredAudioSource, robot.preferredAudioSink),
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.primary,
                    icon = {
                        Icon(
                            Icons.Default.GraphicEq,
                            contentDescription = null,
                            modifier = Modifier.size(13.dp),
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                )
                if (robot.safetyStopActive) {
                    StatusPill(
                        label = "SAFETY STOP ACTIVE",
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        borderColor = MaterialTheme.colorScheme.error
                    )
                }
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (!isActive) {
                    OutlinedButton(onClick = onSelect) {
                        Text("Activate")
                    }
                }
                Button(onClick = onOpenConversation) {
                    Text("Talk & drive")
                }
                Button(
                    onClick = onEmergencyStop,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                ) {
                    Icon(Icons.Default.StopCircle, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("STOP")
                }
                var confirm by remember(robot.robotId) { mutableStateOf(false) }
                if (confirm) {
                    AlertDialog(
                        onDismissRequest = { confirm = false },
                        title = { Text("Unpair ${robot.displayName}?") },
                        text = { Text("You’ll need to pair this robot again to control it.") },
                        confirmButton = { TextButton(onClick = { confirm = false; onUnpair() }) { Text("Unpair") } },
                        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } }
                    )
                }
                TextButton(onClick = { confirm = true }) {
                    Text("Unpair", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun AiModePill(mode: AiExecutionMode) {
    val (label, bg, fg) = when (mode) {
        AiExecutionMode.LOCAL_QWEN -> Triple(
            "Local Qwen",
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer
        )
        AiExecutionMode.CLOUD_GEMINI_LIVE -> Triple(
            "Gemini Live",
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer
        )
        AiExecutionMode.ESP32_OFFLINE_FALLBACK -> Triple(
            "ESP32 Offline",
            AmberContainer,
            AmberOnContainer
        )
    }
    StatusPill(label = label, containerColor = bg, contentColor = fg)
}

@Composable
private fun StatusPill(
    label: String,
    containerColor: Color,
    contentColor: Color,
    borderColor: Color? = null,
    icon: (@Composable () -> Unit)? = null
) {
    Surface(
        shape = RoundedCornerShape(50),
        color = containerColor,
        border = borderColor?.let { BorderStroke(1.dp, it) }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            icon?.invoke()
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = contentColor
            )
        }
    }
}


private fun routeLabel(source: String, sink: String): String {
    val mic = if (source == "ROBOT_MIC_WIFI") "Robot mic" else "Phone mic"
    val speaker = if (sink == "ROBOT_SPEAKER_WIFI") "robot speaker" else "phone speaker"
    return "$mic → $speaker"
}
