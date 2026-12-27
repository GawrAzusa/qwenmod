package me.rerere.rikkahub.web.routes

import android.content.Context
import androidx.core.net.toUri
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.server.application.ApplicationCall
import io.ktor.server.http.content.LocalFileContent
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.utils.io.readAvailable
import me.rerere.rikkahub.data.db.entity.ManagedFileEntity
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.saveUploadFromBytes
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.NotFoundException
import me.rerere.rikkahub.web.PayloadTooLargeException
import me.rerere.rikkahub.web.dto.UploadFilesResponseDto
import me.rerere.rikkahub.web.dto.UploadedFileDto
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLEncoder

private const val MAX_UPLOAD_FILE_SIZE_BYTES = 20 * 1024 * 1024 // 20 MB
private const val MAX_UPLOAD_FILE_COUNT = 10
private const val MAX_UPLOAD_TOTAL_SIZE_BYTES = 40 * 1024 * 1024 // 40 MB

fun Route.filesRoutes(
    filesManager: FilesManager,
    context: Context
) {
    route("/files") {
        // POST /api/files/upload - Upload files
        post("/upload") {
            val multipart = call.receiveMultipart()
            val uploadedFiles = mutableListOf<UploadedFileDto>()
            var uploadedCount = 0
            var uploadedTotalBytes = 0L

            while (true) {
                val part = multipart.readPart() ?: break
                try {
                    when (part) {
                        is PartData.FileItem -> {
                            if (uploadedCount >= MAX_UPLOAD_FILE_COUNT) {
                                throw BadRequestException("Too many files: max $MAX_UPLOAD_FILE_COUNT")
                            }
                            val remainingTotalBytes = MAX_UPLOAD_TOTAL_SIZE_BYTES - uploadedTotalBytes
                            if (remainingTotalBytes <= 0) {
                                throw PayloadTooLargeException("Total upload size too large: max 40 MB")
                            }
                            val originalFileName = part.originalFileName
                                ?.takeIf { it.isNotBlank() }
                                ?: "file"
                            val displayName = sanitizeDisplayName(originalFileName)
                            val mimeType = part.contentType?.toString() ?: "application/octet-stream"
                            val maxBytesForPart = minOf(
                                MAX_UPLOAD_FILE_SIZE_BYTES.toLong(),
                                remainingTotalBytes,
                            ).toInt()
                            val bytes = readPartBytes(part, maxBytesForPart)
                            if (bytes.isEmpty()) {
                                throw BadRequestException("Uploaded file is empty")
                            }
                            uploadedCount++
                            uploadedTotalBytes += bytes.size

                            val entity = filesManager.saveUploadFromBytes(
                                bytes = bytes,
                                displayName = displayName,
                                mimeType = mimeType,
                            )
                            uploadedFiles.add(entity.toUploadedFileDto(filesManager))
                        }

                        else -> {
                            // Ignore non-file fields.
                        }
                    }
                } finally {
                    part.dispose()
                }
            }

            if (uploadedFiles.isEmpty()) {
                throw BadRequestException("No files uploaded")
            }

            call.respond(
                status = HttpStatusCode.Created,
                message = UploadFilesResponseDto(files = uploadedFiles)
            )
        }

        // DELETE /api/files/{id} - Delete uploaded file
        delete("/{id}") {
            val idParam = call.pathParameters["id"]
                ?: throw BadRequestException("Missing file id")
            val id = idParam.toLongOrNull()
                ?: throw BadRequestException("Invalid file id")

            val deleted = filesManager.delete(id, deleteFromDisk = true)
            if (!deleted) {
                throw NotFoundException("File not found")
            }

            call.respond(HttpStatusCode.OK, mapOf("status" to "deleted"))
        }

        // GET /api/files/id/{id} - Get file by ID
        get("/id/{id}") {
            val idParam = call.pathParameters["id"]
                ?: throw BadRequestException("Missing file id")
            val id = idParam.toLongOrNull()
                ?: throw BadRequestException("Invalid file id")

            val entity = filesManager.get(id)
                ?: throw NotFoundException("File not found")

            val file = filesManager.getFile(entity)
            if (!file.exists()) {
                throw NotFoundException("File not found on disk")
            }

            // MOD r25.3 (W2)：原来直接回写 entity.mimeType 并内联返回，上传的 html/svg 会成为
            // 同源页面。上传时的 mime 由客户端 multipart 头决定，不可信，这里和 /path 共用降级逻辑。
            call.respondInlineOrDownload(file, entity.mimeType, entity.displayName)
        }

        // GET /api/files/path/{...} - Get file by relative path
        get("/path/{path...}") {
            val relativePath = call.pathParameters.getAll("path")?.joinToString("/")
                ?: throw BadRequestException("Missing file path")

            // Validate path to prevent directory traversal attacks
            if (relativePath.contains("..") || relativePath.startsWith("/")) {
                throw BadRequestException("Invalid file path")
            }

            val filesDir = context.filesDir
            val file = File(filesDir, relativePath)

            // Ensure the file is within the app's files directory（按 canonical 路径算相对路径，
            // 软链指向 filesDir 内其他目录时也能被下面的目录白名单拦住）
            val canonicalRelative = runCatching {
                file.canonicalFile.relativeTo(filesDir.canonicalFile).invariantSeparatorsPath
            }.getOrNull()
            if (canonicalRelative.isNullOrEmpty() || canonicalRelative == ".." ||
                canonicalRelative.startsWith("../") || canonicalRelative.startsWith("/")
            ) {
                throw BadRequestException("Invalid file path")
            }

            // MOD r25.3 (W4)：filesDir 下还有 datastore/settings.preferences_pb（明文 API Key、
            // Web 访问密码）、databases 等目录，文件接口只该开放聊天附件所在的托管目录，
            // 或能在 managed_files 表里查到的文件；其余一律按不存在处理。
            val managed = filesManager.getByRelativePath(canonicalRelative)
            if (managed == null && canonicalRelative.substringBefore('/') !in WEB_SERVABLE_FOLDERS) {
                throw NotFoundException("File not found")
            }

            if (!file.exists() || !file.isFile) {
                throw NotFoundException("File not found")
            }

            // Use managed file MIME type first because on-disk file names are UUID-only.
            val managedFileMime = managed?.mimeType
            val contentType = if (!managedFileMime.isNullOrBlank()) {
                managedFileMime
            } else {
                when (file.extension.lowercase()) {
                    "jpg", "jpeg" -> ContentType.Image.JPEG.toString()
                    "png" -> ContentType.Image.PNG.toString()
                    "gif" -> ContentType.Image.GIF.toString()
                    "webp" -> ContentType("image", "webp").toString()
                    "svg" -> ContentType.Image.SVG.toString()
                    "pdf" -> ContentType.Application.Pdf.toString()
                    "json" -> ContentType.Application.Json.toString()
                    "txt", "log", "conf", "config", "diff", "patch" -> ContentType.Text.Plain.toString()
                    "md" -> ContentType("text", "markdown").toString()
                    "html", "htm" -> ContentType.Text.Html.toString()
                    "css" -> ContentType.Text.CSS.toString()
                    "xml" -> ContentType.Text.Xml.toString()
                    "csv" -> ContentType.Text.CSV.toString()
                    "yml", "yaml" -> ContentType("text", "yaml").toString()
                    "ini", "toml", "env" -> ContentType.Text.Plain.toString()
                    "go", "py", "rs", "java", "kt", "c", "cpp", "h", "cs", "rb", "php",
                    "swift", "dart", "scala", "sh", "bash", "zsh", "js", "ts", "tsx",
                    "jsx", "vue", "scss", "less", "sql", "graphql", "proto" -> ContentType.Text.Plain.toString()
                    "mp4" -> ContentType("video", "mp4").toString()
                    "webm" -> ContentType("video", "webm").toString()
                    "mp3" -> ContentType.Audio.MPEG.toString()
                    "wav" -> ContentType("audio", "wav").toString()
                    "ogg" -> ContentType("audio", "ogg").toString()
                    else -> ContentType.Application.OctetStream.toString()
                }
            }

            call.respondInlineOrDownload(file, contentType, managed?.displayName ?: file.name)
        }
    }
}

// MOD r25.3 (W4)：/api/files/path 只开放这些聊天附件目录（与 FilesManager.DELETABLE_CHAT_FOLDERS 一致）
private val WEB_SERVABLE_FOLDERS = setOf(
    "upload",
    "images",
    "tool_outputs",
    "media_creation",
    "chat_drafts",
)

// MOD: 只对浏览器按媒体处理、不会当文档执行脚本的类型内联返回，其余一律降级为附件下载
// 上传时的 mime 由客户端决定，用黑名单会漏掉 *+xml、text/xsl、空或未知类型（浏览器会按 XML/HTML 渲染或嗅探）
// /api/files/id 与 /api/files/path 共用
private val INLINE_IMAGE_TYPES = setOf(
    "image/png",
    "image/jpeg",
    "image/gif",
    "image/webp",
    "image/avif",
    "image/bmp",
    // Android 给 .bmp 的首选类型
    "image/x-ms-bmp",
    // 非标准别名，部分手机相册和输入法会这样标
    "image/jpg",
    "image/heic",
    "image/heif",
)
private val INLINE_EXACT_TYPES = INLINE_IMAGE_TYPES + setOf("application/pdf", "text/plain")
private val INLINE_MEDIA_TOP_TYPES = setOf("audio", "video")

internal data class FileResponseMode(val contentType: ContentType, val isAttachment: Boolean)

internal fun resolveFileResponseMode(declaredType: String?): FileResponseMode {
    val parsed = declaredType
        ?.let { raw -> runCatching { ContentType.parse(raw) }.getOrNull() }
        ?.takeIf { it.contentType.isNotBlank() && it.contentSubtype.isNotBlank() }
        ?: return downloadMode()
    val type = parsed.contentType.lowercase()
    val subtype = parsed.contentSubtype.lowercase()
    val isInline = "$type/$subtype" in INLINE_EXACT_TYPES ||
        // audio/x+xml 之类仍会被当成 XML 文档渲染
        (type in INLINE_MEDIA_TOP_TYPES && !subtype.contains("xml") && subtype.isToken())
    if (!isInline) return downloadMode()
    // 只保留 charset，其余参数没有用处
    val charset = parsed.parameter("charset")
    val inlineType = ContentType(type, subtype).let { base ->
        if (type == "text" && !charset.isNullOrBlank()) base.withParameter("charset", charset) else base
    }
    return FileResponseMode(inlineType, isAttachment = false)
}

private fun downloadMode() = FileResponseMode(ContentType.Application.OctetStream, isAttachment = true)

private fun String.isToken(): Boolean = all { it.isLetterOrDigit() || it in "!#$&-^_.+" }

private suspend fun ApplicationCall.respondInlineOrDownload(
    file: File,
    contentType: String?,
    downloadName: String,
) {
    val mode = resolveFileResponseMode(contentType)
    if (mode.isAttachment) {
        response.header(HttpHeaders.ContentDisposition, buildAttachmentContentDisposition(downloadName))
    }
    respond(LocalFileContent(file, mode.contentType))
}

/** Content-Disposition: attachment，带 ASCII 回退名和 RFC 5987 的 UTF-8 文件名 */
private fun buildAttachmentContentDisposition(rawName: String): String {
    val name = rawName
        .replace(Regex("[\\u0000-\\u001F\\u007F\"]"), "")
        .trim()
        .ifBlank { "file" }
    val asciiFallback = buildString {
        for (ch in name) {
            if (ch.code in 0x20..0x7E && ch != '\\' && ch != '"') append(ch) else append('_')
        }
    }.ifBlank { "file" }
    val encoded = URLEncoder.encode(name, "UTF-8").replace("+", "%20")
    return "attachment; filename=\"$asciiFallback\"; filename*=UTF-8''$encoded"
}

// GET /api/assets/{...} - Get file from app assets
fun Route.assetsRoutes(context: Context) {
    route("/assets") {
        get("/{path...}") {
            val relativePath = call.pathParameters.getAll("path")?.joinToString("/")
                ?: throw BadRequestException("Missing asset path")

            if (relativePath.contains("..") || relativePath.startsWith("/")) {
                throw BadRequestException("Invalid asset path")
            }

            val contentType = when (relativePath.substringAfterLast('.').lowercase()) {
                "jpg", "jpeg" -> ContentType.Image.JPEG
                "png" -> ContentType.Image.PNG
                "gif" -> ContentType.Image.GIF
                "webp" -> ContentType("image", "webp")
                "svg" -> ContentType.Image.SVG
                "json" -> ContentType.Application.Json
                "html" -> ContentType.Text.Html
                "txt" -> ContentType.Text.Plain
                else -> ContentType.Application.OctetStream
            }

            try {
                val inputStream = context.assets.open(relativePath)
                call.response.header("Content-Type", contentType.toString())
                call.respondOutputStream {
                    inputStream.use { it.copyTo(this) }
                }
            } catch (_: Exception) {
                throw NotFoundException("Asset not found: $relativePath")
            }
        }
    }
}

private suspend fun readPartBytes(part: PartData.FileItem, maxBytes: Int): ByteArray {
    val input = part.provider()
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var totalBytes = 0

    while (true) {
        val read = input.readAvailable(buffer, 0, buffer.size)
        if (read <= 0) break

        totalBytes += read
        if (totalBytes > maxBytes) {
            throw PayloadTooLargeException("Upload too large")
        }

        output.write(buffer, 0, read)
    }

    return output.toByteArray()
}

private fun sanitizeDisplayName(fileName: String): String {
    val normalized = fileName.substringAfterLast('/').substringAfterLast('\\')
    return normalized
        .replace(Regex("[\\u0000-\\u001F\\u007F]"), "")
        .ifBlank { "file" }
}

private fun ManagedFileEntity.toUploadedFileDto(filesManager: FilesManager) = UploadedFileDto(
    id = id,
    url = filesManager.getFile(this).toUri().toString(),
    fileName = displayName,
    mime = mimeType,
    size = sizeBytes,
)
