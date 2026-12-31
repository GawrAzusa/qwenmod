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
import me.rerere.asr.ASRProviderSetting.TinyAsr
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

private const val TINYASR_COMMIT = "c2e03f26442ab2e4b9e14c3919a85eede2f86d84"
private const val TINYASR_MODEL_REPO = "TelegramMessenger/TinyASR"
private const val TINYASR_VAD_GZ_NAME = "silero_vad.onnx.gz"
private const val TINYASR_VAD_GZ_BYTES = 1_936_861L
private const val TINYASR_MAX_ARCHIVE_EXTRA_BYTES = 1_000_000L

internal data class TinyAsrLanguageSpec(
    val code: String,
    val modelName: String,
    val gzName: String,
    val gzBytes: Long,
    val modelBytes: Long,
    val modelSha256: String,
) {
    val modelFile: ModelFile get() = ModelFile(modelName, modelBytes, modelSha256)
}

// Compressed sizes/hashes come from the Hugging Face mirror. The final uncompressed
// model hash is authoritative for every download source (GitHub's gzip container
// differs by a few bytes but unzips to the exact same TZF model file).
internal val tinyAsrLanguageSpecs = mapOf(
    "zh" to TinyAsrLanguageSpec(
        "zh", "zh.tzf", "zh.tzf.gz", 37_248_428L, 49_852_403L,
        "77e634e6b16298862169df056b9f279dc9d4fd13f982eccc4f690c86a35e1bdd",
    ),
    "en" to TinyAsrLanguageSpec(
        "en", "en-ru-uk.tzf", "en-ru-uk.tzf.gz", 33_400_935L, 38_257_705L,
        "78ab8bfdf294829dcc804ec9403283bb9ce4e69483ea59812c49ea5934b7ee69",
    ),
    "yue" to TinyAsrLanguageSpec(
        "yue", "yue.tzf", "yue.tzf.gz", 39_728_127L, 44_359_429L,
        "a1976fee77ded43003a17bfd6c77645b264c79b3d09543e2bb07d26fa648132c",
    ),
    "ja" to TinyAsrLanguageSpec(
        "ja", "ja.tzf", "ja.tzf.gz", 38_764_152L, 43_302_166L,
        "a26b9d0a81371d26fd8bb53feff6488051496d9843da86a74f5838dc560b6da8",
    ),
    "ko" to TinyAsrLanguageSpec(
        "ko", "ko.tzf", "ko.tzf.gz", 37_771_646L, 42_241_406L,
        "e35c44fd5da9f41daed7a7a2f18ef5cf3c00946a828de698258a28dce367dc4b",
    ),
)

internal val tinyAsrSupportedCodes = tinyAsrLanguageSpecs.keys

internal fun tinyAsrSpec(language: String): TinyAsrLanguageSpec =
    tinyAsrLanguageSpecs[language] ?: throw IllegalArgumentException("Invalid TinyASR language: $language")

internal val tinyAsrVad = ModelFile(
    "silero_vad.onnx", 2_204_103L,
    "f6f4407b41e05e277e7f5cfd9b9ae957b1dfe763c6076a934734c0b448e09b31",
)
internal val tinyAsrSherpaVad = ModelFile(
    "sherpa_vad.onnx", 643_854L,
    "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6",
)

internal fun tinyAsrFiles(spec: TinyAsrLanguageSpec) =
    listOf(spec.modelFile, tinyAsrVad, tinyAsrSherpaVad)

internal fun tinyAsrDownloadBytes(spec: TinyAsrLanguageSpec): Long {
    return spec.gzBytes + TINYASR_VAD_GZ_BYTES + tinyAsrSherpaVad.bytes
}

internal fun tinyAsrDiskBytes(spec: TinyAsrLanguageSpec): Long {
    return spec.modelBytes + tinyAsrVad.bytes + tinyAsrSherpaVad.bytes
}

internal fun removeTinyAsrFiles(root: File) {
    if (root.exists() && !root.deleteRecursively()) throw IOException("Could not delete local TinyASR models")
}

internal class TinyAsrDownload(
    private val dir: File,
    private val spec: TinyAsrLanguageSpec,
    private val client: OkHttpClient,
    private val progress: (TinyAsrModelState.Downloading) -> Unit,
) {
    @Volatile private var call: Call? = null
    @Volatile private var cancelled = false

    fun cancel() {
        cancelled = true
        call?.cancel()
    }

    private fun checkActive() {
        if (cancelled) throw CancellationException()
    }

    fun install(source: String) {
        checkActive()
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create model directory")
        val sources = if (source == "auto") listOf("hf_mirror", "huggingface", "github") else listOf(source)
        for ((index, site) in sources.withIndex()) {
            checkActive()
            try {
                installFrom(site)
                return
            } catch (e: IOException) {
                checkActive()
                if (index == sources.lastIndex) throw e
                // Gzip containers can differ slightly between mirrors; never append
                // bytes from one source to a partial archive from another.
                clearParts()
            }
        }
    }

    private fun installFrom(site: String) {
        val total = tinyAsrDownloadBytes(spec)
        var base = 0L

        fetchAndUnzip(
            archiveName = spec.gzName,
            target = spec.modelFile,
            url = modelUrl(site, spec.gzName),
            base = base,
            total = total,
            expectedArchiveBytes = spec.gzBytes,
        )
        base += spec.gzBytes

        fetchAndUnzip(
            archiveName = TINYASR_VAD_GZ_NAME,
            target = tinyAsrVad,
            url = modelUrl(site, TINYASR_VAD_GZ_NAME),
            base = base,
            total = total,
            expectedArchiveBytes = TINYASR_VAD_GZ_BYTES,
        )
        base += TINYASR_VAD_GZ_BYTES

        fetch(tinyAsrSherpaVad, sherpaVadUrl(site), base, total)
        clearParts()
    }

    private fun modelUrl(site: String, name: String): String = when (site) {
        "hf_mirror" -> "https://hf-mirror.com/$TINYASR_MODEL_REPO/resolve/main/models/$name"
        "huggingface" -> "https://huggingface.co/$TINYASR_MODEL_REPO/resolve/main/models/$name"
        "github" -> "https://raw.githubusercontent.com/dkaraush/tinyasr/$TINYASR_COMMIT/models/$name"
        else -> throw IOException("Unknown model source")
    }

    private fun sherpaVadUrl(site: String): String = when (site) {
        "hf_mirror" -> "https://hf-mirror.com/LlamaPal/silero-vad/resolve/main/silero_vad.onnx"
        "huggingface" -> "https://huggingface.co/LlamaPal/silero-vad/resolve/main/silero_vad.onnx"
        "github" -> "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx"
        else -> throw IOException("Unknown model source")
    }

    private fun clearParts() {
        for (name in listOf(spec.gzName, TINYASR_VAD_GZ_NAME, tinyAsrSherpaVad.name)) {
            Files.deleteIfExists(dir.resolve("$name.part").toPath())
        }
        Files.deleteIfExists(dir.resolve(spec.modelName + ".part").toPath())
        Files.deleteIfExists(dir.resolve(tinyAsrVad.name + ".part").toPath())
    }

    private fun fetchAndUnzip(
        archiveName: String,
        target: ModelFile,
        url: String,
        base: Long,
        total: Long,
        expectedArchiveBytes: Long,
    ) {
        checkActive()
        val installed = dir.resolve(target.name)
        if (target.matches(installed)) {
            progress(TinyAsrModelState.Downloading(base + expectedArchiveBytes, total, target.name))
            return
        }
        val archivePart = dir.resolve("$archiveName.part")
        try {
            downloadToPart(
                part = archivePart,
                url = url,
                maxBytes = expectedArchiveBytes + TINYASR_MAX_ARCHIVE_EXTRA_BYTES,
                label = archiveName,
                base = base,
                total = total,
                progressLabel = target.name,
            )
            checkActive()
            val outPart = dir.resolve("${target.name}.part")
            Files.deleteIfExists(outPart.toPath())
            try {
                GZIPInputStream(archivePart.inputStream().buffered()).use { input ->
                    unzipToFile(input, outPart, target)
                }
                checkActive()
                if (!target.matches(outPart)) throw IOException("${target.name}: SHA-256 mismatch after unzip")
                Files.move(outPart.toPath(), installed.toPath(), ATOMIC_MOVE)
                Files.deleteIfExists(archivePart.toPath())
            } catch (e: Exception) {
                Files.deleteIfExists(outPart.toPath())
                Files.deleteIfExists(archivePart.toPath())
                throw if (e is IOException) e else IOException("Failed to unzip $archiveName", e)
            }
        } catch (e: CancellationException) {
            throw e
        }
    }

    private fun unzipToFile(input: InputStream, outPart: File, target: ModelFile) {
        FileOutputStream(outPart).use { out ->
            val buffer = ByteArray(65536)
            var count = 0L
            while (true) {
                checkActive()
                val n = input.read(buffer)
                if (n < 0) break
                count += n
                if (count > target.bytes) throw IOException("Oversized ${target.name}")
                out.write(buffer, 0, n)
            }
            out.fd.sync()
        }
        checkActive()
        if (outPart.length() != target.bytes) throw IOException("${target.name}: wrong size after unzip")
    }

    private fun fetch(file: ModelFile, url: String, base: Long, total: Long) {
        checkActive()
        val target = dir.resolve(file.name)
        if (file.matches(target)) {
            progress(TinyAsrModelState.Downloading(base + file.bytes, total, file.name))
            return
        }
        val part = dir.resolve("${file.name}.part")
        if (part.length() >= file.bytes) Files.delete(part.toPath())
        val offset = part.length()
        fun report(bytes: Long) = progress(TinyAsrModelState.Downloading(base + bytes, total, file.name))
        report(offset)
        val request = Request.Builder().url(url).header("Accept-Encoding", "identity").apply {
            if (offset > 0) header("Range", "bytes=$offset-")
        }.build()
        val current = client.newCall(request)
        call = current
        try {
            checkActive()
            current.execute().use { response ->
                val start = when (response.code) {
                    200 -> 0L
                    206 -> {
                        val range = response.header("Content-Range")
                        if (range == null || !range.startsWith("bytes $offset-")) {
                            throw IOException("Invalid Content-Range for ${file.name}")
                        }
                        offset
                    }
                    else -> throw IOException("${file.name}: HTTP ${response.code}")
                }
                writePart(part, response.body.byteStream(), start, file.bytes, ::report)
            }
        } finally {
            call = null
        }
        checkActive()
        file.publish(dir)
    }

    private fun downloadToPart(
        part: File,
        url: String,
        maxBytes: Long,
        label: String,
        base: Long,
        total: Long,
        progressLabel: String,
    ) {
        val offset = if (part.length() <= maxBytes) part.length() else 0L.also { Files.deleteIfExists(part.toPath()) }
        fun report(bytes: Long) = progress(TinyAsrModelState.Downloading(base + bytes, total, progressLabel))
        report(offset)
        val request = Request.Builder().url(url).header("Accept-Encoding", "identity").apply {
            if (offset > 0) header("Range", "bytes=$offset-")
        }.build()
        val current = client.newCall(request)
        call = current
        try {
            checkActive()
            current.execute().use { response ->
                val start = when (response.code) {
                    200 -> 0L
                    206 -> {
                        val range = response.header("Content-Range")
                        if (range == null || !range.startsWith("bytes $offset-")) {
                            throw IOException("Invalid Content-Range for $label")
                        }
                        offset
                    }
                    else -> throw IOException("$label: HTTP ${response.code}")
                }
                writePart(part, response.body.byteStream(), start, maxBytes, ::report)
            }
        } finally {
            call = null
        }
        checkActive()
    }

    private fun writePart(
        part: File,
        input: InputStream,
        start: Long,
        maxBytes: Long,
        report: (Long) -> Unit,
    ) {
        FileOutputStream(part, start > 0).use { out ->
            val buffer = ByteArray(65536)
            var count = start
            var last = start
            while (true) {
                checkActive()
                val n = input.read(buffer)
                if (n < 0) break
                count += n
                if (count > maxBytes) throw IOException("Oversized download")
                out.write(buffer, 0, n)
                if (count - last >= 262144) {
                    report(count)
                    last = count
                }
            }
            out.fd.sync()
            report(count)
        }
        checkActive()
    }
}

sealed interface TinyAsrModelState {
    data object NotDownloaded : TinyAsrModelState
    data class Downloading(val downloadedBytes: Long, val totalBytes: Long, val currentFile: String) : TinyAsrModelState
    data class Ready(val totalBytesOnDisk: Long, val prewarmed: Boolean) : TinyAsrModelState
    data class Error(val message: String) : TinyAsrModelState
}

object TinyAsrModelManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client by lazy {
        OkHttpClient.Builder().readTimeout(30, TimeUnit.SECONDS).followSslRedirects(false).build()
    }
    private val mutableStates = MutableStateFlow<Map<String, TinyAsrModelState>>(emptyMap())
    val states = mutableStates.asStateFlow()
    private val access = Mutex()
    private val runtime = TinyAsrRuntime()
    @Volatile private var download: TinyAsrDownload? = null
    @Volatile internal var deleting = false
        private set

    internal fun rootDirectory(context: Context) =
        File(context.noBackupFilesDir, "asr/tinyasr-v10")

    internal fun directory(context: Context, language: String) =
        File(rootDirectory(context), tinyAsrSpec(language).code)

    private fun setState(language: String, state: TinyAsrModelState) {
        mutableStates.value = mutableStates.value + (language to state)
    }

    internal fun installed(dir: File, spec: TinyAsrLanguageSpec) =
        tinyAsrFiles(spec).all { dir.resolve(it.name).length() == it.bytes }

    fun isDownloaded(context: Context, language: String): Boolean {
        val spec = tinyAsrLanguageSpecs[language] ?: return false
        return !deleting && installed(directory(context, language), spec)
    }

    fun downloadBytes(language: String): Long =
        tinyAsrDownloadBytes(tinyAsrLanguageSpecs[language] ?: tinyAsrLanguageSpecs.getValue("zh"))

    fun diskBytes(language: String): Long =
        tinyAsrDiskBytes(tinyAsrLanguageSpecs[language] ?: tinyAsrLanguageSpecs.getValue("zh"))

    fun refresh(context: Context, language: String) {
        val spec = tinyAsrLanguageSpecs[language] ?: return
        val dir = directory(context, language)
        scope.launch {
            access.withLock {
                val current = mutableStates.value[language]
                if ((current == null || current is TinyAsrModelState.NotDownloaded) && installed(dir, spec)) {
                    setState(language, TinyAsrModelState.Ready(tinyAsrDiskBytes(spec), false))
                }
            }
        }
    }

    @Synchronized
    fun downloadModel(context: Context, language: String, source: String) {
        val spec = tinyAsrLanguageSpecs[language] ?: return
        if (download != null || deleting) return
        val dir = directory(context, language)
        if (installed(dir, spec)) {
            setState(language, TinyAsrModelState.Ready(tinyAsrDiskBytes(spec), false))
            return
        }
        val task = TinyAsrDownload(dir, spec, client) { setState(language, it) }
        download = task
        setState(language, TinyAsrModelState.Downloading(0, tinyAsrDownloadBytes(spec), spec.gzName))
        scope.launch {
            access.withLock {
                runtime.release()
                val result = try {
                    task.install(source)
                    TinyAsrModelState.Ready(tinyAsrDiskBytes(spec), false)
                } catch (_: CancellationException) {
                    if (installed(dir, spec)) TinyAsrModelState.Ready(tinyAsrDiskBytes(spec), false)
                    else TinyAsrModelState.NotDownloaded
                } catch (e: Exception) {
                    TinyAsrModelState.Error(e.message ?: e.toString())
                }
                synchronized(this@TinyAsrModelManager) {
                    download = null
                    setState(language, result)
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
        val root = rootDirectory(context)
        scope.launch {
            access.withLock {
                try {
                    runtime.release()
                    removeTinyAsrFiles(root)
                    mutableStates.value = emptyMap()
                } catch (e: Exception) {
                    val message = e.message ?: e.toString()
                    mutableStates.value = mutableStates.value.mapValues { TinyAsrModelState.Error(message) }
                } finally {
                    deleting = false
                }
            }
        }
    }

    suspend fun prewarm(context: Context, provider: TinyAsr, verify: Boolean = false) {
        withContext(Dispatchers.IO) {
            if (!isDownloaded(context, provider.language)) return@withContext
            withEngine(directory(context, provider.language), provider, verify) { }
        }
    }

    internal suspend fun withEngine(
        dir: File,
        provider: TinyAsr,
        verify: Boolean = false,
        block: suspend (SenseEngine) -> Unit,
    ) {
        val spec = tinyAsrSpec(provider.language)
        check(!deleting && installed(dir, spec)) { TINY_MISSING_MODEL }
        access.withLock {
            check(!deleting && download == null && installed(dir, spec)) { TINY_MISSING_MODEL }
            val engine = try {
                runtime.open(dir, provider, verify)
            } catch (e: Exception) {
                runtime.release()
                setState(spec.code, TinyAsrModelState.Error(e.message ?: e.toString()))
                throw e
            } catch (e: LinkageError) {
                setState(spec.code, TinyAsrModelState.Error(e.message ?: e.toString()))
                throw IllegalStateException("TinyASR JNI: ${e.message}", e)
            }
            try {
                setState(spec.code, TinyAsrModelState.Ready(tinyAsrDiskBytes(spec), true))
                block(engine)
            } finally {
                engine.close()
            }
        }
    }
}

internal const val TINY_MISSING_MODEL = "TinyASR 本地模型尚未下载，请先在「设置 → 语音」中下载模型"
