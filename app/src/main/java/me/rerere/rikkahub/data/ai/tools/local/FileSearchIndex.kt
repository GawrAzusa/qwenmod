package me.rerere.rikkahub.data.ai.tools.local

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.ContentObserver
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import me.rerere.common.android.RedactedLog
import java.io.File
import java.util.Locale

/**
 * #21: Everything 风格本地文件检索索引（只存元数据，不读文件内容、不写明文路径日志、不上传）。
 * 使用应用私有 SQLite 数据库；后台构建/刷新走 WorkManager；索引未就绪时 search_files 回退直查 MediaStore。
 */
data class FileSearchIndexStatus(
    val ready: Boolean = false,
    val running: Boolean = false,
    val processed: Int = 0,
    val total: Int = 0,
    val count: Int = 0,
    val lastIndexedAt: Long = 0L,
    val allFilesAccess: Boolean = false,
    val error: String? = null,
)

internal fun tokenizeFileQuery(raw: String?): List<String> =
    raw.orEmpty().trim().lowercase(Locale.ROOT).split(Regex("\\s+")).filter { it.isNotEmpty() }

/** 不索引应用私有目录和 Android/data、Android/obb；MediaStore 本身不跟随符号链接。 */
internal fun isExcludedIndexPath(relativePath: String, fullPath: String): Boolean {
    val rel = relativePath.replace('\\', '/').trimStart('/').lowercase(Locale.ROOT)
    val full = fullPath.replace('\\', '/').lowercase(Locale.ROOT)
    if (rel.startsWith("android/data/") || rel.startsWith("android/obb/")) return true
    if (full.contains("/android/data/") || full.contains("/android/obb/")) return true
    if (full.startsWith("/data/") || full.contains("/data/user/")) return true
    // 跳过明显的应用私有目录（例如 /Android/data/<pkg>/... 已被覆盖）
    return full.contains("/cache/") && full.contains("/data/")
}

object FileSearchIndex {
    private const val TAG = "FileSearchIndex"
    private const val DB_NAME = "file_search_index.db"
    private const val DB_VERSION = 1
    private const val PREFS = "file_search_index_meta"
    private const val KEY_BUILT = "built"
    private const val KEY_LAST_INDEXED_AT = "last_indexed_at"
    private const val KEY_COUNT = "count"
    private const val KEY_ALL_FILES = "all_files_access"
    private const val WORK_NAME = "file_search_index_build"
    private const val STALE_REFRESH_MS = 24L * 60 * 60 * 1000L
    private const val PROGRESS_UPDATE_STEP = 100

    private val _status = MutableStateFlow(FileSearchIndexStatus())
    val status: StateFlow<FileSearchIndexStatus> = _status.asStateFlow()

    private var initialized = false
    private var observerRegistered = false

    private class IndexDatabase(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE files(
                    uri TEXT PRIMARY KEY,
                    name TEXT NOT NULL,
                    name_lc TEXT NOT NULL,
                    path_lc TEXT NOT NULL,
                    mime TEXT,
                    size INTEGER NOT NULL,
                    date_added INTEGER NOT NULL,
                    date_modified INTEGER NOT NULL,
                    album TEXT,
                    relative_path TEXT,
                    full_path TEXT,
                    volume TEXT,
                    duration INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX idx_files_date ON files(date_added)")
            db.execSQL("CREATE INDEX idx_files_modified ON files(date_modified)")
            db.execSQL("CREATE INDEX idx_files_size ON files(size)")
            db.execSQL("CREATE INDEX idx_files_mime ON files(mime)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        initialized = true
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val built = prefs.getBoolean(KEY_BUILT, false)
        _status.value = FileSearchIndexStatus(
            ready = built,
            running = false,
            count = if (built) prefs.getInt(KEY_COUNT, 0) else 0,
            lastIndexedAt = if (built) prefs.getLong(KEY_LAST_INDEXED_AT, 0L) else 0L,
            allFilesAccess = hasAllFilesAccess(app),
        )
    }

    fun snapshot(context: Context): FileSearchIndexStatus {
        init(context)
        return _status.value
    }

    fun hasAllFilesAccess(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
            runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)

    fun startBuild(context: Context, force: Boolean = true) {
        val app = context.applicationContext
        init(app)
        val current = _status.value
        if (!force && current.running) return
        _status.value = current.copy(
            running = true,
            processed = 0,
            total = 0,
            error = null,
            allFilesAccess = hasAllFilesAccess(app),
        )
        runCatching {
            WorkManager.getInstance(app).enqueueUniqueWork(
                WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<FileSearchIndexWorker>().build(),
            )
        }.onFailure {
            RedactedLog.e(TAG, "enqueue index build failed", it)
            _status.value = _status.value.copy(running = false, error = "无法启动后台索引任务")
        }
    }

    fun cancelBuild(context: Context) {
        val app = context.applicationContext
        init(app)
        runCatching { WorkManager.getInstance(app).cancelUniqueWork(WORK_NAME) }
        _status.value = _status.value.copy(running = false, error = null)
    }

    fun deleteIndex(context: Context) {
        val app = context.applicationContext
        init(app)
        runCatching { WorkManager.getInstance(app).cancelUniqueWork(WORK_NAME) }
        runCatching { app.deleteDatabase(DB_NAME) }
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        _status.value = FileSearchIndexStatus(allFilesAccess = hasAllFilesAccess(app))
    }

    /** 内容变化监听（只在首次使用时注册一次，进程生命周期内有效；变更后节流重建）。 */
    @Synchronized
    fun startObserving(context: Context) {
        if (observerRegistered) return
        val app = context.applicationContext
        init(app)
        runCatching {
            val handler = Handler(Looper.getMainLooper())
            var pending = false
            val observer = object : ContentObserver(handler) {
                override fun onChange(selfChange: Boolean) {
                    if (pending) return
                    pending = true
                    handler.postDelayed({
                        pending = false
                        val current = _status.value
                        if (!current.running && current.ready) {
                            startBuild(app, force = false)
                        }
                    }, 15_000L)
                }
            }
            app.contentResolver.registerContentObserver(
                MediaStore.Files.getContentUri("external"),
                true,
                observer,
            )
            observerRegistered = true
        }.onFailure {
            RedactedLog.w(TAG, "register media observer failed: ${it.message}")
        }
    }

    private fun maybeScheduleRefresh(app: Context) {
        val current = _status.value
        if (current.ready && !current.running &&
            System.currentTimeMillis() - current.lastIndexedAt > STALE_REFRESH_MS
        ) {
            startBuild(app, force = false)
        }
    }

    suspend fun performBuild(context: Context) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        init(app)
        val allFiles = hasAllFilesAccess(app)
        val helper = IndexDatabase(app)
        val db = helper.writableDatabase
        val startedAt = System.currentTimeMillis()
        var processed = 0
        var total = 0
        var cursor: Cursor? = null
        db.beginTransaction()
        try {
            db.delete("files", null, null)
            val collection = MediaStore.Files.getContentUri("external")
            val projection = buildList {
                add(MediaStore.MediaColumns._ID)
                add(MediaStore.MediaColumns.DISPLAY_NAME)
                add(MediaStore.MediaColumns.MIME_TYPE)
                add(MediaStore.MediaColumns.SIZE)
                add(MediaStore.MediaColumns.DATE_ADDED)
                add(MediaStore.MediaColumns.DATE_MODIFIED)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    add(MediaStore.MediaColumns.RELATIVE_PATH)
                } else {
                    @Suppress("DEPRECATION")
                    add(MediaStore.MediaColumns.DATA)
                }
            }.toTypedArray()
            cursor = app.contentResolver.query(
                collection,
                projection,
                null,
                null,
                "${MediaStore.MediaColumns.DATE_ADDED} DESC",
            )
            val c = cursor
            if (c != null) {
                total = runCatching { c.count }.getOrDefault(0)
                _status.value = _status.value.copy(running = true, processed = 0, total = total, error = null)
                val idIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val mimeIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                val sizeIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                val addedIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
                val modifiedIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
                val relIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    c.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                } else -1
                val dataIdx = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    @Suppress("DEPRECATION")
                    c.getColumnIndex(MediaStore.MediaColumns.DATA)
                } else -1
                while (c.moveToNext()) {
                    if (processed % PROGRESS_UPDATE_STEP == 0) {
                        currentCoroutineContext().ensureActive()
                        _status.value = _status.value.copy(processed = processed, total = total)
                    }
                    val id = c.getLong(idIdx)
                    val name = c.getString(nameIdx)?.trim().orEmpty()
                    if (name.isEmpty()) continue
                    val mime = c.getString(mimeIdx).orEmpty()
                    val size = if (c.isNull(sizeIdx)) 0L else c.getLong(sizeIdx)
                    val dateAdded = if (c.isNull(addedIdx)) 0L else c.getLong(addedIdx) * 1000L
                    val dateModified = if (c.isNull(modifiedIdx)) dateAdded else c.getLong(modifiedIdx) * 1000L
                    val relative = if (relIdx >= 0) c.getString(relIdx).orEmpty() else ""
                    val dataPath = if (dataIdx >= 0) c.getString(dataIdx).orEmpty() else ""
                    if (isExcludedIndexPath(relative, dataPath)) continue
                    val relPath = when {
                        relative.isNotBlank() -> relative
                        dataPath.isNotBlank() -> relativeFromAbsolutePath(dataPath)
                        else -> ""
                    }
                    val fullPath = when {
                        dataPath.isNotBlank() -> dataPath
                        relPath.isNotBlank() -> "/storage/emulated/0/${relPath.trimStart('/')}"
                        else -> ""
                    }
                    val album = when {
                        relPath.isNotBlank() -> relPath.trimEnd('/').substringAfterLast('/')
                        fullPath.isNotBlank() -> File(fullPath).parentFile?.name.orEmpty()
                        else -> ""
                    }
                    val collectionUri: Uri = when {
                        mime.startsWith("image/") -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                        mime.startsWith("video/") -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                        mime.startsWith("audio/") -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                        else -> collection
                    }
                    val values = ContentValues().apply {
                        put("uri", ContentUris.withAppendedId(collectionUri, id).toString())
                        put("name", name)
                        put("name_lc", name.lowercase(Locale.ROOT))
                        put("path_lc", "${name.lowercase(Locale.ROOT)} ${relPath.lowercase(Locale.ROOT)} ${fullPath.lowercase(Locale.ROOT)}")
                        put("mime", mime)
                        put("size", size)
                        put("date_added", dateAdded)
                        put("date_modified", dateModified)
                        put("album", album)
                        put("relative_path", relPath)
                        put("full_path", fullPath)
                        put("volume", "external")
                        put("duration", 0L)
                    }
                    db.insertWithOnConflict("files", null, values, SQLiteDatabase.CONFLICT_REPLACE)
                    processed++
                }
            }
            currentCoroutineContext().ensureActive()
            db.setTransactionSuccessful()
            db.endTransaction()
            val finishedAt = System.currentTimeMillis()
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_BUILT, true)
                .putLong(KEY_LAST_INDEXED_AT, finishedAt)
                .putInt(KEY_COUNT, processed)
                .putBoolean(KEY_ALL_FILES, allFiles)
                .apply()
            _status.value = FileSearchIndexStatus(
                ready = true,
                running = false,
                processed = processed,
                total = total,
                count = processed,
                lastIndexedAt = finishedAt,
                allFilesAccess = allFiles,
                error = null,
            )
            RedactedLog.i(TAG, "index built: $processed files in ${finishedAt - startedAt}ms allFiles=$allFiles")
        } catch (e: CancellationException) {
            runCatching { db.endTransaction() }
            _status.value = _status.value.copy(running = false, error = null)
            throw e
        } catch (t: Throwable) {
            runCatching { db.endTransaction() }
            _status.value = _status.value.copy(
                running = false,
                error = t.message?.take(160) ?: "索引构建失败",
            )
            RedactedLog.e(TAG, "index build failed", t)
            throw t
        } finally {
            runCatching { cursor?.close() }
            runCatching { helper.close() }
        }
    }

    private fun relativeFromAbsolutePath(path: String): String {
        val root = Environment.getExternalStorageDirectory().absolutePath.trimEnd('/')
        val normalized = path.replace('\\', '/')
        if (normalized.startsWith("$root/")) return normalized.removePrefix("$root/")
        val marker = "/emulated/0/"
        val idx = normalized.indexOf(marker)
        if (idx >= 0) return normalized.substring(idx + marker.length)
        return normalized.substringAfterLast('/').let { "" }
    }

    /**
     * 查询本地索引；索引未建立返回 null（调用方回退 MediaStore 直查）。
     * action = photos / videos / media / files。
     */
    internal fun query(
        context: Context,
        action: String,
        query: String?,
        album: String?,
        sinceMs: Long?,
        untilMs: Long?,
        mimeFilter: String?,
        limit: Int,
        sort: String?,
    ): List<SearchFileItem>? {
        val app = context.applicationContext
        init(app)
        if (!_status.value.ready) return null
        maybeScheduleRefresh(app)
        return runCatching {
            val helper = IndexDatabase(app)
            try {
                val db = helper.readableDatabase
                val conditions = mutableListOf<String>()
                val args = mutableListOf<String>()
                when (action) {
                    "photos" -> conditions += "mime LIKE 'image/%'"
                    "videos" -> conditions += "mime LIKE 'video/%'"
                    "media" -> conditions += "(mime LIKE 'image/%' OR mime LIKE 'video/%')"
                    else -> conditions += "(mime IS NULL OR (mime NOT LIKE 'image/%' AND mime NOT LIKE 'video/%'))"
                }
                val keywords = tokenizeFileQuery(query)
                keywords.forEach { kw ->
                    conditions += "(name_lc LIKE ? ESCAPE '\\' OR path_lc LIKE ? ESCAPE '\\')"
                    val pattern = "%${escapeLike(kw)}%"
                    args += pattern
                    args += pattern
                }
                album?.takeIf { it.isNotBlank() }?.let { raw ->
                    val pattern = "%${escapeLike(raw.trim().lowercase(Locale.ROOT))}%"
                    conditions += "(album LIKE ? ESCAPE '\\' OR relative_path LIKE ? ESCAPE '\\' OR path_lc LIKE ? ESCAPE '\\')"
                    args += pattern
                    args += pattern
                    args += pattern
                }
                sinceMs?.let {
                    conditions += "date_added >= ?"
                    args += it.toString()
                }
                untilMs?.let {
                    conditions += "date_added <= ?"
                    args += it.toString()
                }
                mimeFilter?.takeIf { it.isNotBlank() }?.let { raw ->
                    val pattern = if (raw.contains('/')) {
                        "${escapeLike(raw.trim().lowercase(Locale.ROOT))}%"
                    } else {
                        "%${escapeLike(raw.trim().lowercase(Locale.ROOT))}%"
                    }
                    conditions += "mime LIKE ? ESCAPE '\\'"
                    args += pattern
                }
                val orderBy = when (sort) {
                    "name" -> "name_lc ASC, date_added DESC"
                    "date", "modified" -> "date_modified DESC, date_added DESC"
                    else -> if (keywords.isNotEmpty()) {
                        args += "${escapeLike(keywords.first())}%"
                        "CASE WHEN name_lc LIKE ? ESCAPE '\\' THEN 0 ELSE 1 END, date_added DESC"
                    } else {
                        "date_added DESC"
                    }
                }
                val result = mutableListOf<SearchFileItem>()
                db.query(
                    "files",
                    arrayOf(
                        "uri", "name", "mime", "size", "date_added", "date_modified",
                        "album", "relative_path", "full_path", "duration",
                    ),
                    conditions.joinToString(" AND ").takeIf { it.isNotBlank() },
                    args.takeIf { it.isNotEmpty() }?.toTypedArray(),
                    null,
                    null,
                    orderBy,
                    limit.coerceIn(1, 100).toString(),
                ).use { c ->
                    while (c.moveToNext()) {
                        val relative = c.getString(c.getColumnIndexOrThrow("relative_path")).orEmpty()
                        val fullPath = c.getString(c.getColumnIndexOrThrow("full_path")).orEmpty()
                        val duration = c.getLong(c.getColumnIndexOrThrow("duration"))
                        result += SearchFileItem(
                            uri = c.getString(c.getColumnIndexOrThrow("uri")).orEmpty(),
                            name = c.getString(c.getColumnIndexOrThrow("name")).orEmpty(),
                            mime = c.getString(c.getColumnIndexOrThrow("mime")).orEmpty(),
                            sizeBytes = c.getLong(c.getColumnIndexOrThrow("size")),
                            dateAddedMs = c.getLong(c.getColumnIndexOrThrow("date_added")),
                            album = c.getString(c.getColumnIndexOrThrow("album")).orEmpty(),
                            relativePath = relative,
                            durationMs = duration,
                            fullPath = fullPath.ifBlank { relative },
                            indexed = true,
                        )
                    }
                }
                result
            } finally {
                runCatching { helper.close() }
            }
        }.onFailure {
            RedactedLog.w(TAG, "index query failed, fallback to MediaStore: ${it.message}")
        }.getOrNull()
    }

    private fun escapeLike(raw: String): String =
        raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
}

class FileSearchIndexWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        return try {
            FileSearchIndex.performBuild(applicationContext)
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Result.failure()
        }
    }
}