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
    fun `literal backslash r sequences are preserved verbatim`() {
        val input = """line1\r\nline2\rline3"""
        val plan = TextInputPolicy.plan(input, multiline = true)
        assertEquals(input, plan.sent)
        assertEquals(0, plan.crNormalized)
        assertEquals(0, plan.crLiteralNormalized)
        assertEquals("as_is", plan.policy)
    }

    @Test
    fun `windows path with backslash r is not mangled`() {
        val input = """C:\reports\run.txt"""
        val plan = TextInputPolicy.plan(input, multiline = false)
        assertEquals(input, plan.sent)
        assertEquals("as_is", plan.policy)
        assertEquals("keys", plan.mode)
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
        assertEquals(null, noFocus.applied)
        val lostFocus = TextInputPolicy.verify(
            "text",
            TextInputPolicy.FocusText(password = false, multiline = false, text = "old"),
            null,
        )
        assertEquals("focus_lost_after_injection", lostFocus.note)
        assertEquals(null, lostFocus.applied)
        assertFalse(TextInputPolicy.preview("a\n\tb").contains("\n"))
        assertTrue(TextInputPolicy.preview("a\n\tb").contains("\\n"))
    }

    @Test
    fun `r34_2 focus probe uses exact full text compare and is collision safe`() {
        val sentinel = TextInputPolicy.FOCUS_PROBE_SENTINEL
        assertEquals("_q", sentinel)

        // 原文恰好以哨兵结尾：原文与原文含哨兵是两种严格不同的全文
        val original = "abc_q"
        val expected = TextInputPolicy.textWithSentinel(original, original.length, sentinel)
        assertEquals("abc_q_q", expected)
        assertEquals(
            TextInputPolicy.ProbeReadback.STALE,
            TextInputPolicy.classifyProbeReadback(original, expected, original),
        )
        assertEquals(
            TextInputPolicy.ProbeReadback.SENTINEL_LANDED,
            TextInputPolicy.classifyProbeReadback(original, expected, "abc_q_q"),
        )
        // 删掉新增的哨兵后必须与原文严格相等，不能误删用户原本的 "_q"
        assertEquals(original, expected!!.dropLast(sentinel.length))

        // 半落地/异形变化不是 LIVE，也不拿长度差近似
        assertEquals(
            TextInputPolicy.ProbeReadback.UNEXPECTED,
            TextInputPolicy.classifyProbeReadback(original, expected, "abc_q_"),
        )
        assertEquals(
            TextInputPolicy.ProbeReadback.UNREADABLE,
            TextInputPolicy.classifyProbeReadback(original, expected, null),
        )

        // 光标在中间时哨兵插在光标处
        assertEquals("a_qb", TextInputPolicy.textWithSentinel("ab", 1, sentinel))
    }

    @Test
    fun `r34_2 focus probe only runs when text and cursor are safely readable`() {
        val base = TextInputPolicy.FocusText(
            password = false,
            multiline = true,
            text = "abc",
            selectionStart = 3,
            selectionEnd = 3,
        )
        assertTrue(TextInputPolicy.canProbeFocus(base))
        assertFalse(TextInputPolicy.canProbeFocus(null))
        assertFalse(TextInputPolicy.canProbeFocus(base.copy(password = true)))
        assertFalse(TextInputPolicy.canProbeFocus(base.copy(truncated = true)))
        assertFalse(TextInputPolicy.canProbeFocus(base.copy(selectionStart = -1, selectionEnd = -1)))
        assertFalse(TextInputPolicy.canProbeFocus(base.copy(selectionStart = 1, selectionEnd = 2)))
        assertFalse(TextInputPolicy.canProbeFocus(base.copy(selectionStart = 4, selectionEnd = 4)))
        // 空字段光标 0 是可探的安全位置
        assertTrue(
            TextInputPolicy.canProbeFocus(
                base.copy(text = "", selectionStart = 0, selectionEnd = 0)
            )
        )
    }

    @Test
    fun `r34_2 retry no longer gated by before focused and follows truth table`() {
        val before = TextInputPolicy.FocusText(
            password = false,
            multiline = true,
            text = "10chars",
            focused = false,
            liveFocus = true,
        )
        val unchanged = before.copy(focused = true)
        val partial = before.copy(text = "10chars511")

        // 首次 mismatch 且字段一字未变：即使 before.focused=false 也允许重试
        assertTrue(TextInputPolicy.shouldRefocusRetry("511 chars", before, unchanged))
        assertFalse(TextInputPolicy.shouldRefocusRetry("511 chars", before, partial))
        assertFalse(TextInputPolicy.shouldRefocusRetry("", before, unchanged))
        assertFalse(TextInputPolicy.shouldRefocusRetry("511 chars", before, before.copy(password = true)))

        // 重试 match -> refocus_retry, attempt=2
        assertEquals(
            "refocus_retry, attempt=2",
            TextInputPolicy.retryNote(
                before,
                before.copy(text = "10chars511 chars"),
                TextInputPolicy.ReadbackVerdict("match", applied = true),
            ),
        )
        // 重试后仍一字未变 -> 幻影焦点 note
        assertEquals(
            "field_reports_focused_but_paste_not_landed",
            TextInputPolicy.retryNote(
                before,
                unchanged,
                TextInputPolicy.ReadbackVerdict(
                    "mismatch", "field_reports_focused_but_paste_not_landed", applied = false
                ),
            ),
        )
        // 重试后变了但仍 mismatch -> 维持原 mismatch 路径，不带幻影 note
        assertEquals(
            null,
            TextInputPolicy.retryNote(
                before,
                partial,
                TextInputPolicy.ReadbackVerdict("mismatch", null, applied = false),
            ),
        )
    }

    @Test
    fun `r34_2 partial landing never gets phantom focus note`() {
        val before = TextInputPolicy.FocusText(
            password = false,
            multiline = true,
            text = "10chars",
            focused = true,
            liveFocus = false,
        )
        val verdictUnchanged = TextInputPolicy.verify("511 chars", before, before)
        assertEquals("mismatch", verdictUnchanged.verify)
        assertEquals(false, verdictUnchanged.applied)
        assertEquals("field_reports_focused_but_paste_not_landed", verdictUnchanged.note)

        // 一字未变的 note 不依赖 focused 树标记（避免假聚焦布尔值把痕迹吞掉）
        val unfocused = before.copy(focused = false)
        assertEquals(
            "field_reports_focused_but_paste_not_landed",
            TextInputPolicy.verify("511 chars", unfocused, unfocused).note,
        )

        // 部分落地：note 必须为空，不冒充“完全没落地”
        val partial = before.copy(text = "10chars511")
        assertEquals(null, TextInputPolicy.verify("511 chars", before, partial).note)
    }

    @Test
    fun `r35 focus probe enum splits skipped and unavailable with no unknown`() {
        val names = TextInputPolicy.FocusProbe.values().map { it.name }.toSet()
        assertEquals(setOf("LIVE", "STALE", "SKIPPED", "UNAVAILABLE"), names)
        assertFalse(names.contains("UNKNOWN"))
        assertEquals(TextInputPolicy.FocusProbe.SKIPPED, TextInputPolicy.FocusProbe.valueOf("SKIPPED"))
        assertEquals(TextInputPolicy.FocusProbe.UNAVAILABLE, TextInputPolicy.FocusProbe.valueOf("UNAVAILABLE"))
    }

    @Test
    fun `r35 vf9 no field injection failure uses focus_not_found while real field failure stays injection_failed`() {
        val noField = TextInputPolicy.injectionFailedVerdict(null, null)
        assertEquals("unavailable", noField.verify)
        assertEquals("focus_not_found", noField.note)
        assertEquals(false, noField.applied)

        val field = TextInputPolicy.FocusText(
            password = false, multiline = false, text = "abc", selectionStart = 3, selectionEnd = 3
        )
        val withBefore = TextInputPolicy.injectionFailedVerdict(field, null)
        assertEquals("not_sent", withBefore.verify)
        assertEquals("injection_failed", withBefore.note)
        assertEquals(false, withBefore.applied)

        val withAfter = TextInputPolicy.injectionFailedVerdict(null, field)
        assertEquals("not_sent", withAfter.verify)
        assertEquals("injection_failed", withAfter.note)
    }

    @Test
    fun `r34_1 empty content is a noted no-op`() {
        val verdict = TextInputPolicy.verify("", null, null)
        assertEquals("match", verdict.verify)
        assertEquals(true, verdict.applied)
        assertEquals("empty_content", verdict.note)
        assertEquals("empty_content", TextInputPolicy.emptyContentVerdict().note)
    }
}