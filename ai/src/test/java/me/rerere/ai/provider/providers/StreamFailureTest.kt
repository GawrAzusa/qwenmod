package me.rerere.ai.provider.providers

import me.rerere.ai.util.HttpException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class StreamFailureTest {
    private fun response(code: Int, body: String): Response = Response.Builder()
        .request(Request.Builder().url("https://example.com/v1/chat").build())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("error")
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()

    @Test
    fun `empty error body becomes non-null http exception`() {
        val failure = parseStreamFailure(t = null, response = response(502, ""))

        assertTrue(failure is HttpException)
        assertEquals("HTTP 502: empty error response body", failure.message)
    }

    @Test
    fun `non json error body keeps status and readable snippet`() {
        val failure = parseStreamFailure(
            t = null,
            response = response(502, "<html>\n  Bad Gateway  \n</html>"),
        )

        assertTrue(failure is HttpException)
        assertEquals("HTTP 502: <html> Bad Gateway </html>", failure.message)
    }

    @Test
    fun `json error body still parses provider message`() {
        val failure = parseStreamFailure(
            t = null,
            response = response(429, """{"error":{"message":"rate limited"}}"""),
        )

        assertEquals("rate limited", failure.message)
    }

    @Test
    fun `network exception is kept when body is empty`() {
        val io = IOException("connection reset")
        val failure = parseStreamFailure(t = io, response = response(500, ""))

        assertSame(io, failure)
    }

    @Test
    fun `missing exception and response still yields non-null failure`() {
        val failure = parseStreamFailure(t = null, response = null)

        assertTrue(failure is HttpException)
        assertTrue(failure.message.orEmpty().isNotBlank())
    }
}