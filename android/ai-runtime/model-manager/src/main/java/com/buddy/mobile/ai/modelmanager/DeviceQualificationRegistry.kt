package com.buddy.mobile.ai.modelmanager

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
enum class QualificationStatus {
    UNTESTED,
    QUALIFIED,
    DEGRADED,
    REJECTED
}

/**
 * Recorded qualification benchmark result for a specific `(deviceKey, modelId)` pair.
 */
@Serializable
data class DeviceQualificationRecord(
    @SerialName("device_key") val deviceKey: String,
    @SerialName("model_id") val modelId: String,
    val status: QualificationStatus,
    @SerialName("context_size") val contextSize: Int,
    @SerialName("max_safe_context_size") val maxSafeContextSize: Int,
    @SerialName("model_load_time_ms") val modelLoadTimeMs: Long,
    @SerialName("ttft_ms") val ttftMs: Long,
    @SerialName("measured_tokens_per_sec") val measuredTokensPerSec: Double,
    @SerialName("peak_native_rss_bytes") val peakNativeRssBytes: Long,
    @SerialName("thermal_start") val thermalStart: ThermalState,
    @SerialName("thermal_end") val thermalEnd: ThermalState,
    @SerialName("battery_start_percent") val batteryStartPercent: Int,
    @SerialName("battery_end_percent") val batteryEndPercent: Int,
    @SerialName("ble_reconnect_latency_ms") val bleReconnectLatencyMs: Long,
    @SerialName("wifi_reconnect_latency_ms") val wifiReconnectLatencyMs: Long,
    @SerialName("multi_robot_concurrency_passed") val multiRobotConcurrencyPassed: Boolean,
    @SerialName("multi_robot_max_active_observed") val multiRobotMaxActiveObserved: Int,
    @SerialName("failure_reasons") val failureReasons: List<String> = emptyList(),
    @SerialName("tested_at_ms") val testedAtMs: Long
)

/**
 * Thread-safe registry of qualified device/model pairs.
 *
 * Strictly refuses to mark any untested, degraded, or failed device/model pair as supported.
 */
@Singleton
class DeviceQualificationRegistry @Inject constructor() {

    private data class PairKey(val deviceKey: String, val modelId: String)

    private val records = ConcurrentHashMap<PairKey, DeviceQualificationRecord>()
    private val _allRecords = MutableStateFlow<List<DeviceQualificationRecord>>(emptyList())
    val allRecords: StateFlow<List<DeviceQualificationRecord>> = _allRecords.asStateFlow()

    private val json = Json { prettyPrint = true }

    fun recordResult(record: DeviceQualificationRecord) {
        require(record.deviceKey.isNotBlank()) { "deviceKey must not be blank" }
        require(record.modelId.isNotBlank()) { "modelId must not be blank" }
        records[PairKey(record.deviceKey.lowercase(), record.modelId)] = record
        _allRecords.value = records.values.sortedBy { "${it.deviceKey}:${it.modelId}" }
    }

    fun getQualification(deviceKey: String, modelId: String): DeviceQualificationRecord? {
        if (deviceKey.isBlank() || modelId.isBlank()) return null
        return records[PairKey(deviceKey.lowercase(), modelId)]
    }

    fun getQualificationStatus(deviceKey: String, modelId: String): QualificationStatus {
        return getQualification(deviceKey, modelId)?.status ?: QualificationStatus.UNTESTED
    }

    /**
     * Returns true ONLY if this exact `(deviceKey, modelId)` pair has been benchmarked and
     * passed all qualification gates ([QualificationStatus.QUALIFIED]).
     */
    fun isSupported(deviceKey: String, modelId: String): Boolean {
        return getQualificationStatus(deviceKey, modelId) == QualificationStatus.QUALIFIED
    }

    fun toBenchmarkQualificationMap(deviceKey: String): Map<String, BenchmarkQualification> {
        val normalized = deviceKey.lowercase()
        val result = LinkedHashMap<String, BenchmarkQualification>()
        for ((key, record) in records) {
            if (key.deviceKey == normalized) {
                result[record.modelId] = BenchmarkQualification(
                    modelId = record.modelId,
                    qualified = record.status == QualificationStatus.QUALIFIED,
                    measuredTokensPerSec = record.measuredTokensPerSec,
                    maxSafeContextSize = record.maxSafeContextSize
                )
            }
        }
        return result
    }

    fun exportQualificationJson(): String = json.encodeToString(_allRecords.value)

    fun clear() {
        records.clear()
        _allRecords.value = emptyList()
    }
}
