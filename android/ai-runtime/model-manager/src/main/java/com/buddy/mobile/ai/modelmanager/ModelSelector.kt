package com.buddy.mobile.ai.modelmanager

import android.content.ComponentCallbacks2
import android.content.res.Configuration
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

sealed interface ModelSelectionDecision {
    data class Selected(
        val manifest: ModelManifest,
        val contextSize: Int,
        val threads: Int,
        val downgraded: Boolean = false,
        val reason: String? = null
    ) : ModelSelectionDecision

    data class Blocked(
        val reason: String,
        val pressureAction: PressureAction
    ) : ModelSelectionDecision
}

data class DownloadPolicyDecision(
    val allowed: Boolean,
    val reason: String? = null
)

/**
 * Selects the optimal Qwen GGUF model and bounded context window (1024–4096) based on device
 * RAM tier, per-device benchmark qualification, thermal status, and OS `onTrimMemory` pressure.
 */
@Singleton
class ModelSelector @Inject constructor() : ComponentCallbacks2 {

    private val _memoryPressure = MutableStateFlow(MemoryPressureLevel.NORMAL)
    val memoryPressure: StateFlow<MemoryPressureLevel> = _memoryPressure.asStateFlow()

    private val _pressureAction = MutableStateFlow(PressureAction.NONE)
    val pressureAction: StateFlow<PressureAction> = _pressureAction.asStateFlow()

    fun selectModel(
        capabilities: DeviceCapabilities,
        availableManifests: List<ModelManifest>,
        benchmarks: Map<String, BenchmarkQualification> = emptyMap(),
        requireCommercialLicense: Boolean = true
    ): ModelSelectionDecision {
        if (!capabilities.supportsArm64) {
            return ModelSelectionDecision.Blocked(
                reason = "Device lacks required arm64-v8a ABI for llama.cpp inference",
                pressureAction = PressureAction.NONE
            )
        }

        if (capabilities.ramTier == RamTier.UNSUPPORTED_LOW_RAM) {
            return ModelSelectionDecision.Blocked(
                reason = "Device RAM (${capabilities.totalRamMb} MB) below 4 GB minimum tier",
                pressureAction = PressureAction.UNLOAD_IMMEDIATELY
            )
        }

        val currentPressure = _memoryPressure.value
        if (capabilities.isLowMemory ||
            currentPressure == MemoryPressureLevel.CRITICAL ||
            capabilities.thermalState == ThermalState.CRITICAL
        ) {
            _pressureAction.value = PressureAction.UNLOAD_IMMEDIATELY
            return ModelSelectionDecision.Blocked(
                reason = "Critical memory or thermal pressure active",
                pressureAction = PressureAction.UNLOAD_IMMEDIATELY
            )
        }

        val licensedManifests = availableManifests.filter { manifest ->
            (!requireCommercialLicense || manifest.commercialAllowed) &&
                manifest.family.contains("Qwen", ignoreCase = true) &&
                manifest.minRamMb <= capabilities.totalRamMb
        }

        if (licensedManifests.isEmpty()) {
            return ModelSelectionDecision.Blocked(
                reason = "No commercially licensed Qwen GGUF models match device RAM tier ${capabilities.ramTier.label}",
                pressureAction = PressureAction.NONE
            )
        }

        val maxParamBillions = maxParameterSizeForTier(
            tier = capabilities.ramTier,
            manifests = licensedManifests,
            benchmarks = benchmarks
        )

        val severePressure = capabilities.thermalState == ThermalState.SEVERE ||
            currentPressure == MemoryPressureLevel.HIGH
        val moderatePressure = capabilities.thermalState == ThermalState.MODERATE ||
            currentPressure == MemoryPressureLevel.MODERATE

        val tierCandidates = licensedManifests
            .filter { it.parameterSizeB <= maxParamBillions }
            .filter { fitsAvailableRam(it, capabilities.availableRamMb) }
            .sortedByDescending { it.parameterSizeB }

        if (tierCandidates.isEmpty()) {
            return ModelSelectionDecision.Blocked(
                reason = "Insufficient available RAM (${capabilities.availableRamMb} MB) for any candidate model",
                pressureAction = PressureAction.UNLOAD_INACTIVE_MODEL
            )
        }

        val chosen = if (severePressure && tierCandidates.size > 1) {
            // Step down to smallest model under severe thermal or high memory pressure.
            tierCandidates.last()
        } else {
            tierCandidates.first()
        }

        val benchmark = benchmarks[chosen.modelId]
        var contextSize = minOf(
            chosen.recommendedContextSize,
            chosen.maxContextCap,
            capabilities.ramTier.maxContextCap
        )
        if (benchmark != null && benchmark.maxSafeContextSize > 0) {
            contextSize = minOf(contextSize, benchmark.maxSafeContextSize)
        }

        var threads = capabilities.recommendedThreads
        var downgraded = false
        var reason: String? = null

        if (severePressure) {
            contextSize = MIN_CONTEXT_CAP
            threads = minOf(threads, 2).coerceAtLeast(1)
            downgraded = true
            reason = "Reduced context to $MIN_CONTEXT_CAP and stepped down model due to high memory/thermal pressure"
            _pressureAction.value = PressureAction.REDUCE_CONTEXT
        } else if (moderatePressure) {
            contextSize = (contextSize / 2).coerceAtLeast(MIN_CONTEXT_CAP)
            threads = (threads - 1).coerceAtLeast(2)
            downgraded = true
            reason = "Halved context window to $contextSize due to moderate thermal/memory pressure"
            _pressureAction.value = PressureAction.REDUCE_CONTEXT
        } else {
            _pressureAction.value = PressureAction.NONE
        }

        val boundedContext = contextSize.coerceIn(MIN_CONTEXT_CAP, MAX_CONTEXT_CAP)
        return ModelSelectionDecision.Selected(
            manifest = chosen,
            contextSize = boundedContext,
            threads = threads.coerceAtLeast(1),
            downgraded = downgraded,
            reason = reason
        )
    }

    fun evaluateDownloadPolicy(
        manifest: ModelManifest,
        userConsentGranted: Boolean,
        wifiOnlyEnabled: Boolean,
        isUnmeteredNetwork: Boolean,
        availableStorageMb: Long
    ): DownloadPolicyDecision {
        if (!userConsentGranted) {
            return DownloadPolicyDecision(false, "Explicit customer consent required before model download")
        }
        if (wifiOnlyEnabled && !isUnmeteredNetwork) {
            return DownloadPolicyDecision(false, "Wi-Fi-only download preference active on metered network")
        }
        val requiredMb = ((manifest.fileSizeBytes * 1.2) / (1024.0 * 1024.0)).toLong().coerceAtLeast(1L)
        if (availableStorageMb < requiredMb) {
            return DownloadPolicyDecision(
                false,
                "Insufficient storage: need ${requiredMb}MB, available ${availableStorageMb}MB"
            )
        }
        return DownloadPolicyDecision(true)
    }

    fun onThermalStatusChanged(thermalState: ThermalState) {
        when (thermalState) {
            ThermalState.NONE, ThermalState.LIGHT -> {
                if (_memoryPressure.value == MemoryPressureLevel.NORMAL) {
                    _pressureAction.value = PressureAction.NONE
                }
            }
            ThermalState.MODERATE -> _pressureAction.value = PressureAction.REDUCE_CONTEXT
            ThermalState.SEVERE -> _pressureAction.value = PressureAction.UNLOAD_INACTIVE_MODEL
            ThermalState.CRITICAL -> _pressureAction.value = PressureAction.UNLOAD_IMMEDIATELY
        }
    }

    override fun onTrimMemory(level: Int) {
        val pressure = when {
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> MemoryPressureLevel.CRITICAL
            level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> MemoryPressureLevel.HIGH
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
                level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> MemoryPressureLevel.MODERATE
            else -> MemoryPressureLevel.NORMAL
        }
        _memoryPressure.value = pressure
        _pressureAction.value = when (pressure) {
            MemoryPressureLevel.NORMAL -> PressureAction.NONE
            MemoryPressureLevel.MODERATE -> PressureAction.REDUCE_CONTEXT
            MemoryPressureLevel.HIGH -> PressureAction.UNLOAD_INACTIVE_MODEL
            MemoryPressureLevel.CRITICAL -> PressureAction.UNLOAD_IMMEDIATELY
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) = Unit

    @Deprecated("Deprecated in ComponentCallbacks; maps to CRITICAL memory pressure")
    override fun onLowMemory() {
        _memoryPressure.value = MemoryPressureLevel.CRITICAL
        _pressureAction.value = PressureAction.UNLOAD_IMMEDIATELY
    }

    fun resetPressureForTesting() {
        _memoryPressure.value = MemoryPressureLevel.NORMAL
        _pressureAction.value = PressureAction.NONE
    }

    private fun maxParameterSizeForTier(
        tier: RamTier,
        manifests: List<ModelManifest>,
        benchmarks: Map<String, BenchmarkQualification>
    ): Double = when (tier) {
        RamTier.UNSUPPORTED_LOW_RAM -> 0.0
        RamTier.TIER_4GB -> 0.6
        RamTier.TIER_6GB -> 1.6
        RamTier.TIER_8GB -> {
            val hasQualified3B = manifests.any {
                it.parameterSizeB > 1.8 &&
                    it.parameterSizeB <= 3.2 &&
                    benchmarks[it.modelId]?.qualified == true
            }
            if (hasQualified3B) 3.2 else 1.6
        }
        RamTier.TIER_12GB_PLUS -> 3.2
    }

    private fun fitsAvailableRam(manifest: ModelManifest, availableRamMb: Long): Boolean {
        val estimatedFootprintMb = ((manifest.fileSizeBytes * 1.25) / (1024.0 * 1024.0)).toLong()
        return availableRamMb >= estimatedFootprintMb
    }

    companion object {
        const val MIN_CONTEXT_CAP: Int = 1024
        const val MAX_CONTEXT_CAP: Int = 4096
    }
}
