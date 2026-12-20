package com.buddy.mobile.core.common

sealed interface WakeWordDecision {
    data object IgnoreAmbient : WakeWordDecision
    data class WakeOnly(val ackPrompt: String) : WakeWordDecision
    data class RouteToAi(val query: String, val triggeredByWakeWord: Boolean) : WakeWordDecision
    data class EndConversation(val goodbyePrompt: String) : WakeWordDecision
}

/**
 * Pure wake-word parser and conversation window manager for "Buddy".
 * - In WAKE mode (default): ignores ambient background speech until "Buddy" (or Tamil "பட்டி"/"படி")
 *   is heard, then opens a rolling 6-second conversation window so follow-ups need no wake word.
 */
object WakeWordCoordinator {
    const val DEFAULT_CONVERSATION_WINDOW_MS: Long = 20_000L

    private val englishWakeRegex = Regex(
        """(?i)(?:^|[\s,.;:!?])(?:(?:hey|hi|hello|ok|okay)\s+)?(?:buddy|badi)(?:\s*[,.;:!?-]|\s+|$)"""
    )
    private val tamilWakePhrases = listOf("பட்டி", "படி", "படீ")
    private val endPhrases = setOf(
        "stop listening", "go to sleep", "sleep buddy", "bye buddy", "goodbye buddy",
        "goodbye", "good bye", "thank you buddy", "thanks buddy", "stop buddy", "போதும்"
    )

    fun isConversationActive(nowMs: Long = System.currentTimeMillis()): Boolean {
        val prefs = BuddyRuntimeConfig.prefs.value
        if (!prefs.enableWakeWord) return true
        val win = BuddyRuntimeConfig.conversationWindow.value
        return win.phase == BuddyConversationPhase.ACTIVE_CONVERSATION && nowMs < win.expiresAtMs
    }

    fun activateConversationWindow(
        nowMs: Long = System.currentTimeMillis(),
        durationMs: Long = DEFAULT_CONVERSATION_WINDOW_MS
    ) {
        val prefs = BuddyRuntimeConfig.prefs.value
        val phase = if (prefs.enableWakeWord) {
            BuddyConversationPhase.ACTIVE_CONVERSATION
        } else {
            BuddyConversationPhase.OPEN_MIC
        }
        BuddyRuntimeConfig.updateConversationWindow {
            it.copy(
                phase = phase,
                expiresAtMs = nowMs + durationMs,
                lastWakeWordAtMs = nowMs
            )
        }
    }

    fun refreshConversationWindowIfActive(
        nowMs: Long = System.currentTimeMillis(),
        durationMs: Long = DEFAULT_CONVERSATION_WINDOW_MS
    ) {
        val prefs = BuddyRuntimeConfig.prefs.value
        if (!prefs.enableWakeWord) {
            BuddyRuntimeConfig.updateConversationWindow {
                it.copy(phase = BuddyConversationPhase.OPEN_MIC, expiresAtMs = 0L)
            }
            return
        }
        BuddyRuntimeConfig.updateConversationWindow { cur ->
            if (cur.phase == BuddyConversationPhase.ACTIVE_CONVERSATION) {
                cur.copy(expiresAtMs = nowMs + durationMs)
            } else {
                cur
            }
        }
    }

    fun expireIfIdle(nowMs: Long = System.currentTimeMillis()) {
        BuddyRuntimeConfig.updateConversationWindow { window ->
            if (window.phase == BuddyConversationPhase.ACTIVE_CONVERSATION && nowMs >= window.expiresAtMs) {
                // Preserve the cutoff for speech already captured. Explicit disarm clears it.
                window.copy(phase = BuddyConversationPhase.IDLE_WAKE_ARMED)
            } else window
        }
    }

    fun disarmToWakeWord(nowMs: Long = System.currentTimeMillis()) {
        val prefs = BuddyRuntimeConfig.prefs.value
        BuddyRuntimeConfig.updateConversationWindow {
            BuddyConversationWindowState(
                phase = if (prefs.enableWakeWord) BuddyConversationPhase.IDLE_WAKE_ARMED else BuddyConversationPhase.OPEN_MIC,
                expiresAtMs = 0L,
                lastWakeWordAtMs = if (nowMs > 0L) it.lastWakeWordAtMs else 0L
            )
        }
    }

    fun evaluateTranscript(
        rawTranscript: String,
        language: BuddyLanguage = BuddyRuntimeConfig.prefs.value.language,
        wakeWordEnabled: Boolean = BuddyRuntimeConfig.prefs.value.enableWakeWord,
        nowMs: Long = System.currentTimeMillis(),
        speechStartedAtMs: Long? = null
    ): WakeWordDecision {
        val trimmed = rawTranscript.trim()
        if (trimmed.isBlank()) return WakeWordDecision.IgnoreAmbient

        if (!wakeWordEnabled) {
            BuddyRuntimeConfig.updateConversationWindow {
                it.copy(phase = BuddyConversationPhase.OPEN_MIC, expiresAtMs = 0L)
            }
            return WakeWordDecision.RouteToAi(query = trimmed, triggeredByWakeWord = false)
        }

        val (matchedWake, remainder) = extractWakeWordAndRemainder(trimmed)
        val window = BuddyRuntimeConfig.conversationWindow.value
        val currentlyActive = if (speechStartedAtMs == null) isConversationActive(nowMs)
        else speechStartedAtMs in window.lastWakeWordAtMs until window.expiresAtMs &&
            nowMs - speechStartedAtMs in 0L..15_000L

        if (!currentlyActive) {
            if (!matchedWake) {
                expireIfIdle(nowMs)
                return WakeWordDecision.IgnoreAmbient
            }

            activateConversationWindow(nowMs)
            return if (remainder.isBlank()) {
                val ack = if (language == BuddyLanguage.TAMIL) {
                    "சொல்லுங்க, கேட்கிறேன்."
                } else {
                    "Yes, go ahead."
                }
                WakeWordDecision.WakeOnly(ack)
            } else {
                WakeWordDecision.RouteToAi(query = remainder, triggeredByWakeWord = true)
            }
        }

        // Conversation window is currently active
        val effectiveText = if (matchedWake && remainder.isNotBlank()) remainder else trimmed
        val normalizedEnd = effectiveText.lowercase().replace(Regex("[^a-z\\p{L}\\s]"), " ")
            .replace(Regex("\\s+"), " ").trim()
        if (trimmed.lowercase().trimEnd('.', ',', '!', '?') in endPhrases || normalizedEnd in endPhrases || (matchedWake && remainder.lowercase() in setOf("bye", "stop", "sleep"))) {
            disarmToWakeWord(nowMs)
            val bye = if (language == BuddyLanguage.TAMIL) {
                "சரி, காத்திருக்கிறேன். தேவைப்படும்போது பட்டி என்று சொல்லுங்கள்."
            } else {
                "Okay, standing by. Say Buddy whenever you need me."
            }
            return WakeWordDecision.EndConversation(bye)
        }

        activateConversationWindow(nowMs)
        if (matchedWake && remainder.isBlank()) {
            val ack = if (language == BuddyLanguage.TAMIL) {
                "சொல்லுங்க, கேட்கிறேன்."
            } else {
                "Yes, go ahead."
            }
            return WakeWordDecision.WakeOnly(ack)
        }
        return WakeWordDecision.RouteToAi(query = effectiveText, triggeredByWakeWord = matchedWake)
    }

    internal fun extractWakeWordAndRemainder(text: String): Pair<Boolean, String> {
        val m = englishWakeRegex.find(text)
        if (m != null) {
            var after = text.substring(m.range.last + 1).trimStart(',', '.', ';', ':', '!', '?', '-', ' ')
            // One recognition result can contain several attempts to wake Buddy.
            while (after.isNotBlank()) {
                val repeated = englishWakeRegex.matchAt(after, 0) ?: break
                after = after.substring(repeated.range.last + 1).trimStart(',', '.', ';', ':', '!', '?', '-', ' ')
            }
            val before = text.substring(0, m.range.first).trimEnd(',', '.', ';', ':', '!', '?', '-', ' ')
            val combined = if (after.isNotBlank()) after else before
            return true to combined.trim()
        }
        for (ta in tamilWakePhrases) {
            val idx = text.indexOf(ta)
            if (idx >= 0) {
                val before = text.substring(0, idx).trim()
                val after = text.substring(idx + ta.length).trimStart(',', '.', ';', ':', '!', '?', '-', ' ')
                val combined = if (after.isNotBlank()) after else before
                return true to combined.trim()
            }
        }
        return false to text.trim()
    }
}
