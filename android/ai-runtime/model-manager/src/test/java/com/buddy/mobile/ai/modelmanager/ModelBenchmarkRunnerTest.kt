package com.buddy.mobile.ai.modelmanager

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelBenchmarkRunnerTest {

    private fun testManifest(modelId: String = "qwen2.5-3b-instruct-q4_k_m", paramB: Double = 3.0) = ModelManifest(
        modelId = modelId,
        displayName = "Qwen 2.5 3B Q4",
        family = "Qwen2.5",
        parameterSizeB = paramB,
        quantization = "Q4_K_M",
        fileName = "$modelId.gguf",
        fileSizeBytes = 1_900L * 1024L * 1024L,
        sha256 = "a".repeat(64),
        downloadUrl = "https://cdn.buddy.example/$modelId.gguf",
        minRamMb = 6800,
        recommendedContextSize = 4096,
        maxContextCap = 4096,
        licenseId = "Apache-2.0",
        commercialAllowed = true,
        signatureAlgorithm = "Ed25519",
        signatureBase64 = "c2ln",
        keyId = "k1",
        version = "1.0.0"
    )

    private fun testCapabilities(ramTier: RamTier = RamTier.TIER_8GB, totalRamMb: Long = 7_600L) = DeviceCapabilities(
        totalRamMb = totalRamMb,
        availableRamMb = 4_200L,
        isLowMemory = false,
        cpuCores = 8,
        recommendedThreads = 4,
        thermalState = ThermalState.NONE,
        availableStorageMb = 16_000L,
        supportedAbis = listOf("arm64-v8a"),
        ramTier = ramTier
    )

    private class FakeTelemetrySampler(
        private val deviceKeyValue: String = "pixel|pixel-8|arm64-v8a|8gb"
    ) : DeviceTelemetrySampler {
        var batteryCalls = 0
        var thermalCalls = 0
        var batterySequence = mutableListOf(90, 89)
        var thermalSequence = mutableListOf(ThermalState.NONE, ThermalState.LIGHT)
        var nativeRssBytes = 1_100L * 1024L * 1024L
        var clockMs = 1_000L

        override fun buildDeviceKey(capabilities: DeviceCapabilities): String = deviceKeyValue

        override fun sampleBatteryPercent(): Int {
            val idx = batteryCalls.coerceAtMost(batterySequence.lastIndex)
            batteryCalls++
            return batterySequence[idx]
        }

        override fun sampleThermalState(): ThermalState {
            val idx = thermalCalls.coerceAtMost(thermalSequence.lastIndex)
            thermalCalls++
            return thermalSequence[idx]
        }

        override fun sampleNativeRssBytes(): Long = nativeRssBytes

        override fun nowMs(): Long {
            clockMs += 250L
            return clockMs
        }
    }

    @Test
    fun `untested device model pair is strictly unsupported`() {
        val registry = DeviceQualificationRegistry()
        val deviceKey = "samsung|galaxy-s24|arm64-v8a|8gb"

        assertEquals(QualificationStatus.UNTESTED, registry.getQualificationStatus(deviceKey, "qwen2.5-3b-instruct-q4_k_m"))
        assertFalse(registry.isSupported(deviceKey, "qwen2.5-3b-instruct-q4_k_m"))
        assertTrue(registry.toBenchmarkQualificationMap(deviceKey).isEmpty())
    }

    @Test
    fun `passing benchmark qualifies device model pair and unlocks ModelSelector benchmark gate`() = runTest {
        val registry = DeviceQualificationRegistry()
        val sampler = FakeTelemetrySampler()
        val runner = ModelBenchmarkRunner(registry, sampler)
        val manifest3B = testManifest()
        val manifest15B = testManifest("qwen2.5-1.5b-instruct-q4_k_m", paramB = 1.5).copy(minRamMb = 4800, fileSizeBytes = 1000L * 1024L * 1024L)
        val caps = testCapabilities()
        var unloaded = false

        val record = runner.runQualification(
            manifest = manifest3B,
            capabilities = caps,
            contextSize = 3072,
            threads = 4,
            inferenceProbe = object : BenchmarkInferenceProbe {
                override suspend fun loadModel(manifest: ModelManifest, contextSize: Int, threads: Int) = Result.success(Unit)
                override suspend fun runTimedPrompt(prompt: String, maxTokens: Int) = TimedGenerationResult(
                    success = true,
                    ttftMs = 850L,
                    totalDurationMs = 4_000L,
                    generatedTokens = 64, // 16.0 tok/s
                    peakNativeRssBytes = 1_400L * 1024L * 1024L
                )
                override suspend fun unloadModel() {
                    unloaded = true
                }
            },
            connectivityProbe = object : ConnectivityReconnectProbe {
                override suspend fun measureBleReconnectLatencyMs() = Result.success(900L)
                override suspend fun measureWifiReconnectLatencyMs() = Result.success(450L)
            },
            concurrencyProbe = object : MultiRobotConcurrencyProbe {
                override suspend fun verifyMultiRobotConcurrency(robotCount: Int) = MultiRobotConcurrencyResult(
                    passed = true,
                    maxActiveObserved = 1,
                    crossRobotLeakageDetected = false,
                    p95LatencyMs = 1_200L
                )
            }
        )

        assertTrue(unloaded)
        assertEquals(QualificationStatus.QUALIFIED, record.status)
        assertEquals(16.0, record.measuredTokensPerSec, 0.01)
        assertEquals(3072, record.maxSafeContextSize)
        assertTrue(registry.isSupported(sampler.buildDeviceKey(caps), manifest3B.modelId))
        assertTrue(registry.exportQualificationJson().contains(manifest3B.modelId))

        // Verify ModelSelector uses registry qualification map to allow 3B at 3072 ctx on 8GB device
        val selector = ModelSelector()
        val decision = selector.selectModel(
            capabilities = caps,
            availableManifests = listOf(manifest15B, manifest3B),
            benchmarks = registry.toBenchmarkQualificationMap(sampler.buildDeviceKey(caps))
        ) as ModelSelectionDecision.Selected
        assertEquals(manifest3B.modelId, decision.manifest.modelId)
        assertEquals(3072, decision.contextSize)
    }

    @Test
    fun `thermal throttling and slow throughput degrade qualification and keep isSupported false`() = runTest {
        val registry = DeviceQualificationRegistry()
        val sampler = FakeTelemetrySampler().apply {
            thermalSequence = mutableListOf(ThermalState.LIGHT, ThermalState.SEVERE)
            batterySequence = mutableListOf(85, 78) // 7% drop > 5% cap
        }
        val runner = ModelBenchmarkRunner(registry, sampler)
        val manifest = testManifest()
        val caps = testCapabilities()

        val record = runner.runQualification(
            manifest = manifest,
            capabilities = caps,
            contextSize = 4096,
            threads = 4,
            inferenceProbe = object : BenchmarkInferenceProbe {
                override suspend fun loadModel(manifest: ModelManifest, contextSize: Int, threads: Int) = Result.success(Unit)
                override suspend fun runTimedPrompt(prompt: String, maxTokens: Int) = TimedGenerationResult(
                    success = true,
                    ttftMs = 3_100L, // > 2200ms
                    totalDurationMs = 10_000L,
                    generatedTokens = 40, // 4.0 tok/s < 8.0 tok/s
                    peakNativeRssBytes = 1_500L * 1024L * 1024L
                )
                override suspend fun unloadModel() {}
            },
            connectivityProbe = object : ConnectivityReconnectProbe {
                override suspend fun measureBleReconnectLatencyMs() = Result.success(1_200L)
                override suspend fun measureWifiReconnectLatencyMs() = Result.success(600L)
            },
            concurrencyProbe = object : MultiRobotConcurrencyProbe {
                override suspend fun verifyMultiRobotConcurrency(robotCount: Int) = MultiRobotConcurrencyResult(
                    passed = true,
                    maxActiveObserved = 1,
                    crossRobotLeakageDetected = false,
                    p95LatencyMs = 2_000L
                )
            }
        )

        assertEquals(QualificationStatus.DEGRADED, record.status)
        assertEquals(2048, record.maxSafeContextSize)
        assertFalse(registry.isSupported(record.deviceKey, manifest.modelId))
        assertTrue(record.failureReasons.any { it.contains("Throughput") })
        assertTrue(record.failureReasons.any { it.contains("Thermal state SEVERE") })
        assertTrue(record.failureReasons.any { it.contains("Battery dropped") })
    }

    @Test
    fun `excess native RSS or multi-robot leakage rejects qualification`() = runTest {
        val registry = DeviceQualificationRegistry()
        val sampler = FakeTelemetrySampler()
        val runner = ModelBenchmarkRunner(registry, sampler)
        val manifest = testManifest()
        val caps = testCapabilities()

        val record = runner.runQualification(
            manifest = manifest,
            capabilities = caps,
            contextSize = 2048,
            threads = 4,
            thresholds = BenchmarkThresholds(maxPeakNativeRssBytes = 1_200L * 1024L * 1024L),
            inferenceProbe = object : BenchmarkInferenceProbe {
                override suspend fun loadModel(manifest: ModelManifest, contextSize: Int, threads: Int) = Result.success(Unit)
                override suspend fun runTimedPrompt(prompt: String, maxTokens: Int) = TimedGenerationResult(
                    success = true,
                    ttftMs = 900L,
                    totalDurationMs = 2_000L,
                    generatedTokens = 32,
                    peakNativeRssBytes = 1_800L * 1024L * 1024L
                )
                override suspend fun unloadModel() {}
            },
            connectivityProbe = object : ConnectivityReconnectProbe {
                override suspend fun measureBleReconnectLatencyMs() = Result.success(800L)
                override suspend fun measureWifiReconnectLatencyMs() = Result.success(400L)
            },
            concurrencyProbe = object : MultiRobotConcurrencyProbe {
                override suspend fun verifyMultiRobotConcurrency(robotCount: Int) = MultiRobotConcurrencyResult(
                    passed = false,
                    maxActiveObserved = 2,
                    crossRobotLeakageDetected = true,
                    p95LatencyMs = 900L,
                    detail = "Cross-robot leak"
                )
            }
        )

        assertEquals(QualificationStatus.REJECTED, record.status)
        assertFalse(registry.isSupported(record.deviceKey, manifest.modelId))
        assertTrue(record.failureReasons.any { it.contains("Peak native RSS") })
        assertTrue(record.failureReasons.any { it.contains("Cross-context leakage", ignoreCase = true) })
        assertTrue(record.failureReasons.any { it.contains("active local generations") })
    }
}
