package com.buddy.mobile.ai

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.buddy.mobile.ai.audio.AudioPipeline
import com.buddy.mobile.ai.conversation.RobotManager
import com.buddy.mobile.connectivity.websocket.BuddyWebSocketClient
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

data class RobotSessionServiceState(
    val isRunning: Boolean = false,
    val activeRobotId: String? = null,
    val activeRobotName: String? = null,
    val includeMicrophone: Boolean = false,
    val lastStopReason: String? = null,
    val emergencyStopTriggeredCount: Int = 0
)

enum class RobotSessionAction {
    START,
    STOP,
    EMERGENCY_STOP,
    UNKNOWN
}

/**
 * Pure JVM-testable state coordinator for [BuddyRobotSessionService].
 */
@Singleton
class BuddyRobotSessionCoordinator @Inject constructor() {
    private val _state = MutableStateFlow(RobotSessionServiceState())
    val state: StateFlow<RobotSessionServiceState> = _state.asStateFlow()

    fun parseAction(action: String?): RobotSessionAction = when (action) {
        BuddyRobotSessionService.ACTION_START_SESSION -> RobotSessionAction.START
        BuddyRobotSessionService.ACTION_STOP_SESSION -> RobotSessionAction.STOP
        BuddyRobotSessionService.ACTION_EMERGENCY_STOP -> RobotSessionAction.EMERGENCY_STOP
        else -> RobotSessionAction.UNKNOWN
    }

    fun onSessionStarted(
        robotId: String,
        robotName: String,
        includeMicrophone: Boolean
    ): RobotSessionServiceState {
        val next = _state.value.copy(
            isRunning = true,
            activeRobotId = robotId,
            activeRobotName = robotName.ifBlank { robotId },
            includeMicrophone = includeMicrophone,
            lastStopReason = null
        )
        _state.value = next
        return next
    }

    fun onEmergencyStop(): RobotSessionServiceState {
        val next = _state.value.copy(
            emergencyStopTriggeredCount = _state.value.emergencyStopTriggeredCount + 1
        )
        _state.value = next
        return next
    }

    fun onSessionStopped(reason: String): RobotSessionServiceState {
        val next = _state.value.copy(
            isRunning = false,
            activeRobotId = null,
            activeRobotName = null,
            includeMicrophone = false,
            lastStopReason = reason
        )
        _state.value = next
        return next
    }

    fun resolveForegroundServiceTypes(
        includeMicrophone: Boolean,
        hasRecordAudioPermission: Boolean,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): Int {
        var types = if (sdkInt >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        } else {
            0
        }
        if (includeMicrophone && hasRecordAudioPermission && sdkInt >= Build.VERSION_CODES.R) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        return types
    }
}

/**
 * User-perceptible, stoppable Foreground Service for active Buddy robot audio/AI sessions.
 * Compliant with Android 14/15 `connectedDevice` and `microphone` foreground service types.
 */
@AndroidEntryPoint
class BuddyRobotSessionService : Service() {

    @Inject lateinit var coordinator: BuddyRobotSessionCoordinator
    @Inject lateinit var audioPipeline: AudioPipeline
    @Inject lateinit var robotManager: RobotManager
    @Inject lateinit var webSocketClient: BuddyWebSocketClient

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (coordinator.parseAction(intent?.action)) {
            RobotSessionAction.START -> {
                val robotId = intent?.getStringExtra(EXTRA_ROBOT_ID)?.takeIf { it.isNotBlank() }
                    ?: robotManager.activeRobotId.value
                    ?: "buddy-robot"
                val robotName = intent?.getStringExtra(EXTRA_ROBOT_NAME)?.takeIf { it.isNotBlank() }
                    ?: robotManager.getSessionState(robotId)?.displayName
                    ?: robotId
                val requestMic = intent?.getBooleanExtra(EXTRA_INCLUDE_MICROPHONE, false) ?: false
                val hasRecordAudio = ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                val effectiveMic = requestMic && hasRecordAudio

                coordinator.onSessionStarted(robotId, robotName, effectiveMic)
                val notification = buildSessionNotification(robotName, effectiveMic)
                val serviceTypes = coordinator.resolveForegroundServiceTypes(
                    includeMicrophone = effectiveMic,
                    hasRecordAudioPermission = hasRecordAudio
                )

                val started = runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        startForeground(NOTIFICATION_ID, notification, serviceTypes)
                    } else {
                        startForeground(NOTIFICATION_ID, notification)
                    }
                }
                if (started.isFailure) {
                    stopSessionAndSelf("foreground_start_failed")
                    return START_NOT_STICKY
                }
                acquireLocks()
            }

            RobotSessionAction.EMERGENCY_STOP -> {
                val robotId = coordinator.state.value.activeRobotId ?: robotManager.activeRobotId.value
                webSocketClient.sendSafetyStop()
                if (robotId != null) {
                    audioPipeline.bargeIn(robotId, reason = "notification_emergency_stop")
                    robotManager.updateConnectionAndTelemetry(
                        robotId = robotId,
                        safetyStopActive = true
                    )
                }
                coordinator.onEmergencyStop()
            }

            RobotSessionAction.STOP -> {
                stopSessionAndSelf("user_notification_stop")
            }

            RobotSessionAction.UNKNOWN -> {
                if (!coordinator.state.value.isRunning) {
                    stopSelf(startId)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        cleanupActiveResources("service_destroyed")
        super.onDestroy()
    }

    private fun stopSessionAndSelf(reason: String) {
        cleanupActiveResources(reason)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun acquireLocks() {
        runCatching {
            if (wakeLock == null) {
                val pm = getSystemService(PowerManager::class.java)
                wakeLock = pm?.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "BuddyMobileAI::RobotSessionWakeLock"
                )?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(6 * 60 * 60 * 1000L)
            }
        }
        runCatching {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(WifiManager::class.java)
                val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(lockMode, "BuddyMobileAI::RobotWifiLock")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        wifiLock = null
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    private fun cleanupActiveResources(reason: String) {
        releaseLocks()
        if (coordinator.state.value.isRunning) {
            audioPipeline.stopStream()
            coordinator.onSessionStopped(reason)
        }
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Buddy Robot Active Session",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shown while Buddy Mobile AI is connected to a paired robot or streaming voice audio."
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildSessionNotification(robotName: String, micActive: Boolean): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openAppPending = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, BuddyRobotSessionService::class.java).apply {
            action = ACTION_STOP_SESSION
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val eStopIntent = Intent(this, BuddyRobotSessionService::class.java).apply {
            action = ACTION_EMERGENCY_STOP
        }
        val eStopPending = PendingIntent.getService(
            this,
            2,
            eStopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val detail = if (micActive) {
            "Connected to $robotName • Mic & AI host active"
        } else {
            "Connected to $robotName • Robot link & AI host active"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Buddy Robot Session Active")
            .setContentText(detail)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppPending)
            .addAction(0, "Stop Session", stopPending)
            .addAction(0, "E-STOP", eStopPending)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "buddy_robot_session"
        const val NOTIFICATION_ID = 1001

        const val ACTION_START_SESSION = "com.buddy.mobile.ai.action.START_ROBOT_SESSION"
        const val ACTION_STOP_SESSION = "com.buddy.mobile.ai.action.STOP_ROBOT_SESSION"
        const val ACTION_EMERGENCY_STOP = "com.buddy.mobile.ai.action.EMERGENCY_STOP"

        const val EXTRA_ROBOT_ID = "extra_robot_id"
        const val EXTRA_ROBOT_NAME = "extra_robot_name"
        const val EXTRA_INCLUDE_MICROPHONE = "extra_include_microphone"

        fun createStartIntent(
            context: Context,
            robotId: String,
            robotName: String,
            includeMicrophone: Boolean
        ): Intent = Intent(context, BuddyRobotSessionService::class.java).apply {
            action = ACTION_START_SESSION
            putExtra(EXTRA_ROBOT_ID, robotId)
            putExtra(EXTRA_ROBOT_NAME, robotName)
            putExtra(EXTRA_INCLUDE_MICROPHONE, includeMicrophone)
        }

        fun createStopIntent(context: Context): Intent =
            Intent(context, BuddyRobotSessionService::class.java).apply {
                action = ACTION_STOP_SESSION
            }
    }
}
