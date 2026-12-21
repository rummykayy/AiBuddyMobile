package com.buddy.mobile.ai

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.DirectionsCar
import androidx.compose.material.icons.rounded.Explore
import androidx.compose.material.icons.rounded.Lightbulb
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.School
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SmartToy
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material.icons.rounded.VolumeOff
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.buddy.mobile.core.common.BuddyRuntimeConfig
import com.buddy.mobile.core.common.BuddyTraceBus
import com.buddy.mobile.core.common.MaviModeConfig
import com.buddy.mobile.core.common.MaviRobotMode
import com.buddy.mobile.core.common.TraceCategory
import com.buddy.mobile.core.common.WakeWordCoordinator

private fun modeIcon(mode: MaviRobotMode): ImageVector = when (mode) {
    MaviRobotMode.COMPANION -> Icons.Rounded.SmartToy
    MaviRobotMode.TALKATIVE -> Icons.Rounded.RecordVoiceOver
    MaviRobotMode.SURVEILLANCE -> Icons.Rounded.Videocam
    MaviRobotMode.PATROL -> Icons.Rounded.Explore
    MaviRobotMode.SENTRY -> Icons.Rounded.Shield
    MaviRobotMode.FOCUS -> Icons.Rounded.School
    MaviRobotMode.QUIET -> Icons.Rounded.Bedtime
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RobotModesScreen(
    modifier: Modifier = Modifier
) {
    val prefs by BuddyRuntimeConfig.prefs.collectAsState()
    val activeMode = prefs.robotMode
    val activeConfig = prefs.configFor(activeMode)

    fun selectMode(mode: MaviRobotMode) {
        BuddyRuntimeConfig.update { it.copy(robotMode = mode) }
        if (mode == MaviRobotMode.TALKATIVE) {
            WakeWordCoordinator.activateConversationWindow(durationMs = mode.defaultWakeWindowMs)
        } else if (!prefs.configFor(mode).micEnabled) {
            WakeWordCoordinator.disarmToWakeWord()
        }
        BuddyTraceBus.record(
            category = TraceCategory.SYSTEM,
            title = "Robot Scene -> ${mode.displayName}",
            detail = mode.description
        )
    }

    fun updateConfig(mode: MaviRobotMode, transform: (MaviModeConfig) -> MaviModeConfig) {
        BuddyRuntimeConfig.update { cur ->
            val updated = transform(cur.configFor(mode))
            cur.copy(modeConfigs = cur.modeConfigs + (mode to updated))
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            OutlinedCard(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.outlinedCardColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                ),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f))
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "Active Scene: ${activeMode.displayName}",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = activeMode.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        SceneStatusPill("Light", activeConfig.oledLightEnabled)
                        SceneStatusPill("Mic", activeConfig.micEnabled)
                        SceneStatusPill("Speaker", activeConfig.speakerEnabled)
                        SceneStatusPill("Wheels", activeConfig.motorsEnabled)
                        SceneStatusPill("Camera", activeConfig.cameraEnabled)
                    }
                }
            }
        }

        items(MaviRobotMode.entries, key = { it.wireName }) { mode ->
            val selected = mode == activeMode
            val cfg = prefs.configFor(mode)
            OutlinedCard(
                onClick = { selectMode(mode) },
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.outlinedCardColors(
                    containerColor = if (selected) {
                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
                    } else {
                        MaterialTheme.colorScheme.surface
                    }
                ),
                border = BorderStroke(
                    width = if (selected) 1.5.dp else 1.dp,
                    color = if (selected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.outlineVariant
                    }
                )
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = modeIcon(mode),
                            contentDescription = mode.displayName,
                            tint = if (selected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.size(26.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = mode.displayName,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = mode.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (selected) {
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = MaterialTheme.colorScheme.primary
                            ) {
                                Text(
                                    text = "ACTIVE",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }

                    if (selected) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        SceneToggleRow(
                            icon = Icons.Rounded.Lightbulb,
                            title = "OLED / Light",
                            subtitle = if (cfg.oledLightEnabled) "Display & face active" else "Dimmed / light off",
                            checked = cfg.oledLightEnabled,
                            onCheckedChange = { on -> updateConfig(mode) { it.copy(oledLightEnabled = on) } }
                        )
                        SceneToggleRow(
                            icon = if (cfg.micEnabled) Icons.Rounded.Mic else Icons.Rounded.MicOff,
                            title = "Microphone",
                            subtitle = if (cfg.micEnabled) "Listening for voice" else "Muted in this scene",
                            checked = cfg.micEnabled,
                            onCheckedChange = { on ->
                                updateConfig(mode) { it.copy(micEnabled = on) }
                                if (!on) WakeWordCoordinator.disarmToWakeWord()
                            }
                        )
                        SceneToggleRow(
                            icon = if (cfg.speakerEnabled) Icons.Rounded.VolumeUp else Icons.Rounded.VolumeOff,
                            title = "Speaker",
                            subtitle = if (cfg.speakerEnabled) "Voice & chimes enabled" else "Silent mode",
                            checked = cfg.speakerEnabled,
                            onCheckedChange = { on -> updateConfig(mode) { it.copy(speakerEnabled = on) } }
                        )
                        SceneToggleRow(
                            icon = if (cfg.motorsEnabled) Icons.Rounded.DirectionsCar else Icons.Rounded.Security,
                            title = "Wheels / Motion",
                            subtitle = if (cfg.motorsEnabled) "Allowed to drive" else "Safety locked (0 PWM)",
                            checked = cfg.motorsEnabled,
                            onCheckedChange = { on -> updateConfig(mode) { it.copy(motorsEnabled = on) } }
                        )
                        SceneToggleRow(
                            icon = if (cfg.cameraEnabled) Icons.Rounded.Videocam else Icons.Rounded.VideocamOff,
                            title = "Camera / Surveillance",
                            subtitle = if (cfg.cameraEnabled) "Photo capture ready" else "Camera off (privacy)",
                            checked = cfg.cameraEnabled,
                            onCheckedChange = { on -> updateConfig(mode) { it.copy(cameraEnabled = on) } }
                        )
                        if (cfg.cameraEnabled) {
                            OutlinedTextField(
                                value = prefs.cameraUrl,
                                onValueChange = { url -> BuddyRuntimeConfig.update { it.copy(cameraUrl = url.trim()) } },
                                label = { Text("ESP32-CAM Snapshot URL") },
                                placeholder = { Text("http://192.168.18.200/capture") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SceneStatusPill(label: String, enabled: Boolean) {
    Surface(
        shape = RoundedCornerShape(50),
        color = if (enabled) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        },
        border = BorderStroke(
            1.dp,
            if (enabled) MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
            else MaterialTheme.colorScheme.outlineVariant
        )
    ) {
        Text(
            text = "$label: ${if (enabled) "ON" else "OFF"}",
            style = MaterialTheme.typography.labelSmall,
            color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

@Composable
private fun SceneToggleRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = title,
            tint = if (checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(text = subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.size(4.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
