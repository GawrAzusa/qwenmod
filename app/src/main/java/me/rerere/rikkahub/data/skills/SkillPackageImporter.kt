package me.rerere.rikkahub.data.skills

import me.rerere.workspace.SafeDelete
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.LinkedHashMap
import java.util.zip.ZipInputStream

open class SkillPackageException(
    message: String,
    cause: Throwable? = null,
) : IllegalArgumentException(message, cause)

class SkillPackageSecurityException(message: String) : SkillPackageException(message)

class SkillPackageQuotaException(message: String) : SkillPackageException(message)

class SkillPackageFormatException(
    message: String,
    cause: Throwable? = null,
) : SkillPackageException(message, cause)

data class SkillStreamEntry(
    val relativePath: String,
    val isSymbolicLink: Boolean = false,
    val openStream: () -> InputStream,
)

data class ImportedSkillRecord(
    val name: String,
    val description: String,
    val skillDir: File,
    val source: SkillSource,
    val bundledFiles: List<String>,
)

fun interface SafTreeEntriesProvider {
    fun readTree(treeLocation: String): Pair<String?, Sequence<SkillStreamEntry>>
}

class SkillPackageImporter(
    private val skillsRootProvider: () -> File,
    private val remoteFetcher: SkillRemoteFetcher = SkillRemoteFetcher(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    companion object {
        const val MAX_SINGLE_FILE_BYTES: Long = 2L * 1024L * 1024L // 2 MiB
        const val MAX_TOTAL_PACKAGE_BYTES: Long = 16L * 1024L * 1024L // 16 MiB
        const val MAX_FILE_COUNT: Int = 128
        const val MAX_COMPRESSED_ZIP_BYTES: Long = 24L * 1024L * 1024L
        private const val MAX_ZIP_SCAN_ENTRIES: Int = 10_000
        private val windowsDrivePrefix = Regex("^[A-Za-z]:")
    }

    fun importFromZip(
        zipBytes: ByteArray,
        sourceName: String? = null,
    ): List<ImportedSkillRecord> {
        if (zipBytes.size.toLong() > MAX_COMPRESSED_ZIP_BYTES) {
            throw SkillPackageQuotaException(
                "ZIP 压缩包大小超过安全上限 (${MAX_COMPRESSED_ZIP_BYTES} B)"
            )
        }
        val fallbackSlug = sourceName
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.removeSuffix(".zip")
            ?.removeSuffix(".ZIP")
            ?.takeIf { it.isNotBlank() }

        val extracted = extractValidatedZipBytes(
            zipBytes = zipBytes,
            stripSingleArchiveRoot = false,
            subPathFilter = "",
        )
        val now = clock()
        return installExtractedFiles(
            files = extracted,
            defaultFallbackSlug = fallbackSlug,
            expectedSkillName = null,
            sourceFactory = { _, _ ->
                SkillSource(
                    kind = SkillSourceKind.ZIP,
                    location = sourceName,
                    importedAtEpochMs = now,
                    updatedAtEpochMs = now,
                )
            },
        )
    }

    fun importFromZipStream(
        inputStream: InputStream,
        sourceName: String? = null,
    ): List<ImportedSkillRecord> {
        val bytes = readBoundedBytes(
            input = inputStream,
            maxBytes = MAX_COMPRESSED_ZIP_BYTES,
            quotaMessage = "ZIP 压缩包大小超过安全上限 (${MAX_COMPRESSED_ZIP_BYTES} B)",
        )
        return importFromZip(bytes, sourceName = sourceName)
    }

    fun importFromDirectory(
        sourceDir: File,
        expectedSkillName: String? = null,
    ): List<ImportedSkillRecord> {
        if (!sourceDir.exists() || !sourceDir.isDirectory) {
            throw SkillPackageFormatException("技能目录不存在或不是文件夹: ${sourceDir.path}")
        }
        if (SkillPaths.isSymbolicLinkSafe(sourceDir.toPath())) {
            throw SkillPackageSecurityException("禁止导入符号链接目录: ${sourceDir.path}")
        }
        val canonicalSourceRoot = runCatching { sourceDir.canonicalFile }.getOrNull()
            ?: throw SkillPackageFormatException("无法解析技能目录路径: ${sourceDir.path}")

        val entries = collectLocalDirectoryEntries(canonicalSourceRoot)
        val now = clock()
        return importFromEntries(
            entries = entries.asSequence(),
            rootSlugHint = canonicalSourceRoot.name,
            expectedSkillName = expectedSkillName,
            sourceFactory = { _, resolvedSubPath ->
                val effectiveDir = if (resolvedSubPath.isBlank()) {
                    canonicalSourceRoot
                } else {
                    File(canonicalSourceRoot, resolvedSubPath).canonicalFile
                }
                SkillSource(
                    kind = SkillSourceKind.LOCAL_DIR,
                    location = effectiveDir.absolutePath,
                    importedAtEpochMs = now,
                    updatedAtEpochMs = now,
                )
            },
        )
    }

    fun importFromEntries(
        entries: Sequence<SkillStreamEntry>,
        rootSlugHint: String? = null,
        expectedSkillName: String? = null,
        sourceFactory: (skillName: String, resolvedSubPath: String) -> SkillSource,
    ): List<ImportedSkillRecord> {
        val collected = LinkedHashMap<String, ByteArray>()
        var totalBytes = 0L

        for (entry in entries) {
            if (entry.isSymbolicLink) {
                throw SkillPackageSecurityException("技能包不允许包含符号链接: ${entry.relativePath}")
            }
            val safePath = normalizeAndValidateEntryPath(entry.relativePath)
                ?: continue
            if (shouldIgnorePackageFile(safePath)) continue
            if (collected.containsKey(safePath)) {
                throw SkillPackageFormatException("技能包存在重复文件路径: $safePath")
            }
            if (collected.size + 1 > MAX_FILE_COUNT) {
                throw SkillPackageQuotaException("技能包文件数量超过上限 ($MAX_FILE_COUNT)")
            }

            val fileBytes = entry.openStream().use { stream ->
                readBoundedBytes(
                    input = stream,
                    maxBytes = MAX_SINGLE_FILE_BYTES,
                    quotaMessage = "文件 '$safePath' 大小超过单文件上限 (${MAX_SINGLE_FILE_BYTES} B / 2 MiB)",
                )
            }
            totalBytes += fileBytes.size
            if (totalBytes > MAX_TOTAL_PACKAGE_BYTES) {
                throw SkillPackageQuotaException(
                    "技能包总大小超过上限 (${MAX_TOTAL_PACKAGE_BYTES} B / 16 MiB)"
                )
            }
            collected[safePath] = fileBytes
        }

        return installExtractedFiles(
            files = collected,
            defaultFallbackSlug = rootSlugHint,
            expectedSkillName = expectedSkillName,
            sourceFactory = sourceFactory,
        )
    }

    fun importFromGitHub(
        repoOrArchiveUrl: String,
        expectedSkillName: String? = null,
    ): List<ImportedSkillRecord> {
        val target = GitHubSkillUrlParser.parse(repoOrArchiveUrl)
        return when (target) {
            is GitHubSkillTarget.DirectArchive -> importFromDirectArchiveTarget(
                target = target,
                originalLocation = repoOrArchiveUrl.trim(),
                expectedSkillName = expectedSkillName,
            )

            is GitHubSkillTarget.RepoTree -> importFromRepoTreeTarget(
                target = target,
                expectedSkillName = expectedSkillName,
            )
        }
    }

    fun updateSkill(
        skillName: String,
        safTreeProvider: SafTreeEntriesProvider? = null,
    ): ImportedSkillRecord {
        val skillsRoot = ensureSkillsRoot()
        val skillDir = SkillPaths.resolveSkillDir(skillsRoot, skillName)
            ?: throw SkillPackageSecurityException("无效的技能名称: $skillName")
        if (!skillDir.isDirectory) {
            throw SkillPackageFormatException("未找到已安装的技能: $skillName")
        }
        val source = SkillSource.readFrom(skillDir)
            ?: throw SkillPackageFormatException("技能 '$skillName' 缺少来源信息，不支持一键更新")
        if (!source.canUpdate) {
            throw SkillPackageFormatException("技能 '$skillName' 的导入来源 (${source.displayLabel()}) 不支持一键更新")
        }

        val updatedList = when (source.kind) {
            SkillSourceKind.GITHUB -> {
                if (!source.archiveUrl.isNullOrBlank()) {
                    val parsedArchive = GitHubSkillUrlParser.parse(source.archiveUrl) as? GitHubSkillTarget.DirectArchive
                    importFromDirectArchiveTarget(
                        target = GitHubSkillTarget.DirectArchive(
                            archiveUrl = source.archiveUrl,
                            owner = source.githubOwner,
                            repo = source.githubRepo,
                            ref = source.githubRef,
                            subPath = source.githubSubPath.orEmpty(),
                            stripArchiveRoot = parsedArchive?.stripArchiveRoot
                                ?: (!source.githubOwner.isNullOrBlank() && !source.githubRepo.isNullOrBlank()),
                        ),
                        originalLocation = source.location ?: source.archiveUrl,
                        expectedSkillName = skillName,
                    )
                } else {
                    val owner = source.githubOwner
                        ?: throw SkillPackageFormatException("GitHub 来源缺少 owner 信息")
                    val repositoryName = source.githubRepo
                        ?: throw SkillPackageFormatException("GitHub 来源缺少仓库名称信息")
                    val ref = source.githubRef?.takeIf { it.isNotBlank() } ?: "HEAD"
                    val subPath = source.githubSubPath.orEmpty()
                    val canonicalUrl = if (subPath.isBlank()) {
                        if (ref == "HEAD") "https://github.com/$owner/$repositoryName"
                        else "https://github.com/$owner/$repositoryName/tree/$ref"
                    } else {
                        "https://github.com/$owner/$repositoryName/tree/$ref/$subPath"
                    }
                    importFromRepoTreeTarget(
                        target = GitHubSkillTarget.RepoTree(
                            canonicalUrl = canonicalUrl,
                            owner = owner,
                            repo = repositoryName,
                            refSubPathCandidates = listOf(ref to subPath),
                        ),
                        expectedSkillName = skillName,
                    )
                }
            }

            SkillSourceKind.LOCAL_DIR -> {
                val dirPath = source.location?.takeIf { it.isNotBlank() }
                    ?: throw SkillPackageFormatException("本地目录来源缺少路径信息")
                importFromDirectory(File(dirPath), expectedSkillName = skillName)
            }

            SkillSourceKind.SAF_TREE -> {
                val uriString = source.location?.takeIf { it.isNotBlank() }
                    ?: throw SkillPackageFormatException("文件夹来源缺少 URI 信息")
                val provider = safTreeProvider
                    ?: throw SkillPackageFormatException("当前环境未提供 SAF 目录访问器")
                val (rootName, entries) = provider.readTree(uriString)
                val now = clock()
                importFromEntries(
                    entries = entries,
                    rootSlugHint = rootName ?: skillName,
                    expectedSkillName = skillName,
                    sourceFactory = { _, _ ->
                        source.copy(updatedAtEpochMs = now)
                    },
                )
            }

            SkillSourceKind.ZIP, SkillSourceKind.MANUAL ->
                throw SkillPackageFormatException("此技能来源不支持一键更新")
        }

        return updatedList.firstOrNull { it.name == skillName }
            ?: updatedList.firstOrNull()
            ?: throw SkillPackageFormatException("更新后未找到技能 '$skillName'")
    }

    private fun importFromDirectArchiveTarget(
        target: GitHubSkillTarget.DirectArchive,
        originalLocation: String,
        expectedSkillName: String?,
    ): List<ImportedSkillRecord> {
        val archiveBytes = remoteFetcher.downloadBytes(
            rawUrl = target.archiveUrl,
            maxBytes = SkillRemoteFetcher.MAX_ARCHIVE_DOWNLOAD_BYTES,
        )
        val stripRoot = target.stripArchiveRoot
        val extracted = extractValidatedZipBytes(
            zipBytes = archiveBytes,
            stripSingleArchiveRoot = stripRoot,
            subPathFilter = target.subPath,
        )
        val archiveFileSlug = target.archiveUrl
            .substringAfterLast('/')
            .substringBefore('?')
            .removeSuffix(".zip")
            .removeSuffix(".ZIP")
            .takeIf { it.isNotBlank() }
        val fallbackSlug = target.subPath.substringAfterLast('/').takeIf { it.isNotBlank() }
            ?: (if (stripRoot) target.repo else archiveFileSlug)
            ?: target.repo
            ?: archiveFileSlug
        val now = clock()
        return installExtractedFiles(
            files = extracted,
            defaultFallbackSlug = fallbackSlug,
            expectedSkillName = expectedSkillName,
            sourceFactory = { _, resolvedSubPath ->
                val combinedSubPath = combineSubPaths(target.subPath, resolvedSubPath)
                SkillSource(
                    kind = SkillSourceKind.GITHUB,
                    location = originalLocation,
                    githubOwner = target.owner,
                    githubRepo = target.repo,
                    githubRef = target.ref,
                    githubSubPath = combinedSubPath.ifBlank { null },
                    archiveUrl = target.archiveUrl,
                    importedAtEpochMs = now,
                    updatedAtEpochMs = now,
                )
            },
        )
    }

    private fun importFromRepoTreeTarget(
        target: GitHubSkillTarget.RepoTree,
        expectedSkillName: String?,
    ): List<ImportedSkillRecord> {
        var lastError: Throwable? = null
        for ((ref, subPath) in target.refSubPathCandidates) {
            val archiveUrl = buildGitHubArchiveUrl(target.owner, target.repo, ref)
            val archiveBytes = try {
                remoteFetcher.downloadBytes(
                    rawUrl = archiveUrl,
                    maxBytes = SkillRemoteFetcher.MAX_ARCHIVE_DOWNLOAD_BYTES,
                )
            } catch (e: SkillRemoteNotFoundException) {
                lastError = e
                continue
            }

            val extracted = try {
                extractValidatedZipBytes(
                    zipBytes = archiveBytes,
                    stripSingleArchiveRoot = true,
                    subPathFilter = subPath,
                )
            } catch (e: SkillPackageFormatException) {
                lastError = e
                continue
            }

            if (extracted.isEmpty()) {
                lastError = SkillPackageFormatException(
                    "GitHub '${target.owner}/${target.repo}' (分支 $ref) 中未找到路径 '$subPath'"
                )
                continue
            }

            val fallbackSlug = subPath.substringAfterLast('/').takeIf { it.isNotBlank() } ?: target.repo
            val now = clock()
            return try {
                installExtractedFiles(
                    files = extracted,
                    defaultFallbackSlug = fallbackSlug,
                    expectedSkillName = expectedSkillName,
                    sourceFactory = { _, resolvedSubPath ->
                        val combinedSubPath = combineSubPaths(subPath, resolvedSubPath)
                        val exactLocation = if (combinedSubPath.isBlank()) {
                            if (ref == "HEAD") "https://github.com/${target.owner}/${target.repo}"
                            else "https://github.com/${target.owner}/${target.repo}/tree/$ref"
                        } else {
                            "https://github.com/${target.owner}/${target.repo}/tree/$ref/$combinedSubPath"
                        }
                        SkillSource(
                            kind = SkillSourceKind.GITHUB,
                            location = exactLocation,
                            githubOwner = target.owner,
                            githubRepo = target.repo,
                            githubRef = ref,
                            githubSubPath = combinedSubPath.ifBlank { null },
                            importedAtEpochMs = now,
                            updatedAtEpochMs = now,
                        )
                    },
                )
            } catch (e: SkillPackageFormatException) {
                lastError = e
                continue
            }
        }

        throw (lastError ?: SkillPackageFormatException("未能从链接导入有效技能包: ${target.canonicalUrl}"))
    }

    private fun buildGitHubArchiveUrl(owner: String, repositoryName: String, ref: String): String {
        val encodedRef = ref.split('/').filter { it.isNotEmpty() }.joinToString("/")
        return "https://github.com/$owner/$repositoryName/archive/$encodedRef.zip"
    }

    private fun collectLocalDirectoryEntries(canonicalRoot: File): List<SkillStreamEntry> {
        val results = mutableListOf<SkillStreamEntry>()
        fun walk(currentDir: File, prefix: String) {
            val children = currentDir.listFiles()
                ?.sortedBy { it.name }
                ?: throw SkillPackageFormatException("无法读取目录内容: ${currentDir.path}")
            for (child in children) {
                val rel = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                if (SkillPaths.isSymbolicLinkSafe(child.toPath())) {
                    throw SkillPackageSecurityException("技能包不允许包含符号链接: $rel")
                }
                val canonicalChild = runCatching { child.canonicalFile }.getOrNull()
                    ?: throw SkillPackageSecurityException("无法解析路径: $rel")
                val rootPrefix = canonicalRoot.path + File.separator
                if (canonicalChild != canonicalRoot && !canonicalChild.path.startsWith(rootPrefix)) {
                    throw SkillPackageSecurityException("检测到越界路径逃逸: $rel")
                }

                if (child.isDirectory) {
                    if (child.name == ".git" || child.name == "__MACOSX") continue
                    walk(child, rel)
                } else if (child.isFile) {
                    if (shouldIgnorePackageFile(rel)) continue
                    results += SkillStreamEntry(
                        relativePath = rel,
                        isSymbolicLink = false,
                        openStream = { child.inputStream() },
                    )
                }
            }
        }
        walk(canonicalRoot, "")
        return results
    }

    private fun extractValidatedZipBytes(
        zipBytes: ByteArray,
        stripSingleArchiveRoot: Boolean,
        subPathFilter: String,
    ): LinkedHashMap<String, ByteArray> {
        val centralEntryNames = inspectCentralDirectoryForSymlinksAndTraversal(zipBytes)

        val normalizedFilter = subPathFilter.trim().trim('/').replace('\\', '/')
        if (normalizedFilter.isNotEmpty()) {
            normalizeAndValidateEntryPath(normalizedFilter)
                ?: throw SkillPackageSecurityException("非法的子目录过滤路径: $subPathFilter")
        }

        var detectedSingleTopDir: String? = null
        if (stripSingleArchiveRoot) {
            val topDirs = LinkedHashSet<String>()
            var hasRootLevelFile = false
            var scannedCount = 0
            ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    try {
                        scannedCount++
                        if (scannedCount > MAX_ZIP_SCAN_ENTRIES) {
                            throw SkillPackageQuotaException("归档条目数超过安全扫描上限 ($MAX_ZIP_SCAN_ENTRIES)")
                        }
                        val safe = validateRawZipEntryName(entry.name, entry.isDirectory) ?: continue
                        if (!entry.isDirectory) {
                            if ('/' !in safe) {
                                hasRootLevelFile = true
                            } else {
                                topDirs += safe.substringBefore('/')
                            }
                        } else {
                            topDirs += safe.substringBefore('/')
                        }
                    } finally {
                        zis.closeEntry()
                    }
                }
            }
            if (!hasRootLevelFile && topDirs.size == 1) {
                detectedSingleTopDir = topDirs.first()
            }
        }

        val files = LinkedHashMap<String, ByteArray>()
        var totalExtractedBytes = 0L
        var scannedEntries = 0

        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                try {
                    scannedEntries++
                    if (scannedEntries > MAX_ZIP_SCAN_ENTRIES) {
                        throw SkillPackageQuotaException("归档条目数超过安全扫描上限 ($MAX_ZIP_SCAN_ENTRIES)")
                    }
                    if (entry.name !in centralEntryNames) {
                        throw SkillPackageSecurityException("ZIP 局部文件头与中央目录不一致: ${entry.name}")
                    }
                    val validatedPath = validateRawZipEntryName(entry.name, entry.isDirectory) ?: continue
                    if (entry.isDirectory) continue

                    val afterArchiveRoot = if (
                        detectedSingleTopDir != null &&
                        validatedPath.startsWith("$detectedSingleTopDir/")
                    ) {
                        validatedPath.removePrefix("$detectedSingleTopDir/")
                    } else {
                        validatedPath
                    }

                    val scopedPath = if (normalizedFilter.isEmpty()) {
                        afterArchiveRoot
                    } else {
                        when {
                            afterArchiveRoot.startsWith("$normalizedFilter/") ->
                                afterArchiveRoot.removePrefix("$normalizedFilter/")
                            else -> continue
                        }
                    }

                    if (scopedPath.isBlank() || shouldIgnorePackageFile(scopedPath)) continue
                    if (files.containsKey(scopedPath)) {
                        throw SkillPackageFormatException("归档内存在重复文件路径: $scopedPath")
                    }
                    if (files.size + 1 > MAX_FILE_COUNT) {
                        throw SkillPackageQuotaException("技能包文件数量超过上限 ($MAX_FILE_COUNT)")
                    }

                    val content = readBoundedBytes(
                        input = zis,
                        maxBytes = MAX_SINGLE_FILE_BYTES,
                        quotaMessage = "归档文件 '$scopedPath' 超过单文件大小上限 (${MAX_SINGLE_FILE_BYTES} B / 2 MiB)",
                    )
                    totalExtractedBytes += content.size
                    if (totalExtractedBytes > MAX_TOTAL_PACKAGE_BYTES) {
                        throw SkillPackageQuotaException(
                            "技能包解压总大小超过上限 (${MAX_TOTAL_PACKAGE_BYTES} B / 16 MiB)"
                        )
                    }
                    files[scopedPath] = content
                } finally {
                    zis.closeEntry()
                }
            }
        }

        return files
    }

    private fun inspectCentralDirectoryForSymlinksAndTraversal(zipBytes: ByteArray): Set<String> {
        if (zipBytes.size < 22) {
            throw SkillPackageFormatException("无效的 ZIP 压缩包：数据长度不足")
        }
        val minEocdOffset = (zipBytes.size - 65_557).coerceAtLeast(0)
        var eocdOffset = -1
        for (idx in (zipBytes.size - 22) downTo minEocdOffset) {
            if (
                zipBytes[idx] == 0x50.toByte() &&
                zipBytes[idx + 1] == 0x4B.toByte() &&
                zipBytes[idx + 2] == 0x05.toByte() &&
                zipBytes[idx + 3] == 0x06.toByte()
            ) {
                eocdOffset = idx
                break
            }
        }
        if (eocdOffset < 0) {
            throw SkillPackageFormatException("无效的 ZIP 压缩包：缺少中央目录结束记录 (EOCD)")
        }

        val buf = ByteBuffer.wrap(zipBytes).order(ByteOrder.LITTLE_ENDIAN)
        val totalCenEntries = buf.getShort(eocdOffset + 10).toInt() and 0xFFFF
        if (totalCenEntries > MAX_ZIP_SCAN_ENTRIES) {
            throw SkillPackageQuotaException("归档条目数超过安全扫描上限 ($MAX_ZIP_SCAN_ENTRIES)")
        }
        val cenOffsetLong = buf.getInt(eocdOffset + 16).toLong() and 0xFFFFFFFFL
        if (totalCenEntries > 0 && cenOffsetLong >= zipBytes.size) {
            throw SkillPackageFormatException("无效的 ZIP 压缩包：中央目录偏移越界")
        }

        val entryNames = LinkedHashSet<String>(totalCenEntries)
        var cursor = cenOffsetLong.toInt()
        var inspected = 0
        while (inspected < totalCenEntries) {
            if (cursor + 46 > zipBytes.size) {
                throw SkillPackageFormatException("无效的 ZIP 压缩包：中央目录条目截断")
            }
            val sig = buf.getInt(cursor)
            if (sig != 0x02014B50) {
                throw SkillPackageFormatException("无效的 ZIP 压缩包：中央目录签名损坏")
            }
            val nameLen = buf.getShort(cursor + 28).toInt() and 0xFFFF
            val extraLen = buf.getShort(cursor + 30).toInt() and 0xFFFF
            val commentLen = buf.getShort(cursor + 32).toInt() and 0xFFFF
            val externalAttr = buf.getInt(cursor + 38)
            if (cursor + 46 + nameLen + extraLen + commentLen > zipBytes.size) {
                throw SkillPackageFormatException("无效的 ZIP 压缩包：中央目录变长字段越界")
            }

            val entryName = String(zipBytes, cursor + 46, nameLen, StandardCharsets.UTF_8)
            val isDir = entryName.endsWith("/") || entryName.endsWith("\\")
            validateRawZipEntryName(entryName, isDir)

            val unixMode = (externalAttr ushr 16) and 0xFFFF
            if ((unixMode and 0xF000) == 0xA000) {
                throw SkillPackageSecurityException("ZIP 归档包含被禁止的符号链接条目: $entryName")
            }

            entryNames += entryName
            cursor += 46 + nameLen + extraLen + commentLen
            inspected++
        }
        return entryNames
    }

    private fun validateRawZipEntryName(rawName: String, isDirectory: Boolean): String? {
        if (rawName.isEmpty()) return null
        if (rawName.any { it == '\u0000' || it.isISOControl() }) {
            throw SkillPackageSecurityException("归档条目名称包含非法控制字符: $rawName")
        }
        if (rawName.startsWith('/') || rawName.startsWith('\\') || windowsDrivePrefix.containsMatchIn(rawName)) {
            throw SkillPackageSecurityException("归档条目不允许使用绝对路径: $rawName")
        }
        val trimmed = if (isDirectory) rawName.trimEnd('/', '\\') else rawName
        if (trimmed.isEmpty()) return null
        return normalizeAndValidateEntryPath(trimmed)
    }

    private fun normalizeAndValidateEntryPath(rawPath: String): String? {
        if (rawPath.isBlank()) return null
        if (rawPath.any { it == '\u0000' || it.isISOControl() }) {
            throw SkillPackageSecurityException("文件路径包含非法控制字符: $rawPath")
        }
        if (rawPath.startsWith('/') || rawPath.startsWith('\\') || windowsDrivePrefix.containsMatchIn(rawPath)) {
            throw SkillPackageSecurityException("技能包内不允许绝对路径: $rawPath")
        }

        val normalized = rawPath.replace('\\', '/')
        val rawSegments = normalized.split('/')
        val cleanedSegments = mutableListOf<String>()
        rawSegments.forEachIndexed { index, segment ->
            when {
                segment == ".." ->
                    throw SkillPackageSecurityException("检测到非法路径穿越 '..': $rawPath")
                segment == "." && index == 0 && rawSegments.size > 1 -> Unit
                segment == "." ->
                    throw SkillPackageSecurityException("检测到非法相对路径段 '.': $rawPath")
                segment.isEmpty() ->
                    throw SkillPackageSecurityException("检测到非法空路径段: $rawPath")
                else -> cleanedSegments += segment
            }
        }
        if (cleanedSegments.isEmpty()) return null
        return cleanedSegments.joinToString("/")
    }

    private fun shouldIgnorePackageFile(safeRelativePath: String): Boolean {
        val segments = safeRelativePath.split('/')
        if (segments.any { it == ".git" || it == "__MACOSX" }) return true
        val fileName = segments.last()
        if (fileName == ".DS_Store" || fileName == "Thumbs.db") return true
        if (fileName.equals(SkillSource.SOURCE_FILE_NAME, ignoreCase = true)) return true
        return false
    }

    private fun installExtractedFiles(
        files: Map<String, ByteArray>,
        defaultFallbackSlug: String?,
        expectedSkillName: String?,
        sourceFactory: (skillName: String, resolvedSubPath: String) -> SkillSource,
    ): List<ImportedSkillRecord> {
        if (files.isEmpty()) {
            throw SkillPackageFormatException("技能包为空或未找到任何有效文件")
        }

        val skillMdCandidates = files.keys
            .filter { it.substringAfterLast('/').equals("SKILL.md", ignoreCase = true) }
            .sortedWith(compareBy({ it.count { ch -> ch == '/' } }, { it }))

        if (skillMdCandidates.isEmpty()) {
            throw SkillPackageFormatException("技能包中缺少 SKILL.md")
        }

        val rootSkillMdPaths = mutableListOf<Pair<String, String>>()
        for (mdKey in skillMdCandidates) {
            val baseDir = mdKey.substringBeforeLast('/', missingDelimiterValue = "")
            val hasAncestor = rootSkillMdPaths.any { (ancestorBase, _) ->
                ancestorBase.isEmpty() || baseDir == ancestorBase || baseDir.startsWith("$ancestorBase/")
            }
            if (!hasAncestor) {
                rootSkillMdPaths += (baseDir to mdKey)
            }
        }

        data class PreparedSkillPackage(
            val normalized: NormalizedSkillDocument,
            val baseDir: String,
            val packageFiles: LinkedHashMap<String, ByteArray>,
        )

        val prepared = mutableListOf<PreparedSkillPackage>()
        for ((baseDir, mdKey) in rootSkillMdPaths) {
            val rawMdBytes = files[mdKey]
                ?: throw SkillPackageFormatException("无法读取 $mdKey")
            val rawMdText = decodeUtf8Strict(rawMdBytes, mdKey)
            val folderSlug = baseDir.substringAfterLast('/').takeIf { it.isNotBlank() } ?: defaultFallbackSlug
            val normalizedDoc = SkillValidator.validateOrNormalizePackage(
                content = rawMdText,
                fallbackFolderSlug = folderSlug,
            ).getOrElse { err ->
                throw SkillPackageFormatException("SKILL.md 校验失败 ($mdKey): ${err.message}", err)
            }

            if (expectedSkillName != null && rootSkillMdPaths.size > 1 && normalizedDoc.name != expectedSkillName) {
                continue
            }

            val scopedFiles = LinkedHashMap<String, ByteArray>()
            val normalizedMdBytes = normalizedDoc.content.toByteArray(Charsets.UTF_8)
            if (normalizedMdBytes.size.toLong() > MAX_SINGLE_FILE_BYTES) {
                throw SkillPackageQuotaException("SKILL.md 大小超过单文件上限 (2 MiB)")
            }
            scopedFiles["SKILL.md"] = normalizedMdBytes
            var skillTotalBytes = normalizedMdBytes.size.toLong()

            for ((path, content) in files) {
                if (path == mdKey) continue
                val rel = if (baseDir.isEmpty()) {
                    path
                } else if (path.startsWith("$baseDir/")) {
                    path.removePrefix("$baseDir/")
                } else {
                    continue
                }
                if (rel.equals("SKILL.md", ignoreCase = true)) continue
                if (SkillPaths.isInternalMetadataPath(rel)) continue
                if (scopedFiles.size + 1 > MAX_FILE_COUNT) {
                    throw SkillPackageQuotaException("技能 '${normalizedDoc.name}' 文件数超过上限 ($MAX_FILE_COUNT)")
                }
                if (content.size.toLong() > MAX_SINGLE_FILE_BYTES) {
                    throw SkillPackageQuotaException("文件 '$rel' 超过单文件大小上限 (2 MiB)")
                }
                skillTotalBytes += content.size
                if (skillTotalBytes > MAX_TOTAL_PACKAGE_BYTES) {
                    throw SkillPackageQuotaException("技能 '${normalizedDoc.name}' 总大小超过上限 (16 MiB)")
                }
                scopedFiles[rel] = content
            }

            prepared += PreparedSkillPackage(
                normalized = normalizedDoc,
                baseDir = baseDir,
                packageFiles = scopedFiles,
            )
        }

        if (prepared.isEmpty()) {
            throw SkillPackageFormatException(
                expectedSkillName?.let { "在更新源中未找到匹配的技能 '$it'" } ?: "未找到可安装的有效技能包"
            )
        }

        val seenNames = HashSet<String>()
        for (pkg in prepared) {
            if (!seenNames.add(pkg.normalized.name)) {
                throw SkillPackageFormatException("同一批次中包含重名技能: '${pkg.normalized.name}'")
            }
        }

        return prepared.map { pkg ->
            val initialSource = sourceFactory(pkg.normalized.name, pkg.baseDir)
            installSinglePackageAtomically(pkg.normalized, pkg.packageFiles, initialSource)
        }
    }

    private fun installSinglePackageAtomically(
        doc: NormalizedSkillDocument,
        packageFiles: Map<String, ByteArray>,
        newSource: SkillSource,
    ): ImportedSkillRecord {
        val skillsRoot = ensureSkillsRoot()
        val targetDir = SkillPaths.resolveSkillDir(skillsRoot, doc.name)
            ?: throw SkillPackageSecurityException("非法的目标技能目录名称: ${doc.name}")

        val previousSource = if (targetDir.isDirectory) SkillSource.readFrom(targetDir) else null
        val effectiveSource = if (previousSource != null) {
            newSource.copy(importedAtEpochMs = previousSource.importedAtEpochMs)
        } else {
            newSource
        }

        val stagingDir = createTempDir(skillsRoot, doc.name, "staging")
            ?: throw SkillPackageException("无法创建技能安装暂存目录: ${doc.name}")
        var backupDir: File? = null

        try {
            for ((relPath, bytes) in packageFiles) {
                val outFile = SkillPaths.resolveSkillFile(stagingDir, relPath)
                    ?: throw SkillPackageSecurityException("检测到越界技能文件路径: $relPath")
                val parent = outFile.parentFile
                    ?: throw SkillPackageException("无效的目标文件路径: $relPath")
                if (!parent.exists() && !parent.mkdirs()) {
                    throw SkillPackageException("无法创建子目录: ${parent.path}")
                }
                outFile.writeBytes(bytes)
                if (relPath.startsWith("scripts/") || hasShebang(bytes)) {
                    outFile.setExecutable(true, false)
                }
            }

            val sourceMetaFile = SkillPaths.resolveSkillFile(stagingDir, SkillSource.SOURCE_FILE_NAME)
                ?: throw SkillPackageException("无法写入技能来源元数据")
            sourceMetaFile.writeBytes(effectiveSource.toJsonBytes())

            if (!stagingDir.resolve("SKILL.md").isFile) {
                throw SkillPackageFormatException("暂存目录缺少 SKILL.md")
            }

            if (targetDir.exists()) {
                if (SkillPaths.isSymbolicLinkSafe(targetDir.toPath())) {
                    throw SkillPackageSecurityException("目标技能目录是符号链接，拒绝覆盖: ${doc.name}")
                }
                backupDir = createTempDir(skillsRoot, doc.name, "backup")
                    ?: throw SkillPackageException("无法创建旧版本备份目录: ${doc.name}")
                SafeDelete.deleteTree(backupDir)
                if (!targetDir.renameTo(backupDir)) {
                    throw SkillPackageException("无法替换既有技能目录: ${doc.name}")
                }
            }

            if (!stagingDir.renameTo(targetDir)) {
                if (backupDir != null && !targetDir.exists()) {
                    backupDir.renameTo(targetDir)
                }
                throw SkillPackageException("原子提交技能目录失败: ${doc.name}")
            }

            backupDir?.let { SafeDelete.deleteTree(it) }
            return ImportedSkillRecord(
                name = doc.name,
                description = doc.description,
                skillDir = targetDir,
                source = effectiveSource,
                bundledFiles = SkillPaths.listBundledFiles(targetDir),
            )
        } catch (e: Throwable) {
            if (backupDir != null && backupDir.exists() && !targetDir.exists()) {
                backupDir.renameTo(targetDir)
            }
            if (e is SkillPackageException) throw e
            throw SkillPackageException("安装技能 '${doc.name}' 失败: ${e.message}", e)
        } finally {
            if (stagingDir.exists()) {
                SafeDelete.deleteTree(stagingDir)
            }
            if (backupDir?.exists() == true && targetDir.exists()) {
                SafeDelete.deleteTree(backupDir)
            }
        }
    }

    private fun hasShebang(bytes: ByteArray): Boolean =
        bytes.size >= 2 && bytes[0] == '#'.code.toByte() && bytes[1] == '!'.code.toByte()

    private fun decodeUtf8Strict(bytes: ByteArray, label: String): String {
        if (bytes.any { it.toInt() == 0 }) {
            throw SkillPackageFormatException("$label 包含二进制空字节，不是有效 UTF-8 文本")
        }
        return try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (e: CharacterCodingException) {
            throw SkillPackageFormatException("$label 不是有效的 UTF-8 文本", e)
        }
    }

    private fun readBoundedBytes(
        input: InputStream,
        maxBytes: Long,
        quotaMessage: String,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) {
                throw SkillPackageQuotaException(quotaMessage)
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun combineSubPaths(outer: String, inner: String): String {
        val a = outer.trim('/')
        val b = inner.trim('/')
        return when {
            a.isEmpty() -> b
            b.isEmpty() -> a
            else -> "$a/$b"
        }
    }

    private fun ensureSkillsRoot(): File {
        val root = skillsRootProvider()
        if (!root.exists() && !root.mkdirs()) {
            throw SkillPackageException("无法创建技能根目录: ${root.path}")
        }
        if (SkillPaths.isSymbolicLinkSafe(root.toPath())) {
            throw SkillPackageSecurityException("技能根目录不允许为符号链接")
        }
        return root
    }

    private fun createTempDir(skillsRoot: File, skillName: String, suffix: String): File? {
        val safeToken = SkillValidator.normalizeSlug(skillName) ?: "skill"
        repeat(100) { attempt ->
            val candidate = skillsRoot.resolve(".$safeToken.$suffix.$attempt.${System.nanoTime()}.tmp")
            if (!candidate.exists() && candidate.mkdirs()) {
                return candidate
            }
        }
        return null
    }
}
