package com.buddy.mobile.feature.memory

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.buddy.mobile.core.database.MemoryCategory
import com.buddy.mobile.core.database.MemoryRecord

@Composable
fun MemoryRoute(
    modifier: Modifier = Modifier,
    viewModel: MemoryViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsState()

    MemoryScreen(
        state = state,
        onSelectRobot = viewModel::selectRobot,
        onSelectCategory = viewModel::selectCategory,
        onSearchQueryChanged = viewModel::onSearchQueryChanged,
        onAddMemory = viewModel::addMemory,
        onRequestDeleteMemory = viewModel::requestDeleteMemory,
        onDismissDeleteDialog = viewModel::dismissDeleteDialog,
        onConfirmDeleteMemory = viewModel::confirmDeleteMemory,
        onRequestDeleteAll = viewModel::requestDeleteAllForRobot,
        onDismissDeleteAllDialog = viewModel::dismissDeleteAllDialog,
        onConfirmDeleteAll = viewModel::confirmDeleteAllForRobot,
        onSyncNow = viewModel::syncNow,
        modifier = modifier
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MemoryScreen(
    state: MemoryUiState,
    onSelectRobot: (String) -> Unit,
    onSelectCategory: (MemoryCategory?) -> Unit,
    onSearchQueryChanged: (String) -> Unit,
    onAddMemory: (MemoryCategory, String) -> Unit,
    onRequestDeleteMemory: (MemoryRecord) -> Unit,
    onDismissDeleteDialog: () -> Unit,
    onConfirmDeleteMemory: () -> Unit,
    onRequestDeleteAll: () -> Unit,
    onDismissDeleteAllDialog: () -> Unit,
    onConfirmDeleteAll: () -> Unit,
    onSyncNow: () -> Unit,
    modifier: Modifier = Modifier
) {
    var draftMemoryText by remember { mutableStateOf("") }
    var showCloudTab by remember { mutableStateOf(false) }

    if (state.pendingDeleteMemory != null) {
        AlertDialog(
            onDismissRequest = onDismissDeleteDialog,
            title = { Text("Delete Memory?") },
            text = {
                Text(
                    "This memory will be erased locally and marked for deletion across MAVI Cloud " +
                        "and authorized devices."
                )
            },
            confirmButton = {
                TextButton(onClick = onConfirmDeleteMemory) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissDeleteDialog) {
                    Text("Cancel")
                }
            }
        )
    }

    if (state.showDeleteAllDialog) {
        AlertDialog(
            onDismissRequest = onDismissDeleteAllDialog,
            title = { Text("Clear Robot Memories?") },
            text = {
                Text(
                    "Delete all memories stored for robot ${state.selectedRobotId.orEmpty()}? " +
                        "Other paired robots will remain untouched."
                )
            },
            confirmButton = {
                TextButton(onClick = onConfirmDeleteAll) {
                    Text("Delete All")
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissDeleteAllDialog) {
                    Text("Cancel")
                }
            }
        )
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (showCloudTab) "Cloud Memory" else "Local Robot Memory",
                                style = MaterialTheme.typography.titleLarge
                            )
                            Text(
                                text = if (showCloudTab) {
                                    "Account: ${state.accountId} • Pending sync: ${state.pendingSyncCount}"
                                } else {
                                    "On-device Room DB • Loaded before local LLM replies"
                                },
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Button(onClick = onSyncNow, enabled = !state.isSyncing) {
                            if (state.isSyncing) {
                                CircularProgressIndicator(
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(18.dp)
                                )
                            } else {
                                Icon(Icons.Default.CloudSync, contentDescription = null)
                                Spacer(modifier = Modifier.padding(horizontal = 4.dp))
                                Text("Sync")
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = !showCloudTab,
                            onClick = { showCloudTab = false },
                            label = { Text("Local Robot") }
                        )
                        FilterChip(
                            selected = showCloudTab,
                            onClick = { showCloudTab = true },
                            label = { Text("Cloud Sync") }
                        )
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
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Robot Namespace (Isolated)",
                    style = MaterialTheme.typography.titleSmall
                )
                if (state.robots.isEmpty()) {
                    Text(
                        text = "No paired robots found for this account yet.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                } else {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        state.robots.forEach { robot ->
                            FilterChip(
                                selected = state.selectedRobotId == robot.robotId,
                                onClick = { onSelectRobot(robot.robotId) },
                                label = { Text(robot.displayName) }
                            )
                        }
                    }
                }

                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = state.selectedCategory == null,
                        onClick = { onSelectCategory(null) },
                        label = { Text("All") }
                    )
                    MemoryCategory.entries.forEach { category ->
                        FilterChip(
                            selected = state.selectedCategory == category,
                            onClick = { onSelectCategory(category) },
                            label = { Text(category.name) }
                        )
                    }
                }

                OutlinedTextField(
                    value = state.searchQuery,
                    onValueChange = onSearchQueryChanged,
                    label = { Text("Search memories") },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        if (state.selectedRobotId != null) {
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "Add Long-Term Memory Fact",
                            style = MaterialTheme.typography.titleSmall
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = draftMemoryText,
                                onValueChange = { draftMemoryText = it },
                                label = { Text("Fact or preference") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            Button(
                                onClick = {
                                    if (draftMemoryText.isNotBlank()) {
                                        onAddMemory(
                                            state.selectedCategory ?: MemoryCategory.LONG_TERM,
                                            draftMemoryText
                                        )
                                        draftMemoryText = ""
                                    }
                                }
                            ) {
                                Text("Save")
                            }
                        }

                        if (state.allMemories.isNotEmpty()) {
                            OutlinedButton(
                                onClick = onRequestDeleteAll,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Default.DeleteSweep, contentDescription = null)
                                Spacer(modifier = Modifier.padding(horizontal = 4.dp))
                                Text("Clear All Memories for Selected Robot")
                            }
                        }
                    }
                }
            }
        }

        if (state.filteredMemories.isEmpty()) {
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "No memories match the current robot and filter.",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        } else {
            items(state.filteredMemories, key = { it.memoryId }) { record ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                AssistChip(
                                    onClick = {},
                                    label = { Text(record.category.name) }
                                )
                                AssistChip(
                                    onClick = {},
                                    label = { Text("v${record.version} • ${record.syncStatus.name}") }
                                )
                            }
                            IconButton(onClick = { onRequestDeleteMemory(record) }) {
                                Icon(
                                    imageVector = Icons.Default.Delete,
                                    contentDescription = "Delete memory"
                                )
                            }
                        }
                        Text(
                            text = record.content,
                            style = MaterialTheme.typography.bodyLarge
                        )
                        if (!record.sourceSummary.isNullOrBlank()) {
                            Text(
                                text = record.sourceSummary.orEmpty(),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            }
        }
    }
}
