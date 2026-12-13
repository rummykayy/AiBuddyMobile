package com.buddy.mobile.ai.modelmanager

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Probes device RAM, CPU, thermal state, storage, and ABI capabilities for adaptive model selection.
 */
interface DeviceCapabilityProfiler {
    fun profile(): DeviceCapabilities
    fun classifyRamTier(totalRamMb: Long): RamTier
}

internal interface SystemCapabilitySignals {
    fun totalRamMb(): Long
    fun availableRamMb(): Long
    fun isLowMemory(): Boolean
    fun cpuCores(): Int
    fun thermalState(): ThermalState
    fun availableStorageMb(): Long
    fun supportedAbis(): List<String>
}

internal class AndroidSystemCapabilitySignals(
    private val context: Context
) : SystemCapabilitySignals {

    override fun totalRamMb(): Long = readMemoryInfo().totalMem / BYTES_PER_MB

    override fun availableRamMb(): Long = readMemoryInfo().availMem / BYTES_PER_MB

    override fun isLowMemory(): Boolean = readMemoryInfo().lowMemory

    override fun cpuCores(): Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)

    override fun thermalState(): ThermalState {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return ThermalState.NONE
        return when (powerManager.currentThermalStatus) {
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

    override fun availableStorageMb(): Long {
        return runCatching {
            val stat = StatFs(context.filesDir.absolutePath)
            stat.availableBytes / BYTES_PER_MB
        }.getOrDefault(0L)
    }

    override fun supportedAbis(): List<String> = Build.SUPPORTED_ABIS?.toList() ?: emptyList()

    private fun readMemoryInfo(): ActivityManager.MemoryInfo {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val info = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(info)
        return info
    }

    private companion object {
        const val BYTES_PER_MB: Long = 1024L * 1024L
    }
}

@Singleton
class AndroidDeviceCapabilityProfiler internal constructor(
    private val signals: SystemCapabilitySignals
) : DeviceCapabilityProfiler {

    @Inject
    constructor(@ApplicationContext context: Context) : this(
        signals = AndroidSystemCapabilitySignals(context)
    )

    override fun profile(): DeviceCapabilities {
        val totalRamMb = signals.totalRamMb()
        val availableRamMb = signals.availableRamMb()
        val cpuCores = signals.cpuCores()
        val recommendedThreads = computeRecommendedThreads(cpuCores)

        return DeviceCapabilities(
            totalRamMb = totalRamMb,
            availableRamMb = availableRamMb,
            isLowMemory = signals.isLowMemory(),
            cpuCores = cpuCores,
            recommendedThreads = recommendedThreads,
            thermalState = signals.thermalState(),
            availableStorageMb = signals.availableStorageMb(),
            supportedAbis = signals.supportedAbis(),
            ramTier = classifyRamTier(totalRamMb)
        )
    }

    override fun classifyRamTier(totalRamMb: Long): RamTier = when {
        totalRamMb >= RamTier.TIER_12GB_PLUS.minTotalRamMb -> RamTier.TIER_12GB_PLUS
        totalRamMb >= RamTier.TIER_8GB.minTotalRamMb -> RamTier.TIER_8GB
        totalRamMb >= RamTier.TIER_6GB.minTotalRamMb -> RamTier.TIER_6GB
        totalRamMb >= RamTier.TIER_4GB.minTotalRamMb -> RamTier.TIER_4GB
        else -> RamTier.UNSUPPORTED_LOW_RAM
    }

    private fun computeRecommendedThreads(cpuCores: Int): Int {
        // Mobile big.LITTLE SoCs perform best using up to 4 performance-core threads.
        return (cpuCores / 2).coerceIn(2, 4)
    }
}
