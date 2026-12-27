package me.rerere.rikkahub.phoneuse

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.RectF
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 本机中文 OCR（ML Kit，仅离线识别，不上传图片、不记录文字日志）。
 * 由 phone_use 截图和 AI 陪看共享；初始化失败或超时时返回 unavailable，让调用方降级。
 */
data class OnDeviceOcrResult(
    val text: String = "",
    val truncated: Boolean = false,
    val empty: Boolean = false,
    val status: String = STATUS_UNAVAILABLE,
) {
    companion object {
        const val STATUS_OK = "ok"
        const val STATUS_EMPTY = "empty"
        const val STATUS_UNAVAILABLE = "unavailable"
    }
}

internal data class OcrFormatResult(
    val text: String,
    val truncated: Boolean,
    val empty: Boolean,
)

object OnDeviceOcr {
    private const val DEFAULT_MAX_SIDE = 1400
    // 一次性懒加载，整个进程复用；ML Kit TextRecognizer 线程安全，由内部队列串行处理
    private val recognizer: TextRecognizer? by lazy {
        runCatching { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }.getOrNull()
    }

    /** 对一张 JPEG 解码后识别；解码在 IO 完成，失败返回 unavailable。 */
    suspend fun recognizeJpeg(
        bytes: ByteArray,
        maxChars: Int = 1000,
        maxSide: Int = DEFAULT_MAX_SIDE,
        timeoutMs: Long = 1200L,
    ): OnDeviceOcrResult {
        val bitmap = withContext(Dispatchers.Default) {
            runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
        } ?: return OnDeviceOcrResult(status = OnDeviceOcrResult.STATUS_UNAVAILABLE)
        return try {
            recognize(
                bitmap = bitmap,
                maxChars = maxChars,
                maxSide = maxSide,
                timeoutMs = timeoutMs,
            )
        } finally {
            if (!bitmap.isRecycled) runCatching { bitmap.recycle() }
        }
    }

    /**
     * OCR 指定区域。[crop] 用 0..1 的相对坐标（如陪看只识别画面下部）；不传则识别整张图。
     * 只回收自己创建的裁剪/缩放副本，不回收调用方的 [bitmap]。
     */
    suspend fun recognize(
        bitmap: Bitmap,
        crop: RectF? = null,
        maxChars: Int = 1000,
        maxSide: Int = DEFAULT_MAX_SIDE,
        timeoutMs: Long = 1200L,
    ): OnDeviceOcrResult {
        val client = recognizer ?: return OnDeviceOcrResult(status = OnDeviceOcrResult.STATUS_UNAVAILABLE)
        val prepared = runCatching { prepareBitmap(bitmap, crop, maxSide) }.getOrNull()
            ?: return OnDeviceOcrResult(status = OnDeviceOcrResult.STATUS_UNAVAILABLE)
        val input = runCatching { InputImage.fromBitmap(prepared.bitmap, 0) }.getOrNull()
        if (input == null) {
            if (prepared.owned && !prepared.bitmap.isRecycled) prepared.bitmap.recycle()
            return OnDeviceOcrResult(status = OnDeviceOcrResult.STATUS_UNAVAILABLE)
        }
        val task = runCatching { client.process(input) }.getOrNull()
        if (task == null) {
            if (prepared.owned && !prepared.bitmap.isRecycled) prepared.bitmap.recycle()
            return OnDeviceOcrResult(status = OnDeviceOcrResult.STATUS_UNAVAILABLE)
        }
        val result = try {
            withTimeoutOrNull(timeoutMs) {
                withContext(Dispatchers.Main) { task.awaitTask() }
            }
        } catch (_: Throwable) {
            null
        }
        if (prepared.owned) {
            if (task.isComplete) {
                if (!prepared.bitmap.isRecycled) runCatching { prepared.bitmap.recycle() }
            } else {
                // 超时后任务可能还在读这张副本，等任务结束再回收
                runCatching {
                    task.addOnCompleteListener {
                        if (!prepared.bitmap.isRecycled) runCatching { prepared.bitmap.recycle() }
                    }
                }
            }
        }
        if (result == null) return OnDeviceOcrResult(status = OnDeviceOcrResult.STATUS_UNAVAILABLE)
        val blocks = result.textBlocks.map { block -> block.lines.map { it.text } }
        val formatted = formatOcrBlocks(blocks, maxChars)
        return OnDeviceOcrResult(
            text = formatted.text,
            truncated = formatted.truncated,
            empty = formatted.empty,
            status = if (formatted.empty) OnDeviceOcrResult.STATUS_EMPTY else OnDeviceOcrResult.STATUS_OK,
        )
    }

    private data class PreparedBitmap(val bitmap: Bitmap, val owned: Boolean)

    private fun prepareBitmap(bitmap: Bitmap, crop: RectF?, maxSide: Int): PreparedBitmap? {
        if (bitmap.isRecycled) return null
        val left: Int
        val top: Int
        val width: Int
        val height: Int
        if (crop == null) {
            left = 0
            top = 0
            width = bitmap.width
            height = bitmap.height
        } else {
            left = (bitmap.width * crop.left.coerceIn(0f, 1f)).toInt().coerceIn(0, bitmap.width - 1)
            top = (bitmap.height * crop.top.coerceIn(0f, 1f)).toInt().coerceIn(0, bitmap.height - 1)
            val right = (bitmap.width * crop.right.coerceIn(0f, 1f)).toInt().coerceIn(left + 1, bitmap.width)
            val bottom = (bitmap.height * crop.bottom.coerceIn(0f, 1f)).toInt().coerceIn(top + 1, bitmap.height)
            width = (right - left).coerceAtLeast(1)
            height = (bottom - top).coerceAtLeast(1)
        }
        val hasCrop = crop != null
        val scale = minOf(1f, maxSide.toFloat() / maxOf(width, height))
        if (!hasCrop && scale >= 0.99f) return PreparedBitmap(bitmap, owned = false)

        val cropped = if (hasCrop) {
            Bitmap.createBitmap(bitmap, left, top, width, height)
        } else {
            bitmap
        }
        if (scale >= 0.99f) return PreparedBitmap(cropped, owned = hasCrop)
        val scaled = Bitmap.createScaledBitmap(
            cropped,
            (width * scale).toInt().coerceAtLeast(1),
            (height * scale).toInt().coerceAtLeast(1),
            true,
        )
        if (cropped !== bitmap && cropped !== scaled) runCatching { cropped.recycle() }
        return PreparedBitmap(scaled, owned = true)
    }
}

/** 把 ML Kit 的块/行整理成可读文本（保留阅读顺序），超过 [maxChars] 截断并标记 truncated。 */
internal fun formatOcrBlocks(blocks: List<List<String>>, maxChars: Int): OcrFormatResult {
    val limit = maxChars.coerceAtLeast(0)
    val lines = blocks.flatten()
        .map { it.replace(Regex("[ \\t\\u3000]+"), " ").trim() }
        .filter { it.isNotEmpty() }
    if (lines.isEmpty()) {
        return OcrFormatResult(text = "", truncated = false, empty = true)
    }
    val joined = lines.joinToString("\n")
    if (joined.length <= limit) {
        return OcrFormatResult(text = joined, truncated = false, empty = false)
    }
    return OcrFormatResult(
        text = joined.take(limit).trimEnd(),
        truncated = true,
        empty = false,
    )
}

private suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { cont ->
    addOnSuccessListener { result -> if (cont.isActive) cont.resume(result) }
    addOnFailureListener { error -> if (cont.isActive) cont.resumeWithException(error) }
    addOnCanceledListener { if (cont.isActive) cont.cancel() }
}