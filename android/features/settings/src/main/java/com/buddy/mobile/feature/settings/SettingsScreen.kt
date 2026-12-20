package com.buddy.mobile.feature.settings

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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material.icons.filled.WorkspacePremium
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.buddy.mobile.ai.audio.AudioSink
import com.buddy.mobile.ai.audio.AudioSource
import com.buddy.mobile.core.common.BuddyLanguage
import com.buddy.mobile.core.common.MaviRobotMode

@Composable
fun SettingsRoute(
    onOpenOnboarding: () -> Unit,
    onOpenMemory: () -> Unit,
    onOpenSubscription: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: SettingsViewModel = hiltViewModel()
) {
    val settings by viewModel.settings.collectAsState()
    SettingsScreen(
        settings = settings,
        onSelectDefaultSource = viewModel::setDefaultAudioSource,
        onSelectDefaultSink = viewModel::setDefaultAudioSink,
        onSelectRobotMode = viewModel::setRobotMode,
        onCameraUrlChange = viewModel::setCameraUrl,
        onSelectLanguage = viewModel::setLanguage,
        onToggleWakeWord = viewModel::setEnableWakeWord,
        onToggleWebGrounding = viewModel::setEnableWebSearchGrounding,
        onToggleLaptopTrace = viewModel::setEnableLaptopTraceStream,
        onLaptopTraceUrlChange = viewModel::setLaptopTraceUrl,
        onSendTestTrace = viewModel::sendTestTrace,
        onToggleStreamAudioToCloud = viewModel::setStreamRawAudioToCloud,
        onToggleGeminiLive = viewModel::setEnableGeminiLive,
        onToggleWifiOnly = viewModel::setWifiOnlyDownloads,
        onToggleDevPlaintextWs = viewModel::setAllowDevPlaintextWs,
        onOpenOnboarding = onOpenOnboarding,
        onOpenMemory = onOpenMemory,
        onOpenSubscription = onOpenSubscription,
        modifier = modifier
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    settings: BuddySettings,
    onSelectDefaultSource: (AudioSource) -> Unit,
    onSelectDefaultSink: (AudioSink) -> Unit,
    onSelectRobotMode: (MaviRobotMode) -> Unit = {},
    onCameraUrlChange: (String) -> Unit = {},
    onSelectLanguage: (BuddyLanguage) -> Unit = {},
    onToggleWakeWord: (Boolean) -> Unit = {},
    onToggleWebGrounding: (Boolean) -> Unit = {},
    onToggleLaptopTrace: (Boolean) -> Unit = {},
    onLaptopTraceUrlChange: (String) -> Unit = {},
    onSendTestTrace: () -> Unit = {},
    onToggleStreamAudioToCloud: (Boolean) -> Unit,
    onToggleGeminiLive: (Boolean) -> Unit,
    onToggleWifiOnly: (Boolean) -> Unit,
    onToggleDevPlaintextWs: (Boolean) -> Unit,
    onOpenOnboarding: () -> Unit,
    onOpenMemory: () -> Unit,
    onOpenSubscription: () -> Unit,
    modifier: Modifier = Modifier
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            OutlinedCard(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Settings & Privacy", style = MaterialTheme.typography.headlineSmall)
                    Text(
                        "Local-First Privacy Defaults • Explicit Audio Routing",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }

        item {
            OutlinedCard(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Robot Mode & Surveillance",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        "${settings.robotMode.displayName}: ${settings.robotMode.description}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        MaviRobotMode.entries.forEach { mode ->
                            FilterChip(
                                selected = settings.robotMode == mode,
                                onClick = { onSelectRobotMode(mode) },
                                label = { Text(mode.displayName) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            )
                        }
                    }
                    OutlinedTextField(
                        value = settings.cameraUrl,
                        onValueChange = onCameraUrlChange,
                        label = { Text("ESP32-CAM Snapshot URL") },
                        placeholder = { Text("http://192.168.18.200/capture") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        item {
            OutlinedCard(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Voice & AI Language",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        "Controls speech recognition, AI reply language, and ESP32 speaker TTS voice.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        BuddyLanguage.entries.forEach { lang ->
                            FilterChip(
                                selected = settings.language == lang,
                                onClick = { onSelectLanguage(lang) },
                                leadingIcon = {
                                    Icon(Icons.Default.Language, contentDescription = null, modifier = Modifier.size(16.dp))
                                },
                                label = { Text("${lang.displayName} (${lang.nativeName})") },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            )
                        }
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
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(Icons.Default.Public, contentDescription = null, tint = MaterialTheme.colorScheme.tertiary, modifier = Modifier.size(18.dp))
                        Text(
                            "Internet Knowledge & Date Grounding",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.tertiary
                        )
                    }
                    SettingToggleRow(
                        title = "Require Wake Word (\"Mavi\")",
                        subtitle = "Ignores background room noise until you say \"Mavi\", then keeps conversation active for 30s",
                        checked = settings.enableWakeWord,
                        onCheckedChange = onToggleWakeWord
                    )
                    SettingToggleRow(
                        title = "Live Date, Time & Web Search Grounding",
                        subtitle = "Injects current day/date and fetches live internet facts when online",
                        checked = settings.enableWebSearchGrounding,
                        onCheckedChange = onToggleWebGrounding
                    )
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
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(Icons.Default.BugReport, contentDescription = null, tint = MaterialTheme.colorScheme.secondary, modifier = Modifier.size(18.dp))
                        Text(
                            "Laptop Admin Trace Console",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                    SettingToggleRow(
                        title = "Stream live ESP32 & AI transactions",
                        subtitle = "Sends real-time WS, BLE, Mic, STT, TTS, and Web logs to laptop Admin UI",
                        checked = settings.enableLaptopTraceStream,
                        onCheckedChange = onToggleLaptopTrace
                    )
                    OutlinedTextField(
                        value = settings.laptopTraceUrl,
                        onValueChange = onLaptopTraceUrlChange,
                        label = { Text("Laptop Admin Server URL") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedButton(onClick = onSendTestTrace, modifier = Modifier.fillMaxWidth()) {
                        Text("Send Test Trace Ping to Laptop")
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
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Default Audio Routing",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    val micColors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.onTertiaryContainer,
                        selectedLeadingIconColor = MaterialTheme.colorScheme.tertiary
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = settings.defaultAudioSource == AudioSource.ROBOT_MIC_WIFI,
                            onClick = { onSelectDefaultSource(AudioSource.ROBOT_MIC_WIFI) },
                            leadingIcon = { Icon(Icons.Default.Mic, contentDescription = null, modifier = Modifier.size(15.dp)) },
                            label = { Text("Robot Mic (Wi-Fi)") },
                            colors = micColors
                        )
                        FilterChip(
                            selected = settings.defaultAudioSource == AudioSource.PHONE_MIC,
                            onClick = { onSelectDefaultSource(AudioSource.PHONE_MIC) },
                            leadingIcon = { Icon(Icons.Default.Mic, contentDescription = null, modifier = Modifier.size(15.dp)) },
                            label = { Text("Phone Mic") },
                            colors = micColors
                        )
                    }
                    val sinkColors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        selectedLeadingIconColor = MaterialTheme.colorScheme.primary
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = settings.defaultAudioSink == AudioSink.ROBOT_SPEAKER_WIFI,
                            onClick = { onSelectDefaultSink(AudioSink.ROBOT_SPEAKER_WIFI) },
                            leadingIcon = { Icon(Icons.Default.Speaker, contentDescription = null, modifier = Modifier.size(15.dp)) },
                            label = { Text("Robot Speaker (Wi-Fi)") },
                            colors = sinkColors
                        )
                        FilterChip(
                            selected = settings.defaultAudioSink == AudioSink.PHONE_SPEAKER,
                            onClick = { onSelectDefaultSink(AudioSink.PHONE_SPEAKER) },
                            leadingIcon = { Icon(Icons.Default.Speaker, contentDescription = null, modifier = Modifier.size(15.dp)) },
                            label = { Text("Phone Speaker") },
                            colors = sinkColors
                        )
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
                        "Privacy & Cloud Controls",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    SettingToggleRow(
                        title = "Stream raw microphone audio to cloud",
                        subtitle = "Off by default for privacy; uses on-device VAD + STT",
                        checked = settings.streamRawAudioToCloud,
                        onCheckedChange = onToggleStreamAudioToCloud
                    )
                    SettingToggleRow(
                        title = "Allow Gemini Live when online & authorized",
                        subtitle = "Complex queries route to Gemini Live when quota allows",
                        checked = settings.enableGeminiLiveWhenAuthorized,
                        onCheckedChange = onToggleGeminiLive
                    )
                    SettingToggleRow(
                        title = "Wi-Fi only GGUF model downloads",
                        subtitle = "Avoids metered cellular charges",
                        checked = settings.wifiOnlyModelDownloads,
                        onCheckedChange = onToggleWifiOnly
                    )
                    SettingToggleRow(
                        title = "Allow dev ws:// LAN testing",
                        subtitle = "Production builds require wss:// TLS",
                        checked = settings.allowDevPlaintextWs,
                        onCheckedChange = onToggleDevPlaintextWs
                    )
                }
            }
        }

        item {
            OutlinedCard(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Account, Memory & Plan",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.tertiary
                    )
                    OutlinedButton(
                        onClick = onOpenOnboarding,
                        modifier = Modifier.fillMaxWidth(),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.5f))
                    ) {
                        Icon(Icons.Default.AccountCircle, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Onboarding, Auth & Consent")
                    }
                    OutlinedButton(
                        onClick = onOpenMemory,
                        modifier = Modifier.fillMaxWidth(),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f))
                    ) {
                        Icon(Icons.Default.DeleteSweep, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Memory Inspection & Deletion")
                    }
                    OutlinedButton(
                        onClick = onOpenSubscription,
                        modifier = Modifier.fillMaxWidth(),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.5f))
                    ) {
                        Icon(Icons.Default.WorkspacePremium, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Subscription & Gemini Quota")
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
