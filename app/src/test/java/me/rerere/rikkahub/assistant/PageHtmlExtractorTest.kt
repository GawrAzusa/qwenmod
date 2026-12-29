package me.rerere.rikkahub.assistant

import kotlinx.coroutines.test.runTest
import me.rerere.rikkahub.assistant.PageHtmlExtractor.combineHtml
import me.rerere.rikkahub.assistant.PageHtmlExtractor.extractQuickPageContext
import me.rerere.rikkahub.assistant.PageHtmlExtractor.normalizeUrl
import me.rerere.rikkahub.assistant.PageHtmlExtractor.publicAddresses
import me.rerere.rikkahub.assistant.PageHtmlExtractor.sanitizeHtmlForPrompt
import me.rerere.rikkahub.assistant.PageHtmlExtractor.serializeStructureToHtml
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException

class PageHtmlExtractorTest {
    private val url = "https://example.org/news/"
    private val page = PageTree(
        PageNode("main", children = listOf(PageNode("h1", "Headline"), PageNode("p", "Logged-in article text"))),
        "browser",
    )

    @Test
    fun sanitizerPreservesStructureButNotScriptsSecretsOrTracking() {
        val html = sanitizeHtmlForPrompt(
            """
                <title>News</title><meta name="description" content="Daily"><meta name=tracking content=noise>
                <script>noise</script><style>noise</style><!--noise--><noscript>noise</noscript>
                <main data-id=noise><article><section onclick="noise" style="color:red"><h1>A</h1><h6>B</h6>
                <p>Visible    text<a href="/go">URL</a></p><img src="data:image/png;base64,noise">
                <svg><text>noise</text></svg><canvas>noise</canvas><a href="javascript:noise">link</a>
                <table><tr><th>T</th><td>D</td></tr></table><ul><li>item</li></ul><ol><li>item</li></ol>
                <form><input name=q value=noise><input type=hidden value=noise><button>OK</button></form>
                <pre><code>x &lt; y</code></pre></section></article></main>
            """.trimIndent(), url,
        )
        for (token in listOf("<script", "<noscript", "style", "noise", "onclick", "<svg", "<canvas", "data:", "base64", "<!--")) {
            assertFalse("$token in $html", html.contains(token))
        }
        for (token in listOf(
            "<title>News</title>", "<meta name=\"description\" content=\"Daily\">", "<main>", "<article>", "<section>",
            "<h1>", "<h6>", "<p>Visible text", "href=\"https://example.org/go\"", "<table>", "<td>", "<ul>", "<li>",
            "<ol>", "<form>", "<input name=\"q\">", "<button>", "<pre><code>x &lt; y",
        )) assertTrue("$token missing: $html", token in html)
    }

    @Test
    fun truncationIncludesOriginalCleanLengthAndNeverSplitsATagOrSurrogate() {
        val raw = "<p>${"📌".repeat(20_000)}</p>"
        val full = sanitizeHtmlForPrompt(raw, url, 100_000)
        val limited = sanitizeHtmlForPrompt(raw, url)
        assertTrue(limited.length <= 28_000)
        assertTrue(limited.endsWith("[HTML 已截断，共 ${full.length} 字符]"))
        assertFalse(limited.substringBefore('\n').last().isHighSurrogate())
        val attribute = sanitizeHtmlForPrompt("<p>start</p><a title='${"x".repeat(1000)}'>end</a>", url, 96)
        assertFalse(attribute.contains("<a"))
    }

    @Test
    fun addressBarWinsOverDomainAndLiveWindowWinsAfterNavigation() {
        for (id in listOf("url_bar", "mozac_browser_toolbar_url_view", "location_bar_edit_text")) {
            val bar = PageNode("input", "github.com/org/repo", idEntry = id)
            val tree = PageTree(PageNode(domain = "example.org", children = listOf(bar)), "browser")
            val context = extractQuickPageContext(page, tree)!!
            assertEquals("https://github.com/org/repo", context.url)
            assertFalse("Headline" in context.summaryContext)
        }
        val wake = PageTree(PageNode(domain = "example.org", scheme = "http", text = "Old page"), "old")
        assertEquals("http://example.org/", extractQuickPageContext(wake, null)?.url)
        assertNull(extractQuickPageContext(wake, page)?.url)
        assertNull(extractQuickPageContext(wake, PageTree(PageNode(), "old"))?.url)
        assertNull(extractQuickPageContext(null, null))
        assertEquals("Headline", extractQuickPageContext(null, page)?.title)
    }

    @Test
    fun assistLinksSurviveMatchingLiveTextButNotNavigation() {
        val assist = PageTree(PageNode("article", domain = "example.org", children = listOf(
            PageNode("a", "Details about item 1", mapOf("href" to "/one")),
        )), "browser")
        val live = PageTree(PageNode("p", "Details about item 1"), "browser")
        val same = extractQuickPageContext(assist, live)!!
        assertTrue("href=\"https://example.org/one\"" in combineHtml(same, null)!!)
        val moved = extractQuickPageContext(assist, PageTree(PageNode("p", "Another page"), "browser"))!!
        assertFalse("one" in combineHtml(moved, null)!!)
    }

    @Test
    fun onlyHttpWebAddressesWithoutCredentialsAreAccepted() {
        for (bad in listOf("javascript:alert(1)", "file:///tmp/foo", "content://files.org/1", "ftp://example.org",
            "data:text/html,hello", "https://user:pw@example.org", "a search", "//example.org", "")) {
            assertNull(bad, normalizeUrl(bad))
        }
        assertEquals(url, normalizeUrl(" example.org/news/ "))
        assertEquals(url, normalizeUrl(url))
        assertNull(normalizeUrl("example.org", "ftp"))
    }

    @Test
    fun connectionUsesOnlyPinnedPublicAnswersAndNeverFollowsRedirects() {
        val destination = url.toHttpUrl()
        val external = InetAddress.getByName("8.8.8.8")
        val answers = mutableListOf(external)
        val shared = OkHttpClient.Builder().dns(object : Dns {
            override fun lookup(hostname: String) = answers
        }).build()
        val client = checkNotNull(PageHtmlExtractor.pageClient(destination, shared))
        answers += InetAddress.getByName("10.0.0.1")
        assertEquals(listOf(external), client.dns.lookup(destination.host))
        assertThrows(UnknownHostException::class.java) { client.dns.lookup("other.example.org") }
        assertNull(PageHtmlExtractor.pageClient(destination, shared))
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
    }

    @Test
    fun onlyPublicDnsAnswersAllowedIncludingMixedAndMappedAddresses() {
        val external = InetAddress.getByName("8.8.8.8")
        for (host in listOf("localhost", "LOCALHOST.", "test.localhost", "printer.local", "127.0.0.1", "::1")) {
            assertTrue(publicAddresses(host, object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = error("must not resolve")
            }).isEmpty())
        }
        for (address in listOf(
            "0.0.0.0", "127.5.4.3", "10.0.0.4", "172.16.0.1", "172.31.255.255", "192.168.2.1",
            "100.64.0.1", "100.127.255.254", "169.254.169.254", "224.0.0.1", "255.255.255.255",
            "::", "::1", "::ffff:192.168.1.1", "fc00::1", "fdff::1", "fe80::1", "ff02::1", "2001:db8::1",
        )) {
            val ip = InetAddress.getByName(address)
            assertFalse(address, PageHtmlExtractor.publicAddress(ip))
            assertTrue(address, publicAddresses("example.org", object : Dns {
                override fun lookup(hostname: String) = listOf(external, ip)
            }).isEmpty())
        }
        for (address in listOf("8.8.8.8", "172.32.0.1", "100.128.0.1", "2606:4700:4700::1111")) {
            assertTrue(address, PageHtmlExtractor.publicAddress(InetAddress.getByName(address)))
        }
    }

    @Test
    fun snapshotEscapesTextAndKeepsLinksWhileDroppingPasswordNodes() {
        val root = PageNode("article", children = listOf(
            PageNode("p", "<hidden> & text"),
            PageNode("a", "article", mapOf("href" to "story", "onclick" to "noise")),
            PageNode("input", "secret", mapOf("type" to "password")),
            PageNode("script", "noise"),
            PageNode("button", "Continue"),
        ))
        val html = serializeStructureToHtml(root, url)
        assertTrue(html, "<article>" in html && "&lt;hidden&gt; &amp; text" in html)
        assertTrue(html, "href=\"${url}story\"" in html && "<button>Continue</button>" in html)
        assertFalse(html, "secret" in html || "noise" in html)
        assertNull(combineHtml(QuickPageContext(null, null, "", PageNode()), null))
    }

    @Test
    fun spaAndLoginWallIncludeScreenButFullWebArticleDoesNotDuplicateIt() {
        val quick = extractQuickPageContext(null, page)!!.copy(url = url)
        val spa = combineHtml(quick, "<div>Loading</div><script>hidden</script>")!!
        assertTrue(spa, url in spa && "Logged-in article" in spa && "Loading" in spa && "hidden" !in spa)
        val login = combineHtml(quick, "<form><input type=password>Sign in</form>" + "more ".repeat(200))!!
        assertTrue("Logged-in article" in login && "Sign in" in login)
        val article = combineHtml(quick, "<article>${"Full story ".repeat(3000)}</article>")!!
        assertTrue(article.length <= 28_000 && "Full story" in article && "Logged-in article" !in article)
    }

    @Test
    fun refusedOrOfflineFetchUsesOnScreenDom() = runTest {
        val client = OkHttpClient.Builder().dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                if (hostname == "offline.example.org") throw UnknownHostException(hostname)
                return listOf(InetAddress.getByName("10.0.0.1"))
            }
        }).build()
        for (host in listOf("localhost", "internal.example.org", "offline.example.org")) {
            val quick = extractQuickPageContext(null, page)!!.copy(url = "https://$host/")
            val result = PageHtmlExtractor.readHtml(quick, client)!!
            assertTrue(result, "Logged-in article" in result && "[Public HTML]" !in result)
        }
    }
}
