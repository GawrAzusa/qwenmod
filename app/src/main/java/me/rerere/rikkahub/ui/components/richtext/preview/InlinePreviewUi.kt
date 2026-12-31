package me.rerere.rikkahub.ui.components.richtext.preview

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.material3.LocalContentColor
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Code
import me.rerere.hugeicons.stroke.Download01
import me.rerere.hugeicons.stroke.Download04
import me.rerere.hugeicons.stroke.Fullscreen
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.modifier.onClick

@Composable
internal fun InlinePreviewFrame(
    previewLanguage: String?,
    code: String,
    complete: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable (InlinePreviewHeightState, String?) -> Unit,
) {
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val aspectRatio = remember(code, previewLanguage) {
            if (previewLanguage == "svg") estimateSvgAspectRatio(code) else null
        }
        val initialHeight = initialPreviewHeight(previewLanguage, aspectRatio, maxWidth)
        val cacheKey = remember(code, complete, previewLanguage, maxWidth) {
            if (complete && previewLanguage != null) {
                previewHeightCacheKey(previewLanguage, maxWidth, code)
            } else {
                null
            }
        }
        val heightState = rememberInlinePreviewHeight(previewLanguage, initialHeight, cacheKey)
        val currentCacheKey by rememberUpdatedState(cacheKey)
        LaunchedEffect(currentCacheKey, heightState.height, heightState.measured) {
            if (heightState.measured) {
                currentCacheKey?.let { InlinePreviewHeightCache.put(it, heightState.height) }
            }
        }
        content(heightState, cacheKey)
    }
}

@Composable
internal fun InlinePreviewBox(
    heightState: InlinePreviewHeightState,
    modifier: Modifier = Modifier,
    content: @Composable (Modifier) -> Unit,
) {
    // The document owns its height. There is intentionally no animateContentSize around this box:
    // an animated parent would resize the WebView every frame, which can chase viewport-relative CSS
    // and is perceived as the preview bouncing.
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(heightState.height)
            .clipToBounds(),
    ) {
        content(Modifier.matchParentSize())
    }
}

@Composable
internal fun InlinePreviewLoading(
    streaming: Boolean,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(
            text = stringResource(
                if (streaming) R.string.code_block_preview_streaming else R.string.code_block_preview_rendering,
            ),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
        )
    }
}

@Composable
internal fun InlinePreviewFailure(modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(
            text = stringResource(R.string.code_block_preview_failed),
            color = MaterialTheme.colorScheme.onErrorContainer,
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.errorContainer)
                .padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun PreviewIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Icon(
        imageVector = icon,
        contentDescription = contentDescription,
        tint = LocalContentColor.current.copy(alpha = if (enabled) 0.6f else 0.25f),
        modifier = modifier
            .clip(RoundedCornerShape(4.dp))
            .then(if (enabled) Modifier.onClick(onClick = onClick) else Modifier)
            .padding(7.dp)
            .size(16.dp),
    )
}

@Composable
internal fun InlinePreviewChrome(
    language: String,
    streaming: Boolean,
    showExport: Boolean,
    onViewSource: () -> Unit,
    onFullscreen: () -> Unit,
    onDownload: () -> Unit,
    onCopy: () -> Unit,
    onExport: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(34.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = language,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
        )
        if (streaming) {
            Spacer(Modifier.size(6.dp))
            Text(
                text = stringResource(R.string.code_block_preview_streaming),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.75f),
            )
        }
        Spacer(Modifier.weight(1f))
        Row(
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showExport && onExport != null) {
                PreviewIconButton(
                    icon = HugeIcons.Download01,
                    contentDescription = stringResource(R.string.mermaid_export),
                    enabled = !streaming,
                    onClick = onExport,
                )
            }
            PreviewIconButton(
                icon = HugeIcons.Download04,
                contentDescription = stringResource(R.string.chat_page_save),
                onClick = onDownload,
            )
            PreviewIconButton(
                icon = HugeIcons.Copy01,
                contentDescription = stringResource(R.string.code_block_copy),
                onClick = onCopy,
            )
            PreviewIconButton(
                icon = HugeIcons.Code,
                contentDescription = stringResource(R.string.code_block_view_source),
                onClick = onViewSource,
            )
            PreviewIconButton(
                icon = HugeIcons.Fullscreen,
                contentDescription = stringResource(R.string.code_block_fullscreen_preview),
                enabled = !streaming,
                onClick = onFullscreen,
            )
        }
    }
}

@Composable
internal fun InlinePreviewFullscreenDialog(
    title: String,
    html: String,
    onDismiss: () -> Unit,
    theme: InlinePreviewTheme? = null,
) {
    val bridge = remember { InlinePreviewBridge() }
    val focusController = remember { InlinePreviewFocusController() }
    val dismiss = {
        focusController.clear()
        onDismiss()
    }
    DisposableEffect(bridge) {
        onDispose { bridge.dispose() }
    }
    val state = remember(html, bridge) {
        InlinePreviewWebState(
            html = html,
            interfaces = mapOf(INLINE_PREVIEW_BRIDGE_NAME to bridge),
            baseUrl = newPreviewOrigin(),
        )
    }
    Dialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(modifier = Modifier.statusBarsPadding().navigationBarsPadding()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                    Spacer(Modifier.weight(1f))
                    IconButton(onClick = dismiss) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = stringResource(R.string.cancel),
                        )
                    }
                }
                CompositionLocalProvider(LocalInlinePreviewFocusController provides focusController) {
                    InlinePreviewWebView(
                        state = state,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        theme = theme,
                    )
                }
            }
        }
    }
}
