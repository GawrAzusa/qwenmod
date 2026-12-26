package me.rerere.rikkahub.vscreen

/**
 * r32/r36: 虚拟屏回合结束移交策略（VR-2 / VR-3 / VR-4 / VR-7 / VR-8 / VR-9）。
 * 位标记由 app 侧 VirtualScreenManager 传入 shell 侧 VirtualScreenUserService。
 * 本文件保持纯逻辑（不依赖 Android 类），便于单测覆盖判据矩阵。
 */
internal object HandoffPolicy {
    const val FLAG_IDLE = 1 shl 0
    const val FLAG_DISMISS_DIALOGS = 1 shl 1
    const val FLAG_SCROLL_TOP = 1 shl 2
    const val FLAG_RECENTS_HYGIENE = 1 shl 3
    const val FLAG_FOCUS_GUARD = 1 shl 4

    const val FLAGS_CLEANUP = FLAG_IDLE or FLAG_DISMISS_DIALOGS or FLAG_SCROLL_TOP
    const val DEFAULT_FLAGS = FLAGS_CLEANUP or FLAG_RECENTS_HYGIENE or FLAG_FOCUS_GUARD

    // 与 android.view.accessibility.AccessibilityWindowInfo.TYPE_* 保持一致
    const val WINDOW_TYPE_APPLICATION = 1
    const val WINDOW_TYPE_INPUT_METHOD = 2
    const val WINDOW_TYPE_SYSTEM = 3
    const val WINDOW_TYPE_ACCESSIBILITY_OVERLAY = 4
    const val WINDOW_TYPE_SPLIT_SCREEN_DIVIDER = 5

    enum class RecentsFate { KEEP, FINISH }

    /** r36 VR-8: 每个虚拟屏任务销毁/移交时的唯一出口映射。 */
    enum class TaskExit { CLOSE, KEEP_BEHIND, RETIRE_FINISH, DISCARD_RETIRE }

    enum class HandoffReason {
        ALLOW,
        GUARD_OFF,
        NO_BASELINE,
        NO_SAMPLE,
        JITTER,
        UNCHANGED,
        NO_TARGET,
        NOT_TARGET,
        LAUNCHER_TARGET,
        MAIN_GUARD_UNAVAILABLE,
        SPLIT_AMBIGUOUS,
        MAIN_FOCUS_FIELD,
        MAIN_IME,
        MAIN_SHADE,
    }

    data class HandoffDecision(
        val allow: Boolean,
        val reason: HandoffReason,
        val mainForegroundNow: String = "",
    )

    /** r36 VR-9: 主屏人工占用状态；任何一项为 true 都 fail-closed 不移交。 */
    data class MainState(
        val available: Boolean = true,
        val splitAmbiguous: Boolean = false,
        val focusField: Boolean = false,
        val imeVisible: Boolean = false,
        val shadeVisible: Boolean = false,
    )

    /** r36 VR-7: 无障碍窗口的纯逻辑签名（ScreenInspect 从 AccessibilityWindowInfo 映射）。 */
    data class WindowSig(
        val type: Int,
        val packageName: String,
        val title: String = "",
        val area: Long = 0L,
        val focused: Boolean = false,
        val active: Boolean = false,
    )

    private val HOME_PACKAGES = setOf(
        "com.android.launcher",
        "com.android.launcher2",
        "com.android.launcher3",
        "com.google.android.apps.nexuslauncher",
        "com.miui.home",
        "com.sec.android.app.launcher",
        "com.oppo.launcher",
        "com.vivo.launcher",
        "com.huawei.android.launcher",
        "com.hihonor.android.launcher",
        "com.meizu.flyme.launcher",
        "com.oneplus.launcher",
        "com.realme.launcher",
    )

    private val IME_PACKAGES = setOf(
        "com.google.android.inputmethod.latin",
        "com.android.inputmethod.latin",
        "com.sohu.inputmethod.sogou",
        "com.sohu.inputmethod.sogou.xiaomi",
        "com.tencent.qqpinyin",
        "com.baidu.input",
        "com.baidu.input_mi",
        "com.iflytek.inputmethod",
        "com.samsung.android.honeyboard",
        "com.touchtype.swiftkey",
        "com.emoji.keyboard.touchpal",
        "com.cootek.smartinputv5",
        "com.kingsoft.input",
        "com.wandoujia.inputmethod",
    )

    private val IME_PACKAGE_MARKERS = listOf(
        "inputmethod", "keyboard", "honeyboard", "qqpinyin", "baidu.input", "iflytek",
    )

    fun looksLikeLauncher(packageName: String?): Boolean {
        val p = packageName?.trim()?.lowercase().orEmpty()
        if (p.isEmpty()) return false
        return p in HOME_PACKAGES || p.contains("launcher") || p.contains(".home")
    }

    /**
     * r36 VR-9: 主屏前台 App 判定矩阵（fail-closed）。
     * - guard 关闭：保持旧语义，始终允许移交。
     * - guard 开启：必须有稳定双采样、主屏前台已切到虚拟屏上准备移交的 App（排除 Launcher），
     *   且主屏没有分屏歧义/焦点输入框/IME/通知栏占用；任何不确定都拒绝并静默销毁。
     */
    fun decideHandoff(
        mainForegroundAtCreate: String?,
        foregroundSamples: List<String>,
        handoffPackages: Set<String>,
        mainState: MainState,
        flags: Int,
    ): HandoffDecision {
        if ((flags and FLAG_FOCUS_GUARD) == 0) {
            return HandoffDecision(true, HandoffReason.GUARD_OFF)
        }
        val before = mainForegroundAtCreate?.trim().orEmpty()
        val samples = foregroundSamples.map { it.trim() }
        val after = samples.lastOrNull().orEmpty()
        if (before.isEmpty()) return HandoffDecision(false, HandoffReason.NO_BASELINE, after)
        if (samples.size < 2 || samples.any { it.isEmpty() }) {
            return HandoffDecision(false, HandoffReason.NO_SAMPLE, after)
        }
        if (samples.distinct().size > 1) return HandoffDecision(false, HandoffReason.JITTER, after)
        if (after == before) return HandoffDecision(false, HandoffReason.UNCHANGED, after)
        val targets = handoffPackages.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        if (targets.isEmpty()) return HandoffDecision(false, HandoffReason.NO_TARGET, after)
        if (looksLikeLauncher(after)) return HandoffDecision(false, HandoffReason.LAUNCHER_TARGET, after)
        if (after !in targets) return HandoffDecision(false, HandoffReason.NOT_TARGET, after)
        if (!mainState.available) return HandoffDecision(false, HandoffReason.MAIN_GUARD_UNAVAILABLE, after)
        if (mainState.splitAmbiguous) return HandoffDecision(false, HandoffReason.SPLIT_AMBIGUOUS, after)
        if (mainState.focusField) return HandoffDecision(false, HandoffReason.MAIN_FOCUS_FIELD, after)
        if (mainState.imeVisible) return HandoffDecision(false, HandoffReason.MAIN_IME, after)
        if (mainState.shadeVisible) return HandoffDecision(false, HandoffReason.MAIN_SHADE, after)
        return HandoffDecision(true, HandoffReason.ALLOW, after)
    }

    /**
     * VR-3: 用户原本就在用（主屏 recents/后台已有该 App 的任务）→ 保留现场；
     * Agent 新开的跑腿 App → 移交后 finish 掉，不污染 recents。
     */
    fun recentsFate(wasOnMainBeforeLaunch: Boolean, flags: Int): RecentsFate {
        if ((flags and FLAG_RECENTS_HYGIENE) == 0) return RecentsFate.KEEP
        return if (wasOnMainBeforeLaunch) RecentsFate.KEEP else RecentsFate.FINISH
    }

    /**
     * r36 VR-8: 任务出口映射。
     * - 非 app 任务（home/recents/assistant）永远随屏关闭；
     * - 不移交时，app 任务也必须走与 finished 相同的 retire 出口，不再只写 discarded 后留给 recents；
     * - 移交时按 recents 卫生策略保留后台或 finish。
     */
    fun taskExit(
        handoff: Boolean,
        standard: Boolean,
        wasOnMainBeforeLaunch: Boolean,
        flags: Int,
    ): TaskExit {
        if (!standard) return TaskExit.CLOSE
        if (!handoff) {
            // r41 #7: 用户在用的既有任务不能因为没触发移交就一起关掉，退回主屏后台保留现场
            return if (wasOnMainBeforeLaunch) TaskExit.KEEP_BEHIND else TaskExit.DISCARD_RETIRE
        }
        return when (recentsFate(wasOnMainBeforeLaunch, flags)) {
            RecentsFate.KEEP -> TaskExit.KEEP_BEHIND
            RecentsFate.FINISH -> TaskExit.RETIRE_FINISH
        }
    }

    /** 把任务出口结果映射为 finishDisplay 摘要里的 fate 文本；discarded 带真实出口结果便于验收。 */
    fun taskFateLabel(exit: TaskExit, operationResult: String): String = when (exit) {
        TaskExit.CLOSE -> "closed"
        TaskExit.KEEP_BEHIND -> operationResult
        TaskExit.RETIRE_FINISH -> operationResult
        TaskExit.DISCARD_RETIRE -> "discarded(${operationResult.ifEmpty { "?" }})"
    }

    /** r36 VR-7: IME 常以独立 window 出现，必须按 type/包名/title 排除，不能当遮罩计数。 */
    fun isImeWindow(window: WindowSig): Boolean {
        if (window.type == WINDOW_TYPE_INPUT_METHOD) return true
        val pkg = window.packageName.trim().lowercase()
        if (pkg.isEmpty()) {
            val title = window.title.trim().lowercase()
            return title.contains("inputmethod") || title.contains("keyboard") || title.contains("键盘")
        }
        if (pkg in IME_PACKAGES) return true
        if (IME_PACKAGE_MARKERS.any { pkg.contains(it) }) return true
        val title = window.title.trim().lowercase()
        return title.contains("inputmethod") || title.contains("keyboard") || title.contains("键盘")
    }

    fun isSystemUiWindow(packageName: String?): Boolean {
        val pkg = packageName?.trim()?.lowercase().orEmpty()
        return pkg == "com.android.systemui" || pkg.endsWith(".systemui")
    }

    /** 主屏通知栏/快捷设置是否展开。系统栏小条不算；全屏或半屏 SystemUI 视作占用。 */
    fun isShadeWindow(window: WindowSig, maxArea: Long): Boolean {
        if (maxArea <= 0L || window.area < maxArea * 50L / 100L) return false
        val title = window.title.trim().lowercase()
        val titleSaysShade = title.contains("notification") || title.contains("shade") ||
            title.contains("quick") || title.contains("statusbar")
        val pkg = window.packageName.trim()
        val systemUi = isSystemUiWindow(pkg)
        if (!systemUi) {
            // window.root 拿不到包名时允许按 title 兜底（更保守，宁可拒绝移交）
            if (pkg.isNotEmpty() || !titleSaysShade) return false
        }
        return title.isEmpty() || titleSaysShade
    }

    /** 非 IME、非 SystemUI 的最大面积为该屏主窗口。 */
    fun mainWindowIndex(windows: List<WindowSig>): Int? {
        var bestIdx = -1
        var bestArea = 0L
        for (i in windows.indices) {
            val w = windows[i]
            if (w.area <= 0L) continue
            if (isImeWindow(w) || isSystemUiWindow(w.packageName)) continue
            if (w.type == WINDOW_TYPE_SPLIT_SCREEN_DIVIDER) continue
            if (w.area > bestArea) {
                bestArea = w.area
                bestIdx = i
            }
        }
        return bestIdx.takeIf { it >= 0 }
    }

    /**
     * r36 VR-7: 遮罩语义判定。
     * 主窗口、IME、SystemUI（状态栏/导航栏/通知栏）、分屏分隔线都不算遮罩；
     * 其余 application/system/accessibility overlay 窗口，聚焦/活跃或面积达到主窗口 10% 才计数。
     */
    fun isOverlayWindow(windows: List<WindowSig>, index: Int): Boolean {
        val w = windows.getOrNull(index) ?: return false
        if (index == mainWindowIndex(windows)) return false
        if (w.area <= 0L) return false
        if (isImeWindow(w) || isSystemUiWindow(w.packageName)) return false
        if (w.type == WINDOW_TYPE_SPLIT_SCREEN_DIVIDER) return false
        val mainArea = mainWindowIndex(windows)?.let { windows[it].area } ?: 0L
        return when (w.type) {
            WINDOW_TYPE_APPLICATION, WINDOW_TYPE_SYSTEM, WINDOW_TYPE_ACCESSIBILITY_OVERLAY ->
                w.focused || w.active || (mainArea > 0L && w.area >= mainArea * 10L / 100L)
            else -> false
        }
    }

    fun countOverlayWindows(windows: List<WindowSig>): Int =
        windows.indices.count { isOverlayWindow(windows, it) }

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