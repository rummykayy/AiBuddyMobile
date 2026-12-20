package com.buddy.mobile.feature.subscription

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel

@Composable
fun SubscriptionRoute(
    modifier: Modifier = Modifier,
    viewModel: SubscriptionViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsState()

    SubscriptionScreen(
        state = state,
        onRefresh = viewModel::refresh,
        onSelectPlan = viewModel::selectPlan,
        modifier = modifier
    )
}

@Composable
fun SubscriptionScreen(
    state: SubscriptionUiState,
    onRefresh: () -> Unit,
    onSelectPlan: (BuddyPlanTier) -> Unit,
    modifier: Modifier = Modifier
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer
                )
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Plan & Cloud Quota",
                            style = MaterialTheme.typography.titleLarge
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "${state.currentTier.displayName} (${state.currentTier.monthlyPriceLabel})",
                            style = MaterialTheme.typography.titleSmall
                        )
                        if (state.periodEnd.isNotBlank()) {
                            Text(
                                text = "Cycle ends: ${state.periodEnd.take(10)}",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                    IconButton(onClick = onRefresh, enabled = !state.isLoading) {
                        if (state.isLoading) {
                            CircularProgressIndicator(
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(20.dp)
                            )
                        } else {
                            Icon(Icons.Default.Refresh, contentDescription = "Refresh quota")
                        }
                    }
                }
            }
        }

        if (state.errorMessage != null) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
                ) {
                    Text(
                        text = state.errorMessage,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        }

        if (state.statusMessage != null) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
                ) {
                    Text(
                        text = state.statusMessage,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(Icons.Default.CheckCircle, contentDescription = null)
                    Column {
                        Text(
                            text = "On-Device Local Qwen AI: Unlimited",
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            text = "Local voice/text chat and robot safety controls never consume cloud quota.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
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
                        Icon(Icons.Default.Cloud, contentDescription = null)
                        Text(
                            text = "Gemini Live Cloud Usage",
                            style = MaterialTheme.typography.titleMedium
                        )
                    }

                    if (state.quotaExceeded) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                Icons.Default.Warning,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error
                            )
                            Text(
                                text = "Cloud quota exhausted — routing automatically falls back to local Qwen AI.",
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }

                    Text(
                        text = "Cloud Voice Seconds: ${state.geminiSecondsUsed} / ${state.geminiSecondsLimit} s",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    LinearProgressIndicator(
                        progress = { state.secondsProgress },
                        modifier = Modifier.fillMaxWidth()
                    )

                    Text(
                        text = "Cloud Requests: ${state.geminiRequestsUsed} / ${state.geminiRequestsLimit}",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    LinearProgressIndicator(
                        progress = { state.requestsProgress },
                        modifier = Modifier.fillMaxWidth()
                    )

                    Text(
                        text = "Audio Metered: ${state.audioInputBytes / 1024} KB in • ${state.audioOutputBytes / 1024} KB out",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }

        items(BuddyPlanTier.entries) { tier ->
            val isCurrent = state.currentTier == tier
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${tier.displayName} — ${tier.monthlyPriceLabel}",
                            style = MaterialTheme.typography.titleMedium
                        )
                        if (isCurrent) {
                            AssistChip(onClick = {}, label = { Text("Active") })
                        }
                    }
                    Text(text = tier.description, style = MaterialTheme.typography.bodySmall)
                    if (!isCurrent) {
                        if (tier == BuddyPlanTier.CLOUD_PRO) {
                            Button(
                                onClick = { onSelectPlan(tier) },
                                enabled = !state.isLoading && !state.isOfflineOrSignedOut
                            ) {
                                Text("Upgrade to ${tier.displayName}")
                            }
                        } else {
                            OutlinedButton(
                                onClick = { onSelectPlan(tier) },
                                enabled = !state.isLoading && !state.isOfflineOrSignedOut
                            ) {
                                Text("Switch to ${tier.displayName}")
                            }
                        }
                    }
                }
            }
        }
    }
}
