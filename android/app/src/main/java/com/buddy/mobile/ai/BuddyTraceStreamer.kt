package com.buddy.mobile.ai

import com.buddy.mobile.ai.audio.AudioPipeline
import com.buddy.mobile.ai.conversation.RobotManager
import com.buddy.mobile.ai.inference.LocalInferenceEngine
import com.buddy.mobile.connectivity.ble.BuddyBleClient
import com.buddy.mobile.connectivity.protocol.BuddyMessageTypes
import com.buddy.mobile.connectivity.websocket.BuddyWebSocketClient
import com.buddy.mobile.core.common.BuddyRuntimeConfig
import com.buddy.mobile.core.common.BuddyTraceBus
import com.buddy.mobile.core.common.BuddyTraceEvent
import com.buddy.mobile.core.common.TraceCategory
import com.buddy.mobile.core.common.TraceLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Streams real-time ESP32 <-> Phone <-> AI transaction traces & health heartbeats
 * to the laptop Admin Telemetry Console (`POST /api/traces`). Never throws or blocks audio.
 */
@Singleton
class BuddyTraceStreamer @Inject constructor(
    baseHttpClient: OkHttpClient,
    private val webSocketClient: BuddyWebSocketClient,
    private val bleClient: BuddyBleClient,
    private val robotManager: RobotManager,
    private val audioPipeline: AudioPipeline,
    private val localInferenceEngine: LocalInferenceEngine
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val started = AtomicBoolean(false)
    @Volatile private var lastRobotHeapBytes: Long? = null

    private val client: OkHttpClient = baseHttpClient.newBuilder()
        .connectTimeout(3000, TimeUnit.MILLISECONDS)
        .writeTimeout(3000, TimeUnit.MILLISECONDS)
        .readTimeout(3000, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    fun start() {
        if (!BuildConfig.DEBUG) return
        if (!started.compareAndSet(false, true)) return

        // Stream individual trace events immediately
        scope.launch {
            BuddyTraceBus.events.collect { ev ->
                postTracePayload(events = listOf(ev), includeSnapshot = false)
            }
        }

        // Observe WebSocket state transitions into BuddyTraceBus
        scope.launch {
            webSocketClient.connectionState.collect { st ->
                BuddyTraceBus.record(
                    category = TraceCategory.WS,
                    title = "WebSocket state -> ${st.name}",
                    detail = "connection=${st.name}",
                    level = if (st.name == "RECONNECTING") TraceLevel.WARN else TraceLevel.INFO,
                    robotId = robotManager.activeRobotId.value
                )
            }
        }

        // Observe BLE transitions into BuddyTraceBus
        scope.launch {
            bleClient.connectionState.collect { st ->
                BuddyTraceBus.record(
                    category = TraceCategory.BLE,
                    title = "BLE state -> ${st.name}",
                    level = if (st.name == "ERROR") TraceLevel.WARN else TraceLevel.INFO,
                    robotId = robotManager.activeRobotId.value
                )
            }
        }

        // Observe ESP32 protocol messages (skip periodic heartbeats to keep timeline noise-free)
        scope.launch {
            webSocketClient.inboundMessages.collect { env ->
                if (env.type == BuddyMessageTypes.CONNECTION_HEARTBEAT) {
                    runCatching {
                        val heap = JSONObject(env.payload.toString()).optLong("free_heap_bytes", -1L)
                        if (heap > 0L) lastRobotHeapBytes = heap
                    }
                    return@collect
                }
                BuddyTraceBus.record(
                    category = TraceCategory.WS,
                    title = "RX ${env.type}",
                    detail = env.payload.toString().take(180),
                    robotId = env.robotId
                )
            }
        }

        // Periodic telemetry snapshot every 6 seconds
        scope.launch {
            while (isActive) {
                delay(6_000L)
                postTracePayload(events = emptyList(), includeSnapshot = true)
            }
        }
    }

    private fun postTracePayload(events: List<BuddyTraceEvent>, includeSnapshot: Boolean) {
        if (!BuildConfig.DEBUG) return
        val prefs = BuddyRuntimeConfig.prefs.value
        if (!prefs.enableLaptopTraceStream) return
        val baseUrl = prefs.laptopTraceUrl.trim().trimEnd('/')
        if (!baseUrl.startsWith("http://") && !baseUrl.startsWith("https://")) return

        runCatching {
            val root = JSONObject()
            val arr = JSONArray()
            for (ev in events) {
                arr.put(
                    JSONObject().apply {
                        put("id", ev.id)
                        put("timestamp_ms", ev.timestampMs)
                        put("category", ev.category.name)
                        put("level", ev.level.name)
                        put("robot_id", ev.robotId ?: JSONObject.NULL)
                        put("title", ev.title)
                        put("detail", ev.detail)
                        if (ev.metadata.isNotEmpty()) {
                            put("metadata", JSONObject(ev.metadata))
                        }
                    }
                )
            }
            root.put("events", arr)

            if (includeSnapshot || events.isNotEmpty()) {
                val activeId = robotManager.activeRobotId.value
                val robot = activeId?.let { robotManager.getSessionState(it) }
                val routing = audioPipeline.activeRouting.value
                root.put(
                    "snapshot",
                    JSONObject().apply {
                        put("timestamp_ms", System.currentTimeMillis())
                        put("ws_state", webSocketClient.connectionState.value.name)
                        put("ble_state", bleClient.connectionState.value.name)
                        put("audio_state", audioPipeline.state.value.name)
                        put("audio_source", routing?.source?.name ?: "UNSET")
                        put("audio_sink", routing?.sink?.name ?: "UNSET")
                        put("language", prefs.language.tag)
                        put("web_grounding", prefs.enableWebSearchGrounding)
                        put("active_model", localInferenceEngine.activeModelInfo?.modelId ?: "none")
                        put("active_robot_id", activeId ?: JSONObject.NULL)
                        put("robot_wifi_rssi", robot?.wifiRssi ?: JSONObject.NULL)
                        put("robot_battery", robot?.batteryPercent ?: JSONObject.NULL)
                        put("robot_ai_mode", robot?.activeAiMode?.name ?: JSONObject.NULL)
                        put("free_heap_bytes", lastRobotHeapBytes ?: JSONObject.NULL)
                        put("paired_count", robotManager.robots.value.size)
                    }
                )
            }

            val bodyStr = root.toString()
            val mediaType = "application/json; charset=utf-8".toMediaType()
            val primaryOk = runCatching {
                val req = Request.Builder()
                    .url("$baseUrl/api/traces")
                    .header("Connection", "close")
                    .post(bodyStr.toRequestBody(mediaType))
                    .build()
                client.newCall(req).execute().use { it.isSuccessful }
            }.getOrDefault(false)
            if (!primaryOk && !baseUrl.contains("127.0.0.1") && !baseUrl.contains("localhost")) {
                val fbReq = Request.Builder()
                    .url("http://127.0.0.1:8787/api/traces")
                    .header("Connection", "close")
                    .post(bodyStr.toRequestBody(mediaType))
                    .build()
                client.newCall(fbReq).execute().close()
            }
        }
    }
}
