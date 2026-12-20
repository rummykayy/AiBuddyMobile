package com.buddy.mobile.feature.memory

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.buddy.mobile.core.database.AccountDao
import com.buddy.mobile.core.database.MemoryCategory
import com.buddy.mobile.core.database.MemoryRecord
import com.buddy.mobile.core.database.MemoryRepository
import com.buddy.mobile.core.database.MemorySyncQueuePayload
import com.buddy.mobile.core.database.RemoteMemoryChange
import com.buddy.mobile.core.database.RobotDao
import com.buddy.mobile.core.database.SyncOperation
import com.buddy.mobile.core.network.BuddyCloudApi
import com.buddy.mobile.core.network.MemorySyncMutationDto
import com.buddy.mobile.core.network.MemorySyncRequestDto
import com.buddy.mobile.core.security.TokenVault
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import java.time.Instant
import javax.inject.Inject

data class RobotFilterOption(
    val robotId: String,
    val displayName: String
)

data class MemoryUiState(
    val accountId: String = "local-offline",
    val robots: List<RobotFilterOption> = emptyList(),
    val selectedRobotId: String? = null,
    val selectedCategory: MemoryCategory? = null,
    val searchQuery: String = "",
    val allMemories: List<MemoryRecord> = emptyList(),
    val filteredMemories: List<MemoryRecord> = emptyList(),
    val pendingSyncCount: Int = 0,
    val isSyncing: Boolean = false,
    val pendingDeleteMemory: MemoryRecord? = null,
    val showDeleteAllDialog: Boolean = false,
    val statusMessage: String? = null,
    val errorMessage: String? = null
)

@HiltViewModel
class MemoryViewModel @Inject constructor(
    private val memoryRepository: MemoryRepository,
    private val robotDao: RobotDao,
    private val accountDao: AccountDao,
    private val tokenVault: TokenVault,
    private val cloudApi: BuddyCloudApi
) : ViewModel() {

    private val _uiState = MutableStateFlow(MemoryUiState())
    val uiState: StateFlow<MemoryUiState> = _uiState.asStateFlow()

    private val json = Json { ignoreUnknownKeys = true }
    private var robotsJob: Job? = null
    private var memoriesJob: Job? = null
    private var syncCountJob: Job? = null
    private var latestServerRevision: Long = 0L

    init {
        observeAccountAndRobots()
    }

    private fun observeAccountAndRobots() {
        val initialAccount = tokenVault.getActiveAccountId() ?: "local-offline"
        bindForAccount(initialAccount)

        viewModelScope.launch {
            accountDao.observeActiveAccount().collect { active ->
                val resolvedAccount = tokenVault.getActiveAccountId()
                    ?: active?.accountId
                    ?: "local-offline"
                if (resolvedAccount != _uiState.value.accountId) {
                    bindForAccount(resolvedAccount)
                }
            }
        }
    }

    private fun bindForAccount(accountId: String) {
        _uiState.update {
            it.copy(
                accountId = accountId,
                selectedRobotId = null,
                robots = emptyList(),
                allMemories = emptyList(),
                filteredMemories = emptyList()
            )
        }

        syncCountJob?.cancel()
        syncCountJob = viewModelScope.launch {
            memoryRepository.observePendingSyncCount(accountId).collect { count ->
                _uiState.update { it.copy(pendingSyncCount = count) }
            }
        }

        robotsJob?.cancel()
        robotsJob = viewModelScope.launch {
            robotDao.observeRobotsForAccount(accountId).collect { robots ->
                val options = robots.map { RobotFilterOption(it.robotId, it.name) }
                val currentSelected = _uiState.value.selectedRobotId
                val nextSelected = when {
                    currentSelected != null && options.any { it.robotId == currentSelected } -> currentSelected
                    else -> options.firstOrNull()?.robotId
                }
                _uiState.update { it.copy(robots = options) }
                if (nextSelected != null && nextSelected != currentSelected) {
                    selectRobot(nextSelected)
                } else if (nextSelected == null) {
                    memoriesJob?.cancel()
                    _uiState.update { it.copy(selectedRobotId = null, allMemories = emptyList(), filteredMemories = emptyList()) }
                }
            }
        }
    }

    fun selectRobot(robotId: String) {
        val accountId = _uiState.value.accountId
        _uiState.update { it.copy(selectedRobotId = robotId, errorMessage = null) }
        memoriesJob?.cancel()
        memoriesJob = viewModelScope.launch {
            memoryRepository.observeRobotMemories(accountId, robotId).collect { records ->
                _uiState.update { state ->
                    state.copy(
                        allMemories = records,
                        filteredMemories = applyFilters(records, state.selectedCategory, state.searchQuery)
                    )
                }
            }
        }
    }

    fun selectCategory(category: MemoryCategory?) {
        _uiState.update { state ->
            state.copy(
                selectedCategory = category,
                filteredMemories = applyFilters(state.allMemories, category, state.searchQuery)
            )
        }
    }

    fun onSearchQueryChanged(query: String) {
        _uiState.update { state ->
            state.copy(
                searchQuery = query,
                filteredMemories = applyFilters(state.allMemories, state.selectedCategory, query)
            )
        }
    }

    fun addMemory(category: MemoryCategory, content: String) {
        val state = _uiState.value
        val robotId = state.selectedRobotId
        if (robotId == null && category != MemoryCategory.USER_PREFERENCE) {
            _uiState.update { it.copy(errorMessage = "Select a paired robot before saving robot memory.") }
            return
        }
        viewModelScope.launch {
            memoryRepository.saveMemory(
                accountId = state.accountId,
                robotId = robotId,
                category = category,
                content = content.trim()
            ).fold(
                onSuccess = {
                    _uiState.update { it.copy(statusMessage = "Memory saved locally.", errorMessage = null) }
                },
                onFailure = { err ->
                    _uiState.update { it.copy(errorMessage = err.message ?: "Unable to save memory.") }
                }
            )
        }
    }

    fun requestDeleteMemory(record: MemoryRecord) {
        _uiState.update { it.copy(pendingDeleteMemory = record) }
    }

    fun dismissDeleteDialog() {
        _uiState.update { it.copy(pendingDeleteMemory = null) }
    }

    fun confirmDeleteMemory() {
        val target = _uiState.value.pendingDeleteMemory ?: return
        val accountId = _uiState.value.accountId
        viewModelScope.launch {
            memoryRepository.deleteMemory(accountId, target.robotId, target.memoryId).fold(
                onSuccess = {
                    _uiState.update {
                        it.copy(
                            pendingDeleteMemory = null,
                            statusMessage = "Memory deleted and queued for cloud propagation.",
                            errorMessage = null
                        )
                    }
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            pendingDeleteMemory = null,
                            errorMessage = err.message ?: "Failed to delete memory."
                        )
                    }
                }
            )
        }
    }

    fun requestDeleteAllForRobot() {
        _uiState.update { it.copy(showDeleteAllDialog = true) }
    }

    fun dismissDeleteAllDialog() {
        _uiState.update { it.copy(showDeleteAllDialog = false) }
    }

    fun confirmDeleteAllForRobot() {
        val state = _uiState.value
        val robotId = state.selectedRobotId ?: return
        viewModelScope.launch {
            memoryRepository.deleteAllRobotMemories(state.accountId, robotId).fold(
                onSuccess = { deletedCount ->
                    _uiState.update {
                        it.copy(
                            showDeleteAllDialog = false,
                            statusMessage = "Deleted $deletedCount memories for robot $robotId.",
                            errorMessage = null
                        )
                    }
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            showDeleteAllDialog = false,
                            errorMessage = err.message ?: "Failed to clear robot memories."
                        )
                    }
                }
            )
        }
    }

    fun syncNow() {
        val state = _uiState.value
        if (tokenVault.getAccessToken().isNullOrBlank()) {
            _uiState.update {
                it.copy(errorMessage = "Sign in on Onboarding to sync memories with Buddy Cloud.")
            }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isSyncing = true, errorMessage = null, statusMessage = null) }
            val accountId = state.accountId
            val pending = memoryRepository.getPendingSyncEvents(accountId, limit = 100)

            if (pending.isNotEmpty()) {
                val mutations = pending.mapNotNull { queueItem ->
                    runCatching {
                        val payload = json.decodeFromString<MemorySyncQueuePayload>(queueItem.payloadJson)
                        val resolvedCloudRobotId = payload.robotId?.let { localId ->
                            tokenVault.getCloudRobotId(accountId, localId) ?: localId
                        }
                        MemorySyncMutationDto(
                            mutationId = payload.eventId,
                            memoryId = payload.memoryId,
                            robotId = resolvedCloudRobotId,
                            category = payload.category,
                            content = payload.content,
                            summary = payload.sourceSummary,
                            version = payload.version,
                            updatedAt = Instant.ofEpochMilli(payload.updatedAtEpochMs).toString(),
                            deletedAt = payload.deletedAtEpochMs?.let {
                                Instant.ofEpochMilli(it).toString()
                            } ?: if (queueItem.operation == SyncOperation.DELETE.name) {
                                Instant.ofEpochMilli(payload.updatedAtEpochMs).toString()
                            } else {
                                null
                            }
                        )
                    }.getOrNull()
                }

                val syncResult = cloudApi.syncMemory(MemorySyncRequestDto(mutations))
                syncResult.fold(
                    onSuccess = { resp ->
                        latestServerRevision = maxOf(latestServerRevision, resp.latestRevision)
                        resp.applied.forEach { item ->
                            val mutId = item.mutationId
                            if (mutId != null) {
                                memoryRepository.markSyncEventCompleted(
                                    accountId = accountId,
                                    eventId = mutId,
                                    syncedMemoryVersion = item.record.version
                                )
                            }
                        }
                        resp.conflicts.forEach { conflict ->
                            conflict.mutationId?.let { mutId ->
                                memoryRepository.markSyncEventCompleted(accountId, mutId)
                            }
                            memoryRepository.applyRemoteChange(
                                accountId = accountId,
                                remote = RemoteMemoryChange(
                                    memoryId = conflict.record.memoryId,
                                    accountId = conflict.record.accountId,
                                    robotId = conflict.record.robotId,
                                    category = MemoryCategory.fromStorage(conflict.record.category),
                                    content = conflict.record.content,
                                    sourceSummary = conflict.record.summary,
                                    version = conflict.record.version,
                                    createdAtEpochMs = parseIsoOrNow(conflict.record.createdAt),
                                    updatedAtEpochMs = parseIsoOrNow(conflict.record.updatedAt),
                                    deletedAtEpochMs = conflict.record.deletedAt?.let { parseIsoOrNow(it) },
                                    isDeleted = conflict.record.deletedAt != null
                                )
                            )
                        }
                    },
                    onFailure = { err ->
                        pending.forEach { event ->
                            memoryRepository.markSyncEventFailed(
                                accountId = accountId,
                                eventId = event.eventId,
                                error = err.message ?: "Sync failed"
                            )
                        }
                        _uiState.update {
                            it.copy(
                                isSyncing = false,
                                errorMessage = err.message ?: "Memory sync failed."
                            )
                        }
                        return@launch
                    }
                )
            }

            cloudApi.getMemoryChanges(sinceRevision = latestServerRevision).fold(
                onSuccess = { changesResp ->
                    latestServerRevision = maxOf(latestServerRevision, changesResp.nextRevision)
                    changesResp.changes.forEach { item ->
                        memoryRepository.applyRemoteChange(
                            accountId = accountId,
                            remote = RemoteMemoryChange(
                                memoryId = item.memoryId,
                                accountId = item.accountId,
                                robotId = item.robotId,
                                category = MemoryCategory.fromStorage(item.category),
                                content = item.content,
                                sourceSummary = item.summary,
                                version = item.version,
                                createdAtEpochMs = parseIsoOrNow(item.createdAt),
                                updatedAtEpochMs = parseIsoOrNow(item.updatedAt),
                                deletedAtEpochMs = item.deletedAt?.let { parseIsoOrNow(it) },
                                isDeleted = item.deletedAt != null
                            )
                        )
                    }
                    _uiState.update {
                        it.copy(
                            isSyncing = false,
                            statusMessage = "Memory sync up to date (rev $latestServerRevision)."
                        )
                    }
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            isSyncing = false,
                            errorMessage = err.message ?: "Failed to pull cloud changes."
                        )
                    }
                }
            )
        }
    }

    private fun applyFilters(
        records: List<MemoryRecord>,
        category: MemoryCategory?,
        query: String
    ): List<MemoryRecord> {
        val trimmed = query.trim().lowercase()
        return records.filter { record ->
            val categoryMatch = category == null || record.category == category
            val queryMatch = trimmed.isEmpty() ||
                record.content.lowercase().contains(trimmed) ||
                (record.sourceSummary?.lowercase()?.contains(trimmed) == true)
            categoryMatch && queryMatch
        }
    }

    private fun parseIsoOrNow(iso: String): Long =
        runCatching { Instant.parse(iso).toEpochMilli() }.getOrElse { System.currentTimeMillis() }
}
