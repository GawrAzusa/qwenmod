package me.rerere.rikkahub.data.ai

import me.rerere.common.android.LogEntry
import me.rerere.common.android.Logging
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import java.io.IOException

class RequestLoggingInterceptorTest {
    private val client = OkHttpClient.Builder()
        .addInterceptor(RequestLoggingInterceptor())
        .addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Set-Cookie", "session=secret-value")
                .header("Location", "https://cdn.example.com/x?X-Amz-Signature=secret-value&size=1")
                .body("".toResponseBody())
                .build()
        }
        .build()

    @Before
    fun enableLogging() = Logging.setRequestLoggingEnabled(true)

    @After
    fun disableLogging() = Logging.setRequestLoggingEnabled(false)

    @Test
    fun `credentials are masked while other request details stay readable`() {
        val request = Request.Builder()
            .url("https://example.com/v1/models?key=secret-value&page=2")
            .header("Authorization", "Bearer secret-value")
            .header("x-api-key", "secret-value")
            .header("X-Trace", "trace-1")
            .header("Referer", "https://example.com/?token=secret-value")
            .build()

        client.newCall(request).execute().close()

        val entry = Logging.getRecentLogs().filterIsInstance<LogEntry.RequestLog>().first()
        assertFalse(entry.toString(), "secret-value" in entry.toString())
        assertEquals("trace-1", entry.requestHeaders["X-Trace"])
        assertEquals("page=2", entry.url.substringAfterLast('&'))
        assertEquals("https://cdn.example.com/x?X-Amz-Signature=██&size=1", entry.responseHeaders["Location"])
        assertEquals("https://example.com/?token=██", entry.requestHeaders["Referer"])
    }

    @Test
    fun `urls in the failure message are masked`() {
        val failing = OkHttpClient.Builder()
            .addInterceptor(RequestLoggingInterceptor())
            .addInterceptor { throw IOException("timeout [url=https://example.com/sse?key=secret-value]") }
            .build()

        runCatching { failing.newCall(Request.Builder().url("https://example.com/").build()).execute() }

        val entry = Logging.getRecentLogs().filterIsInstance<LogEntry.RequestLog>().first()
        assertFalse(entry.toString(), "secret-value" in entry.toString())
    }
}
