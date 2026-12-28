package me.rerere.rikkahub.ui.components.richtext.preview

/*
 * Lifecycle and deferred-destruction shape follows LongLongSol/rikkahub branch pr/inline-preview
 * (commit 4435c319, AGPL-3.0); this host adds CSP/network blocking, unique origins and
 * document-height bridge handling.
 */

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.ByteArrayInputStream
import java.lang.ref.WeakReference
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.ui.components.cards.CardLocalAssets
import me.rerere.ui.webview.WEB_VIEW_BASE_URL

private const val TAG = "InlinePreviewWebView"
private val mainHandler = Handler(Looper.getMainLooper())

internal class InlinePreviewBridgeCallbacks {
    // A Handler of our own makes removeCallbacksAndMessages(null) dispose only this bridge.
    private val handler = Handler(Looper.getMainLooper())
    private var disposed = false

    @Synchronized
    fun post(block: () -> Unit) {
        if (disposed) return
        handler.post { if (!disposed) block() }
    }

    @Synchronized
    fun dispose() {
        disposed = true
        handler.removeCallbacksAndMessages(null)
    }
}

/**
 * The only JavaScript bridge exposed to model-generated documents.
 *
 * It can report height/error, nothing else. All values cross to the main thread before touching
 * Compose state, and a disposed preview can no longer post.
 */
internal class InlinePreviewBridge(
    private val onContentHeight: (dp: Float) -> Unit = {},
    private val onError: (String?) -> Unit = {},
) {
    private val callbacks = InlinePreviewBridgeCallbacks()
    @Volatile
    private var webViewRef: WeakReference<WebView>? = null

    fun attach(view: WebView) {
        webViewRef = WeakReference(view)
    }

    fun detach() {
        webViewRef = null
    }

    fun dispose() {
        callbacks.dispose()
        webViewRef = null
    }

    @JavascriptInterface
    fun onContentHeight(heightCssPx: Double, viewportWidthCssPx: Double) {
        webViewRef?.get() ?: return
        if (!heightCssPx.isFinite() || heightCssPx <= 0.0) return
        callbacks.post {
            val current = webViewRef?.get() ?: return@post
            val density = current.resources.displayMetrics.density
            val widthDp = if (current.width > 0) current.width / density else 0f
            val heightDp = cssHeightToDp(
                heightCssPx = heightCssPx.toFloat(),
                viewportWidthCssPx = viewportWidthCssPx.toFloat(),
                viewWidthDp = widthDp,
            )
            if (heightDp.isFinite() && heightDp > 0f) {
                if (BuildConfig.DEBUG) Log.d(TAG, "content height ${heightDp}dp (css ${heightCssPx}, viewport ${viewportWidthCssPx})")
                onContentHeight(heightDp)
            }
        }
    }

    @JavascriptInterface
    fun onPreviewError(message: String?) {
        callbacks.post { onError(message) }
    }
}

@Stable
internal class InlinePreviewWebState(
    val html: String,
    val interfaces: Map<String, Any>,
    val baseUrl: String = WEB_VIEW_BASE_URL,
) {
    var webView: WebView? = null
    var isPageFinished by mutableStateOf(false)
    var isLoading by mutableStateOf(true)
    var hasError by mutableStateOf(false)
    var rendererGone by mutableStateOf(false)
    internal var loadedHtml: String? = null

    fun retry() {
        loadedHtml = null
        isPageFinished = false
        hasError = false
        rendererGone = false
        isLoading = true
        webView?.reload()
    }
}

private class InlinePreviewWebViewClient(
    private val state: InlinePreviewWebState,
) : WebViewClient() {
    private fun active(view: WebView?): PreviewWebView? {
        val webView = view as? PreviewWebView ?: return null
        return webView.takeIf { !it.isReleased && it.boundState === state }
    }

    override fun shouldInterceptRequest(
        view: WebView,
        request: WebResourceRequest,
    ): WebResourceResponse? {
        if (active(view) == null) return null
        val uri = request.url
        val scheme = uri.scheme?.lowercase()
        if (scheme == "data" || scheme == "blob" || scheme == "about") return null
        CardLocalAssets.intercept(view.context.applicationContext, request)?.let { return it }
        InlinePreviewAssets.intercept(view.context.applicationContext, uri)?.let { return it }
        if (BuildConfig.DEBUG) Log.d(TAG, "blocked request: $uri")
        return blockedResponse()
    }

    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest): Boolean {
        // A preview is a sandbox; clicking a link must not navigate the embedded browser away.
        if (BuildConfig.DEBUG) Log.d(TAG, "blocked navigation: ${request.url}")
        return true
    }

    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
        if (active(view) == null) return
        state.isPageFinished = false
        state.isLoading = true
        state.hasError = false
        state.rendererGone = false
    }

    override fun onPageFinished(view: WebView?, url: String?) {
        if (active(view) == null) return
        state.isLoading = false
        state.isPageFinished = true
        if (BuildConfig.DEBUG) Log.d(TAG, "page finished")
    }

    override fun onReceivedError(view: WebView?, request: WebResourceRequest, error: WebResourceError) {
        if (active(view) == null || !request.isForMainFrame) return
        state.isLoading = false
        state.isPageFinished = false
        state.hasError = true
        if (BuildConfig.DEBUG) Log.w(TAG, "preview page error: ${error.description}")
    }

    override fun onReceivedHttpError(
        view: WebView?,
        request: WebResourceRequest,
        errorResponse: WebResourceResponse,
    ) {
        if (active(view) == null || !request.isForMainFrame) return
        state.isLoading = false
        state.isPageFinished = false
        state.hasError = true
    }

    override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
        val webView = active(view) ?: return true
        state.rendererGone = true
        state.isLoading = false
        state.isPageFinished = false
        Log.w(TAG, "inline preview renderer exited (crashed=${detail?.didCrash()})")
        webView.scheduleRelease(rendererGone = true)
        return true
    }
}

private class InlinePreviewChromeClient(
    private val state: InlinePreviewWebState,
) : WebChromeClient() {
    private fun active(view: WebView?): Boolean =
        (view as? PreviewWebView)?.let { !it.isReleased && it.boundState === state } == true

    override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
        if (BuildConfig.DEBUG && consoleMessage.messageLevel() != ConsoleMessage.MessageLevel.LOG) {
            Log.w(TAG, "console: ${consoleMessage.message()} (${consoleMessage.sourceId()}:${consoleMessage.lineNumber()})")
        }
        return true
    }

    override fun onPermissionRequest(request: android.webkit.PermissionRequest) {
        request.deny()
    }

    override fun onGeolocationPermissionsShowPrompt(
        origin: String?,
        callback: android.webkit.GeolocationPermissions.Callback,
    ) {
        callback.invoke(origin, false, false)
    }

    override fun onShowFileChooser(
        webView: WebView?,
        filePathCallback: ValueCallback<Array<Uri>>?,
        fileChooserParams: FileChooserParams?,
    ): Boolean = false

    override fun onJsAlert(
        view: WebView?,
        url: String?,
        message: String?,
        result: android.webkit.JsResult?,
    ): Boolean {
        result?.cancel()
        return true
    }

    override fun onJsConfirm(
        view: WebView?,
        url: String?,
        message: String?,
        result: android.webkit.JsResult?,
    ): Boolean {
        result?.cancel()
        return true
    }

    override fun onJsPrompt(
        view: WebView?,
        url: String?,
        message: String?,
        defaultValue: String?,
        result: android.webkit.JsPromptResult?,
    ): Boolean {
        result?.cancel()
        return true
    }
}

private class PreviewWebView(context: Context) : ViewportSoftwareLayer.ContentView(context) {
    @Volatile
    var isReleased: Boolean = false
        private set
    @Volatile
    var boundState: InlinePreviewWebState? = null
    var registeredInterfaces: Map<String, Any> = emptyMap()

    override fun dispatchTouchEvent(event: MotionEvent): Boolean =
        !isReleased && super.dispatchTouchEvent(event)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (isReleased) setMeasuredDimension(0, 0) else super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        if (!isReleased) super.onLayout(changed, left, top, right, bottom)
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        if (!isReleased) super.onDraw(canvas)
    }

    override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) {
        if (!isReleased) super.evaluateJavascript(script, resultCallback)
    }

    fun detachState() {
        boundState?.let { state ->
            if (state.webView === this) {
                state.webView = null
                state.isPageFinished = false
            }
        }
        boundState = null
    }

    @Volatile
    private var releaseScheduled = false
    @Volatile
    private var releaseRendererGone = false

    /**
     * Defers the WebView teardown out of the current Compose layout/draw pass. Calling
     * [release] synchronously from AndroidView.onRelease mutates native view state
     * (visibility, stopLoading, onPause, removeJavascriptInterface) while Compose is detaching
     * the preview node, which can re-enter measure/layout and crash with
     * "LayoutNode should be attached to an owner".
     */
    fun scheduleRelease(rendererGone: Boolean = false) {
        if (rendererGone) releaseRendererGone = true
        if (releaseScheduled) return
        releaseScheduled = true
        mainHandler.post {
            if (!isReleased) release(rendererGone = releaseRendererGone)
        }
    }

    fun release(rendererGone: Boolean = false) {
        if (isReleased) return
        if (BuildConfig.DEBUG) Log.d(TAG, "release preview WebView")
        isReleased = true
        try {
            (parent as? ViewportSoftwareLayer)?.clearViewport()
            visibility = View.GONE
            isFocusable = false
            clearFocus()
            setOnTouchListener(null)
            if (!rendererGone) {
                webViewClient = releasedClient
                stopLoading()
                onPause()
                webChromeClient = null
            } else {
                webChromeClient = null
            }
            registeredInterfaces.keys.forEach(::removeJavascriptInterface)
        } catch (error: RuntimeException) {
            Log.w(TAG, "WebView cleanup failed before removal", error)
        } finally {
            // Always queue destruction once, even if WebView cleanup throws.
            scheduleDestruction()
            registeredInterfaces = emptyMap()
            boundState?.takeIf { it.webView === this }?.let { state ->
                state.webView = null
                state.isPageFinished = false
                state.isLoading = false
            }
            detachState()
        }
    }

    private fun scheduleDestruction() {
        mainHandler.post {
            when (val parent = parent) {
                is ViewportSoftwareLayer -> parent.removeView(this)
                is PreviewHost -> parent.removeView(this)
            }
            Choreographer.getInstance().postFrameCallback {
                mainHandler.post {
                    if (parent == null && !isAttachedToWindow) destroy()
                }
            }
        }
    }
}

private val releasedClient = object : WebViewClient() {
    override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
        (view as? PreviewWebView)?.scheduleRelease(rendererGone = true)
        return true
    }
}

private class PreviewHost(
    context: Context,
    val webView: PreviewWebView,
    viewport: WebViewViewport?,
) : FrameLayout(context) {
    private val viewportRef = viewport
    var boundState: InlinePreviewWebState? = null

    init {
        val content: View = if (viewport != null && webView.layerType == View.LAYER_TYPE_SOFTWARE) {
            ViewportSoftwareLayer(context, webView, viewport::clip).also { viewport.layer = it }
        } else {
            webView
        }
        addView(content, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun release() {
        viewportRef?.layer = null
        webView.scheduleRelease()
    }
}

/**
 * Mounts a preview WebView that keeps its document across recompositions. The caller updates the
 * document through `window.__update…` functions in the shell instead of calling
 * `loadDataWithBaseURL` for every streamed token.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun InlinePreviewWebView(
    state: InlinePreviewWebState,
    modifier: Modifier = Modifier,
    theme: InlinePreviewTheme? = null,
) {
    val pageFinished = state.isPageFinished
    val viewport = if (Build.VERSION.SDK_INT in Build.VERSION_CODES.S..Build.VERSION_CODES.S_V2) {
        remember { WebViewViewport() }
    } else {
        null
    }
    val touchLock = rememberUpdatedState(LocalInlinePreviewTouchLock.current)
    val focusController = LocalInlinePreviewFocusController.current
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(state, focusController) {
        val clearFocus: () -> Unit = { state.webView?.clearFocus() }
        focusController?.attach(clearFocus)
        onDispose {
            clearFocus()
            focusController?.detach(clearFocus)
            mainHandler.post { touchLock.value(false) }
        }
    }
    // Push the app theme into the loaded document without reloading it, so card state and
    // `rikka-theme-change` listeners survive an app light/dark switch. The initial document
    // already carries the same variables in :root for first-frame / parse-time reads.
    LaunchedEffect(state, theme, pageFinished) {
        if (theme == null || !pageFinished) return@LaunchedEffect
        val webView = state.webView ?: return@LaunchedEffect
        if (webView is PreviewWebView && webView.isReleased) return@LaunchedEffect
        webView.evaluateJavascript(buildInlineThemeUpdateScript(theme), null)
    }
    // Timers, CSS animations and scripts inside a preview must not keep running while the app is
    // in the background. The web document and its state stay alive for a fast resume.
    DisposableEffect(lifecycleOwner, state) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> state.webView?.onResume()
                Lifecycle.Event.ON_STOP -> state.webView?.onPause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            state.webView?.onPause()
        }
    }

    AndroidView(
        factory = { ctx ->
            val webView = PreviewWebView(ctx).apply {
                setBackgroundColor(Color.TRANSPARENT)
                isClickable = true
                isFocusable = true
                isFocusableInTouchMode = true
                overScrollMode = View.OVER_SCROLL_NEVER
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    allowFileAccess = false
                    allowContentAccess = false
                    allowFileAccessFromFileURLs = false
                    allowUniversalAccessFromFileURLs = false
                    setSupportMultipleWindows(false)
                    javaScriptCanOpenWindowsAutomatically = false
                    mediaPlaybackRequiresUserGesture = true
                    builtInZoomControls = true
                    displayZoomControls = false
                    setSupportZoom(true)
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    setGeolocationEnabled(false)
                    setNeedInitialFocus(false)
                    setSafeBrowsingEnabled(true)
                }
                if (viewport != null) setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                setOnTouchListener { v, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            touchLock.value(true)
                            v.parent?.requestDisallowInterceptTouchEvent(true)
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            touchLock.value(false)
                            v.parent?.requestDisallowInterceptTouchEvent(false)
                        }
                    }
                    false
                }
            }
            PreviewHost(ctx, webView, viewport)
        },
        modifier = modifier
            .fillMaxWidth()
            .then(viewport?.modifier ?: Modifier),
        update = { host ->
            val webView = host.webView
            if (webView.isReleased) return@AndroidView
            host.bind(state)
        },
        onRelease = { host ->
            host.release()
        },
    )
}

private fun PreviewHost.bind(state: InlinePreviewWebState) {
    val webView = webView
    if (webView.boundState !== state) {
        val previous = webView.boundState
        if (previous != null) {
            previous.interfaces.values.filterIsInstance<InlinePreviewBridge>().forEach { it.detach() }
            if (previous.webView === webView) {
                previous.webView = null
                previous.isPageFinished = false
                previous.isLoading = false
            }
        }
        for ((name, instance) in webView.registeredInterfaces) {
            if (state.interfaces[name] !== instance) webView.removeJavascriptInterface(name)
        }
        for ((name, instance) in state.interfaces) {
            if (webView.registeredInterfaces[name] !== instance) webView.addJavascriptInterface(instance, name)
        }
        webView.registeredInterfaces = state.interfaces
        webView.webViewClient = InlinePreviewWebViewClient(state)
        webView.webChromeClient = InlinePreviewChromeClient(state)
        webView.boundState = state
        state.webView = webView
        state.loadedHtml = null
        boundState = state
    } else {
        boundState = state
    }
    state.interfaces.values.filterIsInstance<InlinePreviewBridge>().forEach { it.attach(webView) }
    if (state.loadedHtml != state.html) {
        webView.stopLoading()
        webView.clearHistory()
        state.isPageFinished = false
        state.isLoading = true
        state.hasError = false
        state.rendererGone = false
        if (BuildConfig.DEBUG) Log.d(TAG, "load document (${state.html.length} chars)")
        webView.loadDataWithBaseURL(
            state.baseUrl,
            state.html,
            "text/html",
            "utf-8",
            null,
        )
        state.loadedHtml = state.html
    }
}

/** Local assets are allowed; everything else is blocked. */
internal object InlinePreviewAssets {
    private const val ASSET_HOST = "rikkahub.local"
    private const val ASSET_PATH_PREFIX = "/assets/"

    private fun isAssetHost(host: String?): Boolean =
        host != null && (host.equals(ASSET_HOST, ignoreCase = true) || host.endsWith(".$ASSET_HOST", ignoreCase = true))

    fun intercept(context: Context, uri: Uri): WebResourceResponse? {
        if (!isAssetHost(uri.host)) return null
        val path = uri.path ?: return null
        val assetPath = when {
            path.startsWith(ASSET_PATH_PREFIX) -> path.removePrefix(ASSET_PATH_PREFIX)
            else -> path.removePrefix("/")
        }
        if (assetPath.isEmpty() || assetPath.contains("..") || assetPath.startsWith('/')) return blockedResponse(404)
        // Prefer the existing root assets/ path (Mermaid etc.). If absent, allow the bundled
        // Scheme C card libraries to be addressed as /assets/<file>, /assets/cards/<file>, or
        // even a root-relative /<file>; the strict allowlist lives in CardLocalAssets so arbitrary
        // assets cannot be loaded this way.
        val isUnderAssets = path.startsWith(ASSET_PATH_PREFIX)
        val cardAssetPath = assetPath.removePrefix("cards/").takeIf { it in CardLocalAssets.ALLOWED_ASSET_PATHS }
        val candidates = buildList {
            if (isUnderAssets) add(assetPath)
            if (cardAssetPath != null) add("cards/$cardAssetPath")
        }
        if (candidates.isEmpty()) return if (isUnderAssets) blockedResponse(404) else null
        val mimeType = mimeTypeOf(cardAssetPath ?: assetPath)
        val encoding = if (mimeType.startsWith("text/") || mimeType.endsWith("json") || mimeType.endsWith("xml")) "UTF-8" else null
        for (candidate in candidates) {
            val response = runCatching {
                WebResourceResponse(
                    mimeType,
                    encoding,
                    context.assets.open(candidate),
                )
            }.getOrNull()
            if (response != null) return response
        }
        return blockedResponse(404)
    }

    private fun mimeTypeOf(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
        "js", "mjs" -> "text/javascript"
        "css" -> "text/css"
        "html", "htm" -> "text/html"
        "json" -> "application/json"
        "svg" -> "image/svg+xml"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "woff2" -> "font/woff2"
        "woff" -> "font/woff"
        "ttf" -> "font/ttf"
        "mp3" -> "audio/mpeg"
        "mp4" -> "video/mp4"
        else -> "application/octet-stream"
    }
}

private fun blockedResponse(status: Int = 403): WebResourceResponse = WebResourceResponse(
    "text/plain",
    "utf-8",
    status,
    if (status == 404) "Not Found" else "Blocked",
    mapOf("Cache-Control" to "no-store"),
    ByteArrayInputStream(ByteArray(0)),
)
