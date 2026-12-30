package me.rerere.rikkahub.data.skills

import java.io.File
import java.nio.file.Files
import java.nio.file.Path

internal object SkillPaths {
    private val windowsDrivePrefix = Regex("^[A-Za-z]:")
    private val preferredDirOrder = listOf("references", "scripts", "assets", "templates")

    fun resolveSkillDir(skillsRoot: File, skillName: String): File? {
        if (skillName.isBlank()) return null
        if (skillName == "." || skillName == "..") return null
        if (skillName.contains('/') || skillName.contains('\\') || skillName.contains('\u0000')) return null

        val canonicalRoot = runCatching { skillsRoot.canonicalFile }.getOrNull() ?: return null
        val directChild = File(canonicalRoot, skillName)
        if (isSymbolicLinkSafe(directChild.toPath())) return null

        val canonicalDir = runCatching { directChild.canonicalFile }.getOrNull() ?: return null
        val parent = canonicalDir.parentFile ?: return null

        if (parent != canonicalRoot) return null
        if (!canonicalDir.isSameOrInside(canonicalRoot)) return null

        return canonicalDir
    }

    fun resolveSkillFile(skillDir: File, relativePath: String): File? {
        if (relativePath.isBlank() || relativePath.contains('\u0000')) return null
        if (relativePath.startsWith('/') || relativePath.startsWith('\\')) return null
        if (windowsDrivePrefix.containsMatchIn(relativePath)) return null

        if (isSymbolicLinkSafe(skillDir.toPath())) return null

        val normalizedRel = relativePath.replace('\\', '/')
        val segments = normalizedRel.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null

        val canonicalSkillDir = runCatching { skillDir.canonicalFile }.getOrNull() ?: return null
        var cursorPath: Path = canonicalSkillDir.toPath()
        for (segment in segments) {
            cursorPath = cursorPath.resolve(segment)
            if (isSymbolicLinkSafe(cursorPath)) return null
        }

        val canonicalTarget = runCatching { cursorPath.toFile().canonicalFile }.getOrNull() ?: return null
        return canonicalTarget.takeIf { it.isSameOrInside(canonicalSkillDir) }
    }

    fun isInternalMetadataPath(relativePath: String): Boolean {
        val normalized = relativePath.trim().replace('\\', '/').trimStart('/')
        return normalized.equals(SkillSource.SOURCE_FILE_NAME, ignoreCase = true)
    }

    /**
     * 安全枚举技能包内除 `SKILL.md` 与内部元数据文件（如 `.skill-source.json`）外的全部附属相对路径，
     * 不跟随任何符号链接，并优先按 `references/`, `scripts/`, `assets/`, `templates/` 排序。
     */
    fun listBundledFiles(skillDir: File): List<String> {
        val canonicalRoot = runCatching { skillDir.canonicalFile }.getOrNull() ?: return emptyList()
        if (!canonicalRoot.isDirectory || isSymbolicLinkSafe(skillDir.toPath())) return emptyList()

        val collected = mutableListOf<String>()
        fun walkDir(dir: File, prefix: String) {
            val entries = dir.listFiles().orEmpty().sortedBy { it.name }
            for (entry in entries) {
                if (isSymbolicLinkSafe(entry.toPath())) continue
                val name = entry.name
                if (name.endsWith(".tmp")) continue
                val rel = if (prefix.isEmpty()) name else "$prefix/$name"
                if (entry.isDirectory) {
                    if (name == ".git" || name == "__MACOSX") continue
                    walkDir(entry, rel)
                } else if (entry.isFile) {
                    if (rel.equals("SKILL.md", ignoreCase = true)) continue
                    if (isInternalMetadataPath(rel)) continue
                    if (name == ".DS_Store" || name == "Thumbs.db") continue
                    // Double-verify containment inside canonicalRoot
                    if (entry.canonicalFile.isSameOrInside(canonicalRoot)) {
                        collected += rel
                    }
                }
            }
        }
        walkDir(canonicalRoot, "")
        return collected.sortedWith(
            compareBy(
                { path ->
                    val top = path.substringBefore('/', missingDelimiterValue = "")
                    val idx = preferredDirOrder.indexOf(top)
                    if (idx >= 0) idx else preferredDirOrder.size
                },
                { it },
            )
        )
    }

    internal fun isSymbolicLinkSafe(path: Path): Boolean =
        runCatching { Files.isSymbolicLink(path) }.getOrDefault(false)

    private fun File.isSameOrInside(root: File): Boolean {
        val rootPath = root.canonicalFile.path
        val currentPath = canonicalFile.path
        return currentPath == rootPath || currentPath.startsWith(rootPath + File.separator)
    }
}
