package me.rerere.rikkahub.ui.components.cards

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Fullscreen
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.richtext.preview.InlineHtmlPreview
import me.rerere.rikkahub.ui.components.richtext.preview.InlinePreviewFrame
import me.rerere.rikkahub.ui.components.richtext.preview.InlinePreviewFullscreenDialog
import me.rerere.rikkahub.ui.components.richtext.preview.InlinePreviewTheme
import me.rerere.rikkahub.ui.components.richtext.preview.InlineSvgPreview
import me.rerere.rikkahub.ui.components.richtext.preview.buildStandaloneHtml
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import me.rerere.rikkahub.utils.toCssHex

private fun cardPreviewLanguage(html: String, sourceLanguage: String): String {
    val svg = sourceLanguage.equals("svg", ignoreCase = true) &&
        !html.contains("<script", ignoreCase = true)
    return if (svg) "svg" else "html"
}

/**
 * Renders a split HTML/SVG card with the existing #2467 isolated preview engine.
 *
 * The card deliberately reuses [InlineHtmlPreview]/[InlineSvgPreview] instead of the upstream
 * card WebView/pool stack, so it inherits the same CSP, origin isolation, height bridge and
 * network interception as code-block previews.
 */
@Composable
internal fun HtmlCardBlock(
    html: String,
    title: String? = null,
    sourceLanguage: String = "html",
    collapsedByDefault: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val darkMode = LocalDarkMode.current
    val colorScheme = MaterialTheme.colorScheme
    val previewTheme = remember(darkMode, colorScheme) {
        InlinePreviewTheme(
            dark = darkMode,
            surface = colorScheme.surface.toCssHex(),
            onSurface = colorScheme.onSurface.toCssHex(),
            primary = colorScheme.primary.toCssHex(),
        )
    }
    val previewLanguage = remember(html, sourceLanguage) {
        cardPreviewLanguage(html, sourceLanguage)
    }
    val resolvedTitle = title?.takeIf { it.isNotBlank() }
        ?: if (previewLanguage == "svg") "SVG" else "HTML"
    var expanded by remember(html, collapsedByDefault) { mutableStateOf(!collapsedByDefault) }
    var fullscreen by remember(html) { mutableStateOf(false) }
    val fullscreenHtml = remember(html, previewLanguage, previewTheme) {
        runCatching { buildStandaloneHtml(html, previewLanguage, previewTheme) }.getOrNull()
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = resolvedTitle,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (fullscreenHtml != null) {
                    IconButton(
                        onClick = { fullscreen = true },
                        modifier = Modifier.size(34.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Fullscreen,
                            contentDescription = stringResource(R.string.code_block_fullscreen_preview),
                            modifier = Modifier.size(17.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                IconButton(
                    onClick = { expanded = !expanded },
                    modifier = Modifier.size(34.dp),
                ) {
                    Icon(
                        imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                        contentDescription = stringResource(
                            if (expanded) R.string.code_block_collapse else R.string.code_block_expand,
                        ),
                        modifier = Modifier.size(17.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (expanded) {
                InlinePreviewFrame(
                    previewLanguage = previewLanguage,
                    code = html,
                    complete = true,
                    modifier = Modifier.padding(start = 4.dp, end = 4.dp, bottom = 4.dp),
                ) { heightState, _ ->
                    when (previewLanguage) {
                        "svg" -> InlineSvgPreview(
                            code = html,
                            complete = true,
                            theme = previewTheme,
                            heightState = heightState,
                        )
                        else -> InlineHtmlPreview(
                            code = html,
                            complete = true,
                            theme = previewTheme,
                            heightState = heightState,
                        )
                    }
                }
            }
        }
    }

    if (fullscreen && fullscreenHtml != null) {
        InlinePreviewFullscreenDialog(
            title = resolvedTitle,
            html = fullscreenHtml,
            onDismiss = { fullscreen = false },
        )
    }
}