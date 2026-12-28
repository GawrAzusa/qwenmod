package me.rerere.rikkahub.ui.components.richtext.preview

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * True while a gesture that started inside an inline preview is still down. The chat list reads
 * this and disables its own scroll gesture; gestures that start on the list keep the list.
 */
internal val LocalInlinePreviewTouchLock = compositionLocalOf<(Boolean) -> Unit> { { _ -> } }

/**
 * Lets a host drop native focus from the currently mounted preview WebView before it is hidden
 * or removed. A focused AndroidView child removed during a Compose frame can re-enter layout and
 * trigger "LayoutNode should be attached to an owner".
 */
internal class InlinePreviewFocusController {
    private var clearAction: (() -> Unit)? = null

    fun attach(action: () -> Unit) {
        clearAction = action
    }

    fun detach(action: () -> Unit) {
        if (clearAction === action) clearAction = null
    }

    fun clear() {
        clearAction?.invoke()
    }
}

internal val LocalInlinePreviewFocusController = compositionLocalOf<InlinePreviewFocusController?> { null }

/** Image export composes Markdown without Android views; previews must stay as source there. */
internal val LocalInlinePreviewAuto = compositionLocalOf { false }

@Stable
internal class InlinePreviewHeightState(initialHeight: Dp = InlinePreviewDefaultHeight) {
    var height by mutableStateOf(initialHeight)
        private set
    var measured by mutableStateOf(false)
        private set

    fun submit(measuredHeight: Dp) {
        if (!measuredHeight.value.isFinite() || measuredHeight.value <= 0f) return
        val next = measuredHeight.coerceAtLeast(InlinePreviewMinHeight)
        if (!measured || abs(next.value - height.value) >= 0.5f) {
            height = next
        }
        measured = true
    }

    fun reset(initialHeight: Dp) {
        height = initialHeight
        measured = false
    }
}

/**
 * Remembered for the lifetime of one code block. The document's height cannot be derived from
 * Compose constraints (it depends on HTML, CSS, user interaction and scripts), so the WebView
 * reports it and this state is the single place that turns that report into a layout height.
 */
@Composable
internal fun rememberInlinePreviewHeight(
    previewLanguage: String?,
    initialHeight: Dp,
    cacheKey: String?,
): InlinePreviewHeightState {
    // Deliberately not keyed on code: streaming changes the code on every token and the height
    // state must survive it. A cached complete height is used when the block is first composed.
    return remember(previewLanguage) {
        val cached = cacheKey?.let(InlinePreviewHeightCache::get)
        InlinePreviewHeightState(cached ?: initialHeight)
    }
}

/**
 * Latest measured height of a complete code block. LazyColumn recreates previews when they come
 * back after scrolling; reserving the height they had before avoids one more grow-from-96dp jump.
 * Only a process-local cache: it never changes the document or the saved message.
 */
internal object InlinePreviewHeightCache {
    private const val MAX_ENTRIES = 64
    private val entries = object : LinkedHashMap<String, Float>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Float>?): Boolean =
            size > MAX_ENTRIES
    }

    @Synchronized
    fun get(key: String): Dp? = entries[key]?.dp

    @Synchronized
    fun put(key: String, height: Dp) {
        if (height.value.isFinite() && height.value > 0f) entries[key] = height.value
    }

    @Synchronized
    fun clear() = entries.clear()

    internal fun size(): Int = entries.size
}

internal fun previewHeightCacheKey(language: String, widthDp: Dp, code: String): String {
    val width = widthDp.value.roundToInt()
    // hashCode is enough here: a collision can only reuse a visual height, never change content.
    return "$language|$width|${code.length}|${code.hashCode()}"
}
