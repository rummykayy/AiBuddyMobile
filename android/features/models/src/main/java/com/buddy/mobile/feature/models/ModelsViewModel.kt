package com.buddy.mobile.feature.models

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class ModelsUiState(
    val snapshot: ModelsSnapshot = ModelsSnapshot(),
    val wifiOnlyDownloads: Boolean = true,
    val consentGranted: Boolean = false,
    val isBusy: Boolean = false,
    val statusMessage: String? = null
)

@HiltViewModel
class ModelsViewModel @Inject constructor(
    private val modelsGateway: ModelsGateway
) : ViewModel() {

    private data class Controls(
        val wifiOnlyDownloads: Boolean = true,
        val consentGranted: Boolean = false,
        val isBusy: Boolean = false,
        val statusMessage: String? = null
    )

    private val controls = MutableStateFlow(Controls())

    val uiState: StateFlow<ModelsUiState> = combine(
        modelsGateway.observeSnapshot(),
        controls
    ) { snapshot, ctrl ->
        ModelsUiState(
            snapshot = snapshot,
            wifiOnlyDownloads = ctrl.wifiOnlyDownloads,
            consentGranted = ctrl.consentGranted,
            isBusy = ctrl.isBusy,
            statusMessage = ctrl.statusMessage
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = ModelsUiState()
    )

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            controls.update { it.copy(isBusy = true) }
            val res = modelsGateway.refreshProfileAndCatalog()
            controls.update {
                it.copy(
                    isBusy = false,
                    statusMessage = res.exceptionOrNull()?.message
                )
            }
        }
    }

    fun setWifiOnly(enabled: Boolean) {
        controls.update { it.copy(wifiOnlyDownloads = enabled) }
    }

    fun setDownloadConsent(granted: Boolean) {
        controls.update { it.copy(consentGranted = granted) }
    }

    fun downloadAndVerify(modelId: String) {
        if (!controls.value.consentGranted) {
            controls.update {
                it.copy(statusMessage = "Please confirm download consent before downloading GGUF weights")
            }
            return
        }
        viewModelScope.launch {
            controls.update { it.copy(isBusy = true, statusMessage = "Downloading & verifying $modelId...") }
            val res = modelsGateway.downloadAndVerifyModel(modelId, controls.value.wifiOnlyDownloads)
            controls.update {
                it.copy(
                    isBusy = false,
                    statusMessage = res.fold(
                        onSuccess = { "Verified SHA-256 & signature for $modelId" },
                        onFailure = { err -> "Download/verify failed: ${err.message}" }
                    )
                )
            }
        }
    }

    fun activateModel(modelId: String) {
        viewModelScope.launch {
            controls.update { it.copy(isBusy = true) }
            val res = modelsGateway.activateModel(modelId)
            controls.update {
                it.copy(
                    isBusy = false,
                    statusMessage = res.fold(
                        onSuccess = { "Activated $modelId" },
                        onFailure = { err -> "Activation failed: ${err.message}" }
                    )
                )
            }
        }
    }

    fun rollbackModel() {
        viewModelScope.launch {
            controls.update { it.copy(isBusy = true) }
            val res = modelsGateway.rollbackModel()
            controls.update {
                it.copy(
                    isBusy = false,
                    statusMessage = res.fold(
                        onSuccess = { "Rolled back to previous verified model" },
                        onFailure = { err -> "Rollback unavailable: ${err.message}" }
                    )
                )
            }
        }
    }

    fun unloadModel() {
        viewModelScope.launch {
            modelsGateway.unloadActiveModel()
            controls.update { it.copy(statusMessage = "Unloaded active model to free memory") }
        }
    }

    fun benchmarkModel(modelId: String) {
        viewModelScope.launch {
            controls.update { it.copy(isBusy = true, statusMessage = "Running on-device benchmark for $modelId...") }
            val res = modelsGateway.runBenchmark(modelId)
            controls.update {
                it.copy(
                    isBusy = false,
                    statusMessage = res.fold(
                        onSuccess = { summary -> summary },
                        onFailure = { err -> "Benchmark failed: ${err.message}" }
                    )
                )
            }
        }
    }
}
