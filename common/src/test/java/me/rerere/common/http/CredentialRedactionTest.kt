package me.rerere.common.http

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.logging.HttpLoggingInterceptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CredentialRedactionTest {
    private fun logHeaders(request: Request, responseHeaders: Map<String, String> = emptyMap()): List<String> {
        val lines = mutableListOf<String>()
        val logging = HttpLoggingInterceptor(CredentialRedactingLogger { lines += it }).apply {
            level = HttpLoggingInterceptor.Level.HEADERS
        }
        val client = OkHttpClient.Builder()
            .addInterceptor(logging)
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .apply { responseHeaders.forEach { (name, value) -> header(name, value) } }
                    .body("{}".toResponseBody())
                    .build()
            }
            .build()
        client.newCall(request).execute().close()
        return lines
    }

    @Test
    fun `credential headers are redacted regardless of case`() {
        val secrets = mapOf(
            "Authorization" to "Bearer sk-secret-1",
            "proxy-authorization" to "Basic secret-2",
            "X-API-KEY" to "secret-3",
            "x-goog-api-key" to "secret-4",
            "api-key" to "secret-5",
            "Cookie" to "session=secret-6",
            "X-Custom-Token" to "secret-7",
            "X-Client-Secret" to "secret-8",
            "X-Auth-User" to "secret-9",
        )
        val request = Request.Builder()
            .url("https://api.example.com/v1/chat")
            .apply { secrets.forEach { (name, value) -> header(name, value) } }
            .header("X-Trace-Id", "trace-visible")
            .build()

        val lines = logHeaders(request, responseHeaders = mapOf("Set-Cookie" to "sid=secret-10"))
        val log = lines.joinToString("\n")

        (1..10).forEach { assertFalse("secret-$it leaked:\n$log", log.contains("secret-$it")) }
        assertTrue(lines.any { it.equals("Authorization: ██", ignoreCase = true) })
        assertTrue(lines.any { it.equals("Set-Cookie: ██", ignoreCase = true) })
        assertTrue(log.contains("X-Trace-Id: trace-visible"))
    }

    @Test
    fun `credential query parameters in logged urls are redacted`() {
        val request = Request.Builder()
            .url(
                "https://generativelanguage.googleapis.com/v1beta/models/x:streamGenerateContent?alt=sse&key=AIzaSecret"
            )
            .build()

        val log = logHeaders(request).joinToString("\n")

        assertFalse(log, log.contains("AIzaSecret"))
        assertTrue(log, log.contains("models/x:streamGenerateContent?alt=sse&key=██"))
    }

    @Test
    fun `redactUrl hides credential parameters and userinfo but keeps the rest`() {
        assertEquals(
            "https://host/p?q=cats&api_key=██&access_token=██&X-Amz-Signature=██&sig=██&page=2#frag",
            CredentialRedactor.redactUrl(
                "https://host/p?q=cats&api_key=a&access_token=b&X-Amz-Signature=c&sig=d&page=2#frag"
            ),
        )
        assertEquals(
            "https://██@searx.example.com/search?q=1",
            CredentialRedactor.redactUrl("https://user:pass@searx.example.com/search?q=1"),
        )
        assertEquals("https://host/path", CredentialRedactor.redactUrl("https://host/path"))
    }

    @Test
    fun `response log string does not contain the raw url`() {
        val request = Request.Builder().url("https://host/v1?key=AIzaSecret").build()
        val response = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(400)
            .message("Bad Request")
            .build()

        val logged = response.toRedactedLogString()

        assertFalse(logged, logged.contains("AIzaSecret"))
        assertTrue(logged, logged.contains("code=400"))
    }

    @Test
    fun `redactUrl covers fragments, semicolons, encoded names and passwords with at signs`() {
        assertEquals(
            "https://host/cb#access_token=██&state=1",
            CredentialRedactor.redactUrl("https://host/cb#access_token=a&state=1"),
        )
        assertEquals(
            "https://host/p?a=1;api_key=██&%6Bey=██&pwd=██",
            CredentialRedactor.redactUrl("https://host/p?a=1;api_key=x&%6Bey=y&pwd=z"),
        )
        assertEquals(
            "https://██@dav.example.com/remote.php",
            CredentialRedactor.redactUrl("https://user:p@ss@dav.example.com/remote.php"),
        )
    }

    @Test
    fun `header values are redacted by name or by the urls they contain`() {
        assertEquals("██", CredentialRedactor.redactHeaderValue("X-Passwd", "hunter2"))
        assertEquals(
            "https://cdn/x?X-Amz-Signature=██&size=1",
            CredentialRedactor.redactHeaderValue("Location", "https://cdn/x?X-Amz-Signature=s&size=1"),
        )
        assertEquals("text/plain", CredentialRedactor.redactHeaderValue("Content-Type", "text/plain"))
    }

    @Test
    fun `stack traces and messages keep their text but lose url credentials`() {
        val error = IllegalStateException(
            "Connect timeout has expired [url=https://mcp.example.com/sse?key=SECRET, connect_timeout=unknown ms]",
            RuntimeException("caused by https://u:SECRET2@host/x"),
        )

        val trace = error.toRedactedStackTrace()

        assertFalse(trace, trace.contains("SECRET"))
        assertTrue(trace, trace.contains("Connect timeout has expired [url=https://mcp.example.com/sse?key=██"))
        assertTrue(trace, trace.contains("Caused by: java.lang.RuntimeException: caused by https://██@host/x"))
    }
}
