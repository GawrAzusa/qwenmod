package me.rerere.rikkahub.vscreen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HandoffPolicyTest {
    @Test
    fun `focus guard skips handoff when main foreground is unchanged`() {
        val flags = HandoffPolicy.FLAG_FOCUS_GUARD
        assertFalse(HandoffPolicy.shouldHandoff("com.tencent.mm", "com.tencent.mm", flags))
        assertTrue(HandoffPolicy.shouldHandoff("com.tencent.mm", "com.android.launcher", flags))
        // 拿不到基线时保守选择不打断
        assertFalse(HandoffPolicy.shouldHandoff("", "com.tencent.mm", flags))
    }

    @Test
    fun `focus guard off always allows handoff`() {
        assertTrue(HandoffPolicy.shouldHandoff("com.tencent.mm", "com.tencent.mm", 0))
    }

    @Test
    fun `recents hygiene keeps apps the user already had`() {
        assertEquals(
            HandoffPolicy.RecentsFate.KEEP,
            HandoffPolicy.recentsFate(true, HandoffPolicy.FLAG_RECENTS_HYGIENE),
        )
        assertEquals(
            HandoffPolicy.RecentsFate.FINISH,
            HandoffPolicy.recentsFate(false, HandoffPolicy.FLAG_RECENTS_HYGIENE),
        )
        // 关闭 recents 卫生则全部保留
        assertEquals(HandoffPolicy.RecentsFate.KEEP, HandoffPolicy.recentsFate(false, 0))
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