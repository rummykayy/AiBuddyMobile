package com.buddy.mobile.feature.subscription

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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SubscriptionViewModelTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var tokenVault: SecureTokenVault
    private lateinit var cloudApi: FakeSubscriptionCloudApi

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        tokenVault = SecureTokenVault(InMemoryEncryptedKeyValueStore())
        cloudApi = FakeSubscriptionCloudApi()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun signedOutState_showsLocalFreeOfflineMode() = runTest {
        val vm = SubscriptionViewModel(cloudApi, tokenVault)
        assertTrue(vm.uiState.value.isOfflineOrSignedOut)
        assertEquals(BuddyPlanTier.LOCAL_FREE, vm.uiState.value.currentTier)
    }

    @Test
    fun refreshAndSwitchPlan_updatesQuotaMetersAndTier() = runTest {
        tokenVault.saveAuthTokens(AuthTokens("acct-1", "tok", "ref", Long.MAX_VALUE))
        val vm = SubscriptionViewModel(cloudApi, tokenVault)

        assertFalse(vm.uiState.value.isOfflineOrSignedOut)
        assertEquals(BuddyPlanTier.MEMORY_PLUS, vm.uiState.value.currentTier)
        assertEquals(150, vm.uiState.value.geminiSecondsUsed)
        assertEquals(300, vm.uiState.value.geminiSecondsLimit)
        assertEquals(0.5f, vm.uiState.value.secondsProgress, 0.01f)

        vm.selectPlan(BuddyPlanTier.CLOUD_PRO)
        assertEquals(BuddyPlanTier.CLOUD_PRO, vm.uiState.value.currentTier)
        assertEquals(7200, vm.uiState.value.geminiSecondsLimit)
        assertEquals(2000, vm.uiState.value.geminiRequestsLimit)
    }
}

private class FakeSubscriptionCloudApi : BuddyCloudApi {
    private var currentTier = "memory_plus"
    private var secondsLimit = 300
    private var requestsLimit = 60

    override suspend fun getUsageSummary(): Result<UsageSummaryDto> = Result.success(
        UsageSummaryDto(
            accountId = "acct-1",
            tier = currentTier,
            periodStart = "2026-12-01T00:00:00Z",
            periodEnd = "2027-01-01T00:00:00Z",
            totalDurationSeconds = 150,
            totalRequests = 30,
            totalAudioInputBytes = 4096L,
            totalAudioOutputBytes = 8192L,
            quotaLimitSeconds = secondsLimit,
            quotaLimitRequests = requestsLimit,
            remainingSeconds = (secondsLimit - 150).coerceAtLeast(0),
            remainingRequests = (requestsLimit - 30).coerceAtLeast(0)
        )
    )

    override suspend fun getCurrentSubscription(): Result<SubscriptionDto> = Result.success(
        SubscriptionDto(
            accountId = "acct-1",
            tier = currentTier,
            status = "active",
            monthlyGeminiSecondsLimit = secondsLimit,
            monthlyGeminiRequestsLimit = requestsLimit,
            currentPeriodStart = "2026-12-01T00:00:00Z",
            currentPeriodEnd = "2027-01-01T00:00:00Z"
        )
    )

    override suspend fun updateSubscriptionPlan(tier: String): Result<SubscriptionDto> {
        currentTier = tier
        val enumTier = BuddyPlanTier.fromWireName(tier)
        secondsLimit = enumTier.secondsLimit
        requestsLimit = enumTier.requestsLimit
        return getCurrentSubscription()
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
    override suspend fun recordUsageEvent(request: UsageEventRequestDto): Result<UsageEventOutDto> = Result.failure(UnsupportedOperationException())
    override suspend fun issueCloudAiSessionToken(request: CloudAiSessionTokenRequestDto): Result<CloudAiSessionTokenResponseDto> = Result.failure(UnsupportedOperationException())
}
