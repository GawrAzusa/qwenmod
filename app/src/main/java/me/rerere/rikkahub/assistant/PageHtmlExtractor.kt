package me.rerere.rikkahub.assistant

import android.accessibilityservice.AccessibilityService
import android.app.assist.AssistStructure
import android.os.Build
import android.text.InputType
import android.text.Spanned
import android.text.style.URLSpan
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.safety.Cleaner
import org.jsoup.safety.Safelist
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/** A bounded, detached snapshot. Never keep accessibility node handles during HTTP or file I/O. */
internal data class PageNode(
    val tag: String = "div",
    val text: String = "",
    val attributes: Map<String, String> = emptyMap(),
    val idEntry: String? = null,
    val domain: String? = null,
    val scheme: String? = null,
    val children: List<PageNode> = emptyList(),
)

internal data class PageTree(val root: PageNode, val packageName: String?, val title: String? = null)

internal data class QuickPageContext(
    val url: String?,
    val title: String?,
    val text: String,
    val root: PageNode,
) {
    val summaryContext: String get() = listOfNotNull(url, title, text.ifBlank { null }).distinct().joinToString("\n")
}

internal object PageHtmlExtractor {
    private const val MAX_HTML = 28_000
    private const val MAX_BYTES = 1_500_000L
    private val addressBars = setOf(
        "url_bar", "url_field", "url_bar_text", "location_bar_edit_text", "mozac_browser_toolbar_url_view",
        "mozac_browser_toolbar_edit_url_view", "address_bar", "toolbar_url_view", "omnibox_text_field",
    )
    private val headings = setOf("title", "h1", "main")
    private val sensitiveTypes = setOf("hidden", "password")
    private val whitespace = Regex("\\s+")
    private val inlineData = Regex("""(?i)data:[\w.+/-]+(?:;[\w=.+-]+)*,[^\s<>\"']*""")
    private val blockedTags = setOf("script", "style", "noscript", "svg", "canvas", "template", "iframe", "object")
    private val tags = ("main article section header footer aside nav div span p h1 h2 h3 h4 h5 h6 a " +
        "table thead tbody tfoot tr th td caption form label input textarea button select option fieldset legend " +
        "ul ol li dl dt dd code pre blockquote b strong em i s small br hr img figure figcaption time details summary").split(' ')
    private val attrs = setOf("href", "title", "alt", "role", "aria-label", "name", "type", "placeholder", "colspan", "rowspan")
    private val cleaner = Cleaner(
        Safelist().addTags(*tags.toTypedArray())
            .addAttributes(":all", "title", "role", "aria-label")
            .addAttributes("a", "href").addProtocols("a", "href", "http", "https")
            .addAttributes("input", "name", "type", "placeholder")
            .addAttributes("button", "name", "type").addAttributes("img", "alt")
            .addAttributes("td", "colspan", "rowspan").addAttributes("th", "colspan", "rowspan"),
    )

    fun normalizeUrl(value: String?, scheme: String? = null): String? {
        val raw = value?.trim()?.takeIf { it.length in 1..4096 && it.none(Char::isWhitespace) } ?: return null
        if ('\\' in raw || raw.startsWith('/') || '…' in raw) return null
        val candidate = if ("://" in raw) raw else "${scheme ?: "https"}://$raw"
        val url = candidate.toHttpUrlOrNull() ?: return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        if ('.' !in url.host && ':' !in url.host && url.host != "localhost") return null
        return url.toString()
    }

    private fun PageNode.walk(): Sequence<PageNode> = sequence {
        yield(this@walk)
        for (child in children) yieldAll(child.walk())
    }

    private fun PageTree.context(): QuickPageContext {
        val nodes = root.walk().toList()
        val url = nodes.firstNotNullOfOrNull { if (it.idEntry in addressBars) normalizeUrl(it.text) else null }
            ?: nodes.firstNotNullOfOrNull { normalizeUrl(it.domain, it.scheme) }
        val heading = nodes.firstOrNull { it.tag in headings && it.text.isNotBlank() }
            ?.text?.take(240) ?: title?.takeIf { it.isNotBlank() }?.take(240)
        val text = nodes.asSequence().filterNot { it.idEntry in addressBars }.map { it.text.trim() }
            .filter { it.isNotEmpty() }.distinct().joinToString("\n").take(6000)
        return QuickPageContext(url, heading, text, root)
    }

    /** Prefer the live window after navigation. A wake-time structure may refer to a different app or page. */
    fun extractQuickPageContext(assist: PageTree?, live: PageTree?): QuickPageContext? {
        val current = live?.context() ?: return assist?.context()
        if (assist == null || assist.packageName != live.packageName) return current
        val wake = assist.context()
        if (current.url != null && wake.url != null && wake.url != current.url) return current
        val samePage = current.url != null && current.url == wake.url ||
            current.text.lineSequence().any { it.length >= 8 && it in wake.text }
        if (!samePage) return current
        // Keep the WebView HTML tags if they still describe the visible text. After a scroll, prefer live nodes.
        val useAssistDom = wake.text.isNotBlank() && current.text in wake.text &&
            (current.text.isBlank() || wake.root.walk().any { it.tag == "article" || it.attributes.containsKey("href") })
        return current.copy(
            url = current.url ?: wake.url,
            title = current.title ?: wake.title,
            root = if (useAssistDom) wake.root else current.root,
            text = current.text.ifBlank { wake.text },
        )
    }

    private fun role(className: CharSequence?, heading: Boolean = false): String {
        val name = className.toString().substringAfterLast('.')
        return when {
            heading -> "h2"
            name.endsWith("WebView") -> "main"
            name.endsWith("Button") -> "button"
            name.endsWith("EditText") -> "input"
            name.endsWith("TextView") -> "p"
            name.endsWith("ImageView") -> "img"
            name.endsWith("ListView") || name.endsWith("RecyclerView") -> "ul"
            else -> "div"
        }
    }

    private fun password(type: Int): Boolean {
        val variation = type and InputType.TYPE_MASK_VARIATION
        return when (type and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD || variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }

    private class TreeBudget {
        private var remaining = 800
        private val deadline = System.nanoTime() + 650_000_000L
        fun available(depth: Int) = depth <= 40 && remaining-- > 0 && System.nanoTime() < deadline
    }

    suspend fun assistTree(structure: AssistStructure): PageTree? = withContext(Dispatchers.Default) {
        val budget = TreeBudget()
        fun read(node: AssistStructure.ViewNode, depth: Int): PageNode? {
            if (node.isAssistBlocked || node.visibility != View.VISIBLE || password(node.inputType)) return null
            val info = node.htmlInfo
            val tag = info?.tag?.lowercase() ?: role(node.className)
            val attributes = info?.attributes.orEmpty().filter { it.first in attrs }
                .associate { it.first to it.second.take(1024) }
            if (tag in blockedTags || attributes["type"]?.lowercase() in sensitiveTypes) return null
            val editable = tag == "input" || tag == "textarea" || node.inputType != 0
            val label = if (editable && node.idEntry !in addressBars) null else node.text ?: node.contentDescription
            return PageNode(
                tag, label?.take(4096)?.toString().orEmpty(), attributes, node.idEntry, node.webDomain,
                if (Build.VERSION.SDK_INT >= 28) node.webScheme else null,
                children = buildList {
                    for (i in 0 until node.childCount) {
                        if (!budget.available(depth + 1)) break
                        read(node.getChildAt(i), depth + 1)?.let(::add)
                    }
                },
            )
        }
        for (i in 0 until structure.windowNodeCount) {
            val window = structure.getWindowNodeAt(i)
            val root = read(window.rootViewNode, 0) ?: continue
            // Window titles are often only a component name. They alone are not readable content.
            if (root.walk().any { it.text.isNotBlank() || it.domain != null || it.attributes.isNotEmpty() }) {
                return@withContext PageTree(root, structure.activityComponent?.packageName, window.title?.toString())
            }
        }
        null
    }

    @Suppress("DEPRECATION") // recycle still matters before Android 13
    suspend fun accessibilityTree(service: AccessibilityService): PageTree? = withContext(Dispatchers.IO) {
        val budget = TreeBudget()
        fun read(node: AccessibilityNodeInfo, depth: Int): PageNode? {
            if (node.isPassword || password(node.inputType)) return null
            val id = node.viewIdResourceName?.substringAfterLast('/')
            val visible = node.isVisibleToUser && (!node.isEditable || id in addressBars)
            val text = if (visible) node.text ?: node.contentDescription else null
            val link = (text as? Spanned)?.getSpans(0, text.length, URLSpan::class.java)?.firstOrNull()?.url
            val tag = if (link != null) "a" else role(node.className, Build.VERSION.SDK_INT >= 28 && node.isHeading)
            val children = buildList {
                for (i in 0 until node.childCount) {
                    if (!budget.available(depth + 1)) break
                    val child = node.getChild(i) ?: continue
                    try {
                        read(child, depth + 1)?.let(::add)
                    } finally {
                        child.recycle()
                    }
                }
            }
            if (text.isNullOrBlank() && children.isEmpty()) return null
            return PageNode(
                tag, text?.take(4096)?.toString().orEmpty(), link?.let { mapOf("href" to it) }.orEmpty(), id,
                children = children,
            )
        }
        val windows = service.windows
        try {
            val application = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                .sortedByDescending { it.isActive || it.isFocused }
            var foreground: AccessibilityNodeInfo? = null
            for (window in application) {
                // Do not look through a protected or inaccessible foreground window into a background app.
                val node = window.root ?: return@withContext PageTree(PageNode(), null)
                if (node.packageName != service.packageName) {
                    foreground = node
                    break
                }
                node.recycle()
            }
            val root = foreground ?: service.rootInActiveWindow ?: return@withContext null
            try {
                if (root.packageName == service.packageName) return@withContext null
                PageTree(read(root, 0) ?: PageNode(), root.packageName?.toString())
            } finally {
                root.recycle()
            }
        } finally {
            windows.forEach { it.recycle() }
        }
    }

    private fun truncate(html: String, maxChars: Int): String {
        if (html.length <= maxChars) return html
        val suffix = "\n[HTML 已截断，共 ${html.length} 字符]"
        val prefix = html.take((maxChars - suffix.length).coerceAtLeast(0))
        val cut = prefix.lastIndexOf('<').takeIf { it > prefix.lastIndexOf('>') } ?: prefix.length
        return prefix.take(cut).trimEnd().dropLastWhile(Char::isHighSurrogate) + suffix.take(maxChars)
    }

    fun sanitizeHtmlForPrompt(rawHtml: String, url: String, maxChars: Int = MAX_HTML): String {
        val doc = Jsoup.parse(rawHtml, url)
        doc.select(blockedTags.joinToString(",") + ",[hidden],input[type=hidden],textarea").remove()
        val clean = cleaner.clean(doc)
        clean.outputSettings().prettyPrint(false)
        val title = doc.title()
        if (title.isNotBlank()) clean.title(title)
        doc.selectFirst("meta[name=description]")?.attr("content")?.takeIf { it.isNotBlank() }?.let {
            clean.head().appendElement("meta").attr("name", "description").attr("content", it)
        }
        val html = (clean.head().html() + clean.body().html()).replace(inlineData, "")
            .replace(whitespace, " ").trim()
        return truncate(html, maxChars)
    }

    fun serializeStructureToHtml(root: PageNode, url: String = "", maxChars: Int = MAX_HTML): String {
        val body = Element("body")
        fun add(node: PageNode, parent: Element) {
            if (node.tag in blockedTags || node.attributes["type"]?.lowercase() in sensitiveTypes) return
            val element = parent.appendElement(node.tag.takeIf { it in tags || it == "title" } ?: "div")
            node.attributes.forEach { (name, value) -> if (name in attrs) element.attr(name, value) }
            if (node.text.isNotBlank()) {
                when (node.tag) {
                    "img" -> element.attr("alt", node.text)
                    "input" -> element.attr("aria-label", node.text)
                    else -> element.appendText(node.text)
                }
            }
            node.children.forEach { add(it, element) }
            if (element.childNodeSize() == 0 && element.attributesSize() == 0) element.remove()
        }
        add(root, body)
        return sanitizeHtmlForPrompt(body.html(), url, maxChars)
    }

    fun combineHtml(page: QuickPageContext, fetched: String?): String? {
        val screen = serializeStructureToHtml(page.root, page.url.orEmpty(), Int.MAX_VALUE)
        val web = fetched?.let { sanitizeHtmlForPrompt(it, page.url.orEmpty(), Int.MAX_VALUE) }.orEmpty()
        val webText = Jsoup.parse(web.take(MAX_HTML)).text()
        val login = "type=\"password\"" in web || Regex("(?i)sign in|log in|登录").containsMatchIn(webText)
        val preferScreen = screen.isNotBlank() && (web.isBlank() || login ||
            webText.length < 400 && Jsoup.parse(screen.take(MAX_HTML)).text().length > webText.length)
        if (web.isBlank() && screen.isBlank()) return null
        val content = buildString {
            page.url?.let { appendLine("URL: $it") }
            page.title?.let { appendLine("Title: ${Element("span").text(it).html()}") }
            if (preferScreen) {
                appendLine("[On-screen DOM]")
                appendLine(screen)
            }
            if (web.isNotBlank()) {
                appendLine("[Public HTML]")
                append(web)
            }
        }
        return truncate(content.trimEnd(), MAX_HTML)
    }

    internal fun publicAddress(ip: InetAddress): Boolean {
        if (ip.isAnyLocalAddress || ip.isLoopbackAddress || ip.isLinkLocalAddress ||
            ip.isSiteLocalAddress || ip.isMulticastAddress) return false
        val octets = ip.address.map { it.toInt() and 255 }
        val (a, b, c, d) = octets
        if (octets.size == 16) {
            // Global unicast only, excluding transition and documentation prefixes as well.
            return a in 0x20..0x3f && !(a == 0x20 && (b == 2 || b == 1 &&
                (c == 0 && d < 0x20 || c == 0x0d && d == 0xb8)))
        }
        return a in 1..223 && !(a == 100 && b in 64..127) &&
            !(a == 192 && (b == 0 && c in listOf(0, 2) || b == 88 && c == 99)) &&
            !(a == 198 && (b in 18..19 || b == 51 && c == 100)) && !(a == 203 && b == 0 && c == 113)
    }

    internal fun publicAddresses(host: String, dns: Dns): List<InetAddress> {
        val name = host.trimEnd('.').lowercase()
        if (name == "localhost" || name.endsWith(".localhost") || name.endsWith(".local") || '%' in name) {
            return emptyList()
        }
        // OkHttp can route literals without consulting its DNS hook, so validate the literal itself too.
        val literal = ':' in name || name.all { it.isDigit() || it == '.' }
        val addresses = if (literal) listOf(InetAddress.getByName(name)) else dns.lookup(host).toList()
        return if (addresses.all(::publicAddress)) addresses else emptyList()
    }

    /** Pin the approved answers. Neither a proxy, an automatic redirect, nor a second lookup may reroute a GET. */
    internal fun pageClient(url: HttpUrl, shared: OkHttpClient): OkHttpClient? {
        val addresses = publicAddresses(url.host, shared.dns)
        if (addresses.isEmpty()) return null
        return shared.newBuilder()
            .apply {
                // This is untrusted page data, not an AI request. Do not log URLs or inherit provider headers.
                interceptors().clear()
                networkInterceptors().clear()
            }
            .proxy(Proxy.NO_PROXY)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    if (hostname != url.host || !addresses.all(::publicAddress)) throw UnknownHostException(hostname)
                    return addresses.toList()
                }
            })
            .cookieJar(CookieJar.NO_COOKIES).authenticator(Authenticator.NONE)
            .followRedirects(false).followSslRedirects(false)
            .callTimeout(6, TimeUnit.SECONDS).build()
    }

    private fun fetch(url: HttpUrl, shared: OkHttpClient): String? {
        val client = pageClient(url, shared) ?: return null
        val request = Request.Builder().url(url).header("Accept", "text/html,application/xhtml+xml").build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val mime = response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
            if (mime != "text/html" && mime != "application/xhtml+xml") return null
            response.peekBody(MAX_BYTES).string()
        }
    }

    suspend fun readHtml(page: QuickPageContext, client: OkHttpClient): String? = withContext(Dispatchers.IO) {
        val html = try {
            page.url?.toHttpUrlOrNull()?.let { fetch(it, client) }
        } catch (_: IOException) {
            null // Offline, unavailable, or timed out: the local snapshot still represents the visible page.
        }
        combineHtml(page, html)
    }
}
