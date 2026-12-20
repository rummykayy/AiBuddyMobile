package com.buddy.mobile.feature.models

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel

private val AmberContainer = Color(0xFF452707)
private val AmberOnContainer = Color(0xFFFDE68A)

@Composable
fun ModelsRoute(
    modifier: Modifier = Modifier,
    viewModel: ModelsViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsState()
    ModelsScreen(
        state = state,
        onToggleWifiOnly = viewModel::setWifiOnly,
        onToggleConsent = viewModel::setDownloadConsent,
        onDownloadAndVerify = viewModel::downloadAndVerify,
        onActivate = viewModel::activateModel,
        onRollback = viewModel::rollbackModel,
        onUnload = viewModel::unloadModel,
        onRefresh = viewModel::refresh,
        modifier = modifier
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ModelsScreen(
    state: ModelsUiState,
    onToggleWifiOnly: (Boolean) -> Unit,
    onToggleConsent: (Boolean) -> Unit,
    onDownloadAndVerify: (String) -> Unit,
    onActivate: (String) -> Unit,
    onRollback: () -> Unit,
    onUnload: () -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier
) {
    val profile = state.snapshot.deviceProfile

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            OutlinedCard(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("MAVI Local AI Models", style = MaterialTheme.typography.headlineSmall)
                        val activeName = state.snapshot.catalog.firstOrNull { it.isActive }?.displayName
                            ?: "Qwen 2.5 0.5B (Default)"
                        Text(
                            "Active: $activeName",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.tertiary
                        )
                    }
                    OutlinedButton(onClick = onRefresh, enabled = !state.isBusy) {
                        Text("Refresh")
                    }
                }
            }
        }

        if (state.isBusy) {
            item {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }

        state.statusMessage?.let { msg ->
            item {
                val isError = msg.contains("failed", ignoreCase = true) || msg.contains("unavailable", ignoreCase = true) || msg.contains("consent", ignoreCase = true)
                OutlinedCard(
                    colors = CardDefaults.outlinedCardColors(
                        containerColor = if (isError) {
                            MaterialTheme.colorScheme.errorContainer
                        } else {
                            MaterialTheme.colorScheme.primaryContainer
                        }
                    ),
                    border = BorderStroke(
                        1.dp,
                        if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        msg,
                        modifier = Modifier.padding(12.dp),
                        color = if (isError) {
                            MaterialTheme.colorScheme.onErrorContainer
                        } else {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        }
                    )
                }
            }
        }

        item {
            OutlinedCard(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Device Capability Profile",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        ModelPill(
                            text = "RAM: ${"%.1f".format(profile.totalRamGb)} GB (${profile.availableRamMb} MB free)",
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        ModelPill(
                            text = "Tier: ${profile.recommendedTier}",
                            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                            contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                        )
                        ModelPill(
                            text = "Ctx Cap: ${profile.maxContextCap}",
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        val thermalBad = profile.thermalState == "SEVERE" || profile.thermalState == "CRITICAL"
                        ModelPill(
                            text = "Thermal: ${profile.thermalState}",
                            containerColor = if (thermalBad) {
                                MaterialTheme.colorScheme.errorContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            },
                            contentColor = if (thermalBad) {
                                MaterialTheme.colorScheme.onErrorContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }

                    if (profile.lowMemoryWarning) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.errorContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                "OS low-memory pressure detected — smaller quantization or unload recommended.",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = onRollback,
                            enabled = state.snapshot.previousModelId != null && !state.isBusy
                        ) {
                            Text("Rollback Model")
                        }
                        OutlinedButton(
                            onClick = onUnload,
                            enabled = state.snapshot.activeModelId != null && !state.isBusy
                        ) {
                            Text("Unload Active")
                        }
                    }
                }
            }
        }

        item {
            OutlinedCard(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Wi-Fi only GGUF downloads", style = MaterialTheme.typography.bodyMedium)
                        Switch(checked = state.wifiOnlyDownloads, onCheckedChange = onToggleWifiOnly)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = state.consentGranted, onCheckedChange = onToggleConsent)
                        Text(
                            "I consent to download verified GGUF weights (never bundled in APK)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        items(state.snapshot.catalog, key = { it.modelId }) { model ->
            OutlinedCard(
                modifier = Modifier.fillMaxWidth(),
                border = BorderStroke(
                    if (model.isActive) 1.5.dp else 1.dp,
                    if (model.isActive) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.outlineVariant
                ),
                colors = CardDefaults.outlinedCardColors(
                    containerColor = if (model.isActive) {
                        MaterialTheme.colorScheme.surface
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
                    }
                )
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = model.displayName,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        if (model.isActive) {
                            ModelPill(
                                text = "ACTIVE",
                                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                        }
                    }
                    Text(
                        text = "${model.quantization} • ${model.sizeMb} MB • Min RAM ${model.minRamGb} GB • Max ctx ${model.maxContextTokens}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        ModelPill(
                            text = model.license,
                            containerColor = MaterialTheme.colorScheme.surfaceVariant,
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        ModelPill(
                            text = if (model.signatureVerified) "Sig: Verified" else "Sig: Pending",
                            containerColor = if (model.signatureVerified) {
                                MaterialTheme.colorScheme.tertiaryContainer
                            } else {
                                AmberContainer
                            },
                            contentColor = if (model.signatureVerified) {
                                MaterialTheme.colorScheme.onTertiaryContainer
                            } else {
                                AmberOnContainer
                            }
                        )
                        ModelPill(
                            text = if (model.sha256Verified) "SHA-256: OK" else "SHA-256: Pending",
                            containerColor = if (model.sha256Verified) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                AmberContainer
                            },
                            contentColor = if (model.sha256Verified) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                AmberOnContainer
                            }
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!model.isInstalled) {
                            Button(onClick = { onDownloadAndVerify(model.modelId) }, enabled = !state.isBusy) {
                                Text("Download & Verify")
                            }
                        } else if (!model.isActive) {
                            Button(onClick = { onActivate(model.modelId) }, enabled = !state.isBusy) {
                                Text("Activate")
                            }
                        }
                    }
                }
            }
        }

        val builtInModels = listOf(
            Triple("qwen2.5-0.5b-instruct-q4_k_m", "Qwen 2.5 0.5B Instruct (Q4_K_M)", "DEFAULT • 468 MB • 4 GB RAM • Fast baseline"),
            Triple("smollm2-360m-instruct-q4_k_m", "SmolLM2 360M Instruct (Q4_K_M)", "ULTRA-FAST • 240 MB • 3 GB RAM • Lowest latency"),
            Triple("llama-3.2-1b-instruct-q4_k_m", "Llama 3.2 1B Instruct (Q4_K_M)", "FAST • 810 MB • 4 GB RAM • Natural voice chat"),
            Triple("qwen2.5-1.5b-instruct-q4_k_m", "Qwen 2.5 1.5B Instruct (Q4_K_M)", "RECOMMENDED • 986 MB • 6 GB RAM • Smart replies"),
            Triple("qwen2.5-3b-instruct-q4_k_m", "Qwen 2.5 3B Instruct (Q4_K_M)", "PRO • 1.93 GB • 8 GB RAM • Best reasoning")
        )
        val extraModels = builtInModels.filterNot { (id, _, _) ->
            state.snapshot.catalog.any { it.modelId == id }
        }
        if (extraModels.isNotEmpty()) {
            item {
                Text(
                    text = if (state.snapshot.catalog.isEmpty()) {
                        "Available Local Models (Offline Catalogue)"
                    } else {
                        "More Faster & Smarter Local Models"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 6.dp)
                )
            }
            items(extraModels, key = { it.first }) { (id, title, meta) ->
                val isDefault = id == "qwen2.5-0.5b-instruct-q4_k_m"
                OutlinedCard(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(
                        if (isDefault) 1.5.dp else 1.dp,
                        if (isDefault) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.outlineVariant
                    )
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                            ModelPill(
                                text = when {
                                    isDefault -> "DEFAULT"
                                    id.contains("360m") -> "ULTRA-FAST"
                                    id.contains("1.5b") -> "RECOMMENDED"
                                    id.contains("1b") -> "FAST"
                                    else -> "PRO"
                                },
                                containerColor = if (isDefault || id.contains("1.5b")) {
                                    MaterialTheme.colorScheme.tertiaryContainer
                                } else {
                                    MaterialTheme.colorScheme.primaryContainer
                                },
                                contentColor = if (isDefault || id.contains("1.5b")) {
                                    MaterialTheme.colorScheme.onTertiaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                }
                            )
                        }
                        Text(meta, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { onRefresh() }, enabled = !state.isBusy) {
                                Text("Sync to Download")
                            }
                            if (isDefault) {
                                OutlinedButton(onClick = { onActivate(id) }, enabled = !state.isBusy) {
                                    Text("Use Default")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ModelPill(
    text: String,
    containerColor: Color,
    contentColor: Color
) {
    Surface(shape = RoundedCornerShape(50), color = containerColor) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = contentColor,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }
}
