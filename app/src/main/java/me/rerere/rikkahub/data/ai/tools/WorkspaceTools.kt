package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.DiffMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.service.BackgroundShellManager
import me.rerere.rikkahub.service.BackgroundShellTask
import me.rerere.rikkahub.utils.generateUnifiedDiff
import me.rerere.workspace.WorkspaceCapabilities
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceMountUnavailableException
import me.rerere.workspace.WorkspaceStorageArea
import org.koin.java.KoinJavaComponent.getKoin
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.CopyOption
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlin.uuid.Uuid

private const val SHELL_TIMEOUT_MAX_SECONDS = 600L
private const val MAX_READ_FILE_BYTES = 8L * 1024 * 1024
private const val MAX_SEARCHABLE_NOTE_BYTES = 2L * 1024 * 1024
private const val MAX_SCANNED_NOTES = 2_000
internal const val DEFAULT_MAX_NOTE_SEARCH_RESULTS = 20
internal const val MAX_NOTE_SEARCH_RESULTS = 50
internal const val MAX_NOTE_SNIPPET_CHARS = 240

val WorkspaceToolDefaultApprovals: Map<String, Boolean> = mapOf(
    "workspace_read_file" to false,
    "workspace_search_notes" to false,
    "workspace_write_file" to false,
    "workspace_edit_file" to false,
    "workspace_shell" to true,
)

/** 直接写文件的工具, 只在支持 [WorkspaceCapabilities.fileWriteTools] 的工作区提供 */
val WorkspaceFileWriteToolNames: Set<String> = setOf("workspace_write_file", "workspace_edit_file")

fun resolveWorkspaceToolApproval(name: String, overrides: Map<String, Boolean>): Boolean =
    overrides[name] ?: WorkspaceToolDefaultApprovals[name] ?: false

/** 拒绝写入、修改或删除 `.obsidian/` 下的 Obsidian 配置/插件文件 */
class ObsidianProtectedPathException(
    val protectedPath: String,
) : IllegalArgumentException(
    "Refusing to modify protected Obsidian configuration path (.obsidian): $protectedPath"
)

private val MARKDOWN_NOTE_EXTENSIONS = setOf("md", "markdown")
private val SKIPPED_NOTE_SEARCH_DIRS = setOf(".obsidian", ".git", "node_modules", ".trash")

fun isMarkdownNotePath(path: String): Boolean {
    val fileName = path.replace('\\', '/').trimEnd('/').substringAfterLast('/')
    val ext = fileName.substringAfterLast('.', "").lowercase()
    return ext in MARKDOWN_NOTE_EXTENSIONS
}

/** 判断路径的任意段是否指向 `.obsidian` 目录 (在 Android 共享存储上大小写不敏感) */
fun isObsidianProtectedPath(path: String): Boolean {
    val normalizedSeparators = path.replace('\\', '/').trim()
    if (normalizedSeparators.isEmpty()) return false
    if (normalizedSeparators.split('/').any { it.equals(".obsidian", ignoreCase = true) }) {
        return true
    }
    val segments = ArrayDeque<String>()
    for (segment in normalizedSeparators.split('/')) {
        when (segment) {
            "", "." -> Unit
            ".." -> if (segments.isNotEmpty()) segments.removeLast()
            else -> segments.addLast(segment)
        }
    }
    return segments.any { it.equals(".obsidian", ignoreCase = true) }
}

/**
 * 写入/编辑/删除前强制检查目标路径不在 `.obsidian/` 内:
 * 1) 原始词法段检查;
 * 2) POSIX `..` 规范化检查 (越过根目录直接报错);
 * 3) PRoot guest 软链解析检查 ([WorkspaceLayout.pathResolver]);
 * 4) 宿主机真实路径 ([File.canonicalPath]) 软链落点检查。
 */
fun requireNotObsidianProtectedPath(
    path: String,
    layout: WorkspaceLayout? = null,
    resolvedHostFile: File? = null,
) {
    val trimmed = path.replace('\\', '/').trim()
    require(trimmed.isNotBlank()) { "Path is required" }
    require(!trimmed.contains('\u0000')) { "Path contains invalid NUL character" }
    if (isObsidianProtectedPath(trimmed)) {
        throw ObsidianProtectedPathException(path)
    }
    if (trimmed.startsWith("/")) {
        val normalized = normalizeAbsoluteWorkspacePath(trimmed)
        if (isObsidianProtectedPath(normalized)) {
            throw ObsidianProtectedPathException(path)
        }
        val resolver = layout?.pathResolver
        if (resolver != null) {
            val resolvedGuest = resolver.resolve(normalized)
                ?: throw IllegalArgumentException("Cannot resolve workspace path (invalid or circular symlink): $path")
            if (isObsidianProtectedPath(resolvedGuest)) {
                throw ObsidianProtectedPathException(path)
            }
        }
    } else {
        val normalizedRel = normalizeRelativeWorkspacePath(trimmed)
        if (isObsidianProtectedPath(normalizedRel)) {
            throw ObsidianProtectedPathException(path)
        }
    }
    if (resolvedHostFile != null) {
        if (isObsidianProtectedPath(resolvedHostFile.path)) {
            throw ObsidianProtectedPathException(path)
        }
        val canonical = try {
            resolvedHostFile.canonicalPath
        } catch (e: IOException) {
            throw IllegalArgumentException("Cannot resolve canonical target path: $path", e)
        }
        if (isObsidianProtectedPath(canonical)) {
            throw ObsidianProtectedPathException(path)
        }
    }
}

internal fun normalizeAbsoluteWorkspacePath(path: String): String {
    val cleaned = path.replace('\\', '/').trim()
    require(cleaned.startsWith("/")) { "Path must be absolute: $path" }
    val segments = ArrayDeque<String>()
    for (segment in cleaned.split('/')) {
        when (segment) {
            "", "." -> Unit
            ".." -> {
                if (segments.isEmpty()) {
                    throw IllegalArgumentException("Path escapes workspace root: $path")
                }
                segments.removeLast()
            }
            else -> segments.addLast(segment)
        }
    }
    return if (segments.isEmpty()) "/" else "/" + segments.joinToString("/")
}

internal fun normalizeRelativeWorkspacePath(path: String): String {
    val cleaned = path.replace('\\', '/').trim().trimStart('/')
    val segments = ArrayDeque<String>()
    for (segment in cleaned.split('/')) {
        when (segment) {
            "", "." -> Unit
            ".." -> {
                if (segments.isEmpty()) {
                    throw IllegalArgumentException("Relative path escapes target root: $path")
                }
                segments.removeLast()
            }
            else -> segments.addLast(segment)
        }
    }
    return segments.joinToString("/")
}

internal fun defaultAtomicStageWriter(stageFile: File, bytes: ByteArray) {
    FileOutputStream(stageFile).use { out ->
        out.write(bytes)
        out.flush()
        out.fd.sync()
    }
}

/**
 * 对本地宿主机上的 Markdown 笔记执行阶段化校验后再原子替换目标文件:
 * 1) 先拒绝 `.obsidian/` 路径 (含软链真实落点);
 * 2) 将完整内容写入同目录隐藏 `.stage-<uuid>.tmp` 并 fsync;
 * 3) 校验临时文件大小与字节内容完全一致, 任何中途错误直接清理临时文件且绝不截断原文件为 0 字节;
 * 4) 通过 `Files.move(..., ATOMIC_MOVE)` (不支持时退化为同目录 `Files.move`) 替换目标文件。
 */
fun writeMarkdownFileAtomically(
    targetFile: File,
    guestPath: String = targetFile.path,
    text: String,
    overwrite: Boolean = true,
    stageWriter: (File, ByteArray) -> Unit = ::defaultAtomicStageWriter,
): WorkspaceFileEntry {
    requireNotObsidianProtectedPath(guestPath, resolvedHostFile = targetFile)
    require(!text.contains('\u0000')) { "Markdown note content cannot contain NUL bytes: $guestPath" }
    val expectedBytes = text.toByteArray(Charsets.UTF_8)
    require(expectedBytes.size <= MAX_READ_FILE_BYTES) {
        "Markdown note is too large to write: ${expectedBytes.size} bytes"
    }
    if (targetFile.exists()) {
        require(targetFile.isFile) { "Path is not a file: $guestPath" }
        require(overwrite) { "File already exists: $guestPath" }
    }
    val parentDir = targetFile.parentFile
        ?: throw IllegalArgumentException("Target file has no parent directory: $guestPath")
    if (!parentDir.exists()) {
        parentDir.mkdirs()
    }
    require(parentDir.isDirectory) { "Parent directory does not exist or is not accessible: ${parentDir.path}" }
    requireNotObsidianProtectedPath(guestPath, resolvedHostFile = targetFile)

    val stageFile = File(parentDir, ".${targetFile.name}.stage-${UUID.randomUUID()}.tmp")
    try {
        stageWriter(stageFile, expectedBytes)
        if (!stageFile.isFile) {
            throw IOException("Staged Markdown file was not created: $guestPath")
        }
        val actualLength = stageFile.length()
        if (actualLength != expectedBytes.size.toLong()) {
            throw IOException(
                "Staged Markdown write incomplete ($actualLength != ${expectedBytes.size} bytes): $guestPath"
            )
        }
        val actualBytes = stageFile.readBytes()
        if (!actualBytes.contentEquals(expectedBytes)) {
            throw IOException("Staged Markdown verification mismatch: $guestPath")
        }
        if (!overwrite && targetFile.exists()) {
            throw IllegalArgumentException("File already exists: $guestPath")
        }
        moveStagedFile(stageFile, targetFile, overwrite)
        return WorkspaceFileEntry(
            path = guestPath,
            name = targetFile.name,
            isDirectory = false,
            sizeBytes = targetFile.length(),
            updatedAt = targetFile.lastModified(),
        )
    } finally {
        if (stageFile.exists()) {
            runCatching { stageFile.delete() }
        }
    }
}

private fun moveStagedFile(stageFile: File, targetFile: File, overwrite: Boolean) {
    val atomicOpts = buildList<CopyOption> {
        add(StandardCopyOption.ATOMIC_MOVE)
        if (overwrite) add(StandardCopyOption.REPLACE_EXISTING)
    }.toTypedArray()
    try {
        Files.move(stageFile.toPath(), targetFile.toPath(), *atomicOpts)
    } catch (_: AtomicMoveNotSupportedException) {
        val fallbackOpts = if (overwrite) {
            arrayOf<CopyOption>(StandardCopyOption.REPLACE_EXISTING)
        } else {
            emptyArray()
        }
        Files.move(stageFile.toPath(), targetFile.toPath(), *fallbackOpts)
    }
}

/**
 * 在工作区内安全写入文本文件:
 * - 对所有路径强制执行 `.obsidian/` 保护;
 * - 对 `.md` / `.markdown` 强制执行阶段化校验 + 原子替换, 避免异常截断既有笔记。
 */
internal suspend fun writeWorkspaceTextSafely(
    workspaceRepository: WorkspaceRepository,
    workspaceId: String,
    layout: WorkspaceLayout,
    rawPath: String,
    text: String,
    overwrite: Boolean,
): WorkspaceFileEntry {
    requireNotObsidianProtectedPath(rawPath, layout = layout)
    val normalizedPath = normalizeAbsoluteWorkspacePath(rawPath)
    val effectivePath = layout.pathResolver?.resolve(normalizedPath) ?: normalizedPath
    requireNotObsidianProtectedPath(effectivePath)

    if (!isMarkdownNotePath(effectivePath) && !isMarkdownNotePath(normalizedPath)) {
        return workspaceRepository.writeAbsoluteText(workspaceId, rawPath, text, overwrite)
    }

    val workspace = workspaceRepository.getById(workspaceId)
        ?: error("Workspace not found: $workspaceId")

    if (!workspace.isSsh()) {
        // 1) 命中已挂载的共享存储目录 (如 Obsidian Vault)
        val matchedMount = workspace.storageMountList()
            .sortedByDescending { it.path.length }
            .firstOrNull { mount ->
                effectivePath == mount.path || effectivePath.startsWith("${mount.path}/")
            }
        if (matchedMount != null) {
            val mountRoot = File(matchedMount.path)
            if (!mountRoot.isDirectory) {
                throw WorkspaceMountUnavailableException(listOf(matchedMount.path))
            }
            val rel = effectivePath.removePrefix(matchedMount.path).trimStart('/')
            require(rel.isNotBlank()) { "Path is not a file: $rawPath" }
            val hostTarget = File(mountRoot, rel)
            return writeMarkdownFileAtomically(
                targetFile = hostTarget,
                guestPath = normalizedPath,
                text = text,
                overwrite = overwrite,
            )
        }

        // 2) 命中工作区自有文件区 (/workspace)
        val wsDir = layout.workspaceDir.trimEnd('/')
        if (effectivePath.startsWith("$wsDir/")) {
            val rel = effectivePath.removePrefix("$wsDir/").trimStart('/')
            require(rel.isNotBlank()) { "Path is not a file: $rawPath" }
            return writeLocalWorkspaceAreaMarkdownAtomically(
                workspaceRepository = workspaceRepository,
                workspaceId = workspaceId,
                relativePath = rel,
                guestPath = normalizedPath,
                text = text,
                overwrite = overwrite,
            )
        }
    }

    // 3) 远程 SSH 工作区或 Rootfs Linux 内部路径: 在远端同目录写入临时文件校验字节数后再 mv
    return writeShellMarkdownAtomically(
        workspaceRepository = workspaceRepository,
        workspaceId = workspaceId,
        path = normalizedPath,
        text = text,
        overwrite = overwrite,
    )
}

/**
 * 向工作区自有 FILES 区写入 Markdown 文件 (支持 Share-to-Vault 一键速存及 `workspace_write_file`),
 * 通过同目录隐藏探针定位宿主机目录后交由 [writeMarkdownFileAtomically] 完成阶段校验与原子替换。
 */
suspend fun writeLocalWorkspaceAreaMarkdownAtomically(
    workspaceRepository: WorkspaceRepository,
    workspaceId: String,
    relativePath: String,
    guestPath: String? = null,
    text: String,
    overwrite: Boolean = true,
): WorkspaceFileEntry {
    val cleanRel = normalizeRelativeWorkspacePath(relativePath)
    require(cleanRel.isNotBlank()) { "Relative path is required" }
    requireNotObsidianProtectedPath(cleanRel)
    val parentRel = cleanRel.substringBeforeLast('/', "")
    val fileName = cleanRel.substringAfterLast('/')
    val probeName = ".$fileName.probe-${UUID.randomUUID()}.tmp"
    val probeRel = if (parentRel.isEmpty()) probeName else "$parentRel/$probeName"
    workspaceRepository.writeText(workspaceId, probeRel, "", overwrite = true)
    val probeFile = try {
        workspaceRepository.resolveFile(workspaceId, WorkspaceStorageArea.FILES, probeRel)
            ?: error("Local workspace files directory is unavailable for $cleanRel")
    } finally {
        runCatching { workspaceRepository.deleteFile(workspaceId, WorkspaceStorageArea.FILES, probeRel, recursive = false) }
    }
    val targetFile = File(probeFile.parentFile, fileName)
    return writeMarkdownFileAtomically(
        targetFile = targetFile,
        guestPath = guestPath ?: cleanRel,
        text = text,
        overwrite = overwrite,
    )
}

private suspend fun writeShellMarkdownAtomically(
    workspaceRepository: WorkspaceRepository,
    workspaceId: String,
    path: String,
    text: String,
    overwrite: Boolean,
): WorkspaceFileEntry {
    requireNotObsidianProtectedPath(path)
    require(!text.contains('\u0000')) { "Markdown note content cannot contain NUL bytes: $path" }
    val bytes = text.toByteArray(Charsets.UTF_8)
    require(bytes.size <= MAX_READ_FILE_BYTES) {
        "Markdown note is too large to write: ${bytes.size} bytes"
    }
    val pathQ = shellSingleQuote(path)
    val stagePath = buildString {
        val dir = path.substringBeforeLast('/', "").ifEmpty { "/" }
        val name = path.substringAfterLast('/')
        append(if (dir == "/") "" else dir)
        append("/.")
        append(name)
        append(".stage-")
        append(UUID.randomUUID())
        append(".tmp")
    }
    val stageQ = shellSingleQuote(stagePath)
    val overwriteFlag = if (overwrite) 1 else 0
    val script = """
        cleanup() { rm -f -- $stageQ; }
        trap cleanup EXIT
        if [ -e $pathQ ] && [ $overwriteFlag = 0 ]; then
          printf '%s\n' ${shellSingleQuote("File already exists: $path")} >&2
          exit 1
        fi
        if [ -e $pathQ ] && [ ! -f $pathQ ]; then
          printf '%s\n' ${shellSingleQuote("Path is not a file: $path")} >&2
          exit 1
        fi
        parent=${'$'}(dirname -- $pathQ) || exit 1
        mkdir -p -- "${'$'}parent" || exit 1
        cat > $stageQ || exit 1
        actual_size=${'$'}(wc -c < $stageQ | tr -d '[:space:]') || exit 1
        if [ "${'$'}actual_size" != "${bytes.size}" ]; then
          printf '%s\n' ${shellSingleQuote("Staged Markdown size mismatch for $path")} >&2
          exit 1
        fi
        if [ $overwriteFlag = 0 ] && [ -e $pathQ ]; then
          printf '%s\n' ${shellSingleQuote("File already exists: $path")} >&2
          exit 1
        fi
        mv -f -- $stageQ $pathQ || exit 1
        entry_mtime=${'$'}(stat -c '%Y' -- $pathQ 2>/dev/null || date +%s)
        printf '%s\0%s\0' "${bytes.size}" "${'$'}entry_mtime"
    """.trimIndent()
    val result = workspaceRepository.executeCommand(
        id = workspaceId,
        command = script,
        cwd = "",
        timeoutMillis = WorkspaceManager.DEFAULT_COMMAND_TIMEOUT_MS,
        stdin = bytes,
    )
    if (result.timedOut) error("Atomic Markdown write timed out: $path")
    if (result.exitCode != 0) {
        val message = result.stderr.ifBlank { result.stdout }.trim()
        error(if (message.isBlank()) "Atomic Markdown write failed (${result.exitCode}): $path" else message)
    }
    val parts = result.stdout.split('\u0000').dropLastWhile { it.isEmpty() }
    val sizeBytes = parts.getOrNull(0)?.toLongOrNull() ?: bytes.size.toLong()
    val updatedAt = (parts.getOrNull(1)?.toLongOrNull() ?: (System.currentTimeMillis() / 1_000L)) * 1_000L
    return WorkspaceFileEntry(
        path = path,
        name = path.substringAfterLast('/').ifBlank { path },
        isDirectory = false,
        sizeBytes = sizeBytes,
        updatedAt = updatedAt,
    )
}

private fun shellSingleQuote(value: String): String =
    "'" + value.replace("'", "'\"'\"'") + "'"

suspend fun createWorkspaceTools(
    workspaceId: String?,
    workspaceRepository: WorkspaceRepository,
    cwd: String? = null,
    conversationId: Uuid? = null,
    backgroundShellManager: BackgroundShellManager? = null,
): List<Tool> {
    if (workspaceId.isNullOrBlank()) return emptyList()
    val layout = workspaceRepository.layout(workspaceId) ?: return emptyList()
    val workspace = workspaceRepository.getById(workspaceId) ?: return emptyList()
    val approvalOverrides = workspace.toolApprovalOverrides()
    fun needsApproval(name: String) = resolveWorkspaceToolApproval(name, approvalOverrides)

    val shellCwd = cwd?.let(layout::relativeToWorkspace)
    // 后台命令按会话归属, 没有会话时不提供
    val background = backgroundShellManager
        ?.takeIf { workspace.capabilities().backgroundShell }
        ?.let { manager -> conversationId?.let { BackgroundShell(manager, it) } }

    return buildList {
        add(createReadFileTool(workspaceId, layout, ::needsApproval, workspaceRepository))
        add(createSearchNotesTool(workspaceId, layout, ::needsApproval, workspaceRepository))
        if (workspace.capabilities().fileWriteTools) {
            add(createWriteFileTool(workspaceId, layout, ::needsApproval, workspaceRepository))
            add(createEditFileTool(workspaceId, layout, ::needsApproval, workspaceRepository))
        }
        add(createShellTool(workspaceId, layout, ::needsApproval, workspaceRepository, shellCwd, background))
        if (background != null) {
            add(createShellOutputTool(background))
            add(createShellKillTool(background))
        }
    }
}

private val IMAGE_EXTENSIONS = setOf(
    "png", "jpg", "jpeg", "gif", "webp", "bmp", "svg", "heic", "heif", "avif", "ico",
)

private fun String.isImagePath(): Boolean =
    substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS

private fun createReadFileTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_read_file",
    description = """
        Read a file using the assistant's bound workspace Rootfs. Paths must be absolute inside Rootfs.
        Use ${layout.workspaceDir} for the workspace files area.
        Supports UTF-8 text files and image files (png, jpg, jpeg, gif, webp, bmp, svg, heic, heif, avif, ico).
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(layout, required = true)
            },
            required = listOf("path"),
        )
    },
    needsApproval = { needsApproval("workspace_read_file") },
    execute = {
        val path = it.jsonObject.absolutePath("path")
        if (path.isImagePath()) {
            workspaceRepository.readImageInRootfs(workspaceId, path)
        } else {
            val text = workspaceRepository.readTextInRootfs(workspaceId, path)
            listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("path", path)
                        put("text", text)
                    }.toString()
                )
            )
        }
    },
)

private fun createSearchNotesTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_search_notes",
    description = """
        Search Markdown notes (.md / .markdown) across the bound workspace and mounted Obsidian/Markdown vaults.
        Matches note title/filename, YAML frontmatter tags, # headings, and full-text snippets while skipping .obsidian/, .git/, node_modules/, and binary files.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("query", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "Keywords or phrase to search across note title, filename, YAML tags, # headings, and body text. Optional if tag is provided."
                    )
                })
                put("tag", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "Optional YAML frontmatter tag filter (e.g. 'project' or '#work')."
                    )
                })
                putPathProperty(layout, required = false)
                put("max_results", buildJsonObject {
                    put("type", "integer")
                    put(
                        "description",
                        "Maximum matches to return. Defaults to $DEFAULT_MAX_NOTE_SEARCH_RESULTS, max $MAX_NOTE_SEARCH_RESULTS."
                    )
                })
            },
            required = emptyList(),
        )
    },
    needsApproval = { needsApproval("workspace_search_notes") },
    execute = {
        val params = it.jsonObject
        val query = params.string("query")?.trim().orEmpty()
        val tag = params.string("tag")?.trim()?.removePrefix("#")?.trim().orEmpty()
        require(query.isNotEmpty() || tag.isNotEmpty()) {
            "Provide at least a non-blank query or tag for workspace_search_notes"
        }
        val scopePath = params.string("path")
            ?.replace('\\', '/')
            ?.trim()
            ?.takeIf { raw -> raw.isNotEmpty() }
            ?.let { raw ->
                require(raw.startsWith("/")) { "path must be an absolute path inside Rootfs" }
                require(!raw.contains('\u0000')) { "path contains invalid character" }
                normalizeAbsoluteWorkspacePath(raw)
            }
        val maxResults = (params.string("max_results")?.toIntOrNull() ?: DEFAULT_MAX_NOTE_SEARCH_RESULTS)
            .coerceIn(1, MAX_NOTE_SEARCH_RESULTS)

        val response = executeWorkspaceNoteSearch(
            workspaceRepository = workspaceRepository,
            workspaceId = workspaceId,
            layout = layout,
            query = query,
            tagFilter = tag.ifEmpty { null },
            scopePath = scopePath,
            maxResults = maxResults,
        )
        listOf(UIMessagePart.Text(response.toJson().toString()))
    },
)

private fun createWriteFileTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_write_file",
    description = """
        Write a UTF-8 text file using the assistant's bound workspace Rootfs. Paths must be absolute inside Rootfs.
        Use ${layout.workspaceDir} for the workspace files area. Paths under .obsidian/ are protected and refused.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(layout, required = true)
                put("text", buildJsonObject {
                    put("type", "string")
                    put("description", "UTF-8 text content to write")
                })
                put("overwrite", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Whether to overwrite an existing file. Defaults to true.")
                })
            },
            required = listOf("path", "text"),
        )
    },
    needsApproval = { needsApproval("workspace_write_file") || it.pathOutsideWritableRoots(layout, "path") },
    execute = {
        val params = it.jsonObject
        val path = params.absolutePath("path")
        val text = params.string("text") ?: error("text is required")
        val overwrite = params["overwrite"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: true
        val entry = writeWorkspaceTextSafely(
            workspaceRepository = workspaceRepository,
            workspaceId = workspaceId,
            layout = layout,
            rawPath = path,
            text = text,
            overwrite = overwrite,
        )
        listOf(UIMessagePart.Text(entry.toJson().toString()))
    },
)

private fun createEditFileTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_edit_file",
    description = """
        Edit a UTF-8 text file using the assistant's bound workspace Rootfs. Paths must be absolute inside Rootfs.
        Use ${layout.workspaceDir} for the workspace files area. Paths under .obsidian/ are protected and refused.
        Provide old_text and new_text. By default old_text must occur exactly once; set replace_all=true to replace every occurrence.
        If no exact match is found, whitespace-tolerant line matching is attempted automatically.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(layout, required = true)
                put("old_text", buildJsonObject {
                    put("type", "string")
                    put("description", "Exact text to replace")
                })
                put("new_text", buildJsonObject {
                    put("type", "string")
                    put("description", "Replacement text")
                })
                put("replace_all", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Whether to replace every occurrence. Defaults to false.")
                })
            },
            required = listOf("path", "old_text", "new_text"),
        )
    },
    needsApproval = { needsApproval("workspace_edit_file") || it.pathOutsideWritableRoots(layout, "path") },
    execute = {
        val params = it.jsonObject
        val path = params.absolutePath("path")
        requireNotObsidianProtectedPath(path, layout = layout)
        val oldText = params.string("old_text") ?: error("old_text is required")
        val newText = params.string("new_text") ?: error("new_text is required")
        val replaceAll = params["replace_all"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
        require(oldText.isNotEmpty()) { "old_text must not be empty" }

        val original = workspaceRepository.readTextInRootfs(workspaceId, path)
        // 逐级尝试 exact -> line_trimmed -> block_anchor 替换器, 见 TextReplacers.kt
        val result = try {
            replaceText(original, oldText, newText, replaceAll)
        } catch (e: IllegalArgumentException) {
            error("${e.message} (path: $path)")
        }
        val entry = writeWorkspaceTextSafely(
            workspaceRepository = workspaceRepository,
            workspaceId = workspaceId,
            layout = layout,
            rawPath = path,
            text = result.updated,
            overwrite = true,
        )
        val diff = generateUnifiedDiff(original, result.updated, entry.path)
        listOf(
            UIMessagePart.Text(
                text = buildJsonObject {
                    put("path", entry.path)
                    put("replacements", result.replacements)
                    if (result.strategy != ExactReplacer.name) put("matchStrategy", result.strategy)
                    put("sizeBytes", entry.sizeBytes)
                    put("updatedAt", entry.updatedAt)
                }.toString(),
                // diff 存入 metadata 供 UI 渲染 diff view, 不会随工具结果发送给模型端
                metadata = diff?.let { d -> DiffMetadata(diff = d).toMetadata() },
            )
        )
    },
)

data class MarkdownSearchRoot(
    val guestRootPath: String,
    val directory: File,
)

data class ParsedMarkdownNote(
    val title: String,
    val frontmatterTags: List<String>,
    val headings: List<Pair<Int, String>>,
    val bodyStartLine: Int,
)

data class MarkdownNoteMatch(
    val path: String,
    val title: String,
    val tags: List<String>,
    val matchedOn: List<String>,
    val headings: List<String>,
    val line: Int?,
    val snippet: String,
    internal val score: Int,
)

data class MarkdownNoteSearchResponse(
    val query: String,
    val tagFilter: String?,
    val totalMatches: Int,
    val scannedNotes: Int,
    val truncated: Boolean,
    val results: List<MarkdownNoteMatch>,
) {
    fun toJson() = buildJsonObject {
        put("query", query)
        tagFilter?.let { put("tag", it) }
        put("totalMatches", totalMatches)
        put("scannedNotes", scannedNotes)
        put("truncated", truncated)
        put(
            "results",
            JsonArray(
                results.map { item ->
                    buildJsonObject {
                        put("path", item.path)
                        put("title", item.title)
                        put("tags", JsonArray(item.tags.map(::JsonPrimitive)))
                        put("matchedOn", JsonArray(item.matchedOn.map(::JsonPrimitive)))
                        put("headings", JsonArray(item.headings.map(::JsonPrimitive)))
                        item.line?.let { put("line", it) }
                        put("snippet", item.snippet)
                    }
                }
            ),
        )
    }
}

private data class CandidateNoteSource(
    val guestPath: String,
    val fileName: String,
    val readBytes: suspend () -> ByteArray?,
)

private suspend fun executeWorkspaceNoteSearch(
    workspaceRepository: WorkspaceRepository,
    workspaceId: String,
    layout: WorkspaceLayout,
    query: String,
    tagFilter: String?,
    scopePath: String?,
    maxResults: Int,
): MarkdownNoteSearchResponse {
    val workspace = workspaceRepository.getById(workspaceId)
        ?: error("Workspace not found: $workspaceId")

    val sources = LinkedHashMap<String, CandidateNoteSource>()
    var truncatedByScanCap = false

    fun canAddMore(): Boolean {
        if (sources.size >= MAX_SCANNED_NOTES) {
            truncatedByScanCap = true
            return false
        }
        return true
    }

    if (!workspace.isSsh()) {
        val wsRoot = layout.workspaceDir.trimEnd('/')
        val mounts = workspace.storageMountList().sortedByDescending { it.path.length }

        val matchedMountForScope = scopePath?.let { target ->
            mounts.firstOrNull { m -> target == m.path || target.startsWith("${m.path}/") }
        }

        if (scopePath == null) {
            collectWorkspaceFilesAreaSources(
                workspaceRepository = workspaceRepository,
                workspaceId = workspaceId,
                wsRoot = wsRoot,
                startRel = "",
                sources = sources,
                canAddMore = ::canAddMore,
            )
            for (mount in mounts) {
                if (!canAddMore()) break
                val dir = File(mount.path)
                if (dir.isDirectory) {
                    collectHostDirectorySources(
                        guestRoot = mount.path,
                        hostRoot = dir,
                        sources = sources,
                        canAddMore = ::canAddMore,
                    )
                }
            }
        } else if (matchedMountForScope != null) {
            val rel = scopePath.removePrefix(matchedMountForScope.path).trimStart('/')
            requireNotObsidianProtectedPath(scopePath)
            val targetHost = if (rel.isEmpty()) File(matchedMountForScope.path) else File(matchedMountForScope.path, rel)
            require(targetHost.exists()) { "Search path does not exist: $scopePath" }
            if (targetHost.isFile) {
                if (isMarkdownNotePath(targetHost.name)) {
                    sources[scopePath] = hostFileCandidateSource(scopePath, targetHost)
                }
            } else {
                collectHostDirectorySources(
                    guestRoot = scopePath.trimEnd('/'),
                    hostRoot = targetHost,
                    sources = sources,
                    canAddMore = ::canAddMore,
                )
            }
        } else if (scopePath == wsRoot || scopePath.startsWith("$wsRoot/")) {
            requireNotObsidianProtectedPath(scopePath)
            val rel = scopePath.removePrefix(wsRoot).trimStart('/')
            if (rel.isNotEmpty() && isMarkdownNotePath(rel)) {
                val resolved = runCatching {
                    workspaceRepository.resolveFile(workspaceId, WorkspaceStorageArea.FILES, rel)
                }.getOrNull()
                if (resolved != null && resolved.isFile) {
                    sources[scopePath] = hostFileCandidateSource(scopePath, resolved)
                } else {
                    collectWorkspaceFilesAreaSources(
                        workspaceRepository = workspaceRepository,
                        workspaceId = workspaceId,
                        wsRoot = wsRoot,
                        startRel = rel,
                        sources = sources,
                        canAddMore = ::canAddMore,
                    )
                }
            } else {
                collectWorkspaceFilesAreaSources(
                    workspaceRepository = workspaceRepository,
                    workspaceId = workspaceId,
                    wsRoot = wsRoot,
                    startRel = rel,
                    sources = sources,
                    canAddMore = ::canAddMore,
                )
            }
        } else {
            collectShellNoteSources(
                workspaceRepository = workspaceRepository,
                workspaceId = workspaceId,
                searchRoot = scopePath,
                sources = sources,
                canAddMore = ::canAddMore,
            )
        }
    } else {
        collectShellNoteSources(
            workspaceRepository = workspaceRepository,
            workspaceId = workspaceId,
            searchRoot = scopePath ?: layout.workspaceDir,
            sources = sources,
            canAddMore = ::canAddMore,
        )
    }

    return evaluateMarkdownNoteSearch(
        sources = sources.values.toList(),
        query = query,
        tagFilter = tagFilter,
        maxResults = maxResults,
        maxSnippetChars = MAX_NOTE_SNIPPET_CHARS,
        preTruncated = truncatedByScanCap,
    )
}

/**
 * 纯本地目录集合上的 Markdown 笔记搜索入口 (供 JVM 测试与本地笔记库检索直接复用)。
 */
suspend fun searchMarkdownNotesInDirectories(
    roots: List<MarkdownSearchRoot>,
    query: String,
    tagFilter: String? = null,
    maxResults: Int = DEFAULT_MAX_NOTE_SEARCH_RESULTS,
    maxSnippetChars: Int = MAX_NOTE_SNIPPET_CHARS,
): MarkdownNoteSearchResponse {
    val cleanQuery = query.trim()
    val cleanTag = tagFilter?.trim()?.removePrefix("#")?.trim()?.takeIf { it.isNotEmpty() }
    require(cleanQuery.isNotEmpty() || cleanTag != null) {
        "Provide at least a non-blank query or tag"
    }
    val sources = LinkedHashMap<String, CandidateNoteSource>()
    var truncatedByCap = false
    fun canAddMore(): Boolean {
        if (sources.size >= MAX_SCANNED_NOTES) {
            truncatedByCap = true
            return false
        }
        return true
    }
    for (root in roots) {
        if (!canAddMore()) break
        if (root.directory.isDirectory) {
            collectHostDirectorySources(
                guestRoot = root.guestRootPath.trimEnd('/').ifEmpty { "/" },
                hostRoot = root.directory,
                sources = sources,
                canAddMore = ::canAddMore,
            )
        }
    }
    return evaluateMarkdownNoteSearch(
        sources = sources.values.toList(),
        query = cleanQuery,
        tagFilter = cleanTag,
        maxResults = maxResults.coerceIn(1, MAX_NOTE_SEARCH_RESULTS),
        maxSnippetChars = maxSnippetChars.coerceIn(40, 500),
        preTruncated = truncatedByCap,
    )
}

private fun hostFileCandidateSource(guestPath: String, file: File): CandidateNoteSource =
    CandidateNoteSource(
        guestPath = guestPath,
        fileName = file.name,
        readBytes = {
            if (!file.isFile || file.length() > MAX_SEARCHABLE_NOTE_BYTES) {
                null
            } else {
                runCatching { file.readBytes() }.getOrNull()
            }
        },
    )

private fun collectHostDirectorySources(
    guestRoot: String,
    hostRoot: File,
    sources: LinkedHashMap<String, CandidateNoteSource>,
    canAddMore: () -> Boolean,
) {
    val queue = ArrayDeque<Pair<File, String>>()
    queue.addLast(hostRoot to guestRoot)
    while (queue.isNotEmpty() && canAddMore()) {
        val (dir, guestDir) = queue.removeFirst()
        if (dir.name.lowercase() in SKIPPED_NOTE_SEARCH_DIRS) continue
        val children = dir.listFiles()
            ?.sortedBy { it.name.lowercase() }
            ?: continue
        for (child in children) {
            if (!canAddMore()) break
            val name = child.name
            if (name.startsWith(".l2s.")) continue
            if (Files.isSymbolicLink(child.toPath())) {
                val canonical = runCatching { child.canonicalFile }.getOrNull() ?: continue
                if (isObsidianProtectedPath(canonical.path)) continue
            }
            val childGuestPath = if (guestDir == "/") "/$name" else "$guestDir/$name"
            if (child.isDirectory) {
                if (name.lowercase() !in SKIPPED_NOTE_SEARCH_DIRS) {
                    queue.addLast(child to childGuestPath)
                }
            } else if (child.isFile && isMarkdownNotePath(name) && child.length() <= MAX_SEARCHABLE_NOTE_BYTES) {
                sources[childGuestPath] = hostFileCandidateSource(childGuestPath, child)
            }
        }
    }
}

private suspend fun collectWorkspaceFilesAreaSources(
    workspaceRepository: WorkspaceRepository,
    workspaceId: String,
    wsRoot: String,
    startRel: String,
    sources: LinkedHashMap<String, CandidateNoteSource>,
    canAddMore: () -> Boolean,
) {
    val queue = ArrayDeque<String>()
    queue.addLast(startRel)
    while (queue.isNotEmpty() && canAddMore()) {
        val currentRel = queue.removeFirst()
        val entries = runCatching {
            workspaceRepository.listFiles(workspaceId, WorkspaceStorageArea.FILES, currentRel)
        }.getOrNull() ?: continue
        for (entry in entries) {
            if (!canAddMore()) break
            val name = entry.name
            if (name.startsWith(".l2s.")) continue
            if (entry.isDirectory) {
                if (name.lowercase() !in SKIPPED_NOTE_SEARCH_DIRS) {
                    queue.addLast(entry.path)
                }
            } else if (isMarkdownNotePath(name) && entry.sizeBytes <= MAX_SEARCHABLE_NOTE_BYTES) {
                val relPath = entry.path.trimStart('/')
                val guestPath = "$wsRoot/$relPath"
                sources[guestPath] = CandidateNoteSource(
                    guestPath = guestPath,
                    fileName = name,
                    readBytes = {
                        runCatching {
                            workspaceRepository.readText(workspaceId, relPath).toByteArray(Charsets.UTF_8)
                        }.getOrNull()
                    },
                )
            }
        }
    }
}

private suspend fun collectShellNoteSources(
    workspaceRepository: WorkspaceRepository,
    workspaceId: String,
    searchRoot: String,
    sources: LinkedHashMap<String, CandidateNoteSource>,
    canAddMore: () -> Boolean,
) {
    requireNotObsidianProtectedPath(searchRoot)
    val rootQ = shellSingleQuote(searchRoot)
    val cmd = """
        find $rootQ \( -iname '.obsidian' -o -name '.git' -o -name 'node_modules' -o -name '.trash' \) -prune \
          -o -type f \( -iname '*.md' -o -iname '*.markdown' \) -size -2097152c -print0 2>/dev/null
    """.trimIndent()
    val res = workspaceRepository.executeCommand(workspaceId, cmd, cwd = "")
    if (res.exitCode != 0 && res.stdout.isBlank()) return
    for (found in res.stdout.split('\u0000')) {
        if (found.isBlank()) continue
        if (!canAddMore()) break
        if (isObsidianProtectedPath(found)) continue
        val cleanPath = found.trim()
        sources[cleanPath] = CandidateNoteSource(
            guestPath = cleanPath,
            fileName = cleanPath.substringAfterLast('/'),
            readBytes = {
                runCatching {
                    val size = workspaceRepository.absoluteFileSize(workspaceId, cleanPath)
                    if (size > MAX_SEARCHABLE_NOTE_BYTES) {
                        null
                    } else {
                        ByteArrayOutputStream(size.toInt()).also {
                            workspaceRepository.exportAbsoluteFile(workspaceId, cleanPath, it)
                        }.toByteArray()
                    }
                }.getOrNull()
            },
        )
    }
}

private suspend fun evaluateMarkdownNoteSearch(
    sources: List<CandidateNoteSource>,
    query: String,
    tagFilter: String?,
    maxResults: Int,
    maxSnippetChars: Int,
    preTruncated: Boolean,
): MarkdownNoteSearchResponse {
    val normalizedQuery = query.trim()
    val queryLower = normalizedQuery.lowercase()
    val hashTagQuery = normalizedQuery.removePrefix("#").trim().lowercase()
        .takeIf { normalizedQuery.startsWith("#") && !it.contains(' ') && it.isNotEmpty() }
    val queryTokens = normalizedQuery
        .split(Regex("\\s+"))
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() }
    val normalizedTagFilter = tagFilter?.trim()?.removePrefix("#")?.trim()?.lowercase()
        ?.takeIf { it.isNotEmpty() }

    val matches = ArrayList<MarkdownNoteMatch>()
    var scannedCount = 0

    for (source in sources) {
        if (isObsidianProtectedPath(source.guestPath)) continue
        val rawBytes = source.readBytes() ?: continue
        // 含 NUL 字节的文件按二进制跳过, 防止伪装成 .md 的二进制内容污染结果
        if (rawBytes.contains(0.toByte())) continue
        scannedCount++
        val content = rawBytes.toString(Charsets.UTF_8)
        val parsed = parseMarkdownNoteDocument(source.fileName, content)

        if (normalizedTagFilter != null) {
            val tagHit = parsed.frontmatterTags.any { tag ->
                val lower = tag.lowercase()
                lower == normalizedTagFilter || lower.startsWith("$normalizedTagFilter/")
            }
            if (!tagHit) continue
        }

        val matchedOn = ArrayList<String>(4)
        var score = 0
        val stemLower = source.fileName.substringBeforeLast('.').lowercase()
        val titleLower = parsed.title.lowercase()

        if (normalizedTagFilter != null) {
            matchedOn += "tag"
            score += 80
        }

        if (queryLower.isNotEmpty()) {
            val titleExactOrSub = titleLower.contains(queryLower) || stemLower.contains(queryLower)
            val titleAllTokens = queryTokens.size > 1 && queryTokens.all { tok ->
                titleLower.contains(tok) || stemLower.contains(tok)
            }
            if (titleExactOrSub || titleAllTokens) {
                matchedOn += "title"
                score += when {
                    titleLower == queryLower || stemLower == queryLower -> 120
                    titleLower.startsWith(queryLower) || stemLower.startsWith(queryLower) -> 95
                    titleExactOrSub -> 75
                    else -> 55
                }
            }

            val tagQueryCandidate = hashTagQuery ?: queryLower
            val fmTagMatch = parsed.frontmatterTags.any { tag ->
                val lower = tag.lowercase()
                lower == tagQueryCandidate || lower.contains(tagQueryCandidate)
            }
            if (fmTagMatch) {
                if ("tag" !in matchedOn) matchedOn += "tag"
                score += if (parsed.frontmatterTags.any { it.equals(tagQueryCandidate, ignoreCase = true) }) 90 else 55
            }

            val matchedHeadings = parsed.headings.filter { (_, headingText) ->
                val lower = headingText.lowercase()
                lower.contains(queryLower) || (queryTokens.size > 1 && queryTokens.all { lower.contains(it) })
            }
            if (matchedHeadings.isNotEmpty()) {
                matchedOn += "heading"
                score += 55
            }

            val lines = content.lines()
            val bodySearchStartIndex = (parsed.bodyStartLine - 1).coerceIn(0, lines.size)
            var bestBodyLineNumber: Int? = null
            var bodyPhraseHit = false
            for (idx in bodySearchStartIndex until lines.size) {
                val lineLower = lines[idx].lowercase()
                if (lineLower.contains(queryLower)) {
                    bodyPhraseHit = true
                    if (bestBodyLineNumber == null) bestBodyLineNumber = idx + 1
                    break
                }
                if (bestBodyLineNumber == null && queryTokens.any { lineLower.contains(it) }) {
                    bestBodyLineNumber = idx + 1
                }
            }
            val combinedSearchable = buildString {
                append(titleLower).append('\n')
                append(stemLower).append('\n')
                parsed.frontmatterTags.forEach { append(it.lowercase()).append(' ') }
                append('\n')
                append(content.lowercase())
            }
            val allTokensPresentAnywhere = queryTokens.all { tok ->
                val stripped = tok.removePrefix("#")
                combinedSearchable.contains(tok) || (tok.startsWith("#") && stripped.isNotEmpty() &&
                    parsed.frontmatterTags.any { it.lowercase().contains(stripped) })
            }

            if (bodyPhraseHit || (allTokensPresentAnywhere && bestBodyLineNumber != null)) {
                matchedOn += "content"
                score += if (bodyPhraseHit) 35 else 20
            }

            if (matchedOn.isEmpty() || (queryTokens.size > 1 && !allTokensPresentAnywhere)) {
                continue
            }

            val targetLine = matchedHeadings.firstOrNull()?.first ?: bestBodyLineNumber
            val snippet = buildBoundedNoteSnippet(
                lines = lines,
                bodyStartLine = parsed.bodyStartLine,
                focusLine = targetLine,
                maxChars = maxSnippetChars,
            )
            val displayHeadings = (matchedHeadings.ifEmpty { parsed.headings })
                .take(5)
                .map { (_, h) -> h.take(80) }

            matches += MarkdownNoteMatch(
                path = source.guestPath,
                title = parsed.title,
                tags = parsed.frontmatterTags.take(15),
                matchedOn = matchedOn,
                headings = displayHeadings,
                line = targetLine,
                snippet = snippet,
                score = score,
            )
        } else {
            val lines = content.lines()
            val firstHeadingLine = parsed.headings.firstOrNull()?.first
            matches += MarkdownNoteMatch(
                path = source.guestPath,
                title = parsed.title,
                tags = parsed.frontmatterTags.take(15),
                matchedOn = matchedOn,
                headings = parsed.headings.take(5).map { (_, h) -> h.take(80) },
                line = firstHeadingLine ?: parsed.bodyStartLine.takeIf { it <= lines.size },
                snippet = buildBoundedNoteSnippet(
                    lines = lines,
                    bodyStartLine = parsed.bodyStartLine,
                    focusLine = firstHeadingLine,
                    maxChars = maxSnippetChars,
                ),
                score = score,
            )
        }
    }

    matches.sortWith(
        compareByDescending<MarkdownNoteMatch> { it.score }
            .thenBy { it.path.lowercase() }
    )
    val total = matches.size
    val bounded = matches.take(maxResults)
    return MarkdownNoteSearchResponse(
        query = normalizedQuery,
        tagFilter = tagFilter?.trim()?.removePrefix("#")?.takeIf { it.isNotBlank() },
        totalMatches = total,
        scannedNotes = scannedCount,
        truncated = preTruncated || total > maxResults,
        results = bounded,
    )
}

private val ATX_HEADING_REGEX = Regex("^\\s{0,3}(#{1,6})\\s+(.+?)\\s*#*\\s*$")
private val FENCE_START_REGEX = Regex("^\\s{0,3}(```+|~~~+).*")

/**
 * 解析 Markdown 笔记标题、YAML frontmatter tags、`#` 标题列表与正文起始行。
 */
fun parseMarkdownNoteDocument(fileName: String, content: String): ParsedMarkdownNote {
    val lines = content.lines()
    val fallbackTitle = fileName.substringBeforeLast('.').ifBlank { fileName }
    var frontmatterTitle: String? = null
    val frontmatterTags = LinkedHashSet<String>()
    var bodyStartIdx = 0

    if (lines.isNotEmpty() && lines[0].trim() == "---") {
        var endIdx = -1
        for (i in 1 until minOf(lines.size, 120)) {
            val trimmed = lines[i].trim()
            if (trimmed == "---" || trimmed == "...") {
                endIdx = i
                break
            }
        }
        if (endIdx > 0) {
            bodyStartIdx = endIdx + 1
            var inTagsBlock = false
            for (i in 1 until endIdx) {
                val rawLine = lines[i]
                val trimmed = rawLine.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                if (inTagsBlock) {
                    if ((rawLine.startsWith(" ") || rawLine.startsWith("\t") || trimmed.startsWith("-")) &&
                        trimmed.startsWith("-")
                    ) {
                        val item = unquoteYamlScalar(trimmed.removePrefix("-").trim()).removePrefix("#").trim()
                        if (item.isNotEmpty()) frontmatterTags += item
                        continue
                    } else {
                        inTagsBlock = false
                    }
                }
                val colonIdx = trimmed.indexOf(':')
                if (colonIdx <= 0) continue
                val key = trimmed.substring(0, colonIdx).trim().lowercase()
                val value = trimmed.substring(colonIdx + 1).trim()
                when (key) {
                    "title" -> {
                        val parsedTitle = unquoteYamlScalar(value)
                        if (parsedTitle.isNotEmpty()) frontmatterTitle = parsedTitle
                    }
                    "tag", "tags" -> {
                        if (value.isEmpty()) {
                            inTagsBlock = true
                        } else if (value.startsWith("[") && value.endsWith("]")) {
                            value.substring(1, value.length - 1)
                                .split(',')
                                .map { unquoteYamlScalar(it).removePrefix("#").trim() }
                                .filter { it.isNotEmpty() }
                                .forEach { frontmatterTags += it }
                        } else {
                            value.split(Regex("[,\\s]+"))
                                .map { unquoteYamlScalar(it).removePrefix("#").trim() }
                                .filter { it.isNotEmpty() }
                                .forEach { frontmatterTags += it }
                        }
                    }
                }
            }
        }
    }

    val headings = ArrayList<Pair<Int, String>>()
    var firstH1: String? = null
    var activeFence: String? = null
    for (i in bodyStartIdx until lines.size) {
        val line = lines[i]
        val fenceMatch = FENCE_START_REGEX.matchEntire(line)
        if (fenceMatch != null) {
            val marker = fenceMatch.groupValues[1]
            if (activeFence == null) {
                activeFence = marker.first().toString().repeat(marker.length)
            } else if (marker.first() == activeFence.first() && marker.length >= activeFence.length) {
                activeFence = null
            }
            continue
        }
        if (activeFence != null) continue
        val headingMatch = ATX_HEADING_REGEX.matchEntire(line) ?: continue
        val hashes = headingMatch.groupValues[1]
        val headingTitle = headingMatch.groupValues[2].trim()
        if (headingTitle.isNotEmpty()) {
            headings += (i + 1) to "$hashes $headingTitle"
            if (hashes.length == 1 && firstH1 == null) {
                firstH1 = headingTitle
            }
        }
    }

    val resolvedTitle = frontmatterTitle ?: firstH1 ?: fallbackTitle
    return ParsedMarkdownNote(
        title = resolvedTitle,
        frontmatterTags = frontmatterTags.toList(),
        headings = headings,
        bodyStartLine = bodyStartIdx + 1,
    )
}

private fun unquoteYamlScalar(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.length >= 2) {
        if ((trimmed.startsWith("\"") && trimmed.endsWith("\"")) ||
            (trimmed.startsWith("'") && trimmed.endsWith("'"))
        ) {
            return trimmed.substring(1, trimmed.length - 1).trim()
        }
    }
    return trimmed
}

private fun buildBoundedNoteSnippet(
    lines: List<String>,
    bodyStartLine: Int,
    focusLine: Int?,
    maxChars: Int,
): String {
    if (lines.isEmpty()) return ""
    val startBase = (bodyStartLine - 1).coerceIn(0, lines.lastIndex)
    val center = ((focusLine ?: bodyStartLine) - 1).coerceIn(startBase, lines.lastIndex)
    val windowStart = maxOf(startBase, center - 1)
    val windowEnd = minOf(lines.lastIndex, center + 2)
    val joined = (windowStart..windowEnd)
        .map { lines[it].trim() }
        .filter { it.isNotEmpty() }
        .joinToString(" ")
        .ifEmpty {
            lines.drop(startBase)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .take(3)
                .joinToString(" ")
        }
    if (joined.length <= maxChars) return joined
    return joined.take(maxChars - 1).trimEnd() + "…"
}

private class BackgroundShell(val manager: BackgroundShellManager, val conversationId: Uuid)

private fun createShellTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
    defaultCwd: String? = null,
    background: BackgroundShell? = null,
) = Tool(
    name = "workspace_shell",
    description = buildString {
        append(
            "Run a shell command in the assistant's bound workspace Rootfs. The workspace files area is mounted at ${layout.workspaceDir}. "
        )
        append("Use cwd for a path relative to the workspace files root. ")
        if (!defaultCwd.isNullOrBlank()) {
            append("Defaults to '$defaultCwd'. ")
        }
        if (background != null) {
            append(
                "Set run_in_background for long-running commands such as dev servers, watchers or long builds; " +
                    "processes left running with `&` are killed when the command returns. "
            )
        }
        append("Requires Rootfs to be installed and ready.")
    },
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("command", buildJsonObject {
                    put("type", "string")
                    put("description", "Shell command to run")
                })
                put("description", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "Clear, concise description of what this command does in active voice, usually 5-10 words, " +
                            "written in the user's language. It is shown to the user in place of the raw command."
                    )
                })
                put("cwd", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        if (!defaultCwd.isNullOrBlank()) {
                            "Working directory relative to the workspace files root. Defaults to '$defaultCwd'."
                        } else {
                            "Working directory relative to the workspace files root. Defaults to root."
                        }
                    )
                })
                put("timeout", buildJsonObject {
                    put("type", "integer")
                    put(
                        "description",
                        buildString {
                            append("Command timeout in seconds. Defaults to 30, max $SHELL_TIMEOUT_MAX_SECONDS.")
                            if (background != null) append(" Ignored when running in the background.")
                        }
                    )
                })
                if (background != null) {
                    put("run_in_background", buildJsonObject {
                        put("type", "boolean")
                        put(
                            "description",
                            "Start the command in the background and return a task id immediately instead of waiting for it. " +
                                "You will be notified with its exit code and the last lines of its output when it finishes, so do not poll it. " +
                                "Use workspace_shell_output to check on it earlier and workspace_shell_kill to stop it. Defaults to false."
                        )
                    })
                }
            },
            required = listOf("command"),
        )
    },
    needsApproval = { needsApproval("workspace_shell") },
    execute = {
        val params = it.jsonObject
        val command = params.string("command") ?: error("command is required")
        val cwd = layout.relativeToWorkspace(params.string("cwd") ?: defaultCwd.orEmpty())
        val runInBackground = params.string("run_in_background")?.toBooleanStrictOrNull() ?: false
        val output = if (runInBackground && background != null) {
            background.manager.start(background.conversationId, workspaceId, command, cwd).toJson()
        } else {
            val timeoutMillis = params.string("timeout")?.toLongOrNull()
                ?.coerceIn(1L, SHELL_TIMEOUT_MAX_SECONDS)
                ?.times(1_000L)
                ?: WorkspaceManager.DEFAULT_COMMAND_TIMEOUT_MS
            val result = workspaceRepository.executeCommand(workspaceId, command, cwd, timeoutMillis)
            buildJsonObject {
                put("exitCode", result.exitCode)
                put("stdout", result.stdout)
                put("stderr", result.stderr)
                put("timedOut", result.timedOut)
                if (result.truncated) put("truncated", true)
            }
        }
        listOf(UIMessagePart.Text(output.toString()))
    },
)

private fun createShellOutputTool(background: BackgroundShell) = Tool(
    name = "workspace_shell_output",
    description = """
        Read the output of a background command started by workspace_shell with run_in_background.
        Returns the combined stdout and stderr produced since the previous read, the command status,
        and the exit code once it has finished. You are notified automatically when a background command
        finishes, so only use this when you need its output before then, such as checking that a server started.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("task_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Task id returned by workspace_shell")
                })
                put("wait", buildJsonObject {
                    put("type", "integer")
                    put(
                        "description",
                        "Seconds to wait for the command to finish before returning. Defaults to 0 (return immediately), max $SHELL_TIMEOUT_MAX_SECONDS."
                    )
                })
            },
            required = listOf("task_id"),
        )
    },
    execute = {
        val params = it.jsonObject
        val taskId = params.string("task_id") ?: error("task_id is required")
        val waitMillis = (params.string("wait")?.toLongOrNull() ?: 0L)
            .coerceIn(0L, SHELL_TIMEOUT_MAX_SECONDS) * 1_000L
        val result = background.manager.readOutput(background.conversationId, taskId, waitMillis)
        listOf(
            UIMessagePart.Text(
                result.task.toJson {
                    put("output", result.output)
                    if (result.skippedBytes > 0) {
                        put("skippedBytes", result.skippedBytes)
                        put("note", "Earlier output was omitted. The full log is at ${result.task.logPath}.")
                    }
                }.toString()
            )
        )
    },
)

private fun createShellKillTool(background: BackgroundShell) = Tool(
    name = "workspace_shell_kill",
    description = "Stop a background command started by workspace_shell with run_in_background, together with every process it started.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("task_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Task id returned by workspace_shell")
                })
            },
            required = listOf("task_id"),
        )
    },
    execute = {
        val taskId = it.jsonObject.string("task_id") ?: error("task_id is required")
        val task = background.manager.kill(background.conversationId, taskId)
        listOf(UIMessagePart.Text(task.toJson().toString()))
    },
)

private fun BackgroundShellTask.toJson(extra: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
    put("taskId", id)
    put("status", status.name.lowercase())
    exitCode?.let { put("exitCode", it) }
    put("logPath", logPath)
    extra()
}

private fun kotlinx.serialization.json.JsonObject.string(name: String): String? =
    this[name]?.jsonPrimitive?.contentOrNull

private suspend fun WorkspaceRepository.readTextInRootfs(
    workspaceId: String,
    path: String,
): String = readRootfsBuffer(workspaceId, path).toString(Charsets.UTF_8.name())

/**
 * 按环境内绝对路径读入内存。路径映射交给工作区后端, 本地工作区由它统一处理
 * /workspace、bind mount 与 Rootfs 内部路径。
 */
private suspend fun WorkspaceRepository.readRootfsBuffer(
    workspaceId: String,
    path: String,
): ByteArrayOutputStream {
    val size = absoluteFileSize(workspaceId, path)
    require(size <= MAX_READ_FILE_BYTES) {
        "File is too large to read: $path (${size / 1024 / 1024}MB, max ${MAX_READ_FILE_BYTES / 1024 / 1024}MB). Use shell commands like head, tail, or grep to read parts of it."
    }
    return ByteArrayOutputStream(size.toInt()).also { exportAbsoluteFile(workspaceId, path, it) }
}

private suspend fun WorkspaceRepository.readImageInRootfs(
    workspaceId: String,
    path: String,
): List<UIMessagePart> {
    val bytes = readRootfsBuffer(workspaceId, path).toByteArray()

    val filesManager = getKoin().get<FilesManager>()
    val uris = filesManager.createChatFilesByByteArrays(listOf(bytes))
    return listOf(
        UIMessagePart.Image(url = uris.first().toString()),
        UIMessagePart.Text(
            buildJsonObject {
                put("path", path)
                put("description", "Image file read successfully")
            }.toString()
        ),
    )
}

private fun kotlinx.serialization.json.JsonObject.absolutePath(name: String): String {
    val path = string(name)?.replace('\\', '/')?.trim() ?: error("$name is required")
    require(path.isNotBlank()) { "$name is required" }
    require(path.startsWith("/")) { "$name must be an absolute path inside Rootfs" }
    require(!path.contains('\u0000')) { "$name contains invalid character" }
    return path
}

// 免强制审批的可写安全区由工作区后端给出, 本地为工作区文件目录、临时目录和技能目录
private fun kotlinx.serialization.json.JsonElement.pathOutsideWritableRoots(
    layout: WorkspaceLayout,
    name: String,
): Boolean =
    runCatching {
        val raw = jsonObject.absolutePath(name)
        isObsidianProtectedPath(raw) || !layout.isWritable(raw)
    }.getOrDefault(true)

private fun JsonObjectBuilder.putPathProperty(layout: WorkspaceLayout, required: Boolean) {
    put("path", buildJsonObject {
        put("type", "string")
        put(
            "description",
            if (required) {
                "Absolute path inside Rootfs. Use ${layout.workspaceDir} for the workspace files area."
            } else {
                "Optional absolute path inside Rootfs. Use ${layout.workspaceDir} for the workspace files area."
            }
        )
    })
}

private fun WorkspaceFileEntry.toJson() = buildJsonObject {
    put("path", path)
    put("name", name)
    put("isDirectory", isDirectory)
    put("sizeBytes", sizeBytes)
    put("updatedAt", updatedAt)
}
