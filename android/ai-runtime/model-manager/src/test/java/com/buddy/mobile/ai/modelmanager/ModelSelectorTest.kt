package com.buddy.mobile.ai.modelmanager

import android.content.ComponentCallbacks2
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelSelectorTest {

    private fun sampleManifest(
        modelId: String,
        paramB: Double,
        minRamMb: Int,
        fileSizeMb: Long,
        recommendedCtx: Int,
        maxCtxCap: Int,
        commercialAllowed: Boolean = true,
        licenseId: String = "Apache-2.0"
    ) = ModelManifest(
        modelId = modelId,
        displayName = modelId,
        family = "Qwen2.5",
        parameterSizeB = paramB,
        quantization = "Q4_K_M",
        fileName = "$modelId.gguf",
        fileSizeBytes = fileSizeMb * 1024L * 1024L,
        sha256 = "a".repeat(64),
        downloadUrl = "https://cdn.buddy.example/models/$modelId.gguf",
        minRamMb = minRamMb,
        recommendedContextSize = recommendedCtx,
        maxContextCap = maxCtxCap,
        licenseId = licenseId,
        commercialAllowed = commercialAllowed,
        signatureAlgorithm = "Ed25519",
        signatureBase64 = "c2ln",
        keyId = "prod-1",
        version = "1.0.0"
    )

    private val catalogue = listOf(
        sampleManifest("qwen2.5-0.5b-q4", 0.5, 3000, 390L, 2048, 2048),
        sampleManifest("qwen2.5-1.5b-q4", 1.5, 4800, 1050L, 2048, 4096),
        sampleManifest("qwen2.5-3b-q4", 3.0, 6800, 1950L, 4096, 4096),
        sampleManifest("qwen-noncommercial", 1.5, 4000, 900L, 2048, 4096, commercialAllowed = false, licenseId = "Qwen-Research")
    )

    private fun profilerFor(
        totalRamMb: Long,
        availRamMb: Long,
        lowMem: Boolean = false,
        cores: Int = 8,
        thermal: ThermalState = ThermalState.NONE,
        storageMb: Long = 10_000L,
        abis: List<String> = listOf("arm64-v8a")
    ): AndroidDeviceCapabilityProfiler = AndroidDeviceCapabilityProfiler(
        object : SystemCapabilitySignals {
            override fun totalRamMb(): Long = totalRamMb
            override fun availableRamMb(): Long = availRamMb
            override fun isLowMemory(): Boolean = lowMem
            override fun cpuCores(): Int = cores
            override fun thermalState(): ThermalState = thermal
            override fun availableStorageMb(): Long = storageMb
            override fun supportedAbis(): List<String> = abis
        }
    )

    @Test
    fun `selects expected Qwen tier and context caps across 4GB 6GB 8GB 12GB devices`() {
        val selector = ModelSelector()

        // 4 GB -> 0.5B Q4, context capped <= 2048
        val cap4 = profilerFor(totalRamMb = 3_800L, availRamMb = 1_800L).profile()
        assertEquals(RamTier.TIER_4GB, cap4.ramTier)
        val d4 = selector.selectModel(cap4, catalogue) as ModelSelectionDecision.Selected
        assertEquals("qwen2.5-0.5b-q4", d4.manifest.modelId)
        assertTrue(d4.contextSize in 1024..2048)

        // 6 GB -> 1.5B Q4, context cap 2048
        val cap6 = profilerFor(totalRamMb = 5_700L, availRamMb = 2_800L).profile()
        assertEquals(RamTier.TIER_6GB, cap6.ramTier)
        val d6 = selector.selectModel(cap6, catalogue) as ModelSelectionDecision.Selected
        assertEquals("qwen2.5-1.5b-q4", d6.manifest.modelId)
        assertEquals(2048, d6.contextSize)

        // 8 GB without 3B benchmark qualification -> stays on 1.5B Q4
        val cap8 = profilerFor(totalRamMb = 7_600L, availRamMb = 4_000L).profile()
        assertEquals(RamTier.TIER_8GB, cap8.ramTier)
        val d8Unqualified = selector.selectModel(cap8, catalogue) as ModelSelectionDecision.Selected
        assertEquals("qwen2.5-1.5b-q4", d8Unqualified.manifest.modelId)

        // 8 GB with benchmark qualification -> unlocks 3B Q4 up to 4096
        val benchmarks = mapOf(
            "qwen2.5-3b-q4" to BenchmarkQualification("qwen2.5-3b-q4", qualified = true, measuredTokensPerSec = 14.2, maxSafeContextSize = 3072)
        )
        val d8Qualified = selector.selectModel(cap8, catalogue, benchmarks) as ModelSelectionDecision.Selected
        assertEquals("qwen2.5-3b-q4", d8Qualified.manifest.modelId)
        assertEquals(3072, d8Qualified.contextSize)

        // 12 GB+ -> 3B Q4 with 4096 context cap
        val cap12 = profilerFor(totalRamMb = 11_800L, availRamMb = 6_500L).profile()
        assertEquals(RamTier.TIER_12GB_PLUS, cap12.ramTier)
        val d12 = selector.selectModel(cap12, catalogue) as ModelSelectionDecision.Selected
        assertEquals("qwen2.5-3b-q4", d12.manifest.modelId)
        assertEquals(4096, d12.contextSize)
    }

    @Test
    fun `handles thermal throttling and onTrimMemory pressure safely`() {
        val selector = ModelSelector()
        val cap12ModerateThermal = profilerFor(
            totalRamMb = 12_000L,
            availRamMb = 6_500L,
            thermal = ThermalState.MODERATE
        ).profile()

        val moderateDecision = selector.selectModel(cap12ModerateThermal, catalogue) as ModelSelectionDecision.Selected
        assertTrue(moderateDecision.downgraded)
        assertEquals(2048, moderateDecision.contextSize)
        assertEquals(PressureAction.REDUCE_CONTEXT, selector.pressureAction.value)

        // Severe thermal steps down from 3B to smallest model and clamps context to 1024
        val cap12Severe = profilerFor(
            totalRamMb = 12_000L,
            availRamMb = 6_500L,
            thermal = ThermalState.SEVERE
        ).profile()
        val severeDecision = selector.selectModel(cap12Severe, catalogue) as ModelSelectionDecision.Selected
        assertTrue(severeDecision.downgraded)
        assertEquals("qwen2.5-0.5b-q4", severeDecision.manifest.modelId)
        assertEquals(1024, severeDecision.contextSize)

        // Critical OS trim memory blocks loading and requests immediate unload
        selector.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        assertEquals(MemoryPressureLevel.CRITICAL, selector.memoryPressure.value)
        assertEquals(PressureAction.UNLOAD_IMMEDIATELY, selector.pressureAction.value)
        val normalCap = profilerFor(totalRamMb = 12_000L, availRamMb = 6_500L).profile()
        val blocked = selector.selectModel(normalCap, catalogue)
        assertTrue(blocked is ModelSelectionDecision.Blocked)
    }

    @Test
    fun `rejects non-commercial models unless explicitly permitted and enforces download policy`() {
        val selector = ModelSelector()
        val cap6 = profilerFor(totalRamMb = 5_700L, availRamMb = 2_800L).profile()
        val nonCommercialOnly = listOf(catalogue.last())

        val blocked = selector.selectModel(cap6, nonCommercialOnly, requireCommercialLicense = true)
        assertTrue(blocked is ModelSelectionDecision.Blocked)

        val qwen05 = catalogue.first()
        assertFalse(selector.evaluateDownloadPolicy(qwen05, userConsentGranted = false, wifiOnlyEnabled = true, isUnmeteredNetwork = true, availableStorageMb = 5000).allowed)
        assertFalse(selector.evaluateDownloadPolicy(qwen05, userConsentGranted = true, wifiOnlyEnabled = true, isUnmeteredNetwork = false, availableStorageMb = 5000).allowed)
        assertFalse(selector.evaluateDownloadPolicy(qwen05, userConsentGranted = true, wifiOnlyEnabled = false, isUnmeteredNetwork = false, availableStorageMb = 100).allowed)
        assertTrue(selector.evaluateDownloadPolicy(qwen05, userConsentGranted = true, wifiOnlyEnabled = true, isUnmeteredNetwork = true, availableStorageMb = 2000).allowed)
    }
}
