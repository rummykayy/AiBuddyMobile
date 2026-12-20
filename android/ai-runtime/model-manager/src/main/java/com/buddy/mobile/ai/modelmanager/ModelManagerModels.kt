package com.buddy.mobile.ai.modelmanager

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Hardware RAM classification tiers matching Buddy Mobile AI adaptive model policy.
 * Thresholds account for Android kernel-reserved memory on physical devices.
 */
enum class RamTier(
    val label: String,
    val minTotalRamMb: Long,
    val defaultContextCap: Int,
    val maxContextCap: Int
) {
    UNSUPPORTED_LOW_RAM("<4GB", 0L, 1024, 1024),
    TIER_4GB("4GB", 3_200L, 1536, 2048),
    TIER_6GB("6GB", 5_000L, 2048, 2048),
    TIER_8GB("8GB", 7_000L, 2048, 4096),
    TIER_12GB_PLUS("12GB+", 10_500L, 4096, 4096)
}

enum class ThermalState {
    NONE,
    LIGHT,
    MODERATE,
    SEVERE,
    CRITICAL
}

enum class MemoryPressureLevel {
    NORMAL,
    MODERATE,
    HIGH,
    CRITICAL
}

enum class PressureAction {
    NONE,
    REDUCE_CONTEXT,
    UNLOAD_INACTIVE_MODEL,
    UNLOAD_IMMEDIATELY
}

data class DeviceCapabilities(
    val totalRamMb: Long,
    val availableRamMb: Long,
    val isLowMemory: Boolean,
    val cpuCores: Int,
    val recommendedThreads: Int,
    val thermalState: ThermalState,
    val availableStorageMb: Long,
    val supportedAbis: List<String>,
    val ramTier: RamTier
) {
    val supportsArm64: Boolean
        get() = supportedAbis.any { it.equals("arm64-v8a", ignoreCase = true) }
}

/**
 * Signed model manifest entry describing a downloadable GGUF artifact (weights never bundled in APK).
 */
@Serializable
data class ModelManifest(
    @SerialName("model_id") val modelId: String,
    @SerialName("display_name") val displayName: String,
    val family: String,
    @SerialName("parameter_size_b") val parameterSizeB: Double,
    val quantization: String,
    @SerialName("file_name") val fileName: String,
    @SerialName("file_size_bytes") val fileSizeBytes: Long,
    val sha256: String,
    @SerialName("download_url") val downloadUrl: String,
    @SerialName("min_ram_mb") val minRamMb: Int,
    @SerialName("recommended_context_size") val recommendedContextSize: Int,
    @SerialName("max_context_cap") val maxContextCap: Int,
    @SerialName("license_id") val licenseId: String,
    @SerialName("commercial_allowed") val commercialAllowed: Boolean,
    @SerialName("signature_algorithm") val signatureAlgorithm: String,
    @SerialName("signature_base64") val signatureBase64: String,
    @SerialName("key_id") val keyId: String,
    val version: String,
    @SerialName("benchmark_baseline_tok_per_sec") val benchmarkBaselineTokPerSec: Double = 0.0,
    @SerialName("public_key_b64") val publicKeyBase64: String? = null,
    @SerialName("canonical_manifest") val canonicalManifest: String? = null
) {
    /**
     * Deterministic canonical representation covered by the manifest signature.
     */
    fun canonicalSigningPayload(): String =
        listOf(
            modelId,
            version,
            fileName,
            fileSizeBytes.toString(),
            sha256.lowercase(),
            licenseId,
            commercialAllowed.toString()
        ).joinToString("|")

    fun effectiveSigningPayload(): ByteArray =
        (canonicalManifest?.takeIf { it.isNotBlank() } ?: canonicalSigningPayload())
            .toByteArray(Charsets.UTF_8)
}

@Serializable
data class ModelCatalogue(
    @SerialName("schema_version") val schemaVersion: Int = 1,
    @SerialName("generated_at") val generatedAt: String = "",
    val models: List<ModelManifest> = emptyList()
)

data class BenchmarkQualification(
    val modelId: String,
    val qualified: Boolean,
    val measuredTokensPerSec: Double,
    val maxSafeContextSize: Int
)
