package me.rerere.common.android

import me.rerere.common.http.CredentialRedactor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

class LoggingTest {
    @Before
    fun setUp() = Logging.clear()

    @After
    fun tearDown() {
        Logging.clear()
        Logging.setRequestLoggingEnabled(false)
    }

    @Test
    fun `text log keeps no credential from an exception and its stack trace`() {
        val error = IOException(
            "failed: https://generativelanguage.googleapis.com/v1beta/models?key=AIzaSecret123",
            IllegalStateException("retry https://user:hunter2@example.com/path?token=abc"),
        )

        Logging.log("Chat", "runTurn: $error")
        Logging.log("Chat", error.stackTraceToString())

        val messages = Logging.getTextLogs().map { it.message }
        assertEquals(2, messages.size)
        messages.forEach { message ->
            assertFalse(message, message.contains("AIzaSecret123"))
            assertFalse(message, message.contains("hunter2"))
            assertFalse(message, message.contains("token=abc"))
        }
        assertTrue(messages.all { it.contains(CredentialRedactor.REDACTED) })
        assertTrue(messages.any { it.contains("Caused by: java.lang.IllegalStateException") })
    }

    @Test
    fun `request log is redacted even if the caller passes raw values`() {
        Logging.setRequestLoggingEnabled(true)

        Logging.logRequest(
            LogEntry.RequestLog(
                tag = "Http",
                url = "https://api.example.com/v1/chat?api_key=sk-raw&model=x",
                method = "POST",
                requestHeaders = mapOf("Authorization" to "Bearer sk-raw", "Accept" to "application/json"),
                responseHeaders = mapOf("Set-Cookie" to "session=raw"),
                error = "timeout calling https://api.example.com/v1/chat?key=sk-raw",
            )
        )

        val entry = Logging.getRequestLogs().single()
        assertFalse(entry.toString(), entry.toString().contains("sk-raw"))
        assertFalse(entry.toString(), entry.toString().contains("session=raw"))
        assertEquals("application/json", entry.requestHeaders["Accept"])
        assertTrue(entry.url.contains("model=x"))
    }
}
