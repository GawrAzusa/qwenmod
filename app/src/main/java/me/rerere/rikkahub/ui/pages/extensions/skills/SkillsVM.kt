package me.rerere.rikkahub.ui.pages.extensions.skills

import android.app.Application
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.common.android.RedactedLog
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.FileUtils
import me.rerere.rikkahub.data.skills.InvalidSkillDir
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.data.skills.SkillMetadata
import me.rerere.rikkahub.data.skills.SkillValidationException

private const val TAG = "SkillsVM"

class SkillsVM(
    private val context: Application,
    private val skillManager: SkillManager,
) : ViewModel() {
    private val _skills = MutableStateFlow<List<SkillMetadata>>(emptyList())
    val skills = _skills.asStateFlow()

    private val _invalidSkillDirs = MutableStateFlow<List<InvalidSkillDir>>(emptyList())
    val invalidSkillDirs = _invalidSkillDirs.asStateFlow()

    private val _importingLocal = MutableStateFlow(false)
    val importingLocal = _importingLocal.asStateFlow()

    private val _updatingSkillNames = MutableStateFlow<Set<String>>(emptySet())
    val updatingSkillNames = _updatingSkillNames.asStateFlow()

    init {
        reload()
    }

    fun reload() {
        viewModelScope.launch(Dispatchers.IO) {
            refreshSkills()
        }
    }

    private fun refreshSkills() {
        _skills.value = skillManager.listSkills()
        _invalidSkillDirs.value = skillManager.listInvalidSkillDirs()
    }

    fun deleteInvalidSkillDir(dirName: String) {
        viewModelScope.launch(Dispatchers.IO) {
            skillManager.deleteInvalidSkillDir(dirName)
            refreshSkills()
        }
    }

    fun saveSkill(name: String, content: String, onResult: (Boolean) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val result = skillManager.saveSkill(name, content)
            refreshSkills()
            withContext(Dispatchers.Main) {
                onResult(result != null)
            }
        }
    }

    fun deleteSkill(skill: SkillMetadata) {
        viewModelScope.launch(Dispatchers.IO) {
            skillManager.deleteSkill(skill)
            refreshSkills()
        }
    }

    fun importSkillFromFile(uri: Uri, onResult: (Boolean, String) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            _importingLocal.value = true
            try {
                val fileName = FileUtils.getFileNameFromUri(context, uri).orEmpty()
                val imported = context.contentResolver.openInputStream(uri)?.use { stream ->
                    skillManager.importFromDocumentStream(
                        inputStream = stream,
                        sourceName = fileName.ifBlank { null },
                    )
                } ?: run {
                    withContext(Dispatchers.Main) {
                        onResult(false, context.getString(R.string.skills_page_import_error_read_file))
                    }
                    return@launch
                }

                refreshSkills()
                val summary = imported.joinToString { it.name }
                withContext(Dispatchers.Main) {
                    onResult(true, summary)
                }
            } catch (e: Exception) {
                RedactedLog.w(TAG, "Import skill from file failed", e)
                withContext(Dispatchers.Main) {
                    onResult(false, formatSkillActionError(e))
                }
            } finally {
                _importingLocal.value = false
            }
        }
    }

    fun importSkillFromSafTree(treeUri: Uri, onResult: (Boolean, String) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            _importingLocal.value = true
            try {
                val imported = skillManager.importFromSafTree(treeUri)
                refreshSkills()
                val summary = imported.joinToString { it.name }
                withContext(Dispatchers.Main) {
                    onResult(true, summary)
                }
            } catch (e: Exception) {
                RedactedLog.w(TAG, "Import skill from SAF folder failed", e)
                withContext(Dispatchers.Main) {
                    onResult(false, formatSkillActionError(e))
                }
            } finally {
                _importingLocal.value = false
            }
        }
    }

    fun importSkillFromGitHub(sourceUrl: String, onResult: (Boolean, String) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val imported = skillManager.importFromGitHub(sourceUrl)
                refreshSkills()
                val summary = imported.joinToString { it.name }
                withContext(Dispatchers.Main) {
                    onResult(true, summary)
                }
            } catch (e: Exception) {
                RedactedLog.w(TAG, "Import skill from URL failed", e)
                withContext(Dispatchers.Main) {
                    onResult(false, formatSkillActionError(e))
                }
            }
        }
    }

    fun updateSkill(skill: SkillMetadata, onResult: (Boolean, String) -> Unit) {
        if (!skill.canUpdate) {
            onResult(false, "该技能来源不支持一键更新")
            return
        }
        if (skill.name in _updatingSkillNames.value) return

        viewModelScope.launch(Dispatchers.IO) {
            _updatingSkillNames.update { it + skill.name }
            try {
                val updated = skillManager.updateSkill(skill.name)
                refreshSkills()
                withContext(Dispatchers.Main) {
                    onResult(true, updated.name)
                }
            } catch (e: Exception) {
                RedactedLog.w(TAG, "Update skill failed: ${skill.name}", e)
                withContext(Dispatchers.Main) {
                    onResult(false, formatSkillActionError(e))
                }
            } finally {
                _updatingSkillNames.update { it - skill.name }
            }
        }
    }

    private fun formatSkillActionError(error: Throwable): String {
        val validation = (error as? SkillValidationException)
            ?: (error.cause as? SkillValidationException)
        if (validation != null) {
            val reason = context.getString(validation.error.messageRes, *validation.error.formatArgs)
            return context.getString(R.string.skills_page_import_error_invalid_format, "SKILL.md", reason)
        }
        return error.message?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.skills_page_unknown_error)
    }
}
