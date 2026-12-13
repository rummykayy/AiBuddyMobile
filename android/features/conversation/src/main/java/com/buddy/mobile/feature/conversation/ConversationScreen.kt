package com.buddy.mobile.feature.conversation

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import com.buddy.mobile.ai.audio.AudioPipelineState
import com.buddy.mobile.ai.audio.AudioSink
import com.buddy.mobile.ai.audio.AudioSource
import com.buddy.mobile.ai.conversation.TurnRole
import com.buddy.mobile.core.common.AiExecutionMode
import java.util.Locale

private val AmberContainer = Color(0xFF452707)
private val AmberOnContainer = Color(0xFFFDE68A)
private val AmberBorder = Color(0xFFF59E0B)

@Composable
fun ConversationRoute(
    modifier: Modifier = Modifier,
    viewModel: ConversationViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsState()
    ConversationScreen(
        state = state,
        onSelectRobot = viewModel::selectRobot,
        onSelectSource = viewModel::setAudioSource,
        onSelectSink = viewModel::setAudioSink,
        onDraftChange = viewModel::updateDraft,
        onTogglePreferCloud = viewModel::togglePreferCloud,
        onSend = viewModel::sendDraft,
        onQuickCommand = viewModel::sendQuickCommand,
        onEmergencyStop = viewModel::triggerEmergencyStop,
        onBargeIn = viewModel::triggerBargeIn,
        onClearContext = viewModel::clearActiveRobotContext,
        onMicListeningChanged = viewModel::onMicListeningChanged,
        onPartialTranscript = viewModel::onPartialTranscript,
        onVoiceTranscript = viewModel::onVoiceTranscript,
        onMicError = viewModel::onMicError,
        onToggleRobotMic = viewModel::toggleRobotMicListening,
        modifier = modifier
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ConversationScreen(
    state: ConversationUiState,
    onSelectRobot: (String) -> Unit,
    onSelectSource: (AudioSource) -> Unit,
    onSelectSink: (AudioSink) -> Unit,
    onDraftChange: (String) -> Unit,
    onTogglePreferCloud: (Boolean) -> Unit,
    onSend: () -> Unit,
    onQuickCommand: (String) -> Unit,
    onEmergencyStop: () -> Unit,
    onBargeIn: () -> Unit,
    onClearContext: () -> Unit,
    onMicListeningChanged: (Boolean) -> Unit,
    onPartialTranscript: (String?) -> Unit,
    onVoiceTranscript: (String) -> Unit,
    onMicError: (String) -> Unit,
    onToggleRobotMic: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val latestOnMicListeningChanged by rememberUpdatedState(onMicListeningChanged)
    val latestOnPartialTranscript by rememberUpdatedState(onPartialTranscript)
    val latestOnVoiceTranscript by rememberUpdatedState(onVoiceTranscript)
    val latestOnMicError by rememberUpdatedState(onMicError)

    val speechRecognizer = remember(context) {
        runCatching {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    SpeechRecognizer.isOnDeviceRecognitionAvailable(context) ->
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(context)

                SpeechRecognizer.isRecognitionAvailable(context) ->
                    SpeechRecognizer.createSpeechRecognizer(context)

                else -> null
            }
        }.getOrNull()
    }

    DisposableEffect(speechRecognizer) {
        speechRecognizer?.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() {
                latestOnMicListeningChanged(false)
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                if (!partial.isNullOrEmpty()) {
                    latestOnPartialTranscript(partial)
                }
            }

            override fun onResults(results: Bundle?) {
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (text.isNotEmpty()) {
                    latestOnVoiceTranscript(text)
                } else {
                    latestOnMicListeningChanged(false)
                }
            }

            override fun onError(error: Int) {
                val message = when (error) {
                    SpeechRecognizer.ERROR_AUDIO -> "Microphone audio capture error"
                    SpeechRecognizer.ERROR_CLIENT -> "Speech recognizer error"
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission required"
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech recognition network error"
                    SpeechRecognizer.ERROR_NO_MATCH -> "No speech recognized — try again"
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recognizer is busy"
                    SpeechRecognizer.ERROR_SERVER -> "Speech recognition server error"
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Speech timeout — try speaking closer"
                    else -> "Speech recognition failed ($error)"
                }
                latestOnMicError(message)
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        onDispose {
            runCatching { speechRecognizer?.cancel() }
            runCatching { speechRecognizer?.destroy() }
        }
    }

    val startPhoneSpeechRecognition: () -> Unit = {
        if (speechRecognizer == null) {
            latestOnMicError("Speech recognition service unavailable on this device")
        } else {
            latestOnMicListeningChanged(true)
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            runCatching {
                speechRecognizer.startListening(intent)
            }.onFailure { err ->
                latestOnMicError("Could not start microphone: ${err.message}")
            }
        }
    }

    val recordAudioPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startPhoneSpeechRecognition()
        } else {
            latestOnMicError("Microphone permission denied")
        }
    }
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Header Hero Bar
        OutlinedCard(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Conversation & Voice", style = MaterialTheme.typography.titleMedium)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val audioColor = when (state.audioState) {
                            AudioPipelineState.SPEAKING -> MaterialTheme.colorScheme.secondary
                            AudioPipelineState.LISTENING,
                            AudioPipelineState.TRANSCRIBING -> MaterialTheme.colorScheme.tertiary
                            AudioPipelineState.BARGE_IN_INTERRUPTED -> MaterialTheme.colorScheme.error
                            AudioPipelineState.IDLE -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        ModeBadge(
                            label = state.audioState.name,
                            containerColor = MaterialTheme.colorScheme.surfaceVariant,
                            contentColor = audioColor
                        )
                        ModeBadge(
                            label = state.activeRobot?.displayName ?: "No Robot",
                            containerColor = if (state.activeRobot != null) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            },
                            contentColor = if (state.activeRobot != null) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                        if (state.activeRobot != null) {
                            ModeBadge(
                                label = if (state.isWebSocketConnected) "WS: Online" else "WS: Offline",
                                containerColor = if (state.isWebSocketConnected) {
                                    MaterialTheme.colorScheme.tertiaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                },
                                contentColor = if (state.isWebSocketConnected) {
                                    MaterialTheme.colorScheme.onTertiaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        onClick = onBargeIn,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.6f))
                    ) {
                        Icon(Icons.Default.VolumeOff, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Barge-In")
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
                }
            }
        }

        if (state.robots.isNotEmpty()) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(state.robots, key = { it.robotId }) { robot ->
                    val selected = robot.robotId == state.activeRobot?.robotId
                    FilterChip(
                        selected = selected,
                        onClick = { onSelectRobot(robot.robotId) },
                        label = { Text(robot.displayName) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    )
                }
            }
        }

        // Explicit Audio Source & Sink routing controls
        OutlinedCard(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "Explicit Audio Routing",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val chipColors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.onTertiaryContainer,
                        selectedLeadingIconColor = MaterialTheme.colorScheme.tertiary
                    )
                    FilterChip(
                        selected = state.audioSource == AudioSource.ROBOT_MIC_WIFI,
                        onClick = { onSelectSource(AudioSource.ROBOT_MIC_WIFI) },
                        leadingIcon = { Icon(Icons.Default.Mic, contentDescription = null, modifier = Modifier.size(15.dp)) },
                        label = { Text("Robot Mic (Wi-Fi)") },
                        colors = chipColors
                    )
                    FilterChip(
                        selected = state.audioSource == AudioSource.PHONE_MIC,
                        onClick = { onSelectSource(AudioSource.PHONE_MIC) },
                        leadingIcon = { Icon(Icons.Default.Mic, contentDescription = null, modifier = Modifier.size(15.dp)) },
                        label = { Text("Phone Mic") },
                        colors = chipColors
                    )
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val sinkChipColors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        selectedLeadingIconColor = MaterialTheme.colorScheme.primary
                    )
                    FilterChip(
                        selected = state.audioSink == AudioSink.ROBOT_SPEAKER_WIFI,
                        onClick = { onSelectSink(AudioSink.ROBOT_SPEAKER_WIFI) },
                        leadingIcon = { Icon(Icons.Default.Speaker, contentDescription = null, modifier = Modifier.size(15.dp)) },
                        label = { Text("Robot Speaker (Wi-Fi)") },
                        colors = sinkChipColors
                    )
                    FilterChip(
                        selected = state.audioSink == AudioSink.PHONE_SPEAKER,
                        onClick = { onSelectSink(AudioSink.PHONE_SPEAKER) },
                        leadingIcon = { Icon(Icons.Default.Speaker, contentDescription = null, modifier = Modifier.size(15.dp)) },
                        label = { Text("Phone Speaker") },
                        colors = sinkChipColors
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Prefer Gemini Live (Cloud)",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (state.preferCloud) {
                            MaterialTheme.colorScheme.secondary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = onClearContext) { Text("Clear Context") }
                        Switch(checked = state.preferCloud, onCheckedChange = onTogglePreferCloud)
                    }
                }
            }
        }

        state.lastEventBanner?.let { banner ->
            val isSafety = banner.contains("SAFETY", ignoreCase = true) || banner.contains("error", ignoreCase = true)
            val isCloud = banner.contains("GEMINI", ignoreCase = true)
            val isOffline = banner.contains("ESP32", ignoreCase = true)
            val bg = when {
                isSafety -> MaterialTheme.colorScheme.errorContainer
                isCloud -> MaterialTheme.colorScheme.secondaryContainer
                isOffline -> AmberContainer
                else -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f)
            }
            val fg = when {
                isSafety -> MaterialTheme.colorScheme.onErrorContainer
                isCloud -> MaterialTheme.colorScheme.onSecondaryContainer
                isOffline -> AmberOnContainer
                else -> MaterialTheme.colorScheme.onPrimaryContainer
            }
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = bg,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = banner,
                    style = MaterialTheme.typography.labelMedium,
                    color = fg,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                )
            }
        }

        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("forward", "turn left", "turn right", "nod").forEach { cmd ->
                AssistChip(
                    onClick = { onQuickCommand(cmd) },
                    label = { Text(cmd) },
                    colors = AssistChipDefaults.assistChipColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                        labelColor = MaterialTheme.colorScheme.primary
                    )
                )
            }
        }

        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (state.turns.isEmpty()) {
                item {
                    OutlinedCard(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.outlinedCardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                        ),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Text(
                            "No messages yet for ${state.activeRobot?.displayName ?: "selected robot"}. Context is strictly isolated per robot.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                }
            } else {
                items(state.turns, key = { it.id }) { turn ->
                    val isUser = turn.role == TurnRole.USER
                    val (bubbleBg, bubbleBorder, badgeBg, badgeFg, modeLabel) = when {
                        isUser -> BubbleColors(
                            bg = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f),
                            border = MaterialTheme.colorScheme.primary.copy(alpha = 0.55f),
                            badgeBg = MaterialTheme.colorScheme.primary,
                            badgeFg = MaterialTheme.colorScheme.onPrimary,
                            label = "You -> ${turn.robotId}"
                        )
                        turn.executionMode == AiExecutionMode.CLOUD_GEMINI_LIVE -> BubbleColors(
                            bg = MaterialTheme.colorScheme.surface,
                            border = MaterialTheme.colorScheme.secondary.copy(alpha = 0.7f),
                            badgeBg = MaterialTheme.colorScheme.secondaryContainer,
                            badgeFg = MaterialTheme.colorScheme.onSecondaryContainer,
                            label = "${turn.robotId} • Gemini Live"
                        )
                        turn.executionMode == AiExecutionMode.ESP32_OFFLINE_FALLBACK -> BubbleColors(
                            bg = MaterialTheme.colorScheme.surface,
                            border = AmberBorder.copy(alpha = 0.75f),
                            badgeBg = AmberContainer,
                            badgeFg = AmberOnContainer,
                            label = "${turn.robotId} • ESP32 Offline"
                        )
                        else -> BubbleColors(
                            bg = MaterialTheme.colorScheme.surface,
                            border = MaterialTheme.colorScheme.primary.copy(alpha = 0.5f),
                            badgeBg = MaterialTheme.colorScheme.primaryContainer,
                            badgeFg = MaterialTheme.colorScheme.onPrimaryContainer,
                            label = "${turn.robotId} • Local Qwen"
                        )
                    }

                    Box(
                        modifier = Modifier.fillMaxWidth(),
                        contentAlignment = if (isUser) Alignment.CenterEnd else Alignment.CenterStart
                    ) {
                        Surface(
                            shape = RoundedCornerShape(
                                topStart = 16.dp,
                                topEnd = 16.dp,
                                bottomStart = if (isUser) 16.dp else 4.dp,
                                bottomEnd = if (isUser) 4.dp else 16.dp
                            ),
                            color = bubbleBg,
                            border = BorderStroke(1.dp, bubbleBorder),
                            modifier = Modifier.widthIn(max = 320.dp)
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                ModeBadge(
                                    label = modeLabel,
                                    containerColor = badgeBg,
                                    contentColor = badgeFg
                                )
                                Text(
                                    text = turn.text,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }
            }
        }

        if (state.isMicListening || !state.partialTranscript.isNullOrBlank()) {
            val isRobotMicActive =
                state.audioSource == AudioSource.ROBOT_MIC_WIFI && state.isWebSocketConnected
            val listeningText = when {
                !state.partialTranscript.isNullOrBlank() -> "Listening: \"${state.partialTranscript}\""
                isRobotMicActive -> "Listening via Robot Mic (Wi-Fi) — tap mic to stop"
                else -> "Listening via Phone Mic — speak now..."
            }
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.tertiaryContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.GraphicEq,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = listeningText,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        val useRobotMic = state.audioSource == AudioSource.ROBOT_MIC_WIFI && state.isWebSocketConnected
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilledIconButton(
                onClick = {
                    if (useRobotMic) {
                        onToggleRobotMic()
                    } else if (state.isMicListening) {
                        runCatching { speechRecognizer?.stopListening() }
                        onMicListeningChanged(false)
                    } else if (
                        ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.RECORD_AUDIO
                        ) == PackageManager.PERMISSION_GRANTED
                    ) {
                        startPhoneSpeechRecognition()
                    } else {
                        recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                },
                enabled = !state.isRouting,
                modifier = Modifier.size(48.dp),
                colors = IconButtonDefaults.filledIconButtonColors(
                    containerColor = if (state.isMicListening) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.tertiary
                    },
                    contentColor = if (state.isMicListening) {
                        MaterialTheme.colorScheme.onError
                    } else {
                        MaterialTheme.colorScheme.onTertiary
                    }
                )
            ) {
                Icon(
                    imageVector = if (state.isMicListening) Icons.Default.Stop else Icons.Default.Mic,
                    contentDescription = if (state.isMicListening) {
                        "Stop listening"
                    } else if (useRobotMic) {
                        "Speak via Robot Mic"
                    } else {
                        "Speak via Phone Mic"
                    }
                )
            }
            OutlinedTextField(
                value = state.draftMessage,
                onValueChange = onDraftChange,
                placeholder = { Text("Ask Buddy or type 'stop' / 'turn left'...") },
                modifier = Modifier.weight(1f),
                singleLine = true,
                shape = RoundedCornerShape(14.dp)
            )
            FilledIconButton(
                onClick = onSend,
                enabled = !state.isRouting,
                colors = IconButtonDefaults.filledIconButtonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                )
            ) {
                Icon(Icons.Default.Send, contentDescription = "Send")
            }
        }
    }
}

private data class BubbleColors(
    val bg: Color,
    val border: Color,
    val badgeBg: Color,
    val badgeFg: Color,
    val label: String
)

@Composable
private fun ModeBadge(
    label: String,
    containerColor: Color,
    contentColor: Color
) {
    Surface(
        shape = RoundedCornerShape(50),
        color = containerColor
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = contentColor,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}
