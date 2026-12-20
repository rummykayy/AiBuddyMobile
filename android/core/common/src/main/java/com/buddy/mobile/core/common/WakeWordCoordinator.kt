package com.buddy.mobile.core.common

sealed interface WakeWordDecision {
    data object IgnoreAmbient : WakeWordDecision
    data class WakeOnly(val ackPrompt: String) : WakeWordDecision
    data class RouteToAi(val query: String, val triggeredByWakeWord: Boolean) : WakeWordDecision
    data class EndConversation(val goodbyePrompt: String) : WakeWordDecision
}

/**
 * Wake-word parser and Gemini-Live / ChatGPT-Voice-style rolling conversation window for "MAVI".
 * - In WAKE mode (default): ignores ambient background speech until "Mavi" (or phonetic STT variants
 *   like "Maavi"/"Mavy"/"Mavie" or Tamil "மாவி") is heard.
 * - Once awake: opens a rolling 30-second live conversation window that automatically refreshes on
 *   every user turn and assistant reply so follow-ups feel like a natural continuous voice chat
 *   without repeating "Mavi".
 */
object WakeWordCoordinator {
    const val WAKE_WORD_NAME: String = "MAVI"
    const val DEFAULT_CONVERSATION_WINDOW_MS: Long = 30_000L

    private val englishWakeRegex = Regex(
        """(?i)(?:^|[\s,.;:!?])(?:(?:(?:hey|hi|high|hello|ok|okay)\s+)?(?:mavi|maavi|mahvi|mavy|mavie|mavee|mahvee|marvi|marvy|marvee|mabi|mabee|maby|mawi|mafi|mavri|mobi|moby|mav)(?:'s)?|(?:hey|hi|high|hello|ok|okay)\s+movie|himavi|heymavi|heymaavi|himaavi)(?:\s*[,.;:!?-]|\s+|$)"""
    )
    private val tamilWakePhrases = listOf("மாவி", "மாவீ", "மேவி", "மாபி")
    private val endPhrases = setOf(
        "stop listening", "go to sleep", "sleep mavi", "bye mavi", "goodbye mavi",
        "goodbye", "good bye", "thank you mavi", "thanks mavi", "stop mavi", "போதும்"
    )

    fun isConversationActive(nowMs: Long = System.currentTimeMillis()): Boolean {
        val prefs = BuddyRuntimeConfig.prefs.value
        if (!prefs.enableWakeWord) return true
        val win = BuddyRuntimeConfig.conversationWindow.value
        return win.phase == BuddyConversationPhase.ACTIVE_CONVERSATION && nowMs < win.expiresAtMs
    }

    fun activateConversationWindow(
        nowMs: Long = System.currentTimeMillis(),
        durationMs: Long = BuddyRuntimeConfig.prefs.value.robotMode.defaultWakeWindowMs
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
        durationMs: Long = BuddyRuntimeConfig.prefs.value.robotMode.defaultWakeWindowMs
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
            nowMs - speechStartedAtMs in 0L..40_000L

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
                    "Yes, I'm listening."
                }
                WakeWordDecision.WakeOnly(ack)
            } else {
                WakeWordDecision.RouteToAi(query = remainder, triggeredByWakeWord = true)
            }
        }

        // Conversation window is currently active (live multi-turn mode)
        val effectiveText = if (matchedWake && remainder.isNotBlank()) remainder else trimmed
        val normalizedEnd = effectiveText.lowercase().replace(Regex("[^a-z\\p{L}\\s]"), " ")
            .replace(Regex("\\s+"), " ").trim()
        if (trimmed.lowercase().trimEnd('.', ',', '!', '?') in endPhrases ||
            normalizedEnd in endPhrases ||
            (matchedWake && remainder.lowercase() in setOf("bye", "stop", "sleep"))
        ) {
            disarmToWakeWord(nowMs)
            val bye = if (language == BuddyLanguage.TAMIL) {
                "சரி, காத்திருக்கிறேன். தேவைப்படும்போது மாவி என்று சொல்லுங்கள்."
            } else {
                "Okay, standing by. Say Mavi whenever you need me."
            }
            return WakeWordDecision.EndConversation(bye)
        }

        activateConversationWindow(nowMs)
        if (matchedWake && remainder.isBlank()) {
            val ack = if (language == BuddyLanguage.TAMIL) {
                "சொல்லுங்க, கேட்கிறேன்."
            } else {
                "Yes, I'm listening."
            }
            return WakeWordDecision.WakeOnly(ack)
        }
        return WakeWordDecision.RouteToAi(query = effectiveText, triggeredByWakeWord = matchedWake)
    }

    private fun extractWakeWordAndRemainder(text: String): Pair<Boolean, String> {
        var matched = false
        var remaining = text
        while (true) {
            val match = englishWakeRegex.find(remaining) ?: break
            matched = true
            remaining = remaining.removeRange(match.range).trim()
        }
        for (phrase in tamilWakePhrases) {
            if (remaining.contains(phrase)) {
                matched = true
                remaining = remaining.replace(phrase, " ").trim()
            }
        }
        val cleaned = remaining
            .replace(Regex("""^[\s,.;:!?-]+"""), "")
            .replace(Regex("""\s{2,}"""), " ")
            .trim()
        return matched to cleaned
    }
}
