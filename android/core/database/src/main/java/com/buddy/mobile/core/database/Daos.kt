package com.buddy.mobile.core.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface AccountDao {
    @Query("SELECT * FROM accounts WHERE is_active = 1 LIMIT 1")
    fun observeActiveAccount(): Flow<AccountEntity?>

    @Query("SELECT * FROM accounts WHERE account_id = :accountId LIMIT 1")
    suspend fun getAccountById(accountId: String): AccountEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAccount(account: AccountEntity)

    @Query("UPDATE accounts SET is_active = 0")
    suspend fun deactivateAll()

    @Query("DELETE FROM accounts WHERE account_id = :accountId")
    suspend fun deleteAccount(accountId: String)
}

@Dao
interface RobotDao {
    @Query(
        "SELECT * FROM robots " +
            "WHERE account_id = :accountId AND is_paired = 1 " +
            "ORDER BY last_seen_epoch_ms DESC"
    )
    fun observeRobotsForAccount(accountId: String): Flow<List<RobotEntity>>

    @Query(
        "SELECT * FROM robots " +
            "WHERE account_id = :accountId AND robot_id = :robotId LIMIT 1"
    )
    suspend fun getRobotScoped(accountId: String, robotId: String): RobotEntity?

    @Query(
        "SELECT COUNT(*) FROM robots " +
            "WHERE account_id = :accountId AND is_paired = 1"
    )
    suspend fun countPairedRobots(accountId: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRobot(robot: RobotEntity)

    @Query("DELETE FROM robots WHERE account_id = :accountId AND robot_id = :robotId")
    suspend fun deleteRobotScoped(accountId: String, robotId: String)
}

@Dao
interface ConversationDao {
    @Query(
        "SELECT * FROM conversations " +
            "WHERE account_id = :accountId AND robot_id = :robotId AND is_archived = 0 " +
            "ORDER BY last_message_at_epoch_ms DESC"
    )
    fun observeConversationsForRobot(accountId: String, robotId: String): Flow<List<ConversationEntity>>

    @Query(
        "SELECT * FROM conversations " +
            "WHERE account_id = :accountId AND robot_id = :robotId AND session_id = :sessionId LIMIT 1"
    )
    suspend fun getBySessionScoped(
        accountId: String,
        robotId: String,
        sessionId: String
    ): ConversationEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertConversation(conversation: ConversationEntity)

    @Query("DELETE FROM conversations WHERE account_id = :accountId AND robot_id = :robotId")
    suspend fun deleteByRobotScoped(accountId: String, robotId: String)
}

@Dao
interface MessageDao {
    @Query(
        "SELECT * FROM messages " +
            "WHERE account_id = :accountId AND robot_id = :robotId AND session_id = :sessionId " +
            "ORDER BY created_at_epoch_ms ASC"
    )
    fun observeMessagesForSession(
        accountId: String,
        robotId: String,
        sessionId: String
    ): Flow<List<MessageEntity>>

    @Query(
        "SELECT * FROM messages " +
            "WHERE account_id = :accountId AND robot_id = :robotId " +
            "ORDER BY created_at_epoch_ms DESC LIMIT :limit"
    )
    suspend fun getRecentMessagesForRobot(
        accountId: String,
        robotId: String,
        limit: Int
    ): List<MessageEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessage(message: MessageEntity)

    @Query("DELETE FROM messages WHERE account_id = :accountId AND robot_id = :robotId")
    suspend fun deleteMessagesForRobot(accountId: String, robotId: String)
}

@Dao
interface MemoryDao {
    @Query(
        "SELECT * FROM memories " +
            "WHERE account_id = :accountId AND robot_id = :robotId AND is_deleted = 0 " +
            "ORDER BY updated_at_epoch_ms DESC"
    )
    fun observeMemoriesForRobot(accountId: String, robotId: String): Flow<List<MemoryEntity>>

    @Query(
        "SELECT * FROM memories " +
            "WHERE account_id = :accountId AND robot_id = :robotId AND is_deleted = 0 " +
            "ORDER BY updated_at_epoch_ms DESC"
    )
    suspend fun getMemoriesForRobot(accountId: String, robotId: String): List<MemoryEntity>

    @Query(
        "SELECT * FROM memories " +
            "WHERE account_id = :accountId AND robot_id IS NULL AND is_deleted = 0 " +
            "ORDER BY updated_at_epoch_ms DESC"
    )
    fun observeAccountPreferences(accountId: String): Flow<List<MemoryEntity>>

    @Query(
        "SELECT * FROM memories " +
            "WHERE account_id = :accountId AND is_deleted = 0 " +
            "ORDER BY updated_at_epoch_ms DESC"
    )
    suspend fun getAllActiveForAccount(accountId: String): List<MemoryEntity>

    @Query(
        "SELECT * FROM memories " +
            "WHERE account_id = :accountId AND robot_id = :robotId AND is_deleted = 0"
    )
    suspend fun getActiveForRobot(accountId: String, robotId: String): List<MemoryEntity>

    @Query(
        "SELECT * FROM memories " +
            "WHERE memory_id = :memoryId AND account_id = :accountId " +
            "AND ((:robotId IS NULL AND robot_id IS NULL) OR robot_id = :robotId) LIMIT 1"
    )
    suspend fun getMemoryByIdScoped(
        accountId: String,
        robotId: String?,
        memoryId: String
    ): MemoryEntity?

    @Query("SELECT * FROM memories WHERE memory_id = :memoryId LIMIT 1")
    suspend fun getMemoryByIdRaw(memoryId: String): MemoryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMemory(memory: MemoryEntity)

    @Query(
        "UPDATE memories SET sync_status = :syncStatus " +
            "WHERE account_id = :accountId AND memory_id = :memoryId AND version <= :version"
    )
    suspend fun updateSyncStatus(
        accountId: String,
        memoryId: String,
        version: Long,
        syncStatus: String
    )

    @Query(
        "DELETE FROM memories " +
            "WHERE is_deleted = 1 AND sync_status = 'SYNCED' " +
            "AND deleted_at_epoch_ms IS NOT NULL AND deleted_at_epoch_ms < :olderThanEpochMs"
    )
    suspend fun purgeSyncedTombstones(olderThanEpochMs: Long): Int
}

@Dao
interface MemorySyncQueueDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun enqueue(event: MemorySyncQueueEntity): Long

    @Query(
        "SELECT * FROM memory_sync_queue " +
            "WHERE memory_id = :memoryId AND operation = :operation AND expected_version = :expectedVersion LIMIT 1"
    )
    suspend fun findByIdempotency(
        memoryId: String,
        operation: String,
        expectedVersion: Long
    ): MemorySyncQueueEntity?

    @Query("SELECT * FROM memory_sync_queue WHERE account_id = :accountId AND event_id = :eventId LIMIT 1")
    suspend fun findByEventId(accountId: String, eventId: String): MemorySyncQueueEntity?

    @Query(
        "SELECT * FROM memory_sync_queue " +
            "WHERE account_id = :accountId " +
            "AND (status = 'PENDING' OR status = 'FAILED') " +
            "AND retry_count < max_retries " +
            "AND next_attempt_at_epoch_ms <= :nowEpochMs " +
            "ORDER BY created_at_epoch_ms ASC LIMIT :limit"
    )
    suspend fun getPendingEvents(
        accountId: String,
        nowEpochMs: Long,
        limit: Int
    ): List<MemorySyncQueueEntity>

    @Query(
        "SELECT COUNT(*) FROM memory_sync_queue " +
            "WHERE account_id = :accountId AND status != 'COMPLETED'"
    )
    fun observePendingCount(accountId: String): Flow<Int>

    @Update
    suspend fun updateQueueItem(event: MemorySyncQueueEntity)

    @Query(
        "DELETE FROM memory_sync_queue " +
            "WHERE account_id = :accountId AND memory_id = :memoryId " +
            "AND operation = 'UPSERT' AND status = 'PENDING'"
    )
    suspend fun supersedePendingUpsertsForMemory(accountId: String, memoryId: String)

    @Query("DELETE FROM memory_sync_queue WHERE account_id = :accountId AND status = 'COMPLETED'")
    suspend fun purgeCompleted(accountId: String): Int
}

@Dao
interface InstalledModelDao {
    @Query("SELECT * FROM installed_models ORDER BY installed_at_epoch_ms DESC")
    fun observeInstalledModels(): Flow<List<InstalledModelEntity>>

    @Query("SELECT * FROM installed_models WHERE is_active = 1 LIMIT 1")
    suspend fun getActiveModel(): InstalledModelEntity?

    @Query("SELECT * FROM installed_models WHERE model_id = :modelId LIMIT 1")
    suspend fun getById(modelId: String): InstalledModelEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertModel(model: InstalledModelEntity)

    @Query("UPDATE installed_models SET is_active = CASE WHEN model_id = :modelId THEN 1 ELSE 0 END")
    suspend fun setActiveModel(modelId: String)

    @Query("DELETE FROM installed_models WHERE model_id = :modelId")
    suspend fun deleteModel(modelId: String)
}

@Dao
interface DeviceBenchmarkDao {
    @Query("SELECT * FROM device_benchmarks ORDER BY recorded_at_epoch_ms DESC LIMIT :limit")
    fun observeRecentBenchmarks(limit: Int = 20): Flow<List<DeviceBenchmarkEntity>>

    @Query("SELECT * FROM device_benchmarks WHERE model_id = :modelId ORDER BY recorded_at_epoch_ms DESC")
    suspend fun getBenchmarksForModel(modelId: String): List<DeviceBenchmarkEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBenchmark(benchmark: DeviceBenchmarkEntity)
}
