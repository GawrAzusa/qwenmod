package me.rerere.rikkahub.assistant

import android.accessibilityservice.AccessibilityService
import android.app.assist.AssistStructure
import android.content.Context
import android.graphics.Bitmap
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.phoneuse.PhoneScreen
import me.rerere.rikkahub.phoneuse.PhoneUseManager
import org.koin.java.KoinJavaComponent.getKoin
import java.io.ByteArrayOutputStream

/** The host hides the card, runs capture and restores the card in finally. */
typealias HideAssistantOverlay = suspend (suspend () -> ByteArray?) -> ByteArray?

enum class ScreenCaptureStatus {
    IDLE, CAPTURING, ATTACHED, NO_PERMISSION, PROTECTED_SCREEN, CAPTURE_FAILED;

    val failed: Boolean get() = this == NO_PERMISSION || this == PROTECTED_SCREEN || this == CAPTURE_FAILED
}

/** No active capture returns null. A stalled share instead requires a decision for this turn. */
sealed interface ScreenTurnResult {
    data object Stalled : ScreenTurnResult
}

/** Null means normal attachment handling. TextOnly is explicit consent for text and nothing else. */
sealed interface AssistantTurnContext {
    data object TextOnly : AssistantTurnContext
}

class AssistantScreenPayload(
    val part: UIMessagePart,
    internal val commit: () -> Unit = {},
    internal val rollback: () -> Unit = {},
) : ScreenTurnResult, AssistantTurnContext {
    init {
        require(part is UIMessagePart.Image || part is UIMessagePart.Text)
    }
}

data class AttachedScreenSnapshot(val payload: AssistantScreenPayload) {
    val thumbnailUri: String? get() = (payload.part as? UIMessagePart.Image)?.url
    val isTextFallback: Boolean get() = payload.part is UIMessagePart.Text
}

internal class ScreenStore(val save: suspend (ByteArray) -> String, val delete: (String) -> Unit) {
    constructor(files: FilesManager) : this(
        save = { jpeg ->
            withContext(Dispatchers.IO) {
                files.createChatFilesByByteArrays(
                    listOf(jpeg),
                    "assistant_screen.jpg",
                    "image/jpeg"
                ).single().toString()
            }
        },
        delete = { files.deleteChatFiles(listOf(it.toUri())) },
    )

    // Keep ownership of a newly written file even when the caller is cancelled during I/O.
    suspend fun persist(jpeg: ByteArray, current: () -> Boolean): String? {
        val uri = withContext(NonCancellable) { save(jpeg) }
        try {
            currentCoroutineContext().ensureActive()
            if (current()) return uri
        } catch (cancelled: CancellationException) {
            delete(uri)
            throw cancelled
        }
        delete(uri)
        return null
    }
}

internal class AccessibleScreen(
    val pixels: suspend () -> ByteArray,
    val text: suspend () -> String,
    val page: suspend () -> PageTree? = { null },
)

internal data class CapturedPage(val jpeg: ByteArray?, val context: QuickPageContext?)

/** One instance per assistant wake. Call clear on dismissal to drop any unsubmitted image. */
class AssistantScreenContextManager internal constructor(
    private val store: ScreenStore,
    private val acquireActingLease: () -> AutoCloseable = { AutoCloseable {} },
    private val saveHtml: suspend (String) -> String = { error("No HTML store") },
    private val accessible: () -> AccessibleScreen?,
) {
    constructor(context: Context, phoneUseManager: PhoneUseManager, filesManager: FilesManager) : this(
        ScreenStore(filesManager),
        phoneUseManager::acquireActingLease,
        saveHtml = { html ->
            withContext(Dispatchers.IO) {
                filesManager.createChatFilesByByteArrays(
                    listOf(html.toByteArray()), PAGE_FILE, PAGE_MIME,
                ).single().toString()
            }
        },
        accessible = {
            phoneUseManager.controller.value?.let { controller ->
                AccessibleScreen(
                    pixels = { controller.screenshot(maxSide = 1600) },
                    page = {
                        (controller as? AccessibilityService)?.let { PageHtmlExtractor.accessibilityTree(it) }
                    },
                    text = {
                        val labels = controller.captureScreen().assistantText()
                        if (labels.isBlank()) labels else context.getString(R.string.assistant_wake_screen_content, labels)
                    },
                )
            }
        },
    )

    private companion object {
        const val PAGE_FILE = "current-page.html"
        const val PAGE_MIME = "text/html"
    }

    private val attachment = MutableStateFlow<AttachedScreenSnapshot?>(null)
    val attachedScreen = attachment.asStateFlow()
    private val captureStatus = MutableStateFlow(ScreenCaptureStatus.IDLE)
    val status = captureStatus.asStateFlow()
    private var systemSource: (suspend () -> ByteArray?)? = null
    private var revision = 0L

    fun setSystemAssistScreenshot(bitmap: Bitmap?) {
        systemSource = null
        if (bitmap != null) setSystemSource { withContext(Dispatchers.Default) { bitmap.assistantJpeg() } }
    }

    internal fun setSystemSource(source: suspend () -> ByteArray?) {
        systemSource = source
    }

    fun clear() {
        revision++
        systemSource = null
        val old = attachment.value
        attachment.value = null
        captureStatus.value = ScreenCaptureStatus.IDLE
        old?.thumbnailUri?.let(store.delete)
    }

    /** Keep the overlay hidden only for live reads, never for parsing, HTTP or file writes. */
    internal suspend fun capturePage(
        structure: AssistStructure?,
        hideOverlay: HideAssistantOverlay,
        includePixels: Boolean,
    ): CapturedPage {
        val screen = accessible()
        val source = systemSource
        if (includePixels) systemSource = null
        var live: PageTree? = null
        var protected = false
        val pixels = acquireActingLease().use {
            hideOverlay {
                if (screen == null) return@hideOverlay null
                delay(60)
                live = attempt { screen.page() }
                if (!includePixels) return@hideOverlay null
                attempt {
                    try {
                        screen.pixels()
                    } catch (e: Exception) {
                        protected = e.message == "Screenshot failed (code ${AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW})."
                        throw e
                    }
                }
            }
        }
        // A wake screenshot is the system-only path. Never substitute it for a failed fresh capture.
        val jpeg = if (includePixels && screen == null) attempt { source?.invoke() } else pixels
        val assist = if (!protected && structure != null) attempt { PageHtmlExtractor.assistTree(structure) } else null
        val page = PageHtmlExtractor.extractQuickPageContext(assist, live)
        return CapturedPage(jpeg?.takeIf { it.isNotEmpty() }, page)
    }

    internal suspend fun summaryPayload(jpeg: ByteArray): AssistantScreenPayload {
        val request = revision
        val uri = store.persist(jpeg) { request == revision } ?: throw CancellationException()
        return AssistantScreenPayload(UIMessagePart.Image(uri), rollback = { store.delete(uri) })
    }

    internal suspend fun htmlAttachment(page: QuickPageContext): UIMessagePart.Document? {
        val html = if (page.url == null) {
            withContext(Dispatchers.Default) { PageHtmlExtractor.combineHtml(page, null) }
        } else {
            PageHtmlExtractor.readHtml(page, getKoin().get())
        } ?: return null
        val uri = withContext(NonCancellable) { saveHtml(html) }
        try {
            currentCoroutineContext().ensureActive()
        } catch (e: CancellationException) {
            store.delete(uri)
            throw e
        }
        return UIMessagePart.Document(url = uri, fileName = PAGE_FILE, mime = PAGE_MIME)
    }

    suspend fun retake(hideOverlayDuringCapture: HideAssistantOverlay) =
        captureSingleScreen(hideOverlayDuringCapture, forceFresh = true)

    suspend fun captureSingleScreen(
        hideOverlayDuringCapture: HideAssistantOverlay,
        forceFresh: Boolean = false,
    ): ScreenCaptureStatus {
        val source = systemSource.takeUnless { forceFresh }
        systemSource = null
        val request = ++revision
        captureStatus.value = ScreenCaptureStatus.CAPTURING
        fun finish(result: ScreenCaptureStatus): ScreenCaptureStatus {
            if (request == revision) captureStatus.value = result
            return captureStatus.value
        }
        fun replace(payload: AssistantScreenPayload) {
            val previous = attachment.value?.thumbnailUri
            val next = AttachedScreenSnapshot(payload)
            attachment.value = next
            if (previous != null && previous != next.thumbnailUri) store.delete(previous)
        }
        suspend fun attach(jpeg: ByteArray?): Boolean {
            if (jpeg == null || jpeg.isEmpty() || request != revision) return false
            val uri = store.persist(jpeg) { request == revision } ?: return false
            replace(AssistantScreenPayload(UIMessagePart.Image(uri)))
            return true
        }
        try {
            if (source != null && attempt { attach(source()) } == true) return finish(ScreenCaptureStatus.ATTACHED)
            if (request != revision) return status.value
            val screen = accessible() ?: return finish(ScreenCaptureStatus.NO_PERMISSION)
            val bytes = try {
                acquireActingLease().use {
                    hideOverlayDuringCapture {
                        delay(60)
                        if (request == revision) screen.pixels() else null
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // PhoneUseAccessibilityService wraps the platform callback code in this message.
                when (e.message) {
                    "Screenshot failed (code ${AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW})." ->
                        return finish(ScreenCaptureStatus.PROTECTED_SCREEN)
                    "Screenshot failed (code ${AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS})." ->
                        return finish(ScreenCaptureStatus.NO_PERMISSION)
                }
                if (e is SecurityException) return finish(ScreenCaptureStatus.NO_PERMISSION)
                null
            }
            if (attempt { attach(bytes) } == true) return finish(ScreenCaptureStatus.ATTACHED)
            if (request != revision) return status.value
            val text = attempt {
                var labels: String? = null
                hideOverlayDuringCapture {
                    if (request == revision) labels = screen.text()
                    null
                }
                labels
            }?.trim().orEmpty()
            if (request != revision) return status.value
            if (text.isEmpty()) return finish(ScreenCaptureStatus.CAPTURE_FAILED)
            val part = UIMessagePart.Text(text)
            replace(AssistantScreenPayload(part))
            return finish(ScreenCaptureStatus.ATTACHED)
        } catch (e: CancellationException) {
            finish(if (attachment.value == null) ScreenCaptureStatus.IDLE else ScreenCaptureStatus.ATTACHED)
            throw e
        }
    }

    internal fun confirmExistingAttachment() {
        checkNotNull(attachment.value)
        captureStatus.value = ScreenCaptureStatus.ATTACHED
    }

    /** Preview remains owned here until enqueue returns a handle. */
    suspend fun providePayloadForTurn(
        share: AssistantScreenShareController?,
        hideOverlayDuringCapture: HideAssistantOverlay,
    ): ScreenTurnResult? {
        return singleScreenPayload() ?: share?.providePayloadForTurn { capture ->
            // FloatingX can be present even with no accessibility service connected.
            acquireActingLease().use { hideOverlayDuringCapture(capture) }
        }
    }

    /** FloatingX only accepts explicitly previewed single frames and never starts a share. */
    internal fun singleScreenPayload(): AssistantScreenPayload? {
        check(status.value == ScreenCaptureStatus.ATTACHED || status.value == ScreenCaptureStatus.IDLE)
        val single = attachment.value ?: return null
        return AssistantScreenPayload(single.payload.part, commit = { consumeAttachment(single) })
    }

    private fun consumeAttachment(single: AttachedScreenSnapshot) {
        if (attachment.value !== single) return
        attachment.value = null
        captureStatus.value = ScreenCaptureStatus.IDLE
    }
}

private suspend fun <T> attempt(block: suspend () -> T): T? = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null // Retry the next independent source, never a consent dialog.
}

internal fun PhoneScreen.assistantText(): String {
    // 条数有上限，弹层背后的文字排到后面，免得挤掉弹层自己的文字
    val labels = elements.sortedBy { it.covered }.asSequence().filterNot { it.password || it.inputType == "password" }
        .map { it.label.trim().take(240) }.filter { it.isNotEmpty() }.distinct().take(80).joinToString("\n")
    if (labels.isEmpty()) return ""
    return listOfNotNull(appLabel ?: packageName, labels).joinToString("\n").take(4000)
}

internal fun Bitmap.assistantJpeg(): ByteArray? {
    if (isRecycled) return null
    val source = if (config == Bitmap.Config.HARDWARE) copy(Bitmap.Config.ARGB_8888, false) ?: return null else this
    try {
        val ratio = 1600f / maxOf(width, height)
        val scaled = if (ratio >= 1f) {
            source
        } else {
            Bitmap.createScaledBitmap(
                source,
                (width * ratio).toInt().coerceAtLeast(1),
                (height * ratio).toInt().coerceAtLeast(1),
                true,
            )
        }
        try {
            val out = ByteArrayOutputStream()
            return if (scaled.compress(Bitmap.CompressFormat.JPEG, 82, out)) out.toByteArray() else null
        } finally {
            if (scaled !== source) scaled.recycle()
        }
    } finally {
        if (source !== this) source.recycle()
    }
}
