package com.buddy.mobile.core.database

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Domain projection of [MemoryEntity] exposed to feature and runtime layers.
 */
data class MemoryRecord(
    val memoryId: String,
    val accountId: String,
    val robotId: String?,
    val category: MemoryCategory,
    val content: String,
    val sourceSummary: String?,
    val version: Long,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val deletedAtEpochMs: Long?,
    val isDeleted: Boolean,
    val syncStatus: MemorySyncStatus
)

/**
 * Remote memory snapshot received from Buddy Cloud `/api/v1/memory/changes` or sync responses.
 */
data class RemoteMemoryChange(
    val memoryId: String,
    val accountId: String,
    val robotId: String?,
    val category: MemoryCategory,
    val content: String,
    val sourceSummary: String? = null,
    val version: Long,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val deletedAtEpochMs: Long? = null,
    val isDeleted: Boolean = false
)

enum class ConflictResolutionOutcome {
    INSERTED_REMOTE,
    APPLIED_REMOTE_WINS,
    KEPT_LOCAL_WINS
}

@Serializable
data class MemorySyncQueuePayload(
    val eventId: String,
    val memoryId: String,
    val accountId: String,
    val robotId: String?,
    val operation: String,
    val category: String,
    val content: String,
    val sourceSummary: String? = null,
    val version: Long,
    val updatedAtEpochMs: Long,
    val deletedAtEpochMs: Long? = null,
    val isDeleted: Boolean = false
)

fun interface DatabaseClock {
    fun nowEpochMs(): Long
}

interface MemoryRepository {
    fun observeRobotMemories(accountId: String, robotId: String): Flow<List<MemoryRecord>>
    suspend fun getRobotMemories(accountId: String, robotId: String): List<MemoryRecord>
    fun observeAccountPreferences(accountId: String): Flow<List<MemoryRecord>>
    fun observePendingSyncCount(accountId: String): Flow<Int>

    suspend fun saveMemory(
        accountId: String,
        robotId: String?,
        category: MemoryCategory,
        content: String,
        memoryId: String? = null,
        sourceSummary: String? = null
    ): Result<MemoryRecord>

    suspend fun deleteMemory(
        accountId: String,
        robotId: String?,
        memoryId: String
    ): Result<MemoryRecord>

    suspend fun deleteAllRobotMemories(accountId: String, robotId: String): Result<Int>
    suspend fun deleteAllAccountMemories(accountId: String): Result<Int>

    suspend fun applyRemoteChange(
        accountId: String,
        remote: RemoteMemoryChange
    ): Result<ConflictResolutionOutcome>

    suspend fun getPendingSyncEvents(
        accountId: String,
        limit: Int = 50
    ): List<MemorySyncQueueEntity>

    suspend fun markSyncEventCompleted(
        accountId: String,
        eventId: String,
        syncedMemoryVersion: Long? = null
    )

    suspend fun markSyncEventFailed(
        accountId: String,
        eventId: String,
        error: String,
        backoffMs: Long = 30_000L
    )

    suspend fun purgeSyncedTombstones(olderThanEpochMs: Long): Int
}

/**
 * Local-first Room-backed repository enforcing strict (account_id, robot_id) isolation,
 * deterministic version/timestamp conflict resolution, idempotent sync queueing,
 * and deletion propagation.
 */
@Singleton
class LocalFirstMemoryRepository @Inject constructor(
    private val memoryDao: MemoryDao,
    private val syncQueueDao: MemorySyncQueueDao,
    private val clock: DatabaseClock = DatabaseClock { System.currentTimeMillis() }
) : MemoryRepository {

    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    override fun observeRobotMemories(accountId: String, robotId: String): Flow<List<MemoryRecord>> {
        requireValidAccountAndRobot(accountId, robotId)
        return memoryDao.observeMemoriesForRobot(accountId, robotId).map { list ->
            list.map { it.toRecord() }
        }
    }

    override suspend fun getRobotMemories(accountId: String, robotId: String): List<MemoryRecord> {
        requireValidAccountAndRobot(accountId, robotId)
        return memoryDao.getMemoriesForRobot(accountId, robotId).map { it.toRecord() }
    }

    override fun observeAccountPreferences(accountId: String): Flow<List<MemoryRecord>> {
        require(accountId.isNotBlank()) { "accountId must not be blank" }
        return memoryDao.observeAccountPreferences(accountId).map { list ->
            list.map { it.toRecord() }
        }
    }

    override fun observePendingSyncCount(accountId: String): Flow<Int> {
        require(accountId.isNotBlank()) { "accountId must not be blank" }
        return syncQueueDao.observePendingCount(accountId)
    }

    override suspend fun saveMemory(
        accountId: String,
        robotId: String?,
        category: MemoryCategory,
        content: String,
        memoryId: String?,
        sourceSummary: String?
    ): Result<MemoryRecord> = runCatching {
        require(accountId.isNotBlank()) { "accountId must not be blank" }
        if (robotId != null) {
            require(robotId.isNotBlank()) { "robotId must not be blank when provided" }
        } else {
            require(category == MemoryCategory.USER_PREFERENCE) {
                "robotId is required for non-preference category $category"
            }
        }
        require(content.isNotBlank()) { "memory content must not be blank" }

        val now = clock.nowEpochMs()
        val resolvedId = memoryId?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()

        val existingRaw = memoryDao.getMemoryByIdRaw(resolvedId)
        if (existingRaw != null) {
            enforceOwnership(existingRaw, accountId, robotId)
        }

        val nextVersion = (existingRaw?.version ?: 0L) + 1L
        val entity = MemoryEntity(
            memoryId = resolvedId,
            accountId = accountId,
            robotId = robotId,
            category = category.name,
            content = content,
            sourceSummary = sourceSummary,
            version = nextVersion,
            createdAtEpochMs = existingRaw?.createdAtEpochMs ?: now,
            updatedAtEpochMs = now,
            deletedAtEpochMs = null,
            isDeleted = false,
            syncStatus = MemorySyncStatus.PENDING.name
        )
        memoryDao.upsertMemory(entity)
        enqueueIdempotentSyncEvent(entity, SyncOperation.UPSERT, now)
        entity.toRecord()
    }

    override suspend fun deleteMemory(
        accountId: String,
        robotId: String?,
        memoryId: String
    ): Result<MemoryRecord> = runCatching {
        require(accountId.isNotBlank()) { "accountId must not be blank" }
        require(memoryId.isNotBlank()) { "memoryId must not be blank" }

        val existing = memoryDao.getMemoryByIdRaw(memoryId)
            ?: throw NoSuchElementException("Memory $memoryId not found")
        enforceOwnership(existing, accountId, robotId)

        if (existing.isDeleted) {
            enqueueIdempotentSyncEvent(existing, SyncOperation.DELETE, clock.nowEpochMs())
            return@runCatching existing.toRecord()
        }

        val now = clock.nowEpochMs()
        val tombstone = existing.copy(
            content = "",
            sourceSummary = null,
            version = existing.version + 1L,
            updatedAtEpochMs = now,
            deletedAtEpochMs = now,
            isDeleted = true,
            syncStatus = MemorySyncStatus.PENDING.name
        )
        memoryDao.upsertMemory(tombstone)
        syncQueueDao.supersedePendingUpsertsForMemory(accountId, memoryId)
        enqueueIdempotentSyncEvent(tombstone, SyncOperation.DELETE, now)
        tombstone.toRecord()
    }

    override suspend fun deleteAllRobotMemories(accountId: String, robotId: String): Result<Int> =
        runCatching {
            requireValidAccountAndRobot(accountId, robotId)
            val active = memoryDao.getActiveForRobot(accountId, robotId)
            var count = 0
            for (entity in active) {
                deleteMemory(accountId, robotId, entity.memoryId).getOrThrow()
                count++
            }
            count
        }

    override suspend fun deleteAllAccountMemories(accountId: String): Result<Int> = runCatching {
        require(accountId.isNotBlank()) { "accountId must not be blank" }
        val active = memoryDao.getAllActiveForAccount(accountId)
        var count = 0
        for (entity in active) {
            deleteMemory(accountId, entity.robotId, entity.memoryId).getOrThrow()
            count++
        }
        count
    }

    override suspend fun applyRemoteChange(
        accountId: String,
        remote: RemoteMemoryChange
    ): Result<ConflictResolutionOutcome> = runCatching {
        require(accountId.isNotBlank()) { "accountId must not be blank" }
        if (remote.accountId != accountId) {
            throw SecurityException(
                "Cross-account memory change rejected: expected $accountId, got ${remote.accountId}"
            )
        }

        val local = memoryDao.getMemoryByIdRaw(remote.memoryId)
        if (local == null) {
            val inserted = remote.toEntity(MemorySyncStatus.SYNCED)
            memoryDao.upsertMemory(inserted)
            return@runCatching ConflictResolutionOutcome.INSERTED_REMOTE
        }

        enforceOwnership(local, accountId, remote.robotId)

        val remoteWins = when {
            remote.version > local.version -> true
            remote.version < local.version -> false
            remote.updatedAtEpochMs > local.updatedAtEpochMs -> true
            remote.updatedAtEpochMs < local.updatedAtEpochMs -> false
            remote.isDeleted && !local.isDeleted -> true
            else -> false
        }

        if (remoteWins) {
            val sanitizedContent = if (remote.isDeleted) "" else remote.content
            val merged = remote.copy(
                content = sanitizedContent,
                sourceSummary = if (remote.isDeleted) null else remote.sourceSummary
            ).toEntity(MemorySyncStatus.SYNCED)
            memoryDao.upsertMemory(merged)
            if (remote.isDeleted) {
                syncQueueDao.supersedePendingUpsertsForMemory(accountId, remote.memoryId)
            }
            ConflictResolutionOutcome.APPLIED_REMOTE_WINS
        } else {
            ConflictResolutionOutcome.KEPT_LOCAL_WINS
        }
    }

    override suspend fun getPendingSyncEvents(
        accountId: String,
        limit: Int
    ): List<MemorySyncQueueEntity> {
        require(accountId.isNotBlank()) { "accountId must not be blank" }
        return syncQueueDao.getPendingEvents(accountId, clock.nowEpochMs(), limit)
    }

    override suspend fun markSyncEventCompleted(
        accountId: String,
        eventId: String,
        syncedMemoryVersion: Long?
    ) {
        require(accountId.isNotBlank()) { "accountId must not be blank" }
        val existing = syncQueueDao.findByEventId(accountId, eventId) ?: return
        syncQueueDao.updateQueueItem(
            existing.copy(
                status = SyncQueueStatus.COMPLETED.name,
                lastError = null
            )
        )
        val versionToMark = syncedMemoryVersion ?: existing.expectedVersion
        memoryDao.updateSyncStatus(
            accountId = accountId,
            memoryId = existing.memoryId,
            version = versionToMark,
            syncStatus = MemorySyncStatus.SYNCED.name
        )
    }

    override suspend fun markSyncEventFailed(
        accountId: String,
        eventId: String,
        error: String,
        backoffMs: Long
    ) {
        require(accountId.isNotBlank()) { "accountId must not be blank" }
        val existing = syncQueueDao.findByEventId(accountId, eventId) ?: return
        val nextRetry = existing.retryCount + 1
        val now = clock.nowEpochMs()
        val updatedStatus = SyncQueueStatus.FAILED.name
        syncQueueDao.updateQueueItem(
            existing.copy(
                retryCount = nextRetry,
                lastError = error.take(512),
                status = updatedStatus,
                nextAttemptAtEpochMs = now + backoffMs.coerceAtLeast(1_000L)
            )
        )
        if (nextRetry >= existing.maxRetries) {
            memoryDao.updateSyncStatus(
                accountId = accountId,
                memoryId = existing.memoryId,
                version = existing.expectedVersion,
                syncStatus = MemorySyncStatus.FAILED.name
            )
        }
    }

    override suspend fun purgeSyncedTombstones(olderThanEpochMs: Long): Int =
        memoryDao.purgeSyncedTombstones(olderThanEpochMs)

    private suspend fun enqueueIdempotentSyncEvent(
        entity: MemoryEntity,
        operation: SyncOperation,
        nowEpochMs: Long
    ) {
        val existing = syncQueueDao.findByIdempotency(
            memoryId = entity.memoryId,
            operation = operation.name,
            expectedVersion = entity.version
        )
        if (existing != null) return

        val deterministicEventId = "evt_${entity.accountId}_${entity.memoryId}_${operation.name}_v${entity.version}"
        val payload = MemorySyncQueuePayload(
            eventId = deterministicEventId,
            memoryId = entity.memoryId,
            accountId = entity.accountId,
            robotId = entity.robotId,
            operation = operation.name,
            category = entity.category,
            content = entity.content,
            sourceSummary = entity.sourceSummary,
            version = entity.version,
            updatedAtEpochMs = entity.updatedAtEpochMs,
            deletedAtEpochMs = entity.deletedAtEpochMs,
            isDeleted = entity.isDeleted
        )
        syncQueueDao.enqueue(
            MemorySyncQueueEntity(
                eventId = deterministicEventId,
                memoryId = entity.memoryId,
                accountId = entity.accountId,
                robotId = entity.robotId,
                operation = operation.name,
                payloadJson = json.encodeToString(payload),
                expectedVersion = entity.version,
                retryCount = 0,
                maxRetries = 5,
                lastError = null,
                status = SyncQueueStatus.PENDING.name,
                createdAtEpochMs = nowEpochMs,
                nextAttemptAtEpochMs = nowEpochMs
            )
        )
    }

    private fun enforceOwnership(
        entity: MemoryEntity,
        expectedAccountId: String,
        expectedRobotId: String?
    ) {
        if (entity.accountId != expectedAccountId) {
            throw SecurityException(
                "Cross-account memory access denied for memoryId=${entity.memoryId}"
            )
        }
        if (entity.robotId != expectedRobotId) {
            throw SecurityException(
                "Cross-robot memory access denied for memoryId=${entity.memoryId} " +
                    "(owner=${entity.robotId}, caller=$expectedRobotId)"
            )
        }
    }

    private fun requireValidAccountAndRobot(accountId: String, robotId: String) {
        require(accountId.isNotBlank()) { "accountId must not be blank" }
        require(robotId.isNotBlank()) { "robotId must not be blank" }
    }

    private fun MemoryEntity.toRecord(): MemoryRecord = MemoryRecord(
        memoryId = memoryId,
        accountId = accountId,
        robotId = robotId,
        category = MemoryCategory.fromStorage(category),
        content = content,
        sourceSummary = sourceSummary,
        version = version,
        createdAtEpochMs = createdAtEpochMs,
        updatedAtEpochMs = updatedAtEpochMs,
        deletedAtEpochMs = deletedAtEpochMs,
        isDeleted = isDeleted,
        syncStatus = MemorySyncStatus.entries.firstOrNull { it.name == syncStatus }
            ?: MemorySyncStatus.PENDING
    )

    private fun RemoteMemoryChange.toEntity(syncStatus: MemorySyncStatus): MemoryEntity = MemoryEntity(
        memoryId = memoryId,
        accountId = accountId,
        robotId = robotId,
        category = category.name,
        content = content,
        sourceSummary = sourceSummary,
        version = version,
        createdAtEpochMs = createdAtEpochMs,
        updatedAtEpochMs = updatedAtEpochMs,
        deletedAtEpochMs = deletedAtEpochMs,
        isDeleted = isDeleted,
        syncStatus = syncStatus.name
    )
}
