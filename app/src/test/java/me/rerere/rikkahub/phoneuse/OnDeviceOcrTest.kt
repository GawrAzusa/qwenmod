package me.rerere.rikkahub.phoneuse

import me.rerere.rikkahub.data.ai.tools.local.formatScreenshotOcrPart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnDeviceOcrTest {
    @Test
    fun `format keeps block order and collapses horizontal spaces`() {
        val result = formatOcrBlocks(
            listOf(
                listOf("  设置  ", "Wi-Fi  已开启"),
                listOf("", "返回"),
            ),
            maxChars = 100,
        )
        assertFalse(result.empty)
        assertFalse(result.truncated)
        assertEquals("设置\nWi-Fi 已开启\n返回", result.text)
    }

    @Test
    fun `format returns empty for blank blocks`() {
        val result = formatOcrBlocks(listOf(listOf(" ", "\t")), maxChars = 100)
        assertTrue(result.empty)
        assertEquals("", result.text)
    }

    @Test
    fun `format truncates over limit and marks truncated`() {
        val result = formatOcrBlocks(listOf(listOf("第一行很长的文字", "第二行")), maxChars = 4)
        assertTrue(result.truncated)
        assertEquals("第一行很", result.text)
    }

    @Test
    fun `screenshot ocr part marks truncated empty unavailable and off`() {
        assertEquals("<screen_ocr status=\"off\" />", formatScreenshotOcrPart("off", null))
        assertEquals("<screen_ocr status=\"unavailable\" />", formatScreenshotOcrPart("auto", null))
        assertEquals(
            "<screen_ocr ocr_empty=\"true\" />",
            formatScreenshotOcrPart(
                "auto",
                OnDeviceOcrResult(empty = true, status = OnDeviceOcrResult.STATUS_EMPTY),
            ),
        )
        val ok = formatScreenshotOcrPart(
            "auto",
            OnDeviceOcrResult(text = "设置\n返回", truncated = true, status = OnDeviceOcrResult.STATUS_OK),
        )
        assertEquals("<screen_ocr truncated=\"true\">\n设置\n返回\n</screen_ocr>", ok)
    }
}