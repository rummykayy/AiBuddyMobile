package com.buddy.mobile.ai

import android.content.pm.ServiceInfo
import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BuddyRobotSessionServiceTest {

    @Test
    fun coordinator_parsesActionsAndTracksStartStopLifecycle() {
        val coordinator = BuddyRobotSessionCoordinator()

        assertEquals(
            RobotSessionAction.START,
            coordinator.parseAction(BuddyRobotSessionService.ACTION_START_SESSION)
        )
        assertEquals(
            RobotSessionAction.STOP,
            coordinator.parseAction(BuddyRobotSessionService.ACTION_STOP_SESSION)
        )
        assertEquals(
            RobotSessionAction.EMERGENCY_STOP,
            coordinator.parseAction(BuddyRobotSessionService.ACTION_EMERGENCY_STOP)
        )
        assertEquals(RobotSessionAction.UNKNOWN, coordinator.parseAction("invalid"))
        assertEquals(RobotSessionAction.UNKNOWN, coordinator.parseAction(null))

        val started = coordinator.onSessionStarted(
            robotId = "buddy-01",
            robotName = "Buddy Mini",
            includeMicrophone = true
        )
        assertTrue(started.isRunning)
        assertEquals("buddy-01", started.activeRobotId)
        assertEquals("Buddy Mini", started.activeRobotName)
        assertTrue(started.includeMicrophone)

        val eStopped = coordinator.onEmergencyStop()
        assertEquals(1, eStopped.emergencyStopTriggeredCount)
        assertTrue(eStopped.isRunning)

        val stopped = coordinator.onSessionStopped("user_notification_stop")
        assertFalse(stopped.isRunning)
        assertNull(stopped.activeRobotId)
        assertFalse(stopped.includeMicrophone)
        assertEquals("user_notification_stop", stopped.lastStopReason)
    }

    @Test
    fun coordinator_resolvesForegroundServiceTypesSafelyWithMicPermission() {
        val coordinator = BuddyRobotSessionCoordinator()

        // Without RECORD_AUDIO permission, microphone FGS type must NOT be requested
        val withoutMicPerm = coordinator.resolveForegroundServiceTypes(
            includeMicrophone = true,
            hasRecordAudioPermission = false,
            sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        )
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, withoutMicPerm)

        // With RECORD_AUDIO granted and includeMicrophone=true, both types are included
        val withMicPerm = coordinator.resolveForegroundServiceTypes(
            includeMicrophone = true,
            hasRecordAudioPermission = true,
            sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        )
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            withMicPerm
        )

        // When mic is not requested, only connectedDevice is used even if permission is granted
        val connectedOnly = coordinator.resolveForegroundServiceTypes(
            includeMicrophone = false,
            hasRecordAudioPermission = true,
            sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        )
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, connectedOnly)
    }
}
