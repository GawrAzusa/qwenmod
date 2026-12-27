package me.rerere.rikkahub.data.ai.mcp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class McpStatusTest {
    @Test
    fun `error text hides credentials in urls but keeps the address`() {
        val url = "https://user:sk-pass@mcp.test/mcp?api_key=sk-secret&page=1"
        val cause = IOException("Connect timeout has expired [url=$url, connect_timeout=unknown ms]")
        val errors = listOf(
            McpStatus.Error.from(IllegalStateException("Error while sending message: ${cause.message}", cause)),
            McpStatus.Error.from("failed: $url"),
        )

        errors.forEach { error ->
            val text = "${error.message}\n${error.detail}"
            assertFalse(text, "sk-" in text)
            assertTrue(text, "mcp.test/mcp" in error.message)
        }
        assertTrue(errors[0].detail.orEmpty().contains("Caused by: java.io.IOException"))
    }
}
