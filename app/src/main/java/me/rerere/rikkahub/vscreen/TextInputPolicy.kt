package me.rerere.rikkahub.vscreen

/** r33 VF-1: 文本注入规划与回读校验（纯逻辑，便于单测）。 */
internal object TextInputPolicy {
    const val TYPE_TEXT_FLAG_MULTI_LINE = 0x00020000

    /** r34.2 VF-8: 写撤探针使用的罕见哨兵；碰撞由全文严格相等比较兜底。 */
    const val FOCUS_PROBE_SENTINEL = "_q"

    data class FocusText(
        val password: Boolean,
        val multiline: Boolean?,
        val text: String,
        val truncated: Boolean = false,
        val focused: Boolean = true,
        /** r34.1 VF-8: inspectFocus 的树/窗口静态字段，仅作诊断，不再当输入通路探针 */
        val liveFocus: Boolean? = null,
        /** r34.2 VF-8: 光标/选区（-1 表示不可用）；只有折叠光标才能安全做写撤探针 */
        val selectionStart: Int = -1,
        val selectionEnd: Int = -1,
    )

    /**
     * r35 VF-8: 写撤探针结论。
     * LIVE/STALE = 实测结论；SKIPPED = 按设计未探（未触发恢复硬事件或字段不适合安全探针）；
     * UNAVAILABLE = 决定探了但无可靠结论（哨兵注入失败/回读不可读/回读异形变化）。
     */
    enum class FocusProbe { LIVE, STALE, SKIPPED, UNAVAILABLE }

    /** r34.2 VF-8: 哨兵注入后的回读分类，严格按全文相等，不做长度差近似。 */
    enum class ProbeReadback { STALE, SENTINEL_LANDED, UNREADABLE, UNEXPECTED }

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

    /**
     * r35 VF-9: 注入返回失败时的统一签名。
     * 无字段且注入前后都读不到焦点（选择器/自绘 app 都可能这样）统一归 focus_not_found；
     * 有字段但注入接口返回 false 才是 injection_failed。
     */
    fun injectionFailedVerdict(before: FocusText?, after: FocusText?): ReadbackVerdict =
        if (before == null && after == null) {
            ReadbackVerdict("unavailable", "focus_not_found", applied = false)
        } else {
            ReadbackVerdict("not_sent", "injection_failed", applied = false)
        }

    /**
     * r34.2 VF-8: 写撤探针前置条件。
     * 只有原文完整可读、非密码框、未截断、光标位置可用且无选区时才安全：否则注入哨兵可能覆盖选区或无法还原。
     */
    fun canProbeFocus(focus: FocusText?): Boolean {
        if (focus == null || focus.password || focus.truncated) return false
        val start = focus.selectionStart
        val end = focus.selectionEnd
        if (start < 0 || end != start) return false
        return start <= focus.text.length
    }

    /** r34.2 VF-8: 在光标处插入哨兵后的期望全文；位置非法返回 null。 */
    fun textWithSentinel(
        original: String,
        cursor: Int,
        sentinel: String = FOCUS_PROBE_SENTINEL,
    ): String? {
        if (cursor !in 0..original.length) return null
        return original.substring(0, cursor) + sentinel + original.substring(cursor)
    }

    /** r34.2 VF-8: 探针回读判读：原文严格相等=STALE；等于原文含哨兵形态=落地；其他=异常。 */
    fun classifyProbeReadback(
        original: String,
        expectedWithSentinel: String?,
        after: String?,
    ): ProbeReadback {
        if (after == null) return ProbeReadback.UNREADABLE
        if (after == original) return ProbeReadback.STALE
        if (expectedWithSentinel != null && after == expectedWithSentinel) {
            return ProbeReadback.SENTINEL_LANDED
        }
        return ProbeReadback.UNEXPECTED
    }

    fun emptyContentVerdict(): ReadbackVerdict =
        ReadbackVerdict("match", "empty_content", applied = true)

    /**
     * r34.2 VF-8: 真值表钉死——首次 mismatch 且字段原文一字未变（且可读/非密码/未截断）
     * 才补一次 tap 重试；不再要求 before.focused，也不拿探针结果门控。
     * 部分落地重试会重复插入内容，因此禁止。
     */
    fun shouldRefocusRetry(sent: String, before: FocusText?, after: FocusText?): Boolean {
        if (sent.isEmpty() || before == null || after == null) return false
        if (before.password || after.password || before.truncated || after.truncated) return false
        return after.text == before.text
    }

    /**
     * r34.2 VF-8: 重试后 note 真值表。
     * match -> refocus_retry, attempt=2；
     * mismatch 且仍一字未变 -> field_reports_focused_but_paste_not_landed；
     * mismatch 且字段已变（部分落地）-> 返回 null，维持原 mismatch 路径，不冒充幻影焦点。
     */
    fun retryNote(
        before: FocusText?,
        afterRetry: FocusText?,
        verdict: ReadbackVerdict,
    ): String? {
        if (verdict.verify == "match") return "refocus_retry, attempt=2"
        if (verdict.verify == "mismatch") {
            val unchanged = before != null && afterRetry != null &&
                !before.password && !afterRetry.password &&
                !before.truncated && !afterRetry.truncated &&
                before.text == afterRetry.text
            return if (unchanged) "field_reports_focused_but_paste_not_landed" else null
        }
        return verdict.note
    }

    /**
     * 回读校验：字段原文可能带旧内容或光标在中间，因此要求“回读文本包含本次注入文本”且相对注入前有变化；
     * 密码框不回读文本，直接标记 suppressed；读不到焦点节点标记 unavailable 且 applied=false（VF-7）。
     * r34.2 VF-8: 只有“一字未变”才标幻影焦点 note；部分落地（已变但不含完整注入文本）返回空 note。
     */
    fun verify(
        sent: String,
        before: FocusText?,
        after: FocusText?,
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
            val note = if (unchanged) "field_reports_focused_but_paste_not_landed" else null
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