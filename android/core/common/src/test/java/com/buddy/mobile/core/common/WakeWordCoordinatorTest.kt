package com.buddy.mobile.core.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WakeWordCoordinatorTest {
    @Test
    fun repeatedGreetingsAreOneWakeAndKeepAnyQuestion() {
        assertEquals(WakeWordDecision.WakeOnly("Yes, go ahead."),
            WakeWordCoordinator.evaluateTranscript("Hi Buddy, badi", nowMs = 1000))
        assertEquals(WakeWordDecision.RouteToAi("what time is it", true),
            WakeWordCoordinator.evaluateTranscript("Buddy hey buddy what time is it", nowMs = 3000))
    }

    @Test
    fun startedInTimeSurvivesRecognitionDelayAndRenewsEachTurn() {
        WakeWordCoordinator.evaluateTranscript("Hi Buddy", nowMs = 1000)
        WakeWordCoordinator.refreshConversationWindowIfActive(nowMs = 3000)
        WakeWordCoordinator.expireIfIdle(9000)
        val follow = WakeWordCoordinator.evaluateTranscript("what is two plus two",
            nowMs = 11500, speechStartedAtMs = 8900)
        assertEquals(WakeWordDecision.RouteToAi("what is two plus two", false), follow)
        WakeWordCoordinator.refreshConversationWindowIfActive(nowMs = 13500)
        val next = WakeWordCoordinator.evaluateTranscript("and plus one",
            nowMs = 20000, speechStartedAtMs = 18500)
        assertEquals(WakeWordDecision.RouteToAi("and plus one", false), next)
        WakeWordCoordinator.expireIfIdle(40000)
        assertEquals(WakeWordDecision.IgnoreAmbient, WakeWordCoordinator.evaluateTranscript(
            "background", nowMs = 41000, speechStartedAtMs = 40000))
    }

    @Test
    fun explicitStandbyRejectsPendingFollowUp() {
        WakeWordCoordinator.activateConversationWindow(nowMs = 1000)
        WakeWordCoordinator.disarmToWakeWord(nowMs = 3000)
        assertEquals(WakeWordDecision.IgnoreAmbient, WakeWordCoordinator.evaluateTranscript(
            "late result", nowMs = 4000, speechStartedAtMs = 2000))
    }

    @Test
    fun timerExpiresWithoutSpeechAndOldTimerCannotEndFollowUp() {
        WakeWordCoordinator.evaluateTranscript("Hey Buddy", nowMs = 1000)
        WakeWordCoordinator.evaluateTranscript("how are you", nowMs = 6000)
        WakeWordCoordinator.expireIfIdle(15000)
        assertTrue(WakeWordCoordinator.isConversationActive(15000))
        WakeWordCoordinator.expireIfIdle(26000)
        assertEquals(BuddyConversationPhase.IDLE_WAKE_ARMED, BuddyRuntimeConfig.conversationWindow.value.phase)
        assertEquals(WakeWordDecision.IgnoreAmbient, WakeWordCoordinator.evaluateTranscript("one more", nowMs = 30000))
        assertTrue(WakeWordCoordinator.evaluateTranscript("Buddy", nowMs = 31000) is WakeWordDecision.WakeOnly)
    }

    @Test
    fun similarNamesDoNotWakeAndThanksBuddyEndsTheTurn() {
        for (word in listOf("body", "Bobby", "Paddy", "birdie")) {
            assertEquals(WakeWordDecision.IgnoreAmbient, WakeWordCoordinator.evaluateTranscript(word, nowMs = 1000))
        }
        WakeWordCoordinator.evaluateTranscript("Buddy", nowMs = 2000)
        assertTrue(WakeWordCoordinator.evaluateTranscript("Thanks Buddy!", nowMs = 3000) is WakeWordDecision.EndConversation)
    }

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
        assertEquals(WakeWordDecision.WakeOnly("Yes, go ahead."), wakeOnly)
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
            nowMs = 15_000L
        )
        assertEquals(
            WakeWordDecision.RouteToAi(
                query = "and what about the weather in Chennai",
                triggeredByWakeWord = false
            ),
            followUp
        )

        // Window expires after 20 seconds of inactivity (refreshed at 15_000L -> expires at 35_000L)
        val afterExpiry = WakeWordCoordinator.evaluateTranscript(
            "random background noise",
            nowMs = 35_000L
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
