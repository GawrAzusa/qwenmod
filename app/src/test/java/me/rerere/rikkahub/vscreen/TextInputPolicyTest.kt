package me.rerere.rikkahub.vscreen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextInputPolicyTest {
    @Test
    fun `multiline field keeps newline and tabs and uses clipboard paste`() {
        val plan = TextInputPolicy.plan("a\n\tb\nc", multiline = true)
        assertEquals("a\n\tb\nc", plan.sent)
        assertEquals("paste", plan.mode)
        assertEquals("multiline_clipboard", plan.policy)
        assertEquals(0, plan.newlinesFlattened)
        assertEquals(0, plan.tabsFlattened)
    }

    @Test
    fun `single line field flattens newlines and tabs instead of sending enter`() {
        val plan = TextInputPolicy.plan("a\n\tb", multiline = false)
        assertEquals("a b", plan.sent)
        assertEquals("keys", plan.mode)
        assertEquals("flattened_single_line", plan.policy)
        assertEquals(1, plan.newlinesFlattened)
        assertEquals(1, plan.tabsFlattened)
    }

    @Test
    fun `unknown focus with newline prefers paste and never key enter`() {
        val plan = TextInputPolicy.plan("line1\nline2", multiline = null)
        assertEquals("line1\nline2", plan.sent)
        assertEquals("paste", plan.mode)
        assertEquals("unknown_multiline_paste", plan.policy)
        assertEquals(null, plan.multiline)
    }

    @Test
    fun `plain ascii still uses key injection`() {
        val plan = TextInputPolicy.plan("hello", multiline = false)
        assertEquals("keys", plan.mode)
        assertEquals("as_is", plan.policy)
        assertEquals("hello", plan.sent)
    }

    @Test
    fun `non ascii uses clipboard and crlf is normalized`() {
        val plan = TextInputPolicy.plan("中文\r\n第二行", multiline = true)
        assertEquals("中文\n第二行", plan.sent)
        assertEquals("paste", plan.mode)
        assertEquals(1, plan.crNormalized)
        assertEquals(0, plan.crLiteralNormalized)
    }

    @Test
    fun `literal backslash r sequences are normalized and counted`() {
        val plan = TextInputPolicy.plan("""line1\r\nline2\rline3""", multiline = true)
        assertEquals("line1\nline2\nline3", plan.sent)
        assertEquals(2, plan.crNormalized)
        assertEquals(2, plan.crLiteralNormalized)
        assertEquals("multiline_clipboard", plan.policy)
    }

    @Test
    fun `readback verifies content was actually inserted`() {
        val before = TextInputPolicy.FocusText(password = false, multiline = true, text = "old")
        val after = TextInputPolicy.FocusText(password = false, multiline = true, text = "oldnew\nline")
        assertEquals("match", TextInputPolicy.verify("new\nline", before, after).verify)
        // 字段原文没变化，即便本来就包含要输入的内容，也不算成功
        val unchanged = TextInputPolicy.FocusText(password = false, multiline = true, text = "new\nline")
        assertEquals("mismatch", TextInputPolicy.verify("new\nline", unchanged, unchanged).verify)
    }

    @Test
    fun `readback handles password and unavailable focus`() {
        val pwd = TextInputPolicy.FocusText(password = true, multiline = false, text = "")
        val pwdVerdict = TextInputPolicy.verify("secret", null, pwd)
        assertEquals("suppressed", pwdVerdict.verify)
        assertEquals(null, pwdVerdict.applied)
        val noFocus = TextInputPolicy.verify("text", null, null)
        assertEquals("unavailable", noFocus.verify)
        assertEquals("focus_not_found", noFocus.note)
        assertEquals(false, noFocus.applied)
        val lostFocus = TextInputPolicy.verify(
            "text",
            TextInputPolicy.FocusText(password = false, multiline = false, text = "old"),
            null,
        )
        assertEquals("focus_lost_after_injection", lostFocus.note)
        assertEquals(false, lostFocus.applied)
        assertFalse(TextInputPolicy.preview("a\n\tb").contains("\n"))
        assertTrue(TextInputPolicy.preview("a\n\tb").contains("\\n"))
    }
}