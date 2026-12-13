package com.buddy.mobile.ai.modelmanager

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import com.buddy.mobile.core.common.BuddyLimits
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

data class BenchmarkThresholds(
    val minTokensPerSec: Double = 8.0,
    val maxTtftMs: Long = 2_200L,
    val maxModelLoadTimeMs: Long = 10_000L,
    val maxPeakNativeRssBytes: Long = 2_500L * 1024L * 1024L,
    val maxAcceptableThermalEnd: ThermalState = ThermalState.MODERATE,
    val maxBatteryDropPercent: Int = 5,
    val minStartingBatteryPercent: Int = 15,
    val maxBleReconnectLatencyMs: Long = 3_000L,
    val maxWifiReconnectLatencyMs: Long = 2_000L
)

data class TimedGenerationResult(
    val success: Boolean,
    val ttftMs: Long,
    val totalDurationMs: Long,
    val generatedTokens: Int,
    val peakNativeRssBytes: Long,
    val errorMessage: String? = null
)

data class MultiRobotConcurrencyResult(
    val passed: Boolean,
    val maxActiveObserved: Int,
    val crossRobotLeakageDetected: Boolean,
    val p95LatencyMs: Long,
    val detail: String? = null
)

interface BenchmarkInferenceProbe {
    suspend fun loadModel(manifest: ModelManifest, contextSize: Int, threads: Int): Result<Unit>
    suspend fun runTimedPrompt(prompt: String, maxTokens: Int): TimedGenerationResult
    suspend fun unloadModel()
}

interface ConnectivityReconnectProbe {
    suspend fun measureBleReconnectLatencyMs(): Result<Long>
    suspend fun measureWifiReconnectLatencyMs(): Result<Long>
}

interface MultiRobotConcurrencyProbe {
    suspend fun verifyMultiRobotConcurrency(robotCount: Int): MultiRobotConcurrencyResult
}

interface DeviceTelemetrySampler {
    fun buildDeviceKey(capabilities: DeviceCapabilities): String
    fun sampleBatteryPercent(): Int
    fun sampleThermalState(): ThermalState
    fun sampleNativeRssBytes(): Long
    fun nowMs(): Long = System.currentTimeMillis()
}

@Singleton
class AndroidDeviceTelemetrySampler @Inject constructor(
    @ApplicationContext private val context: Context
) : DeviceTelemetrySampler {

    override fun buildDeviceKey(capabilities: DeviceCapabilities): String {
        val manufacturer = (Build.MANUFACTURER ?: "unknown").trim().lowercase()
        val model = (Build.MODEL ?: "unknown").trim().lowercase()
        val abi = capabilities.supportedAbis.firstOrNull()?.lowercase() ?: "unknown"
        return "$manufacturer|$model|$abi|${capabilities.ramTier.label.lowercase()}"
    }

    override fun sampleBatteryPercent(): Int {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return 100
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        return if (level >= 0 && scale > 0) ((level * 100) / scale).coerceIn(0, 100) else 100
    }

    override fun sampleThermalState(): ThermalState {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return ThermalState.NONE
        return when (pm.currentThermalStatus) {
            PowerManager.THERMAL_STATUS_NONE -> ThermalState.NONE
            PowerManager.THERMAL_STATUS_LIGHT -> ThermalState.LIGHT
            PowerManager.THERMAL_STATUS_MODERATE -> ThermalState.MODERATE
            PowerManager.THERMAL_STATUS_SEVERE -> ThermalState.SEVERE
            PowerManager.THERMAL_STATUS_CRITICAL,
            PowerManager.THERMAL_STATUS_EMERGENCY,
            PowerManager.THERMAL_STATUS_SHUTDOWN -> ThermalState.CRITICAL
            else -> ThermalState.NONE
        }
    }

    override fun sampleNativeRssBytes(): Long {
        return runCatching {
            val statm = File("/proc/self/statm")
            if (!statm.exists()) return 0L
            val parts = statm.readText().trim().split(Regex("\\s+"))
            val residentPages = parts.getOrNull(1)?.toLongOrNull() ?: return 0L
            residentPages * 4096L
        }.getOrDefault(0L)
    }
}

/**
 * Executes end-to-end device qualification benchmarks across local LLM inference, thermal/battery
 * budgets, BLE/Wi-Fi reconnect latencies, and multi-robot concurrency, recording the verified
 * qualification outcome in [DeviceQualificationRegistry].
 */
@Singleton
class ModelBenchmarkRunner @Inject constructor(
    private val registry: DeviceQualificationRegistry,
    private val telemetrySampler: DeviceTelemetrySampler
) {

    suspend fun runQualification(
        manifest: ModelManifest,
        capabilities: DeviceCapabilities,
        contextSize: Int,
        threads: Int,
        thresholds: BenchmarkThresholds = BenchmarkThresholds(),
        inferenceProbe: BenchmarkInferenceProbe,
        connectivityProbe: ConnectivityReconnectProbe,
        concurrencyProbe: MultiRobotConcurrencyProbe,
        benchmarkPrompt: String = DEFAULT_BENCHMARK_PROMPT,
        benchmarkMaxTokens: Int = DEFAULT_BENCHMARK_MAX_TOKENS
    ): DeviceQualificationRecord {
        val deviceKey = telemetrySampler.buildDeviceKey(capabilities)
        val thermalStart = telemetrySampler.sampleThermalState()
        val batteryStart = telemetrySampler.sampleBatteryPercent()
        val boundedContext = contextSize.coerceIn(ModelSelector.MIN_CONTEXT_CAP, ModelSelector.MAX_CONTEXT_CAP)

        val preflightFailures = mutableListOf<String>()
        if (!capabilities.supportsArm64) {
            preflightFailures += "Device does not support arm64-v8a ABI"
        }
        if (capabilities.ramTier == RamTier.UNSUPPORTED_LOW_RAM || capabilities.isLowMemory) {
            preflightFailures += "Device RAM tier (${capabilities.ramTier.label}) or lowMemory flag blocks local model qualification"
        }
        if (thermalStart >= ThermalState.SEVERE) {
            preflightFailures += "Starting thermal state ($thermalStart) too high for qualification"
        }
        if (batteryStart < thresholds.minStartingBatteryPercent) {
            preflightFailures += "Starting battery ($batteryStart%) below minimum ${thresholds.minStartingBatteryPercent}%"
        }

        if (preflightFailures.isNotEmpty()) {
            val rejected = DeviceQualificationRecord(
                deviceKey = deviceKey,
                modelId = manifest.modelId,
                status = QualificationStatus.REJECTED,
                contextSize = boundedContext,
                maxSafeContextSize = ModelSelector.MIN_CONTEXT_CAP,
                modelLoadTimeMs = 0L,
                ttftMs = 0L,
                measuredTokensPerSec = 0.0,
                peakNativeRssBytes = telemetrySampler.sampleNativeRssBytes(),
                thermalStart = thermalStart,
                thermalEnd = thermalStart,
                batteryStartPercent = batteryStart,
                batteryEndPercent = batteryStart,
                bleReconnectLatencyMs = -1L,
                wifiReconnectLatencyMs = -1L,
                multiRobotConcurrencyPassed = false,
                multiRobotMaxActiveObserved = 0,
                failureReasons = preflightFailures,
                testedAtMs = telemetrySampler.nowMs()
            )
            registry.recordResult(rejected)
            return rejected
        }

        var loadTimeMs = 0L
        var loadSuccess = false
        var genResult = TimedGenerationResult(
            success = false,
            ttftMs = 0L,
            totalDurationMs = 0L,
            generatedTokens = 0,
            peakNativeRssBytes = 0L,
            errorMessage = "Not executed"
        )
        val hardFailures = mutableListOf<String>()
        val degradationReasons = mutableListOf<String>()

        try {
            val loadStartMs = telemetrySampler.nowMs()
            val loadOutcome = inferenceProbe.loadModel(manifest, boundedContext, threads)
            loadTimeMs = (telemetrySampler.nowMs() - loadStartMs).coerceAtLeast(0L)

            if (loadOutcome.isFailure) {
                hardFailures += "Model load failed: ${loadOutcome.exceptionOrNull()?.message ?: "unknown error"}"
            } else {
                loadSuccess = true
                if (loadTimeMs > thresholds.maxModelLoadTimeMs) {
                    degradationReasons += "Model load time ${loadTimeMs}ms exceeded ${thresholds.maxModelLoadTimeMs}ms"
                }
                genResult = inferenceProbe.runTimedPrompt(benchmarkPrompt, benchmarkMaxTokens)
                if (!genResult.success) {
                    hardFailures += "Inference benchmark failed: ${genResult.errorMessage ?: "unknown error"}"
                }
            }
        } finally {
            if (loadSuccess) {
                runCatching { inferenceProbe.unloadModel() }
            }
        }

        val tokensPerSec = if (genResult.success && genResult.totalDurationMs > 0L) {
            (genResult.generatedTokens * 1000.0) / genResult.totalDurationMs.toDouble()
        } else {
            0.0
        }

        val peakRss = maxOf(genResult.peakNativeRssBytes, telemetrySampler.sampleNativeRssBytes())
        val thermalEnd = telemetrySampler.sampleThermalState()
        val batteryEnd = telemetrySampler.sampleBatteryPercent()
        val batteryDrop = (batteryStart - batteryEnd).coerceAtLeast(0)

        val bleLatencyResult = connectivityProbe.measureBleReconnectLatencyMs()
        val wifiLatencyResult = connectivityProbe.measureWifiReconnectLatencyMs()
        val bleLatencyMs = bleLatencyResult.getOrElse {
            hardFailures += "BLE reconnect probe failed: ${it.message ?: "error"}"
            -1L
        }
        val wifiLatencyMs = wifiLatencyResult.getOrElse {
            hardFailures += "Wi-Fi reconnect probe failed: ${it.message ?: "error"}"
            -1L
        }

        val concurrencyResult = concurrencyProbe.verifyMultiRobotConcurrency(BuddyLimits.MAX_PAIRED_ROBOTS)

        if (genResult.success) {
            if (tokensPerSec < thresholds.minTokensPerSec) {
                degradationReasons += "Throughput ${"%.2f".format(tokensPerSec)} tok/s below ${thresholds.minTokensPerSec} tok/s"
            }
            if (genResult.ttftMs > thresholds.maxTtftMs) {
                degradationReasons += "TTFT ${genResult.ttftMs}ms exceeded ${thresholds.maxTtftMs}ms"
            }
        }
        if (peakRss > thresholds.maxPeakNativeRssBytes) {
            hardFailures += "Peak native RSS ${peakRss}B exceeded cap ${thresholds.maxPeakNativeRssBytes}B"
        }
        if (thermalEnd >= ThermalState.CRITICAL) {
            hardFailures += "Thermal reached CRITICAL during benchmark"
        } else if (thermalEnd > thresholds.maxAcceptableThermalEnd) {
            degradationReasons += "Thermal state $thermalEnd exceeded acceptable cap ${thresholds.maxAcceptableThermalEnd}"
        }
        if (batteryDrop > thresholds.maxBatteryDropPercent) {
            degradationReasons += "Battery dropped $batteryDrop% (cap ${thresholds.maxBatteryDropPercent}%)"
        }
        if (bleLatencyMs >= 0L && bleLatencyMs > thresholds.maxBleReconnectLatencyMs) {
            degradationReasons += "BLE reconnect ${bleLatencyMs}ms exceeded ${thresholds.maxBleReconnectLatencyMs}ms"
        }
        if (wifiLatencyMs >= 0L && wifiLatencyMs > thresholds.maxWifiReconnectLatencyMs) {
            degradationReasons += "Wi-Fi reconnect ${wifiLatencyMs}ms exceeded ${thresholds.maxWifiReconnectLatencyMs}ms"
        }
        if (concurrencyResult.crossRobotLeakageDetected) {
            hardFailures += "Multi-robot cross-context leakage detected"
        }
        if (concurrencyResult.maxActiveObserved > BuddyLimits.MAX_ACTIVE_LOCAL_GENERATIONS) {
            hardFailures += "Multi-robot active local generations (${concurrencyResult.maxActiveObserved}) exceeded limit (${BuddyLimits.MAX_ACTIVE_LOCAL_GENERATIONS})"
        }
        if (!concurrencyResult.passed) {
            degradationReasons += "Multi-robot concurrency check failed: ${concurrencyResult.detail ?: "unknown"}"
        }

        val status = when {
            hardFailures.isNotEmpty() -> QualificationStatus.REJECTED
            degradationReasons.isNotEmpty() -> QualificationStatus.DEGRADED
            else -> QualificationStatus.QUALIFIED
        }

        val maxSafeContext = when (status) {
            QualificationStatus.QUALIFIED -> boundedContext
            QualificationStatus.DEGRADED -> (boundedContext / 2).coerceAtLeast(ModelSelector.MIN_CONTEXT_CAP)
            QualificationStatus.REJECTED, QualificationStatus.UNTESTED -> ModelSelector.MIN_CONTEXT_CAP
        }

        val record = DeviceQualificationRecord(
            deviceKey = deviceKey,
            modelId = manifest.modelId,
            status = status,
            contextSize = boundedContext,
            maxSafeContextSize = maxSafeContext,
            modelLoadTimeMs = loadTimeMs,
            ttftMs = genResult.ttftMs,
            measuredTokensPerSec = tokensPerSec,
            peakNativeRssBytes = peakRss,
            thermalStart = thermalStart,
            thermalEnd = thermalEnd,
            batteryStartPercent = batteryStart,
            batteryEndPercent = batteryEnd,
            bleReconnectLatencyMs = bleLatencyMs,
            wifiReconnectLatencyMs = wifiLatencyMs,
            multiRobotConcurrencyPassed = concurrencyResult.passed,
            multiRobotMaxActiveObserved = concurrencyResult.maxActiveObserved,
            failureReasons = hardFailures + degradationReasons,
            testedAtMs = telemetrySampler.nowMs()
        )
        registry.recordResult(record)
        return record
    }

    companion object {
        const val DEFAULT_BENCHMARK_PROMPT = "Explain in two short sentences how Buddy Robot helps around the home."
        const val DEFAULT_BENCHMARK_MAX_TOKENS = 64
    }
}
