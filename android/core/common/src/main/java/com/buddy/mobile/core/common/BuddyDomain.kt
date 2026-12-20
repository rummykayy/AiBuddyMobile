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

data class BuddyRuntimePrefs(
    val language: BuddyLanguage = BuddyLanguage.ENGLISH,
    val enableWebSearchGrounding: Boolean = true,
    val enableLaptopTraceStream: Boolean = false,
    val laptopTraceUrl: String = "http://192.168.18.9:8787",
    val enableWakeWord: Boolean = true,
    val wakeWord: String = "MAVI"
)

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
