package me.rerere.rikkahub.ui.components.richtext.preview

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal const val INLINE_PREVIEW_BRIDGE_NAME = "AndroidPreviewBridge"
internal const val INLINE_PREVIEW_SCHEME_HOST = "rikkahub.local"

/** Languages whose fenced code blocks can become a live preview. */
internal val INLINE_PREVIEW_LANGUAGES = setOf("html", "htm", "xhtml", "svg", "mermaid")

/** Preview languages need a stable, small set of shells; aliases collapse to these. */
internal fun previewLanguageOf(language: String): String? = when (language.trim().lowercase()) {
    "html", "htm", "xhtml" -> "html"
    "svg" -> "svg"
    "mermaid" -> "mermaid"
    else -> null
}

/**
 * Conservative check used by the chat bubble to disable Compose's `animateContentSize`.
 *
 * An animated parent changes the WebView's measured height every frame while a preview is
 * measuring itself. Besides looking like a bounce, a viewport-relative document can then chase
 * its own height. Messages that contain a preview-capable fence skip the animation instead; the
 * preview's own document height grows naturally.
 */
private val PreviewFenceRegex = Regex(
    pattern = """(?im)^[ \t]*(?:`{3,}|~{3,})[ \t]*(html|htm|xhtml|svg|mermaid)\b""",
)

internal fun containsInlinePreviewFence(content: String): Boolean =
    PreviewFenceRegex.containsMatchIn(content)

/** CSS px -> dp conversion for a document rendered inside a WebView of [viewWidthDp] dp. */
internal fun cssHeightToDp(heightCssPx: Float, viewportWidthCssPx: Float, viewWidthDp: Float): Float {
    if (!heightCssPx.isFinite() || heightCssPx <= 0f) return 0f
    val scale = if (viewportWidthCssPx > 0f && viewWidthDp > 0f) {
        viewWidthDp / viewportWidthCssPx
    } else {
        1f
    }
    return heightCssPx * scale
}

internal val InlinePreviewMinHeight: Dp = 48.dp
internal val InlinePreviewDefaultHeight: Dp = 96.dp
internal val InlinePreviewMaxInitialHeight: Dp = 320.dp

internal fun initialPreviewHeight(
    previewLanguage: String?,
    svgAspectRatio: Float?,
    availableWidth: Dp,
): Dp {
    if (previewLanguage == "svg" && svgAspectRatio != null && svgAspectRatio.isFinite() && svgAspectRatio > 0f && availableWidth > 0.dp) {
        // A tall SVG used to produce a multi-screen black placeholder before the first frame.
        // Clamp the prediction; the document's own ResizeObserver supplies the real height.
        return (availableWidth / svgAspectRatio).coerceIn(InlinePreviewMinHeight, InlinePreviewMaxInitialHeight)
    }
    return InlinePreviewDefaultHeight
}
