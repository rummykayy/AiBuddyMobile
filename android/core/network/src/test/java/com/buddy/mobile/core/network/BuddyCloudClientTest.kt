package com.buddy.mobile.core.network

import com.buddy.mobile.core.security.AuthTokens
import com.buddy.mobile.core.security.InMemoryEncryptedKeyValueStore
import com.buddy.mobile.core.security.SecureTokenVault
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class BuddyCloudClientTest {

    private lateinit var server: MockWebServer
    private lateinit var tokenVault: SecureTokenVault
    private lateinit var client: OkHttpBuddyCloudClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        tokenVault = SecureTokenVault(InMemoryEncryptedKeyValueStore())
        client = OkHttpBuddyCloudClient(
            config = BuddyCloudConfig(
                baseUrl = server.url("/").toString(),
                allowCleartextForDev = true
            ),
            tokenVault = tokenVault
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test(expected = IllegalArgumentException::class)
    fun config_rejectsCleartextHttp_whenDevFlagIsFalse() {
        BuddyCloudConfig(baseUrl = "http://api.buddyrobot.ai", allowCleartextForDev = false)
    }

    @Test
    fun loginAndRefreshOn401_attachesBearerHeaderAndRetriesOnce() = runTest {
        tokenVault.saveAuthTokens(
            AuthTokens(
                accountId = "acct-1",
                accessToken = "expired-access",
                refreshToken = "refresh-1",
                accessTokenExpiresAtEpochMs = 1L
            )
        )

        // 1st call -> 401
        server.enqueue(MockResponse().setResponseCode(401))
        // Refresh call -> 200 new tokens
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "access_token": "fresh-access",
                  "refresh_token": "refresh-2",
                  "token_type": "bearer",
                  "expires_in": 900,
                  "account": {
                    "account_id": "acct-1",
                    "email": "user@buddy.ai",
                    "display_name": "Karthik",
                    "role": "user",
                    "is_active": true,
                    "created_at": "2026-12-12T10:00:00Z"
                  }
                }
                """.trimIndent()
            )
        )
        // Retried call -> 200
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "account_id": "acct-1",
                  "tier": "cloud_pro",
                  "period_start": "2026-12-01T00:00:00Z",
                  "period_end": "2027-01-01T00:00:00Z",
                  "total_duration_seconds": 120,
                  "total_requests": 10,
                  "total_audio_input_bytes": 1024,
                  "total_audio_output_bytes": 2048,
                  "quota_limit_seconds": 7200,
                  "quota_limit_requests": 2000,
                  "remaining_seconds": 7080,
                  "remaining_requests": 1990,
                  "by_robot": []
                }
                """.trimIndent()
            )
        )

        val summary = client.getUsageSummary().getOrThrow()
        assertEquals("cloud_pro", summary.tier)
        assertEquals(120, summary.totalDurationSeconds)
        assertEquals(1990, summary.remainingRequests)
        assertTrue(summary.hasRemainingCloudQuota)
        assertEquals("fresh-access", tokenVault.getAccessToken())
        assertEquals("refresh-2", tokenVault.getRefreshToken())

        val firstReq = server.takeRequest()
        assertEquals("/api/v1/usage/summary", firstReq.path)
        assertEquals("Bearer expired-access", firstReq.getHeader("Authorization"))

        val refreshReq = server.takeRequest()
        assertEquals("/api/v1/auth/refresh", refreshReq.path)
        assertNull(refreshReq.getHeader("Authorization"))

        val retriedReq = server.takeRequest()
        assertEquals("/api/v1/usage/summary", retriedReq.path)
        assertEquals("Bearer fresh-access", retriedReq.getHeader("Authorization"))
    }

    @Test
    fun failedRefresh_clearsSessionAndReturnsFailure() = runTest {
        tokenVault.saveAuthTokens(
            AuthTokens(
                accountId = "acct-1",
                accessToken = "expired",
                refreshToken = "revoked-refresh",
                accessTokenExpiresAtEpochMs = 1L
            )
        )
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(401))

        val result = client.getCurrentAccount()
        assertTrue(result.isFailure)
        assertNull(tokenVault.getAccessToken())
        assertNull(tokenVault.getRefreshToken())
    }

    @Test
    fun memorySyncChangesAndDelete_roundTripCorrectly() = runTest {
        tokenVault.saveAuthTokens(
            AuthTokens("acct-1", "tok", "ref", System.currentTimeMillis() + 60_000L)
        )

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "applied": [
                    {
                      "memory_id": "mem-1",
                      "mutation_id": "mut-1",
                      "status": "applied",
                      "record": {
                        "memory_id": "mem-1",
                        "account_id": "acct-1",
                        "robot_id": "robot-1",
                        "category": "LONG_TERM",
                        "content": "Likes espresso",
                        "version": 1,
                        "sync_revision": 42,
                        "created_at": "2026-12-12T10:00:00Z",
                        "updated_at": "2026-12-12T10:00:00Z"
                      }
                    }
                  ],
                  "conflicts": [],
                  "latest_revision": 42,
                  "server_time": "2026-12-12T10:00:00Z"
                }
                """.trimIndent()
            )
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "changes": [
                    {
                      "memory_id": "mem-1",
                      "account_id": "acct-1",
                      "robot_id": "robot-1",
                      "category": "LONG_TERM",
                      "content": "",
                      "version": 2,
                      "sync_revision": 43,
                      "created_at": "2026-12-12T10:00:00Z",
                      "updated_at": "2026-12-12T10:05:00Z",
                      "deleted_at": "2026-12-12T10:05:00Z"
                    }
                  ],
                  "next_revision": 43,
                  "has_more": false,
                  "server_time": "2026-12-12T10:05:00Z"
                }
                """.trimIndent()
            )
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"memory_id":"mem-1","deleted":true,"version":2}"""
            )
        )

        val syncResp = client.syncMemory(
            MemorySyncRequestDto(
                mutations = listOf(
                    MemorySyncMutationDto(
                        mutationId = "mut-1",
                        memoryId = "mem-1",
                        robotId = "robot-1",
                        category = "LONG_TERM",
                        content = "Likes espresso",
                        version = 1L
                    )
                )
            )
        ).getOrThrow()
        assertEquals(42L, syncResp.latestRevision)
        assertEquals("applied", syncResp.applied.single().status)

        val changesResp = client.getMemoryChanges(sinceRevision = 40L).getOrThrow()
        assertEquals(43L, changesResp.nextRevision)
        assertEquals("mem-1", changesResp.changes.single().memoryId)

        val deleteResp = client.deleteMemory("mem-1").getOrThrow()
        assertTrue(deleteResp.deleted)
    }

    @Test
    fun modelCatalogueDownloadPairAndUsage_deserializeCorrectly() = runTest {
        tokenVault.saveAuthTokens(
            AuthTokens("acct-1", "tok", "ref", System.currentTimeMillis() + 60_000L)
        )

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "models": [
                    {
                      "model_id": "qwen2.5-1.5b-q4_k_m",
                      "name": "Qwen 2.5 1.5B Instruct",
                      "version": "1.0.0",
                      "format": "gguf",
                      "ram_tier_gb": 6,
                      "min_ram_gb": 4,
                      "max_context_tokens": 2048,
                      "size_bytes": 1073741824,
                      "sha256": "${"a".repeat(64)}",
                      "signature_alg": "Ed25519",
                      "signature_b64": "c2ln",
                      "public_key_id": "buddy-key-1",
                      "public_key_b64": "cHVia2V5",
                      "canonical_manifest": "{\"model_id\":\"qwen2.5-1.5b-q4_k_m\"}",
                      "license_name": "Apache-2.0",
                      "is_active": true,
                      "download_endpoint": "/api/v1/models/qwen2.5-1.5b-q4_k_m/download-url"
                    }
                  ],
                  "public_key_id": "buddy-key-1",
                  "public_key_b64": "cHVia2V5"
                }
                """.trimIndent()
            )
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "model_id": "qwen2.5-1.5b-q4_k_m",
                  "version": "1.0.0",
                  "download_url": "https://cdn.buddyrobot.ai/models/qwen.gguf?sig=1",
                  "expires_at": "2026-12-12T11:00:00Z",
                  "sha256": "${"a".repeat(64)}",
                  "size_bytes": 1073741824,
                  "signature_alg": "Ed25519",
                  "signature_b64": "c2ln",
                  "public_key_id": "buddy-key-1",
                  "public_key_b64": "cHVia2V5",
                  "canonical_manifest": "{\"model_id\":\"qwen2.5-1.5b-q4_k_m\"}"
                }
                """.trimIndent()
            )
        )
        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """
                {
                  "robot_id": "550e8400-e29b-41d4-a716-446655440000",
                  "account_id": "acct-1",
                  "robot_uid": "buddy-esp32s3-01",
                  "name": "Buddy Mini 1",
                  "firmware_version": "1.0.0",
                  "is_active": true,
                  "paired_at": "2026-12-12T10:00:00Z",
                  "last_seen_at": "2026-12-12T10:00:00Z"
                }
                """.trimIndent()
            )
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "session_id": "sess-cloud-1",
                  "session_token": "cloud-sess-tok",
                  "expires_at": "2026-12-12T10:15:00Z",
                  "ttl_seconds": 300,
                  "provider": "gemini_live",
                  "relay_url": "wss://generativelanguage.googleapis.com/ws/mock",
                  "gemini_configured": true,
                  "quota_remaining_seconds": 7200,
                  "quota_remaining_requests": 1999
                }
                """.trimIndent()
            )
        )
        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """
                {
                  "event_id": "evt-1",
                  "account_id": "acct-1",
                  "robot_id": "550e8400-e29b-41d4-a716-446655440000",
                  "provider": "gemini_live",
                  "session_id": "sess-cloud-1",
                  "duration_seconds": 12,
                  "request_count": 1,
                  "audio_input_bytes": 3200,
                  "audio_output_bytes": 6400,
                  "idempotency_key": "idem-1",
                  "recorded_at": "2026-12-12T10:16:00Z",
                  "idempotent_replay": false
                }
                """.trimIndent()
            )
        )

        val catalogue = client.getModelCatalogue().getOrThrow()
        assertEquals(1, catalogue.models.size)
        assertEquals(2048, catalogue.models.single().maxContextTokens)
        assertEquals("/api/v1/models/qwen2.5-1.5b-q4_k_m/download-url", catalogue.models.single().downloadEndpoint)

        val dl = client.getModelDownloadUrl("qwen2.5-1.5b-q4_k_m").getOrThrow()
        assertEquals("https://cdn.buddyrobot.ai/models/qwen.gguf?sig=1", dl.downloadUrl)

        val paired = client.pairRobot(
            PairRobotRequestDto(
                robotUid = "buddy-esp32s3-01",
                name = "Buddy Mini 1",
                firmwareVersion = "1.0.0",
                pairingProof = "deadbeefcafe1234"
            )
        ).getOrThrow()
        assertEquals("550e8400-e29b-41d4-a716-446655440000", paired.robotId)

        val sessionTok = client.issueCloudAiSessionToken(
            CloudAiSessionTokenRequestDto(robotId = paired.robotId, consentConfirmed = true)
        ).getOrThrow()
        assertEquals("cloud-sess-tok", sessionTok.sessionToken)
        assertEquals(1999, sessionTok.quotaRemainingRequests)
        assertTrue(sessionTok.geminiConfigured)

        val usageOut = client.recordUsageEvent(
            UsageEventRequestDto(
                robotId = paired.robotId,
                sessionId = sessionTok.sessionId,
                durationSeconds = 12,
                requestCount = 1,
                audioInputBytes = 3200,
                audioOutputBytes = 6400,
                idempotencyKey = "idem-1"
            )
        ).getOrThrow()
        assertEquals("evt-1", usageOut.eventId)
    }
}
