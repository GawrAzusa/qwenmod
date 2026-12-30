package me.rerere.rikkahub.ui.pages.extensions.skills

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.common.android.RedactedLog
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.skills.SkillFrontmatterParser
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.data.skills.SkillMetadata
import me.rerere.rikkahub.data.skills.SkillPaths

private const val DETAIL_TAG = "SkillDetailVM"
private val PREFERRED_CATEGORY_ORDER = listOf("references", "scripts", "assets", "templates")

data class SkillFile(
    val relativePath: String,
    val size: Long,
) {
    val name: String get() = relativePath.substringAfterLast('/')
}

sealed class SkillFileNode {
    data class FileNode(val skillFile: SkillFile) : SkillFileNode()
    data class DirNode(
        val name: String,
        val relativePath: String,
        val children: List<SkillFileNode>,
    ) : SkillFileNode()
}

sealed class SkillFilePreviewState {
    abstract val skillFile: SkillFile

    data class Loading(override val skillFile: SkillFile) : SkillFilePreviewState()

    data class TextContent(
        override val skillFile: SkillFile,
        val content: String,
    ) : SkillFilePreviewState()

    data class NonEditable(
        override val skillFile: SkillFile,
        val reason: String,
    ) : SkillFilePreviewState()
}

class SkillDetailVM(
    private val context: Application,
    private val skillManager: SkillManager,
) : ViewModel() {

    private val _skillState = MutableStateFlow<SkillMetadata?>(null)
    val skillState = _skillState.asStateFlow()

    private val _tree = MutableStateFlow<List<SkillFileNode>>(emptyList())
    val tree = _tree.asStateFlow()

    private val _readOnly = MutableStateFlow(false)
    val readOnly = _readOnly.asStateFlow()

    private val _updating = MutableStateFlow(false)
    val updating = _updating.asStateFlow()

    private val _previewState = MutableStateFlow<SkillFilePreviewState?>(null)
    val previewState = _previewState.asStateFlow()

    private var skillName = ""
    private var skill: SkillMetadata? = null

    fun init(name: String) {
        if (skillName == name && skill != null) return
        skillName = name
        loadFiles()
    }

    fun loadFiles() {
        viewModelScope.launch(Dispatchers.IO) {
            refreshSkillState()
        }
    }

    private fun refreshSkillState() {
        val current = skillManager.findSkill(skillName) ?: return
        this@SkillDetailVM.skill = current
        _skillState.value = current
        _readOnly.value = current.builtin

        val files = buildList {
            SkillPaths.resolveSkillFile(current.skillDir, "SKILL.md")
                ?.takeIf { it.isFile }
                ?.let { add(SkillFile("SKILL.md", it.length())) }
            for (rel in SkillPaths.listBundledFiles(current.skillDir)) {
                val resolved = SkillPaths.resolveSkillFile(current.skillDir, rel)
                    ?.takeIf { it.isFile }
                    ?: continue
                add(SkillFile(rel, resolved.length()))
            }
        }
        _tree.value = buildTree(files, prefix = "")
    }

    private fun buildTree(files: List<SkillFile>, prefix: String): List<SkillFileNode> {
        val (direct, nested) = files.partition { !it.relativePath.removePrefix(prefix).contains('/') }
        val dirs = nested
            .groupBy { it.relativePath.removePrefix(prefix).substringBefore('/') }
            .entries
            .sortedWith(
                compareBy(
                    { (dirName, _) ->
                        if (prefix.isEmpty()) {
                            val idx = PREFERRED_CATEGORY_ORDER.indexOf(dirName)
                            if (idx >= 0) idx else PREFERRED_CATEGORY_ORDER.size
                        } else {
                            0
                        }
                    },
                    { it.key },
                )
            )
            .map { (dirName, children) ->
                val dirPath = prefix + dirName
                SkillFileNode.DirNode(dirName, dirPath, buildTree(children, "$dirPath/"))
            }

        val (entryFiles, otherDirectFiles) = direct.partition { it.relativePath == "SKILL.md" }
        val entryNodes = entryFiles.map { SkillFileNode.FileNode(it) }
        val fileNodes = otherDirectFiles
            .sortedBy { it.name }
            .map { SkillFileNode.FileNode(it) }
        return entryNodes + dirs + fileNodes
    }

    fun openFile(skillFile: SkillFile) {
        val skillDir = skill?.skillDir ?: return
        _previewState.value = SkillFilePreviewState.Loading(skillFile)
        viewModelScope.launch(Dispatchers.IO) {
            val nextState = try {
                val text = SkillManager.readSkillTextFile(skillDir, skillFile.relativePath)
                SkillFilePreviewState.TextContent(skillFile, text)
            } catch (e: Exception) {
                SkillFilePreviewState.NonEditable(
                    skillFile = skillFile,
                    reason = e.message ?: "该文件为二进制资源或超过文本读取上限，无法以 UTF-8 文本打开。",
                )
            }
            _previewState.value = nextState
        }
    }

    fun dismissPreview() {
        _previewState.value = null
    }

    fun readFile(skillFile: SkillFile): String {
        val skillDir = skill?.skillDir ?: return ""
        return runCatching {
            SkillManager.readSkillTextFile(skillDir, skillFile.relativePath)
        }.getOrDefault("")
    }

    fun updateSkill(onResult: (Boolean, String) -> Unit) {
        val current = skill ?: return
        if (!current.canUpdate || _updating.value) return
        viewModelScope.launch(Dispatchers.IO) {
            _updating.value = true
            try {
                val updated = skillManager.updateSkill(current.name)
                refreshSkillState()
                withContext(Dispatchers.Main) {
                    onResult(true, "已更新技能：${updated.name}")
                }
            } catch (e: Exception) {
                RedactedLog.w(DETAIL_TAG, "Update skill failed: ${current.name}", e)
                withContext(Dispatchers.Main) {
                    val msg = e.message?.takeIf { it.isNotBlank() }
                        ?: context.getString(R.string.skills_page_unknown_error)
                    onResult(false, "更新失败：$msg")
                }
            } finally {
                _updating.value = false
            }
        }
    }

    // Returns null on success, error message on failure
    fun saveFile(relativePath: String, content: String, onResult: (String?) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            if (_readOnly.value) {
                withContext(Dispatchers.Main) {
                    onResult(context.getString(R.string.skill_detail_page_builtin_readonly))
                }
                return@launch
            }
            if (SkillPaths.isInternalMetadataPath(relativePath)) {
                withContext(Dispatchers.Main) {
                    onResult(context.getString(R.string.skill_detail_page_file_name_invalid))
                }
                return@launch
            }
            if (relativePath == "SKILL.md") {
                val frontmatter = SkillFrontmatterParser.parse(content)
                val name = frontmatter.resolveName()
                if (name != skillName) {
                    withContext(Dispatchers.Main) {
                        onResult(context.getString(R.string.skill_detail_page_name_change_error, skillName))
                    }
                    return@launch
                }
                if (frontmatter.resolveDescription().isNullOrBlank()) {
                    withContext(Dispatchers.Main) {
                        onResult(context.getString(R.string.skills_page_description_error))
                    }
                    return@launch
                }
            }
            val success = skillManager.saveSkillFile(skillName, relativePath, content)
            if (success) refreshSkillState()
            withContext(Dispatchers.Main) {
                onResult(if (success) null else context.getString(R.string.skill_detail_page_save_failed))
            }
        }
    }

    fun deleteFile(skillFile: SkillFile, onResult: (Boolean) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val success = !_readOnly.value && skillManager.deleteSkillFile(skillName, skillFile.relativePath)
            if (success) refreshSkillState()
            withContext(Dispatchers.Main) { onResult(success) }
        }
    }
}
