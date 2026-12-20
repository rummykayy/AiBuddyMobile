package com.buddy.mobile.core.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MaviRobotModeTest {

    @Test
    fun modeWireNamesRoundTripAndFallbackToCompanion() {
        for (mode in MaviRobotMode.entries) {
            assertEquals(mode, MaviRobotMode.fromWireName(mode.wireName))
            assertEquals(mode, MaviRobotMode.fromWireName(mode.wireName.uppercase()))
        }
        assertEquals(MaviRobotMode.COMPANION, MaviRobotMode.fromWireName("unknown"))
        assertEquals(MaviRobotMode.COMPANION, MaviRobotMode.fromWireName(null))
    }

    @Test
    fun modePoliciesMatchSafetyAndSurveillanceContracts() {
        assertTrue(MaviRobotMode.TALKATIVE.defaultWakeWindowMs > MaviRobotMode.COMPANION.defaultWakeWindowMs)
        assertTrue(MaviRobotMode.SURVEILLANCE.cameraActive)
        assertTrue(MaviRobotMode.PATROL.cameraActive)
        assertTrue(MaviRobotMode.SENTRY.cameraActive)
        assertFalse(MaviRobotMode.COMPANION.cameraActive)
        assertTrue(MaviRobotMode.SENTRY.motorsLocked)
        assertTrue(MaviRobotMode.FOCUS.motorsLocked)
        assertTrue(MaviRobotMode.QUIET.motorsLocked)
        assertTrue(MaviRobotMode.QUIET.defaultMicMuted)
    }
}
