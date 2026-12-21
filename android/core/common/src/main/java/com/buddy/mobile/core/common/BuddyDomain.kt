package com.buddy.mobile.core.common

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Configurable product concurrency and safety limits (initial defaults, not hardware guarantees).
 */
object BuddyLimits {
    const val MAX_PAIRED_ROBOTS: Int = 5
    const val MAX_ACTIVE_LOCAL_GENERATIONS: Int = 1
    const val MAX_QUEUED_CONVERSATION_REQUESTS: Int = 3
    const val MAX_ACTIVE_AUDIO_STREAMS: Int = 1
}

/**
 * Safety-first allowlisted robot actions.
 * LLM output must never directly drive motors; commands must map through this schema
 * and be independently bounded by ESP32-S3 firmware safety rules.
 */
enum class AllowlistedRobotAction(val wireName: String) {
    STOP("stop"),
    FORWARD("forward"),
    BACKWARD("backward"),
    TURN_LEFT("turn_left"),
    TURN_RIGHT("turn_right"),
    NOD("nod"),
    SHAKE_HEAD("shake_head"),
    IDLE("idle")
}

enum class AiExecutionMode {
    LOCAL_QWEN,
    CLOUD_GEMINI_LIVE,
    ESP32_OFFLINE_FALLBACK
}

enum class BuddyLanguage(
    val tag: String,
    val ttsLanguage: String,
    val ttsCountry: String,
    val displayName: String,
    val nativeName: String
) {
    ENGLISH("en-US", "en", "US", "English", "English"),
    ENGLISH_IN("en-IN", "en", "IN", "English (India)", "Indian English"),
    TAMIL("ta-IN", "ta", "IN", "Tamil", "தமிழ்"),
    HINDI("hi-IN", "hi", "IN", "Hindi", "हिन्दी"),
    TELUGU("te-IN", "te", "IN", "Telugu", "తెలుగు"),
    KANNADA("kn-IN", "kn", "IN", "Kannada", "ಕನ್ನಡ"),
    MALAYALAM("ml-IN", "ml", "IN", "Malayalam", "മലയാളം"),
    MARATHI("mr-IN", "mr", "IN", "Marathi", "मराठी"),
    BENGALI("bn-IN", "bn", "IN", "Bengali", "বাংলা")
}

enum class BuddyConversationPhase {
    IDLE_WAKE_ARMED,
    ACTIVE_CONVERSATION,
    OPEN_MIC
}

data class BuddyConversationWindowState(
    val phase: BuddyConversationPhase = BuddyConversationPhase.IDLE_WAKE_ARMED,
    val expiresAtMs: Long = 0L,
    val lastWakeWordAtMs: Long = 0L
)

enum class MaviRobotMode(
    val wireName: String,
    val displayName: String,
    val oledLabel: String,
    val defaultWakeWindowMs: Long,
    val cameraActive: Boolean,
    val motorsLocked: Boolean,
    val defaultMicMuted: Boolean,
    val description: String
) {
    COMPANION(
        wireName = "companion",
        displayName = "Companion",
        oledLabel = "COMPANION",
        defaultWakeWindowMs = 30_000L,
        cameraActive = false,
        motorsLocked = false,
        defaultMicMuted = false,
        description = "Say 'Hi Mavi' · 30s live chat"
    ),
    TALKATIVE(
        wireName = "talkative",
        displayName = "Talkative",
        oledLabel = "TALKATIVE",
        defaultWakeWindowMs = 90_000L,
        cameraActive = false,
        motorsLocked = false,
        defaultMicMuted = false,
        description = "Chatty mode · 90s rolling turns"
    ),
    SURVEILLANCE(
        wireName = "surveillance",
        displayName = "Surveillance",
        oledLabel = "GUARDING",
        defaultWakeWindowMs = 30_000L,
        cameraActive = true,
        motorsLocked = false,
        defaultMicMuted = true,
        description = "Camera monitoring & photo capture"
    ),
    PATROL(
        wireName = "patrol",
        displayName = "Patrol",
        oledLabel = "PATROL",
        defaultWakeWindowMs = 30_000L,
        cameraActive = true,
        motorsLocked = false,
        defaultMicMuted = false,
        description = "Slow scan & capture with obstacle stop"
    ),
    SENTRY(
        wireName = "sentry",
        displayName = "Sentry",
        oledLabel = "SENTRY",
        defaultWakeWindowMs = 30_000L,
        cameraActive = true,
        motorsLocked = true,
        defaultMicMuted = true,
        description = "Stationary door/desk alert watch"
    ),
    FOCUS(
        wireName = "focus",
        displayName = "Focus",
        oledLabel = "FOCUS",
        defaultWakeWindowMs = 20_000L,
        cameraActive = false,
        motorsLocked = true,
        defaultMicMuted = false,
        description = "Desk helper · wheels locked"
    ),
    QUIET(
        wireName = "quiet",
        displayName = "Quiet",
        oledLabel = "SLEEP",
        defaultWakeWindowMs = 15_000L,
        cameraActive = false,
        motorsLocked = true,
        defaultMicMuted = true,
        description = "Night/charging · mic & wheels off"
    );

    companion object {
        fun fromWireName(value: String?): MaviRobotMode =
            entries.firstOrNull { it.wireName.equals(value, ignoreCase = true) } ?: COMPANION
    }
}

data class MaviModeConfig(
    val oledLightEnabled: Boolean = true,
    val micEnabled: Boolean = true,
    val speakerEnabled: Boolean = true,
    val motorsEnabled: Boolean = true,
    val cameraEnabled: Boolean = false
)

fun MaviRobotMode.defaultConfig(): MaviModeConfig = MaviModeConfig(
    oledLightEnabled = this != MaviRobotMode.QUIET,
    micEnabled = !defaultMicMuted,
    speakerEnabled = this != MaviRobotMode.QUIET && this != MaviRobotMode.SENTRY,
    motorsEnabled = !motorsLocked,
    cameraEnabled = cameraActive
)

data class BuddyRuntimePrefs(
    val language: BuddyLanguage = BuddyLanguage.ENGLISH,
    val enableWebSearchGrounding: Boolean = true,
    val enableLaptopTraceStream: Boolean = false,
    val laptopTraceUrl: String = "http://192.168.18.9:8787",
    val enableWakeWord: Boolean = true,
    val wakeWord: String = "MAVI",
    val robotMode: MaviRobotMode = MaviRobotMode.COMPANION,
    val cameraUrl: String = "",
    val modeConfigs: Map<MaviRobotMode, MaviModeConfig> = emptyMap()
) {
    fun configFor(mode: MaviRobotMode = robotMode): MaviModeConfig =
        modeConfigs[mode] ?: mode.defaultConfig()
}

object BuddyRuntimeConfig {
    private val _prefs = MutableStateFlow(BuddyRuntimePrefs())
    val prefs: StateFlow<BuddyRuntimePrefs> = _prefs.asStateFlow()

    private val _conversationWindow = MutableStateFlow(BuddyConversationWindowState())
    val conversationWindow: StateFlow<BuddyConversationWindowState> = _conversationWindow.asStateFlow()

    fun update(transform: (BuddyRuntimePrefs) -> BuddyRuntimePrefs) {
        _prefs.update(transform)
    }

    fun updateConversationWindow(transform: (BuddyConversationWindowState) -> BuddyConversationWindowState) {
        _conversationWindow.update(transform)
    }
}
