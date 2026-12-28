package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

class SelfWakeToolTest {
    @Test
    fun `relative local and legacy inputs use the same five minute gate`() {
        val time = TimeSpecResolver(Clock.fixed(Instant.parse("2026-12-27T16:00:00Z"), ZoneId.of("Asia/Shanghai")))
        fun resolve(raw: String) = resolveSelfWakeTime(Json.parseToJsonElement(raw).jsonObject, time)
        val expected = time.now + SELF_WAKE_MIN_LEAD_MS
        assertEquals(expected, resolve("""{"after_minutes":5}"""))
        assertEquals(expected, resolve("""{"delay_seconds":300}"""))
        assertEquals(expected, resolve("""{"local_datetime":"2026-12-28T00:05"}"""))
        assertEquals(expected, resolve("""{"trigger_at":$expected}"""))
        assertEquals(expected, resolve("""{"hour":0,"minute":5}"""))
        val failure = assertThrows(IllegalArgumentException::class.java) { resolve("""{"after_minutes":4.99}""") }
        assertTrue(failure.message!!.startsWith("SELF_WAKE_TOO_SOON"))
        assertThrows(IllegalArgumentException::class.java) { resolve("""{"after_minutes":5,"delay_seconds":300}""") }
    }

    @Test
    fun `validate trigger requires future and at least five minutes lead`() {
        val now = 1_000_000L
        assertNotNull(validateSelfWakeTriggerAt(now, now))
        assertNotNull(validateSelfWakeTriggerAt(now - 1, now))
        assertNotNull(validateSelfWakeTriggerAt(now + SELF_WAKE_MIN_LEAD_MS - 1, now))
        assertNull(validateSelfWakeTriggerAt(now + SELF_WAKE_MIN_LEAD_MS, now))
        assertNull(validateSelfWakeTriggerAt(now + 60 * 60 * 1000L, now))
    }

    @Test
    fun `duplicate detects similar reason near time in same conversation only`() {
        val entry = AlarmEntry(
            id = 1,
            triggerAt = 10_000_000L,
            label = "AI 主动关心",
            kind = "reminder",
            conversationId = "conv-a",
            note = "问问用户下午的面试怎么样",
            aiMessage = true,
            selfWake = true,
        )
        assertTrue(
            isDuplicateSelfWake(
                listOf(entry),
                "conv-a",
                entry.triggerAt + 5 * 60_000L,
                "问问用户下午的面试  怎么样",
            )
        )
        assertFalse(
            isDuplicateSelfWake(
                listOf(entry),
                "conv-b",
                entry.triggerAt + 5 * 60_000L,
                "问问用户下午的面试怎么样",
            )
        )
        assertFalse(
            isDuplicateSelfWake(
                listOf(entry),
                "conv-a",
                entry.triggerAt + 30 * 60_000L,
                "问问用户下午的面试怎么样",
            )
        )
        assertFalse(
            isDuplicateSelfWake(
                listOf(entry),
                "conv-a",
                entry.triggerAt + 5 * 60_000L,
                "提醒用户吃药",
            )
        )
        // 用户手动设置的普通提醒不参与 self-wake 去重
        assertFalse(
            isDuplicateSelfWake(
                listOf(entry.copy(selfWake = false)),
                "conv-a",
                entry.triggerAt + 5 * 60_000L,
                entry.note.orEmpty(),
            )
        )
    }

    @Test
    fun `alarm entry selfWake defaults false for legacy json`() {
        val legacy = """{"id":7,"triggerAt":1234,"label":"提醒","kind":"reminder"}"""
        val entry = Json { ignoreUnknownKeys = true }.decodeFromString<AlarmEntry>(legacy)
        assertFalse(entry.selfWake)
        assertNull(entry.assistantId)
        assertEquals(7, entry.id)
    }

    @Test
    fun `alarm entry selfWake round trips`() {
        val entry = AlarmEntry(
            id = 9,
            triggerAt = 1234,
            label = "关心",
            kind = "reminder",
            conversationId = "c",
            note = "晚点问问进展",
            aiMessage = true,
            selfWake = true,
            assistantId = "assistant-1",
        )
        val json = Json.encodeToString(entry)
        val decoded = Json.decodeFromString<AlarmEntry>(json)
        assertEquals(entry, decoded)
        assertTrue(decoded.selfWake)
        assertEquals("assistant-1", decoded.assistantId)
    }
}
