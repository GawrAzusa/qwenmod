package me.rerere.asr.providers

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.asr.ASRProviderSetting.SenseVoice
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

sealed interface SenseVoiceModelState {
    data object NotDownloaded : SenseVoiceModelState
    data class Downloading(val downloadedBytes: Long, val totalBytes: Long, val currentFile: String) : SenseVoiceModelState
    data class Ready(val totalBytesOnDisk: Long, val prewarmed: Boolean) : SenseVoiceModelState
    data class Error(val message: String) : SenseVoiceModelState
}

object SenseVoiceModelManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client by lazy {
        OkHttpClient.Builder().readTimeout(30, TimeUnit.SECONDS).followSslRedirects(false).build()
    }
    private val mutableState = MutableStateFlow<SenseVoiceModelState>(SenseVoiceModelState.NotDownloaded)
    val state = mutableState.asStateFlow()
    private val access = Mutex()
    private val runtime = SenseVoiceRuntime()
    @Volatile private var download: SenseVoiceDownload? = null
    @Volatile internal var deleting = false
        private set

    internal fun directory(context: Context) = File(context.noBackupFilesDir, "asr/sensevoice-int8-2025-09-09")

    // Only verified files are renamed into place. Re-hash before first JNI load and manual verification.
    internal fun installed(dir: File) = senseFiles.all { dir.resolve(it.name).length() == it.bytes }
    fun isDownloaded(context: Context) = !deleting && download == null && installed(directory(context))

    fun refresh(context: Context) {
        val dir = directory(context)
        scope.launch {
            access.withLock {
                if (mutableState.value is SenseVoiceModelState.NotDownloaded && installed(dir)) {
                    mutableState.value = SenseVoiceModelState.Ready(senseBytes, false)
                }
            }
        }
    }

    // This is the sole network entry point; only Settings invokes it.
    @Synchronized
    fun downloadModel(context: Context, source: String) {
        if (download != null || deleting || state.value is SenseVoiceModelState.Ready) return
        val dir = directory(context)
        val task = SenseVoiceDownload(dir, client) { mutableState.value = it }
        download = task
        mutableState.value = SenseVoiceModelState.Downloading(0, senseBytes, senseModel.name)
        scope.launch {
            access.withLock {
                runtime.release()
                val result = try {
                    task.install(source)
                    SenseVoiceModelState.Ready(senseBytes, false)
                } catch (_: CancellationException) {
                    if (installed(dir)) SenseVoiceModelState.Ready(senseBytes, false)
                    else SenseVoiceModelState.NotDownloaded
                } catch (e: Exception) {
                    SenseVoiceModelState.Error(e.message ?: e.toString())
                }
                synchronized(this@SenseVoiceModelManager) {
                    download = null
                    mutableState.value = result
                }
            }
        }
    }

    fun cancelDownload() { download?.cancel() }

    @Synchronized
    fun deleteModel(context: Context) {
        if (deleting) return
        deleting = true
        cancelDownload()
        val dir = directory(context)
        scope.launch {
            access.withLock {
                try {
                    runtime.release()
                    removeSenseFiles(dir)
                    mutableState.value = SenseVoiceModelState.NotDownloaded
                } catch (e: Exception) {
                    mutableState.value = SenseVoiceModelState.Error(e.message ?: e.toString())
                } finally {
                    deleting = false
                }
            }
        }
    }

    suspend fun prewarm(context: Context, provider: SenseVoice, verify: Boolean = false) {
        withContext(Dispatchers.IO) {
            if (!isDownloaded(context)) return@withContext
            withEngine(directory(context), provider, verify) { /* Loading both handles is the warmup. */ }
        }
    }

    // A lease includes capture, all its decoder children and cleanup. Delete waits for that lease.
    internal suspend fun withEngine(
        dir: File,
        provider: SenseVoice,
        verify: Boolean = false,
        block: suspend (SenseEngine) -> Unit,
    ) {
        check(!deleting && download == null && installed(dir)) { MISSING_MODEL }
        access.withLock {
            check(!deleting && download == null && installed(dir)) { MISSING_MODEL }
            val engine = try {
                runtime.open(dir, provider, verify)
            } catch (e: Exception) {
                runtime.release()
                mutableState.value = SenseVoiceModelState.Error(e.message ?: e.toString())
                throw e
            } catch (e: LinkageError) {
                mutableState.value = SenseVoiceModelState.Error(e.message ?: e.toString())
                throw IllegalStateException("SenseVoice JNI: ${e.message}", e)
            }
            try {
                mutableState.value = SenseVoiceModelState.Ready(senseBytes, true)
                block(engine)
            } finally {
                engine.close()
            }
        }
    }
}

internal const val MISSING_MODEL = "SenseVoice 本地模型尚未下载，请先在「设置 → 语音」中下载模型"
