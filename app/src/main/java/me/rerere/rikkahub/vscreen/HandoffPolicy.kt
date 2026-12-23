package me.rerere.rikkahub.vscreen

/**
 * r32: 虚拟屏回合结束移交策略（VR-2 / VR-3 / VR-4）。
 * 位标记由 app 侧 VirtualScreenManager 传入 shell 侧 VirtualScreenUserService。
 */
internal object HandoffPolicy {
    const val FLAG_IDLE = 1 shl 0
    const val FLAG_DISMISS_DIALOGS = 1 shl 1
    const val FLAG_SCROLL_TOP = 1 shl 2
    const val FLAG_RECENTS_HYGIENE = 1 shl 3
    const val FLAG_FOCUS_GUARD = 1 shl 4

    const val FLAGS_CLEANUP = FLAG_IDLE or FLAG_DISMISS_DIALOGS or FLAG_SCROLL_TOP
    const val DEFAULT_FLAGS = FLAGS_CLEANUP or FLAG_RECENTS_HYGIENE or FLAG_FOCUS_GUARD

    enum class RecentsFate { KEEP, FINISH }

    /**
     * VR-4: 只有主屏前台 App 相对建屏时发生变化才移交；没变化（用户还在原页面/正在输入）
     * 就静默销毁虚拟屏，不移动任务、不抢焦点。关闭开关时始终允许移交。
     * 拿不到前后前台包名时按“未变化”处理，保守选择不打断。
     */
    fun shouldHandoff(mainForegroundAtCreate: String?, mainForegroundNow: String?, flags: Int): Boolean {
        if ((flags and FLAG_FOCUS_GUARD) == 0) return true
        val before = mainForegroundAtCreate?.trim().orEmpty()
        val after = mainForegroundNow?.trim().orEmpty()
        return before.isNotEmpty() && after.isNotEmpty() && before != after
    }

    /**
     * VR-3: 用户原本就在用（主屏 recents/后台已有该 App 的任务）→ 保留现场；
     * Agent 新开的跑腿 App → 移交后 finish 掉，不污染 recents。
     */
    fun recentsFate(wasOnMainBeforeLaunch: Boolean, flags: Int): RecentsFate {
        if ((flags and FLAG_RECENTS_HYGIENE) == 0) return RecentsFate.KEEP
        return if (wasOnMainBeforeLaunch) RecentsFate.KEEP else RecentsFate.FINISH
    }

    private val DISMISS_EXACT = setOf(
        "不允许", "拒绝", "取消", "关闭", "我知道了", "知道了",
        "以后再说", "暂不", "暂不开启", "下次再说", "不用了", "不同意",
        "deny", "don't allow", "dont allow", "cancel", "close", "dismiss",
        "not now", "later", "got it", "no thanks",
    )

    private val SKIP_PREFIXES = listOf("跳过", "skip")

    private val DISMISS_ID = Regex("""(^|_)(deny|cancel|close|negative|skip|dismiss|later|not_now)($|_)""")

    /** 弹窗/权限框/广告上的关闭类按钮文案或 resource-id。 */
    fun isDismissLabel(text: String?, desc: String?, resId: String?): Boolean {
        val raw = (text?.takeIf { it.isNotBlank() } ?: desc.orEmpty()).trim().lowercase()
        val normalized = raw.replace(Regex("""\s+"""), " ")
        if (normalized in DISMISS_EXACT) return true
        if (SKIP_PREFIXES.any { normalized.startsWith(it) }) return true
        if (normalized.contains("not now") || normalized.contains("no thanks") ||
            normalized.contains("don't allow") || normalized.contains("do not allow")
        ) return true
        val idName = resId.orEmpty().trim().lowercase().substringAfterLast('/')
        return idName.isNotEmpty() && DISMISS_ID.containsMatchIn(idName)
    }

    /** 全屏广告/开屏页里只点明确的“跳过”入口，避免误点普通页面自己的关闭/取消按钮。 */
    fun isStrongDismissLabel(text: String?, desc: String?, resId: String?): Boolean {
        val raw = (text?.takeIf { it.isNotBlank() } ?: desc.orEmpty()).trim().lowercase()
        val normalized = raw.replace(Regex("""\s+"""), " ")
        if (SKIP_PREFIXES.any { normalized.startsWith(it) }) return true
        val idName = resId.orEmpty().trim().lowercase().substringAfterLast('/')
        return idName.isNotEmpty() && Regex("""(^|_)skip($|_)""").containsMatchIn(idName)
    }
}