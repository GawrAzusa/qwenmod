package me.rerere.rikkahub.vscreen

import android.view.Display
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayPowerPolicyTest {

    /** 默认是 Android 14 上一块醒着的独立虚拟屏 */
    private fun state(
        sdkInt: Int = 34,
        reported: Int = Display.STATE_ON,
        projectionPaused: Boolean = false,
        groupInteractive: Boolean? = true.takeIf { sdkInt >= 34 },
        globalInteractive: Boolean? = true,
    ) = DisplayPowerPolicy.resolveState(sdkInt, reported, projectionPaused, groupInteractive, globalInteractive)

    // Android 15 及以下，挂着 Surface 的虚拟屏熄灭后 Display.getState() 仍是 ON
    @Test
    fun `display reporting on is asleep once its projection is paused`() {
        for (sdkInt in 31..36) {
            assertEquals("sdk=$sdkInt", Display.STATE_OFF, state(sdkInt, projectionPaused = true))
        }
    }

    // 主屏息屏显示时同组虚拟屏收到的是 DOZE 而不是 OFF，不会触发暂停回调
    @Test
    fun `display reporting on is asleep when its power group is not interactive`() {
        assertEquals(Display.STATE_OFF, state(groupInteractive = false))
        for (sdkInt in 30..33) {
            assertEquals("sdk=$sdkInt", Display.STATE_OFF, state(sdkInt, globalInteractive = false))
        }
    }

    // Android 11 通话贴耳熄屏会暂停所有屏的投影，但系统没有睡，输入仍会送达
    @Test
    fun `android 11 display paused by the proximity sensor is still awake`() {
        assertEquals(Display.STATE_ON, state(sdkInt = 30, projectionPaused = true))
        assertEquals(Display.STATE_OFF, state(sdkInt = 30, projectionPaused = true, globalInteractive = false))
    }

    @Test
    fun `paused is trusted when the power state cannot be read`() {
        for (sdkInt in listOf(30, 33, 34)) {
            val paused = state(sdkInt, projectionPaused = true, groupInteractive = null, globalInteractive = null)
            assertEquals("sdk=$sdkInt", Display.STATE_OFF, paused)
        }
    }

    @Test
    fun `reported state is kept when nothing says the display sleeps`() {
        for (reported in listOf(Display.STATE_ON, Display.STATE_UNKNOWN, Display.STATE_OFF, Display.STATE_DOZE)) {
            assertEquals(reported, state(reported = reported))
            assertEquals(reported, state(reported = reported, groupInteractive = null, globalInteractive = null))
        }
        assertEquals(Display.STATE_DOZE, state(reported = Display.STATE_DOZE, groupInteractive = false))
    }

    // 操作前 UNKNOWN 按没有睡眠迹象放行，唤醒后同样的 UNKNOWN 不能反过来说成唤不醒
    @Test
    fun `display without any sign of sleep counts as woken`() {
        for ((after, label) in listOf(Display.STATE_ON to "ON", Display.STATE_UNKNOWN to "UNKNOWN(0)")) {
            val woken = DisplayPowerPolicy.wakeOutcome(Display.STATE_OFF, after, hasOwnDisplayGroup = true)
            assertTrue(woken.notice, woken.awake)
            assertTrue(woken.notice, "display_state=$label" in woken.notice)
        }
    }

    // 系统报不出状态的屏，睡没睡全看暂停回调和电源组
    @Test
    fun `display that never reports its state sleeps and wakes by the other signals`() {
        val asleep = state(reported = Display.STATE_UNKNOWN, projectionPaused = true, groupInteractive = false)
        assertTrue(DisplayPowerPolicy.isAsleep(asleep))

        val woken = state(reported = Display.STATE_UNKNOWN)
        assertFalse(DisplayPowerPolicy.isAsleep(woken))
        assertTrue(DisplayPowerPolicy.wakeOutcome(asleep, woken, hasOwnDisplayGroup = true).awake)
    }

    @Test
    fun `display still asleep after a wake attempt is a failure`() {
        for (after in listOf(Display.STATE_OFF, Display.STATE_DOZE, Display.STATE_DOZE_SUSPEND)) {
            val outcome = DisplayPowerPolicy.wakeOutcome(Display.STATE_OFF, after, hasOwnDisplayGroup = true)
            assertFalse("after=$after", outcome.awake)
            assertTrue(outcome.notice, "display_state=" in outcome.notice)
        }
    }

    @Test
    fun `reading an awake display carries no note`() {
        assertEquals(
            DisplayPowerStatus("ON", note = null),
            DisplayPowerPolicy.readOnlyStatus(Display.STATE_ON, hasOwnDisplayGroup = true),
        )
        assertEquals(
            DisplayPowerStatus("UNKNOWN(0)", note = null),
            DisplayPowerPolicy.readOnlyStatus(Display.STATE_UNKNOWN, hasOwnDisplayGroup = false),
        )
    }

    @Test
    fun `reading a display that shares the main power group gives the same reason as a failed action`() {
        val status = DisplayPowerPolicy.readOnlyStatus(Display.STATE_OFF, hasOwnDisplayGroup = false)
        val failedAction = DisplayPowerPolicy.wakeOutcome(Display.STATE_OFF, Display.STATE_OFF, hasOwnDisplayGroup = false)

        assertEquals("OFF", status.label)
        assertTrue(failedAction.notice, status.note!! in failedAction.notice)
    }

    // 读状态时还没试过唤醒，说成唤不醒会让模型白白销毁一块还能用的屏
    @Test
    fun `reading a sleeping display with its own group does not claim a failed wake`() {
        val status = DisplayPowerPolicy.readOnlyStatus(Display.STATE_OFF, hasOwnDisplayGroup = true)

        assertEquals("OFF", status.label)
        assertTrue(status.note, "asleep" in status.note!!)
        assertFalse(status.note, "could not be woken" in status.note)
        assertFalse(status.note, "destroy" in status.note)
    }

    @Test
    fun `failure tells apart a shared power group from a failed wake`() {
        val shared = DisplayPowerPolicy.wakeOutcome(Display.STATE_OFF, Display.STATE_OFF, hasOwnDisplayGroup = false)
        assertFalse(shared.awake)
        assertTrue(shared.notice, "display_state=OFF" in shared.notice)
        assertTrue(shared.notice, "main screen" in shared.notice)

        val own = DisplayPowerPolicy.wakeOutcome(Display.STATE_OFF, Display.STATE_OFF, hasOwnDisplayGroup = true)
        assertFalse(own.notice, "main screen" in own.notice)
    }
}
