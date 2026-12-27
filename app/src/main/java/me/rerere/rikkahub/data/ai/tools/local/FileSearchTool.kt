package me.rerere.rikkahub.data.ai.tools.local

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.RuntimePermissionGroupKey
import me.rerere.rikkahub.utils.RuntimePermissionState
import me.rerere.rikkahub.utils.runtimePermissionGroups
import me.rerere.rikkahub.utils.runtimePermissionState
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * MOD r20: 文件与相册检索工具。
 * photos/videos/media 走 MediaStore 图片/视频集合（受照片和视频权限、Android 14 部分授权限制）；
 * files 走 MediaStore.Files 检索已入库的文档等非图片视频文件（Android 11+ 想搜全盘需要「所有文件访问权限」）。
 */
internal data class SearchFileItem(
    val uri: String,
    val name: String,
    val mime: String,
    val sizeBytes: Long,
    val dateAddedMs: Long,
    val album: String,
    val relativePath: String,
    val durationMs: Long,
    val fullPath: String = "",
    val indexed: Boolean = false,
)

private const val ACTION_PHOTOS = "photos"
private const val ACTION_VIDEOS = "videos"
private const val ACTION_MEDIA = "media"
private const val ACTION_FILES = "files"

internal fun buildFileSearchTool(context: Context): Tool = Tool(
    name = "search_files",
    description = """
        Search photos, videos and files indexed on the device.
        action=photos searches images, action=videos searches videos, action=media searches both images and videos,
        action=files searches other indexed files (documents, downloads, archives, audio, etc., excluding images/videos).
        Optional filters:
        - query: case-insensitive substring match on file name.
        - album: substring match on album name / bucket / relative folder path.
        - since / until: time range (ISO-8601 date like 2026-12-01, date-time, or epoch milliseconds);
          date-only 'until' includes that whole day.
        - mime: MIME type or substring for action=files (e.g. application/pdf or pdf).
        - sort: relevance (default when query is given), name, or date (newest modified first).
        - limit: max items to return, default 30, max 100.
        Uses the local Everything-style metadata index when ready (fast substring search over file name and path, multi-keyword
        AND with spaces); if the index has not been built yet, falls back to a direct MediaStore query and reports indexed=false.
        Returns matching items with content uri, file name, MIME type, size, date, path, album / relative path
        and (for videos) duration. Photos/videos require the Photos and videos permission; on Android 14 partial
        access only selected items are searchable. Searching all files on Android 11+ additionally needs the
        "All files access" special permission for complete results; without it only indexed/cached files may appear.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", buildJsonObject {
                    put("type", "string")
                    put(
                        "enum",
                        JsonArray(
                            listOf(ACTION_PHOTOS, ACTION_VIDEOS, ACTION_MEDIA, ACTION_FILES)
                                .map { JsonPrimitive(it) }
                        )
                    )
                    put("description", "What to search: photos, videos, media (photos+videos), or files.")
                })
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional keyword matched against the file name (case-insensitive substring).")
                })
                put("album", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional album / folder name substring filter (e.g. Camera, WeiXin, Download).")
                })
                put("since", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional start time: ISO-8601 date/date-time or epoch milliseconds.")
                })
                put("until", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional end time: ISO-8601 date/date-time or epoch milliseconds; date-only includes the whole day.")
                })
                put("mime", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional MIME type filter for action=files, e.g. application/pdf or pdf.")
                })
                put("sort", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(listOf("relevance", "name", "date").map { JsonPrimitive(it) }))
                    put("description", "Optional sort: relevance (default with query), name, or date (newest modified first).")
                })
                put("limit", buildJsonObject {
                    put("type", "integer")
                    put("description", "Maximum number of items to return. Default 30, max 100.")
                })
            },
            required = listOf("action")
        )
    },
    execute = { args ->
        val params = args.jsonObject
        val action = params["action"]?.jsonPrimitive?.contentOrNull ?: error("action is required")
        if (action !in listOf(ACTION_PHOTOS, ACTION_VIDEOS, ACTION_MEDIA, ACTION_FILES)) {
            return@Tool listOf(UIMessagePart.Text(errorJson("unknown action: $action").toString()))
        }
        val limit = (params["limit"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 30).coerceIn(1, 100)
        val sort = params["sort"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
            ?.takeIf { it in listOf("relevance", "name", "date") }
        val query = params["query"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val album = params["album"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val mime = params["mime"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val zone = ZoneId.systemDefault()
        val sinceMs = params["since"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { raw ->
            runCatching { parseSearchTime(raw, isEnd = false, zone) }.getOrElse {
                return@Tool listOf(UIMessagePart.Text(errorJson("INVALID_TIME: ${it.message}").toString()))
            }
        }
        val untilMs = params["until"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { raw ->
            runCatching { parseSearchTime(raw, isEnd = true, zone) }.getOrElse {
                return@Tool listOf(UIMessagePart.Text(errorJson("INVALID_TIME: ${it.message}").toString()))
            }
        }

        if (action != ACTION_FILES) {
            val mediaGroup = runtimePermissionGroups().firstOrNull { it.key == RuntimePermissionGroupKey.MEDIA }
            val mediaState = mediaGroup?.let { context.runtimePermissionState(it) } ?: RuntimePermissionState.MISSING
            if (mediaState == RuntimePermissionState.MISSING) {
                val payload = buildJsonObject {
                    put("error", "NO_PERMISSION")
                    put("permission", "missing")
                    put(
                        "message",
                        "Photos and videos permission is not granted. Ask the user to grant media permissions " +
                            "(Settings → Permission check, or system settings → Photos and videos → Allow all photos), then retry."
                    )
                }
                return@Tool listOf(UIMessagePart.Text(payload.toString()))
            }
        }

        val mediaPermissionState = runtimePermissionGroups()
            .firstOrNull { it.key == RuntimePermissionGroupKey.MEDIA }
            ?.let { context.runtimePermissionState(it) } ?: RuntimePermissionState.MISSING
        val allFilesAccess = Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
            runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)

        val indexedItems = try {
            FileSearchIndex.query(
                context = context,
                action = action,
                query = query,
                album = album,
                sinceMs = sinceMs,
                untilMs = untilMs,
                mimeFilter = mime,
                limit = limit,
                sort = sort,
            )
        } catch (_: Throwable) {
            null
        }
        val indexUsed = indexedItems != null
        val items = try {
            indexedItems ?: when (action) {
                ACTION_PHOTOS -> queryMediaCollection(
                    context = context,
                    collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    isVideo = false,
                    query = query,
                    album = album,
                    sinceMs = sinceMs,
                    untilMs = untilMs,
                    limit = limit,
                    excludeMedia = false,
                    mimeFilter = null,
                )

                ACTION_VIDEOS -> queryMediaCollection(
                    context = context,
                    collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    isVideo = true,
                    query = query,
                    album = album,
                    sinceMs = sinceMs,
                    untilMs = untilMs,
                    limit = limit,
                    excludeMedia = false,
                    mimeFilter = null,
                )

                ACTION_MEDIA -> {
                    val images = queryMediaCollection(
                        context = context,
                        collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        isVideo = false,
                        query = query,
                        album = album,
                        sinceMs = sinceMs,
                        untilMs = untilMs,
                        limit = limit,
                        excludeMedia = false,
                        mimeFilter = null,
                    )
                    val videos = queryMediaCollection(
                        context = context,
                        collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                        isVideo = true,
                        query = query,
                        album = album,
                        sinceMs = sinceMs,
                        untilMs = untilMs,
                        limit = limit,
                        excludeMedia = false,
                        mimeFilter = null,
                    )
                    (images + videos).sortedByDescending { it.dateAddedMs }.take(limit)
                }

                else -> queryMediaCollection(
                    context = context,
                    collection = MediaStore.Files.getContentUri("external"),
                    isVideo = false,
                    query = query,
                    album = album,
                    sinceMs = sinceMs,
                    untilMs = untilMs,
                    limit = limit,
                    excludeMedia = true,
                    mimeFilter = mime,
                )
            }
        } catch (e: SecurityException) {
            val payload = buildJsonObject {
                put("error", "NO_PERMISSION")
                put("message", "Storage/media permission denied: ${e.message ?: "SecurityException"}")
            }
            return@Tool listOf(UIMessagePart.Text(payload.toString()))
        } catch (e: Exception) {
            val payload = buildJsonObject {
                put("error", "QUERY_FAILED")
                put("message", e.message ?: "Failed to query MediaStore.")
            }
            return@Tool listOf(UIMessagePart.Text(payload.toString()))
        }

        val payload = buildJsonObject {
            put("action", action)
            put("count", items.size)
            put("indexed", indexUsed)
            val indexStatus = FileSearchIndex.snapshot(context)
            if (indexUsed) {
                put("index_count", indexStatus.count)
                put("index_last_updated_ms", indexStatus.lastIndexedAt)
                put("index_sort", sort ?: if (query != null) "relevance" else "date")
                if (indexStatus.running) put("index_rebuilding", true)
            } else {
                put(
                    "index_note",
                    "Local file index is not ready; used direct MediaStore query. " +
                        "The user can build it in Assistant → Local tools → File search."
                )
            }
            put("items", JsonArray(items.map { item ->
                buildJsonObject {
                    put("uri", item.uri)
                    put("name", item.name)
                    put("mime", item.mime)
                    put("size_bytes", item.sizeBytes)
                    put("date_added_ms", item.dateAddedMs)
                    put(
                        "date_added",
                        Instant.ofEpochMilli(item.dateAddedMs).atZone(zone).withNano(0).toString()
                    )
                    put("album", item.album)
                    put("relative_path", item.relativePath)
                    if (item.fullPath.isNotBlank()) put("path", item.fullPath)
                    put("indexed", item.indexed)
                    if (item.durationMs > 0) put("duration_ms", item.durationMs)
                }
            }))
            if (action != ACTION_FILES) {
                put("media_permission", mediaPermissionState.name.lowercase())
                if (mediaPermissionState == RuntimePermissionState.PARTIAL) {
                    put(
                        "permission_note",
                        "Partial photo/video access: only user-selected items are searchable. " +
                            "Ask the user to switch to \"Allow all photos\" in system settings for full results."
                    )
                }
            } else {
                put("all_files_access", allFilesAccess)
                if (!allFilesAccess) {
                    put(
                        "permission_note",
                        "Without All files access (所有文件访问权限), Android only exposes limited indexed files. " +
                            "Ask the user to grant All files access in Permission check for complete file search."
                    )
                }
            }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    },
)


private fun queryMediaCollection(
    context: Context,
    collection: Uri,
    isVideo: Boolean,
    query: String?,
    album: String?,
    sinceMs: Long?,
    untilMs: Long?,
    limit: Int,
    excludeMedia: Boolean,
    mimeFilter: String?,
): List<SearchFileItem> {
    val isQ = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
    val projection = mutableListOf(
        MediaStore.MediaColumns._ID,
        MediaStore.MediaColumns.DISPLAY_NAME,
        MediaStore.MediaColumns.MIME_TYPE,
        MediaStore.MediaColumns.SIZE,
        MediaStore.MediaColumns.DATE_ADDED,
    )
    // r21: MediaStore.Files 集合（action=files）不保证支持 BUCKET_* 列，仅媒体集合使用
    val includeBucket = isQ && !excludeMedia
    if (isQ) {
        if (includeBucket) {
            projection.add(MediaStore.MediaColumns.BUCKET_ID)
            projection.add(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
        }
        projection.add(MediaStore.MediaColumns.RELATIVE_PATH)
    } else {
        @Suppress("DEPRECATION")
        projection.add(MediaStore.MediaColumns.DATA)
    }
    if (isVideo) projection.add(MediaStore.Video.VideoColumns.DURATION)

    val selections = mutableListOf<String>()
    val selectionArgs = mutableListOf<String>()
    query?.let {
        selections.add("${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?")
        selectionArgs.add("%$it%")
    }
    album?.let {
        if (includeBucket) {
            selections.add(
                "(${MediaStore.MediaColumns.BUCKET_DISPLAY_NAME} LIKE ? OR ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?)"
            )
            selectionArgs.add("%$it%")
            selectionArgs.add("%$it%")
        } else if (isQ) {
            selections.add("${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?")
            selectionArgs.add("%$it%")
        } else {
            @Suppress("DEPRECATION")
            selections.add("${MediaStore.MediaColumns.DATA} LIKE ?")
            selectionArgs.add("%$it%")
        }
    }
    sinceMs?.let {
        // r21: DATE_ADDED 是秒，统一换算到毫秒比较，避免直到秒边界时误排除
        selections.add("${MediaStore.MediaColumns.DATE_ADDED} * 1000 >= ?")
        selectionArgs.add(it.toString())
    }
    untilMs?.let {
        selections.add("${MediaStore.MediaColumns.DATE_ADDED} * 1000 <= ?")
        selectionArgs.add(it.toString())
    }
    if (excludeMedia) {
        selections.add(
            "(${MediaStore.MediaColumns.MIME_TYPE} IS NULL OR (" +
                "${MediaStore.MediaColumns.MIME_TYPE} NOT LIKE 'image/%' AND " +
                "${MediaStore.MediaColumns.MIME_TYPE} NOT LIKE 'video/%'))"
        )
    }
    mimeFilter?.let {
        val pattern = if (it.contains('/')) "$it%" else "%$it%"
        selections.add("${MediaStore.MediaColumns.MIME_TYPE} LIKE ?")
        selectionArgs.add(pattern)
    }

    val selection = selections.takeIf { it.isNotEmpty() }?.joinToString(" AND ")
    val sortOrder = "${MediaStore.MediaColumns.DATE_ADDED} DESC"
    val result = mutableListOf<SearchFileItem>()
    context.contentResolver.query(
        collection,
        projection.toTypedArray(),
        selection,
        selectionArgs.takeIf { it.isNotEmpty() }?.toTypedArray(),
        sortOrder,
    )?.use { cursor ->
        val idIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
        val nameIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
        val mimeIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
        val sizeIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
        val dateIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
        val bucketNameIndex = if (includeBucket) cursor.getColumnIndex(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME) else -1
        val relativeIndex = if (isQ) cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH) else -1
        val dataIndex = if (!isQ) {
            @Suppress("DEPRECATION")
            cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
        } else -1
        val durationIndex = if (isVideo) cursor.getColumnIndex(MediaStore.Video.VideoColumns.DURATION) else -1
        var count = 0
        while (cursor.moveToNext() && count < limit) {
            val id = cursor.getLong(idIndex)
            val name = cursor.getString(nameIndex).orEmpty()
            val mime = cursor.getString(mimeIndex).orEmpty()
            val size = if (cursor.isNull(sizeIndex)) 0L else cursor.getLong(sizeIndex)
            val dateAdded = if (cursor.isNull(dateIndex)) 0L else cursor.getLong(dateIndex) * 1000L
            val bucket = if (bucketNameIndex >= 0) cursor.getString(bucketNameIndex).orEmpty() else ""
            val relative = if (relativeIndex >= 0) cursor.getString(relativeIndex).orEmpty() else ""
            val dataPath = if (dataIndex >= 0) cursor.getString(dataIndex).orEmpty() else ""
            val duration = if (durationIndex >= 0 && !cursor.isNull(durationIndex)) cursor.getLong(durationIndex) else 0L
            val albumName = when {
                bucket.isNotBlank() -> bucket
                dataPath.isNotBlank() -> File(dataPath).parentFile?.name.orEmpty()
                relative.isNotBlank() -> relative.trimEnd('/').substringAfterLast('/')
                else -> ""
            }
            val relPath = when {
                relative.isNotBlank() -> relative
                dataPath.isNotBlank() -> {
                    val parent = File(dataPath).parent.orEmpty()
                    val root = Environment.getExternalStorageDirectory().absolutePath
                    if (parent.startsWith(root)) parent.removePrefix(root).trimStart('/').let { if (it.isBlank()) "/" else "/$it/" } else parent
                }
                else -> ""
            }
            result.add(
                SearchFileItem(
                    uri = ContentUris.withAppendedId(collection, id).toString(),
                    name = name,
                    mime = mime,
                    sizeBytes = size,
                    dateAddedMs = dateAdded,
                    album = albumName,
                    relativePath = relPath,
                    durationMs = duration,
                )
            )
            count++
        }
    }
    return result
}

private fun parseSearchTime(raw: String, isEnd: Boolean, zone: ZoneId): Long {
    val text = raw.trim()
    // r21: epoch 毫秒按原值参与时间比较（不再对 until 额外 +999ms 再被截断到秒）
    text.toLongOrNull()?.let { return it }
    runCatching { return OffsetDateTime.parse(text).toInstant().toEpochMilli() }
    runCatching { return Instant.parse(text).toEpochMilli() }
    runCatching { return LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli() }
    runCatching {
        val date = LocalDate.parse(text)
        return (if (isEnd) date.plusDays(1) else date).atStartOfDay(zone).toInstant().toEpochMilli()
    }
    // 常见 "yyyy-MM-dd HH:mm(:ss)" 格式
    runCatching {
        val fmt = if (text.length <= 16) DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        else DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        return LocalDateTime.parse(text, fmt).atZone(zone).toInstant().toEpochMilli()
    }
    error("Invalid time format: '$raw'. Use ISO-8601 date/date-time or epoch milliseconds.")
}

private fun errorJson(message: String): JsonObject = buildJsonObject { put("error", message) }