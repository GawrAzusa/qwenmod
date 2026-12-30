package me.rerere.rikkahub.browser

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * Offscreen automated browser engine backing the `web_browser` local AI tool.
 *
 * Key guarantees:
 * - Dispatches all WebView UI operations onto [mainDispatcher] (`Dispatchers.Main` on Android)
 *   while awaiting loads and JS evaluation asynchronously with per-step timeouts (default 15s, max 30s).
 * - Enforces [BrowserUrlPolicy] across initial navigation, redirects (`shouldOverrideUrlLoading`),
 *   and subresource loads (`shouldInterceptRequest`).
 * - Captures and auto-dismisses modal JS `alert`/`confirm`/`prompt`/`beforeunload` dialogs.
 * - Automatically evicts idle WebView sessions after [idleTimeoutMillis] (default 3 minutes) using
 *   strict main-thread teardown (`stopLoading()`, `loadUrl("about:blank")`, `clearHistory()`,
 *   `removeAllViews()`, `destroy()`).
 */
class OffscreenWebViewBrowserEngine internal constructor(
    private val sessionFactory: OffscreenWebViewSessionFactory,
    private val persistentDataCleaner: BrowserPersistentDataCleaner = AndroidBrowserPersistentDataCleaner(),
    private val urlPolicy: BrowserUrlPolicy = BrowserUrlPolicy(),
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val idleTimeoutMillis: Long = BrowserDefaults.DEFAULT_IDLE_TIMEOUT_MS,
    private val settleDelayMillis: Long = BrowserDefaults.DEFAULT_SETTLE_DELAY_MS,
) : BrowserEngine {

    constructor(
        context: Context,
        urlPolicy: BrowserUrlPolicy = BrowserUrlPolicy(),
        idleTimeoutMillis: Long = BrowserDefaults.DEFAULT_IDLE_TIMEOUT_MS,
    ) : this(
        sessionFactory = AndroidOffscreenWebViewSessionFactory(context.applicationContext),
        persistentDataCleaner = AndroidBrowserPersistentDataCleaner(),
        urlPolicy = urlPolicy,
        idleTimeoutMillis = idleTimeoutMillis,
    )

    private val mutex = Mutex()
    private val capturedDialogs = ConcurrentLinkedQueue<CapturedJsDialog>()

    private var activeSession: OffscreenWebViewSession? = null
    private var hasNavigatedPage: Boolean = false
    private var idleEvictionJob: Job? = null

    @Volatile
    private var lastBlockedMainFrameReason: String? = null

    private val blockedSubresourceCounter = AtomicInteger(0)

    internal val blockedSubresourceCount: Int
        get() = blockedSubresourceCounter.get()

    internal val hasActiveSession: Boolean
        get() = activeSession != null

    private val sessionCallbacks = object : OffscreenWebViewCallbacks {
        override fun onShouldOverrideUrlLoading(url: String): Boolean {
            return when (val verdict = urlPolicy.validate(url)) {
                is BrowserUrlCheckResult.Allowed -> false
                is BrowserUrlCheckResult.Blocked -> {
                    lastBlockedMainFrameReason = verdict.reason
                    true
                }
            }
        }

        override fun onShouldInterceptRequest(
            url: String,
            isForMainFrame: Boolean,
        ): BrowserUrlCheckResult.Blocked? {
            return when (val verdict = urlPolicy.validate(url)) {
                is BrowserUrlCheckResult.Allowed -> null
                is BrowserUrlCheckResult.Blocked -> {
                    if (isForMainFrame) {
                        lastBlockedMainFrameReason = verdict.reason
                    } else {
                        blockedSubresourceCounter.incrementAndGet()
                    }
                    verdict
                }
            }
        }

        override fun onJsDialog(dialog: CapturedJsDialog) {
            capturedDialogs.add(dialog)
            while (capturedDialogs.size > MAX_CAPTURED_DIALOGS) {
                capturedDialogs.poll()
            }
        }
    }

    override suspend fun execute(request: BrowserRequest): BrowserResult = mutex.withLock {
        cancelIdleTimerLocked()
        val timeoutMs = request.effectiveTimeoutMillis()
        try {
            if (request.action == BrowserAction.CLOSE) {
                destroySessionLocked()
                return@withLock BrowserResult.success(
                    action = BrowserAction.CLOSE,
                    message = "Closed offscreen browser session",
                )
            }

            val result = withTimeoutOrNull(timeoutMs) {
                dispatchActionLocked(request)
            }

            if (result == null) {
                // Per-step timeout recovery: stop any wedged load on Main thread so subsequent steps remain usable.
                activeSession?.let { session ->
                    withContext(NonCancellable + mainDispatcher) {
                        session.stopLoading()
                    }
                }
                if (activeSession != null) {
                    scheduleIdleTimerLocked()
                }
                return@withLock BrowserResult.failure(
                    action = request.action,
                    error = "Browser action '${request.action.wireName}' timed out after ${timeoutMs}ms (loading stopped for recovery)",
                )
            }

            if (activeSession != null) {
                scheduleIdleTimerLocked()
            }
            result
        } catch (e: CancellationException) {
            activeSession?.let { session ->
                withContext(NonCancellable + mainDispatcher) {
                    session.stopLoading()
                }
            }
            if (activeSession != null) {
                scheduleIdleTimerLocked()
            }
            throw e
        } catch (e: Exception) {
            if (activeSession != null) {
                scheduleIdleTimerLocked()
            }
            BrowserResult.failure(
                action = request.action,
                error = "Browser action '${request.action.wireName}' failed: ${e.message ?: e::class.simpleName}",
            )
        }
    }

    override suspend fun close() {
        mutex.withLock {
            cancelIdleTimerLocked()
            destroySessionLocked()
        }
    }

    private suspend fun dispatchActionLocked(request: BrowserRequest): BrowserResult {
        return when (request.action) {
            BrowserAction.OPEN -> executeOpenLocked(request)
            BrowserAction.SNAPSHOT -> executeSnapshotLocked(request)
            BrowserAction.CLICK -> executeClickLocked(request)
            BrowserAction.FILL -> executeFillLocked(request)
            BrowserAction.SCROLL -> executeScrollLocked(request)
            BrowserAction.BACK -> executeBackLocked(request)
            BrowserAction.CLEAR_DATA -> executeClearDataLocked()
            BrowserAction.CLOSE -> {
                destroySessionLocked()
                BrowserResult.success(BrowserAction.CLOSE, "Closed offscreen browser session")
            }
        }
    }

    private suspend fun executeOpenLocked(request: BrowserRequest): BrowserResult {
        val check = withContext(ioDispatcher) {
            urlPolicy.validateNavigationInput(request.url)
        }
        val allowed = when (check) {
            is BrowserUrlCheckResult.Allowed -> check
            is BrowserUrlCheckResult.Blocked -> {
                return BrowserResult.failure(
                    action = BrowserAction.OPEN,
                    error = "Blocked URL: ${check.reason}",
                )
            }
        }

        lastBlockedMainFrameReason = null
        blockedSubresourceCounter.set(0)
        capturedDialogs.clear()

        val session = ensureSessionOnMainLocked()
        val outcome = withContext(mainDispatcher) {
            session.navigate(allowed.normalizedUrl)
        }

        when (outcome) {
            is NavigationOutcome.Blocked -> {
                withContext(mainDispatcher) {
                    session.stopLoading()
                    if (!hasNavigatedPage) {
                        session.loadAboutBlank()
                    }
                }
                return BrowserResult.failure(
                    action = BrowserAction.OPEN,
                    error = "Blocked redirect/navigation: ${lastBlockedMainFrameReason ?: outcome.reason}",
                )
            }
            is NavigationOutcome.Failed -> {
                val blockedReason = lastBlockedMainFrameReason
                if (blockedReason != null) {
                    return BrowserResult.failure(
                        action = BrowserAction.OPEN,
                        error = "Blocked redirect/navigation: $blockedReason",
                    )
                }
                return BrowserResult.failure(
                    action = BrowserAction.OPEN,
                    error = outcome.error,
                )
            }
            is NavigationOutcome.Loaded -> {
                // Re-validate final landed URL against SSRF policy (defense against late redirect / DNS rebind)
                val finalUrl = withContext(mainDispatcher) { session.currentUrl }.ifBlank { outcome.url }
                val postCheck = withContext(ioDispatcher) { urlPolicy.validate(finalUrl) }
                if (postCheck is BrowserUrlCheckResult.Blocked) {
                    withContext(mainDispatcher) {
                        session.stopLoading()
                        session.loadAboutBlank()
                    }
                    hasNavigatedPage = false
                    return BrowserResult.failure(
                        action = BrowserAction.OPEN,
                        error = "Blocked landed URL: ${postCheck.reason}",
                    )
                }
                if (settleDelayMillis > 0) {
                    delay(settleDelayMillis)
                }
                hasNavigatedPage = true
                val snapshot = captureSnapshotOnMainLocked(session, request.effectiveMaxChars())
                return BrowserResult.success(
                    action = BrowserAction.OPEN,
                    message = "Opened ${snapshot.url}",
                    snapshot = snapshot,
                )
            }
        }
    }

    private suspend fun executeSnapshotLocked(request: BrowserRequest): BrowserResult {
        val session = requireActivePageSessionLocked(BrowserAction.SNAPSHOT)
            ?: return noActivePageFailure(BrowserAction.SNAPSHOT)
        val snapshot = captureSnapshotOnMainLocked(session, request.effectiveMaxChars())
        return BrowserResult.success(
            action = BrowserAction.SNAPSHOT,
            snapshot = snapshot,
        )
    }

    private suspend fun executeClickLocked(request: BrowserRequest): BrowserResult {
        if (request.ref == null && request.selector.isNullOrBlank()) {
            return BrowserResult.failure(
                action = BrowserAction.CLICK,
                error = "Action 'click' requires either 'ref' (integer) or 'selector' (CSS selector)",
            )
        }
        val session = requireActivePageSessionLocked(BrowserAction.CLICK)
            ?: return noActivePageFailure(BrowserAction.CLICK)

        val rawResponse = withContext(mainDispatcher) {
            lastBlockedMainFrameReason = null
            session.clearPendingNavigation()
            session.evaluateJs(BrowserScripts.clickScript(request.ref, request.selector))
        } ?: return BrowserResult.failure(
            action = BrowserAction.CLICK,
            error = "Failed to evaluate click script in WebView",
        )

        val actionPayload = runCatching { BrowserScripts.parseActionPayload(rawResponse) }
            .getOrElse {
                return BrowserResult.failure(
                    action = BrowserAction.CLICK,
                    error = "Malformed click script response: $rawResponse",
                )
            }

        if (!actionPayload.ok) {
            val snap = captureSnapshotOnMainLocked(session, request.effectiveMaxChars())
            return BrowserResult.failure(
                action = BrowserAction.CLICK,
                error = actionPayload.error ?: "Click failed",
                snapshot = snap,
            )
        }

        val navOutcome = withContext(mainDispatcher) {
            session.awaitPendingNavigationIfAny(settleDelayMillis)
        }
        val postNavFailure = verifyPostInteractionNavigationLocked(BrowserAction.CLICK, session, navOutcome, request.effectiveMaxChars())
        if (postNavFailure != null) return postNavFailure

        val snapshot = captureSnapshotOnMainLocked(session, request.effectiveMaxChars())
        return BrowserResult.success(
            action = BrowserAction.CLICK,
            message = actionPayload.message ?: "Clicked element",
            snapshot = snapshot,
        )
    }

    private suspend fun executeFillLocked(request: BrowserRequest): BrowserResult {
        if (request.ref == null && request.selector.isNullOrBlank()) {
            return BrowserResult.failure(
                action = BrowserAction.FILL,
                error = "Action 'fill' requires either 'ref' (integer) or 'selector' (CSS selector)",
            )
        }
        val textToFill = request.text ?: return BrowserResult.failure(
            action = BrowserAction.FILL,
            error = "Action 'fill' requires 'text' parameter",
        )
        val session = requireActivePageSessionLocked(BrowserAction.FILL)
            ?: return noActivePageFailure(BrowserAction.FILL)

        val rawResponse = withContext(mainDispatcher) {
            lastBlockedMainFrameReason = null
            session.clearPendingNavigation()
            session.evaluateJs(
                BrowserScripts.fillScript(
                    ref = request.ref,
                    selector = request.selector,
                    text = textToFill,
                    submit = request.submit,
                ),
            )
        } ?: return BrowserResult.failure(
            action = BrowserAction.FILL,
            error = "Failed to evaluate fill script in WebView",
        )

        val actionPayload = runCatching { BrowserScripts.parseActionPayload(rawResponse) }
            .getOrElse {
                return BrowserResult.failure(
                    action = BrowserAction.FILL,
                    error = "Malformed fill script response: $rawResponse",
                )
            }

        if (!actionPayload.ok) {
            val snap = captureSnapshotOnMainLocked(session, request.effectiveMaxChars())
            return BrowserResult.failure(
                action = BrowserAction.FILL,
                error = actionPayload.error ?: "Fill failed",
                snapshot = snap,
            )
        }

        val navOutcome = withContext(mainDispatcher) {
            session.awaitPendingNavigationIfAny(settleDelayMillis)
        }
        val postNavFailure = verifyPostInteractionNavigationLocked(BrowserAction.FILL, session, navOutcome, request.effectiveMaxChars())
        if (postNavFailure != null) return postNavFailure

        val snapshot = captureSnapshotOnMainLocked(session, request.effectiveMaxChars())
        return BrowserResult.success(
            action = BrowserAction.FILL,
            message = actionPayload.message ?: "Filled input",
            snapshot = snapshot,
        )
    }

    private suspend fun executeScrollLocked(request: BrowserRequest): BrowserResult {
        val session = requireActivePageSessionLocked(BrowserAction.SCROLL)
            ?: return noActivePageFailure(BrowserAction.SCROLL)
        val direction = request.direction ?: if (request.deltaY == null) {
            BrowserScrollDirection.DOWN
        } else {
            null
        }
        val rawResponse = withContext(mainDispatcher) {
            session.evaluateJs(
                BrowserScripts.scrollScript(
                    direction = direction,
                    deltaY = request.deltaY,
                    selector = request.selector,
                ),
            )
        } ?: return BrowserResult.failure(
            action = BrowserAction.SCROLL,
            error = "Failed to evaluate scroll script in WebView",
        )

        val actionPayload = runCatching { BrowserScripts.parseActionPayload(rawResponse) }
            .getOrElse {
                return BrowserResult.failure(
                    action = BrowserAction.SCROLL,
                    error = "Malformed scroll script response: $rawResponse",
                )
            }

        if (!actionPayload.ok) {
            val snap = captureSnapshotOnMainLocked(session, request.effectiveMaxChars())
            return BrowserResult.failure(
                action = BrowserAction.SCROLL,
                error = actionPayload.error ?: "Scroll failed",
                snapshot = snap,
            )
        }

        if (settleDelayMillis > 0) {
            delay(settleDelayMillis)
        }
        val snapshot = captureSnapshotOnMainLocked(session, request.effectiveMaxChars())
        return BrowserResult.success(
            action = BrowserAction.SCROLL,
            message = actionPayload.message ?: "Scrolled to ${snapshot.scrollY}/${snapshot.maxScrollY}",
            snapshot = snapshot,
        )
    }

    private suspend fun executeBackLocked(request: BrowserRequest): BrowserResult {
        val session = requireActivePageSessionLocked(BrowserAction.BACK)
            ?: return noActivePageFailure(BrowserAction.BACK)

        val canBack = withContext(mainDispatcher) { session.canGoBack() }
        if (!canBack) {
            val snap = captureSnapshotOnMainLocked(session, request.effectiveMaxChars())
            return BrowserResult.failure(
                action = BrowserAction.BACK,
                error = "Cannot go back: no previous page in browser history",
                snapshot = snap,
            )
        }

        val outcome = withContext(mainDispatcher) {
            lastBlockedMainFrameReason = null
            session.clearPendingNavigation()
            session.goBack()
        }
        val postNavFailure = verifyPostInteractionNavigationLocked(BrowserAction.BACK, session, outcome, request.effectiveMaxChars())
        if (postNavFailure != null) return postNavFailure

        if (settleDelayMillis > 0) {
            delay(settleDelayMillis)
        }
        val snapshot = captureSnapshotOnMainLocked(session, request.effectiveMaxChars())
        return BrowserResult.success(
            action = BrowserAction.BACK,
            message = "Navigated back to ${snapshot.url}",
            snapshot = snapshot,
        )
    }

    private suspend fun executeClearDataLocked(): BrowserResult {
        capturedDialogs.clear()
        lastBlockedMainFrameReason = null
        blockedSubresourceCounter.set(0)
        hasNavigatedPage = false

        activeSession?.let { session ->
            withContext(mainDispatcher) {
                session.clearSessionData()
            }
        }
        withContext(mainDispatcher) {
            persistentDataCleaner.clearPersistentData()
        }

        return BrowserResult.success(
            action = BrowserAction.CLEAR_DATA,
            message = "Cleared browser cookies, web storage, cache, and history",
        )
    }

    private suspend fun verifyPostInteractionNavigationLocked(
        action: BrowserAction,
        session: OffscreenWebViewSession,
        navOutcome: NavigationOutcome?,
        maxChars: Int,
    ): BrowserResult? {
        val blockedReason = lastBlockedMainFrameReason
        if (blockedReason != null || navOutcome is NavigationOutcome.Blocked) {
            val reason = blockedReason ?: (navOutcome as NavigationOutcome.Blocked).reason
            lastBlockedMainFrameReason = null
            val snap = runCatching { captureSnapshotOnMainLocked(session, maxChars) }.getOrNull()
            return BrowserResult.failure(
                action = action,
                error = "Blocked navigation/redirect: $reason",
                snapshot = snap,
            )
        }
        if (navOutcome is NavigationOutcome.Failed) {
            val snap = runCatching { captureSnapshotOnMainLocked(session, maxChars) }.getOrNull()
            return BrowserResult.failure(
                action = action,
                error = navOutcome.error,
                snapshot = snap,
            )
        }
        val currentUrl = withContext(mainDispatcher) { session.currentUrl }
        if (currentUrl.isNotBlank() && currentUrl != "about:blank") {
            val check = withContext(ioDispatcher) { urlPolicy.validate(currentUrl) }
            if (check is BrowserUrlCheckResult.Blocked) {
                withContext(mainDispatcher) {
                    session.stopLoading()
                    session.loadAboutBlank()
                }
                hasNavigatedPage = false
                return BrowserResult.failure(
                    action = action,
                    error = "Blocked landed URL: ${check.reason}",
                )
            }
        }
        return null
    }

    private suspend fun captureSnapshotOnMainLocked(
        session: OffscreenWebViewSession,
        maxChars: Int,
    ): BrowserSnapshot {
        val (rawSnapshotJson, fallbackUrl, fallbackTitle) = withContext(mainDispatcher) {
            Triple(
                session.evaluateJs(BrowserScripts.snapshotScript()),
                session.currentUrl,
                session.currentTitle,
            )
        }

        val payload = rawSnapshotJson
            ?.let { runCatching { BrowserScripts.parseSnapshotPayload(it) }.getOrNull() }
            ?: RawDomSnapshotPayload(title = fallbackTitle, url = fallbackUrl)

        val sanitized = BrowserContentSanitizer.sanitizeReadableText(
            rawText = payload.text,
            maxChars = maxChars,
        )
        val dialogs = drainCapturedDialogs()

        return BrowserSnapshot(
            url = payload.url.ifBlank { fallbackUrl },
            title = payload.title.ifBlank { fallbackTitle },
            scrollY = payload.scrollY.coerceAtLeast(0),
            maxScrollY = payload.maxScrollY.coerceAtLeast(0),
            viewportWidth = payload.viewportWidth.takeIf { it > 0 } ?: BrowserDefaults.DEFAULT_VIEWPORT_WIDTH,
            viewportHeight = payload.viewportHeight.takeIf { it > 0 } ?: BrowserDefaults.DEFAULT_VIEWPORT_HEIGHT,
            elements = payload.elements,
            content = sanitized.text,
            contentTruncated = sanitized.truncated,
            originalContentLength = sanitized.originalLength,
            capturedDialogs = dialogs,
        )
    }

    private fun drainCapturedDialogs(): List<CapturedJsDialog> {
        val drained = mutableListOf<CapturedJsDialog>()
        while (true) {
            val next = capturedDialogs.poll() ?: break
            drained.add(next)
        }
        return drained
    }

    private suspend fun ensureSessionOnMainLocked(): OffscreenWebViewSession {
        val existing = activeSession
        if (existing != null && !existing.isBroken) {
            return existing
        }
        if (existing != null) {
            destroySessionLocked()
        }
        return withContext(mainDispatcher) {
            sessionFactory.create(sessionCallbacks).also { created ->
                activeSession = created
            }
        }
    }

    private suspend fun requireActivePageSessionLocked(action: BrowserAction): OffscreenWebViewSession? {
        val existing = activeSession ?: return null
        if (existing.isBroken) {
            destroySessionLocked()
            return null
        }
        if (!hasNavigatedPage && action != BrowserAction.CLEAR_DATA && action != BrowserAction.CLOSE) {
            return null
        }
        return existing
    }

    private fun noActivePageFailure(action: BrowserAction): BrowserResult = BrowserResult.failure(
        action = action,
        error = "No active browser page is open. Call action='open' with a public http:// or https:// URL first.",
    )

    private fun cancelIdleTimerLocked() {
        idleEvictionJob?.cancel()
        idleEvictionJob = null
    }

    private fun scheduleIdleTimerLocked() {
        cancelIdleTimerLocked()
        if (idleTimeoutMillis <= 0L) return
        idleEvictionJob = scope.launch {
            delay(idleTimeoutMillis)
            mutex.withLock {
                destroySessionLocked()
            }
        }
    }

    private suspend fun destroySessionLocked() {
        val session = activeSession ?: run {
            hasNavigatedPage = false
            return
        }
        activeSession = null
        hasNavigatedPage = false
        capturedDialogs.clear()
        withContext(NonCancellable + mainDispatcher) {
            session.stopLoading()
            session.loadAboutBlank()
            session.clearHistory()
            session.removeAllViews()
            session.destroy()
        }
    }

    companion object {
        private const val MAX_CAPTURED_DIALOGS = 16

        @Volatile
        private var sharedInstance: OffscreenWebViewBrowserEngine? = null

        fun shared(context: Context): OffscreenWebViewBrowserEngine {
            sharedInstance?.let { return it }
            return synchronized(this) {
                sharedInstance ?: OffscreenWebViewBrowserEngine(context.applicationContext).also {
                    sharedInstance = it
                }
            }
        }
    }
}
