package me.rerere.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LogBodyTruncationTest {
    @Test
    fun `short body is logged as is`() {
        assertEquals("{\"ok\":true}", "{\"ok\":true}".truncatedForLog())
    }

    @Test
    fun `long body keeps only its head and the remaining length`() {
        val body = "a".repeat(2_000) + "b".repeat(500)

        val logged = body.truncatedForLog()

        assertTrue(logged.startsWith("a".repeat(2_000)))
        assertTrue(logged.endsWith("…(500 more chars)"))
        assertTrue(logged.length < 2_100)
    }
}
