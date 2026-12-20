package com.buddy.mobile.feature.memory

import com.buddy.mobile.core.database.AccountDao
import com.buddy.mobile.core.database.AccountEntity
import com.buddy.mobile.core.database.ConflictResolutionOutcome
import com.buddy.mobile.core.database.MemoryCategory
import com.buddy.mobile.core.database.MemoryRecord
import com.buddy.mobile.core.database.MemoryRepository
import com.buddy.mobile.core.database.MemorySyncQueueEntity
import com.buddy.mobile.core.database.MemorySyncStatus
import com.buddy.mobile.core.database.RemoteMemoryChange
import com.buddy.mobile.core.database.RobotDao
import com.buddy.mobile.core.database.RobotEntity
import com.buddy.mobile.core.database.SyncOperation
import com.buddy.mobile.core.database.SyncQueueStatus
import com.buddy.mobile.core.network.AccountOutDto
import com.buddy.mobile.core.network.BuddyCloudApi
import com.buddy.mobile.core.network.CloudAiSessionTokenRequestDto
import com.buddy.mobile.core.network.CloudAiSessionTokenResponseDto
import com.buddy.mobile.core.network.LoginRequestDto
import com.buddy.mobile.core.network.MemoryChangesResponseDto
import com.buddy.mobile.core.network.MemoryDeleteResponseDto
import com.buddy.mobile.core.network.MemoryItemDto
import com.buddy.mobile.core.network.MemorySyncItemResultDto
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MemoryViewModelTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var tokenVault: SecureTokenVault
    private lateinit var repo: FakeMemoryRepository
    private lateinit var robotDao: FakeRobotDao
    private lateinit var accountDao: FakeMemoryAccountDao
    private lateinit var cloudApi: FakeMemoryCloudApi

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        tokenVault = SecureTokenVault(InMemoryEncryptedKeyValueStore())
        tokenVault.saveAuthTokens(AuthTokens("acct-1", "tok", "ref", Long.MAX_VALUE))
        repo = FakeMemoryRepository()
        robotDao = FakeRobotDao()
        accountDao = FakeMemoryAccountDao()
        cloudApi = FakeMemoryCloudApi()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun switchRobotsAndFilter_displaysOnlySelectedRobotMemories() = runTest {
        robotDao.upsertRobot(
            RobotEntity("robot-a", "acct-1", "Buddy Alpha", "1.0.0", lastSeenEpochMs = 20L, aiMode = "LOCAL_QWEN", updatedAtEpochMs = 20L)
        )
        robotDao.upsertRobot(
            RobotEntity("robot-b", "acct-1", "Buddy Beta", "1.0.0", lastSeenEpochMs = 10L, aiMode = "LOCAL_QWEN", updatedAtEpochMs = 10L)
        )
        repo.saveMemory("acct-1", "robot-a", MemoryCategory.LONG_TERM, "Alpha likes tea")
        repo.saveMemory("acct-1", "robot-b", MemoryCategory.USER_PREFERENCE, "Beta speaks slowly")

        val vm = MemoryViewModel(repo, robotDao, accountDao, tokenVault, cloudApi)
        assertEquals("robot-a", vm.uiState.value.selectedRobotId)
        assertEquals(listOf("Alpha likes tea"), vm.uiState.value.filteredMemories.map { it.content })

        vm.selectRobot("robot-b")
        assertEquals(listOf("Beta speaks slowly"), vm.uiState.value.filteredMemories.map { it.content })

        vm.onSearchQueryChanged("slowly")
        assertEquals(1, vm.uiState.value.filteredMemories.size)
        vm.onSearchQueryChanged("coffee")
        assertTrue(vm.uiState.value.filteredMemories.isEmpty())
    }

    @Test
    fun deleteAndSyncNow_deletesMemoryAndCompletesSyncQueue() = runTest {
        robotDao.upsertRobot(
            RobotEntity("robot-a", "acct-1", "Buddy Alpha", "1.0.0", lastSeenEpochMs = 20L, aiMode = "LOCAL_QWEN", updatedAtEpochMs = 20L)
        )
        val saved = repo.saveMemory("acct-1", "robot-a", MemoryCategory.LONG_TERM, "Fact 1").getOrThrow()

        val vm = MemoryViewModel(repo, robotDao, accountDao, tokenVault, cloudApi)
        assertEquals(1, vm.uiState.value.pendingSyncCount)

        vm.syncNow()
        assertEquals(0, vm.uiState.value.pendingSyncCount)

        vm.requestDeleteMemory(saved)
        vm.confirmDeleteMemory()
        assertTrue(vm.uiState.value.filteredMemories.isEmpty())
        assertEquals(1, vm.uiState.value.pendingSyncCount)
    }
}

private class FakeMemoryRepository : MemoryRepository {
    private val records = LinkedHashMap<String, MemoryRecord>()
    private val queue = LinkedHashMap<String, MemorySyncQueueEntity>()
    private val recordsFlow = MutableStateFlow<List<MemoryRecord>>(emptyList())
    private val queueFlow = MutableStateFlow<List<MemorySyncQueueEntity>>(emptyList())
    private var seq = 0

    override fun observeRobotMemories(accountId: String, robotId: String): Flow<List<MemoryRecord>> =
        recordsFlow.map { list -> list.filter { it.accountId == accountId && it.robotId == robotId && !it.isDeleted } }

    override suspend fun getRobotMemories(accountId: String, robotId: String): List<MemoryRecord> =
        records.values.filter { it.accountId == accountId && it.robotId == robotId && !it.isDeleted }

    override fun observeAccountPreferences(accountId: String): Flow<List<MemoryRecord>> =
        recordsFlow.map { list -> list.filter { it.accountId == accountId && it.robotId == null && !it.isDeleted } }

    override fun observePendingSyncCount(accountId: String): Flow<Int> =
        queueFlow.map { list -> list.count { it.accountId == accountId && it.status != SyncQueueStatus.COMPLETED.name } }

    override suspend fun saveMemory(
        accountId: String,
        robotId: String?,
        category: MemoryCategory,
        content: String,
        memoryId: String?,
        sourceSummary: String?
    ): Result<MemoryRecord> {
        val id = memoryId ?: "mem-${++seq}"
        val rec = MemoryRecord(
            memoryId = id,
            accountId = accountId,
            robotId = robotId,
            category = category,
            content = content,
            sourceSummary = sourceSummary,
            version = 1L,
            createdAtEpochMs = 1_000L,
            updatedAtEpochMs = 1_000L,
            deletedAtEpochMs = null,
            isDeleted = false,
            syncStatus = MemorySyncStatus.PENDING
        )
        records[id] = rec
        val evtId = "evt-$id-v1"
        queue[evtId] = MemorySyncQueueEntity(
            eventId = evtId,
            memoryId = id,
            accountId = accountId,
            robotId = robotId,
            operation = SyncOperation.UPSERT.name,
            payloadJson = """{"eventId":"$evtId","memoryId":"$id","accountId":"$accountId","robotId":"$robotId","operation":"UPSERT","category":"${category.name}","content":"$content","version":1,"updatedAtEpochMs":1000}""",
            expectedVersion = 1L,
            createdAtEpochMs = 1_000L,
            nextAttemptAtEpochMs = 1_000L
        )
        recordsFlow.value = records.values.toList()
        queueFlow.value = queue.values.toList()
        return Result.success(rec)
    }

    override suspend fun deleteMemory(accountId: String, robotId: String?, memoryId: String): Result<MemoryRecord> {
        val current = records[memoryId]!!
        val deleted = current.copy(isDeleted = true, content = "", version = current.version + 1)
        records[memoryId] = deleted
        val evtId = "evt-del-$memoryId-v${deleted.version}"
        queue[evtId] = MemorySyncQueueEntity(
            eventId = evtId,
            memoryId = memoryId,
            accountId = accountId,
            robotId = robotId,
            operation = SyncOperation.DELETE.name,
            payloadJson = """{"eventId":"$evtId","memoryId":"$memoryId","accountId":"$accountId","robotId":"$robotId","operation":"DELETE","category":"${current.category.name}","content":"","version":${deleted.version},"updatedAtEpochMs":2000,"deletedAtEpochMs":2000,"isDeleted":true}""",
            expectedVersion = deleted.version,
            createdAtEpochMs = 2_000L,
            nextAttemptAtEpochMs = 2_000L
        )
        recordsFlow.value = records.values.toList()
        queueFlow.value = queue.values.toList()
        return Result.success(deleted)
    }

    override suspend fun deleteAllRobotMemories(accountId: String, robotId: String): Result<Int> {
        val targets = records.values.filter { it.accountId == accountId && it.robotId == robotId && !it.isDeleted }
        targets.forEach { deleteMemory(accountId, robotId, it.memoryId) }
        return Result.success(targets.size)
    }

    override suspend fun deleteAllAccountMemories(accountId: String): Result<Int> = Result.success(0)

    override suspend fun applyRemoteChange(accountId: String, remote: RemoteMemoryChange): Result<ConflictResolutionOutcome> =
        Result.success(ConflictResolutionOutcome.INSERTED_REMOTE)

    override suspend fun getPendingSyncEvents(accountId: String, limit: Int): List<MemorySyncQueueEntity> =
        queue.values.filter { it.accountId == accountId && it.status != SyncQueueStatus.COMPLETED.name }.take(limit)

    override suspend fun markSyncEventCompleted(accountId: String, eventId: String, syncedMemoryVersion: Long?) {
        queue[eventId]?.let { queue[eventId] = it.copy(status = SyncQueueStatus.COMPLETED.name) }
        queueFlow.value = queue.values.toList()
    }

    override suspend fun markSyncEventFailed(accountId: String, eventId: String, error: String, backoffMs: Long) {}
    override suspend fun purgeSyncedTombstones(olderThanEpochMs: Long): Int = 0
}

private class FakeRobotDao : RobotDao {
    private val map = LinkedHashMap<String, RobotEntity>()
    private val flow = MutableStateFlow<List<RobotEntity>>(emptyList())

    override fun observeRobotsForAccount(accountId: String): Flow<List<RobotEntity>> =
        flow.map { list -> list.filter { it.accountId == accountId && it.isPaired }.sortedByDescending { it.lastSeenEpochMs } }

    override suspend fun getRobotScoped(accountId: String, robotId: String): RobotEntity? =
        map[robotId]?.takeIf { it.accountId == accountId }

    override suspend fun countPairedRobots(accountId: String): Int =
        map.values.count { it.accountId == accountId && it.isPaired }

    override suspend fun upsertRobot(robot: RobotEntity) {
        map[robot.robotId] = robot
        flow.value = map.values.toList()
    }

    override suspend fun deleteRobotScoped(accountId: String, robotId: String) {
        map.remove(robotId)
        flow.value = map.values.toList()
    }
}

private class FakeMemoryAccountDao : AccountDao {
    override fun observeActiveAccount(): Flow<AccountEntity?> = MutableStateFlow(null)
    override suspend fun getAccountById(accountId: String): AccountEntity? = null
    override suspend fun upsertAccount(account: AccountEntity) {}
    override suspend fun deactivateAll() {}
    override suspend fun deleteAccount(accountId: String) {}
}

private class FakeMemoryCloudApi : BuddyCloudApi {
    override suspend fun syncMemory(request: MemorySyncRequestDto): Result<MemorySyncResponseDto> {
        val applied = request.mutations.map { mut ->
            MemorySyncItemResultDto(
                memoryId = mut.memoryId,
                mutationId = mut.mutationId,
                status = "applied",
                record = MemoryItemDto(
                    memoryId = mut.memoryId,
                    accountId = "acct-1",
                    robotId = mut.robotId,
                    category = mut.category,
                    content = mut.content,
                    version = mut.version,
                    syncRevision = 10L
                )
            )
        }
        return Result.success(MemorySyncResponseDto(applied = applied, latestRevision = 10L))
    }

    override suspend fun getMemoryChanges(sinceRevision: Long, limit: Int): Result<MemoryChangesResponseDto> =
        Result.success(MemoryChangesResponseDto(changes = emptyList(), nextRevision = sinceRevision))

    override suspend fun register(request: RegisterRequestDto): Result<TokenPairResponseDto> = Result.failure(UnsupportedOperationException())
    override suspend fun login(request: LoginRequestDto): Result<TokenPairResponseDto> = Result.failure(UnsupportedOperationException())
    override suspend fun refresh(refreshToken: String): Result<TokenPairResponseDto> = Result.failure(UnsupportedOperationException())
    override suspend fun logout(refreshToken: String): Result<Unit> = Result.success(Unit)
    override suspend fun getCurrentAccount(): Result<AccountOutDto> = Result.failure(UnsupportedOperationException())
    override suspend fun deleteAccount(): Result<Unit> = Result.success(Unit)
    override suspend fun listMemories(robotId: String?, category: String?): Result<List<MemoryItemDto>> = Result.success(emptyList())
    override suspend fun deleteMemory(memoryId: String): Result<MemoryDeleteResponseDto> = Result.failure(UnsupportedOperationException())
    override suspend fun getModelCatalogue(): Result<ModelCatalogueResponseDto> = Result.failure(UnsupportedOperationException())
    override suspend fun getModelDownloadUrl(modelId: String): Result<ModelDownloadUrlResponseDto> = Result.failure(UnsupportedOperationException())
    override suspend fun getUsageSummary(): Result<UsageSummaryDto> = Result.failure(UnsupportedOperationException())
    override suspend fun recordUsageEvent(request: UsageEventRequestDto): Result<UsageEventOutDto> = Result.failure(UnsupportedOperationException())
    override suspend fun getCurrentSubscription(): Result<SubscriptionDto> = Result.failure(UnsupportedOperationException())
    override suspend fun updateSubscriptionPlan(tier: String): Result<SubscriptionDto> = Result.failure(UnsupportedOperationException())
    override suspend fun issueCloudAiSessionToken(request: CloudAiSessionTokenRequestDto): Result<CloudAiSessionTokenResponseDto> = Result.failure(UnsupportedOperationException())
}
