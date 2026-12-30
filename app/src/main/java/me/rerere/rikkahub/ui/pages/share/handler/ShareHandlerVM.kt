package me.rerere.rikkahub.ui.pages.share.handler

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import org.koin.mp.KoinPlatform.getKoin
import kotlin.uuid.Uuid

sealed interface VaultArchiveUiState {
    data object Idle : VaultArchiveUiState
    data object Saving : VaultArchiveUiState
    data class Saved(val result: VaultArchiveResult) : VaultArchiveUiState
    data class Error(val message: String) : VaultArchiveUiState
}

class ShareHandlerVM(
    text: String,
    private val settingsStore: SettingsStore,
    private val workspaceRepository: WorkspaceRepository = getKoin().get(),
) : ViewModel() {
    val shareText = checkNotNull(text)

    val settings = settingsStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, Settings.dummy())

    val vaultTargets: StateFlow<List<VaultArchiveTarget>> = workspaceRepository.listFlow()
        .map { workspaces -> discoverVaultArchiveTargets(workspaces) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val initialCalendarDraft: ExtractedCalendarDraft = extractCalendarDraft(shareText)

    private val _archiveState = MutableStateFlow<VaultArchiveUiState>(VaultArchiveUiState.Idle)
    val archiveState: StateFlow<VaultArchiveUiState> = _archiveState.asStateFlow()

    fun resetArchiveState() {
        _archiveState.value = VaultArchiveUiState.Idle
    }

    fun archiveToVault(
        target: VaultArchiveTarget,
        folder: String,
        customTitle: String?,
        sharedFileNames: List<String>,
    ) {
        if (_archiveState.value is VaultArchiveUiState.Saving) return
        _archiveState.value = VaultArchiveUiState.Saving
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    archiveSharedContentToVault(
                        workspaceRepository = workspaceRepository,
                        target = target,
                        rawText = shareText,
                        folder = folder,
                        customTitle = customTitle,
                        sharedFileNames = sharedFileNames,
                    )
                }
                _archiveState.value = VaultArchiveUiState.Saved(result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _archiveState.value = VaultArchiveUiState.Error(
                    e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                )
            }
        }
    }

    suspend fun updateAssistant(assistantId: Uuid) {
        settingsStore.selectAssistant(assistantId)
    }

    /**
     * 选中助手并在用户显式勾选时将该助手绑定到目标笔记库所在工作区，以便进入对话后立即可用 `workspace_*` 工具。
     */
    suspend fun selectAssistantForVault(
        assistantId: Uuid,
        bindWorkspaceId: String?,
    ) {
        val parsedWorkspaceUuid = bindWorkspaceId?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        if (parsedWorkspaceUuid != null) {
            settingsStore.update { current ->
                current.copy(
                    assistantId = assistantId,
                    assistants = current.assistants.map { assistant ->
                        if (assistant.id == assistantId) {
                            assistant.copy(workspaceId = parsedWorkspaceUuid)
                        } else {
                            assistant
                        }
                    },
                )
            }
        } else {
            settingsStore.selectAssistant(assistantId)
        }
    }
}
