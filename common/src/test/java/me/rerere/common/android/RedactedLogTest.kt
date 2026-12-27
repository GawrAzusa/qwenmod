package me.rerere.common.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RedactedLogTest {
    private fun deepError(): Throwable {
        var error: Throwable = IllegalStateException("root cause https://u:SECRET@host/x?key=SECRET")
        repeat(30) { error = RuntimeException("level $it", error) }
        return error
    }

    @Test
    fun `long stack traces are split by line and keep the deepest cause`() {
        val error = deepError()
        assertTrue(error.stackTraceToString().length > 4_000)

        val lines = redactedLogLines("request failed", error)

        assertEquals("request failed", lines.first())
        assertTrue(lines.all { it.toByteArray().size <= 3_000 })
        val last = lines.last { it.startsWith("Caused by:") }
        assertEquals("Caused by: java.lang.IllegalStateException: root cause https://██@host/x?key=██", last)
        assertFalse(lines.joinToString("\n").contains("SECRET"))
    }

    @Test
    fun `a single overlong line is cut into chunks without losing text`() {
        val message = "x".repeat(25) + " https://host/p?token=SECRET"

        val lines = redactedLogLines(message, null, maxLineBytes = 10)

        assertTrue(lines.all { it.toByteArray().size <= 10 })
        assertEquals("x".repeat(25) + " https://host/p?token=██", lines.joinToString(""))
    }

    @Test
    fun `chunks are limited by utf8 bytes and never split a surrogate pair`() {
        val message = "中".repeat(1_500) + "a".repeat(999) + "😀".repeat(10)

        val lines = redactedLogLines(message, null, maxLineBytes = 1_000)

        assertTrue(lines.all { it.toByteArray(Charsets.UTF_8).size <= 1_000 })
        assertTrue(lines.none { it.first().isLowSurrogate() || it.last().isHighSurrogate() })
        assertEquals(message, lines.joinToString(""))
        assertEquals(
            listOf("a".repeat(999), "😀"),
            redactedLogLines("a".repeat(999) + "😀", null, maxLineBytes = 1_000),
        )
    }
}
