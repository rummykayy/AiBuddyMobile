package com.buddy.mobile.core.network

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject

object BuddyNetworkJson {
    val instance: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
}

// ============================================================================
// Identity & Auth DTOs (/api/v1/auth/*)
// ============================================================================

@Serializable
data class RegisterRequestDto(
    val email: String,
    val password: String,
    @SerialName("display_name") val displayName: String = "Buddy User",
    @SerialName("device_id") val deviceId: String? = null
)

@Serializable
data class LoginRequestDto(
    val email: String,
    val password: String,
    @SerialName("device_id") val deviceId: String? = null
)

@Serializable
data class RefreshTokenRequestDto(
    @SerialName("refresh_token") val refreshToken: String
)

@Serializable
data class LogoutRequestDto(
    @SerialName("refresh_token") val refreshToken: String
)

@Serializable
data class AccountOutDto(
    @SerialName("account_id") val accountId: String,
    val email: String,
    @SerialName("display_name") val displayName: String,
    val role: String = "user",
    @SerialName("is_active") val isActive: Boolean = true,
    @SerialName("created_at") val createdAt: String = ""
)

@Serializable
data class TokenPairResponseDto(
    @SerialName("access_token") val accessToken: String,
    @SerialName("refresh_token") val refreshToken: String,
    @SerialName("token_type") val tokenType: String = "bearer",
    @SerialName("expires_in") val expiresIn: Long,
    val account: AccountOutDto
)

// ============================================================================
// Memory Sync DTOs (/api/v1/memory/*)
// ============================================================================

@Serializable
data class MemorySyncMutationDto(
    @SerialName("mutation_id") val mutationId: String? = null,
    @SerialName("memory_id") val memoryId: String,
    @SerialName("robot_id") val robotId: String? = null,
    val category: String = "LONG_TERM",
    val content: String = "",
    val summary: String? = null,
    val metadata: JsonObject = buildJsonObject { },
    val importance: Int = 1,
    val version: Long = 1L,
    @SerialName("updated_at") val updatedAt: String? = null,
    @SerialName("deleted_at") val deletedAt: String? = null
)

@Serializable
data class MemorySyncRequestDto(
    val mutations: List<MemorySyncMutationDto>
)

@Serializable
data class MemoryItemDto(
    @SerialName("memory_id") val memoryId: String,
    @SerialName("account_id") val accountId: String,
    @SerialName("robot_id") val robotId: String? = null,
    val category: String,
    val content: String = "",
    val summary: String? = null,
    val metadata: JsonObject = buildJsonObject { },
    val importance: Int = 1,
    val version: Long,
    @SerialName("sync_revision") val syncRevision: Long = 0L,
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("updated_at") val updatedAt: String = "",
    @SerialName("deleted_at") val deletedAt: String? = null
)

@Serializable
data class MemorySyncItemResultDto(
    @SerialName("memory_id") val memoryId: String,
    @SerialName("mutation_id") val mutationId: String? = null,
    val status: String,
    val record: MemoryItemDto
)

@Serializable
data class MemorySyncResponseDto(
    val applied: List<MemorySyncItemResultDto> = emptyList(),
    val conflicts: List<MemorySyncItemResultDto> = emptyList(),
    @SerialName("latest_revision") val latestRevision: Long = 0L,
    @SerialName("server_time") val serverTime: String = ""
)

@Serializable
data class MemoryListResponseDto(
    val items: List<MemoryItemDto> = emptyList(),
    val total: Int = 0
)

@Serializable
data class MemoryDeleteResponseDto(
    @SerialName("memory_id") val memoryId: String,
    val deleted: Boolean = true,
    val version: Long = 0L,
    @SerialName("deleted_at") val deletedAt: String? = null
)

@Serializable
data class MemoryChangesResponseDto(
    val changes: List<MemoryItemDto> = emptyList(),
    @SerialName("next_revision") val nextRevision: Long = 0L,
    @SerialName("has_more") val hasMore: Boolean = false,
    @SerialName("server_time") val serverTime: String = ""
)

// ============================================================================
// Models Catalogue DTOs (/api/v1/models/catalogue, /api/v1/models/{id}/download-url)
// ============================================================================

@Serializable
data class ModelCatalogueEntryDto(
    @SerialName("model_id") val modelId: String,
    val name: String,
    val version: String,
    val format: String = "gguf",
    @SerialName("ram_tier_gb") val ramTierGb: Int,
    @SerialName("min_ram_gb") val minRamGb: Int,
    @SerialName("max_context_tokens") val maxContextTokens: Int,
    @SerialName("size_bytes") val sizeBytes: Long,
    val sha256: String,
    @SerialName("object_key") val objectKey: String = "",
    @SerialName("signature_alg") val signatureAlg: String = "Ed25519",
    @SerialName("signature_b64") val signatureB64: String,
    @SerialName("public_key_id") val publicKeyId: String = "",
    @SerialName("license_name") val licenseName: String = "",
    @SerialName("is_active") val isActive: Boolean = true
)

@Serializable
data class ModelCatalogueResponseDto(
    val models: List<ModelCatalogueEntryDto> = emptyList(),
    @SerialName("catalogue_version") val catalogueVersion: String = "1"
)

@Serializable
data class ModelDownloadUrlResponseDto(
    @SerialName("model_id") val modelId: String,
    @SerialName("download_url") val downloadUrl: String,
    @SerialName("expires_at") val expiresAt: String = "",
    val sha256: String,
    @SerialName("signature_alg") val signatureAlg: String = "Ed25519",
    @SerialName("signature_b64") val signatureB64: String,
    @SerialName("public_key_id") val publicKeyId: String = ""
)

// ============================================================================
// Usage Metering, Subscriptions & Cloud AI DTOs (/api/v1/usage/*, /api/v1/subscriptions/*)
// ============================================================================

@Serializable
data class UsageSummaryDto(
    @SerialName("account_id") val accountId: String,
    val tier: String = "local_free",
    @SerialName("period_start") val periodStart: String = "",
    @SerialName("period_end") val periodEnd: String = "",
    @SerialName("gemini_seconds_used") val geminiSecondsUsed: Int = 0,
    @SerialName("gemini_seconds_limit") val geminiSecondsLimit: Int = 0,
    @SerialName("gemini_requests_used") val geminiRequestsUsed: Int = 0,
    @SerialName("gemini_requests_limit") val geminiRequestsLimit: Int = 0,
    @SerialName("audio_input_bytes") val audioInputBytes: Long = 0L,
    @SerialName("audio_output_bytes") val audioOutputBytes: Long = 0L,
    @SerialName("quota_exceeded") val quotaExceeded: Boolean = false
)

@Serializable
data class UsageEventRequestDto(
    @SerialName("robot_id") val robotId: String,
    val provider: String = "gemini_live",
    @SerialName("session_id") val sessionId: String,
    @SerialName("duration_seconds") val durationSeconds: Int,
    @SerialName("request_count") val requestCount: Int = 1,
    @SerialName("audio_input_bytes") val audioInputBytes: Long = 0L,
    @SerialName("audio_output_bytes") val audioOutputBytes: Long = 0L,
    @SerialName("idempotency_key") val idempotencyKey: String
)

@Serializable
data class SubscriptionDto(
    @SerialName("account_id") val accountId: String,
    val tier: String,
    val status: String,
    @SerialName("monthly_gemini_seconds_limit") val monthlyGeminiSecondsLimit: Int,
    @SerialName("monthly_gemini_requests_limit") val monthlyGeminiRequestsLimit: Int,
    @SerialName("current_period_start") val currentPeriodStart: String = "",
    @SerialName("current_period_end") val currentPeriodEnd: String = ""
)

@Serializable
data class UpdateSubscriptionPlanRequestDto(
    val tier: String
)

@Serializable
data class CloudAiSessionTokenRequestDto(
    @SerialName("robot_id") val robotId: String,
    val purpose: String = "gemini_live"
)

@Serializable
data class CloudAiSessionTokenResponseDto(
    @SerialName("session_token") val sessionToken: String,
    @SerialName("expires_at") val expiresAt: String = "",
    val provider: String = "gemini_live",
    @SerialName("remaining_requests") val remainingRequests: Int = 0
)
