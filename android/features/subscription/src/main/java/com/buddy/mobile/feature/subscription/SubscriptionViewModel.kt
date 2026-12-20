package com.buddy.mobile.feature.subscription

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.buddy.mobile.core.network.BuddyCloudApi
import com.buddy.mobile.core.security.TokenVault
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

enum class BuddyPlanTier(
    val wireName: String,
    val displayName: String,
    val monthlyPriceLabel: String,
    val requestsLimit: Int,
    val secondsLimit: Int,
    val description: String
) {
    LOCAL_FREE(
        wireName = "local_free",
        displayName = "Local Free",
        monthlyPriceLabel = "$0 / mo",
        requestsLimit = 0,
        secondsLimit = 0,
        description = "Unlimited on-device Qwen GGUF inference & local robot control."
    ),
    MEMORY_PLUS(
        wireName = "memory_plus",
        displayName = "Memory Plus",
        monthlyPriceLabel = "$4.99 / mo",
        requestsLimit = 60,
        secondsLimit = 300,
        description = "Multi-device encrypted memory sync + 5 min/month (60 requests) Gemini Live."
    ),
    CLOUD_PRO(
        wireName = "cloud_pro",
        displayName = "Cloud Pro",
        monthlyPriceLabel = "$14.99 / mo",
        requestsLimit = 2000,
        secondsLimit = 7200,
        description = "120 min/month (2,000 requests) Gemini Live cloud voice AI + priority cloud sync."
    );

    companion object {
        fun fromWireName(value: String): BuddyPlanTier =
            entries.firstOrNull { it.wireName.equals(value, ignoreCase = true) } ?: LOCAL_FREE
    }
}

data class SubscriptionUiState(
    val isLoading: Boolean = false,
    val isOfflineOrSignedOut: Boolean = false,
    val currentTier: BuddyPlanTier = BuddyPlanTier.LOCAL_FREE,
    val subscriptionStatus: String = "active",
    val periodStart: String = "",
    val periodEnd: String = "",
    val geminiRequestsUsed: Int = 0,
    val geminiRequestsLimit: Int = 0,
    val geminiSecondsUsed: Int = 0,
    val geminiSecondsLimit: Int = 0,
    val audioInputBytes: Long = 0L,
    val audioOutputBytes: Long = 0L,
    val quotaExceeded: Boolean = false,
    val statusMessage: String? = null,
    val errorMessage: String? = null
) {
    val requestsProgress: Float
        get() = if (geminiRequestsLimit <= 0) 0f
        else (geminiRequestsUsed.toFloat() / geminiRequestsLimit.toFloat()).coerceIn(0f, 1f)

    val secondsProgress: Float
        get() = if (geminiSecondsLimit <= 0) 0f
        else (geminiSecondsUsed.toFloat() / geminiSecondsLimit.toFloat()).coerceIn(0f, 1f)
}

@HiltViewModel
class SubscriptionViewModel @Inject constructor(
    private val cloudApi: BuddyCloudApi,
    private val tokenVault: TokenVault
) : ViewModel() {

    private val _uiState = MutableStateFlow(SubscriptionUiState())
    val uiState: StateFlow<SubscriptionUiState> = _uiState.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        if (tokenVault.getAccessToken().isNullOrBlank()) {
            _uiState.update {
                SubscriptionUiState(
                    isOfflineOrSignedOut = true,
                    currentTier = BuddyPlanTier.LOCAL_FREE,
                    statusMessage = "Running on Local-First Qwen AI (no Buddy Cloud sign-in)."
                )
            }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null, isOfflineOrSignedOut = false) }
            val usageResult = cloudApi.getUsageSummary()
            val subResult = cloudApi.getCurrentSubscription()

            usageResult.fold(
                onSuccess = { usage ->
                    val sub = subResult.getOrNull()
                    val tier = BuddyPlanTier.fromWireName(sub?.tier ?: usage.tier)
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            currentTier = tier,
                            subscriptionStatus = sub?.status ?: "active",
                            periodStart = sub?.currentPeriodStart?.ifBlank { usage.periodStart } ?: usage.periodStart,
                            periodEnd = sub?.currentPeriodEnd?.ifBlank { usage.periodEnd } ?: usage.periodEnd,
                            geminiRequestsUsed = usage.totalRequests,
                            geminiRequestsLimit = sub?.monthlyGeminiRequestsLimit ?: usage.quotaLimitRequests,
                            geminiSecondsUsed = usage.totalDurationSeconds,
                            geminiSecondsLimit = sub?.monthlyGeminiSecondsLimit ?: usage.quotaLimitSeconds,
                            audioInputBytes = usage.totalAudioInputBytes,
                            audioOutputBytes = usage.totalAudioOutputBytes,
                            quotaExceeded = usage.quotaExceeded,
                            statusMessage = null
                        )
                    }
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = err.message ?: "Unable to fetch cloud quota summary."
                        )
                    }
                }
            )
        }
    }

    fun selectPlan(tier: BuddyPlanTier) {
        if (tokenVault.getAccessToken().isNullOrBlank()) {
            _uiState.update {
                it.copy(errorMessage = "Sign in on Onboarding before switching cloud subscription plans.")
            }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null, statusMessage = null) }
            cloudApi.updateSubscriptionPlan(tier.wireName).fold(
                onSuccess = { sub ->
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            currentTier = BuddyPlanTier.fromWireName(sub.tier),
                            subscriptionStatus = sub.status,
                            geminiRequestsLimit = sub.monthlyGeminiRequestsLimit,
                            geminiSecondsLimit = sub.monthlyGeminiSecondsLimit,
                            periodStart = sub.currentPeriodStart,
                            periodEnd = sub.currentPeriodEnd,
                            statusMessage = "Updated plan to ${BuddyPlanTier.fromWireName(sub.tier).displayName}."
                        )
                    }
                    refresh()
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = err.message ?: "Failed to switch subscription plan."
                        )
                    }
                }
            )
        }
    }
}
