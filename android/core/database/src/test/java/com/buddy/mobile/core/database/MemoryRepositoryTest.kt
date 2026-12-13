package com.buddy.mobile.core.database

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MemoryRepositoryTest {

    private var currentTimeMs = 1_000_000L
    private lateinit var memoryDao: FakeMemoryDao
    private lateinit var syncQueueDao: FakeMemorySyncQueueDao
    private lateinit var repository: LocalFirstMemoryRepository

    @Before
    fun setUp() {
        currentTimeMs = 1_000_000L
        memoryDao = FakeMemoryDao()
        syncQueueDao = FakeMemorySyncQueueDao()
        repository = LocalFirstMemoryRepository(
            memoryDao = memoryDao,
            syncQueueDao = syncQueueDao,
            clock = { currentTimeMs }
        )
    }

    @Test
    fun isolation_enforcesStrictAccountAndRobotBoundaries() = runTest {
        val acct1RobotA = repository.saveMemory(
            accountId = "acct-1",
            robotId = "robot-a",
            category = MemoryCategory.LONG_TERM,
            content = "Alice likes jazz"
        ).getOrThrow()

        repository.saveMemory(
            accountId = "acct-1",
            robotId = "robot-b",
            category = MemoryCategory.LONG_TERM,
            content = "Bob likes rock"
        ).getOrThrow()

        repository.saveMemory(
            accountId = "acct-2",
            robotId = "robot-a",
            category = MemoryCategory.LONG_TERM,
            content = "Other tenant secret"
        ).getOrThrow()

        val list1A = repository.getRobotMemories("acct-1", "robot-a")
        val list1B = repository.getRobotMemories("acct-1", "robot-b")
        val list2A = repository.getRobotMemories("acct-2", "robot-a")

        assertEquals(listOf("Alice likes jazz"), list1A.map { it.content })
        assertEquals(listOf("Bob likes rock"), list1B.map { it.content })
        assertEquals(listOf("Other tenant secret"), list2A.map { it.content })

        // Cross-robot write/delete rejected
        val crossRobotDelete = repository.deleteMemory("acct-1", "robot-b", acct1RobotA.memoryId)
        assertTrue(crossRobotDelete.isFailure)
        assertTrue(crossRobotDelete.exceptionOrNull() is SecurityException)

        // Cross-account write/delete rejected
        val crossAccountUpdate = repository.saveMemory(
            accountId = "acct-2",
            robotId = "robot-a",
            category = MemoryCategory.LONG_TERM,
            content = "Tampered",
            memoryId = acct1RobotA.memoryId
        )
        assertTrue(crossAccountUpdate.isFailure)
        assertTrue(crossAccountUpdate.exceptionOrNull() is SecurityException)
    }

    @Test
    fun conflictResolution_resolvesByVersionThenTimestampThenTombstone() = runTest {
        val saved = repository.saveMemory(
            accountId = "acct-1",
            robotId = "robot-a",
            category = MemoryCategory.LONG_TERM,
            content = "v1 local",
            memoryId = "mem-1"
        ).getOrThrow()
        assertEquals(1L, saved.version)

        // Update locally to v2 at t=2_000_000
        currentTimeMs = 2_000_000L
        repository.saveMemory(
            accountId = "acct-1",
            robotId = "robot-a",
            category = MemoryCategory.LONG_TERM,
            content = "v2 local",
            memoryId = "mem-1"
        ).getOrThrow()

        // Stale remote v1 loses
        val staleResult = repository.applyRemoteChange(
            accountId = "acct-1",
            remote = RemoteMemoryChange(
                memoryId = "mem-1",
                accountId = "acct-1",
                robotId = "robot-a",
                category = MemoryCategory.LONG_TERM,
                content = "v1 remote stale",
                version = 1L,
                createdAtEpochMs = 1_000_000L,
                updatedAtEpochMs = 9_999_999L
            )
        ).getOrThrow()
        assertEquals(ConflictResolutionOutcome.KEPT_LOCAL_WINS, staleResult)
        assertEquals("v2 local", repository.getRobotMemories("acct-1", "robot-a").single().content)

        // Same version v2 with newer timestamp wins
        val newerTieResult = repository.applyRemoteChange(
            accountId = "acct-1",
            remote = RemoteMemoryChange(
                memoryId = "mem-1",
                accountId = "acct-1",
                robotId = "robot-a",
                category = MemoryCategory.LONG_TERM,
                content = "v2 remote newer",
                version = 2L,
                createdAtEpochMs = 1_000_000L,
                updatedAtEpochMs = 2_500_000L
            )
        ).getOrThrow()
        assertEquals(ConflictResolutionOutcome.APPLIED_REMOTE_WINS, newerTieResult)
        assertEquals("v2 remote newer", repository.getRobotMemories("acct-1", "robot-a").single().content)

        // Higher version v3 wins even with tombstone
        val deleteWins = repository.applyRemoteChange(
            accountId = "acct-1",
            remote = RemoteMemoryChange(
                memoryId = "mem-1",
                accountId = "acct-1",
                robotId = "robot-a",
                category = MemoryCategory.LONG_TERM,
                content = "",
                version = 3L,
                createdAtEpochMs = 1_000_000L,
                updatedAtEpochMs = 3_000_000L,
                deletedAtEpochMs = 3_000_000L,
                isDeleted = true
            )
        ).getOrThrow()
        assertEquals(ConflictResolutionOutcome.APPLIED_REMOTE_WINS, deleteWins)
        assertTrue(repository.getRobotMemories("acct-1", "robot-a").isEmpty())
    }

    @Test
    fun syncQueue_isIdempotentAndTracksRetriesAndCompletion() = runTest {
        val saved = repository.saveMemory(
            accountId = "acct-1",
            robotId = "robot-a",
            category = MemoryCategory.SHORT_TERM,
            content = "Reminder at 5pm",
            memoryId = "mem-sync-1"
        ).getOrThrow()

        // Duplicate enqueue at same version is ignored
        val duplicateInserted = syncQueueDao.enqueue(
            MemorySyncQueueEntity(
                eventId = "different-id-should-be-ignored-by-unique-key",
                memoryId = saved.memoryId,
                accountId = "acct-1",
                robotId = "robot-a",
                operation = SyncOperation.UPSERT.name,
                payloadJson = "{}",
                expectedVersion = saved.version,
                createdAtEpochMs = currentTimeMs,
                nextAttemptAtEpochMs = currentTimeMs
            )
        )
        assertEquals(-1L, duplicateInserted)

        val pending = repository.getPendingSyncEvents("acct-1")
        assertEquals(1, pending.size)
        val event = pending.single()

        // Mark failed -> backoff hides event until nextAttemptAtEpochMs
        repository.markSyncEventFailed("acct-1", event.eventId, "timeout", backoffMs = 10_000L)
        assertTrue(repository.getPendingSyncEvents("acct-1").isEmpty())

        currentTimeMs += 10_000L
        val retryPending = repository.getPendingSyncEvents("acct-1")
        assertEquals(1, retryPending.size)
        assertEquals(1, retryPending.single().retryCount)

        repository.markSyncEventCompleted("acct-1", event.eventId, syncedMemoryVersion = 1L)
        assertEquals(0, repository.observePendingSyncCount("acct-1").first())
        val syncedRecord = repository.getRobotMemories("acct-1", "robot-a").single()
        assertEquals(MemorySyncStatus.SYNCED, syncedRecord.syncStatus)
    }

    @Test
    fun deletionPropagation_supersedesPendingUpsertAndPurgesOldTombstones() = runTest {
        val m1 = repository.saveMemory(
            accountId = "acct-1",
            robotId = "robot-a",
            category = MemoryCategory.LONG_TERM,
            content = "Delete me",
            memoryId = "mem-del-1"
        ).getOrThrow()

        currentTimeMs = 2_000_000L
        val deleted = repository.deleteMemory("acct-1", "robot-a", m1.memoryId).getOrThrow()
        assertTrue(deleted.isDeleted)
        assertEquals("", deleted.content)
        assertEquals(2L, deleted.version)

        // Pending UPSERT was superseded; only DELETE remains in sync queue
        val events = repository.getPendingSyncEvents("acct-1")
        assertEquals(1, events.size)
        assertEquals(SyncOperation.DELETE.name, events.single().operation)
        assertEquals(2L, events.single().expectedVersion)

        repository.markSyncEventCompleted("acct-1", events.single().eventId)

        // Tombstone exists until purge threshold passes
        assertEquals(0, repository.purgeSyncedTombstones(olderThanEpochMs = 1_500_000L))
        assertEquals(1, repository.purgeSyncedTombstones(olderThanEpochMs = 2_500_000L))
        assertFalse(memoryDao.containsRaw("mem-del-1"))
    }
}

private class FakeMemoryDao : MemoryDao {
    private val rows = LinkedHashMap<String, MemoryEntity>()
    private val state = MutableStateFlow<List<MemoryEntity>>(emptyList())

    fun containsRaw(memoryId: String): Boolean = rows.containsKey(memoryId)

    private fun emit() {
        state.value = rows.values.toList()
    }

    override fun observeMemoriesForRobot(accountId: String, robotId: String): Flow<List<MemoryEntity>> =
        state.map { list ->
            list.filter { it.accountId == accountId && it.robotId == robotId && !it.isDeleted }
                .sortedByDescending { it.updatedAtEpochMs }
        }

    override suspend fun getMemoriesForRobot(accountId: String, robotId: String): List<MemoryEntity> =
        rows.values.filter { it.accountId == accountId && it.robotId == robotId && !it.isDeleted }
            .sortedByDescending { it.updatedAtEpochMs }

    override fun observeAccountPreferences(accountId: String): Flow<List<MemoryEntity>> =
        state.map { list ->
            list.filter { it.accountId == accountId && it.robotId == null && !it.isDeleted }
                .sortedByDescending { it.updatedAtEpochMs }
        }

    override suspend fun getAllActiveForAccount(accountId: String): List<MemoryEntity> =
        rows.values.filter { it.accountId == accountId && !it.isDeleted }

    override suspend fun getActiveForRobot(accountId: String, robotId: String): List<MemoryEntity> =
        rows.values.filter { it.accountId == accountId && it.robotId == robotId && !it.isDeleted }

    override suspend fun getMemoryByIdScoped(
        accountId: String,
        robotId: String?,
        memoryId: String
    ): MemoryEntity? = rows[memoryId]?.takeIf { it.accountId == accountId && it.robotId == robotId }

    override suspend fun getMemoryByIdRaw(memoryId: String): MemoryEntity? = rows[memoryId]

    override suspend fun upsertMemory(memory: MemoryEntity) {
        rows[memory.memoryId] = memory
        emit()
    }

    override suspend fun updateSyncStatus(
        accountId: String,
        memoryId: String,
        version: Long,
        syncStatus: String
    ) {
        val current = rows[memoryId] ?: return
        if (current.accountId == accountId && current.version <= version) {
            rows[memoryId] = current.copy(syncStatus = syncStatus)
            emit()
        }
    }

    override suspend fun purgeSyncedTombstones(olderThanEpochMs: Long): Int {
        val toRemove = rows.values.filter {
            it.isDeleted &&
                it.syncStatus == MemorySyncStatus.SYNCED.name &&
                it.deletedAtEpochMs != null &&
                it.deletedAtEpochMs!! < olderThanEpochMs
        }.map { it.memoryId }
        toRemove.forEach { rows.remove(it) }
        if (toRemove.isNotEmpty()) emit()
        return toRemove.size
    }
}

private class FakeMemorySyncQueueDao : MemorySyncQueueDao {
    private val items = LinkedHashMap<String, MemorySyncQueueEntity>()
    private val state = MutableStateFlow<List<MemorySyncQueueEntity>>(emptyList())

    private fun emit() {
        state.value = items.values.toList()
    }

    override suspend fun enqueue(event: MemorySyncQueueEntity): Long {
        if (items.containsKey(event.eventId)) return -1L
        val duplicateKey = items.values.any {
            it.memoryId == event.memoryId &&
                it.operation == event.operation &&
                it.expectedVersion == event.expectedVersion
        }
        if (duplicateKey) return -1L
        items[event.eventId] = event
        emit()
        return items.size.toLong()
    }

    override suspend fun findByIdempotency(
        memoryId: String,
        operation: String,
        expectedVersion: Long
    ): MemorySyncQueueEntity? = items.values.firstOrNull {
        it.memoryId == memoryId && it.operation == operation && it.expectedVersion == expectedVersion
    }

    override suspend fun findByEventId(accountId: String, eventId: String): MemorySyncQueueEntity? =
        items[eventId]?.takeIf { it.accountId == accountId }

    override suspend fun getPendingEvents(
        accountId: String,
        nowEpochMs: Long,
        limit: Int
    ): List<MemorySyncQueueEntity> = items.values
        .filter {
            it.accountId == accountId &&
                (it.status == SyncQueueStatus.PENDING.name || it.status == SyncQueueStatus.FAILED.name) &&
                it.retryCount < it.maxRetries &&
                it.nextAttemptAtEpochMs <= nowEpochMs
        }
        .sortedBy { it.createdAtEpochMs }
        .take(limit)

    override fun observePendingCount(accountId: String): Flow<Int> =
        state.map { list ->
            list.count { it.accountId == accountId && it.status != SyncQueueStatus.COMPLETED.name }
        }

    override suspend fun updateQueueItem(event: MemorySyncQueueEntity) {
        items[event.eventId] = event
        emit()
    }

    override suspend fun supersedePendingUpsertsForMemory(accountId: String, memoryId: String) {
        val toRemove = items.values.filter {
            it.accountId == accountId &&
                it.memoryId == memoryId &&
                it.operation == SyncOperation.UPSERT.name &&
                it.status == SyncQueueStatus.PENDING.name
        }.map { it.eventId }
        toRemove.forEach { items.remove(it) }
        if (toRemove.isNotEmpty()) emit()
    }

    override suspend fun purgeCompleted(accountId: String): Int {
        val toRemove = items.values.filter {
            it.accountId == accountId && it.status == SyncQueueStatus.COMPLETED.name
        }.map { it.eventId }
        toRemove.forEach { items.remove(it) }
        if (toRemove.isNotEmpty()) emit()
        return toRemove.size
    }
}
