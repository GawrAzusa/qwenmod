package me.rerere.rikkahub.service

import me.rerere.ai.ui.RikkaCardProtocol
import me.rerere.ai.ui.RikkaCardTemplate
import me.rerere.ai.ui.RikkaCardTheme
import me.rerere.ai.ui.toNotificationSummary
import me.rerere.rikkahub.data.ai.tools.local.AlarmEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class ReminderCardTest {
    private val now = ZonedDateTime.of(2026, 12, 28, 9, 30, 0, 0, ZoneId.systemDefault())

    @Test
    fun `ordinary reminder builds digest card with time and note`() {
        val card = ReminderWake.buildReminderCard(
            AlarmEntry(id = 1, triggerAt = 0L, label = "吃药", kind = "reminder", note = "饭后半小时"),
            now,
        )
        assertEquals(RikkaCardTemplate.Digest, card.template)
        assertEquals(RikkaCardTheme.Neutral, card.theme)
        assertEquals("吃药", card.header.title)
        assertEquals("定时提醒", card.header.subtitle)
        assertEquals("clock", card.header.icon)
        assertEquals("09:30", card.hero?.value)
        assertEquals("饭后半小时", card.body)
        assertTrue(card.actions.isEmpty())
        val summary = card.toNotificationSummary()
        assertTrue(summary, summary.contains("时间 09:30"))
        assertTrue(summary, summary.contains("饭后半小时"))
    }

    @Test
    fun `alarm builds alert card with bell icon`() {
        val card = ReminderWake.buildReminderCard(
            AlarmEntry(id = 2, triggerAt = 0L, label = "起床", kind = "alarm"),
            now,
        )
        assertEquals(RikkaCardTemplate.Alert, card.template)
        assertEquals("bell", card.header.icon)
        assertEquals("闹钟", card.hero?.badge)
        assertNull(card.body)
    }

    @Test
    fun `calendar reminder uses event snapshot and calendar icon`() {
        val card = ReminderWake.buildReminderCard(
            AlarmEntry(
                id = 3,
                triggerAt = 0L,
                label = "周会",
                kind = "reminder",
                eventId = 42L,
                eventSnapshot = "周会\n地点：会议室 A",
            ),
            now,
        )
        assertEquals("calendar", card.header.icon)
        assertEquals("日历日程", card.header.subtitle)
        assertEquals("周会\n地点：会议室 A", card.body)
    }

    @Test
    fun `long reminder fields are trimmed to protocol limits`() {
        val card = ReminderWake.buildReminderCard(
            AlarmEntry(
                id = 4,
                triggerAt = 0L,
                label = "提醒".repeat(30),
                kind = "reminder",
                note = "备注".repeat(120),
            ),
            now,
        )
        assertEquals(RikkaCardProtocol.MAX_TITLE, card.header.title.length)
        assertEquals(RikkaCardProtocol.MAX_BODY, card.body!!.length)
        assertTrue(card.header.subtitle!!.length <= RikkaCardProtocol.MAX_SUBTITLE)
    }
}