package me.rerere.rikkahub.data.skills

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.workspace.SafeDelete
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.PushbackInputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

class SkillManager(
    private val context: Context,
    private val settingsStore: SettingsStore,
) {
    companion object {
        private const val TAG = "SkillManager"

        /**
         * 安全读取技能目录内的单个文本文件（拦截路径穿越、符号链接、内部元数据文件、超 2 MiB 大文件及含 NUL 字节的二进制文件）。
         */
        fun readSkillTextFile(
            skillDir: File,
            relativePath: String,
            maxBytes: Long = SkillPackageImporter.MAX_SINGLE_FILE_BYTES,
        ): String {
            require(!SkillPaths.isInternalMetadataPath(relativePath)) {
                "Access to internal skill metadata file '$relativePath' is not allowed"
            }
            val target = SkillPaths.resolveSkillFile(skillDir, relativePath)
                ?: error("Path '$relativePath' is outside the skill directory or traverses a symbolic link")
            require(target.isFile) { "File '$relativePath' not found in skill directory" }
            if (target.length() > maxBytes) {
                throw SkillPackageQuotaException(
                    "File '$relativePath' exceeds maximum readable size ($maxBytes bytes)"
                )
            }
            val bytes = target.inputStream().use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8 * 1024)
                var total = 0L
                while (true) {
                    val read = input.read(buf)
                    if (read < 0) break
                    total += read
                    if (total > maxBytes) {
                        throw SkillPackageQuotaException(
                            "File '$relativePath' exceeds maximum readable size ($maxBytes bytes)"
                        )
                    }
                    out.write(buf, 0, read)
                }
                out.toByteArray()
            }
            require(bytes.none { it.toInt() == 0 }) {
                "File '$relativePath' is a binary file and cannot be read as UTF-8 text"
            }
            return try {
                StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString()
            } catch (e: CharacterCodingException) {
                throw IllegalArgumentException("File '$relativePath' is not valid UTF-8 text", e)
            }
        }
    }

    private val builtinLock = Any()

    @Volatile
    private var builtinExtracted = false

    private val packageImporter = SkillPackageImporter(
        skillsRootProvider = ::getSkillsDir,
    )

    fun getSkillsDir(): File {
        val dir = context.filesDir.resolve(FileFolders.SKILLS)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun getBuiltinSkillsDir(): File {
        val dir = context.filesDir.resolve(FileFolders.BUILTIN_SKILLS)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /**
     * 确保内置技能已从 assets 解压到 [getBuiltinSkillsDir]，每个进程只检查一次。
     */
    fun ensureBuiltinSkillsExtracted() {
        if (builtinExtracted) return
        synchronized(builtinLock) {
            if (builtinExtracted) return
            runCatching {
                BuiltinSkills.extractIfNeeded(context, getBuiltinSkillsDir())
            }.onFailure {
                Log.w(TAG, "ensureBuiltinSkillsExtracted: Failed to extract builtin skills", it)
            }
            builtinExtracted = true
        }
    }

    /**
     * 列出所有可用技能：用户技能 + 内置技能，同名时用户技能覆盖内置技能。
     */
    fun listSkills(): List<SkillMetadata> = mergeWithBuiltinSkills(
        local = listSkillsIn(getSkillsDir(), builtin = false),
        builtin = listBuiltinSkills(),
    )

    fun findSkill(name: String): SkillMetadata? = listSkills().firstOrNull { it.name == name }

    fun importFromZipBytes(zipBytes: ByteArray, sourceName: String? = null): List<SkillMetadata> {
        val records = packageImporter.importFromZip(zipBytes, sourceName = sourceName)
        return resolveImportedMetadata(records)
    }

    fun importFromZipStream(inputStream: InputStream, sourceName: String? = null): List<SkillMetadata> {
        val records = packageImporter.importFromZipStream(inputStream, sourceName = sourceName)
        return resolveImportedMetadata(records)
    }

    /**
     * 按文件魔数或 `.zip` 扩展名在单流上受限读取导入（ZIP 24 MiB 上限 / 单个 SKILL.md 2 MiB 上限），
     * 防止在 ContentResolver 上无界 `readBytes()` 导致 OOM。
     */
    fun importFromDocumentStream(inputStream: InputStream, sourceName: String? = null): List<SkillMetadata> {
        val pushback = PushbackInputStream(inputStream, 4)
        val header = ByteArray(4)
        var headerLen = 0
        while (headerLen < header.size) {
            val read = pushback.read(header, headerLen, header.size - headerLen)
            if (read < 0) break
            headerLen += read
        }
        if (headerLen > 0) {
            pushback.unread(header, 0, headerLen)
        }

        val isZipMagic = headerLen >= 4 &&
            (header[0].toInt() and 0xFF) == 0x50 &&
            (header[1].toInt() and 0xFF) == 0x4B &&
            (
                ((header[2].toInt() and 0xFF) == 0x03 && (header[3].toInt() and 0xFF) == 0x04) ||
                    ((header[2].toInt() and 0xFF) == 0x05 && (header[3].toInt() and 0xFF) == 0x06) ||
                    ((header[2].toInt() and 0xFF) == 0x07 && (header[3].toInt() and 0xFF) == 0x08)
                )
        val isZipName = sourceName?.endsWith(".zip", ignoreCase = true) == true

        return if (isZipMagic || isZipName) {
            importFromZipStream(pushback, sourceName = sourceName)
        } else {
            val maxMdBytes = SkillPackageImporter.MAX_SINGLE_FILE_BYTES
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8 * 1024)
            var total = 0L
            while (true) {
                val read = pushback.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxMdBytes) {
                    throw SkillPackageQuotaException(
                        "SKILL.md 文件大小超过单文件上限 (${maxMdBytes} B / 2 MiB)"
                    )
                }
                out.write(buffer, 0, read)
            }
            listOf(importFromMarkdownBytes(out.toByteArray(), sourceName = sourceName))
        }
    }

    fun importFromMarkdownBytes(markdownBytes: ByteArray, sourceName: String? = null): SkillMetadata {
        val fallbackSlug = sourceName
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.removeSuffix(".md")
            ?.removeSuffix(".MD")
            ?.takeIf { it.isNotBlank() && !it.equals("SKILL", ignoreCase = true) }
        val now = System.currentTimeMillis()
        val records = packageImporter.importFromEntries(
            entries = sequenceOf(
                SkillStreamEntry(
                    relativePath = "SKILL.md",
                    isSymbolicLink = false,
                    openStream = { markdownBytes.inputStream() },
                )
            ),
            rootSlugHint = fallbackSlug,
            expectedSkillName = null,
            sourceFactory = { _, _ ->
                SkillSource(
                    kind = SkillSourceKind.MANUAL,
                    location = sourceName,
                    importedAtEpochMs = now,
                    updatedAtEpochMs = now,
                )
            },
        )
        return resolveImportedMetadata(records).firstOrNull()
            ?: throw SkillPackageFormatException("导入后的技能解析失败")
    }

    fun importFromDirectory(sourceDir: File): List<SkillMetadata> {
        val records = packageImporter.importFromDirectory(sourceDir)
        return resolveImportedMetadata(records)
    }

    fun importFromSafTree(treeUri: Uri): List<SkillMetadata> {
        SafSkillTreeReader.tryTakePersistableReadPermission(context, treeUri)
        val (rootName, entries) = SafSkillTreeReader.readSafTree(context, treeUri)
        val now = System.currentTimeMillis()
        val records = packageImporter.importFromEntries(
            entries = entries,
            rootSlugHint = rootName,
            expectedSkillName = null,
            sourceFactory = { _, _ ->
                SkillSource(
                    kind = SkillSourceKind.SAF_TREE,
                    location = treeUri.toString(),
                    importedAtEpochMs = now,
                    updatedAtEpochMs = now,
                )
            },
        )
        return resolveImportedMetadata(records)
    }

    fun importFromGitHub(url: String): List<SkillMetadata> {
        val records = packageImporter.importFromGitHub(url)
        return resolveImportedMetadata(records)
    }

    fun updateSkill(skillName: String): SkillMetadata {
        val updated = packageImporter.updateSkill(
            skillName = skillName,
            safTreeProvider = { uriStr ->
                SafSkillTreeReader.readSafTree(context, Uri.parse(uriStr))
            },
        )
        return parseSkillDir(updated.skillDir, builtin = false).getOrElse { err ->
            throw SkillPackageFormatException("更新后的技能解析失败: ${err.message}", err)
        }
    }

    private fun resolveImportedMetadata(records: List<ImportedSkillRecord>): List<SkillMetadata> {
        if (records.isEmpty()) {
            throw SkillPackageFormatException("未找到可导入的技能")
        }
        return records.map { record ->
            parseSkillDir(record.skillDir, builtin = false).getOrElse { err ->
                throw SkillPackageFormatException("导入后的技能解析失败: ${err.message}", err)
            }
        }
    }

    private fun listBuiltinSkills(): List<SkillMetadata> {
        ensureBuiltinSkillsExtracted()
        return listSkillsIn(getBuiltinSkillsDir(), builtin = true)
    }

    private fun listSkillsIn(root: File, builtin: Boolean): List<SkillMetadata> =
        skillDirsIn(root).mapNotNull { parseSkillDir(it, builtin).getOrNull() }

    /**
     * 列出用户技能目录下无法识别为技能的目录，如空目录、缺少 SKILL.md 或 frontmatter 不完整。
     * 这些目录不会出现在 [listSkills] 中，单独列出来让用户清理。
     */
    fun listInvalidSkillDirs(): List<InvalidSkillDir> = skillDirsIn(getSkillsDir())
        .mapNotNull { dir ->
            val reason = when (val error = parseSkillDir(dir, builtin = false).exceptionOrNull()) {
                null -> return@mapNotNull null
                is InvalidSkillException -> error.reason
                else -> InvalidSkillReason.ReadFailed
            }
            InvalidSkillDir(dirName = dir.name, reason = reason)
        }
        .sortedBy { it.dirName }

    suspend fun deleteInvalidSkillDir(dirName: String): Boolean = withContext(Dispatchers.IO) {
        val dir = SkillPaths.resolveSkillDir(getSkillsDir(), dirName) ?: return@withContext false
        if (!dir.isDirectory) return@withContext false
        // 列表展示期间目录可能已在工作区里补全成有效技能，删除前再确认一次
        if (parseSkillDir(dir, builtin = false).isSuccess) return@withContext false
        SafeDelete.deleteTree(dir)
    }

    // 跳过隐藏目录（如原子写入残留的 .<name>.staging.N.tmp）及符号链接目录
    private fun skillDirsIn(root: File): List<File> =
        root.listFiles()
            ?.filter {
                it.isDirectory &&
                    !it.name.startsWith(".") &&
                    !SkillPaths.isSymbolicLinkSafe(it.toPath())
            }
            .orEmpty()

    fun saveSkill(name: String, content: String): SkillMetadata? {
        // 通过原子写入(staging + rename)落盘，避免直接 mkdirs 失败时
        // writeText 抛出 FileNotFoundException 导致崩溃
        if (!saveSkillFileBytesAtomically(name, mapOf("SKILL.md" to content.toByteArray()))) {
            return null
        }
        val skillDir = resolveSkillDir(name) ?: return null
        return parseSkillDir(skillDir, builtin = false).getOrNull()
    }

    suspend fun deleteSkill(skill: SkillMetadata): Boolean = withContext(Dispatchers.IO) {
        if (skill.builtin) return@withContext false
        val name = skill.name
        // 按技能实际所在的目录删除：在工作区里直接创建、复制或改过 name 的技能，
        // 目录名可能和 frontmatter 的 name 不一致，按 name 拼路径会找不到目录
        val skillDir = SkillPaths.resolveSkillDir(getSkillsDir(), skill.skillDir.name) ?: return@withContext false
        // 目录不存在时 deleteRecursively 也返回 true，需提前拦截，避免误清理启用状态
        if (!skillDir.exists()) return@withContext false
        val deleted = SafeDelete.deleteTree(skillDir)
        // 还有同名技能（被覆盖的内置技能或另一个同名用户技能）会继续生效，保留启用状态
        if (deleted && listSkills().none { it.name == name }) {
            settingsStore.update { settings ->
                settings.copy(
                    assistants = settings.assistants.map { assistant ->
                        if (assistant.enabledSkills.contains(name)) {
                            assistant.copy(enabledSkills = assistant.enabledSkills - name)
                        } else {
                            assistant
                        }
                    }
                )
            }
        }
        deleted
    }

    /**
     * 清理所有助手 enabledSkills 中已不存在于磁盘的技能名。
     *
     * 当用户在 App 外直接删除 /skills/ 目录下的技能时，不会走 [deleteSkill] 的清理逻辑，
     * 导致 enabledSkills 残留"幽灵"技能名，使扩展入口角标计数偏大。
     */
    suspend fun pruneOrphanedEnabledSkills(): List<SkillMetadata> = withContext(Dispatchers.IO) {
        val skills = listSkills()
        val existing = skills.mapTo(HashSet()) { it.name }
        settingsStore.update { settings ->
            var changed = false
            val newAssistants = settings.assistants.map { assistant ->
                val pruned = assistant.enabledSkills.filterTo(LinkedHashSet()) { it in existing }
                if (pruned.size != assistant.enabledSkills.size) {
                    changed = true
                    assistant.copy(enabledSkills = pruned)
                } else {
                    assistant
                }
            }
            if (changed) settings.copy(assistants = newAssistants) else settings
        }
        skills
    }

    fun saveSkillFile(skillName: String, relativePath: String, content: String): Boolean {
        if (SkillPaths.isInternalMetadataPath(relativePath)) return false
        val skillDir = resolveSkillDir(skillName) ?: return false
        val target = SkillPaths.resolveSkillFile(skillDir, relativePath) ?: return false
        val parent = target.parentFile ?: return false
        // 先写同目录临时文件再 rename 覆盖，避免写到一半失败时损坏原文件；
        // IO 异常（如 mkdirs 失败导致 FileNotFoundException）转为返回 false，不向调用方抛出
        val tempFile = parent.resolve(".${target.name}.tmp")
        return try {
            if (!parent.exists() && !parent.mkdirs()) return false
            tempFile.writeText(content)
            tempFile.renameTo(target)
        } catch (e: Exception) {
            Log.w(TAG, "saveSkillFile: Failed to save $skillName/$relativePath", e)
            false
        } finally {
            if (tempFile.exists()) tempFile.delete()
        }
    }

    fun saveSkillFileBytesAtomically(skillName: String, files: Map<String, ByteArray>): Boolean {
        val skillMd = files["SKILL.md"] ?: return false
        // 目录名必须和 SKILL.md 的 name 一致，否则之后按名字找不到目录
        if (SkillValidator.validate(skillMd.toString(Charsets.UTF_8)).getOrNull() != skillName) {
            Log.w(TAG, "saveSkillFilesAtomically: Invalid SKILL.md for $skillName")
            return false
        }
        val skillsDir = getSkillsDir()
        val targetDir = resolveSkillDir(skillName) ?: return false
        val existingSource = if (targetDir.isDirectory) SkillSource.readFrom(targetDir) else null
        val stagingDir = createTempSkillDir(skillsDir, skillName, "staging") ?: return false
        var backupDir: File? = null

        try {
            for ((relativePath, content) in files) {
                if (SkillPaths.isInternalMetadataPath(relativePath)) continue
                val target = SkillPaths.resolveSkillFile(stagingDir, relativePath) ?: return false
                target.parentFile?.mkdirs()
                target.writeBytes(content)
            }

            if (existingSource != null) {
                val sourceFile = SkillPaths.resolveSkillFile(stagingDir, SkillSource.SOURCE_FILE_NAME)
                sourceFile?.writeBytes(existingSource.toJsonBytes())
            }

            if (!stagingDir.resolve("SKILL.md").exists()) return false

            if (targetDir.exists()) {
                backupDir = createTempSkillDir(skillsDir, skillName, "backup") ?: return false
                if (!targetDir.renameTo(backupDir)) return false
            }

            if (!stagingDir.renameTo(targetDir)) {
                if (backupDir != null && !targetDir.exists()) {
                    backupDir.renameTo(targetDir)
                }
                return false
            }

            backupDir?.let { SafeDelete.deleteTree(it) }
            return true
        } catch (e: Exception) {
            Log.w(TAG, "saveSkillFilesAtomically: Failed to save $skillName", e)
            if (backupDir != null && !targetDir.exists()) {
                backupDir.renameTo(targetDir)
            }
            return false
        } finally {
            if (stagingDir.exists()) {
                SafeDelete.deleteTree(stagingDir)
            }
            if (backupDir?.exists() == true && targetDir.exists()) {
                SafeDelete.deleteTree(backupDir)
            }
        }
    }

    fun deleteSkillFile(skillName: String, relativePath: String): Boolean {
        if (relativePath.equals("SKILL.md", ignoreCase = true)) return false
        if (SkillPaths.isInternalMetadataPath(relativePath)) return false
        val skillDir = resolveSkillDir(skillName) ?: return false
        val target = SkillPaths.resolveSkillFile(skillDir, relativePath) ?: return false
        return target.delete()
    }

    private fun resolveSkillDir(skillName: String): File? {
        return SkillPaths.resolveSkillDir(getSkillsDir(), skillName)
    }

    private fun createTempSkillDir(skillsRoot: File, skillName: String, suffix: String): File? {
        repeat(100) { attempt ->
            val candidate = skillsRoot.resolve(".$skillName.$suffix.$attempt.tmp")
            if (!candidate.exists() && candidate.mkdirs()) {
                return candidate
            }
        }
        return null
    }

    /** 解析技能目录；无法识别时为 [InvalidSkillException]，读文件失败时为 IO 异常 */
    private fun parseSkillDir(skillDir: File, builtin: Boolean): Result<SkillMetadata> = runCatching {
        if (SkillPaths.isSymbolicLinkSafe(skillDir.toPath())) {
            throw InvalidSkillException(InvalidSkillReason.ReadFailed)
        }
        val skillFile = SkillPaths.resolveSkillFile(skillDir, "SKILL.md")
            ?: throw InvalidSkillException(InvalidSkillReason.MissingSkillMd)
        if (!skillFile.isFile) throw InvalidSkillException(InvalidSkillReason.MissingSkillMd)
        val frontmatter = SkillFrontmatterParser.parse(skillFile.readText())
        val name = frontmatter.resolveName()
            ?: throw InvalidSkillException(InvalidSkillReason.MissingName)
        val description = frontmatter.resolveDescription()
            ?: throw InvalidSkillException(InvalidSkillReason.MissingDescription)
        val source = if (builtin) null else SkillSource.readFrom(skillDir)
        SkillMetadata(
            name = name,
            description = description,
            compatibility = frontmatter.resolveCompatibility(),
            allowedTools = frontmatter.resolveAllowedTools(),
            skillDir = skillDir,
            builtin = builtin,
            version = frontmatter.resolveVersion(),
            author = frontmatter.resolveAuthor(),
            license = frontmatter.resolveLicense(),
            tags = frontmatter.resolveTags(),
            source = source,
            bundledFiles = SkillPaths.listBundledFiles(skillDir),
        )
    }
}

/** 用户技能目录下无法识别为技能的目录 */
data class InvalidSkillDir(
    val dirName: String,
    val reason: InvalidSkillReason,
)

enum class InvalidSkillReason {
    MissingSkillMd,
    MissingName,
    MissingDescription,
    ReadFailed,
}

private class InvalidSkillException(val reason: InvalidSkillReason) : Exception(reason.name)

data class SkillMetadata(
    val name: String,
    val description: String,
    val compatibility: String? = null,
    /** R38：技能 frontmatter 声明的工具依赖（allowed-tools / tools），无声明为空。 */
    val allowedTools: List<String> = emptyList(),
    val skillDir: File,
    /** 内置技能，来自 assets 解压，只读 */
    val builtin: Boolean = false,
    val version: String? = null,
    val author: String? = null,
    val license: String? = null,
    val tags: List<String> = emptyList(),
    val source: SkillSource? = null,
    val bundledFiles: List<String> = emptyList(),
) {
    val skillFile: File get() = skillDir.resolve("SKILL.md")
    val canUpdate: Boolean get() = !builtin && (source?.canUpdate == true)
}
