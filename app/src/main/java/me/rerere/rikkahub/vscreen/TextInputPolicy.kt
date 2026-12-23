package me.rerere.rikkahub.vscreen

/** r33 VF-1: 文本注入规划与回读校验（纯逻辑，便于单测）。 */
internal object TextInputPolicy {
    const val TYPE_TEXT_FLAG_MULTI_LINE = 0x00020000

    data class FocusText(
        val password: Boolean,
        val multiline: Boolean?,
        val text: String,
        val truncated: Boolean = false,
        val focused: Boolean = true,
        /** r34.1 VF-8: inspectFocus 实时探针结果；null=探针不可用，静默降级 */
        val liveFocus: Boolean? = null,
    )

    /** r34.1 VF-8: 注入前焦点自检。STALE=树报 focused 但实时输入焦点不在该控件。 */
    enum class FocusSelfCheck { LIVE, STALE, UNKNOWN }

    data class TextInjectionPlan(
        val sent: String,
        val mode: String,
        val policy: String,
        val multiline: Boolean?,
        val newlinesFlattened: Int,
        val tabsFlattened: Int,
        /** r33.1 VF-5: 实际 CR 与字面量 "\r" 转义统一归一为 LF 的数量 */
        val crNormalized: Int,
        val crLiteralNormalized: Int,
    )

    data class ReadbackVerdict(
        val verify: String,
        val note: String? = null,
        /** r33.1 VF-7: true=确认落地，false=未落地/不匹配，null=无法判定（密码框/截断） */
        val applied: Boolean? = null,
    )

    /**
     * 真换行只给 textMultiLine 输入框；单行框把换行/制表符压成空格，避免回车被 IME 当成提交。
     * 含换行/制表符的多行内容必须走剪贴板粘贴，逐字符按键会吞 \t、把 \n 变成 ENTER。
     * r33.1 VF-5: 实际 \r/\r\n 和调用方误传的字面量 "\\r"（可见的反斜杠+r）都在注入前归一为 \n。
     */
    fun plan(input: String, multiline: Boolean?): TextInjectionPlan {
        val actualCr = input.count { it == '\r' }
        var normalized = input.replace("\r\n", "\n").replace('\r', '\n')
        var literalCr = 0
        val literalCrlf = Regex("""\\r\\n""")
        literalCr += literalCrlf.findAll(normalized).count()
        if (literalCr > 0) normalized = literalCrlf.replace(normalized, "\n")
        val literalCrOnly = Regex("""\\r""")
        val crOnlyCount = literalCrOnly.findAll(normalized).count()
        literalCr += crOnlyCount
        if (crOnlyCount > 0) normalized = literalCrOnly.replace(normalized, "\n")
        val newlines = normalized.count { it == '\n' }
        val tabs = normalized.count { it == '\t' }
        val hasShape = newlines > 0 || tabs > 0
        val flattened = hasShape && multiline == false
        val sent = if (flattened) {
            normalized.replace(Regex("[\\n\\t]+"), " ")
        } else {
            normalized
        }
        val policy = when {
            !hasShape -> "as_is"
            flattened -> "flattened_single_line"
            multiline == true -> "multiline_clipboard"
            else -> "unknown_multiline_paste"
        }
        val needsClipboard = sent.any { it.code > 127 } || (hasShape && multiline != false)
        return TextInjectionPlan(
            sent = sent,
            mode = if (needsClipboard) "paste" else "keys",
            policy = policy,
            multiline = multiline,
            newlinesFlattened = if (flattened) newlines else 0,
            tabsFlattened = if (flattened) tabs else 0,
            crNormalized = actualCr + literalCr,
            crLiteralNormalized = literalCr,
        )
    }

    fun selfCheck(focus: FocusText?): FocusSelfCheck {
        if (focus == null || focus.password || !focus.focused) return FocusSelfCheck.UNKNOWN
        return when (focus.liveFocus) {
            true -> FocusSelfCheck.LIVE
            false -> FocusSelfCheck.STALE
            null -> FocusSelfCheck.UNKNOWN
        }
    }

    fun emptyContentVerdict(): ReadbackVerdict =
        ReadbackVerdict("match", "empty_content", applied = true)

    /**
     * r34.1 VF-8: 只有“完全没落地”（字段原文没变）才允许补一次 tap 重试；
     * 部分落地/截断重试会重复插入内容，因此禁止。
     */
    fun shouldRefocusRetry(sent: String, before: FocusText?, after: FocusText?): Boolean {
        if (sent.isEmpty() || before == null || after == null) return false
        if (before.password || after.password || before.truncated || after.truncated) return false
        if (!before.focused) return false
        return after.text == before.text
    }

    /**
     * 回读校验：字段原文可能带旧内容或光标在中间，因此要求“回读文本包含本次注入文本”且相对注入前有变化；
     * 密码框不回读文本，直接标记 suppressed；读不到焦点节点标记 unavailable 且 applied=false（VF-7）。
     */
    fun verify(
        sent: String,
        before: FocusText?,
        after: FocusText?,
        selfCheck: FocusSelfCheck = FocusSelfCheck.UNKNOWN,
    ): ReadbackVerdict {
        if (sent.isEmpty()) return emptyContentVerdict()
        if (after == null) {
            val note = if (before != null) "focus_lost_after_injection" else "focus_not_found"
            return ReadbackVerdict("unavailable", note, applied = false)
        }
        if (after.password) return ReadbackVerdict("suppressed", "password_field", applied = null)
        if (after.truncated && sent.length > after.text.length) {
            return ReadbackVerdict("unavailable", "readback_truncated", applied = null)
        }
        val beforeText = before?.takeIf { !it.password }?.text
        val changed = beforeText == null || after.text != beforeText
        return if (after.text.contains(sent) && changed) {
            ReadbackVerdict("match", applied = true)
        } else {
            val unchanged = beforeText != null && after.text == beforeText
            val note = when {
                // r34.1 VF-8: 树报 focused=true 但字段一字未动 = 切后台恢复后的假聚焦，不是换行/长度问题
                before?.focused == true && unchanged -> "field_reports_focused_but_paste_not_landed"
                before?.focused == true && selfCheck == FocusSelfCheck.STALE ->
                    "field_reports_focused_but_paste_not_landed"
                else -> null
            }
            ReadbackVerdict("mismatch", note, applied = false)
        }
    }

    /** 回读失败预览：把换行/制表符显式显示出来，避免在返回里看不见是否被吞。 */
    fun preview(text: String, max: Int = 180): String = buildString {
        val shown = text.take(max)
        for (ch in shown) {
            when (ch) {
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
        if (text.length > max) append("…(+${text.length - max})")
    }
}