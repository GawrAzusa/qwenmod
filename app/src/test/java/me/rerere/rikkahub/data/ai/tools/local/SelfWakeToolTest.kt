package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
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
import kotlin.uuid.Uuid

class SelfWakeToolTest {
    private val time = TimeSpecResolver(Clock.fixed(Instant.parse("2026-12-27T16:00:00Z"), ZoneId.of("Asia/Shanghai")))
    private val conversation = Uuid.random()

    private val expected = Instant.parse("2026-12-27T16:05:00Z").toEpochMilli()
    private val validTimes = listOf(
        """{"after_minutes":5}""",
        """{"delay_seconds":300}""",
        """{"local_datetime":"2026-12-28T00:05"}""",
        """{"trigger_at":$expected}""",
        """{"hour":0,"minute":5}""",
    )

    private fun setArgs(spec: String) = buildJsonObject {
        put("action", "set")
        put("reason", "跟进")
        Json.parseToJsonElement(spec).jsonObject.forEach { (key, value) -> put(key, value) }
    }

    @Test
    fun `relative local and legacy inputs use the same five minute gate`() {
        fun resolve(raw: String) = resolveSelfWakeTime(Json.parseToJsonElement(raw).jsonObject, time)
        validTimes.forEach { assertEquals(it, expected, resolve(it)) }
        val failure = assertThrows(IllegalArgumentException::class.java) { resolve("""{"after_minutes":4.99}""") }
        assertTrue(failure.message!!.startsWith("SELF_WAKE_TOO_SOON"))
        assertThrows(IllegalArgumentException::class.java) { resolve("""{"after_minutes":5,"delay_seconds":300}""") }
    }

    @Test
    fun `set registers relative local and legacy self wakes at the exact requested instant`() {
        for (spec in validTimes) {
            val registered = mutableListOf<AlarmEntry>()
            val result = setSelfWake(setArgs(spec), time, conversation, "assistant") {
                registered += it
                buildJsonObject { put("id", 7) }
            }
            val entry = registered.single()
            assertEquals(spec, expected, entry.triggerAt)
            assertEquals(conversation.toString(), entry.conversationId)
            assertEquals("assistant", entry.assistantId)
            assertEquals("跟进", entry.note)
            assertTrue(entry.selfWake && entry.aiMessage)
            assertEquals("7", result.getValue("id").jsonPrimitive.content)
        }
    }

    @Test
    fun `set reports invalid or too early times without registering a self wake`() {
        for ((spec, prefix) in listOf(
            """{"delay_seconds":299}""" to "SELF_WAKE_TOO_SOON",
            """{"after_minutes":4.99}""" to "SELF_WAKE_TOO_SOON",
            """{"hour":0,"minute":4}""" to "SELF_WAKE_TOO_SOON",
            """{"local_datetime":"2026-12-28T00:04:59"}""" to "SELF_WAKE_TOO_SOON",
            """{"trigger_at":${time.now + SELF_WAKE_MIN_LEAD_MS - 1}}""" to "SELF_WAKE_TOO_SOON",
            """{"trigger_at":${time.now}}""" to "trigger_at must be in the future",
            """{"hour":24}""" to "Invalid hour",
            """{"local_datetime":"invalid"}""" to "Invalid local_datetime",
            """{"delay_seconds":0}""" to "delay_seconds must be positive",
            """{"after_minutes":5,"delay_seconds":300}""" to "Specify exactly one",
        )) {
            val result = setSelfWake(setArgs(spec), time, conversation, "assistant") {
                error("unexpected registration: $spec")
            }
            assertTrue(spec, result.getValue("error").jsonPrimitive.content.startsWith(prefix))
            assertFalse("id" in result || "trigger_at" in result)
        }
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
