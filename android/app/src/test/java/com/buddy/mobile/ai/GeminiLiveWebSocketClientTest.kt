package com.buddy.mobile.ai

import com.buddy.mobile.ai.conversation.ConversationTurn
import com.buddy.mobile.ai.conversation.TurnRole
import com.buddy.mobile.core.database.AccountDao
import com.buddy.mobile.core.database.AccountEntity
import com.buddy.mobile.core.network.AccountOutDto
import com.buddy.mobile.core.network.BuddyCloudApi
import com.buddy.mobile.core.network.CloudAiSessionTokenRequestDto
import com.buddy.mobile.core.network.CloudAiSessionTokenResponseDto
import com.buddy.mobile.core.network.LoginRequestDto
import com.buddy.mobile.core.network.MemoryChangesResponseDto
import com.buddy.mobile.core.network.MemoryDeleteResponseDto
import com.buddy.mobile.core.network.MemoryItemDto
import com.buddy.mobile.core.network.MemorySyncRequestDto
import com.buddy.mobile.core.network.MemorySyncResponseDto
import com.buddy.mobile.core.network.ModelCatalogueResponseDto
import com.buddy.mobile.core.network.ModelDownloadUrlResponseDto
import com.buddy.mobile.core.network.RegisterRequestDto
import com.buddy.mobile.core.network.SubscriptionDto
import com.buddy.mobile.core.network.TokenPairResponseDto
import com.buddy.mobile.core.network.UsageEventOutDto
import com.buddy.mobile.core.network.UsageEventRequestDto
import com.buddy.mobile.core.network.UsageSummaryDto
import com.buddy.mobile.core.security.AuthTokens
import com.buddy.mobile.core.security.InMemoryEncryptedKeyValueStore
import com.buddy.mobile.core.security.SecureTokenVault
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

class GeminiLiveWebSocketClientTest {

    private lateinit var server: MockWebServer
    private lateinit var tokenVault: SecureTokenVault
    private lateinit var accountDao: InMemoryAccountDao

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        tokenVault = SecureTokenVault(InMemoryEncryptedKeyValueStore())
        tokenVault.saveAuthTokens(AuthTokens("acct-1", "acc-tok", "ref-tok", Long.MAX_VALUE))
        tokenVault.saveCloudRobotId("acct-1", "buddy-esp32s3-01", "cloud-uuid-robot-1")
        accountDao = InMemoryAccountDao().apply {
            active = AccountEntity(
                accountId = "acct-1",
                email = "user@buddy.ai",
                displayName = "Karthik",
                subscriptionTier = "cloud_pro",
                cloudAiConsentGranted = true,
                memorySyncConsentGranted = true,
                isActive = true,
                createdAtEpochMs = 1_000L,
                updatedAtEpochMs = 1_000L
            )
        }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun generateTurn_streamsPcm16AndTranscriptAndMetersUsage() = runBlocking {
        val samplePcmOut = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val outB64 = Base64.getEncoder().encodeToString(samplePcmOut)
        val receivedClientFrames = CopyOnWriteArrayList<String>()

        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send("""{"setupComplete":{}}""")
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    receivedClientFrames.add(text)
                    if (text.contains("\"clientContent\"")) {
                        webSocket.send(
                            """
                            {
                              "serverContent": {
                                "modelTurn": {
                                  "parts": [
                                    {"text": "Hello from Gemini Live."},
                                    {"inlineData": {"mimeType": "audio/pcm;rate=16000", "data": "$outB64"}}
                                  ]
                                },
                                "turnComplete": true
                              }
                            }
                            """.trimIndent()
                        )
                    }
                }
            })
        )

        val fakeApi = FakeGeminiCloudApi(relayUrl = server.url("/ws/live").toString().replace("http://", "ws://"))
        val client = GeminiLiveWebSocketClient(
            okHttpClient = OkHttpClient(),
            buddyCloudApi = fakeApi,
            tokenVault = tokenVault,
            accountDao = accountDao,
            allowCleartextRelay = true
        )

        val audioOut = CopyOnWriteArrayList<ByteArray>()
        val result = client.generateTurn(
            robotId = "buddy-esp32s3-01",
            prompt = "Tell me a fun robot fact",
            contextTurns = listOf(
                ConversationTurn(
                    id = "turn-1",
                    robotId = "buddy-esp32s3-01",
                    role = TurnRole.USER,
                    text = "Hi Buddy",
                    timestampMs = 1_000L
                )
            ),
            outboundPcm16Chunks = listOf(ByteArray(320) { 0x11 }),
            onAudioPcm16Chunk = { audioOut.add(it) }
        )

        assertTrue(result.isSuccess)
        assertEquals("Hello from Gemini Live.", result.getOrThrow())
        assertEquals(1, audioOut.size)
        assertEquals(8, audioOut.single().size)
        assertTrue(receivedClientFrames.any { it.contains("realtimeInput") && it.contains("audio/pcm;rate=16000") })
        assertEquals("cloud-uuid-robot-1", fakeApi.lastTokenRequest?.robotId)
        assertEquals(true, fakeApi.lastTokenRequest?.consentConfirmed)
        assertEquals("cloud-uuid-robot-1", fakeApi.recordedUsage?.robotId)
        assertEquals(320L, fakeApi.recordedUsage?.audioInputBytes)
        assertEquals(8L, fakeApi.recordedUsage?.audioOutputBytes)
    }

    @Test
    fun releaseMode_rejectsCleartextWsRelayUrl() = runBlocking {
        val fakeApi = FakeGeminiCloudApi(relayUrl = "ws://insecure.buddyrobot.ai/live")
        val client = GeminiLiveWebSocketClient(
            okHttpClient = OkHttpClient(),
            buddyCloudApi = fakeApi,
            tokenVault = tokenVault,
            accountDao = accountDao,
            allowCleartextRelay = false
        )

        val res = client.generateTurn("buddy-esp32s3-01", "Hello", emptyList())
        assertTrue(res.isFailure)
        assertTrue(res.exceptionOrNull()?.message?.contains("non-TLS") == true)
    }

    @Test
    fun bargeIn_cancelsActiveTurnImmediately() = runBlocking {
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send("""{"setupComplete":{}}""")
                }
            })
        )
        val fakeApi = FakeGeminiCloudApi(relayUrl = server.url("/ws/live").toString().replace("http://", "ws://"))
        val client = GeminiLiveWebSocketClient(
            okHttpClient = OkHttpClient(),
            buddyCloudApi = fakeApi,
            tokenVault = tokenVault,
            accountDao = accountDao,
            allowCleartextRelay = true
        )

        val deferred = async {
            client.generateTurn("buddy-esp32s3-01", "Long explanation", emptyList())
        }
        delay(120L)
        client.cancelRobotGeneration("buddy-esp32s3-01")
        val outcome = deferred.await()
        assertTrue(outcome.isFailure)
    }
}

private class InMemoryAccountDao : AccountDao {
    var active: AccountEntity? = null
    override fun observeActiveAccount(): Flow<AccountEntity?> = MutableStateFlow(active)
    override suspend fun getAccountById(accountId: String): AccountEntity? =
        active?.takeIf { it.accountId == accountId }
    override suspend fun upsertAccount(account: AccountEntity) { active = account }
    override suspend fun deactivateAll() { active = null }
    override suspend fun deleteAccount(accountId: String) { active = null }
}

private class FakeGeminiCloudApi(
    private val relayUrl: String
) : BuddyCloudApi {
    var lastTokenRequest: CloudAiSessionTokenRequestDto? = null
    var recordedUsage: UsageEventRequestDto? = null

    override suspend fun issueCloudAiSessionToken(
        request: CloudAiSessionTokenRequestDto
    ): Result<CloudAiSessionTokenResponseDto> {
        lastTokenRequest = request
        return Result.success(
            CloudAiSessionTokenResponseDto(
                sessionId = "sess-gemini-1",
                sessionToken = "ephemeral-jwt",
                expiresAt = "2026-12-31T23:59:59Z",
                ttlSeconds = 300,
                provider = "gemini_live",
                relayUrl = relayUrl,
                geminiConfigured = true,
                quotaRemainingSeconds = 7200,
                quotaRemainingRequests = 2000
            )
        )
    }

    override suspend fun recordUsageEvent(request: UsageEventRequestDto): Result<UsageEventOutDto> {
        recordedUsage = request
        return Result.success(
            UsageEventOutDto(
                eventId = "evt-1",
                accountId = "acct-1",
                robotId = request.robotId,
                sessionId = request.sessionId,
                durationSeconds = request.durationSeconds,
                requestCount = request.requestCount,
                audioInputBytes = request.audioInputBytes,
                audioOutputBytes = request.audioOutputBytes,
                idempotencyKey = request.idempotencyKey
            )
        )
    }

    override suspend fun register(request: RegisterRequestDto): Result<TokenPairResponseDto> = Result.failure(UnsupportedOperationException())
    override suspend fun login(request: LoginRequestDto): Result<TokenPairResponseDto> = Result.failure(UnsupportedOperationException())
    override suspend fun refresh(refreshToken: String): Result<TokenPairResponseDto> = Result.failure(UnsupportedOperationException())
    override suspend fun logout(refreshToken: String): Result<Unit> = Result.success(Unit)
    override suspend fun getCurrentAccount(): Result<AccountOutDto> = Result.failure(UnsupportedOperationException())
    override suspend fun deleteAccount(): Result<Unit> = Result.success(Unit)
    override suspend fun syncMemory(request: MemorySyncRequestDto): Result<MemorySyncResponseDto> = Result.failure(UnsupportedOperationException())
    override suspend fun listMemories(robotId: String?, category: String?): Result<List<MemoryItemDto>> = Result.success(emptyList())
    override suspend fun deleteMemory(memoryId: String): Result<MemoryDeleteResponseDto> = Result.failure(UnsupportedOperationException())
    override suspend fun getMemoryChanges(sinceRevision: Long, limit: Int): Result<MemoryChangesResponseDto> = Result.failure(UnsupportedOperationException())
    override suspend fun getModelCatalogue(): Result<ModelCatalogueResponseDto> = Result.failure(UnsupportedOperationException())
    override suspend fun getModelDownloadUrl(modelId: String): Result<ModelDownloadUrlResponseDto> = Result.failure(UnsupportedOperationException())
    override suspend fun getUsageSummary(): Result<UsageSummaryDto> = Result.failure(UnsupportedOperationException())
    override suspend fun getCurrentSubscription(): Result<SubscriptionDto> = Result.failure(UnsupportedOperationException())
    override suspend fun updateSubscriptionPlan(tier: String): Result<SubscriptionDto> = Result.failure(UnsupportedOperationException())
}
