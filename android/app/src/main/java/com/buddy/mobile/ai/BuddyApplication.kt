package com.buddy.mobile.ai

import android.app.Application
import com.buddy.mobile.ai.modelmanager.ModelSelector
import com.buddy.mobile.core.common.BuddyTraceBus
import com.buddy.mobile.core.common.TraceCategory
import com.buddy.mobile.core.common.TraceLevel
import com.buddy.mobile.feature.models.ModelsGateway
import com.buddy.mobile.feature.settings.SettingsRepository
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Application entry point for Buddy Mobile AI.
 * Registers [ModelSelector] as a [android.content.ComponentCallbacks2] listener for OS memory pressure.
 */
@HiltAndroidApp
class BuddyApplication : Application() {

    @Inject
    lateinit var modelSelector: ModelSelector

    @Inject
    lateinit var robotAudioBridge: RobotAudioBridge

    @Inject
    lateinit var traceStreamer: BuddyTraceStreamer

    @Inject
    lateinit var modelsGateway: ModelsGateway

    @Inject
    lateinit var settingsRepository: SettingsRepository

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        registerComponentCallbacks(modelSelector)
        if (BuildConfig.DEBUG) {
            settingsRepository.update {
                it.copy(
                    enableLaptopTraceStream = true,
                    allowDevPlaintextWs = true
                )
            }
            traceStreamer.start()
        }
        robotAudioBridge.start()
        BuddyTraceBus.record(
            category = TraceCategory.SYSTEM,
            title = "Buddy Mobile AI initialized",
            detail = "Audio bridge started (debugTrace=${BuildConfig.DEBUG})"
        )
        autoActivateInstalledModel()
    }

    private fun autoActivateInstalledModel() {
        appScope.launch {
            runCatching {
                modelsGateway.refreshProfileAndCatalog()
                val snapshot = modelsGateway.observeSnapshot().first()
                if (snapshot.activeModelId == null) {
                    val candidate = snapshot.catalog.firstOrNull { it.isInstalled && it.sha256Verified }
                    if (candidate != null) {
                        val res = modelsGateway.activateModel(candidate.modelId)
                        res.fold(
                            onSuccess = {
                                BuddyTraceBus.record(
                                    category = TraceCategory.AI_WEB,
                                    title = "Auto-loaded local LLM",
                                    detail = "${candidate.displayName} (${candidate.quantization})"
                                )
                            },
                            onFailure = { err ->
                                BuddyTraceBus.record(
                                    category = TraceCategory.AI_WEB,
                                    title = "Auto-load GGUF failed",
                                    detail = err.message ?: "unknown",
                                    level = TraceLevel.WARN
                                )
                            }
                        )
                    }
                }
            }
        }
    }
}
