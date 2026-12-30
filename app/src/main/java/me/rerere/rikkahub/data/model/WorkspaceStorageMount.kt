package me.rerere.rikkahub.data.model

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import kotlinx.serialization.Serializable
import java.io.File

@Serializable
enum class StorageMountKind {
    DIRECTORY,
    OBSIDIAN_VAULT,
    MARKDOWN_NOTES,
}

/**
 * 挂载进本地工作区 Rootfs 的共享存储目录, 以 JSON 列表存在 workspaces.storage_mounts 列。
 *
 * 在 Rootfs 内挂到与宿主机相同的路径 (如 /storage/emulated/0/Documents), AI 和用户看到的路径一致。
 * 需要「所有文件访问权限」才能真正读写, 没有权限时目录照样挂载, 但里面是空的或报 Permission denied。
 */
@Serializable
data class WorkspaceStorageMount(
    /** 共享存储上的绝对路径, 已经过 [normalizeStorageMountPath] 规范化 */
    val path: String,
    /** AI 写入该目录时免强制审批 */
    val writable: Boolean = false,
    /** 挂载显示别名 (如 vault 或目录名); 为空时自动推导干净别名 */
    val alias: String = "",
    /** 目录语义类型 (Obsidian 笔记库 / Markdown 笔记目录 / 普通目录) */
    val kind: StorageMountKind = StorageMountKind.DIRECTORY,
) {
    fun displayAlias(): String = sanitizeStorageMountAlias(alias).ifEmpty {
        suggestStorageMountAlias(path, preferVaultFallback = isVaultOrMarkdown())
    }

    fun isObsidianVault(): Boolean = kind == StorageMountKind.OBSIDIAN_VAULT

    fun isVaultOrMarkdown(): Boolean =
        kind == StorageMountKind.OBSIDIAN_VAULT || kind == StorageMountKind.MARKDOWN_NOTES

    /**
     * 结合磁盘实时特征与持久化元数据的识别结果:
     * - 目录可访问时实时识别 `.obsidian` 与 `.md` 笔记数量;
     * - 空的新建笔记库或外部存储暂时未就绪时保留已保存的 [kind] 标记, 不静默丢失类型。
     */
    fun resolveEffectiveInspection(): StorageMountInspection {
        val dir = File(path)
        if (!dir.isDirectory) {
            return StorageMountInspection(
                kind = kind,
                hasObsidianConfig = kind == StorageMountKind.OBSIDIAN_VAULT,
                markdownNoteCount = 0,
                suggestedAlias = displayAlias(),
            )
        }
        val live = inspectStorageMountDirectory(dir)
        val effectiveKind = when {
            live.kind != StorageMountKind.DIRECTORY -> live.kind
            kind != StorageMountKind.DIRECTORY -> kind
            else -> StorageMountKind.DIRECTORY
        }
        return live.copy(
            kind = effectiveKind,
            suggestedAlias = sanitizeStorageMountAlias(alias).ifEmpty {
                suggestStorageMountAlias(
                    path = path,
                    preferVaultFallback = effectiveKind != StorageMountKind.DIRECTORY,
                )
            },
        )
    }
}

data class StorageMountInspection(
    val kind: StorageMountKind,
    val hasObsidianConfig: Boolean,
    val markdownNoteCount: Int,
    val suggestedAlias: String,
) {
    val isObsidianVault: Boolean
        get() = kind == StorageMountKind.OBSIDIAN_VAULT

    val isVaultOrMarkdown: Boolean
        get() = kind == StorageMountKind.OBSIDIAN_VAULT || kind == StorageMountKind.MARKDOWN_NOTES
}

private val IGNORED_SCAN_DIRS = setOf(
    ".obsidian",
    ".git",
    "node_modules",
    ".trash",
)

private val MARKDOWN_EXTENSIONS = setOf("md", "markdown")

/**
 * 扫描目录是否为 Obsidian Vault (含 `.obsidian/` 配置目录) 或 Markdown 笔记目录。
 * 限制扫描深度与条目上限, 跳过 `.obsidian` / `.git` / `node_modules`, 避免大目录卡顿。
 */
fun inspectStorageMountDirectory(
    dir: File,
    maxScanEntries: Int = 250,
    maxDepth: Int = 3,
): StorageMountInspection {
    if (!dir.exists() || !dir.isDirectory) {
        return StorageMountInspection(
            kind = StorageMountKind.DIRECTORY,
            hasObsidianConfig = false,
            markdownNoteCount = 0,
            suggestedAlias = suggestStorageMountAlias(dir.path, preferVaultFallback = false),
        )
    }
    val hasObsidian = dir.listFiles()?.any { child ->
        child.isDirectory && child.name.equals(".obsidian", ignoreCase = true)
    } == true || File(dir, ".obsidian").isDirectory

    var scanned = 0
    var mdCount = 0
    val queue = ArrayDeque<Pair<File, Int>>()
    queue.addLast(dir to 0)

    while (queue.isNotEmpty() && scanned < maxScanEntries) {
        val (current, depth) = queue.removeFirst()
        val children = current.listFiles() ?: continue
        for (child in children) {
            if (scanned >= maxScanEntries) break
            val name = child.name
            if (name.startsWith(".l2s.")) continue
            scanned++
            if (child.isDirectory) {
                val lower = name.lowercase()
                if (depth < maxDepth && lower !in IGNORED_SCAN_DIRS && !name.startsWith(".")) {
                    queue.addLast(child to (depth + 1))
                }
            } else if (child.isFile) {
                val ext = name.substringAfterLast('.', "").lowercase()
                if (ext in MARKDOWN_EXTENSIONS) {
                    mdCount++
                }
            }
        }
    }

    val kind = when {
        hasObsidian -> StorageMountKind.OBSIDIAN_VAULT
        mdCount > 0 -> StorageMountKind.MARKDOWN_NOTES
        else -> StorageMountKind.DIRECTORY
    }
    return StorageMountInspection(
        kind = kind,
        hasObsidianConfig = hasObsidian,
        markdownNoteCount = mdCount,
        suggestedAlias = suggestStorageMountAlias(
            path = dir.path,
            preferVaultFallback = kind != StorageMountKind.DIRECTORY,
        ),
    )
}

/** 清理用户输入的挂载别名, 去除路径分隔符、控制字符与危险段名 */
fun sanitizeStorageMountAlias(raw: String): String {
    val cleaned = raw
        .trim()
        .replace(Regex("[/\\\\\u0000-\u001F]+"), " ")
        .replace(Regex("\\s+"), "-")
        .trim('-', '.', '_')
        .take(48)
    return if (cleaned == "." || cleaned == "..") "" else cleaned
}

private val GENERIC_ROOT_SEGMENTS = setOf(
    "",
    "storage",
    "emulated",
    "primary",
    "sdcard",
    "self",
    "mnt",
)

private val GENERIC_CONTAINER_SEGMENTS = setOf(
    "documents",
    "download",
    "downloads",
)

/**
 * 根据路径推荐干净的挂载别名 (例如 `vault` 或目录名)。
 */
fun suggestStorageMountAlias(
    path: String,
    preferVaultFallback: Boolean = false,
): String {
    val normalized = path.replace('\\', '/').trim().trimEnd('/')
    val rawSegment = normalized.substringAfterLast('/')
    val cleaned = sanitizeStorageMountAlias(rawSegment)
    val lower = cleaned.lowercase()
    val isGenericRoot = cleaned.isEmpty() ||
        cleaned.all { it.isDigit() } ||
        lower in GENERIC_ROOT_SEGMENTS
    if (isGenericRoot) {
        return if (preferVaultFallback) "vault" else "storage"
    }
    if (preferVaultFallback && lower in GENERIC_CONTAINER_SEGMENTS) {
        return "vault"
    }
    return cleaned
}

internal const val EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY = "com.android.externalstorage.documents"

/**
 * 将外部存储 DocumentsProvider 的 treeDocumentId 换算成共享存储真实路径。
 * 非外部存储提供方 (如云盘) 返回 null。
 */
fun decodeExternalStorageTreeDocId(
    authority: String?,
    treeDocumentId: String?,
    sharedRoot: String = sharedStorageRoot(),
): String? {
    if (authority != EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY) return null
    val docId = treeDocumentId?.takeIf { it.isNotBlank() } ?: return null
    val volume = docId.substringBefore(':')
    val relative = docId.substringAfter(':', "").trim('/')
    val rootTrimmed = sharedRoot.trimEnd('/')
    val base = when {
        volume.equals("primary", ignoreCase = true) -> rootTrimmed
        volume.equals("home", ignoreCase = true) -> "$rootTrimmed/Documents"
        volume.isNotBlank() -> "/storage/$volume"
        else -> return null
    }
    return if (relative.isEmpty()) base else "$base/$relative"
}

/**
 * 处理 SAF `OpenDocumentTree` 选择结果: 尝试持久化读写 URI 授权并换算为本地 `/storage/...` 路径。
 */
fun resolveSafTreeStoragePath(
    context: Context,
    treeUri: Uri,
    sharedRoot: String = sharedStorageRoot(),
): String? {
    runCatching {
        context.contentResolver.takePersistableUriPermission(
            treeUri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )
    }
    val documentId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
    return decodeExternalStorageTreeDocId(treeUri.authority, documentId, sharedRoot)
}

/**
 * 当前 Android 用户的内部共享存储路径。主用户是 /storage/emulated/0,
 * 次要用户和工作资料是 /storage/emulated/<userId>, 不能写死。
 */
@Suppress("DEPRECATION")
fun sharedStorageRoot(): String = Environment.getExternalStorageDirectory().absolutePath

private const val STORAGE_ROOT = "/storage"

// /sdcard 等是指向内部共享存储的软链, 统一换成真实路径, 这样挂载点和文件工具解析的路径一致
@SuppressLint("SdCardPath")
private val SHARED_STORAGE_ALIASES = listOf("/sdcard", "/mnt/sdcard", "/storage/self/primary")

/**
 * 规范化用户填写的路径, 只允许 /storage 下的目录 (内部共享存储或外置 SD 卡);
 * /sdcard 等别名换成 [sharedRoot] (即 [sharedStorageRoot])。不合法时抛出 [IllegalArgumentException]。
 */
fun normalizeStorageMountPath(input: String, sharedRoot: String = sharedStorageRoot()): String {
    val trimmed = input.trim()
    if (!trimmed.startsWith("/") || trimmed.contains('\u0000')) {
        throw InvalidStorageMountPathException(InvalidStorageMountPathException.Reason.NOT_ABSOLUTE, input)
    }
    val normalized = normalizePosixPath(trimmed).trimEnd('/').ifEmpty { "/" }
    val resolved = SHARED_STORAGE_ALIASES.firstNotNullOfOrNull { alias ->
        when {
            normalized == alias -> sharedRoot
            normalized.startsWith("$alias/") -> sharedRoot + normalized.removePrefix(alias)
            else -> null
        }
    } ?: normalized
    if (!resolved.startsWith("$STORAGE_ROOT/") || resolved == "$STORAGE_ROOT/emulated") {
        throw InvalidStorageMountPathException(InvalidStorageMountPathException.Reason.OUTSIDE_STORAGE, input)
    }
    return resolved
}

/** 按 POSIX 语义规范化绝对路径, 不依赖宿主平台的路径分隔符 */
private fun normalizePosixPath(path: String): String {
    val segments = ArrayDeque<String>()
    path.split('/').forEach { segment ->
        when (segment) {
            "", "." -> Unit
            ".." -> segments.removeLastOrNull()
            else -> segments.addLast(segment)
        }
    }
    return "/" + segments.joinToString("/")
}

/** 路径不合法; 界面按 [reason] 显示本地化提示 */
class InvalidStorageMountPathException(
    val reason: Reason,
    input: String,
) : IllegalArgumentException("Invalid storage mount path ($reason): $input") {
    enum class Reason {
        NOT_ABSOLUTE,

        /** 不在 /storage 下 */
        OUTSIDE_STORAGE,
    }
}
