package com.buddy.mobile.core.network

import com.buddy.mobile.core.security.AuthTokens
import com.buddy.mobile.core.security.TokenVault
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.logging.HttpLoggingInterceptor
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class BuddyCloudException(
    val statusCode: Int,
    val errorBody: String?,
    message: String
) : IOException(message)

data class BuddyCloudConfig(
    val baseUrl: String,
    val allowCleartextForDev: Boolean = false
) {
    init {
        val parsed = baseUrl.toHttpUrl()
        require(allowCleartextForDev || parsed.isHttps) {
            "Buddy Cloud baseUrl must use HTTPS in production builds (got $baseUrl)"
        }
    }

    val normalizedBaseUrl: String = baseUrl.trimEnd('/')
}

interface BuddyCloudApi {
    suspend fun register(request: RegisterRequestDto): Result<TokenPairResponseDto>
    suspend fun login(request: LoginRequestDto): Result<TokenPairResponseDto>
    suspend fun refresh(refreshToken: String): Result<TokenPairResponseDto>
    suspend fun logout(refreshToken: String): Result<Unit>
    suspend fun getCurrentAccount(): Result<AccountOutDto>
    suspend fun deleteAccount(): Result<Unit>

    suspend fun syncMemory(request: MemorySyncRequestDto): Result<MemorySyncResponseDto>
    suspend fun listMemories(robotId: String? = null, category: String? = null): Result<List<MemoryItemDto>>
    suspend fun deleteMemory(memoryId: String): Result<MemoryDeleteResponseDto>
    suspend fun getMemoryChanges(sinceRevision: Long, limit: Int = 100): Result<MemoryChangesResponseDto>

    suspend fun getModelCatalogue(): Result<ModelCatalogueResponseDto>
    suspend fun getModelDownloadUrl(modelId: String): Result<ModelDownloadUrlResponseDto>

    suspend fun getUsageSummary(): Result<UsageSummaryDto>
    suspend fun recordUsageEvent(request: UsageEventRequestDto): Result<UsageEventOutDto>
    suspend fun getCurrentSubscription(): Result<SubscriptionDto>
    suspend fun updateSubscriptionPlan(tier: String): Result<SubscriptionDto>
    suspend fun issueCloudAiSessionToken(request: CloudAiSessionTokenRequestDto): Result<CloudAiSessionTokenResponseDto>

    suspend fun pairRobot(request: PairRobotRequestDto): Result<RobotOutDto> =
        Result.failure(UnsupportedOperationException("pairRobot not implemented"))

    suspend fun listRobots(): Result<List<RobotOutDto>> = Result.success(emptyList())

    suspend fun unpairRobot(robotId: String): Result<Unit> = Result.success(Unit)
}

@Singleton
class OkHttpBuddyCloudClient @Inject constructor(
    private val config: BuddyCloudConfig,
    private val tokenVault: TokenVault,
    private val json: Json = BuddyNetworkJson.instance,
    baseHttpClient: OkHttpClient? = null
) : BuddyCloudApi {

    private val rawClient: OkHttpClient = (baseHttpClient ?: defaultOkHttpBuilder().build())

    private val authedClient: OkHttpClient = rawClient.newBuilder()
        .addInterceptor(BuddyAuthInterceptor(tokenVault))
        .authenticator(
            BuddyTokenAuthenticator(tokenVault) { refreshToken ->
                executeRefreshSynchronously(refreshToken)
            }
        )
        .build()

    override suspend fun register(request: RegisterRequestDto): Result<TokenPairResponseDto> =
        postJson<RegisterRequestDto, TokenPairResponseDto>(
            path = "/api/v1/auth/register",
            body = request,
            useAuthedClient = false
        ).onSuccess { saveTokenPair(it) }

    override suspend fun login(request: LoginRequestDto): Result<TokenPairResponseDto> =
        postJson<LoginRequestDto, TokenPairResponseDto>(
            path = "/api/v1/auth/login",
            body = request,
            useAuthedClient = false
        ).onSuccess { saveTokenPair(it) }

    override suspend fun refresh(refreshToken: String): Result<TokenPairResponseDto> =
        postJson<RefreshTokenRequestDto, TokenPairResponseDto>(
            path = "/api/v1/auth/refresh",
            body = RefreshTokenRequestDto(refreshToken),
            useAuthedClient = false
        ).onSuccess { saveTokenPair(it) }

    override suspend fun logout(refreshToken: String): Result<Unit> =
        postUnit(
            path = "/api/v1/auth/logout",
            body = LogoutRequestDto(refreshToken),
            useAuthedClient = true
        ).also { tokenVault.clearAuthSession() }

    override suspend fun getCurrentAccount(): Result<AccountOutDto> =
        getJson("/api/v1/auth/me")

    override suspend fun deleteAccount(): Result<Unit> =
        deleteUnit("/api/v1/auth/account").onSuccess {
            tokenVault.clearAll()
        }

    override suspend fun syncMemory(request: MemorySyncRequestDto): Result<MemorySyncResponseDto> =
        postJson("/api/v1/memory/sync", request)

    override suspend fun listMemories(
        robotId: String?,
        category: String?
    ): Result<List<MemoryItemDto>> = runCatching {
        val urlBuilder = "${config.normalizedBaseUrl}/api/v1/memory".toHttpUrl().newBuilder()
        if (!robotId.isNullOrBlank()) urlBuilder.addQueryParameter("robot_id", robotId)
        if (!category.isNullOrBlank()) urlBuilder.addQueryParameter("category", category)
        val request = Request.Builder().url(urlBuilder.build()).get().build()
        val bodyStr = execute(authedClient, request)
        val trimmed = bodyStr.trim()
        if (trimmed.startsWith("[")) {
            json.decodeFromString<List<MemoryItemDto>>(trimmed)
        } else {
            json.decodeFromString<MemoryListResponseDto>(trimmed).items
        }
    }

    override suspend fun deleteMemory(memoryId: String): Result<MemoryDeleteResponseDto> = runCatching {
        val request = Request.Builder()
            .url("${config.normalizedBaseUrl}/api/v1/memory/$memoryId")
            .delete()
            .build()
        val bodyStr = execute(authedClient, request)
        if (bodyStr.isBlank()) {
            MemoryDeleteResponseDto(memoryId = memoryId, deleted = true)
        } else {
            json.decodeFromString<MemoryDeleteResponseDto>(bodyStr)
        }
    }

    override suspend fun getMemoryChanges(
        sinceRevision: Long,
        limit: Int
    ): Result<MemoryChangesResponseDto> {
        val url = "${config.normalizedBaseUrl}/api/v1/memory/changes".toHttpUrl().newBuilder()
            .addQueryParameter("since_revision", sinceRevision.toString())
            .addQueryParameter("limit", limit.toString())
            .build()
        return getJsonUrl(url.toString())
    }

    override suspend fun getModelCatalogue(): Result<ModelCatalogueResponseDto> =
        getJson("/api/v1/models/catalogue")

    override suspend fun getModelDownloadUrl(modelId: String): Result<ModelDownloadUrlResponseDto> =
        getJson("/api/v1/models/$modelId/download-url")

    override suspend fun getUsageSummary(): Result<UsageSummaryDto> =
        getJson("/api/v1/usage/summary")

    override suspend fun recordUsageEvent(request: UsageEventRequestDto): Result<UsageEventOutDto> =
        postJson("/api/v1/usage/events", request)

    override suspend fun getCurrentSubscription(): Result<SubscriptionDto> =
        getJson("/api/v1/subscriptions/current")

    override suspend fun updateSubscriptionPlan(tier: String): Result<SubscriptionDto> =
        postJson("/api/v1/subscriptions/plan", UpdateSubscriptionPlanRequestDto(tier))

    override suspend fun issueCloudAiSessionToken(
        request: CloudAiSessionTokenRequestDto
    ): Result<CloudAiSessionTokenResponseDto> =
        postJson("/api/v1/cloud-ai/session-token", request)

    override suspend fun pairRobot(request: PairRobotRequestDto): Result<RobotOutDto> =
        postJson("/api/v1/devices/robots/pair", request)

    override suspend fun listRobots(): Result<List<RobotOutDto>> =
        getJson("/api/v1/devices/robots")

    override suspend fun unpairRobot(robotId: String): Result<Unit> =
        deleteUnit("/api/v1/devices/robots/$robotId")

    private fun saveTokenPair(dto: TokenPairResponseDto) {
        val expiresAtEpochMs = System.currentTimeMillis() + (dto.expiresIn * 1_000L)
        tokenVault.saveAuthTokens(
            AuthTokens(
                accountId = dto.account.accountId,
                accessToken = dto.accessToken,
                refreshToken = dto.refreshToken,
                accessTokenExpiresAtEpochMs = expiresAtEpochMs
            )
        )
    }

    private fun executeRefreshSynchronously(refreshToken: String): AuthTokens? {
        return runCatching {
            val payload = json.encodeToString(RefreshTokenRequestDto(refreshToken))
            val req = Request.Builder()
                .url("${config.normalizedBaseUrl}/api/v1/auth/refresh")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            rawClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                val dto = json.decodeFromString<TokenPairResponseDto>(body)
                AuthTokens(
                    accountId = dto.account.accountId,
                    accessToken = dto.accessToken,
                    refreshToken = dto.refreshToken,
                    accessTokenExpiresAtEpochMs = System.currentTimeMillis() + (dto.expiresIn * 1_000L)
                )
            }
        }.getOrNull()
    }

    private suspend inline fun <reified T> getJson(path: String): Result<T> =
        getJsonUrl("${config.normalizedBaseUrl}$path")

    private suspend inline fun <reified T> getJsonUrl(url: String): Result<T> = runCatching {
        val request = Request.Builder().url(url).get().build()
        val bodyStr = execute(authedClient, request)
        json.decodeFromString<T>(bodyStr)
    }

    private suspend inline fun <reified Req, reified Resp> postJson(
        path: String,
        body: Req,
        useAuthedClient: Boolean = true
    ): Result<Resp> = runCatching {
        val encoded = json.encodeToString(body)
        val request = Request.Builder()
            .url("${config.normalizedBaseUrl}$path")
            .post(encoded.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val client = if (useAuthedClient) authedClient else rawClient
        val responseBody = execute(client, request)
        json.decodeFromString<Resp>(responseBody)
    }

    private suspend inline fun <reified Req> postUnit(
        path: String,
        body: Req,
        useAuthedClient: Boolean = true
    ): Result<Unit> = runCatching {
        val encoded = json.encodeToString(body)
        val request = Request.Builder()
            .url("${config.normalizedBaseUrl}$path")
            .post(encoded.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val client = if (useAuthedClient) authedClient else rawClient
        execute(client, request)
        Unit
    }

    private suspend fun deleteUnit(path: String): Result<Unit> = runCatching {
        val request = Request.Builder()
            .url("${config.normalizedBaseUrl}$path")
            .delete()
            .build()
        execute(authedClient, request)
        Unit
    }

    private suspend fun execute(client: OkHttpClient, request: Request): String =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { resp ->
                        val bodyString = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) {
                            if (cont.isActive) {
                                cont.resumeWithException(
                                    BuddyCloudException(
                                        statusCode = resp.code,
                                        errorBody = bodyString.ifBlank { null },
                                        message = "Buddy Cloud HTTP ${resp.code} for ${request.url.encodedPath}"
                                    )
                                )
                            }
                            return
                        }
                        if (cont.isActive) {
                            cont.resume(bodyString)
                        }
                    }
                }
            })
        }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultOkHttpBuilder(): OkHttpClient.Builder {
            val logging = HttpLoggingInterceptor().apply {
                level = HttpLoggingInterceptor.Level.BASIC
                redactHeader("Authorization")
            }
            return OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .addInterceptor(logging)
        }
    }
}
