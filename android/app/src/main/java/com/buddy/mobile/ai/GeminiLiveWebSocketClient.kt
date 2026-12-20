package com.buddy.mobile.ai

import com.buddy.mobile.ai.conversation.ConversationTurn
import com.buddy.mobile.ai.conversation.TurnRole
import com.buddy.mobile.core.database.AccountDao
import com.buddy.mobile.core.network.BuddyCloudApi
import com.buddy.mobile.core.network.CloudAiSessionTokenRequestDto
import com.buddy.mobile.core.network.UsageEventRequestDto
import com.buddy.mobile.core.security.TokenVault
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Bidirectional Gemini Live WebSocket audio & text client powered by backend-issued
 * short-lived session tokens (`/api/v1/cloud-ai/session-token`) and metered back via
 * `/api/v1/usage/events`. Supports streaming 16 kHz PCM16 audio frames and instant barge-in.
 */
@Singleton
class GeminiLiveWebSocketClient(
    private val okHttpClient: OkHttpClient,
    private val buddyCloudApi: BuddyCloudApi,
    private val tokenVault: TokenVault,
    private val accountDao: AccountDao,
    private val allowCleartextRelay: Boolean
) {
    @Inject
    constructor(
        okHttpClient: OkHttpClient,
        buddyCloudApi: BuddyCloudApi,
        tokenVault: TokenVault,
        accountDao: AccountDao
    ) : this(
        okHttpClient = okHttpClient,
        buddyCloudApi = buddyCloudApi,
        tokenVault = tokenVault,
        accountDao = accountDao,
        allowCleartextRelay = BuildConfig.DEBUG
    )

    private data class ActiveTurn(
        val webSocket: WebSocket,
        val deferred: CompletableDeferred<Result<String>>
    )

    private val activeTurns = ConcurrentHashMap<String, ActiveTurn>()
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun generateTurn(
        robotId: String,
        prompt: String,
        contextTurns: List<ConversationTurn>,
        outboundPcm16Chunks: List<ByteArray> = emptyList(),
        onAudioPcm16Chunk: ((ByteArray) -> Unit)? = null
    ): Result<String> {
        val accountId = tokenVault.getActiveAccountId()
        val consentConfirmed = if (accountId != null) {
            accountDao.getAccountById(accountId)?.cloudAiConsentGranted == true
        } else {
            false
        }
        val cloudRobotId = if (accountId != null) {
            tokenVault.getCloudRobotId(accountId, robotId) ?: robotId
        } else {
            robotId
        }

        val tokenResp = buddyCloudApi.issueCloudAiSessionToken(
            CloudAiSessionTokenRequestDto(
                robotId = cloudRobotId,
                consentConfirmed = consentConfirmed
            )
        ).getOrElse { return Result.failure(it) }

        if (tokenResp.expiresAt.isNotBlank() && accountId != null) {
            val expMs = runCatching { java.time.Instant.parse(tokenResp.expiresAt).toEpochMilli() }
                .getOrElse { System.currentTimeMillis() + (tokenResp.ttlSeconds * 1_000L) }
            tokenVault.saveCloudAiSessionToken(accountId, tokenResp.sessionToken, expMs)
        }

        if (!tokenResp.geminiConfigured) {
            return Result.failure(
                IllegalStateException("Gemini Live relay is not configured on backend; using local Qwen")
            )
        }

        val relayUrl = tokenResp.relayUrl.trim()
        val isWss = relayUrl.startsWith("wss://", ignoreCase = true)
        val isWs = relayUrl.startsWith("ws://", ignoreCase = true)
        if (!isWss && !(isWs && allowCleartextRelay)) {
            return Result.failure(
                IllegalStateException("Refusing non-TLS Gemini relay URL in release build: $relayUrl")
            )
        }

        cancelRobotGeneration(robotId)

        val startedMs = System.currentTimeMillis()
        val resultDeferred = CompletableDeferred<Result<String>>()
        val setupReady = CompletableDeferred<Unit>()
        val transcript = StringBuilder()
        var audioInputBytes = 0L
        var audioOutputBytes = 0L

        val request = Request.Builder()
            .url(relayUrl)
            .header("Authorization", "Bearer ${tokenResp.sessionToken}")
            .header("X-Buddy-Session-Id", tokenResp.sessionId)
            .header("X-Buddy-Robot-Id", cloudRobotId)
            .build()

        val ws = okHttpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(buildSetupPayload())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleServerFrame(
                    rawText = text,
                    setupReady = setupReady,
                    transcript = transcript,
                    resultDeferred = resultDeferred,
                    onAudio = { bytes ->
                        audioOutputBytes += bytes.size.toLong()
                        onAudioPcm16Chunk?.invoke(bytes)
                    }
                )
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleServerFrame(
                    rawText = bytes.utf8(),
                    setupReady = setupReady,
                    transcript = transcript,
                    resultDeferred = resultDeferred,
                    onAudio = { pcm ->
                        audioOutputBytes += pcm.size.toLong()
                        onAudioPcm16Chunk?.invoke(pcm)
                    }
                )
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!resultDeferred.isCompleted) {
                    val reply = transcript.toString().trim()
                    if (reply.isNotEmpty() || audioOutputBytes > 0L) {
                        resultDeferred.complete(Result.success(reply.ifEmpty { VOICE_STREAMED_PLACEHOLDER }))
                    } else {
                        resultDeferred.complete(
                            Result.failure(IllegalStateException("Gemini Live closed ($code): $reason"))
                        )
                    }
                }
                setupReady.cancel()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                setupReady.completeExceptionally(t)
                if (!resultDeferred.isCompleted) {
                    resultDeferred.complete(Result.failure(t))
                }
            }
        })

        activeTurns[robotId] = ActiveTurn(ws, resultDeferred)

        return try {
            // Wait briefly for setupComplete before streaming 16 kHz PCM16 + user turn
            withTimeoutOrNull(4_000L) {
                runCatching { setupReady.await() }
            }

            for (chunk in outboundPcm16Chunks) {
                if (chunk.isEmpty() || resultDeferred.isCompleted) continue
                audioInputBytes += chunk.size.toLong()
                ws.send(buildRealtimePcm16ChunkPayload(chunk))
            }
            if (!resultDeferred.isCompleted) {
                ws.send(buildClientContentPayload(prompt, contextTurns))
            }

            val finalResult = withTimeoutOrNull(25_000L) {
                resultDeferred.await()
            } ?: Result.failure(IllegalStateException("Gemini Live turn timed out"))

            if (finalResult.isSuccess || audioOutputBytes > 0L) {
                val elapsedSec = (((System.currentTimeMillis() - startedMs) + 999L) / 1000L)
                    .toInt()
                    .coerceAtLeast(1)
                runCatching {
                    buddyCloudApi.recordUsageEvent(
                        UsageEventRequestDto(
                            robotId = cloudRobotId,
                            sessionId = tokenResp.sessionId.ifBlank { UUID.randomUUID().toString() },
                            durationSeconds = elapsedSec,
                            requestCount = 1,
                            audioInputBytes = audioInputBytes,
                            audioOutputBytes = audioOutputBytes,
                            idempotencyKey = "gemini-${tokenResp.sessionId}-${UUID.randomUUID()}"
                        )
                    )
                }
            }
            finalResult
        } catch (ce: CancellationException) {
            ws.cancel()
            throw ce
        } finally {
            activeTurns.remove(robotId)
            runCatching { ws.close(1000, "turn_finished") }
        }
    }

    fun cancelRobotGeneration(robotId: String) {
        val active = activeTurns.remove(robotId) ?: return
        runCatching {
            active.webSocket.send("""{"clientContent":{"turnComplete":false}}""")
        }
        active.webSocket.cancel()
        if (!active.deferred.isCompleted) {
            active.deferred.complete(Result.failure(CancellationException("Gemini Live barge-in cancelled")))
        }
    }

    private fun handleServerFrame(
        rawText: String,
        setupReady: CompletableDeferred<Unit>,
        transcript: StringBuilder,
        resultDeferred: CompletableDeferred<Result<String>>,
        onAudio: (ByteArray) -> Unit
    ) {
        val root = runCatching { json.parseToJsonElement(rawText).jsonObject }.getOrNull() ?: return
        if ("setupComplete" in root) {
            setupReady.complete(Unit)
        }
        val serverContent = root["serverContent"]?.jsonObject ?: return

        val modelTurn = serverContent["modelTurn"]?.jsonObject
        val parts: JsonArray? = modelTurn?.get("parts")?.jsonArray
        if (parts != null) {
            for (elem in parts) {
                val part = elem as? JsonObject ?: continue
                part["text"]?.jsonPrimitive?.content?.let { delta ->
                    transcript.append(delta)
                }
                val inlineData = part["inlineData"] as? JsonObject
                val mimeType = inlineData?.get("mimeType")?.jsonPrimitive?.content.orEmpty()
                val dataB64 = inlineData?.get("data")?.jsonPrimitive?.content
                if (!dataB64.isNullOrBlank() && mimeType.startsWith("audio/pcm", ignoreCase = true)) {
                    val decoded = runCatching { Base64.getDecoder().decode(dataB64) }.getOrNull()
                    if (decoded != null && decoded.isNotEmpty()) {
                        val pcm16k = if (mimeType.contains("24000")) {
                            resamplePcm16(decoded, 24_000, 16_000)
                        } else {
                            decoded
                        }
                        onAudio(pcm16k)
                    }
                }
            }
        }

        val outTransText = serverContent["outputTranscription"]?.jsonObject
            ?.get("text")?.jsonPrimitive?.content
        if (!outTransText.isNullOrBlank() && transcript.isEmpty()) {
            transcript.append(outTransText)
        }

        val interrupted = serverContent["interrupted"]?.jsonPrimitive?.booleanOrNull == true
        val turnComplete = serverContent["turnComplete"]?.jsonPrimitive?.booleanOrNull == true
        if ((turnComplete || interrupted) && !resultDeferred.isCompleted) {
            val reply = transcript.toString().trim()
            if (interrupted && reply.isEmpty()) {
                resultDeferred.complete(Result.failure(CancellationException("Gemini Live interrupted")))
            } else {
                resultDeferred.complete(Result.success(reply.ifEmpty { VOICE_STREAMED_PLACEHOLDER }))
            }
        }
    }

    private fun buildSetupPayload(): String = buildJsonObject {
        put("setup", buildJsonObject {
            put("model", "models/gemini-2.0-flash-live-001")
            put("generationConfig", buildJsonObject {
                put("responseModalities", buildJsonArray {
                    add(JsonPrimitive("AUDIO"))
                    add(JsonPrimitive("TEXT"))
                })
                put("speechConfig", buildJsonObject {
                    put("voiceConfig", buildJsonObject {
                        put("prebuiltVoiceConfig", buildJsonObject {
                            put("voiceName", "Puck")
                        })
                    })
                })
            })
            put("systemInstruction", buildJsonObject {
                put("parts", buildJsonArray {
                    add(buildJsonObject {
                        put(
                            "text",
                            "You are Buddy, a friendly physical robot assistant. Answer clearly and concisely in 1 to 3 sentences suitable for spoken playback."
                        )
                    })
                })
            })
            put("outputAudioTranscription", buildJsonObject {})
        })
    }.toString()

    private fun buildRealtimePcm16ChunkPayload(pcm16Bytes: ByteArray): String = buildJsonObject {
        put("realtimeInput", buildJsonObject {
            put("mediaChunks", buildJsonArray {
                add(buildJsonObject {
                    put("mimeType", "audio/pcm;rate=16000")
                    put("data", Base64.getEncoder().encodeToString(pcm16Bytes))
                })
            })
        })
    }.toString()

    private fun buildClientContentPayload(
        prompt: String,
        contextTurns: List<ConversationTurn>
    ): String = buildJsonObject {
        put("clientContent", buildJsonObject {
            put("turns", buildJsonArray {
                for (turn in contextTurns.takeLast(6)) {
                    val role = if (turn.role == TurnRole.USER) "user" else "model"
                    add(buildJsonObject {
                        put("role", role)
                        put("parts", buildJsonArray {
                            add(buildJsonObject { put("text", turn.text) })
                        })
                    })
                }
                add(buildJsonObject {
                    put("role", "user")
                    put("parts", buildJsonArray {
                        add(buildJsonObject { put("text", prompt) })
                    })
                })
            })
            put("turnComplete", true)
        })
    }.toString()

    private fun resamplePcm16(input: ByteArray, fromRate: Int, toRate: Int): ByteArray {
        val inSamples = input.size / 2
        if (inSamples <= 1 || fromRate == toRate) return input
        val outSamples = ((inSamples.toLong() * toRate) / fromRate).toInt().coerceAtLeast(1)
        val out = ByteArray(outSamples * 2)
        val ratio = fromRate.toDouble() / toRate.toDouble()
        for (i in 0 until outSamples) {
            val srcPos = i * ratio
            val idx0 = srcPos.toInt().coerceIn(0, inSamples - 1)
            val idx1 = (idx0 + 1).coerceIn(0, inSamples - 1)
            val frac = srcPos - idx0
            val s0 = ((input[idx0 * 2 + 1].toInt() shl 8) or (input[idx0 * 2].toInt() and 0xFF)).toShort().toDouble()
            val s1 = ((input[idx1 * 2 + 1].toInt() shl 8) or (input[idx1 * 2].toInt() and 0xFF)).toShort().toDouble()
            val sample = (s0 + (s1 - s0) * frac).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            out[i * 2] = (sample and 0xFF).toByte()
            out[i * 2 + 1] = ((sample ushr 8) and 0xFF).toByte()
        }
        return out
    }

    companion object {
        const val VOICE_STREAMED_PLACEHOLDER = "[Gemini Live voice reply streamed]"
    }
}
