package me.rerere.rikkahub.assistant

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.phoneuse.PhoneController
import me.rerere.rikkahub.phoneuse.PhoneUseManager
import java.io.ByteArrayOutputStream

sealed interface LongScreenshotResult {
    data class Attached(
        val imageUri: String,
        val frameCount: Int,
        val width: Int,
        val height: Int,
        val fallbackSinglePage: Boolean,
        val notice: String?,
    ) : LongScreenshotResult

    data class ProtectedScreen(val message: String) : LongScreenshotResult
    data class Failed(val message: String) : LongScreenshotResult
    data object Cancelled : LongScreenshotResult
}

internal class LongScreenshotJpeg(val bytes: ByteArray, val width: Int, val height: Int)

class LongScreenshotCapturer internal constructor(
    private val phoneUseManager: PhoneUseManager,
    private val store: ScreenStore,
    private val strings: (Int) -> String,
    private val systemSource: (suspend () -> ByteArray?)?,
    private val decode: (ByteArray) -> LongScreenshotStitcher.Frame,
    private val encode: (LongScreenshotStitcher) -> LongScreenshotJpeg,
    private val worker: CoroutineDispatcher,
    private val maxFrames: Int = 7,
) {
    /** Supply the current wake's system assist bitmap for devices without Phone Use. It stays host-owned. */
    constructor(
        context: Context,
        phoneUseManager: PhoneUseManager,
        filesManager: FilesManager,
        maxFrames: Int = 7,
        systemScreenshot: (() -> Bitmap?)? = null,
    ) : this(
        phoneUseManager = phoneUseManager,
        store = ScreenStore(
            save = { jpeg ->
                withContext(Dispatchers.IO) {
                    filesManager.createChatFilesByByteArrays(
                        listOf(jpeg), "assistant_long_screen.jpg", "image/jpeg"
                    ).single().toString()
                }
            },
            delete = { filesManager.deleteChatFiles(listOf(it.toUri())) },
        ),
        strings = context::getString,
        systemSource = systemScreenshot?.let { source ->
            suspend { withContext(Dispatchers.Default) { source()?.assistantJpeg() } }
        },
        decode = ::decodeScreen,
        encode = ::encodeScreen,
        worker = Dispatchers.Default,
        maxFrames = maxFrames,
    )

    /** A stop flag finalizes completed frames. Cancelling the session Job discards them instead. */
    suspend fun capture(
        hideOverlay: HideAssistantOverlay,
        onProgress: (Int) -> Unit = {},
        shouldStop: () -> Boolean = { false },
    ): LongScreenshotResult {
        val stitcher = LongScreenshotStitcher(maxFrames)
        var controller = phoneUseManager.controller.value
        var stopped = false
        suspend fun stopRequested(): Boolean {
            currentCoroutineContext().ensureActive()
            stopped = stopped || shouldStop()
            return stopped
        }
        suspend fun captureAndScroll(): Boolean {
            if (stopRequested()) return false
            val active = controller
            if (active != null && phoneUseManager.controller.value !== active) return false
            val bytes = try {
                active?.screenshot(maxSide = 2560) ?: systemSource?.invoke()
            } catch (e: Exception) {
                if (e is CancellationException || !e.accessDenied()) throw e
                controller = null
                if (stitcher.frameCount > 0) return false
                systemSource?.invoke()
            }
            if (bytes == null || bytes.isEmpty()) return false
            val previousCount = stitcher.frameCount
            withContext(worker) { stitcher.append(decode(bytes)) }
            if (stitcher.frameCount == previousCount) return false
            onProgress(stitcher.frameCount)
            val scroller = controller ?: return false
            if (!stitcher.canAppend || stopRequested() || phoneUseManager.controller.value !== scroller) return false
            return scroller.scrollUp(::stopRequested)
        }
        fun failed(id: Int) = LongScreenshotResult.Failed(strings(id))
        fun protected() = LongScreenshotResult.ProtectedScreen(strings(R.string.assistant_long_screenshot_protected))
        try {
            if (stopRequested()) return LongScreenshotResult.Cancelled
            if (controller == null && systemSource == null) return failed(R.string.assistant_long_screenshot_unavailable)
            try {
                while (!stopRequested()) {
                    var scrolled = false
                    // Both leases hide the wake card. Release them during scroll settling so the
                    // user can see the accepted frame count and stop before the next sample.
                    phoneUseManager.acquireActingLease().use {
                        hideOverlay {
                            delay(40)
                            scrolled = captureAndScroll()
                            null
                        }
                    }
                    if (!scrolled) break
                    for (tick in 1..10) {
                        if (stopRequested()) break
                        delay(40)
                    }
                }
            } catch (e: CancellationException) {
                // Only an explicit stop may save partial frames; a cancelled session must not.
                if (!stopRequested()) throw e
            }
            if (stitcher.frameCount == 0) {
                if (stopped) return LongScreenshotResult.Cancelled
                if (controller == null && systemSource == null) return failed(R.string.assistant_long_screenshot_unavailable)
                return protected()
            }
            val single = stitcher.frameCount == 1
            val notice = when {
                !single -> null
                controller == null -> strings(R.string.assistant_long_screenshot_no_accessibility)
                stopped -> strings(R.string.assistant_long_screenshot_stopped)
                else -> strings(R.string.assistant_long_screenshot_no_scroll)
            }
            val jpeg = withContext(worker) { encode(stitcher) }
            val uri = store.persist(jpeg.bytes) { true } ?: return LongScreenshotResult.Cancelled
            return LongScreenshotResult.Attached(uri, stitcher.frameCount, jpeg.width, jpeg.height, single, notice)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return when {
                e.message == "Screenshot failed (code ${AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW})." ->
                    protected()
                e.accessDenied() -> failed(R.string.assistant_long_screenshot_unavailable)
                else -> failed(R.string.assistant_long_screenshot_failed)
            }
        }
    }
}

private fun Exception.accessDenied() = this is SecurityException ||
    message == "Screenshot failed (code ${AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS})."

private suspend fun PhoneController.scrollUp(stopRequested: suspend () -> Boolean): Boolean {
    // Gesture coordinates use actual screen pixels, not the scaled JPEG dimensions.
    val screen = captureScreen()
    val x = screen.width * 0.5f
    return !stopRequested() && gesture(x, screen.height * 0.74f, x, screen.height * 0.28f, 320L)
}

private fun decodeScreen(bytes: ByteArray): LongScreenshotStitcher.Frame {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    val (width, height) = LongScreenshotStitcher.workingSize(options.outWidth, options.outHeight)
    options.inJustDecodeBounds = false
    options.inSampleSize = 1
    while (options.outWidth / options.inSampleSize >= width * 2 &&
        options.outHeight / options.inSampleSize >= height * 2
    ) options.inSampleSize *= 2
    val source = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
    try {
        val scaled = Bitmap.createScaledBitmap(source, width, height, true)
        try {
            val pixels = IntArray(width * height)
            scaled.getPixels(pixels, 0, width, 0, 0, width, height)
            return LongScreenshotStitcher.Frame(width, height, pixels)
        } finally {
            if (scaled !== source) scaled.recycle()
        }
    } finally {
        source.recycle()
    }
}

private const val JPEG_LIMIT = 3_670_016 // 3.5 MiB

private fun encodeScreen(stitcher: LongScreenshotStitcher): LongScreenshotJpeg {
    var bitmap = Bitmap.createBitmap(stitcher.width, stitcher.height, Bitmap.Config.ARGB_8888)
    try {
        for (y in 0 until stitcher.height) {
            bitmap.setPixels(stitcher.row(y), 0, stitcher.width, 0, y, stitcher.width, 1)
        }
        val out = ByteArrayOutputStream()
        var quality = 84
        while (true) {
            out.reset()
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out))
            if (out.size() <= JPEG_LIMIT) return LongScreenshotJpeg(out.toByteArray(), bitmap.width, bitmap.height)
            if (quality == 84) {
                quality = 72
            } else {
                // Very noisy photos can still exceed the limit at 72. Preserve aspect ratio.
                val previous = bitmap
                bitmap = Bitmap.createScaledBitmap(previous, previous.width * 4 / 5, previous.height * 4 / 5, true)
                previous.recycle()
            }
        }
    } finally {
        bitmap.recycle()
    }
}
