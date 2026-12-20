package com.buddy.mobile.connectivity.websocket

import com.buddy.mobile.connectivity.protocol.BinaryAudioFrame
import com.buddy.mobile.connectivity.protocol.BuddyMessageTypes
import com.buddy.mobile.connectivity.protocol.BuddyProtocolEnvelope
import com.buddy.mobile.connectivity.protocol.ProtocolSerializer
import com.buddy.mobile.connectivity.protocol.RobotAckPayload
import com.buddy.mobile.connectivity.protocol.RobotCommandPayload
import com.buddy.mobile.core.common.AllowlistedRobotAction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class BuddyWebSocketClientTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test(expected = IllegalArgumentException::class)
    fun config_rejectsPlaintextWs_whenDevOverrideFalse() {
        WebSocketEndpointConfig(
            url = "ws://192.168.1.50:8765",
            robotId = "buddy-1",
            sessionId = "sess-1",
            clientId = "phone-1",
            authToken = "tok",
            allowPlaintextWsForDev = false
        )
    }

    @Test
    fun lostEstablishedSession_restartsWithSessionStart() = runBlocking {
        val restarted = CompletableDeferred<String>()
        repeat(2) { attempt ->
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val env = ProtocolSerializer.decode(text)
                    if (attempt == 1) {
                        restarted.complete(env.type)
                        return
                    }
                    if (env.type != BuddyMessageTypes.SESSION_START) return
                    webSocket.send(ProtocolSerializer.encode(env.copy(
                        type = BuddyMessageTypes.ROBOT_STATUS, sequence = 1L,
                        messageId = "status-1", payload = buildJsonObject {}
                    )))
                    webSocket.send(ProtocolSerializer.encode(env.copy(
                        type = BuddyMessageTypes.ROBOT_ERROR, sequence = 2L,
                        messageId = "expired-2", payload = buildJsonObject {
                            put("code", "UNAUTHORIZED")
                            put("message", "Start a session first")
                        }
                    )))
                }
            }))
        }
        val client = BuddyWebSocketClient()
        try {
            client.connect(WebSocketEndpointConfig(
                url = server.url("/ws").toString().replace("http://", "ws://"),
                robotId = "buddy-test-01", sessionId = "sess-test-01",
                clientId = "android-test", authToken = "short-lived-token",
                allowPlaintextWsForDev = true
            ))
            assertEquals(BuddyMessageTypes.SESSION_START, withTimeout(5000) { restarted.await() })
        } finally {
            client.disconnect("test_done")
        }
    }

    @Test
    fun webSocket_connectsSendsSessionStartCommandAckAndBinaryAudio() = runBlocking {
        val receivedSessionStart = CompletableDeferred<BuddyProtocolEnvelope>()
        val receivedAudioFrame = CompletableDeferred<BinaryAudioFrame>()

        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val env = ProtocolSerializer.decode(text)
                    when (env.type) {
                        BuddyMessageTypes.SESSION_START -> receivedSessionStart.complete(env)
                        BuddyMessageTypes.ROBOT_COMMAND -> {
                            val ackPayload = ProtocolSerializer.encodePayload(
                                RobotAckPayload(
                                    ackedMessageId = env.messageId,
                                    ackedSequence = env.sequence,
                                    status = "ok"
                                )
                            )
                            val ackEnv = BuddyProtocolEnvelope(
                                robotId = env.robotId,
                                sessionId = env.sessionId,
                                messageId = "ack-${env.messageId}",
                                sequence = 100L,
                                type = BuddyMessageTypes.ROBOT_ACK,
                                timestamp = System.currentTimeMillis() / 1000L,
                                payload = ackPayload
                            )
                            webSocket.send(ProtocolSerializer.encode(ackEnv))
                        }
                    }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    receivedAudioFrame.complete(BinaryAudioFrame.decode(bytes.toByteArray()))
                }
            })
        )

        val wsUrl = server.url("/ws").toString().replace("http://", "ws://")
        val client = BuddyWebSocketClient()
        client.connect(
            WebSocketEndpointConfig(
                url = wsUrl,
                robotId = "buddy-test-01",
                sessionId = "sess-test-01",
                clientId = "android-test",
                authToken = "short-lived-token",
                allowPlaintextWsForDev = true
            )
        )

        val startEnv = withTimeout(5_000) { receivedSessionStart.await() }
        assertEquals(BuddyMessageTypes.SESSION_START, startEnv.type)

        assertTrue(client.sendCommandAndAwaitAck(
            RobotCommandPayload(action = "forward", durationMs = 250, speed = 0.65f),
            expectedRobotId = "another-robot"
        ).isFailure)
        val ack = client.sendCommandAndAwaitAck(
            RobotCommandPayload(action = AllowlistedRobotAction.NOD.wireName)
        ).getOrThrow()
        assertEquals("ok", ack.status)

        val testPcm = byteArrayOf(10, 20, 30, 40)
        assertTrue(
            client.enqueueAudioFrame(
                BinaryAudioFrame(
                    streamIdHash = 77,
                    sequence = 1L,
                    timestampMs = 20L,
                    audioBytes = testPcm
                )
            )
        )

        val decodedAudio = withTimeout(5_000) { receivedAudioFrame.await() }
        assertArrayEquals(testPcm, decodedAudio.audioBytes)

        assertEquals(WebSocketConnectionState.CONNECTED, client.connectionState.first { it == WebSocketConnectionState.CONNECTED })
        client.disconnect("test_done")
    }
}
