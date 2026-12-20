package com.buddy.mobile.feature.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel

@Composable
fun OnboardingRoute(
    onFinished: () -> Unit = {},
    modifier: Modifier = Modifier,
    viewModel: OnboardingViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsState()

    LaunchedEffect(state.onboardingCompleted) {
        if (state.onboardingCompleted) {
            onFinished()
        }
    }

    OnboardingScreen(
        state = state,
        onAuthModeChanged = viewModel::setAuthMode,
        onEmailChanged = viewModel::onEmailChanged,
        onPasswordChanged = viewModel::onPasswordChanged,
        onDisplayNameChanged = viewModel::onDisplayNameChanged,
        onCloudAiConsentChanged = viewModel::onCloudAiConsentChanged,
        onMemorySyncConsentChanged = viewModel::onMemorySyncConsentChanged,
        onRawAudioConsentChanged = viewModel::onRawAudioUploadConsentChanged,
        onSubmitAuth = viewModel::submitAuth,
        onContinueLocalOnly = viewModel::continueLocalOnly,
        onCompleteOnboarding = viewModel::completeOnboarding,
        onSignOut = viewModel::signOut,
        modifier = modifier
    )
}

@Composable
fun OnboardingScreen(
    state: OnboardingUiState,
    onAuthModeChanged: (AuthMode) -> Unit,
    onEmailChanged: (String) -> Unit,
    onPasswordChanged: (String) -> Unit,
    onDisplayNameChanged: (String) -> Unit,
    onCloudAiConsentChanged: (Boolean) -> Unit,
    onMemorySyncConsentChanged: (Boolean) -> Unit,
    onRawAudioConsentChanged: (Boolean) -> Unit,
    onSubmitAuth: () -> Unit,
    onContinueLocalOnly: () -> Unit,
    onCompleteOnboarding: () -> Unit,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier
) {
    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer
                )
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Default.Shield, contentDescription = null)
                        Text(
                            text = "Welcome to MAVI AI",
                            style = MaterialTheme.typography.titleLarge
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Local-first privacy: your Qwen AI runs directly on your phone. " +
                            "Cloud memory sync and Gemini Live require your explicit consent.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        }

        if (state.errorMessage != null) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer
                    )
                ) {
                    Text(
                        text = state.errorMessage,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        }

        if (state.statusMessage != null) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer
                    )
                ) {
                    Text(
                        text = state.statusMessage,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Default.Lock, contentDescription = null)
                        Text(
                            text = "Account & Encrypted Credentials",
                            style = MaterialTheme.typography.titleMedium
                        )
                    }

                    if (state.isAuthenticated) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text(
                                    text = state.activeAccountEmail ?: "Signed in",
                                    style = MaterialTheme.typography.titleSmall
                                )
                                Text(
                                    text = "Tokens stored in Android Keystore vault",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            TextButton(onClick = onSignOut) {
                                Text("Sign Out")
                            }
                        }
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = state.authMode == AuthMode.SIGN_IN,
                                onClick = { onAuthModeChanged(AuthMode.SIGN_IN) },
                                label = { Text("Sign In") }
                            )
                            FilterChip(
                                selected = state.authMode == AuthMode.CREATE_ACCOUNT,
                                onClick = { onAuthModeChanged(AuthMode.CREATE_ACCOUNT) },
                                label = { Text("Create Account") }
                            )
                        }

                        if (state.authMode == AuthMode.CREATE_ACCOUNT) {
                            OutlinedTextField(
                                value = state.displayName,
                                onValueChange = onDisplayNameChanged,
                                label = { Text("Display Name") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }

                        OutlinedTextField(
                            value = state.email,
                            onValueChange = onEmailChanged,
                            label = { Text("Email") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )

                        OutlinedTextField(
                            value = state.password,
                            onValueChange = onPasswordChanged,
                            label = { Text("Password") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth()
                        )

                        Button(
                            onClick = onSubmitAuth,
                            enabled = !state.isLoading,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            if (state.isLoading) {
                                CircularProgressIndicator(
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(18.dp)
                                )
                            } else {
                                Text(
                                    if (state.authMode == AuthMode.SIGN_IN) "Sign In" else "Create Account"
                                )
                            }
                        }

                        OutlinedButton(
                            onClick = onContinueLocalOnly,
                            enabled = !state.isLoading,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Continue in Local-Only Offline Mode")
                        }
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Default.VerifiedUser, contentDescription = null)
                        Text(
                            text = "Data Safety & Explicit Consent",
                            style = MaterialTheme.typography.titleMedium
                        )
                    }

                    ConsentToggleRow(
                        title = "Cloud Memory Sync",
                        subtitle = "Sync long-term robot memories across your authorized devices.",
                        checked = state.memorySyncConsentGranted,
                        onCheckedChange = onMemorySyncConsentChanged
                    )

                    ConsentToggleRow(
                        title = "Gemini Live Cloud AI",
                        subtitle = "Allow complex queries to route through MAVI Cloud when online.",
                        checked = state.cloudAiConsentGranted,
                        onCheckedChange = onCloudAiConsentChanged
                    )

                    ConsentToggleRow(
                        title = "Raw Audio Upload (Optional)",
                        subtitle = "Disabled by default. Raw robot/phone audio stays on-device unless enabled.",
                        checked = state.rawAudioUploadConsentGranted,
                        onCheckedChange = onRawAudioConsentChanged
                    )

                    if (state.isAuthenticated || state.isOfflineLocalOnlyMode) {
                        Button(
                            onClick = onCompleteOnboarding,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Save Preferences & Continue")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ConsentToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(text = title, style = MaterialTheme.typography.titleSmall)
            Text(text = subtitle, style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
