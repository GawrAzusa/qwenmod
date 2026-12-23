package me.rerere.asr.providers

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import java.util.concurrent.CancellationException

private const val MODEL = "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09"
private const val RELEASE = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models"

internal data class ModelFile(val name: String, val bytes: Long, val sha256: String) {
    fun matches(file: File): Boolean {
        if (!file.isFile || file.length() != bytes) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) } == sha256
    }

    fun publish(dir: File) {
        val part = dir.resolve("$name.part")
        if (!matches(part)) {
            if (part.length() >= bytes) Files.delete(part.toPath())
            throw IOException("$name: size or SHA-256 mismatch")
        }
        Files.move(part.toPath(), dir.resolve(name).toPath(), ATOMIC_MOVE)
    }
}

internal val senseModel = ModelFile(
    "model.int8.onnx", 237115547, "12ca1a2ae7ecf3e0019ef2822307ee0b5cadc9196569e379b4c4026f8205276d"
)
internal val senseTokens = ModelFile(
    "tokens.txt", 315894, "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc"
)
internal val senseVad = ModelFile(
    "silero_vad.onnx", 643854, "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6"
)
private val archive = ModelFile(
    "$MODEL.tar.bz2", 165783878, "7305f7905bfcf77fa0b39388a313f3da35c68d971661a65475b56fb2162c8e63"
)
internal val senseFiles = listOf(senseModel, senseTokens, senseVad)
internal val senseBytes = senseFiles.sumOf { it.bytes }

internal fun removeSenseFiles(dir: File) {
    if (dir.exists() && !dir.deleteRecursively()) throw IOException("Could not delete local model")
}

internal class SenseVoiceDownload(
    private val dir: File,
    private val client: OkHttpClient,
    private val progress: (SenseVoiceModelState.Downloading) -> Unit,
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
        for (site in sources) {
            checkActive()
            try {
                if (site == "github") {
                    github()
                } else {
                    val host = when (site) {
                        "hf_mirror" -> "https://hf-mirror.com"
                        "huggingface" -> "https://huggingface.co"
                        else -> throw IOException("Unknown model source")
                    }
                    var base = 0L
                    for (file in senseFiles) {
                        val repo = if (file == senseVad) "LlamaPal/silero-vad" else "csukuangfj/$MODEL"
                        fetch(file, "$host/$repo/resolve/main/${file.name}", base, senseBytes)
                        base += file.bytes
                    }
                }
                // A retry may have switched from a partially downloaded archive to raw files.
                for (file in senseFiles + archive) Files.deleteIfExists(dir.resolve("${file.name}.part").toPath())
                Files.deleteIfExists(dir.resolve(archive.name).toPath())
                return
            } catch (e: IOException) {
                checkActive()
                if (site == sources.last()) throw e
            }
        }
    }

    private fun github() {
        val packed = dir.resolve(archive.name)
        val needed = listOf(senseModel, senseTokens).filterNot { it.matches(dir.resolve(it.name)) }
        val total = senseVad.bytes + if (needed.isEmpty()) 0L else archive.bytes
        fetch(senseVad, "$RELEASE/${senseVad.name}", 0, total)
        if (needed.isEmpty()) return
        fetch(archive, "$RELEASE/${archive.name}", senseVad.bytes, total)
        // Never use paths from a tar entry as filesystem paths.
        TarArchiveInputStream(BZip2CompressorInputStream(packed.inputStream().buffered())).use { tar ->
            val remaining = needed.toMutableSet()
            while (remaining.isNotEmpty()) {
                checkActive()
                val entry = tar.nextEntry ?: throw IOException("Incomplete model archive")
                val file = remaining.firstOrNull { entry.name == "$MODEL/${it.name}" } ?: continue
                if (!entry.isFile || entry.size != file.bytes) throw IOException("Invalid ${file.name}")
                writePart(file, tar, 0) {}
                file.publish(dir)
                remaining.remove(file)
            }
        }
    }

    internal fun fetch(file: ModelFile, url: String, base: Long, total: Long) {
        checkActive()
        val target = dir.resolve(file.name)
        if (file.matches(target)) return
        Files.deleteIfExists(target.toPath())
        val part = dir.resolve("${file.name}.part")
        if (file.matches(part)) return file.publish(dir)
        if (part.length() >= file.bytes) Files.delete(part.toPath())
        val offset = part.length()
        fun report(bytes: Long) = progress(SenseVoiceModelState.Downloading(base + bytes, total, file.name))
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
                    200 -> 0L // Server ignored Range: replace, never append.
                    206 -> {
                        val range = response.header("Content-Range")
                        if (range != "bytes $offset-${file.bytes - 1}/${file.bytes}") {
                            throw IOException("Invalid Content-Range for ${file.name}")
                        }
                        offset
                    }
                    else -> throw IOException("${file.name}: HTTP ${response.code}")
                }
                writePart(file, response.body.byteStream(), start, ::report)
            }
        } finally {
            call = null
        }
        checkActive()
        file.publish(dir)
    }

    private fun writePart(file: ModelFile, input: InputStream, start: Long, report: (Long) -> Unit) {
        FileOutputStream(dir.resolve("${file.name}.part"), start > 0).use { out ->
            val buffer = ByteArray(65536)
            var count = start
            var last = start
            while (true) {
                checkActive()
                val n = input.read(buffer)
                if (n < 0) break
                count += n
                if (count > file.bytes) throw IOException("Oversized ${file.name}")
                out.write(buffer, 0, n)
                if (count - last >= 262144 || count == file.bytes) {
                    report(count)
                    last = count
                }
            }
            out.fd.sync()
        }
        checkActive()
    }
}
