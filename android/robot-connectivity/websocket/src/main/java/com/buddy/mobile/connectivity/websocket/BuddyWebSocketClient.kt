package com.buddy.mobile.connectivity.websocket

import android.util.Log
import com.buddy.mobile.connectivity.protocol.BinaryAudioFrame
import com.buddy.mobile.connectivity.protocol.BuddyMessageTypes
import com.buddy.mobile.connectivity.protocol.BuddyProtocolEnvelope
import com.buddy.mobile.connectivity.protocol.DuplicateMessageGuard
import com.buddy.mobile.connectivity.protocol.HeartbeatPayload
import com.buddy.mobile.connectivity.protocol.ProtocolSerializer
import com.buddy.mobile.connectivity.protocol.RobotAckPayload
import com.buddy.mobile.connectivity.protocol.RobotCommandPayload
import com.buddy.mobile.connectivity.protocol.SequenceTracker
import com.buddy.mobile.connectivity.protocol.SessionEndPayload
import com.buddy.mobile.connectivity.protocol.SessionStartPayload
import com.buddy.mobile.core.common.AllowlistedRobotAction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.min

enum class WebSocketConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    CLOSED
}

data class WebSocketEndpointConfig(
    val url: String,
    val robotId: String,
    val sessionId: String,
    val clientId: String,
    val authToken: String,
    val heartbeatIntervalMs: Long = 5_000L,
    val heartbeatTimeoutMs: Long = 25_000L,
    val initialReconnectDelayMs: Long = 1_000L,
    val maxReconnectDelayMs: Long = 30_000L,
    val allowPlaintextWsForDev: Boolean = false
) {
    init {
        val isWss = url.startsWith("wss://", ignoreCase = true)
        val isWs = url.startsWith("ws://", ignoreCase = true)
        require(isWss || (isWs && allowPlaintextWsForDev)) {
            "Production connections require wss://; ws:// requires allowPlaintextWsForDev=true"
        }
        require(robotId.isNotBlank()) { "robotId must not be blank" }
        require(sessionId.isNotBlank()) { "sessionId must not be blank" }
    }
}

/**
 * Resilient WebSocket client for per-robot audio/control communication over Wi-Fi.
 * Supports:
 * - Versioned envelope (`protocol_version = 1`) + binary audio frames
 * - Heartbeat & timeout watchdog + exponential-backoff reconnect
 * - Inbound duplicate suppression (`DuplicateMessageGuard`)
 * - Outbound ACK tracking + bounded audio backpressure + safety STOP priority
 */
class BuddyWebSocketClient(
    private val okHttpClient: OkHttpClient = defaultOkHttpClient(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {
    private val _connectionState = MutableStateFlow(WebSocketConnectionState.DISCONNECTED)
    val connectionState: StateFlow<WebSocketConnectionState> = _connectionState.asStateFlow()

    private val _inboundMessages = MutableSharedFlow<BuddyProtocolEnvelope>(extraBufferCapacity = 64)
    val inboundMessages: Flow<BuddyProtocolEnvelope> = _inboundMessages.asSharedFlow()

    private val _inboundAudio = MutableSharedFlow<BinaryAudioFrame>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val inboundAudio: Flow<BinaryAudioFrame> = _inboundAudio.asSharedFlow()

    private val sequenceTracker = SequenceTracker()
    private val duplicateGuard = DuplicateMessageGuard()
    private val pendingAcks = ConcurrentHashMap<String, CompletableDeferred<RobotAckPayload>>()

    private val audioOutboundQueue = Channel<ByteString>(
        capacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    @Volatile private var activeConfig: WebSocketEndpointConfig? = null
    @Volatile private var activeWebSocket: WebSocket? = null
    @Volatile private var lastPongOrMessageMs: Long = 0L
    @Volatile private var manualDisconnect: Boolean = false

    private var heartbeatJob: Job? = null
    private var audioSenderJob: Job? = null
    private var reconnectJob: Job? = null
    private var reconnectAttempt: Int = 0

    fun connect(config: WebSocketEndpointConfig) {
        manualDisconnect = false
        reconnectJob?.cancel()
        reconnectJob = null
        activeConfig = config
        reconnectAttempt = 0
        duplicateGuard.reset()
        sequenceTracker.reset()
        openSocket(config, isReconnect = false)
    }

    fun disconnect(reason: String = "client_disconnect") {
        manualDisconnect = true
        reconnectJob?.cancel()
        reconnectJob = null
        val cfg = activeConfig
        val ws = activeWebSocket
        activeWebSocket = null
        if (cfg != null && ws != null) {
            val payload = ProtocolSerializer.encodePayload(SessionEndPayload(reason = reason))
            runCatching { ws.send(buildEncodedEnvelope(cfg, BuddyMessageTypes.SESSION_END, payload)) }
        }
        stopLoops()
        ws?.close(1000, reason)
        pendingAcks.values.forEach { it.cancel() }
        pendingAcks.clear()
        _connectionState.value = WebSocketConnectionState.CLOSED
    }

    /**
     * Sends a safety-critical command immediately, bypassing normal audio backpressure queues.
     */
    fun sendSafetyStop(): Boolean {
        clearOutboundAudioQueue()
        val cfg = activeConfig ?: return false
        val ws = activeWebSocket ?: return false
        val payload = ProtocolSerializer.encodePayload(
            RobotCommandPayload(
                action = AllowlistedRobotAction.STOP.wireName,
                durationMs = 0,
                speed = 0.0f,
                priority = "safety"
            )
        )
        return ws.send(buildEncodedEnvelope(cfg, BuddyMessageTypes.ROBOT_COMMAND, payload))
    }

    /**
     * Drains any queued outbound audio frames immediately (used on barge-in or disconnect).
     */
    fun clearOutboundAudioQueue() {
        while (audioOutboundQueue.tryReceive().isSuccess) {
            // drain
        }
    }

    fun sendEnvelope(type: String, payload: JsonObject): String? {
        val cfg = activeConfig ?: return null
        val ws = activeWebSocket ?: return null
        val msgId = UUID.randomUUID().toString()
        val encoded = buildEncodedEnvelope(cfg, type, payload, messageId = msgId)
        return if (ws.send(encoded)) msgId else null
    }

    suspend fun sendCommandAndAwaitAck(
        command: RobotCommandPayload,
        timeoutMs: Long = 3_000L,
        expectedRobotId: String? = null
    ): Result<RobotAckPayload> {
        val cfg = activeConfig ?: return Result.failure(IllegalStateException("Not configured"))
        if (expectedRobotId != null && cfg.robotId != expectedRobotId) {
            return Result.failure(IllegalStateException("Selected robot is not connected"))
        }
        val ws = activeWebSocket ?: return Result.failure(IllegalStateException("WebSocket not connected"))

        val msgId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<RobotAckPayload>()
        pendingAcks[msgId] = deferred

        val payload = ProtocolSerializer.encodePayload(command)
        val sent = ws.send(buildEncodedEnvelope(cfg, BuddyMessageTypes.ROBOT_COMMAND, payload, messageId = msgId))
        if (!sent) {
            pendingAcks.remove(msgId)
            return Result.failure(IllegalStateException("Failed to enqueue WebSocket command"))
        }

        return runCatching {
            withTimeout(timeoutMs) { deferred.await() }.also { ack ->
                check(ack.status == "ok") { ack.detail ?: "Robot rejected command" }
            }
        }.also {
            pendingAcks.remove(msgId)
        }
    }

    fun enqueueAudioFrame(frame: BinaryAudioFrame): Boolean {
        if (_connectionState.value != WebSocketConnectionState.CONNECTED) return false
        return audioOutboundQueue.trySend(frame.encode().toByteString()).isSuccess
    }

    private fun openSocket(config: WebSocketEndpointConfig, isReconnect: Boolean) {
        stopLoops()
        val previous = activeWebSocket
        activeWebSocket = null
        runCatching { previous?.close(1000, "superseded") }

        _connectionState.value = if (isReconnect) {
            WebSocketConnectionState.RECONNECTING
        } else {
            WebSocketConnectionState.CONNECTING
        }
        runCatching { Log.i(TAG, "Opening WebSocket url=${config.url} reconnect=$isReconnect") }

        val request = Request.Builder()
            .url(config.url)
            .header("X-Buddy-Robot-Id", config.robotId)
            .header("X-Buddy-Session-Id", config.sessionId)
            .build()

        activeWebSocket = okHttpClient.newWebSocket(request, object : WebSocketListener() {
            private var sessionEstablished = false

            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (activeWebSocket !== webSocket) {
                    webSocket.close(1000, "superseded")
                    return
                }
                reconnectAttempt = 0
                lastPongOrMessageMs = System.currentTimeMillis()
                val startPayload = ProtocolSerializer.encodePayload(
                    SessionStartPayload(
                        clientId = config.clientId,
                        authToken = config.authToken
                    )
                )
                if (!webSocket.send(buildEncodedEnvelope(config, BuddyMessageTypes.SESSION_START, startPayload))) {
                    webSocket.cancel()
                    return
                }
                // Audio and drive observers must never enqueue ahead of session.start.
                _connectionState.value = WebSocketConnectionState.CONNECTED
                startHeartbeatAndAudioLoops(config, webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (activeWebSocket !== webSocket) return
                lastPongOrMessageMs = System.currentTimeMillis()
                val envelope = runCatching { ProtocolSerializer.decode(text) }
                    .onFailure { runCatching { Log.w(TAG, "Invalid robot envelope") } }
                    .getOrNull() ?: return
                if (envelope.robotId != config.robotId || envelope.sessionId != config.sessionId) return
                if (!duplicateGuard.accept(envelope.messageId, envelope.sequence, allowOutOfOrderIfFreshId = true)) {
                    return
                }
                if (envelope.type == BuddyMessageTypes.ROBOT_ACK) {
                    val ack = runCatching {
                        ProtocolSerializer.decodePayload<RobotAckPayload>(envelope.payload)
                    }.getOrNull()
                    if (ack != null) {
                        pendingAcks.remove(ack.ackedMessageId)?.complete(ack)
                    }
                }
                _inboundMessages.tryEmit(envelope)
                if (envelope.type == BuddyMessageTypes.ROBOT_STATUS) sessionEstablished = true
                // Recover an expired session once. Never loop on rejected credentials
                // or replay commands or audio from the old connection.
                if (sessionEstablished && envelope.type == BuddyMessageTypes.ROBOT_ERROR &&
                    envelope.payload["code"] == JsonPrimitive("UNAUTHORIZED") &&
                    envelope.payload["message"] == JsonPrimitive("Start a session first")
                ) {
                    handleSocketLoss(config, webSocket)
                    webSocket.cancel()
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (activeWebSocket !== webSocket) return
                lastPongOrMessageMs = System.currentTimeMillis()
                val frame = runCatching { BinaryAudioFrame.decode(bytes.toByteArray()) }.getOrNull() ?: return
                _inboundAudio.tryEmit(frame)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                runCatching { Log.w(TAG, "WebSocket closed code=$code reason=$reason") }
                handleSocketLoss(config, webSocket)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                runCatching { Log.e(TAG, "WebSocket failure: ${t.message}", t) }
                handleSocketLoss(config, webSocket)
            }
        })
    }

    private fun startHeartbeatAndAudioLoops(config: WebSocketEndpointConfig, ws: WebSocket) {
        heartbeatJob = scope.launch {
            while (isActive) {
                delay(config.heartbeatIntervalMs)
                val now = System.currentTimeMillis()
                if (now - lastPongOrMessageMs > config.heartbeatTimeoutMs) {
                    ws.cancel()
                    break
                }
                val hb = ProtocolSerializer.encodePayload(HeartbeatPayload(uptimeMs = now))
                ws.send(buildEncodedEnvelope(config, BuddyMessageTypes.CONNECTION_HEARTBEAT, hb))
            }
        }

        audioSenderJob = scope.launch {
            for (frameBytes in audioOutboundQueue) {
                if (!isActive || activeWebSocket !== ws) break
                ws.send(frameBytes)
            }
        }
    }

    private fun handleSocketLoss(config: WebSocketEndpointConfig, webSocket: WebSocket) {
        if (activeWebSocket !== webSocket) return
        stopLoops()
        activeWebSocket = null
        if (manualDisconnect) {
            _connectionState.value = WebSocketConnectionState.CLOSED
            return
        }
        _connectionState.value = WebSocketConnectionState.RECONNECTING
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            val expDelay = config.initialReconnectDelayMs * (1L shl min(reconnectAttempt, 5))
            val delayMs = min(expDelay, config.maxReconnectDelayMs)
            reconnectAttempt++
            delay(delayMs)
            if (!manualDisconnect) {
                openSocket(config, isReconnect = true)
            }
        }
    }

    private fun stopLoops() {
        heartbeatJob?.cancel()
        audioSenderJob?.cancel()
        heartbeatJob = null
        audioSenderJob = null
        clearOutboundAudioQueue()
    }

    private fun buildEncodedEnvelope(
        config: WebSocketEndpointConfig,
        type: String,
        payload: JsonObject,
        messageId: String = UUID.randomUUID().toString()
    ): String {
        val env = BuddyProtocolEnvelope(
            protocolVersion = BuddyProtocolEnvelope.PROTOCOL_VERSION_V1,
            robotId = config.robotId,
            sessionId = config.sessionId,
            messageId = messageId,
            sequence = sequenceTracker.nextSequence(),
            type = type,
            timestamp = System.currentTimeMillis() / 1000L,
            payload = payload
        )
        return ProtocolSerializer.encode(env)
    }

    companion object {
        private const val TAG = "BuddyWebSocket"

        fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
