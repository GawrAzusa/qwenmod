package me.rerere.rikkahub.data.ai.tools.local

import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.test.runTest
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
import java.lang.reflect.Proxy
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
    fun `reused self wake samples the current zone once per set`() = runTest {
        val context = object : ContextWrapper(null) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, _ ->
                    check(method.name == "getBoolean")
                    true
                } as SharedPreferences
        }
        var current = Clock.fixed(Instant.parse("2026-12-28T15:58:30Z"), ZoneId.of("Asia/Shanghai"))
        var samples = 0
        val registered = mutableListOf<AlarmEntry>()
        val tool = buildSelfWakeTool(
            context, conversation,
            clockProvider = { samples++; current },
            register = { snapshot, entry ->
                assertEquals(current.zone, snapshot.zone)
                registered += entry
                buildJsonObject { put("id", registered.size) }
            },
        )
        assertEquals(0, samples)
        suspend fun checkZone(hourRolloverTrigger: String, localTrigger: String) {
            for ((spec, trigger) in listOf(
                """{"hour":0,"minute":30}""" to hourRolloverTrigger,
                """{"local_datetime":"2026-12-29T07:03"}""" to localTrigger,
            )) {
                val before = samples
                assertEquals(1, tool.execute(setArgs(spec)).size)
                assertEquals(before + 1, samples)
                assertEquals(samples, registered.size)
                assertEquals(spec, Instant.parse(trigger).toEpochMilli(), registered.last().triggerAt)
            }
        }
        checkZone(hourRolloverTrigger = "2026-12-28T16:30:00Z", localTrigger = "2026-12-28T23:03:00Z")
        current = current.withZone(ZoneId.of("Asia/Tokyo"))
        checkZone(hourRolloverTrigger = "2026-12-29T15:30:00Z", localTrigger = "2026-12-28T22:03:00Z")

        val savedZone = java.util.TimeZone.getDefault()
        try {
            val defaultZones = mutableListOf<ZoneId>()
            val defaultTool = buildSelfWakeTool(
                context, conversation,
                register = { snapshot, entry ->
                    defaultZones += snapshot.zone
                    registered += entry
                    buildJsonObject { put("id", registered.size) }
                },
            )
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Shanghai"))
            assertEquals(1, defaultTool.execute(setArgs("""{"local_datetime":"2030-06-15T07:03"}""")).size)
            assertEquals(Instant.parse("2030-06-14T23:03:00Z").toEpochMilli(), registered.last().triggerAt)

            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Tokyo"))
            assertEquals(1, defaultTool.execute(setArgs("""{"local_datetime":"2030-06-15T07:03"}""")).size)
            assertEquals(Instant.parse("2030-06-14T22:03:00Z").toEpochMilli(), registered.last().triggerAt)
            assertEquals(listOf(ZoneId.of("Asia/Shanghai"), ZoneId.of("Asia/Tokyo")), defaultZones)
        } finally {
            java.util.TimeZone.setDefault(savedZone)
        }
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
            assertEquals("scheduled", result["status"]?.jsonPrimitive?.content)
            assertEquals("7", result.getValue("id").jsonPrimitive.content)
        }
    }

    @Test
    fun `registration errors are not scheduled`() {
        val failure = buildJsonObject { put("error", "failed to schedule self-wake") }
        assertEquals(failure, setSelfWake(setArgs(validTimes.first()), time, conversation, null) { failure })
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
