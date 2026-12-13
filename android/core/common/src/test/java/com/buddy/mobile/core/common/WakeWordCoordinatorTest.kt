package com.buddy.mobile.core.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WakeWordCoordinatorTest {

    @Before
    fun setUp() {
        BuddyRuntimeConfig.update {
            it.copy(
                language = BuddyLanguage.ENGLISH,
                enableWakeWord = true,
                wakeWord = "Buddy"
            )
        }
        WakeWordCoordinator.disarmToWakeWord(0L)
    }

    @Test
    fun ignoresAmbientSpeechUntilBuddyWakeWordIsSpoken() {
        val ignored = WakeWordCoordinator.evaluateTranscript("the television is loud today", nowMs = 1_000L)
        assertEquals(WakeWordDecision.IgnoreAmbient, ignored)

        val wakeOnly = WakeWordCoordinator.evaluateTranscript("Hey Buddy", nowMs = 2_000L)
        assertTrue(wakeOnly is WakeWordDecision.WakeOnly)
        assertTrue(WakeWordCoordinator.isConversationActive(nowMs = 2_500L))
    }

    @Test
    fun wakeWordWithInlineQueryRoutesDirectlyAndAllowsFollowUpTurns() {
        val first = WakeWordCoordinator.evaluateTranscript(
            "Buddy, what is today's date?",
            nowMs = 10_000L
        )
        assertEquals(
            WakeWordDecision.RouteToAi(query = "what is today's date?", triggeredByWakeWord = true),
            first
        )

        val followUp = WakeWordCoordinator.evaluateTranscript(
            "and what about the weather in Chennai",
            nowMs = 20_000L
        )
        assertEquals(
            WakeWordDecision.RouteToAi(
                query = "and what about the weather in Chennai",
                triggeredByWakeWord = false
            ),
            followUp
        )

        // Window expires after 45 seconds of inactivity
        val afterExpiry = WakeWordCoordinator.evaluateTranscript(
            "random background noise",
            nowMs = 70_000L
        )
        assertEquals(WakeWordDecision.IgnoreAmbient, afterExpiry)
    }

    @Test
    fun byeBuddyReturnsConversationToStandby() {
        WakeWordCoordinator.activateConversationWindow(nowMs = 1_000L)
        val end = WakeWordCoordinator.evaluateTranscript("Bye Buddy", nowMs = 3_000L)
        assertTrue(end is WakeWordDecision.EndConversation)
        assertEquals(false, WakeWordCoordinator.isConversationActive(nowMs = 3_100L))
    }

    @Test
    fun tamilWakeWordAndOpenMicModeWorkCleanly() {
        val ta = WakeWordCoordinator.evaluateTranscript(
            "பட்டி, இன்றைய தேதி என்ன",
            language = BuddyLanguage.TAMIL,
            nowMs = 5_000L
        )
        assertEquals(
            WakeWordDecision.RouteToAi(query = "இன்றைய தேதி என்ன", triggeredByWakeWord = true),
            ta
        )

        val openMic = WakeWordCoordinator.evaluateTranscript(
            "tell me a joke",
            wakeWordEnabled = false,
            nowMs = 6_000L
        )
        assertEquals(
            WakeWordDecision.RouteToAi(query = "tell me a joke", triggeredByWakeWord = false),
            openMic
        )
    }
}
