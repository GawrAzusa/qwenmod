package me.rerere.rikkahub.ui.components.richtext.preview

import android.os.SystemClock
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.withContext

@Composable
private fun rememberHeightBridge(
    heightState: InlinePreviewHeightState,
    onError: (String?) -> Unit,
): InlinePreviewBridge {
    val currentOnError = rememberUpdatedState(onError)
    val bridge = remember(heightState) {
        InlinePreviewBridge(
            onContentHeight = { heightDp -> heightState.submit(heightDp.dp) },
            onError = { message -> currentOnError.value(message) },
        )
    }
    DisposableEffect(bridge) {
        onDispose { bridge.dispose() }
    }
    return bridge
}

@Composable
internal fun InlineHtmlPreview(
    code: String,
    complete: Boolean,
    theme: InlinePreviewTheme,
    heightState: InlinePreviewHeightState,
    modifier: Modifier = Modifier,
) {
    var renderError by remember { mutableStateOf<String?>(null) }
    var parseFailed by remember { mutableStateOf(false) }
    var hasContent by remember { mutableStateOf(false) }
    val bridge = rememberHeightBridge(heightState) { message ->
        if (!message.isNullOrBlank()) renderError = message
    }
    val shell = remember { buildInlineHtmlShell(theme) }
    val state = remember(shell, bridge) {
        InlinePreviewWebState(
            html = shell,
            interfaces = mapOf(INLINE_PREVIEW_BRIDGE_NAME to bridge),
            baseUrl = newPreviewOrigin(),
        )
    }

    val currentCode = rememberUpdatedState(code)
    val currentComplete = rememberUpdatedState(complete)
    LaunchedEffect(state) {
        hasContent = false
        parseFailed = false
        var lastScript: String? = null
        var nextUpdateAt = 0L
        snapshotFlow {
            if (!state.isPageFinished || state.hasError || state.rendererGone) {
                null
            } else {
                currentCode.value to currentComplete.value
            }
        }.filterNotNull()
            .conflate()
            .collect {
                // Capture completion again after the throttle delay: the fence may close while
                // the previous frame is still waiting.
                if (!currentComplete.value) {
                    val wait = nextUpdateAt - SystemClock.uptimeMillis()
                    if (wait > 0L) delay(wait)
                }
                val markup = currentCode.value
                val done = currentComplete.value
                val update = withContext(Dispatchers.Default) {
                    val snapshot = runCatching {
                        if (done) completeProgressiveHtml(markup) else extractProgressiveHtml(markup)
                    }.getOrNull()
                    snapshot?.let { it to buildHtmlUpdateScript(it, done) }
                }
                if (update == null) {
                    if (done) parseFailed = true
                    return@collect
                }
                val (_, script) = update
                if (script == lastScript) {
                    nextUpdateAt = SystemClock.uptimeMillis() + HtmlUpdateIntervalMs
                    return@collect
                }
                val webView = state.webView
                if (webView == null || !state.isPageFinished) return@collect
                webView.evaluateJavascript(script, null)
                lastScript = script
                hasContent = true
                parseFailed = false
                nextUpdateAt = SystemClock.uptimeMillis() + HtmlUpdateIntervalMs
            }
    }

    val failed = renderError != null || parseFailed || state.hasError || state.rendererGone
    InlinePreviewBox(heightState, modifier) { webModifier ->
        InlinePreviewWebView(state, webModifier, theme = theme)
        if (failed) {
            InlinePreviewFailure(Modifier.fillMaxSize())
        } else if (!hasContent) {
            InlinePreviewLoading(streaming = !complete, modifier = Modifier.fillMaxSize())
        }
    }
}

@Composable
internal fun InlineSvgPreview(
    code: String,
    complete: Boolean,
    theme: InlinePreviewTheme,
    heightState: InlinePreviewHeightState,
    modifier: Modifier = Modifier,
) {
    var renderError by remember { mutableStateOf<String?>(null) }
    var parseFailed by remember { mutableStateOf(false) }
    var hasContent by remember { mutableStateOf(false) }
    val bridge = rememberHeightBridge(heightState) { message ->
        if (!message.isNullOrBlank()) renderError = message
    }
    val shell = remember { buildInlineSvgShell(theme) }
    val state = remember(shell, bridge) {
        InlinePreviewWebState(
            html = shell,
            interfaces = mapOf(INLINE_PREVIEW_BRIDGE_NAME to bridge),
            baseUrl = newPreviewOrigin(),
        )
    }

    val currentCode = rememberUpdatedState(code)
    val currentComplete = rememberUpdatedState(complete)
    LaunchedEffect(state) {
        hasContent = false
        parseFailed = false
        var lastScript: String? = null
        var nextUpdateAt = 0L
        snapshotFlow {
            if (!state.isPageFinished || state.hasError || state.rendererGone) {
                null
            } else {
                currentCode.value to currentComplete.value
            }
        }.filterNotNull()
            .conflate()
            .collect {
                if (!currentComplete.value) {
                    val wait = nextUpdateAt - SystemClock.uptimeMillis()
                    if (wait > 0L) delay(wait)
                }
                val markup = currentCode.value
                val done = currentComplete.value
                val update = withContext(Dispatchers.Default) {
                    val svg = extractProgressiveSvg(markup)
                    if (svg == null) {
                        null
                    } else {
                        svg to buildSvgUpdateScript(svg)
                    }
                }
                if (update == null) {
                    if (done) parseFailed = true
                    return@collect
                }
                val (_, script) = update
                if (script == lastScript) {
                    nextUpdateAt = SystemClock.uptimeMillis() + SvgUpdateIntervalMs
                    return@collect
                }
                val webView = state.webView
                if (webView == null || !state.isPageFinished) return@collect
                webView.evaluateJavascript(script, null)
                lastScript = script
                hasContent = true
                parseFailed = false
                nextUpdateAt = SystemClock.uptimeMillis() + SvgUpdateIntervalMs
            }
    }

    val failed = renderError != null || parseFailed || state.hasError || state.rendererGone
    InlinePreviewBox(heightState, modifier) { webModifier ->
        InlinePreviewWebView(state, webModifier, theme = theme)
        if (failed) {
            InlinePreviewFailure(Modifier.fillMaxSize())
        } else if (!hasContent) {
            InlinePreviewLoading(streaming = !complete, modifier = Modifier.fillMaxSize())
        }
    }
}

private const val HtmlUpdateIntervalMs = 120L
private const val SvgUpdateIntervalMs = 100L
