package me.rerere.rikkahub.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebCspTest {
    private val indexHtml = """
        <!DOCTYPE html><html><head>
        <link rel="modulepreload" href="/assets/root.js"/>
        <script src="/assets/external.js"></script>
        </head><body>
        <script>window.__ctx = {"a":1};</script>
        <SCRIPT type="module" async="">
        import("/assets/entry.js");
        </SCRIPT>
        <script>window.__ctx = {"a":1};</script>
        </body></html>
    """.trimIndent()

    @Test
    fun `hashes each distinct inline script and skips external scripts`() {
        assertEquals(
            listOf(
                "sha256-CACaKUMP3bUaeK7JgU+grVR6sA9VUsIgZNwdQnbXMCA=",
                "sha256-tvdWQLKuxwR/bj3eW0e3/xqXljus2klBoG91B59zGw0=",
            ),
            inlineScriptHashes(indexHtml),
        )
    }

    @Test
    fun `crlf and cr line breaks hash the same as lf like the browser input stream`() {
        val lf = "<script>\nimport(\"/assets/entry.js\");\n</script>"
        val expected = listOf("sha256-tvdWQLKuxwR/bj3eW0e3/xqXljus2klBoG91B59zGw0=")
        assertEquals(expected, inlineScriptHashes(lf))
        assertEquals(expected, inlineScriptHashes(lf.replace("\n", "\r\n")))
        assertEquals(expected, inlineScriptHashes(lf.replace("\n", "\r")))
    }

    @Test
    fun `html without inline scripts yields no hashes`() {
        assertEquals(emptyList<String>(), inlineScriptHashes("<html><script src=\"/a.js\"></script></html>"))
    }

    @Test
    fun `app csp allows inline script hashes without unsafe-inline`() {
        val csp = buildAppCsp(inlineScriptHashes(indexHtml))
        val scriptSrc = csp.split(';').map { it.trim() }.single { it.startsWith("script-src ") }
        assertEquals(
            "script-src 'self' 'sha256-CACaKUMP3bUaeK7JgU+grVR6sA9VUsIgZNwdQnbXMCA=' " +
                "'sha256-tvdWQLKuxwR/bj3eW0e3/xqXljus2klBoG91B59zGw0='",
            scriptSrc,
        )
        assertTrue(csp.contains("frame-ancestors 'none'"))
    }

    @Test
    fun `app csp without hashes stays strict`() {
        val scriptSrc = buildAppCsp(emptyList()).split(';').map { it.trim() }.single { it.startsWith("script-src ") }
        assertEquals("script-src 'self'", scriptSrc)
    }

    @Test
    fun `code preview csp can only be framed by same origin and cannot call back to the server`() {
        assertTrue(CODE_PREVIEW_CSP.contains("frame-ancestors 'self'"))
        val connectSrc = CODE_PREVIEW_CSP.split(';').map { it.trim() }.single { it.startsWith("connect-src ") }
        assertFalse(connectSrc.contains("'self'"))
    }

    @Test
    fun `code preview csp allows bundled mermaid blob scripts`() {
        val scriptSrc = CODE_PREVIEW_CSP.split(';').map { it.trim() }.single { it.startsWith("script-src ") }
        assertTrue(scriptSrc.contains("blob:"))
        assertFalse(CODE_PREVIEW_CSP.contains("script-src 'self'"))
    }
}
