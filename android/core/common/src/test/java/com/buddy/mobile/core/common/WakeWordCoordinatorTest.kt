package com.buddy.mobile.core.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WakeWordCoordinatorTest {
    @Before
    fun setUp() {
        BuddyRuntimeConfig.update {
            it.copy(
                language = BuddyLanguage.ENGLISH,
                enableWakeWord = true
            )
        }
        WakeWordCoordinator.disarmToWakeWord(nowMs = 0L)
    }

    @Test
    fun repeatedMaviGreetingsAreOneWakeAndKeepAnyQuestion() {
        assertEquals(
            WakeWordDecision.WakeOnly("Yes, I'm listening."),
            WakeWordCoordinator.evaluateTranscript("Hi Mavi, mavy", nowMs = 1_000L)
        )
        assertEquals(
            WakeWordDecision.RouteToAi("what time is it", true),
            WakeWordCoordinator.evaluateTranscript("Mavi hey maavi what time is it", nowMs = 3_000L)
        )
    }

    @Test
    fun liveMultiTurnContinuationRenews30sWindowLikeGeminiLive() {
        WakeWordCoordinator.evaluateTranscript("Hey Mavi", nowMs = 1_000L)
        WakeWordCoordinator.refreshConversationWindowIfActive(nowMs = 3_000L)
        WakeWordCoordinator.expireIfIdle(25_000L)
        val follow = WakeWordCoordinator.evaluateTranscript(
            "what is two plus two",
            nowMs = 26_500L,
            speechStartedAtMs = 24_000L
        )
        assertEquals(WakeWordDecision.RouteToAi("what is two plus two", false), follow)

        // Renewed automatically after follow-up + assistant reply
        WakeWordCoordinator.refreshConversationWindowIfActive(nowMs = 30_000L)
        val next = WakeWordCoordinator.evaluateTranscript(
            "and plus one",
            nowMs = 50_000L,
            speechStartedAtMs = 48_000L
        )
        assertEquals(WakeWordDecision.RouteToAi("and plus one", false), next)

        // Expires cleanly after 30 s of silence
        WakeWordCoordinator.expireIfIdle(81_000L)
        assertEquals(
            WakeWordDecision.IgnoreAmbient,
            WakeWordCoordinator.evaluateTranscript("background chatter", nowMs = 82_000L, speechStartedAtMs = 81_000L)
        )
    }

    @Test
    fun explicitStandbyRejectsPendingFollowUp() {
        WakeWordCoordinator.activateConversationWindow(nowMs = 1_000L)
        WakeWordCoordinator.disarmToWakeWord(nowMs = 3_000L)
        assertEquals(
            WakeWordDecision.IgnoreAmbient,
            WakeWordCoordinator.evaluateTranscript("late result", nowMs = 4_000L, speechStartedAtMs = 2_000L)
        )
    }

    @Test
    fun timerExpiresWithoutSpeechAndOldTimerCannotEndFollowUp() {
        WakeWordCoordinator.evaluateTranscript("Hey Mavi", nowMs = 1_000L)
        WakeWordCoordinator.evaluateTranscript("how are you", nowMs = 10_000L)
        WakeWordCoordinator.expireIfIdle(25_000L)
        assertTrue(WakeWordCoordinator.isConversationActive(25_000L))
        WakeWordCoordinator.expireIfIdle(41_000L)
        assertEquals(BuddyConversationPhase.IDLE_WAKE_ARMED, BuddyRuntimeConfig.conversationWindow.value.phase)
        assertEquals(WakeWordDecision.IgnoreAmbient, WakeWordCoordinator.evaluateTranscript("one more", nowMs = 42_000L))
        assertTrue(WakeWordCoordinator.evaluateTranscript("Mavi", nowMs = 43_000L) is WakeWordDecision.WakeOnly)
    }

    @Test
    fun similarNamesAndOldWakeWordDoNotWakeMavi() {
        for (word in listOf("movie", "maybe", "marry", "body", "buddy", "Bobby")) {
            assertEquals(WakeWordDecision.IgnoreAmbient, WakeWordCoordinator.evaluateTranscript(word, nowMs = 1_000L))
        }
        WakeWordCoordinator.evaluateTranscript("Mavi", nowMs = 2_000L)
        assertTrue(WakeWordCoordinator.evaluateTranscript("Thanks Mavi!", nowMs = 3_000L) is WakeWordDecision.EndConversation)
    }

    @Test
    fun wakeWordWithInlineQueryRoutesDirectlyAndAllowsFollowUpTurns() {
        val wake = WakeWordCoordinator.evaluateTranscript("Hey Mavi, what is the time", nowMs = 5_000L)
        assertEquals(
            WakeWordDecision.RouteToAi(query = "what is the time", triggeredByWakeWord = true),
            wake
        )
        assertTrue(WakeWordCoordinator.isConversationActive(nowMs = 15_000L))

        val followUp = WakeWordCoordinator.evaluateTranscript("and what about the weather in Chennai", nowMs = 15_000L)
        assertEquals(
            WakeWordDecision.RouteToAi(query = "and what about the weather in Chennai", triggeredByWakeWord = false),
            followUp
        )

        // Window expires after 30 seconds of inactivity (refreshed at 15_000L -> expires at 45_000L)
        val afterExpiry = WakeWordCoordinator.evaluateTranscript("random background noise", nowMs = 45_000L)
        assertEquals(WakeWordDecision.IgnoreAmbient, afterExpiry)
    }

    @Test
    fun byeMaviReturnsConversationToStandby() {
        WakeWordCoordinator.activateConversationWindow(nowMs = 1_000L)
        val end = WakeWordCoordinator.evaluateTranscript("Bye Mavi", nowMs = 3_000L)
        assertTrue(end is WakeWordDecision.EndConversation)
        assertFalse(WakeWordCoordinator.isConversationActive(nowMs = 3_100L))
    }

    @Test
    fun tamilWakeWordAndOpenMicModeWorkCleanly() {
        val ta = WakeWordCoordinator.evaluateTranscript(
            "மாவி, இன்றைய தேதி என்ன",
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

    @Test
    fun expandedPhoneticAndTamilWakeVariantsMatchReliably() {
        val variants = listOf(
            "Hi mavee",
            "Hey marvi",
            "Hello mabi",
            "Hi movie",
            "himavi",
            "heymavi",
            "மாவீ",
            "மேவி",
            "மாபி"
        )
        for (phrase in variants) {
            WakeWordCoordinator.disarmToWakeWord()
            val decision = WakeWordCoordinator.evaluateTranscript(phrase, nowMs = 1_000L)
            assertTrue("Expected WakeOnly for '$phrase' but got $decision", decision is WakeWordDecision.WakeOnly)
        }
        // Standalone "movie" without greeting must still be ignored
        WakeWordCoordinator.disarmToWakeWord()
        assertEquals(
            WakeWordDecision.IgnoreAmbient,
            WakeWordCoordinator.evaluateTranscript("movie", nowMs = 1_000L)
        )
    }
}
