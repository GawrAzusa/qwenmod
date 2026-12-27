package me.rerere.rikkahub.data.datastore

import androidx.datastore.preferences.core.preferencesOf
import me.rerere.common.android.redactedLogLines
import me.rerere.common.http.toRedactedStackTrace
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 设置解码失败时异常不能带出 JSON 原文，否则 key 会进 logcat 和安全模式界面 */
class SettingsDecodeErrorTest {
    private val secret = "tvly-SECRET-1234567890"

    private fun decodeError(searchServices: String): Throwable =
        runCatching { preferencesOf(SettingsStore.SEARCH_SERVICES to searchServices).toSettings() }
            .exceptionOrNull() ?: error("expected the settings to fail to decode")

    private fun assertNoSecret(error: Throwable) {
        val texts = generateSequence(error) { it.cause }.map { it.toString() }.toList() +
            error.stackTraceToString() +
            error.toRedactedStackTrace() +
            redactedLogLines("Settings failed to load", error)
        texts.forEach { assertFalse(it, it.contains("SECRET")) }
    }

    @Test
    fun `unknown search service type does not leak the stored key`() {
        assertNoSecret(
            decodeError("""[{"type":"brand_new","id":"00000000-0000-0000-0000-000000000001","apiKey":"$secret"}]""")
        )
    }

    @Test
    fun `wrongly shaped field does not leak the stored key and keeps the path`() {
        val error = decodeError("""[{"type":"tavily","apiKey":"$secret","depth":{"nested":true}}]""")

        assertNoSecret(error)
        val text = generateSequence(error) { it.cause }.joinToString("\n") { it.message.orEmpty() }
        assertTrue(text, text.contains("depth"))
    }
}
