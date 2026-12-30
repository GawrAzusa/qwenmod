package me.rerere.rikkahub.ui.pages.extensions.workspace

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.WorkspaceStorageMount
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.service.BackgroundShellManager

class WorkspaceVM(
    private val repository: WorkspaceRepository,
    private val terminalSessionManager: WorkspaceTerminalSessionManager,
    private val backgroundShellManager: BackgroundShellManager,
) : ViewModel() {
    val workspaces = repository.listFlow()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    private val _mountError = MutableStateFlow<String?>(null)
    val mountError = _mountError.asStateFlow()

    fun dismissMountError() {
        _mountError.value = null
    }

    fun create(name: String) {
        viewModelScope.launch {
            runCatching { repository.create(name) }
        }
    }

    fun createWithVaultMount(
        name: String,
        mount: WorkspaceStorageMount,
        onCreated: (WorkspaceEntity) -> Unit = {},
    ) {
        viewModelScope.launch {
            _mountError.value = null
            var created: WorkspaceEntity? = null
            try {
                val ws = repository.create(name)
                created = ws
                repository.setStorageMounts(ws.id, listOf(mount))
                val reloaded = repository.getById(ws.id) ?: ws
                onCreated(reloaded)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                created?.let { ws ->
                    runCatching { repository.delete(ws.id) }
                }
                _mountError.value = e.message ?: "挂载 Obsidian / Markdown 笔记库失败"
            }
        }
    }

    fun rename(workspace: WorkspaceEntity, name: String) {
        viewModelScope.launch {
            runCatching { repository.rename(workspace.id, name) }
        }
    }

    fun delete(workspace: WorkspaceEntity) {
        viewModelScope.launch {
            terminalSessionManager.closeWorkspace(workspace.root)
            backgroundShellManager.killWorkspace(workspace.id)
            repository.delete(workspace.id)
        }
    }
}