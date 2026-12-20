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
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import com.buddy.mobile.ai.audio.AudioPipelineState
import com.buddy.mobile.ai.audio.AudioSink
import com.buddy.mobile.ai.audio.AudioSource
import com.buddy.mobile.ai.conversation.TurnRole
import com.buddy.mobile.core.common.AiExecutionMode
import com.buddy.mobile.core.common.BuddyLanguage
import com.buddy.mobile.core.common.MaviRobotMode
import com.buddy.mobile.core.common.BuddyTraceBus
import com.buddy.mobile.core.common.TraceCategory
import com.buddy.mobile.core.common.TraceLevel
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
        onWebChange = viewModel::setWebEnabled,
        onSend = viewModel::sendDraft,
        onDrive = viewModel::drive,
        onEmergencyStop = viewModel::triggerEmergencyStop,
        onBargeIn = viewModel::triggerBargeIn,
        onClearContext = viewModel::clearActiveRobotContext,
        onMicListeningChanged = viewModel::onMicListeningChanged,
        onPartialTranscript = viewModel::onPartialTranscript,
        onVoiceTranscript = viewModel::onVoiceTranscript,
        onMicError = viewModel::onMicError,
        onToggleRobotMic = viewModel::toggleRobotMicListening,
        onToggleMicMute = viewModel::toggleMicMute,
        onToggleLanguage = viewModel::toggleLanguage,
        onSelectMode = viewModel::setRobotMode,
        onToggleWakeWordState = viewModel::toggleWakeWordConversationState,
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
    onWebChange: (Boolean) -> Unit,
    onSend: () -> Unit,
    onDrive: (String, Int) -> Unit,
    onEmergencyStop: () -> Unit,
    onBargeIn: () -> Unit,
    onClearContext: () -> Unit,
    onMicListeningChanged: (Boolean) -> Unit,
    onPartialTranscript: (String?) -> Unit,
    onVoiceTranscript: (String) -> Unit,
    onMicError: (String) -> Unit,
    onToggleRobotMic: () -> Unit,
    onToggleMicMute: () -> Unit = {},
    onToggleLanguage: () -> Unit = {},
    onSelectMode: (MaviRobotMode) -> Unit = {},
    onToggleWakeWordState: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val latestOnMicListeningChanged by rememberUpdatedState(onMicListeningChanged)
    val latestOnPartialTranscript by rememberUpdatedState(onPartialTranscript)
    val latestOnVoiceTranscript by rememberUpdatedState(onVoiceTranscript)
    val latestOnMicError by rememberUpdatedState(onMicError)

    var showControls by rememberSaveable { mutableStateOf(false) }
    var showDrivePad by rememberSaveable { mutableStateOf(false) }
    val listState = rememberLazyListState()

    val speechRecognizer = remember(context) {
        runCatching {
            when {
                SpeechRecognizer.isRecognitionAvailable(context) ->
                    SpeechRecognizer.createSpeechRecognizer(context)

                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    SpeechRecognizer.isOnDeviceRecognitionAvailable(context) ->
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(context)

                else -> null
            }
        }.getOrNull()
    }

    DisposableEffect(speechRecognizer) {
        speechRecognizer?.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                BuddyTraceBus.record(TraceCategory.STT, "Phone Mic Ready")
            }
            override fun onBeginningOfSpeech() {
                BuddyTraceBus.record(TraceCategory.STT, "Phone Mic Speech Start")
            }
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
                BuddyTraceBus.record(
                    category = TraceCategory.STT,
                    title = if (text.isNotEmpty()) "Phone Mic Recognized" else "Phone Mic Empty",
                    detail = "text=\"$text\"",
                    level = if (text.isNotEmpty()) TraceLevel.INFO else TraceLevel.WARN
                )
                if (text.isNotEmpty()) {
                    latestOnVoiceTranscript(text)
                } else {
                    latestOnMicError("Didn't catch speech on Phone Mic — try again")
                }
            }

            override fun onError(error: Int) {
                val message = when (error) {
                    SpeechRecognizer.ERROR_AUDIO -> "Microphone audio capture error"
                    SpeechRecognizer.ERROR_CLIENT -> "Speech recognizer error"
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission required"
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech recognition network error"
                    SpeechRecognizer.ERROR_NO_MATCH -> "No speech recognized — try speaking closer"
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recognizer is busy"
                    SpeechRecognizer.ERROR_SERVER -> "Speech recognition server error"
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Speech timeout — try speaking closer"
                    else -> "Speech recognition failed ($error)"
                }
                BuddyTraceBus.record(
                    category = TraceCategory.STT,
                    title = "Phone Mic Error code=$error",
                    detail = message,
                    level = TraceLevel.WARN
                )
                latestOnMicError(message)
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        onDispose {
            runCatching { speechRecognizer?.cancel() }
            runCatching { speechRecognizer?.destroy() }
        }
    }

    val latestIsMicMuted by rememberUpdatedState(state.isMicMuted)
    LaunchedEffect(state.isMicMuted) {
        if (state.isMicMuted) {
            runCatching { speechRecognizer?.cancel() }
            latestOnMicListeningChanged(false)
        }
    }

    val startPhoneSpeechRecognition: () -> Unit = {
        if (latestIsMicMuted) {
            latestOnMicError("Microphone is muted — tap Mic button to unmute")
        } else if (speechRecognizer == null) {
            latestOnMicError("Speech recognition service unavailable on this device")
        } else {
            latestOnMicListeningChanged(true)
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                val langTag = state.language.tag
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, langTag)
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

    var startPhoneMicAfterGrant by remember { mutableStateOf(false) }
    val recordAudioPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        val shouldStartPhoneMic = startPhoneMicAfterGrant
        startPhoneMicAfterGrant = false
        if (granted) {
            if (shouldStartPhoneMic) startPhoneSpeechRecognition()
        } else {
            latestOnMicError("Microphone permission denied — allow in App Settings to enable voice STT")
        }
    }

    LaunchedEffect(Unit) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            startPhoneMicAfterGrant = false
            recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    LaunchedEffect(state.isWebSocketConnected) {
        if (!state.isWebSocketConnected) showDrivePad = false
    }

    LaunchedEffect(state.turns.size, showControls, showDrivePad) {
        if (showDrivePad || showControls) {
            listState.scrollToItem(0)
            return@LaunchedEffect
        }
        if (state.turns.isNotEmpty()) {
            val lastIdx = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
            listState.animateScrollToItem(lastIdx)
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
    ) {
        val compactScreen = maxWidth < 400.dp
        val bubbleMaxWidth = (maxWidth * 0.85f).coerceAtMost(520.dp)
        val horizontalPad = if (compactScreen) 12.dp else 16.dp

        Column(modifier = Modifier.fillMaxSize()) {
            // Compact sticky top bar (never hogs vertical space)
            Surface(
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 1.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = horizontalPad, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val robot = state.activeRobot
                    val isScrolled by remember {
                        derivedStateOf {
                            listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 40
                        }
                    }
                    AnimatedVisibility(visible = !isScrolled) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        robot?.displayName ?: "MAVI",
                                        style = MaterialTheme.typography.titleLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val link = if (state.isWebSocketConnected) "Online" else "Offline"
                                    val signal = if (state.isWebSocketConnected) robot?.wifiRssi?.let { " · $it dBm" }.orEmpty() else ""
                                    val voice = when {
                                        state.isMicMuted -> "Mic muted"
                                        !state.isWebSocketConnected && state.audioSource == AudioSource.ROBOT_MIC_WIFI -> "Reconnect in Pair"
                                        state.wakeWordEnabled && !state.isWakeWordConversationActive &&
                                            state.audioSource == AudioSource.ROBOT_MIC_WIFI -> "Standby"
                                        else -> state.audioState.name.lowercase().replace('_', ' ')
                                    }
                                    Text(
                                        "$link$signal · $voice",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                TextButton(
                                    onClick = { onTogglePreferCloud(!state.preferCloud) },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    modifier = Modifier.height(30.dp)
                                ) {
                                    Text(
                                        text = if (state.preferCloud) "Gemini" else "Local AI",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (state.preferCloud) {
                                            MaterialTheme.colorScheme.secondary
                                        } else {
                                            MaterialTheme.colorScheme.primary
                                        }
                                    )
                                }
                                TextButton(onClick = onToggleLanguage) {
                                    Text(if (state.language == BuddyLanguage.TAMIL) "தமிழ்" else "English")
                                }
                            }
                            val model = if (state.preferCloud) "Cloud preferred" else "Local LLM"
                            val wake = when {
                                state.isMicMuted -> "Mic muted"
                                state.audioSource == AudioSource.PHONE_MIC -> "Tap mic"
                                !state.isWebSocketConnected -> "Robot mic offline"
                                !state.wakeWordEnabled -> "Wake word off"
                                state.isWakeWordConversationActive -> "Live · 30s turns"
                                else -> "Say “Hey Mavi”"
                            }
                            Text(
                                "$model  ·  $wake  ·  " + if (state.webGroundingEnabled) "Web on" else "Web off",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                            LazyRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                items(MaviRobotMode.entries) { mode ->
                                    FilterChip(
                                        selected = state.robotMode == mode,
                                        onClick = { onSelectMode(mode) },
                                        label = {
                                            Text(
                                                text = mode.displayName,
                                                style = MaterialTheme.typography.labelSmall,
                                                maxLines = 1
                                            )
                                        },
                                        modifier = Modifier.height(32.dp)
                                    )
                                }
                            }
                            if (state.robotMode.cameraActive) {
                                Surface(
                                    color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.65f),
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = "${state.robotMode.displayName}: ${state.robotMode.description} · Capture photos in Admin Console (ESP32-CAM URL)",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                }
                            }
                        }
                    }
                    AnimatedVisibility(visible = isScrolled) {
                        val wsColor = when {
                            robot?.safetyStopActive == true -> Color(0xFFEF4444)
                            state.isWebSocketConnected -> Color(0xFF10B981)
                            else -> Color(0xFFEF4444)
                        }
                        val micColor = when {
                            state.isMicMuted -> Color(0xFFEF4444)
                            state.isWakeWordConversationActive || state.isMicListening -> Color(0xFF38BDF8)
                            else -> Color(0xFF64748B)
                        }
                        val spkColor = if (state.audioState == AudioPipelineState.SPEAKING) {
                            Color(0xFFA78BFA)
                        } else {
                            Color(0xFF64748B)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            LedStatusDot(
                                color = wsColor,
                                label = if (state.isWebSocketConnected) "WS" else "OFF"
                            )
                            LedStatusDot(
                                color = micColor,
                                label = if (state.isMicMuted) "MUTE" else "MIC"
                            )
                            LedStatusDot(
                                color = spkColor,
                                label = "SPK"
                            )
                            LedStatusDot(
                                color = if (state.preferCloud) Color(0xFFA78BFA) else Color(0xFF38BDF8),
                                label = if (state.preferCloud) "GEM" else "LOC"
                            )
                            Spacer(Modifier.weight(1f))
                            TextButton(
                                onClick = onToggleLanguage,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                modifier = Modifier.height(28.dp)
                            ) {
                                Text(
                                    if (state.language == BuddyLanguage.TAMIL) "தமிழ்" else "EN",
                                    style = MaterialTheme.typography.labelMedium
                                )
                            }
                        }
                    }
                    if (robot?.safetyStopActive == true) {
                        Surface(
                            color = MaterialTheme.colorScheme.errorContainer,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                "Safety stop active. Once stationary and safe, tap BOOT on the ESP32 once. Wait for ESTOP CLEARED.",
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            )
                        }
                    }
                    if (state.isRouting) {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(3.dp),
                            color = if (state.preferCloud) {
                                MaterialTheme.colorScheme.secondary
                            } else {
                                MaterialTheme.colorScheme.primary
                            }
                        )
                    }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (state.isWebSocketConnected) {
                                OutlinedButton(
                                    onClick = { showControls = false; showDrivePad = !showDrivePad },
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    modifier = Modifier.height(36.dp),
                                    border = BorderStroke(
                                        1.dp,
                                        if (showDrivePad) {
                                            MaterialTheme.colorScheme.tertiary
                                        } else {
                                            MaterialTheme.colorScheme.outlineVariant
                                        }
                                    )
                                ) {
                                    Icon(
                                        Icons.Default.DirectionsCar,
                                        contentDescription = null,
                                        tint = if (showDrivePad) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.size(15.dp)
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text("Drive", maxLines = 1, softWrap = false, style = MaterialTheme.typography.labelMedium)
                                }
                            }
                            OutlinedButton(
                                onClick = { showDrivePad = false; showControls = !showControls },
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.height(36.dp),
                                border = BorderStroke(
                                    1.dp,
                                    if (showControls) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.outlineVariant
                                    }
                                )
                            ) {
                                Icon(Icons.Default.Tune, contentDescription = null, modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    if (compactScreen) "Audio" else "Controls",
                                    maxLines = 1,
                                    softWrap = false,
                                    style = MaterialTheme.typography.labelMedium
                                )
                                Icon(
                                    if (showControls) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp)
                                )
                            }
                            OutlinedButton(
                                onClick = onToggleMicMute,
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp),
                                modifier = Modifier.height(36.dp),
                                border = BorderStroke(
                                    1.dp,
                                    if (state.isMicMuted) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary.copy(alpha = 0.7f)
                                )
                            ) {
                                Icon(
                                    imageVector = if (state.isMicMuted) Icons.Default.MicOff else Icons.Default.Mic,
                                    contentDescription = if (state.isMicMuted) "Unmute microphone" else "Mute microphone",
                                    tint = if (state.isMicMuted) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary,
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(Modifier.width(3.dp))
                                Text(
                                    if (state.isMicMuted) "Muted" else "Mic",
                                    color = if (state.isMicMuted) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary,
                                    maxLines = 1,
                                    softWrap = false,
                                    style = MaterialTheme.typography.labelMedium
                                )
                            }
                            OutlinedButton(
                                onClick = onBargeIn,
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                modifier = Modifier.height(36.dp),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.6f))
                            ) {
                                Icon(Icons.Default.VolumeOff, contentDescription = "Stop speaking", modifier = Modifier.size(15.dp))
                            }
                            Spacer(Modifier.weight(1f))
                            Button(
                                onClick = onEmergencyStop,
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                modifier = Modifier.height(36.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error,
                                    contentColor = MaterialTheme.colorScheme.onError
                                )
                            ) {
                                Icon(Icons.Default.StopCircle, contentDescription = null, modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("STOP", maxLines = 1, softWrap = false, style = MaterialTheme.typography.labelMedium)
                            }
                        }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            // Entire middle feed scrolls cleanly (controls, quick commands, banners, and chat turns)
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = horizontalPad, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (showDrivePad && state.isWebSocketConnected) {
                    item(key = "drive") { DrivePanel(state, onDrive, onEmergencyStop) }
                }
                if (state.robots.size > 1) {
                    item(key = "robot_selector") {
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
                }

                // Always-visible 1-line audio summary + quick toggle
                item(key = "audio_summary_strip") {
                    Surface(
                        onClick = { showDrivePad = false; showControls = !showControls },
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val micLabel = if (state.audioSource == AudioSource.ROBOT_MIC_WIFI) "Robot Mic" else "Phone Mic"
                            val spkLabel = if (state.audioSink == AudioSink.ROBOT_SPEAKER_WIFI) "Robot Speaker" else "Phone Speaker"
                            Text(
                                text = "$micLabel  ->  $spkLabel",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                text = if (showControls) "Hide" else "Change",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                if (showControls) {
                    item(key = "audio_controls_card") {
                        AnimatedVisibility(visible = showControls) {
                            OutlinedCard(
                                modifier = Modifier.fillMaxWidth(),
                                colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f))
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        "Microphone Input",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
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
                                    Text(
                                        "Speaker Output",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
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
                                            },
                                            modifier = Modifier.weight(1f)
                                        )
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Switch(checked = state.preferCloud, onCheckedChange = onTogglePreferCloud)
                                        }
                                    }
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        Text("Allow web searches", Modifier.weight(1f))
                                        Switch(checked = state.webGroundingEnabled, onCheckedChange = onWebChange)
                                    }
                                    TextButton(onClick = onClearContext) { Text("Clear conversation context") }

                                }
                            }
                        }
                    }
                }

                state.lastEventBanner?.let { banner ->
                    item(key = "event_banner") {
                        val isSafety = banner.contains("SAFETY", ignoreCase = true) ||
                            banner.contains("error", ignoreCase = true) ||
                            banner.contains("failed", ignoreCase = true)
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
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                            )
                        }
                    }
                }

                if (state.turns.isEmpty()) {
                    item(key = "empty_state") {
                        OutlinedCard(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.outlinedCardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                            ),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = if (state.isWebSocketConnected) {
                                        "Connected to ${state.activeRobot?.displayName ?: "ESP32-S3-Mini"}"
                                    } else {
                                        "Ready to Talk"
                                    },
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = if (state.isWebSocketConnected) {
                                        "Tap the microphone button below to speak via ${if (state.audioSource == AudioSource.ROBOT_MIC_WIFI) "Robot Mic" else "Phone Mic"}, or type a message in English or Tamil."
                                    } else {
                                        "Tap the microphone button below to talk using your phone mic, type a message, or pair your ESP32-S3-Mini in the Pairing tab."
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    val suggestions = if (state.language == BuddyLanguage.TAMIL) {
                                        listOf("இன்று என்ன தேதி?", "வானிலை எப்படி உள்ளது?", "வணக்கம் மாவி")
                                    } else {
                                        listOf("What is today's date?", "Weather in Chennai", "Who won the latest cricket match?")
                                    }
                                    suggestions.forEach { sample ->
                                        AssistChip(
                                            onClick = {
                                                onDraftChange(sample)
                                                onSend()
                                            },
                                            label = { Text(sample) }
                                        )
                                    }
                                }
                            }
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
                                modifier = Modifier.widthIn(max = bubbleMaxWidth)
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

            // Sticky bottom composer + live mic banner
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Surface(
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = horizontalPad, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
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
                                if (state.isMicMuted) {
                                    onToggleMicMute()
                                    return@FilledIconButton
                                }
                                if (useRobotMic) {
                                    onToggleRobotMic()
                                    return@FilledIconButton
                                }
                                val hasRecordPerm = ContextCompat.checkSelfPermission(
                                    context,
                                    Manifest.permission.RECORD_AUDIO
                                ) == PackageManager.PERMISSION_GRANTED
                                if (!hasRecordPerm) {
                                    startPhoneMicAfterGrant = true
                                    recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                } else if (state.isMicListening) {
                                    runCatching { speechRecognizer?.cancel() }
                                    onMicListeningChanged(false)
                                } else {
                                    startPhoneSpeechRecognition()
                                }
                            },
                            enabled = !state.isRouting,
                            modifier = Modifier.size(44.dp),
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = when {
                                    state.isMicMuted -> MaterialTheme.colorScheme.errorContainer
                                    state.isMicListening -> MaterialTheme.colorScheme.error
                                    else -> MaterialTheme.colorScheme.tertiary
                                },
                                contentColor = when {
                                    state.isMicMuted -> MaterialTheme.colorScheme.onErrorContainer
                                    state.isMicListening -> MaterialTheme.colorScheme.onError
                                    else -> MaterialTheme.colorScheme.onTertiary
                                }
                            )
                        ) {
                            Icon(
                                imageVector = when {
                                    state.isMicMuted -> Icons.Default.MicOff
                                    state.isMicListening -> Icons.Default.Stop
                                    else -> Icons.Default.Mic
                                },
                                contentDescription = when {
                                    state.isMicMuted -> "Unmute microphone"
                                    state.isMicListening -> "Stop listening"
                                    useRobotMic -> if (state.isWakeWordConversationActive) "Return to standby" else "Start conversation"
                                    else -> "Speak via Phone Mic"
                                }
                            )
                        }
                        OutlinedTextField(
                            value = state.draftMessage,
                            onValueChange = onDraftChange,
                            placeholder = {
                                Text(
                                    text = if (compactScreen) "Ask Mavi..." else "Ask Mavi or type 'stop'...",
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            textStyle = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                            maxLines = 3,
                            shape = RoundedCornerShape(24.dp)
                        )
                        FilledIconButton(
                            onClick = onSend,
                            enabled = !state.isRouting && state.draftMessage.isNotBlank(),
                            modifier = Modifier.size(44.dp),
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            )
                        ) {
                            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send")
                        }
                    }
                }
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DrivePanel(state: ConversationUiState, drive: (String, Int) -> Unit, stop: () -> Unit) {
    var duration by rememberSaveable(state.activeRobot?.robotId) { mutableStateOf(250) }
    val enabled = state.isWebSocketConnected && state.activeRobot?.safetyStopActive == false && state.activeRobot.motorPwmReady == true && state.driveStatus != "Sending..."
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Drive · one step per tap", style = MaterialTheme.typography.titleMedium)
            Text(when (state.activeRobot?.motorPwmReady) {
                true -> "Motor outputs configured"
                false -> "Motor output fault · Drive disabled"
                null -> "Motor output status unavailable"
            }, style = MaterialTheme.typography.labelMedium)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                listOf(250, 500, 800).forEach { ms ->
                    FilterChip(selected = duration == ms, onClick = { duration = ms }, label = { Text("$ms ms") })
                }
            }
            Button({ drive("forward", duration) }, Modifier.fillMaxWidth().height(48.dp), enabled = enabled) { Text("Forward") }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton({ drive("turn_left", duration) }, Modifier.weight(1f).height(48.dp),
                    enabled = enabled, contentPadding = PaddingValues(0.dp)) { Text("Left") }
                Button(stop, Modifier.weight(1f).height(48.dp), contentPadding = PaddingValues(0.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) { Text("STOP") }
                OutlinedButton({ drive("turn_right", duration) }, Modifier.weight(1f).height(48.dp),
                    enabled = enabled, contentPadding = PaddingValues(0.dp)) { Text("Right") }
            }
            OutlinedButton({ drive("backward", duration) }, Modifier.fillMaxWidth().height(48.dp), enabled = enabled) { Text("Reverse") }
            OutlinedButton({ drive("shake_head", 640) }, Modifier.fillMaxWidth().height(48.dp), enabled = enabled) { Text("Dance / Spin · 640 ms") }
            Text("Each move stops automatically. STOP locks the motors until you press BOOT on the robot.",
                style = MaterialTheme.typography.bodySmall)
            Text(state.driveStatus ?: "Keep the path clear. Wheel movement is not sensed.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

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
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

@Composable
private fun LedStatusDot(
    color: Color,
    label: String
) {
    Surface(
        shape = RoundedCornerShape(50),
        color = color.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.45f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .background(color, CircleShape)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1
            )
        }
    }
}
