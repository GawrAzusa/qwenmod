package me.rerere.rikkahub.vscreen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HandoffPolicyTest {
    private val guard = HandoffPolicy.FLAG_FOCUS_GUARD
    private val target = "com.bilibili.app"
    private val before = "me.rerere.rikkahub.mod"

    private fun decide(
        samples: List<String> = listOf(target, target),
        targets: Set<String> = setOf(target),
        state: HandoffPolicy.MainState = HandoffPolicy.MainState(),
        baseline: String = before,
        flags: Int = guard,
    ) = HandoffPolicy.decideHandoff(baseline, samples, targets, state, flags)

    @Test
    fun `vr9 allows handoff only when main switched to target app and guards are clean`() {
        val d = decide()
        assertTrue(d.allow)
        assertEquals(HandoffPolicy.HandoffReason.ALLOW, d.reason)
        assertEquals(target, d.mainForegroundNow)
    }

    @Test
    fun `vr9 fail closed matrix`() {
        // guard 关闭保持旧语义：始终允许移交
        assertTrue(decide(samples = listOf(before, before), flags = 0).allow)
        assertEquals(
            HandoffPolicy.HandoffReason.GUARD_OFF,
            decide(samples = listOf(before, before), flags = 0).reason,
        )

        assertEquals(HandoffPolicy.HandoffReason.NO_BASELINE, decide(baseline = "").reason)
        assertEquals(HandoffPolicy.HandoffReason.NO_SAMPLE, decide(samples = listOf(target)).reason)
        assertEquals(HandoffPolicy.HandoffReason.NO_SAMPLE, decide(samples = listOf(target, "")).reason)
        // 切换期 topResumedActivity 抖动：两次采样不同 -> 静默销毁
        assertEquals(
            HandoffPolicy.HandoffReason.JITTER,
            decide(samples = listOf(target, before)).reason,
        )
        assertEquals(
            HandoffPolicy.HandoffReason.UNCHANGED,
            decide(samples = listOf(before, before)).reason,
        )
        assertEquals(
            HandoffPolicy.HandoffReason.NO_TARGET,
            decide(targets = emptySet()).reason,
        )
        // 主屏回到桌面：即使误把 launcher 当目标也必须拒绝
        assertEquals(
            HandoffPolicy.HandoffReason.LAUNCHER_TARGET,
            decide(samples = listOf("com.android.launcher", "com.android.launcher"), targets = setOf("com.android.launcher")).reason,
        )
        // 主屏切到别的 App，不是要移交的 App
        assertEquals(
            HandoffPolicy.HandoffReason.NOT_TARGET,
            decide(samples = listOf("mark.via", "mark.via"), targets = setOf(target)).reason,
        )
        // 主屏三项检查 + 分屏歧义，全部 fail-closed
        assertEquals(
            HandoffPolicy.HandoffReason.MAIN_GUARD_UNAVAILABLE,
            decide(state = HandoffPolicy.MainState(available = false)).reason,
        )
        assertEquals(
            HandoffPolicy.HandoffReason.SPLIT_AMBIGUOUS,
            decide(state = HandoffPolicy.MainState(splitAmbiguous = true)).reason,
        )
        assertEquals(
            HandoffPolicy.HandoffReason.MAIN_FOCUS_FIELD,
            decide(state = HandoffPolicy.MainState(focusField = true)).reason,
        )
        assertEquals(
            HandoffPolicy.HandoffReason.MAIN_IME,
            decide(state = HandoffPolicy.MainState(imeVisible = true)).reason,
        )
        assertEquals(
            HandoffPolicy.HandoffReason.MAIN_SHADE,
            decide(state = HandoffPolicy.MainState(shadeVisible = true)).reason,
        )
    }

    @Test
    fun `vr9 main guard priority is deterministic`() {
        // 分屏歧义优先于焦点/IME/通知栏
        assertEquals(
            HandoffPolicy.HandoffReason.SPLIT_AMBIGUOUS,
            decide(
                state = HandoffPolicy.MainState(
                    splitAmbiguous = true, focusField = true, imeVisible = true, shadeVisible = true,
                )
            ).reason,
        )
        // 焦点字段 > IME > 通知栏
        assertEquals(
            HandoffPolicy.HandoffReason.MAIN_FOCUS_FIELD,
            decide(state = HandoffPolicy.MainState(focusField = true, imeVisible = true, shadeVisible = true)).reason,
        )
        assertEquals(
            HandoffPolicy.HandoffReason.MAIN_IME,
            decide(state = HandoffPolicy.MainState(imeVisible = true, shadeVisible = true)).reason,
        )
    }

    @Test
    fun `vr8 exit mapping covers handoff discard standard and hygiene combinations`() {
        // 非 app 任务（home/recents/assistant）：不管是否移交都随屏关闭
        for (handoff in listOf(false, true)) {
            for (preExisting in listOf(false, true)) {
                for (flags in listOf(0, HandoffPolicy.FLAG_RECENTS_HYGIENE)) {
                    assertEquals(
                        HandoffPolicy.TaskExit.CLOSE,
                        HandoffPolicy.taskExit(handoff, standard = false, wasOnMainBeforeLaunch = preExisting, flags = flags),
                    )
                }
            }
        }
        // 不移交（含 fail-closed 静默销毁）：用户原本在用的 App 退回主屏后台保留现场（r41 #7）；
        // Agent 新开的 App 仍走 retire 出口，不能只写 discarded
        assertEquals(
            HandoffPolicy.TaskExit.KEEP_BEHIND,
            HandoffPolicy.taskExit(false, standard = true, wasOnMainBeforeLaunch = true, flags = HandoffPolicy.DEFAULT_FLAGS),
        )
        assertEquals(
            HandoffPolicy.TaskExit.KEEP_BEHIND,
            HandoffPolicy.taskExit(false, standard = true, wasOnMainBeforeLaunch = true, flags = 0),
        )
        assertEquals(
            HandoffPolicy.TaskExit.DISCARD_RETIRE,
            HandoffPolicy.taskExit(false, standard = true, wasOnMainBeforeLaunch = false, flags = 0),
        )
        // 移交：用户在用的 App 保留后台；Agent 新开的 App 在 recents 卫生开启时 finish
        assertEquals(
            HandoffPolicy.TaskExit.KEEP_BEHIND,
            HandoffPolicy.taskExit(true, standard = true, wasOnMainBeforeLaunch = true, flags = HandoffPolicy.FLAG_RECENTS_HYGIENE),
        )
        assertEquals(
            HandoffPolicy.TaskExit.RETIRE_FINISH,
            HandoffPolicy.taskExit(true, standard = true, wasOnMainBeforeLaunch = false, flags = HandoffPolicy.FLAG_RECENTS_HYGIENE),
        )
        assertEquals(
            HandoffPolicy.TaskExit.KEEP_BEHIND,
            HandoffPolicy.taskExit(true, standard = true, wasOnMainBeforeLaunch = false, flags = 0),
        )
    }

    @Test
    fun `vr8 fate labels expose the real discard exit`() {
        assertEquals("closed", HandoffPolicy.taskFateLabel(HandoffPolicy.TaskExit.CLOSE, "ignored"))
        assertEquals("discarded(finished)", HandoffPolicy.taskFateLabel(HandoffPolicy.TaskExit.DISCARD_RETIRE, "finished"))
        assertEquals("discarded(closed)", HandoffPolicy.taskFateLabel(HandoffPolicy.TaskExit.DISCARD_RETIRE, "closed"))
        assertEquals("finished", HandoffPolicy.taskFateLabel(HandoffPolicy.TaskExit.RETIRE_FINISH, "finished"))
        assertEquals("kept", HandoffPolicy.taskFateLabel(HandoffPolicy.TaskExit.KEEP_BEHIND, "kept"))
    }

    @Test
    fun `vr7 overlay counter excludes ime and system bars`() {
        fun win(
            type: Int = HandoffPolicy.WINDOW_TYPE_APPLICATION,
            pkg: String,
            area: Long,
            focused: Boolean = false,
            active: Boolean = false,
            title: String = "",
        ) = HandoffPolicy.WindowSig(type, pkg, title, area, focused, active)

        val main = win(pkg = target, area = 1080L * 2400L, focused = false)
        val imeByType = win(
            type = HandoffPolicy.WINDOW_TYPE_INPUT_METHOD,
            pkg = "com.sohu.inputmethod.sogou",
            area = 1080L * 800L,
            focused = true,
        )
        val imeByPackage = win(pkg = "com.google.android.inputmethod.latin", area = 1080L * 800L, focused = true)
        val imeByTitle = win(pkg = "com.vendor.soft", title = "InputMethod", area = 1080L * 700L, focused = true)
        val statusBar = win(
            type = HandoffPolicy.WINDOW_TYPE_SYSTEM,
            pkg = "com.android.systemui",
            title = "StatusBar",
            area = 1080L * 80L,
            focused = true,
        )
        val navBar = win(type = HandoffPolicy.WINDOW_TYPE_SYSTEM, pkg = "com.android.systemui", area = 1080L * 120L)
        val dialog = win(pkg = target, area = 900L * 1200L, focused = true)
        val dialog2 = win(pkg = "com.android.permissioncontroller", area = 800L * 900L, active = true)
        val tinyUnfocused = win(pkg = target, area = 100L * 100L)
        val tinyFocused = win(pkg = target, area = 100L * 100L, focused = true)
        val shade = win(
            type = HandoffPolicy.WINDOW_TYPE_SYSTEM,
            pkg = "com.android.systemui",
            title = "NotificationShade",
            area = 1080L * 2400L,
            focused = true,
        )

        // 键盘是独立 window，绝不能算成弹窗
        assertEquals(0, HandoffPolicy.countOverlayWindows(listOf(main, imeByType)))
        assertEquals(0, HandoffPolicy.countOverlayWindows(listOf(main, imeByPackage)))
        assertEquals(0, HandoffPolicy.countOverlayWindows(listOf(main, imeByTitle)))
        // 状态栏/导航栏/通知栏是 SystemUI，不算弹窗
        assertEquals(0, HandoffPolicy.countOverlayWindows(listOf(main, statusBar, navBar)))
        assertEquals(0, HandoffPolicy.countOverlayWindows(listOf(main, shade)))
        // 真弹窗与键盘同时存在时只数弹窗
        assertEquals(1, HandoffPolicy.countOverlayWindows(listOf(main, imeByType, dialog)))
        assertEquals(2, HandoffPolicy.countOverlayWindows(listOf(main, dialog, dialog2, imeByType)))
        // 无遮罩语义的小浮层不计数，聚焦的小浮层才算
        assertEquals(0, HandoffPolicy.countOverlayWindows(listOf(main, tinyUnfocused)))
        assertEquals(1, HandoffPolicy.countOverlayWindows(listOf(main, tinyFocused)))
        // 只有键盘时没有主窗口，也不产生遮罩计数
        assertEquals(0, HandoffPolicy.countOverlayWindows(listOf(imeByType)))
    }

    @Test
    fun `vr7 ime and shade predicates handle package and size cases`() {
        assertTrue(HandoffPolicy.isImeWindow(HandoffPolicy.WindowSig(HandoffPolicy.WINDOW_TYPE_INPUT_METHOD, "x", area = 1L)))
        assertTrue(HandoffPolicy.isImeWindow(HandoffPolicy.WindowSig(HandoffPolicy.WINDOW_TYPE_APPLICATION, "com.sohu.inputmethod.sogou", area = 1L)))
        assertTrue(HandoffPolicy.isImeWindow(HandoffPolicy.WindowSig(HandoffPolicy.WINDOW_TYPE_APPLICATION, "com.samsung.android.honeyboard", area = 1L)))
        assertFalse(HandoffPolicy.isImeWindow(HandoffPolicy.WindowSig(HandoffPolicy.WINDOW_TYPE_APPLICATION, target, area = 1L)))

        val max = 1000L
        assertTrue(HandoffPolicy.isShadeWindow(HandoffPolicy.WindowSig(3, "com.android.systemui", "NotificationShade", 600L), max))
        assertFalse(HandoffPolicy.isShadeWindow(HandoffPolicy.WindowSig(3, "com.android.systemui", "StatusBar", 80L), max))
        assertFalse(HandoffPolicy.isShadeWindow(HandoffPolicy.WindowSig(1, target, "NotificationShade", 800L), max))
    }

    @Test
    fun `vr7 cleanup summary reports idle unavailable instead of timeout`() {
        val r = HandoffCleanupResult(
            idleOk = false,
            dialogsClosed = 1,
            scrollActions = 2,
            backUsed = 1,
            note = "",
        )
        assertEquals("idle=unavailable,dialogs=1,back=1,scroll_top=yes(2)", r.summary())
        val ok = HandoffCleanupResult(
            idleOk = true,
            dialogsClosed = 0,
            scrollActions = 0,
            backUsed = 0,
            note = "",
        )
        assertEquals("idle=ok,dialogs=0,scroll_top=none", ok.summary())
    }

    @Test
    fun `dismiss matcher recognizes permission and ad buttons`() {
        assertTrue(HandoffPolicy.isDismissLabel("不允许", null, null))
        assertTrue(HandoffPolicy.isDismissLabel("以后再说", null, null))
        assertTrue(HandoffPolicy.isDismissLabel("跳过 5", null, null))
        assertTrue(HandoffPolicy.isDismissLabel(null, "Not now", null))
        assertTrue(HandoffPolicy.isDismissLabel(null, null, "com.foo:id/btn_cancel"))
        assertFalse(HandoffPolicy.isDismissLabel("确定", null, "com.foo:id/ok"))
        assertFalse(HandoffPolicy.isDismissLabel("打开", null, null))
    }

    @Test
    fun `strong dismiss only matches skip entries`() {
        assertTrue(HandoffPolicy.isStrongDismissLabel("跳过广告", null, null))
        assertTrue(HandoffPolicy.isStrongDismissLabel("Skip 3s", null, null))
        assertFalse(HandoffPolicy.isStrongDismissLabel("关闭", null, null))
        assertFalse(HandoffPolicy.isStrongDismissLabel("取消", null, null))
        assertFalse(HandoffPolicy.isStrongDismissLabel("确定", null, null))
    }
}