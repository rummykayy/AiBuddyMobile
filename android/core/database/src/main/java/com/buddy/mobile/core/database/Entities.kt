package com.buddy.mobile.core.database

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

enum class MemoryCategory {
    SESSION,
    SHORT_TERM,
    LONG_TERM,
    USER_PREFERENCE,
    ROBOT_CONFIG;

    companion object {
        fun fromStorage(value: String): MemoryCategory =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: SHORT_TERM
    }
}

enum class SyncOperation {
    UPSERT,
    DELETE
}

enum class MemorySyncStatus {
    PENDING,
    SYNCED,
    CONFLICT,
    FAILED
}

enum class SyncQueueStatus {
    PENDING,
    IN_FLIGHT,
    COMPLETED,
    FAILED
}

@Entity(tableName = "accounts")
data class AccountEntity(
    @PrimaryKey
    @ColumnInfo(name = "account_id")
    val accountId: String,
    @ColumnInfo(name = "email")
    val email: String,
    @ColumnInfo(name = "display_name")
    val displayName: String,
    @ColumnInfo(name = "subscription_tier")
    val subscriptionTier: String = "FREE",
    @ColumnInfo(name = "cloud_ai_consent_granted")
    val cloudAiConsentGranted: Boolean = false,
    @ColumnInfo(name = "memory_sync_consent_granted")
    val memorySyncConsentGranted: Boolean = false,
    @ColumnInfo(name = "is_active")
    val isActive: Boolean = true,
    @ColumnInfo(name = "created_at_epoch_ms")
    val createdAtEpochMs: Long,
    @ColumnInfo(name = "updated_at_epoch_ms")
    val updatedAtEpochMs: Long
)

@Entity(
    tableName = "robots",
    indices = [
        Index(value = ["account_id"]),
        Index(value = ["account_id", "robot_id"], unique = true)
    ]
)
data class RobotEntity(
    @PrimaryKey
    @ColumnInfo(name = "robot_id")
    val robotId: String,
    @ColumnInfo(name = "account_id")
    val accountId: String,
    @ColumnInfo(name = "name")
    val name: String,
    @ColumnInfo(name = "firmware_version")
    val firmwareVersion: String,
    @ColumnInfo(name = "hardware_revision")
    val hardwareRevision: String = "esp32-s3",
    @ColumnInfo(name = "last_seen_epoch_ms")
    val lastSeenEpochMs: Long,
    @ColumnInfo(name = "ai_mode")
    val aiMode: String,
    @ColumnInfo(name = "config_json")
    val configJson: String = "{}",
    @ColumnInfo(name = "is_paired")
    val isPaired: Boolean = true,
    @ColumnInfo(name = "updated_at_epoch_ms")
    val updatedAtEpochMs: Long
)

@Entity(
    tableName = "conversations",
    indices = [
        Index(value = ["account_id", "robot_id", "session_id"], unique = true)
    ]
)
data class ConversationEntity(
    @PrimaryKey
    @ColumnInfo(name = "conversation_id")
    val conversationId: String,
    @ColumnInfo(name = "account_id")
    val accountId: String,
    @ColumnInfo(name = "robot_id")
    val robotId: String,
    @ColumnInfo(name = "session_id")
    val sessionId: String,
    @ColumnInfo(name = "title")
    val title: String,
    @ColumnInfo(name = "started_at_epoch_ms")
    val startedAtEpochMs: Long,
    @ColumnInfo(name = "last_message_at_epoch_ms")
    val lastMessageAtEpochMs: Long,
    @ColumnInfo(name = "is_archived")
    val isArchived: Boolean = false
)

@Entity(
    tableName = "messages",
    indices = [
        Index(value = ["account_id", "robot_id", "session_id"]),
        Index(value = ["conversation_id"])
    ]
)
data class MessageEntity(
    @PrimaryKey
    @ColumnInfo(name = "message_id")
    val messageId: String,
    @ColumnInfo(name = "conversation_id")
    val conversationId: String,
    @ColumnInfo(name = "account_id")
    val accountId: String,
    @ColumnInfo(name = "robot_id")
    val robotId: String,
    @ColumnInfo(name = "session_id")
    val sessionId: String,
    @ColumnInfo(name = "sender_role")
    val senderRole: String,
    @ColumnInfo(name = "content")
    val content: String,
    @ColumnInfo(name = "execution_mode")
    val executionMode: String,
    @ColumnInfo(name = "action_taken")
    val actionTaken: String? = null,
    @ColumnInfo(name = "created_at_epoch_ms")
    val createdAtEpochMs: Long
)

@Entity(
    tableName = "memories",
    indices = [
        Index(value = ["account_id", "robot_id", "category"]),
        Index(value = ["account_id", "updated_at_epoch_ms"])
    ]
)
data class MemoryEntity(
    @PrimaryKey
    @ColumnInfo(name = "memory_id")
    val memoryId: String,
    @ColumnInfo(name = "account_id")
    val accountId: String,
    @ColumnInfo(name = "robot_id")
    val robotId: String?,
    @ColumnInfo(name = "category")
    val category: String,
    @ColumnInfo(name = "content")
    val content: String,
    @ColumnInfo(name = "source_summary")
    val sourceSummary: String? = null,
    @ColumnInfo(name = "version")
    val version: Long,
    @ColumnInfo(name = "created_at_epoch_ms")
    val createdAtEpochMs: Long,
    @ColumnInfo(name = "updated_at_epoch_ms")
    val updatedAtEpochMs: Long,
    @ColumnInfo(name = "deleted_at_epoch_ms")
    val deletedAtEpochMs: Long? = null,
    @ColumnInfo(name = "is_deleted")
    val isDeleted: Boolean = false,
    @ColumnInfo(name = "sync_status")
    val syncStatus: String = MemorySyncStatus.PENDING.name
)

@Entity(
    tableName = "memory_sync_queue",
    indices = [
        Index(value = ["account_id", "status", "next_attempt_at_epoch_ms"]),
        Index(value = ["memory_id", "operation", "expected_version"], unique = true)
    ]
)
data class MemorySyncQueueEntity(
    @PrimaryKey
    @ColumnInfo(name = "event_id")
    val eventId: String,
    @ColumnInfo(name = "memory_id")
    val memoryId: String,
    @ColumnInfo(name = "account_id")
    val accountId: String,
    @ColumnInfo(name = "robot_id")
    val robotId: String?,
    @ColumnInfo(name = "operation")
    val operation: String,
    @ColumnInfo(name = "payload_json")
    val payloadJson: String,
    @ColumnInfo(name = "expected_version")
    val expectedVersion: Long,
    @ColumnInfo(name = "retry_count")
    val retryCount: Int = 0,
    @ColumnInfo(name = "max_retries")
    val maxRetries: Int = 5,
    @ColumnInfo(name = "last_error")
    val lastError: String? = null,
    @ColumnInfo(name = "status")
    val status: String = SyncQueueStatus.PENDING.name,
    @ColumnInfo(name = "created_at_epoch_ms")
    val createdAtEpochMs: Long,
    @ColumnInfo(name = "next_attempt_at_epoch_ms")
    val nextAttemptAtEpochMs: Long
)

@Entity(tableName = "installed_models")
data class InstalledModelEntity(
    @PrimaryKey
    @ColumnInfo(name = "model_id")
    val modelId: String,
    @ColumnInfo(name = "display_name")
    val displayName: String,
    @ColumnInfo(name = "version")
    val version: String,
    @ColumnInfo(name = "quantization")
    val quantization: String,
    @ColumnInfo(name = "file_path")
    val filePath: String,
    @ColumnInfo(name = "sha256")
    val sha256: String,
    @ColumnInfo(name = "size_bytes")
    val sizeBytes: Long,
    @ColumnInfo(name = "context_length_cap")
    val contextLengthCap: Int,
    @ColumnInfo(name = "ram_tier_min_mb")
    val ramTierMinMb: Int,
    @ColumnInfo(name = "signature_verified")
    val signatureVerified: Boolean,
    @ColumnInfo(name = "is_active")
    val isActive: Boolean = false,
    @ColumnInfo(name = "is_rollback_candidate")
    val isRollbackCandidate: Boolean = false,
    @ColumnInfo(name = "installed_at_epoch_ms")
    val installedAtEpochMs: Long
)

@Entity(
    tableName = "device_benchmarks",
    indices = [
        Index(value = ["model_id", "recorded_at_epoch_ms"])
    ]
)
data class DeviceBenchmarkEntity(
    @PrimaryKey
    @ColumnInfo(name = "benchmark_id")
    val benchmarkId: String,
    @ColumnInfo(name = "device_model")
    val deviceModel: String,
    @ColumnInfo(name = "soc_name")
    val socName: String,
    @ColumnInfo(name = "total_ram_mb")
    val totalRamMb: Long,
    @ColumnInfo(name = "available_ram_mb")
    val availableRamMb: Long,
    @ColumnInfo(name = "model_id")
    val modelId: String,
    @ColumnInfo(name = "tokens_per_second")
    val tokensPerSecond: Double,
    @ColumnInfo(name = "first_token_latency_ms")
    val firstTokenLatencyMs: Long,
    @ColumnInfo(name = "peak_native_memory_mb")
    val peakNativeMemoryMb: Long,
    @ColumnInfo(name = "thermal_state")
    val thermalState: String,
    @ColumnInfo(name = "recorded_at_epoch_ms")
    val recordedAtEpochMs: Long
)
