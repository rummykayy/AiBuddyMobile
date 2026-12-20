package com.buddy.mobile.feature.onboarding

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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OnboardingViewModelTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var tokenVault: SecureTokenVault
    private lateinit var accountDao: FakeAccountDao
    private lateinit var cloudApi: FakeOnboardingCloudApi

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        tokenVault = SecureTokenVault(InMemoryEncryptedKeyValueStore())
        accountDao = FakeAccountDao()
        cloudApi = FakeOnboardingCloudApi(tokenVault)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun registrationValidation_rejectsShortPassword() = runTest {
        val vm = OnboardingViewModel(cloudApi, tokenVault, accountDao)
        vm.setAuthMode(AuthMode.CREATE_ACCOUNT)
        vm.onEmailChanged("user@buddy.ai")
        vm.onPasswordChanged("short")
        vm.submitAuth()

        assertFalse(vm.uiState.value.isAuthenticated)
        assertNotNull(vm.uiState.value.errorMessage)
    }

    @Test
    fun loginAndConsent_persistsAccountAndConsentFlags() = runTest {
        val vm = OnboardingViewModel(cloudApi, tokenVault, accountDao)
        vm.onEmailChanged("karthik@buddy.ai")
        vm.onPasswordChanged("supersecret123")
        vm.onCloudAiConsentChanged(true)
        vm.onMemorySyncConsentChanged(true)
        vm.submitAuth()

        assertTrue(vm.uiState.value.isAuthenticated)
        assertEquals("acct-cloud-1", vm.uiState.value.activeAccountId)
        assertEquals("karthik@buddy.ai", vm.uiState.value.activeAccountEmail)

        vm.completeOnboarding()
        assertTrue(vm.uiState.value.onboardingCompleted)
        val stored = accountDao.getAccountById("acct-cloud-1")!!
        assertTrue(stored.cloudAiConsentGranted)
        assertTrue(stored.memorySyncConsentGranted)
    }

    @Test
    fun continueLocalOnly_disablesCloudConsentAndCompletesOnboarding() = runTest {
        val vm = OnboardingViewModel(cloudApi, tokenVault, accountDao)
        vm.onCloudAiConsentChanged(true)
        vm.continueLocalOnly()

        assertTrue(vm.uiState.value.isOfflineLocalOnlyMode)
        assertTrue(vm.uiState.value.onboardingCompleted)
        assertFalse(vm.uiState.value.cloudAiConsentGranted)
        assertFalse(vm.uiState.value.memorySyncConsentGranted)
    }
}

private class FakeAccountDao : AccountDao {
    private val map = LinkedHashMap<String, AccountEntity>()
    private val flow = MutableStateFlow<List<AccountEntity>>(emptyList())

    override fun observeActiveAccount(): Flow<AccountEntity?> =
        flow.map { list -> list.firstOrNull { it.isActive } }

    override suspend fun getAccountById(accountId: String): AccountEntity? = map[accountId]

    override suspend fun upsertAccount(account: AccountEntity) {
        map[account.accountId] = account
        flow.value = map.values.toList()
    }

    override suspend fun deactivateAll() {
        map.keys.forEach { key ->
            map[key]?.let { map[key] = it.copy(isActive = false) }
        }
        flow.value = map.values.toList()
    }

    override suspend fun deleteAccount(accountId: String) {
        map.remove(accountId)
        flow.value = map.values.toList()
    }
}

private class FakeOnboardingCloudApi(
    private val tokenVault: SecureTokenVault
) : BuddyCloudApi {
    override suspend fun login(request: LoginRequestDto): Result<TokenPairResponseDto> {
        val dto = TokenPairResponseDto(
            accessToken = "acc-tok",
            refreshToken = "ref-tok",
            expiresIn = 900,
            account = AccountOutDto(
                accountId = "acct-cloud-1",
                email = request.email,
                displayName = "Karthik"
            )
        )
        tokenVault.saveAuthTokens(
            AuthTokens("acct-cloud-1", dto.accessToken, dto.refreshToken, Long.MAX_VALUE)
        )
        return Result.success(dto)
    }

    override suspend fun register(request: RegisterRequestDto): Result<TokenPairResponseDto> =
        login(LoginRequestDto(request.email, request.password, request.deviceId))

    override suspend fun refresh(refreshToken: String): Result<TokenPairResponseDto> =
        Result.failure(UnsupportedOperationException())

    override suspend fun logout(refreshToken: String): Result<Unit> {
        tokenVault.clearAuthSession()
        return Result.success(Unit)
    }

    override suspend fun getCurrentAccount(): Result<AccountOutDto> =
        Result.failure(UnsupportedOperationException())

    override suspend fun deleteAccount(): Result<Unit> = Result.success(Unit)
    override suspend fun syncMemory(request: MemorySyncRequestDto): Result<MemorySyncResponseDto> =
        Result.failure(UnsupportedOperationException())

    override suspend fun listMemories(robotId: String?, category: String?): Result<List<MemoryItemDto>> =
        Result.success(emptyList())

    override suspend fun deleteMemory(memoryId: String): Result<MemoryDeleteResponseDto> =
        Result.failure(UnsupportedOperationException())

    override suspend fun getMemoryChanges(sinceRevision: Long, limit: Int): Result<MemoryChangesResponseDto> =
        Result.failure(UnsupportedOperationException())

    override suspend fun getModelCatalogue(): Result<ModelCatalogueResponseDto> =
        Result.failure(UnsupportedOperationException())

    override suspend fun getModelDownloadUrl(modelId: String): Result<ModelDownloadUrlResponseDto> =
        Result.failure(UnsupportedOperationException())

    override suspend fun getUsageSummary(): Result<UsageSummaryDto> =
        Result.failure(UnsupportedOperationException())

    override suspend fun recordUsageEvent(request: UsageEventRequestDto): Result<UsageEventOutDto> =
        Result.failure(UnsupportedOperationException())

    override suspend fun getCurrentSubscription(): Result<SubscriptionDto> =
        Result.failure(UnsupportedOperationException())

    override suspend fun updateSubscriptionPlan(tier: String): Result<SubscriptionDto> =
        Result.failure(UnsupportedOperationException())

    override suspend fun issueCloudAiSessionToken(request: CloudAiSessionTokenRequestDto): Result<CloudAiSessionTokenResponseDto> =
        Result.failure(UnsupportedOperationException())
}
