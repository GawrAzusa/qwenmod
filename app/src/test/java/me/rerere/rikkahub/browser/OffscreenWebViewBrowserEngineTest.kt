package me.rerere.rikkahub.browser

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class OffscreenWebViewBrowserEngineTest {

    private data class SimulatedRoute(
        val html: String = "",
        val redirectTo: String? = null,
        val subresources: List<String> = emptyList(),
        val dialogsOnLoad: List<CapturedJsDialog> = emptyList(),
        val hangForever: Boolean = false,
    )

    /**
     * Jsoup-backed deterministic [OffscreenWebViewSession] exercising [OffscreenWebViewBrowserEngine]
     * and [BrowserScripts] contracts without Android framework mocks.
     */
    private class FakeJsoupWebViewSession(
        private val callbacks: OffscreenWebViewCallbacks,
        private val routes: MutableMap<String, SimulatedRoute>,
    ) : OffscreenWebViewSession {
        private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
        private val history = mutableListOf<String>()
        private var doc: Document? = null
        private var nextRefCounter = 1
        private var scrollY = 0
        private var maxScrollY = 2400
        private var pendingNavOutcome: NavigationOutcome? = null

        val lifecycleCalls = mutableListOf<String>()
        val interceptedAllowedSubresources = mutableListOf<String>()
        val interceptedBlockedSubresources = mutableListOf<String>()
        var destroyed = false
            private set
        var sessionClearedCount = 0
            private set

        override var currentUrl: String = ""
            private set

        override val currentTitle: String
            get() = doc?.title().orEmpty()

        override val isBroken: Boolean
            get() = destroyed

        override suspend fun navigate(url: String): NavigationOutcome {
            lifecycleCalls.add("navigate:$url")
            return loadInternal(url, pushHistory = true)
        }

        private suspend fun loadInternal(url: String, pushHistory: Boolean): NavigationOutcome {
            var target = url
            var hops = 0
            while (hops < 6) {
                val mainIntercept = callbacks.onShouldInterceptRequest(target, isForMainFrame = true)
                if (mainIntercept != null) {
                    return NavigationOutcome.Blocked(mainIntercept.reason)
                }
                val route = routes[target]
                    ?: return NavigationOutcome.Failed("HTTP 404 Not Found for $target")

                if (route.hangForever) {
                    CompletableDeferred<Unit>().await()
                }

                val redirect = route.redirectTo
                if (redirect != null) {
                    if (callbacks.onShouldOverrideUrlLoading(redirect)) {
                        return NavigationOutcome.Blocked("Redirect blocked: $redirect")
                    }
                    target = redirect
                    hops++
                    continue
                }

                for (sub in route.subresources) {
                    val blocked = callbacks.onShouldInterceptRequest(sub, isForMainFrame = false)
                    if (blocked != null) {
                        interceptedBlockedSubresources.add(sub)
                    } else {
                        interceptedAllowedSubresources.add(sub)
                    }
                }

                if (pushHistory && currentUrl.isNotBlank() && currentUrl != "about:blank" && currentUrl != target) {
                    history.add(currentUrl)
                }
                currentUrl = target
                doc = Jsoup.parse(route.html, target)
                nextRefCounter = 1
                scrollY = 0
                maxScrollY = if ((doc?.body()?.text()?.length ?: 0) > 100) 2400 else 600
                for (dialog in route.dialogsOnLoad) {
                    callbacks.onJsDialog(dialog)
                }
                return NavigationOutcome.Loaded(target)
            }
            return NavigationOutcome.Failed("Too many redirects")
        }

        override fun clearPendingNavigation() {
            pendingNavOutcome = null
        }

        fun simulatePostLoadBlock(url: String) {
            check(callbacks.onShouldOverrideUrlLoading(url))
            pendingNavOutcome = NavigationOutcome.Blocked(url)
        }

        override suspend fun awaitPendingNavigationIfAny(settleDelayMillis: Long): NavigationOutcome? {
            val outcome = pendingNavOutcome
            pendingNavOutcome = null
            return outcome
        }

        override suspend fun evaluateJs(script: String): String? {
            val activeDoc = doc ?: return null
            return when {
                "__rikkahubNextRef" in script -> evaluateSnapshotJs(activeDoc)
                "Scrolled to " in script -> evaluateScrollJs(script)
                "shouldSubmit" in script -> evaluateFillJs(activeDoc, script)
                "el.click()" in script -> evaluateClickJs(activeDoc, script)
                else -> "complete"
            }
        }

        private fun evaluateSnapshotJs(activeDoc: Document): String {
            val selector = "a[href],button,input:not([type=hidden]),textarea,select,summary,[role=button],[role=link]"
            val elements = mutableListOf<BrowserInteractiveElement>()
            val seenRefs = mutableSetOf<Int>()

            for (el in activeDoc.select(selector)) {
                if (isHiddenInDom(el)) continue
                val tag = el.normalName()
                val roleAttr = el.attr("role").lowercase()
                val kind = when {
                    tag == "a" && el.hasAttr("href") -> "link"
                    roleAttr == "link" -> "link"
                    tag == "button" || tag == "summary" || roleAttr == "button" -> "button"
                    tag == "select" -> "select"
                    tag == "textarea" -> "textarea"
                    tag == "input" -> {
                        val t = el.attr("type").ifBlank { "text" }.lowercase()
                        if (t == "hidden") null
                        else if (t in setOf("submit", "button", "reset")) "button"
                        else "input"
                    }
                    else -> null
                } ?: continue

                val existing = el.attr("data-rikkahub-ref").toIntOrNull()
                val refId = if (existing != null && existing > 0 && seenRefs.add(existing)) {
                    if (existing >= nextRefCounter) nextRefCounter = existing + 1
                    existing
                } else {
                    while (nextRefCounter in seenRefs) nextRefCounter++
                    val assigned = nextRefCounter++
                    seenRefs.add(assigned)
                    assigned
                }
                el.attr("data-rikkahub-ref", refId.toString())
                el.attr("data-ref", refId.toString())

                val inputType = if (tag == "input") el.attr("type").ifBlank { "text" }.lowercase() else null
                val value = when (kind) {
                    "input" -> if (inputType == "password") {
                        if (el.`val`().isEmpty()) "" else "••••"
                    } else {
                        el.`val`()
                    }
                    "textarea" -> el.text()
                    "select" -> el.select("option[selected]").firstOrNull()?.attr("value")
                        ?: el.select("option").firstOrNull()?.attr("value").orEmpty()
                    else -> null
                }
                val options = if (tag == "select") {
                    el.select("option").map { opt ->
                        val v = opt.attr("value")
                        val t = opt.text().trim()
                        if (v.isNotBlank() && v != t) "$v:$t" else t
                    }
                } else {
                    emptyList()
                }
                val label = el.attr("aria-label").ifBlank {
                    val id = el.id()
                    val forLabel = if (id.isNotBlank()) activeDoc.selectFirst("label[for=$id]")?.text().orEmpty() else ""
                    forLabel.ifBlank { el.text().trim() }.ifBlank { el.attr("value") }
                }
                val href = if (kind == "link") el.absUrl("href").takeIf { it.startsWith("http://") || it.startsWith("https://") } else null

                elements.add(
                    BrowserInteractiveElement(
                        ref = refId,
                        role = kind,
                        tag = tag,
                        inputType = inputType,
                        label = if (tag == "select") el.attr("aria-label").ifBlank { el.attr("name") } else label,
                        placeholder = el.attr("placeholder").takeIf { it.isNotBlank() },
                        name = el.attr("name").takeIf { it.isNotBlank() },
                        value = value,
                        href = href,
                        disabled = el.hasAttr("disabled"),
                        options = options,
                    ),
                )
            }

            val cleanBodyText = BrowserContentSanitizer.extractReadableTextFromHtml(
                html = activeDoc.outerHtml(),
                baseUri = currentUrl,
                maxChars = BrowserDefaults.MAX_SNAPSHOT_MAX_CHARS,
            )
            val rawExtracted = if (!cleanBodyText.truncated) {
                cleanBodyText.text
            } else {
                val clone = activeDoc.clone()
                clone.select("script,style,noscript,svg,canvas,template,iframe,[hidden],[aria-hidden=true]").remove()
                clone.body()?.wholeText().orEmpty()
            }

            return json.encodeToString(
                RawDomSnapshotPayload(
                    title = activeDoc.title(),
                    url = currentUrl,
                    readyState = "complete",
                    scrollY = scrollY,
                    maxScrollY = maxScrollY,
                    elements = elements,
                    text = rawExtracted,
                ),
            )
        }

        private suspend fun evaluateClickJs(activeDoc: Document, script: String): String {
            val target = resolveTarget(activeDoc, script)
                ?: return json.encodeToString(RawDomActionPayload(ok = false, error = "Target element not found"))
            if (target.hasAttr("disabled")) {
                return json.encodeToString(RawDomActionPayload(ok = false, error = "Target element is disabled"))
            }
            if (target.hasAttr("data-toggle-text")) {
                activeDoc.selectFirst("#status")?.text(target.attr("data-toggle-text"))
            }
            if (target.hasAttr("data-add-button")) {
                activeDoc.body().append("<button id='dynamic-btn'>Dynamic Action</button>")
            }
            if (target.normalName() == "a" && target.hasAttr("href")) {
                val rawHref = target.attr("href")
                val resolved = if (rawHref.contains(":")) rawHref else URI(currentUrl).resolve(rawHref).toString()
                if (callbacks.onShouldOverrideUrlLoading(resolved)) {
                    pendingNavOutcome = NavigationOutcome.Blocked("Navigation blocked by URL policy: $resolved")
                } else {
                    pendingNavOutcome = loadInternal(resolved, pushHistory = true)
                }
            }
            return json.encodeToString(
                RawDomActionPayload(
                    ok = true,
                    message = "Clicked ${target.normalName()}",
                ),
            )
        }

        private suspend fun evaluateFillJs(activeDoc: Document, script: String): String {
            val target = resolveTarget(activeDoc, script)
                ?: return json.encodeToString(RawDomActionPayload(ok = false, error = "Target element not found"))
            if (target.hasAttr("disabled") || target.hasAttr("readonly")) {
                return json.encodeToString(RawDomActionPayload(ok = false, error = "Target element is disabled or read-only"))
            }
            val valueJsonLine = script.lineSequence().first { it.trim().startsWith("var valueToSet = ") }
            val jsonLiteral = valueJsonLine.trim().removePrefix("var valueToSet = ").removeSuffix(";")
            val valueToSet = Json.parseToJsonElement(jsonLiteral).jsonPrimitive.content
            val shouldSubmit = "var shouldSubmit = true;" in script

            when (target.normalName()) {
                "input" -> target.`val`(valueToSet)
                "textarea" -> target.text(valueToSet)
                "select" -> {
                    val options = target.select("option")
                    val matched = options.firstOrNull {
                        it.attr("value").equals(valueToSet, ignoreCase = true) ||
                            it.text().trim().equals(valueToSet, ignoreCase = true)
                    } ?: return json.encodeToString(
                        RawDomActionPayload(ok = false, error = "No matching <select> option found for \"$valueToSet\""),
                    )
                    options.forEach { it.removeAttr("selected") }
                    matched.attr("selected", "selected")
                }
                else -> return json.encodeToString(
                    RawDomActionPayload(ok = false, error = "Element <${target.normalName()}> is not fillable"),
                )
            }

            if (shouldSubmit) {
                val form = target.parents().firstOrNull { it.normalName() == "form" }
                if (form != null) {
                    val actionAttr = form.attr("action").ifBlank { currentUrl }
                    val resolved = if (actionAttr.contains(":")) actionAttr else URI(currentUrl).resolve(actionAttr).toString()
                    val query = form.select("input[name],textarea[name],select[name]").joinToString("&") { field ->
                        val fName = field.attr("name")
                        val fVal = when (field.normalName()) {
                            "select" -> field.select("option[selected]").firstOrNull()?.attr("value").orEmpty()
                            "textarea" -> field.text()
                            else -> field.`val`()
                        }
                        "$fName=$fVal"
                    }
                    val submitUrl = if (query.isNotBlank()) "$resolved?$query" else resolved
                    if (callbacks.onShouldOverrideUrlLoading(submitUrl)) {
                        pendingNavOutcome = NavigationOutcome.Blocked("Navigation blocked by URL policy: $submitUrl")
                    } else {
                        pendingNavOutcome = loadInternal(submitUrl, pushHistory = true)
                    }
                }
            }

            return json.encodeToString(
                RawDomActionPayload(
                    ok = true,
                    submitted = shouldSubmit,
                    message = "Filled ${target.normalName()}" + if (shouldSubmit) " and submitted" else "",
                ),
            )
        }

        private fun evaluateScrollJs(script: String): String {
            val dirLine = script.lineSequence().first { it.trim().startsWith("var dir = ") }
            val dir = Json.parseToJsonElement(
                dirLine.trim().removePrefix("var dir = ").removeSuffix(";"),
            ).jsonPrimitive.content
            val deltaLine = script.lineSequence().first { it.trim().startsWith("var explicitDelta = ") }
            val deltaRaw = deltaLine.trim().removePrefix("var explicitDelta = ").removeSuffix(";")
            val explicitDelta = if (deltaRaw == "null") null else deltaRaw.toInt()
            val defaultStep = 640

            scrollY = when (dir) {
                "top" -> 0
                "bottom" -> maxScrollY
                "up" -> (scrollY - kotlin.math.abs(explicitDelta ?: defaultStep)).coerceIn(0, maxScrollY)
                "down" -> (scrollY + kotlin.math.abs(explicitDelta ?: defaultStep)).coerceIn(0, maxScrollY)
                else -> (scrollY + (explicitDelta ?: defaultStep)).coerceIn(0, maxScrollY)
            }
            return json.encodeToString(
                RawDomActionPayload(
                    ok = true,
                    scrollY = scrollY,
                    maxScrollY = maxScrollY,
                    message = "Scrolled to $scrollY/$maxScrollY",
                ),
            )
        }

        private fun resolveTarget(activeDoc: Document, script: String): Element? {
            val refRegex = Regex("data-rikkahub-ref=\"(\\d+)\"")
            val refMatch = refRegex.find(script)
            if (refMatch != null) {
                val refId = refMatch.groupValues[1]
                return activeDoc.selectFirst("[data-rikkahub-ref=$refId], [data-ref=$refId]")
            }
            val selLine = script.lineSequence().firstOrNull { it.trim().startsWith("var selStr = ") } ?: return null
            val selJson = selLine.trim().removePrefix("var selStr = ").removeSuffix(";")
            val selector = Json.parseToJsonElement(selJson).jsonPrimitive.content
            return runCatching { activeDoc.selectFirst(selector) }.getOrNull()
        }

        private fun isHiddenInDom(el: Element): Boolean {
            var cur: Element? = el
            while (cur != null) {
                if (cur.hasAttr("hidden") || cur.attr("aria-hidden") == "true") return true
                if (BrowserContentSanitizer.isInlineStyleHidden(cur.attr("style"))) return true
                cur = cur.parent()
            }
            return false
        }

        override fun canGoBack(): Boolean = history.isNotEmpty()

        override suspend fun goBack(): NavigationOutcome {
            check(pendingNavOutcome == null) { "Back inherited an earlier navigation" }
            if (history.isEmpty()) {
                return NavigationOutcome.Failed("Cannot go back: no previous page in browser history")
            }
            val prev = history.removeAt(history.lastIndex)
            return loadInternal(prev, pushHistory = false)
        }

        override suspend fun clearSessionData() {
            sessionClearedCount++
            lifecycleCalls.add("clearSessionData")
            history.clear()
            doc = null
            currentUrl = "about:blank"
            scrollY = 0
        }

        override fun stopLoading() {
            lifecycleCalls.add("stopLoading")
        }

        override fun loadAboutBlank() {
            lifecycleCalls.add("loadAboutBlank")
            currentUrl = "about:blank"
        }

        override fun clearHistory() {
            lifecycleCalls.add("clearHistory")
            history.clear()
        }

        override fun removeAllViews() {
            lifecycleCalls.add("removeAllViews")
        }

        override fun destroy() {
            lifecycleCalls.add("destroy")
            destroyed = true
        }
    }

    private fun publicDns(vararg hosts: String): BrowserDnsResolver {
        val allowedSet = hosts.map { it.lowercase() }.toSet()
        val publicIp = InetAddress.getByName("93.184.216.34")
        return BrowserDnsResolver { host ->
            if (host.lowercase() in allowedSet) {
                listOf(publicIp)
            } else {
                throw UnknownHostException("Unknown host: $host")
            }
        }
    }

    @Test
    fun fullActionFlowOpenSnapshotStableRefsClickFillSubmitScrollBackClearAndClose() = runTest {
        val mainDispatcher = StandardTestDispatcher(testScheduler)
        val routes = mutableMapOf(
            "https://shop.example.com/" to SimulatedRoute(
                html = """
                    <html>
                    <head>
                        <title>Example Shop</title>
                        <style>.hidden { display: none; }</style>
                        <script>window.__secret = "noise_must_not_appear";</script>
                    </head>
                    <body>
                        <h1>Welcome to Example Shop</h1>
                        <p id="status">Ready to browse</p>
                        <div hidden>Hidden promo banner</div>
                        <div style="display: none">Inline hidden debug</div>
                        <p>Inline blob: data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==</p>
                        <a href="https://shop.example.com/about">About Us</a>
                        <button id="toggle-btn" data-toggle-text="Filter Applied" data-add-button="true">Apply Filter</button>
                        <form action="https://shop.example.com/search">
                            <label for="q-input">Search Query</label>
                            <input id="q-input" name="q" type="text" placeholder="Search products" value="" />
                            <input id="pw-input" name="secret" type="password" value="hunter2" />
                            <select name="category" aria-label="Category">
                                <option value="all" selected>All</option>
                                <option value="books">Books</option>
                                <option value="gear">Gear</option>
                            </select>
                            <textarea name="note" placeholder="Order note"></textarea>
                        </form>
                    </body>
                    </html>
                """.trimIndent(),
                subresources = listOf(
                    "https://cdn.example.com/bundle.js",
                    "http://169.254.169.254/latest/meta-data/",
                ),
                dialogsOnLoad = listOf(
                    CapturedJsDialog("alert", "Cookie notice dismissed", "https://shop.example.com/"),
                ),
            ),
            "https://shop.example.com/about" to SimulatedRoute(
                html = """
                    <html><head><title>About Shop</title></head>
                    <body><h1>About Page</h1><p>Company story details.</p></body></html>
                """.trimIndent(),
            ),
            "https://shop.example.com/search?q=kotlin+coroutines&secret=hunter2&category=books&note=fast+ship" to SimulatedRoute(
                html = """
                    <html><head><title>Search Results</title></head>
                    <body><h1>Results for kotlin coroutines in Books</h1></body></html>
                """.trimIndent(),
            ),
        )

        val createdSessions = mutableListOf<FakeJsoupWebViewSession>()
        var persistentClearCount = 0
        val engine = OffscreenWebViewBrowserEngine(
            sessionFactory = { callbacks ->
                FakeJsoupWebViewSession(callbacks, routes).also { createdSessions.add(it) }
            },
            persistentDataCleaner = { persistentClearCount++ },
            urlPolicy = BrowserUrlPolicy(publicDns("shop.example.com", "cdn.example.com")),
            mainDispatcher = mainDispatcher,
            ioDispatcher = mainDispatcher,
            scope = backgroundScope,
            settleDelayMillis = 0L,
        )

        // 1. OPEN
        val openRes = engine.execute(BrowserRequest(action = BrowserAction.OPEN, url = "https://shop.example.com/"))
        assertTrue("Expected open to succeed: ${openRes.error}", openRes.ok)
        val snap1 = openRes.snapshot!!
        assertEquals("Example Shop", snap1.title)
        assertEquals("https://shop.example.com/", snap1.url)
        assertEquals(0, snap1.scrollY)
        assertEquals(1, snap1.capturedDialogs.size)
        assertEquals("alert", snap1.capturedDialogs.single().type)
        // Noise stripped
        assertFalse(snap1.content.contains("noise_must_not_appear"))
        assertFalse(snap1.content.contains("Hidden promo banner"))
        assertFalse(snap1.content.contains("Inline hidden debug"))
        assertTrue(snap1.content.contains("[data-uri]"))
        // Subresource SSRF enforced without killing main page
        assertEquals(1, engine.blockedSubresourceCount)
        assertEquals(listOf("https://cdn.example.com/bundle.js"), createdSessions.single().interceptedAllowedSubresources)
        assertEquals(listOf("http://169.254.169.254/latest/meta-data/"), createdSessions.single().interceptedBlockedSubresources)
        // Password masked in interactive elements
        val pwElement = snap1.elements.first { it.name == "secret" }
        assertEquals("••••", pwElement.value)

        // 2. CLICK in-page button by ref -> mutates DOM & appends new dynamic button while keeping existing data-ref stable
        val toggleRef = snap1.elements.first { it.label == "Apply Filter" }.ref
        val searchInputRef = snap1.elements.first { it.name == "q" }.ref
        val clickRes = engine.execute(BrowserRequest(action = BrowserAction.CLICK, ref = toggleRef))
        assertTrue(clickRes.ok)
        assertTrue(clickRes.snapshot!!.content.contains("Filter Applied"))
        // Existing elements keep their exact same ref numbers across snapshots!
        assertEquals(searchInputRef, clickRes.snapshot!!.elements.first { it.name == "q" }.ref)
        assertTrue(clickRes.snapshot!!.elements.any { it.label == "Dynamic Action" })

        // 3. SCROLL down, bottom, up, top, and deltaY
        val scrollDown = engine.execute(BrowserRequest(action = BrowserAction.SCROLL, direction = BrowserScrollDirection.DOWN))
        assertTrue(scrollDown.ok)
        assertEquals(640, scrollDown.snapshot!!.scrollY)

        val scrollDelta = engine.execute(BrowserRequest(action = BrowserAction.SCROLL, deltaY = 360))
        assertTrue(scrollDelta.ok)
        assertEquals(1000, scrollDelta.snapshot!!.scrollY)

        val scrollBottom = engine.execute(BrowserRequest(action = BrowserAction.SCROLL, direction = BrowserScrollDirection.BOTTOM))
        assertEquals(2400, scrollBottom.snapshot!!.scrollY)

        val scrollUp = engine.execute(BrowserRequest(action = BrowserAction.SCROLL, direction = BrowserScrollDirection.UP, deltaY = 400))
        assertEquals(2000, scrollUp.snapshot!!.scrollY)

        val scrollTop = engine.execute(BrowserRequest(action = BrowserAction.SCROLL, direction = BrowserScrollDirection.TOP))
        assertEquals(0, scrollTop.snapshot!!.scrollY)

        // 4. FILL select, textarea (by CSS selector), and search input (by ref with submit=true)
        val selectRef = snap1.elements.first { it.tag == "select" }.ref
        val fillSelect = engine.execute(BrowserRequest(action = BrowserAction.FILL, ref = selectRef, text = "Books"))
        assertTrue("Select fill failed: ${fillSelect.error}", fillSelect.ok)

        val fillNote = engine.execute(
            BrowserRequest(action = BrowserAction.FILL, selector = "textarea[name=note]", text = "fast+ship"),
        )
        assertTrue("Textarea fill failed: ${fillNote.error}", fillNote.ok)

        val fillAndSubmit = engine.execute(
            BrowserRequest(
                action = BrowserAction.FILL,
                ref = searchInputRef,
                text = "kotlin+coroutines",
                submit = true,
            ),
        )
        assertTrue("Form submit failed: ${fillAndSubmit.error}", fillAndSubmit.ok)
        assertEquals("Search Results", fillAndSubmit.snapshot!!.title)
        assertTrue(fillAndSubmit.snapshot!!.content.contains("Results for kotlin coroutines in Books"))

        // 5. BACK returns to shop home page; second BACK fails gracefully when history is empty
        val backRes = engine.execute(BrowserRequest(action = BrowserAction.BACK))
        assertTrue(backRes.ok)
        assertEquals("https://shop.example.com/", backRes.snapshot!!.url)

        val emptyBack = engine.execute(BrowserRequest(action = BrowserAction.BACK))
        assertFalse(emptyBack.ok)
        assertTrue(emptyBack.error!!.contains("no previous page", ignoreCase = true))

        // 6. CLICK link by CSS selector -> navigates to /about
        val navLinkClick = engine.execute(BrowserRequest(action = BrowserAction.CLICK, selector = "a[href*='about']"))
        assertTrue(navLinkClick.ok)
        assertEquals("https://shop.example.com/about", navLinkClick.snapshot!!.url)

        // 7. SNAPSHOT directly
        val directSnap = engine.execute(BrowserRequest(action = BrowserAction.SNAPSHOT))
        assertTrue(directSnap.ok)
        assertEquals("About Shop", directSnap.snapshot!!.title)

        // 8. CLEAR_DATA clears cookies/storage/cache and resets active page
        val clearRes = engine.execute(BrowserRequest(action = BrowserAction.CLEAR_DATA))
        assertTrue(clearRes.ok)
        assertEquals(1, createdSessions.single().sessionClearedCount)
        assertEquals(1, persistentClearCount)
        val snapAfterClear = engine.execute(BrowserRequest(action = BrowserAction.SNAPSHOT))
        assertFalse("Snapshot after clear_data should require open first", snapAfterClear.ok)

        // 9. CLOSE destroys offscreen WebView session with strict teardown order
        val closeRes = engine.execute(BrowserRequest(action = BrowserAction.CLOSE))
        assertTrue(closeRes.ok)
        assertFalse(engine.hasActiveSession)
        val session = createdSessions.single()
        assertTrue(session.destroyed)
        assertEquals(
            listOf("stopLoading", "loadAboutBlank", "clearHistory", "removeAllViews", "destroy"),
            session.lifecycleCalls.takeLast(5),
        )
    }

    @Test
    fun postLoadIntentBlockDoesNotLeakIntoFillClickOrBack() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        val home = "https://public.example.com/home"
        val form = "https://public.example.com/form"
        val routes = mutableMapOf(
            home to SimulatedRoute(html = "<p>Home</p>"),
            form to SimulatedRoute(html = "<input id='q'><button id='ok'>OK</button>"),
        )
        lateinit var session: FakeJsoupWebViewSession
        val engine = OffscreenWebViewBrowserEngine(
            sessionFactory = { FakeJsoupWebViewSession(it, routes).also { created -> session = created } },
            persistentDataCleaner = {},
            urlPolicy = BrowserUrlPolicy(dnsResolver = publicDns("public.example.com")),
            mainDispatcher = main,
            ioDispatcher = main,
            scope = backgroundScope,
            settleDelayMillis = 0L,
        )
        assertTrue(engine.execute(BrowserRequest(action = BrowserAction.OPEN, url = home)).ok)
        assertTrue(engine.execute(BrowserRequest(action = BrowserAction.OPEN, url = form)).ok)
        for (request in listOf(
            BrowserRequest(action = BrowserAction.FILL, selector = "#q", text = "hello"),
            BrowserRequest(action = BrowserAction.CLICK, selector = "#ok"),
            BrowserRequest(action = BrowserAction.BACK),
        )) {
            launch(main) { session.simulatePostLoadBlock("intent://late") }.join()
            val result = engine.execute(request)
            assertTrue("${request.action}: ${result.error}", result.ok)
        }
        assertEquals(home, session.currentUrl)
        engine.close()
    }

    @Test
    fun blocksSsrfRedirectsClickedInternalLinksAndDnsRebinding() = runTest {
        val mainDispatcher = StandardTestDispatcher(testScheduler)
        val interceptRebindCounter = AtomicInteger(0)
        val landedRebindCounter = AtomicInteger(0)
        val routes = mutableMapOf(
            "https://public.example.com/redirect-local" to SimulatedRoute(
                redirectTo = "http://127.0.0.1:8080/admin",
            ),
            "https://public.example.com/redirect-file" to SimulatedRoute(
                redirectTo = "file:///data/data/me.rerere.rikkahub/shared_prefs/secrets.xml",
            ),
            "https://public.example.com/page-with-bad-links" to SimulatedRoute(
                html = """
                    <html><head><title>Links</title></head><body>
                        <a id="ssrf-link" href="http://192.168.1.1/router">Router Admin</a>
                        <a id="intent-link" href="intent://evil#Intent;scheme=http;end">Intent Attack</a>
                    </body></html>
                """.trimIndent(),
            ),
            "https://rebind-intercept.example.com/landing" to SimulatedRoute(
                html = "<html><head><title>Intercept Secret</title></head><body>Internal Secret</body></html>",
            ),
            "https://rebind.example.com/landing" to SimulatedRoute(
                html = "<html><head><title>Rebound Secret</title></head><body>Internal Secret</body></html>",
            ),
        )

        val policy = BrowserUrlPolicy(
            dnsResolver = BrowserDnsResolver { host ->
                when (host) {
                    "public.example.com" -> listOf(InetAddress.getByName("93.184.216.34"))
                    "rebind-intercept.example.com" -> {
                        // Lookup 0 (pre-open) -> public IP; Lookup 1 (shouldInterceptRequest) -> private IP
                        if (interceptRebindCounter.getAndIncrement() == 0) {
                            listOf(InetAddress.getByName("93.184.216.34"))
                        } else {
                            listOf(InetAddress.getByName("10.0.0.42"))
                        }
                    }
                    "rebind.example.com" -> {
                        // Lookups 0 & 1 (pre-open + shouldInterceptRequest) -> public IP; Lookup 2 (landed URL check) -> private IP
                        if (landedRebindCounter.getAndIncrement() < 2) {
                            listOf(InetAddress.getByName("93.184.216.34"))
                        } else {
                            listOf(InetAddress.getByName("10.0.0.42"))
                        }
                    }
                    else -> throw UnknownHostException(host)
                }
            },
        )

        val engine = OffscreenWebViewBrowserEngine(
            sessionFactory = { callbacks -> FakeJsoupWebViewSession(callbacks, routes) },
            persistentDataCleaner = {},
            urlPolicy = policy,
            mainDispatcher = mainDispatcher,
            ioDispatcher = mainDispatcher,
            scope = backgroundScope,
            settleDelayMillis = 0L,
        )

        // Direct private URL blocked before creating WebView session
        val directBlocked = engine.execute(BrowserRequest(action = BrowserAction.OPEN, url = "http://10.0.0.1/"))
        assertFalse(directBlocked.ok)
        assertFalse("Session must not even be allocated when initial URL is blocked", engine.hasActiveSession)

        // 302 redirect to localhost blocked
        val redirectLocal = engine.execute(
            BrowserRequest(action = BrowserAction.OPEN, url = "https://public.example.com/redirect-local"),
        )
        assertFalse(redirectLocal.ok)
        assertTrue(redirectLocal.error!!.contains("Blocked", ignoreCase = true))

        // 302 redirect to file:// blocked
        val redirectFile = engine.execute(
            BrowserRequest(action = BrowserAction.OPEN, url = "https://public.example.com/redirect-file"),
        )
        assertFalse(redirectFile.ok)
        assertTrue(redirectFile.error!!.contains("Blocked", ignoreCase = true))

        // Clicking an in-page link pointing to RFC1918 or intent:// is blocked
        val openLinks = engine.execute(
            BrowserRequest(action = BrowserAction.OPEN, url = "https://public.example.com/page-with-bad-links"),
        )
        assertTrue(openLinks.ok)

        val clickPrivate = engine.execute(BrowserRequest(action = BrowserAction.CLICK, selector = "#ssrf-link"))
        assertFalse(clickPrivate.ok)
        assertTrue(clickPrivate.error!!.contains("Blocked", ignoreCase = true))

        val clickIntent = engine.execute(BrowserRequest(action = BrowserAction.CLICK, selector = "#intent-link"))
        assertFalse(clickIntent.ok)
        assertTrue(clickIntent.error!!.contains("Blocked", ignoreCase = true))

        // DNS rebinding caught at shouldInterceptRequest before response load
        val interceptRebind = engine.execute(
            BrowserRequest(action = BrowserAction.OPEN, url = "https://rebind-intercept.example.com/landing"),
        )
        assertFalse(interceptRebind.ok)
        assertTrue(interceptRebind.error!!.contains("Blocked", ignoreCase = true))
        assertNull(interceptRebind.snapshot)

        // DNS rebinding between request interception and landed page verification is caught and wiped!
        val dnsRebind = engine.execute(
            BrowserRequest(action = BrowserAction.OPEN, url = "https://rebind.example.com/landing"),
        )
        assertFalse(dnsRebind.ok)
        assertTrue(dnsRebind.error!!.contains("Blocked landed URL", ignoreCase = true))
        assertNull(dnsRebind.snapshot)

        engine.close()
    }

    @Test
    fun enforcesSnapshotTruncationDefault16kAndMax28kBounds() = runTest {
        val mainDispatcher = StandardTestDispatcher(testScheduler)
        val hugeParagraph = "A".repeat(35_000)
        val routes = mutableMapOf(
            "https://docs.example.com/huge" to SimulatedRoute(
                html = "<html><head><title>Huge Doc</title></head><body><p>$hugeParagraph</p></body></html>",
            ),
        )
        val engine = OffscreenWebViewBrowserEngine(
            sessionFactory = { callbacks -> FakeJsoupWebViewSession(callbacks, routes) },
            persistentDataCleaner = {},
            urlPolicy = BrowserUrlPolicy(publicDns("docs.example.com")),
            mainDispatcher = mainDispatcher,
            ioDispatcher = mainDispatcher,
            scope = backgroundScope,
            settleDelayMillis = 0L,
        )

        // Default maxChars = 16,000
        val defaultOpen = engine.execute(BrowserRequest(action = BrowserAction.OPEN, url = "https://docs.example.com/huge"))
        assertTrue(defaultOpen.ok)
        val defaultSnap = defaultOpen.snapshot!!
        assertTrue(defaultSnap.contentTruncated)
        assertEquals(35_000, defaultSnap.originalContentLength)
        assertTrue(
            "Default snapshot content length ${defaultSnap.content.length} must be <= 16000",
            defaultSnap.content.length <= BrowserDefaults.DEFAULT_SNAPSHOT_MAX_CHARS,
        )
        assertTrue(defaultSnap.content.endsWith("...[truncated]"))

        // Requesting maxChars = 99_999 must clamp to hard ceiling 28,000
        val cappedSnapRes = engine.execute(BrowserRequest(action = BrowserAction.SNAPSHOT, maxChars = 99_999))
        assertTrue(cappedSnapRes.ok)
        val cappedSnap = cappedSnapRes.snapshot!!
        assertTrue(cappedSnap.contentTruncated)
        assertTrue(
            "Capped snapshot content length ${cappedSnap.content.length} must be <= 28000",
            cappedSnap.content.length <= BrowserDefaults.MAX_SNAPSHOT_MAX_CHARS,
        )
        assertTrue(cappedSnap.content.length > BrowserDefaults.DEFAULT_SNAPSHOT_MAX_CHARS)

        engine.close()
    }

    @Test
    fun recoversFromStepTimeoutAndEvictsSessionAfterIdleTimeout() = runTest {
        val mainDispatcher = StandardTestDispatcher(testScheduler)
        val routes = mutableMapOf(
            "https://fast.example.com/" to SimulatedRoute(
                html = "<html><head><title>Fast Page</title></head><body><p>Loaded quickly</p></body></html>",
            ),
            "https://hang.example.com/" to SimulatedRoute(
                hangForever = true,
            ),
        )
        val createdSessions = mutableListOf<FakeJsoupWebViewSession>()
        val engine = OffscreenWebViewBrowserEngine(
            sessionFactory = { callbacks ->
                FakeJsoupWebViewSession(callbacks, routes).also { createdSessions.add(it) }
            },
            persistentDataCleaner = {},
            urlPolicy = BrowserUrlPolicy(publicDns("fast.example.com", "hang.example.com")),
            mainDispatcher = mainDispatcher,
            ioDispatcher = mainDispatcher,
            scope = backgroundScope,
            idleTimeoutMillis = BrowserDefaults.DEFAULT_IDLE_TIMEOUT_MS,
            settleDelayMillis = 0L,
        )

        // Check BrowserRequest timeout clamping (default 15s, max 30s)
        assertEquals(15_000L, BrowserRequest(action = BrowserAction.OPEN).effectiveTimeoutMillis())
        assertEquals(30_000L, BrowserRequest(action = BrowserAction.OPEN, timeoutMillis = 120_000L).effectiveTimeoutMillis())

        // 1. Hung navigation times out cleanly and calls stopLoading() for recovery
        val timedOut = engine.execute(
            BrowserRequest(
                action = BrowserAction.OPEN,
                url = "https://hang.example.com/",
                timeoutMillis = 5_000L,
            ),
        )
        assertFalse(timedOut.ok)
        assertTrue(timedOut.error!!.contains("timed out after 5000ms"))
        assertTrue(createdSessions.single().lifecycleCalls.contains("stopLoading"))

        // 2. Engine recovers immediately for subsequent navigation without deadlock
        val recovered = engine.execute(
            BrowserRequest(
                action = BrowserAction.OPEN,
                url = "https://fast.example.com/",
            ),
        )
        assertTrue("Expected recovery navigation to succeed: ${recovered.error}", recovered.ok)
        assertEquals("Fast Page", recovered.snapshot!!.title)
        assertTrue(engine.hasActiveSession)

        // 3. Before 3-minute idle timeout expires, session remains alive
        advanceTimeBy(BrowserDefaults.DEFAULT_IDLE_TIMEOUT_MS - 1_000L)
        runCurrent()
        assertTrue("Session should still be active before idle deadline", engine.hasActiveSession)
        assertFalse(createdSessions.single().destroyed)

        // 4. At 3-minute idle timeout, session is automatically evicted & torn down in strict sequence
        advanceTimeBy(2_000L)
        runCurrent()
        assertFalse("Session must be evicted after 3 minutes of inactivity", engine.hasActiveSession)
        val firstSession = createdSessions.single()
        assertTrue(firstSession.destroyed)
        assertEquals(
            listOf("stopLoading", "loadAboutBlank", "clearHistory", "removeAllViews", "destroy"),
            firstSession.lifecycleCalls.takeLast(5),
        )

        // 5. Subsequent open allocates a brand-new WebView session cleanly
        val reopened = engine.execute(BrowserRequest(action = BrowserAction.OPEN, url = "https://fast.example.com/"))
        assertTrue(reopened.ok)
        assertEquals(2, createdSessions.size)
        assertNotNull(reopened.snapshot)

        engine.close()
    }

    @Test
    fun decodesEvaluateJavascriptReturnStringsCorrectly() {
        assertNull(BrowserScripts.decodeEvaluateJavascriptResult(null))
        assertNull(BrowserScripts.decodeEvaluateJavascriptResult("null"))
        assertNull(BrowserScripts.decodeEvaluateJavascriptResult("undefined"))
        assertEquals("complete", BrowserScripts.decodeEvaluateJavascriptResult("\"complete\""))
        assertEquals(
            "{\"ok\":true,\"message\":\"Clicked \\\"Run\\\"\"}",
            BrowserScripts.decodeEvaluateJavascriptResult("\"{\\\"ok\\\":true,\\\"message\\\":\\\"Clicked \\\\\\\"Run\\\\\\\"\\\"}\""),
        )
    }
}
