package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.skills.SkillFrontmatterParser
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.data.skills.SkillMetadata
import me.rerere.rikkahub.data.skills.SkillPackageImporter
import me.rerere.rikkahub.data.skills.SkillPackageQuotaException
import me.rerere.rikkahub.data.skills.SkillPackageSecurityException
import me.rerere.rikkahub.data.skills.SkillPaths
import me.rerere.rikkahub.data.skills.SkillValidator
import me.rerere.workspace.SafeDelete
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap

// 与 Agent Skills 规范的 description 上限一致
private const val MAX_SKILL_DESCRIPTION_LENGTH = 1024
private val BUNDLED_CATEGORIES = listOf("references", "scripts", "assets", "templates")

/**
 * 当会话绑定了本地 Workspace 时，按需将技能包（`SKILL.md` 与 `references/`、`scripts/`、`assets/`、`templates/` 等附属文件）
 * 暂存至 `<workspace>/.skills/<skillSlug>/`，并返回工作区内可见的目录路径（未启用本地工作区时返回 `null`）。
 */
fun interface SkillWorkspaceBridge {
    suspend fun stageSkill(skill: SkillMetadata): String?
}

/**
 * 本地宿主机目录桥接器：安全校验路径、符号链接与大小/数量配额后，将技能包原子同步到
 * `<workspaceHostRoot>/.skills/<skillSlug>/`，并对 `scripts/` 及 `#!` 脚本恢复可执行权限。
 */
class LocalSkillWorkspaceBridge(
    private val workspaceVisibleSkillsRoot: String = ".skills",
    private val workspaceHostRootProvider: suspend () -> File?,
) : SkillWorkspaceBridge {
    companion object {
        private val stagingLocks = ConcurrentHashMap<String, Mutex>()
    }

    override suspend fun stageSkill(skill: SkillMetadata): String? {
        val hostRoot = workspaceHostRootProvider() ?: return null
        if (SkillPaths.isSymbolicLinkSafe(hostRoot.toPath())) {
            throw SkillPackageSecurityException("Refusing to stage skill into symbolic-link workspace root")
        }
        if (!hostRoot.exists() && !hostRoot.mkdirs()) {
            error("Failed to create workspace root directory: ${hostRoot.path}")
        }
        require(hostRoot.isDirectory) { "Workspace root is not a directory: ${hostRoot.path}" }

        val canonicalWorkspaceRoot = hostRoot.canonicalFile
        val safeSlug = SkillValidator.normalizeSlug(skill.name)
            ?: throw SkillPackageSecurityException("Cannot stage skill with invalid directory slug: '${skill.name}'")

        val skillsContainer = File(canonicalWorkspaceRoot, ".skills")
        if (SkillPaths.isSymbolicLinkSafe(skillsContainer.toPath())) {
            throw SkillPackageSecurityException("Refusing to stage skill into symbolic-link .skills directory")
        }
        if (!skillsContainer.exists() && !skillsContainer.mkdirs()) {
            error("Failed to create .skills container in workspace")
        }
        require(skillsContainer.isDirectory) { "Workspace .skills path is not a directory" }

        if (SkillPaths.isSymbolicLinkSafe(skill.skillDir.toPath())) {
            throw SkillPackageSecurityException("Refusing to stage symbolic-link skill directory: '${skill.name}'")
        }

        val targetDir = SkillPaths.resolveSkillDir(skillsContainer, safeSlug)
            ?: throw SkillPackageSecurityException("Invalid target skill staging path for '$safeSlug'")
        val lock = stagingLocks.computeIfAbsent(targetDir.absolutePath) { Mutex() }

        lock.withLock {
            if (targetDir.exists() && SkillPaths.isSymbolicLinkSafe(targetDir.toPath())) {
                throw SkillPackageSecurityException("Target workspace skill directory is a symbolic link: '$safeSlug'")
            }

            val skillMdFile = SkillPaths.resolveSkillFile(skill.skillDir, "SKILL.md")
                ?.takeIf { it.isFile }
                ?: error("Skill '${skill.name}' is missing SKILL.md")

            val bundledPaths = SkillPaths.listBundledFiles(skill.skillDir)
            if (1 + bundledPaths.size > SkillPackageImporter.MAX_FILE_COUNT) {
                throw SkillPackageQuotaException(
                    "Skill '${skill.name}' exceeds maximum file count (${SkillPackageImporter.MAX_FILE_COUNT})"
                )
            }

            val stagingDir = File(skillsContainer, ".staging-$safeSlug-${System.nanoTime()}.tmp")
            if (!stagingDir.mkdirs()) {
                error("Failed to create temporary staging directory for skill '${skill.name}'")
            }

            try {
                var totalBytes = 0L
                val allRelativePaths = buildList(1 + bundledPaths.size) {
                    add("SKILL.md")
                    addAll(bundledPaths)
                }

                for (relPath in allRelativePaths) {
                    if (SkillPaths.isInternalMetadataPath(relPath)) continue
                    val srcFile = if (relPath == "SKILL.md") {
                        skillMdFile
                    } else {
                        SkillPaths.resolveSkillFile(skill.skillDir, relPath)?.takeIf { it.isFile }
                            ?: throw SkillPackageSecurityException("Unsafe or missing bundled file '$relPath'")
                    }
                    val bytes = readBoundedSkillBytes(srcFile, relPath)
                    totalBytes += bytes.size
                    if (totalBytes > SkillPackageImporter.MAX_TOTAL_PACKAGE_BYTES) {
                        throw SkillPackageQuotaException(
                            "Skill '${skill.name}' exceeds maximum total size (${SkillPackageImporter.MAX_TOTAL_PACKAGE_BYTES} bytes)"
                        )
                    }

                    val dstFile = SkillPaths.resolveSkillFile(stagingDir, relPath)
                        ?: throw SkillPackageSecurityException("Invalid staging destination path '$relPath'")
                    val parent = dstFile.parentFile
                        ?: error("Missing parent directory for '$relPath'")
                    if (!parent.exists() && !parent.mkdirs()) {
                        error("Failed to create staging subdirectory: ${parent.path}")
                    }
                    dstFile.writeBytes(bytes)
                    if (relPath.startsWith("scripts/") || startsWithShebang(bytes)) {
                        dstFile.setExecutable(true, false)
                    }
                }

                if (targetDir.exists() && !SafeDelete.deleteTree(targetDir)) {
                    error("Failed to replace previous staged skill directory: ${targetDir.path}")
                }
                if (!stagingDir.renameTo(targetDir)) {
                    error("Failed to commit staged skill directory: ${targetDir.path}")
                }
            } finally {
                if (stagingDir.exists()) {
                    SafeDelete.deleteTree(stagingDir)
                }
            }
        }

        val prefix = workspaceVisibleSkillsRoot.trimEnd('/').ifEmpty { ".skills" }
        return "$prefix/$safeSlug"
    }

    private fun readBoundedSkillBytes(file: File, relPath: String): ByteArray {
        val maxSingle = SkillPackageImporter.MAX_SINGLE_FILE_BYTES
        if (file.length() > maxSingle) {
            throw SkillPackageQuotaException(
                "Bundled file '$relPath' exceeds maximum file size ($maxSingle bytes)"
            )
        }
        return file.inputStream().use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8 * 1024)
            var total = 0L
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                total += read
                if (total > maxSingle) {
                    throw SkillPackageQuotaException(
                        "Bundled file '$relPath' exceeds maximum file size ($maxSingle bytes)"
                    )
                }
                out.write(buf, 0, read)
            }
            out.toByteArray()
        }
    }

    private fun startsWithShebang(bytes: ByteArray): Boolean =
        bytes.size >= 2 && bytes[0] == '#'.code.toByte() && bytes[1] == '!'.code.toByte()
}

fun createSkillTools(
    enabledSkills: Set<String>,
    allSkills: List<SkillMetadata>,
    skillWorkspaceBridge: SkillWorkspaceBridge? = null,
): List<Tool> {
    val available = allSkills.filter { it.name in enabledSkills }
    if (available.isEmpty()) return emptyList()

    return listOf(
        Tool(
            name = "use_skill",
            description = """
                Load and apply a skill to get specialized instructions or bundled resources.
                Call this tool when the user's request matches one of the available skills.
            """.trimIndent(),
            systemPrompt = { _, _ ->
                buildString {
                    appendLine("**Skills**")
                    appendLine("You have access to the following skills. Use the `use_skill` tool to load a skill's instructions when the user's request matches.")
                    appendLine("<available_skills>")
                    available.forEach { skill ->
                        appendLine("  <skill>")
                        // 技能可能来自第三方导入，转义并限长，防止 name/description 闭合标签注入任意系统提示
                        appendLine("    <name>${skill.name.escapeXml()}</name>")
                        appendLine("    <description>${skill.description.take(MAX_SKILL_DESCRIPTION_LENGTH).escapeXml()}</description>")
                        appendLine("  </skill>")
                    }
                    append("</available_skills>")
                    appendLine()
                }
            },
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("name", buildJsonObject {
                            put("type", "string")
                            put("description", "The name of the skill to use")
                        })
                        put("path", buildJsonObject {
                            put("type", "string")
                            put(
                                "description",
                                "Optional relative path to a bundled text file inside the skill directory (e.g. 'references/guide.md', 'scripts/run.sh', 'templates/config.yaml'). Omit to read SKILL.md and its bundled file inventory. Only use paths listed in <skill_bundled_files> or linked in SKILL.md."
                            )
                        })
                    },
                    required = listOf("name")
                )
            },
            execute = {
                val name = it.jsonObject["name"]?.jsonPrimitive?.content
                    ?: error("name is required")
                // 模型可能照抄系统提示中转义后的名称，两种形式都接受
                val skill = available.firstOrNull { candidate ->
                    candidate.name == name || candidate.name.escapeXml() == name
                } ?: error("Skill '$name' is not available. Available skills: ${available.joinToString { s -> s.name }}")

                val rawPath = it.jsonObject["path"]?.jsonPrimitive?.content
                val stagedWorkspacePath = skillWorkspaceBridge?.stageSkill(skill)

                val content = if (rawPath.isNullOrBlank()) {
                    val rawSkillMd = SkillManager.readSkillTextFile(skill.skillDir, "SKILL.md")
                    val body = SkillFrontmatterParser.extractBody(rawSkillMd)
                    val bundledFiles = SkillPaths.listBundledFiles(skill.skillDir)
                    formatSkillInstructionsWithInventory(
                        body = body,
                        bundledFiles = bundledFiles,
                        stagedWorkspacePath = stagedWorkspacePath,
                    )
                } else {
                    SkillManager.readSkillTextFile(skill.skillDir, rawPath.trim())
                }
                listOf(UIMessagePart.Text(content))
            }
        )
    )
}

private fun formatSkillInstructionsWithInventory(
    body: String,
    bundledFiles: List<String>,
    stagedWorkspacePath: String?,
): String {
    if (bundledFiles.isEmpty() && stagedWorkspacePath == null) {
        return body
    }
    return buildString {
        append(body)
        if (isNotEmpty() && !endsWith('\n')) {
            append('\n')
        }
        appendLine()
        appendLine("<skill_bundled_files>")
        if (stagedWorkspacePath != null) {
            appendLine("  <workspace_dir>${stagedWorkspacePath.escapeXml()}</workspace_dir>")
        }
        for (relPath in bundledFiles) {
            val topSegment = relPath.substringBefore('/', missingDelimiterValue = "")
            val category = if (topSegment in BUNDLED_CATEGORIES) topSegment else "other"
            appendLine("  <file category=\"$category\">${relPath.escapeXml()}</file>")
        }
        append("</skill_bundled_files>")
    }
}

private fun String.escapeXml(): String = buildString(length) {
    for (c in this@escapeXml) {
        when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            else -> append(c)
        }
    }
}
