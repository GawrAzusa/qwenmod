package me.rerere.common.http

import me.rerere.common.android.Logging
import me.rerere.common.android.redactedLogLines
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * key 里混进全角逗号、中文或换行时，OkHttp 会把 x-api-key 这类头的整段值写进异常信息。
 * 经过校验的写入根本不产生带值的异常；绕过校验的（自定义头等）在日志里也要遮掉
 */
class InvalidHeaderValueTest {
    private val secret = "sk-ant-SECRET1，sk-ant-SECRET2"

    @After
    fun tearDown() = Logging.clear()

    private fun Throwable.chainText(): String =
        generateSequence(this) { it.cause }.joinToString("\n") { "$it\n${it.stackTraceToString()}" }

    private fun assertNoSecret(text: String) {
        assertFalse(text, text.contains("SECRET"))
    }

    private fun okHttpError(name: String, value: String): IllegalArgumentException = runCatching {
        Request.Builder().url("https://api.example.com/").addHeader(name, value)
    }.exceptionOrNull() as IllegalArgumentException

    @Test
    fun `checked header rejects the value without echoing it`() {
        val error = runCatching {
            Request.Builder().url("https://api.example.com/").addCheckedHeader("x-api-key", secret)
        }.exceptionOrNull()

        assertTrue("$error", error is IllegalArgumentException)
        assertNoSecret(error!!.chainText())
        assertTrue(error.message!!, error.message!!.contains("x-api-key"))
        assertTrue(error.message!!, error.message!!.contains("position 15"))
    }

    @Test
    fun `every checked writer rejects control and non ascii characters`() {
        val values = listOf("abc\nSECRET", "SECRET\u200b", "密钥SECRET")
        values.forEach { value ->
            listOf<() -> Unit>(
                { Request.Builder().setCheckedHeader("api-key", value) },
                { okhttp3.Headers.Builder().addChecked("xi-api-key", value) },
                { mapOf("X-Subscription-Token" to value).toCheckedHeaders() },
            ).forEach { write ->
                val error = runCatching { write() }.exceptionOrNull()
                assertTrue("$error", error is IllegalArgumentException)
                assertNoSecret(error!!.chainText())
            }
        }
    }

    @Test
    fun `checked header accepts what okhttp accepts`() {
        val request = Request.Builder()
            .url("https://api.example.com/")
            .addCheckedHeader("x-api-key", "sk-ant-api03_AZ-az.09~!")
            .setCheckedHeader("X-Note", "tab\tinside")
            .build()

        assertEquals("sk-ant-api03_AZ-az.09~!", request.header("x-api-key"))
        assertEquals("tab\tinside", request.header("X-Note"))
    }

    @Test
    fun `okhttp messages with header values are redacted in every log path`() {
        listOf("x-api-key", "x-goog-api-key", "xi-api-key", "api-key", "X-Subscription-Token", "X-Custom")
            .forEach { name ->
                val error = okHttpError(name, secret)
                assertTrue(error.message!!, error.message!!.contains("SECRET"))

                assertNoSecret(CredentialRedactor.redactText(error.message!!))
                assertNoSecret(redactedLogLines("Generation failed", error).joinToString("\n"))
                assertNoSecret(error.toRedactedStackTrace())
                Logging.log("Chat", "runTurn: $error")
                Logging.log("Chat", error.stackTraceToString())
            }
        Logging.getTextLogs().forEach { assertNoSecret(it.message) }
    }

    @Test
    fun `value with a line break is redacted up to the stack trace`() {
        val error = okHttpError("x-api-key", "first\nSECRET-tail")
        val wrapped = IllegalStateException("request failed", error)

        val trace = wrapped.toRedactedStackTrace()

        assertNoSecret(trace)
        assertTrue(trace, trace.contains("Caused by: java.lang.IllegalArgumentException: Unexpected char"))
        assertTrue(trace, trace.contains("\tat "))
    }
}
