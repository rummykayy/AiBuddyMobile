package com.buddy.mobile.feature.onboarding

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.buddy.mobile.core.database.AccountDao
import com.buddy.mobile.core.database.AccountEntity
import com.buddy.mobile.core.network.BuddyCloudApi
import com.buddy.mobile.core.network.LoginRequestDto
import com.buddy.mobile.core.network.RegisterRequestDto
import com.buddy.mobile.core.security.TokenVault
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

enum class AuthMode {
    SIGN_IN,
    CREATE_ACCOUNT
}

data class OnboardingUiState(
    val authMode: AuthMode = AuthMode.SIGN_IN,
    val email: String = "",
    val password: String = "",
    val displayName: String = "",
    val cloudAiConsentGranted: Boolean = false,
    val memorySyncConsentGranted: Boolean = false,
    val rawAudioUploadConsentGranted: Boolean = false,
    val isLoading: Boolean = false,
    val isAuthenticated: Boolean = false,
    val isOfflineLocalOnlyMode: Boolean = false,
    val activeAccountId: String? = null,
    val activeAccountEmail: String? = null,
    val onboardingCompleted: Boolean = false,
    val statusMessage: String? = null,
    val errorMessage: String? = null
)

@HiltViewModel
class OnboardingViewModel @Inject constructor(
    private val cloudApi: BuddyCloudApi,
    private val tokenVault: TokenVault,
    private val accountDao: AccountDao
) : ViewModel() {

    private val _uiState = MutableStateFlow(OnboardingUiState())
    val uiState: StateFlow<OnboardingUiState> = _uiState.asStateFlow()

    init {
        loadExistingAccount()
    }

    private fun loadExistingAccount() {
        viewModelScope.launch {
            accountDao.observeActiveAccount().collect { active ->
                val tokenAccountId = tokenVault.getActiveAccountId()
                if (active != null) {
                    val isOffline = active.accountId == LOCAL_OFFLINE_ACCOUNT_ID
                    _uiState.update {
                        it.copy(
                            isAuthenticated = !isOffline && tokenAccountId == active.accountId,
                            isOfflineLocalOnlyMode = isOffline,
                            activeAccountId = active.accountId,
                            activeAccountEmail = active.email,
                            displayName = active.displayName,
                            cloudAiConsentGranted = active.cloudAiConsentGranted,
                            memorySyncConsentGranted = active.memorySyncConsentGranted
                        )
                    }
                }
            }
        }
    }

    fun setAuthMode(mode: AuthMode) {
        _uiState.update { it.copy(authMode = mode, errorMessage = null, statusMessage = null) }
    }

    fun onEmailChanged(email: String) {
        _uiState.update { it.copy(email = email, errorMessage = null) }
    }

    fun onPasswordChanged(password: String) {
        _uiState.update { it.copy(password = password, errorMessage = null) }
    }

    fun onDisplayNameChanged(displayName: String) {
        _uiState.update { it.copy(displayName = displayName, errorMessage = null) }
    }

    fun onCloudAiConsentChanged(granted: Boolean) {
        _uiState.update { it.copy(cloudAiConsentGranted = granted) }
    }

    fun onMemorySyncConsentChanged(granted: Boolean) {
        _uiState.update { it.copy(memorySyncConsentGranted = granted) }
    }

    fun onRawAudioUploadConsentChanged(granted: Boolean) {
        _uiState.update { it.copy(rawAudioUploadConsentGranted = granted) }
    }

    fun submitAuth() {
        val current = _uiState.value
        val trimmedEmail = current.email.trim()
        if (!trimmedEmail.contains("@") || trimmedEmail.length < 3) {
            _uiState.update { it.copy(errorMessage = "Enter a valid email address.") }
            return
        }
        if (current.authMode == AuthMode.CREATE_ACCOUNT && current.password.length < 8) {
            _uiState.update { it.copy(errorMessage = "Password must be at least 8 characters.") }
            return
        }
        if (current.password.isBlank()) {
            _uiState.update { it.copy(errorMessage = "Password is required.") }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null, statusMessage = null) }
            val result = when (current.authMode) {
                AuthMode.SIGN_IN -> cloudApi.login(
                    LoginRequestDto(email = trimmedEmail, password = current.password)
                )
                AuthMode.CREATE_ACCOUNT -> cloudApi.register(
                    RegisterRequestDto(
                        email = trimmedEmail,
                        password = current.password,
                        displayName = current.displayName.trim().ifBlank { "Buddy User" }
                    )
                )
            }

            result.fold(
                onSuccess = { tokenPair ->
                    val now = System.currentTimeMillis()
                    accountDao.deactivateAll()
                    accountDao.upsertAccount(
                        AccountEntity(
                            accountId = tokenPair.account.accountId,
                            email = tokenPair.account.email,
                            displayName = tokenPair.account.displayName,
                            subscriptionTier = "local_free",
                            cloudAiConsentGranted = current.cloudAiConsentGranted,
                            memorySyncConsentGranted = current.memorySyncConsentGranted,
                            isActive = true,
                            createdAtEpochMs = now,
                            updatedAtEpochMs = now
                        )
                    )
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            isAuthenticated = true,
                            isOfflineLocalOnlyMode = false,
                            activeAccountId = tokenPair.account.accountId,
                            activeAccountEmail = tokenPair.account.email,
                            password = "",
                            statusMessage = "Signed in as ${tokenPair.account.email}"
                        )
                    }
                },
                onFailure = { error ->
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = error.message ?: "Authentication failed."
                        )
                    }
                }
            )
        }
    }

    fun continueLocalOnly() {
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            accountDao.deactivateAll()
            accountDao.upsertAccount(
                AccountEntity(
                    accountId = LOCAL_OFFLINE_ACCOUNT_ID,
                    email = "local@device.offline",
                    displayName = _uiState.value.displayName.trim().ifBlank { "Local User" },
                    subscriptionTier = "local_free",
                    cloudAiConsentGranted = false,
                    memorySyncConsentGranted = false,
                    isActive = true,
                    createdAtEpochMs = now,
                    updatedAtEpochMs = now
                )
            )
            _uiState.update {
                it.copy(
                    isAuthenticated = false,
                    isOfflineLocalOnlyMode = true,
                    activeAccountId = LOCAL_OFFLINE_ACCOUNT_ID,
                    activeAccountEmail = "local@device.offline",
                    cloudAiConsentGranted = false,
                    memorySyncConsentGranted = false,
                    rawAudioUploadConsentGranted = false,
                    onboardingCompleted = true,
                    statusMessage = "Local-only offline mode enabled."
                )
            }
        }
    }

    fun completeOnboarding() {
        val current = _uiState.value
        val accountId = current.activeAccountId ?: return
        viewModelScope.launch {
            val existing = accountDao.getAccountById(accountId)
            val now = System.currentTimeMillis()
            if (existing != null) {
                accountDao.upsertAccount(
                    existing.copy(
                        cloudAiConsentGranted = current.cloudAiConsentGranted,
                        memorySyncConsentGranted = current.memorySyncConsentGranted,
                        updatedAtEpochMs = now
                    )
                )
            }
            _uiState.update {
                it.copy(
                    onboardingCompleted = true,
                    statusMessage = "Privacy preferences saved."
                )
            }
        }
    }

    fun signOut() {
        viewModelScope.launch {
            val refresh = tokenVault.getRefreshToken()
            if (!refresh.isNullOrBlank()) {
                cloudApi.logout(refresh)
            } else {
                tokenVault.clearAuthSession()
            }
            accountDao.deactivateAll()
            _uiState.update {
                OnboardingUiState(
                    statusMessage = "Signed out."
                )
            }
        }
    }

    companion object {
        const val LOCAL_OFFLINE_ACCOUNT_ID = "local-offline"
    }
}
