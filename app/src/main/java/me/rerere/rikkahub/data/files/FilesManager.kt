package me.rerere.rikkahub.data.files

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import androidx.core.net.toFile
import androidx.core.net.toUri
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.android.Logging
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.db.entity.ManagedFileEntity
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.rikkahub.utils.exportImage
import me.rerere.rikkahub.utils.exportImageFile
import me.rerere.rikkahub.utils.getActivity
import me.rerere.workspace.SafeDelete
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

internal data class StagedChatFile(val file: File, val displayName: String, val mimeType: String?)

class FilesManager(
    private val context: Context,
    private val repository: FilesRepository,
    private val appScope: AppScope,
) {
    companion object {
        private const val TAG = "FilesManager"

        // Registration launches independent IO jobs. Only start them once every move succeeds.
        internal fun promoteStagedFiles(
            dir: File,
            items: List<StagedChatFile>,
            fileName: (String, String?) -> String,
            copy: (File, File) -> Unit = { from, to -> from.copyTo(to, overwrite = true) },
            register: (File, String, String) -> Unit,
        ): List<File> {
            val promoted = mutableListOf<Triple<File, String, String>>()
            val remainingStaged = items.map { it.file }.toMutableList()
            try {
                dir.mkdirs()
                for (item in items) {
                    val dest = dir.resolve(fileName(item.displayName, item.mimeType))
                    require(dest.parentFile == dir)
                    check(!dest.exists())
                    try {
                        if (!item.file.renameTo(dest)) {
                            copy(item.file, dest)
                            item.file.delete()
                        }
                        val mime = item.mimeType ?: FileUtils.guessMimeType(dest, item.displayName)
                        promoted += Triple(dest, item.displayName, mime)
                    } catch (t: Throwable) {
                        // This destination isn't in promoted yet (e.g. a partial fallback write).
                        dest.delete()
                        throw t
                    }
                }
            } catch (t: Throwable) {
                promoted.forEach { it.first.delete() }
                remainingStaged.forEach { it.delete() }
                throw t
            }
            promoted.forEach { (dest, name, mime) -> register(dest, name, mime) }
            return promoted.map { it.first }
        }

        /**
         * MOD r25 (F-RDATA-20)：聊天附件只可能落在这几个托管目录里，
         * 删除也只允许碰这些目录，避免 `databases/`、`datastore/`、`skills/` 被删。
         */
        private val DELETABLE_CHAT_FOLDERS = setOf(
            FileFolders.UPLOAD,
            "images",
            FileFolders.TOOL_OUTPUTS,
            FileFolders.MEDIA_CREATION,
            FileFolders.CHAT_DRAFTS,
        )
    }

    suspend fun saveManagedFromUri(
        folder: String,
        uri: Uri,
        displayName: String? = null,
        mimeType: String? = null,
    ): ManagedFileEntity = withContext(Dispatchers.IO) {
        val resolvedName = displayName ?: getFileNameFromUri(uri) ?: "file"
        val resolvedMime = mimeType ?: getFileMimeType(uri) ?: "application/octet-stream"
        val target = createTargetFile(folder, resolvedName, resolvedMime)
        context.contentResolver.openInputStream(uri)?.use { input ->
            target.outputStream().use { output ->
                input.copyTo(output)
            }
        }
        createManagedFileEntity(
            folder = folder,
            file = target,
            displayName = resolvedName,
            mimeType = resolvedMime,
        )
    }

    suspend fun saveManagedFromBytes(
        folder: String,
        bytes: ByteArray,
        displayName: String,
        mimeType: String = "application/octet-stream",
    ): ManagedFileEntity = withContext(Dispatchers.IO) {
        val target = createTargetFile(folder, displayName, mimeType)
        target.writeBytes(bytes)
        createManagedFileEntity(
            folder = folder,
            file = target,
            displayName = displayName,
            mimeType = mimeType,
        )
    }

    suspend fun saveManagedText(
        folder: String,
        text: String,
        displayName: String = "pasted_text.txt",
        mimeType: String = "text/plain",
    ): ManagedFileEntity = withContext(Dispatchers.IO) {
        val target = createTargetFile(folder, displayName, mimeType)
        target.writeText(text)
        createManagedFileEntity(
            folder = folder,
            file = target,
            displayName = displayName,
            mimeType = mimeType,
        )
    }

    fun observe(folder: String = FileFolders.UPLOAD): Flow<List<ManagedFileEntity>> =
        repository.listByFolder(folder)

    suspend fun list(folder: String = FileFolders.UPLOAD): List<ManagedFileEntity> =
        repository.listByFolder(folder).first()

    suspend fun get(id: Long): ManagedFileEntity? = repository.getById(id)

    suspend fun getByRelativePath(relativePath: String): ManagedFileEntity? = repository.getByPath(relativePath)

    fun getFile(entity: ManagedFileEntity): File =
        File(context.filesDir, entity.relativePath)

    internal fun promoteStagedChatFiles(items: List<StagedChatFile>): List<Uri> {
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        return promoteStagedFiles(dir, items, ::buildUuidFileName) { dest, displayName, mime ->
            trackManagedFile(FileFolders.UPLOAD, dest, displayName, mime)
        }.map { it.toUri() }
    }

    fun createChatFilesByContents(uris: List<Uri>): List<Uri> {
        val newUris = mutableListOf<Uri>()
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        uris.forEach { uri ->
            var created: File? = null
            runCatching {
                val sourceName = getFileNameFromUri(uri) ?: uri.lastPathSegment ?: "file"
                val sourceMime = getFileMimeType(uri)
                val fileName = buildUuidFileName(displayName = sourceName, mimeType = sourceMime)
                val file = dir.resolve(fileName)
                if (!file.exists() && file.createNewFile()) {
                    created = file
                }
                val inputStream = context.contentResolver.openInputStream(uri)
                    ?: error("Failed to open input stream for $uri")
                inputStream.use { input ->
                    file.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                val guessedMime = sourceMime ?: guessMimeType(file, sourceName)
                trackManagedFile(
                    folder = FileFolders.UPLOAD,
                    file = file,
                    displayName = sourceName,
                    mimeType = guessedMime
                )
                newUris.add(file.toUri())
            }.onFailure {
                created?.delete()
                it.printStackTrace()
                Log.e(TAG, "createChatFilesByContents: Failed to save file from $uri", it)
                Logging.log(
                    TAG,
                    "createChatFilesByContents: Failed to save file from $uri ${it.message} | ${it.stackTraceToString()}"
                )
            }
        }
        return newUris
    }

    fun createChatFilesByByteArrays(
        byteArrays: List<ByteArray>,
        displayName: String = "image.png",
        mimeType: String = "image/png",
    ): List<Uri> {
        val newUris = mutableListOf<Uri>()
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        byteArrays.forEach { byteArray ->
            val fileName = buildUuidFileName(displayName = displayName, mimeType = mimeType)
            val file = dir.resolve(fileName)
            if (!file.exists()) {
                file.createNewFile()
            }
            val newUri = file.toUri()
            file.outputStream().use { outputStream ->
                outputStream.write(byteArray)
            }
            trackManagedFile(
                folder = FileFolders.UPLOAD,
                file = file,
                displayName = displayName,
                mimeType = mimeType
            )
            newUris.add(newUri)
        }
        return newUris
    }

    @OptIn(ExperimentalEncodingApi::class)
    suspend fun convertBase64ImagePartToLocalFile(message: UIMessage): UIMessage =
        withContext(Dispatchers.IO) {
            message.copy(
                parts = message.parts.mapNotNull { part ->
                    when (part) {
                        is UIMessagePart.Image -> {
                            if (part.url.startsWith("data:", ignoreCase = true)) {
                                // r29 (F-CXG1-1): 损坏/非法/无法解码的 data 图片直接剥离并记录日志，
                                // 绝不能抛异常中断整条输出转换或把 data: 残留留给落库。
                                runCatching { convertBase64ImagePartToLocalFile(part) }
                                    .onFailure { Log.w(TAG, "convertBase64ImagePartToLocalFile: drop invalid base64 image", it) }
                                    .getOrNull()
                            } else {
                                part
                            }
                        }

                        else -> part
                    }
                }
            )
        }

    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun convertBase64ImagePartToLocalFile(part: UIMessagePart.Image): UIMessagePart.Image {
        val parsed = parseBase64ImageDataUrl(part.url)
            ?: throw IllegalArgumentException("Unsupported data image URL")
        val sourceByteArray = Base64.decode(parsed.base64.toByteArray())
        val bitmap = BitmapFactory.decodeByteArray(sourceByteArray, 0, sourceByteArray.size)
            ?: throw IllegalArgumentException("Failed to decode base64 image (${sourceByteArray.size} bytes)")
        val byteArray = try {
            FileUtils.compressBitmapToPng(bitmap)
        } finally {
            bitmap.recycle()
        }
        val urls = createChatFilesByByteArrays(listOf(byteArray))
        require(urls.isNotEmpty()) { "Failed to create chat file for base64 image" }
        Log.i(
            TAG,
            "convertBase64ImagePartToLocalFile: convert base64 img to ${urls.joinToString(", ")}"
        )
        return part.copy(url = urls.first().toString())
    }

    /**
     * MOD r25 (F-RDATA-20): 只允许删除本应用自己托管的文件。
     *
     * 老实现只要 uri 是 `file:` 就 `File.delete()`，于是 Web API 的 `POST /messages`
     * （parts 原样传进来）或 Chatbox 导入里塞一个 `file:///…/databases/rikka_hub.db`
     * 就能把主数据库删掉。现在三层收口：
     * 1. 只处理 `file` scheme；
     * 2. canonical 后必须仍位于 filesDir 之内（软链逃逸到 /sdcard 不算）；
     * 3. 只允许托管目录（upload / images / tool_outputs / media_creation / chat_drafts）。
     */
    fun deleteChatFiles(uris: List<Uri>) {
        val filesDir = context.filesDir
        val relativePaths = mutableSetOf<String>()
        uris.filter { it.scheme == "file" }.forEach { uri ->
            val file = runCatching { uri.toFile() }.getOrNull() ?: return@forEach
            val relative = getRelativePathInFilesDir(file) ?: return@forEach
            val topFolder = relative.substringBefore('/')
            if (topFolder !in DELETABLE_CHAT_FOLDERS) {
                Log.w(TAG, "deleteChatFiles: refused to delete non-managed path $relative")
                return@forEach
            }
            relativePaths.add(relative)
            if (file.exists() || file.isSymlink()) {
                SafeDelete.deleteLinkOrFile(file)
            }
        }
        if (relativePaths.isNotEmpty()) {
            appScope.launch(Dispatchers.IO) {
                relativePaths.forEach { path ->
                    repository.deleteByPath(path)
                }
            }
        }
    }

    private fun File.isSymlink(): Boolean =
        runCatching { java.nio.file.Files.isSymbolicLink(toPath()) }.getOrDefault(false)

    /**
     * MOD r25 (F-RDATA-20)：判断一个附件 URL 是否指向本应用托管目录。
     * Web 发送/编辑接口用它拒绝任意 `file://`（老实现会把该路径的文件读出来发给模型服务商）。
     */
    fun isManagedChatFile(url: String): Boolean {
        if (!url.startsWith("file:")) return true
        val relative = managedRelativePath(url) ?: return false
        return relative.substringBefore('/') in DELETABLE_CHAT_FOLDERS
    }

    /** 返回托管文件在 filesDir 下的相对路径（例如 upload/xxx.png）；非本应用 file URI 返回 null。 */
    fun managedRelativePath(url: String): String? {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        if (uri.scheme != "file") return null
        val file = runCatching { uri.toFile() }.getOrNull() ?: return null
        return getRelativePathInFilesDir(file)
    }

    suspend fun countChatFiles(): Pair<Int, Long> = withContext(Dispatchers.IO) {
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        if (!dir.exists()) {
            return@withContext Pair(0, 0)
        }
        val files = dir.listFiles() ?: return@withContext Pair(0, 0)
        val count = files.size
        val size = files.sumOf { it.length() }
        Pair(count, size)
    }

    fun createChatTextFile(text: String): UIMessagePart.Document {
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        val fileName = buildUuidFileName(displayName = "pasted_text.txt", mimeType = "text/plain")
        val file = dir.resolve(fileName)
        file.writeText(text)
        trackManagedFile(
            folder = FileFolders.UPLOAD,
            file = file,
            displayName = "pasted_text.txt",
            mimeType = "text/plain"
        )
        return UIMessagePart.Document(
            url = file.toUri().toString(),
            fileName = "pasted_text.txt",
            mime = "text/plain"
        )
    }

    fun getImagesDir(): File {
        val dir = context.filesDir.resolve("images")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun createImageFileFromBase64(base64Data: String, filePath: String): File {
        val data = if (base64Data.startsWith("data:image")) {
            base64Data.substringAfter("base64,")
        } else {
            base64Data
        }

        val byteArray = Base64.decode(data.toByteArray())
        val file = File(filePath)
        file.parentFile?.mkdirs()
        file.writeBytes(byteArray)
        return file
    }

    fun listImageFiles(): List<File> {
        val imagesDir = getImagesDir()
        return imagesDir.listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in listOf("png", "jpg", "jpeg", "webp") }
            ?.toList()
            ?: emptyList()
    }

    @OptIn(ExperimentalEncodingApi::class)
    suspend fun saveMessageImage(activityContext: Context, image: String) = withContext(Dispatchers.IO) {
        val activity = requireNotNull(activityContext.getActivity()) { "Activity not found" }
        when {
            image.startsWith("data:image") -> {
                val byteArray = Base64.decode(image.substringAfter("base64,").toByteArray())
                val bitmap = BitmapFactory.decodeByteArray(byteArray, 0, byteArray.size)
                activityContext.exportImage(activity, bitmap)
            }

            image.startsWith("file:") -> {
                val file = image.toUri().toFile()
                activityContext.exportImageFile(activity, file)
            }

            image.startsWith("/") -> {
                activityContext.exportImageFile(activity, File(image))
            }

            image.startsWith("http") -> {
                runCatching {
                    val url = URL(image)
                    val connection = url.openConnection() as HttpURLConnection
                    connection.connect()

                    if (connection.responseCode == HttpURLConnection.HTTP_OK) {
                        val bitmap = BitmapFactory.decodeStream(connection.inputStream)
                        activityContext.exportImage(activity, bitmap)
                    } else {
                        Log.e(
                            TAG,
                            "saveMessageImage: Failed to download image from $image, response code: ${connection.responseCode}"
                        )
                    }
                }.getOrNull()
            }

            else -> error("Invalid image format")
        }
    }

    suspend fun syncFolder(folder: String = FileFolders.UPLOAD): SyncResult = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, folder)
        val diskFiles = if (dir.exists()) {
            dir.listFiles()?.filter { it.isFile }
                ?: return@withContext SyncResult(inserted = 0, removed = 0)
        } else {
            emptyList()
        }

        // 磁盘 -> 数据库：补录尚未登记的文件
        var inserted = 0
        val diskRelativePaths = HashSet<String>()
        diskFiles.forEach { file ->
            val relativePath = "${folder}/${file.name}"
            diskRelativePaths.add(relativePath)
            val existing = repository.getByPath(relativePath)
            if (existing == null) {
                val now = System.currentTimeMillis()
                val displayName = file.name
                val mimeType = guessMimeType(file, displayName)
                repository.insert(
                    ManagedFileEntity(
                        folder = folder,
                        relativePath = relativePath,
                        displayName = displayName,
                        mimeType = mimeType,
                        sizeBytes = file.length(),
                        createdAt = file.lastModified().takeIf { it > 0 } ?: now,
                        updatedAt = now,
                    )
                )
                inserted += 1
            }
        }

        // 数据库 -> 磁盘：清理文件已不存在的孤儿记录
        var removed = 0
        repository.listByFolder(folder).first().forEach { entity ->
            if (entity.relativePath !in diskRelativePaths && !getFile(entity).isFile) {
                removed += repository.deleteByPath(entity.relativePath)
            }
        }

        SyncResult(inserted = inserted, removed = removed)
    }

    suspend fun delete(id: Long, deleteFromDisk: Boolean = true): Boolean = withContext(Dispatchers.IO) {
        val entity = repository.getById(id) ?: return@withContext false
        if (deleteFromDisk) {
            runCatching { getFile(entity).delete() }
        }
        repository.deleteById(id) > 0
    }

    /** 清空 [folder]。[protectedPaths] 没有默认值，调用方必须想清楚哪些文件还在用，设置引用的用 [pathsReferencedBy] 收集 */
    suspend fun deleteAll(
        folder: String = FileFolders.UPLOAD,
        protectedPaths: Set<String>,
    ): Boolean = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, folder)
        val entries = dir.listFiles()
        if (dir.exists() && entries == null) {
            return@withContext false
        }

        var allDeletedFromDisk = true
        var skippedProtected = false
        entries.orEmpty().forEach { entry ->
            val relative = getRelativePathInFilesDir(entry)
            if (relative != null && relative in protectedPaths) {
                skippedProtected = true
                return@forEach
            }
            // MOD r25: 不跟随软链
            if (!SafeDelete.deleteTree(entry)) {
                allDeletedFromDisk = false
            }
        }

        if (allDeletedFromDisk) {
            if (!skippedProtected) {
                repository.deleteByFolder(folder)
            } else {
                // 受保护文件仍在磁盘上，不能整目录清空数据库记录
                repository.listByFolder(folder).first().forEach { entity ->
                    if (entity.relativePath !in protectedPaths) {
                        repository.deleteById(entity.id)
                    }
                }
            }
            return@withContext true
        }

        repository.listByFolder(folder).first().forEach { entity ->
            if (!getFile(entity).exists()) {
                repository.deleteById(entity.id)
            }
        }
        false
    }

    /** 清理 [folder] 里早于 [cutoffMillis] 的文件，[protectedPaths] 的含义同 [deleteAll] */
    suspend fun deleteOlderThan(
        folder: String = FileFolders.UPLOAD,
        cutoffMillis: Long,
        protectedPaths: Set<String>,
    ): Boolean = withContext(Dispatchers.IO) {
        var allDeleted = true
        repository.listByFolder(folder).first()
            .filter { it.createdAt < cutoffMillis && it.relativePath !in protectedPaths }
            .forEach { entity ->
                val file = getFile(entity)
                val deletedFromDisk = !file.exists() || runCatching {
                    SafeDelete.deleteTree(file)
                }.getOrDefault(false)

                if (deletedFromDisk) {
                    if (repository.deleteById(entity.id) == 0) {
                        allDeleted = false
                    }
                } else {
                    allDeleted = false
                }
            }
        allDeleted
    }

    private fun createTargetFile(folder: String, displayName: String, mimeType: String?): File {
        val dir = File(context.filesDir, folder)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return File(dir, FileUtils.buildUuidFileName(displayName = displayName, mimeType = mimeType))
    }

    private fun buildUuidFileName(displayName: String?, mimeType: String?): String =
        FileUtils.buildUuidFileName(displayName, mimeType)

    private suspend fun createManagedFileEntity(
        folder: String,
        file: File,
        displayName: String,
        mimeType: String,
    ): ManagedFileEntity {
        val now = System.currentTimeMillis()
        return repository.insert(
            ManagedFileEntity(
                folder = folder,
                relativePath = buildRelativePath(folder, file),
                displayName = displayName,
                mimeType = mimeType,
                sizeBytes = file.length(),
                createdAt = now,
                updatedAt = now,
            )
        )
    }

    private fun trackManagedFile(folder: String, file: File, displayName: String, mimeType: String) {
        val relativePath = buildRelativePath(folder, file)
        appScope.launch(Dispatchers.IO) {
            runCatching {
                val existing = repository.getByPath(relativePath)
                if (existing != null) {
                    return@runCatching
                }
                val now = System.currentTimeMillis()
                repository.insert(
                    ManagedFileEntity(
                        folder = folder,
                        relativePath = relativePath,
                        displayName = displayName,
                        mimeType = mimeType,
                        sizeBytes = file.length(),
                        createdAt = now,
                        updatedAt = now,
                    )
                )
                // A cancelled delivery may have deleted this UUID and its row during insert.
                if (!file.exists()) repository.deleteByPath(relativePath)
            }.onFailure {
                Log.e(TAG, "trackManagedFile: Failed to track file ${file.absolutePath}", it)
                Logging.log(
                    TAG,
                    "trackManagedFile: Failed to track file ${file.absolutePath} ${it.message} | ${it.stackTraceToString()}"
                )
            }
        }
    }

    private fun buildRelativePath(folder: String, file: File): String =
        FileUtils.buildRelativePath(folder, file)

    private fun getRelativePathInFilesDir(file: File): String? =
        FileUtils.getRelativePathInFilesDir(context.filesDir, file)

    fun getFileNameFromUri(uri: Uri): String? =
        FileUtils.getFileNameFromUri(context, uri)

    fun getFileMimeType(uri: Uri): String? =
        FileUtils.getFileMimeType(context, uri)

    private fun guessMimeType(file: File, fileName: String): String =
        FileUtils.guessMimeType(file, fileName)
}

data class SyncResult(
    val inserted: Int,
    val removed: Int,
)

object FileFolders {
    const val UPLOAD = "upload"
    const val SKILLS = "skills"
    const val BUILTIN_SKILLS = "builtin_skills"
    const val FONTS = "fonts"
    const val TOOL_OUTPUTS = "tool_outputs"
    const val MEDIA_CREATION = "media_creation"
    const val CHAT_DRAFTS = "chat_drafts"
}

suspend fun FilesManager.saveUploadFromUri(
    uri: Uri,
    displayName: String? = null,
    mimeType: String? = null,
): ManagedFileEntity = saveManagedFromUri(
    folder = FileFolders.UPLOAD,
    uri = uri,
    displayName = displayName,
    mimeType = mimeType,
)

suspend fun FilesManager.saveUploadFromBytes(
    bytes: ByteArray,
    displayName: String,
    mimeType: String = "application/octet-stream",
): ManagedFileEntity = saveManagedFromBytes(
    folder = FileFolders.UPLOAD,
    bytes = bytes,
    displayName = displayName,
    mimeType = mimeType,
)

suspend fun FilesManager.saveUploadText(
    text: String,
    displayName: String = "pasted_text.txt",
    mimeType: String = "text/plain",
): ManagedFileEntity = saveManagedText(
    folder = FileFolders.UPLOAD,
    text = text,
    displayName = displayName,
    mimeType = mimeType,
)
