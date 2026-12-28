package me.rerere.rikkahub.data.ai.tools.local

import android.provider.AlarmClock
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

class RelativeAlarmFastPathTest {
    private val clock = Clock.fixed(Instant.parse("2026-12-28T00:00:00Z"), ZoneId.of("Asia/Shanghai"))
    private val assistant = Assistant()

    @Test
    fun `unambiguous commands send one request with matching metadata`() {
        assertEquals(listOf(LocalToolOption.TimeInfo, LocalToolOption.Alarms), assistant.localTools)
        for ((text, seconds, kind) in listOf(
            Triple("设置一个5分钟后的闹钟", 300, "alarm"),
            Triple("定个10分钟后的闹钟", 600, "alarm"),
            Triple("帮我设个半小时后的闹钟", 1800, "alarm"),
            Triple("半小时后叫我", 1800, "alarm"),
            Triple("5分钟后叫我", 300, "alarm"),
            Triple("请帮我设个 1 小时后的闹钟！", 3600, "alarm"),
            Triple("一刻钟后叫我起床", 900, "alarm"),
            Triple("设个3分钟的倒计时", 180, "timer"),
            Triple("设置一个45秒计时器", 45, "timer"),
        )) {
            val requests = mutableListOf<SystemClockIntent>()
            val result = checkNotNull(RelativeAlarmFastPath.tryExecute(assistant, text, clock) { requests.add(it) })
            val expected = if (kind == "timer") AlarmClock.ACTION_SET_TIMER else AlarmClock.ACTION_SET_ALARM
            assertEquals(text, expected, requests.single().action)
            assertEquals("alarm_reminder", result.toolName)
            assertEquals("system_clock", result.target)
            assertEquals(kind, result.kind)
            assertEquals(clock.millis() + seconds * 1000L, result.triggerAtMillis)
            assertTrue(result.confirmationText.contains(checkNotNull(result.formattedTime)))
            assertNull(result.error)
        }
    }

    @Test
    fun `no side effects when disabled or when any part is outside the grammar`() {
        val forbidden = SystemClockLauncher { error("unexpected intent") }
        val disabled = assistant.copy(localTools = listOf(LocalToolOption.TimeInfo))
        assertNull(RelativeAlarmFastPath.tryExecute(disabled, "5分钟后叫我", clock, forbidden))
        val unsupported = listOf(
            "设一个半小时后的闹钟", "帮我设一个半小时后的闹钟", "设置一个 半小时的倒计时",
            "为什么5分钟后叫我", "怎么设置一个5分钟后的闹钟", "5分钟后叫我吗", "5分钟后叫我呢", "5分钟后叫我？",
            "取消5分钟后的闹钟", "删掉5分钟后的闹钟", "改成5分钟后叫我", "别5分钟后叫我", "不要5分钟后叫我",
            "5分钟后叫我然后订餐", "顺便5分钟后叫我", "5分钟后叫我并且发消息", "如果5分钟后叫我", "再5分钟后叫我",
            "每天5分钟后叫我", "每周5分钟后叫我", "工作日5分钟后叫我", "5分钟后叫我喝水", "5分钟后叫我，用AI播报",
            "5分钟后叫我\n10分钟后叫我", "早安简报", "明早八点叫我", "0分钟后叫我", "-2分钟后叫我", "25小时后叫我",
            "999999999999999999分钟后叫我", "1 0分钟后叫我", "5分钟后叫我和10分钟后叫我", "闹钟", "",
        )
        for (text in unsupported) assertNull(text, RelativeAlarmFastPath.tryExecute(assistant, text, clock, forbidden))
    }

    @Test
    fun `failed dispatch reports failure without retrying through the model`() {
        val events = mutableListOf<String>()
        val command = checkNotNull(RelativeAlarmFastPath.match(assistant, "5分钟后叫我"))
        val result = RelativeAlarmFastPath.tryExecute(
            command,
            clock,
            launcher = { events += "launch"; false },
            onBeforeLaunch = { events += "before_launch" },
        )
        assertEquals(listOf("before_launch", "launch"), events)
        assertEquals("NO_CLOCK_APP", result.error)
        assertTrue(result.confirmationText.contains("未设置"))
        assertNull(result.triggerAtMillis)
        assertNull(result.formattedTime)
    }
}
