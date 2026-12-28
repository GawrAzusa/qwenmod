package me.rerere.rikkahub.data.ai.tools.local

import android.content.Intent
import android.provider.AlarmClock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import kotlin.uuid.Uuid

class AlarmToolTest {
    private val clock = Clock.fixed(Instant.parse("2026-12-28T15:58:30Z"), ZoneId.of("Asia/Shanghai"))
    private val conversation = Uuid.random()
    private val launches = mutableListOf<SystemClockIntent>()
    private val scheduled = mutableListOf<AlarmEntry>()

    private fun schedule(
        raw: String,
        clock: Clock = this.clock,
        launcher: SystemClockLauncher = SystemClockLauncher { launches.add(it) },
    ) = setAlarm(Json.parseToJsonElement(raw).jsonObject, TimeSpecResolver(clock), launcher, conversation) {
        scheduled += it
        buildJsonObject { put("id", 1) }
    }

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    @Test
    fun `clock activity disappearing between resolution and start is not a success`() {
        var starts = 0
        val result = schedule("""{"action":"set","hour":7}""") {
            starts++
            throw android.content.ActivityNotFoundException()
        }
        assertEquals(1, starts)
        assertEquals("NO_CLOCK_APP", result.text("error"))
        assertFalse("status" in result || "trigger_at" in result)
        assertTrue(scheduled.isEmpty())
    }

    @Test
    fun `system alarm rolls over midnight and never writes the app registry`() {
        val result = schedule("""{"action":"set","hour":7,"minute":3,"label":"起床","repeat":"daily"}""")
        val intent = launches.single()
        assertEquals(AlarmClock.ACTION_SET_ALARM, intent.action)
        assertEquals(mapOf(AlarmClock.EXTRA_HOUR to 7, AlarmClock.EXTRA_MINUTES to 3), intent.numbers)
        assertEquals("起床", intent.label)
        assertTrue(intent.daily && intent.skipUi)
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, intent.flags)
        assertEquals("alarm", result.text("kind"))
        assertEquals("system_clock", result.text("target"))
        assertEquals("2026-12-29 07:03:00 +08:00", result.text("formatted_time"))
        assertEquals("2026-12-28T23:03:00Z", result.text("trigger_at"))
        assertTrue(scheduled.isEmpty())
    }

    @Test
    fun `timer by kind or action passes whole seconds and skips the UI`() {
        for (input in listOf(
            """{"action":"set_timer","after_minutes":0.5,"label":"茶"}""",
            """{"kind":"timer","delay_seconds":30,"label":"茶"}""",
        )) {
            val result = schedule(input)
            val intent = launches.last()
            assertEquals(AlarmClock.ACTION_SET_TIMER, intent.action)
            assertEquals(mapOf(AlarmClock.EXTRA_LENGTH to 30), intent.numbers)
            assertEquals("茶", intent.label)
            assertTrue(intent.skipUi)
            assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, intent.flags)
            assertEquals("timer", result.text("kind"))
            assertEquals("intent_sent", result.text("status"))
            assertEquals(30L, result.getValue("duration_seconds").jsonPrimitive.long)
            assertEquals(clock.millis() + 30000L, result.getValue("trigger_at_millis").jsonPrimitive.long)
        }
        assertTrue(scheduled.isEmpty())
    }

    @Test
    fun `alarm defaults use Clock and report the actual rounded minute`() {
        for (input in listOf(
            """{"action":"set","kind":"alarm","trigger_at":${clock.millis() + 300000}}""",
            """{"target":"system_clock","after_minutes":5}""",
            """{"delay_seconds":300,"label":"闹钟"}""",
            """{"action":"set","delay_seconds":300}""",
            """{"after_minutes":5}""",
            """{"local_datetime":"2026-12-29T00:03:30"}""",
            """{"hour":0,"minute":4}""",
        )) {
            val result = schedule(input)
            assertEquals(AlarmClock.ACTION_SET_ALARM, launches.last().action)
            assertEquals("intent_sent", result.text("status"))
            assertEquals("system_clock", result.text("target"))
            assertEquals("alarm", result.text("kind"))
            assertEquals("2026-12-29 00:04:00 +08:00", result.text("formatted_time"))
        }
        assertTrue(scheduled.isEmpty())
    }

    @Test
    fun `missing handler and security denial never report success or fall back to app`() {
        val missing = schedule("""{"hour":7}""") { false }
        assertEquals("NO_CLOCK_APP", missing.text("error"))
        val denied = schedule("""{"action":"set_timer","delay_seconds":20}""") { throw SecurityException() }
        assertEquals("CLOCK_PERMISSION_DENIED", denied.text("error"))
        for (result in listOf(missing, denied)) {
            assertFalse("status" in result || "trigger_at" in result || "id" in result)
        }
        assertTrue(scheduled.isEmpty())
    }

    @Test
    fun `explicit app and AI alarms keep exact seconds conversation and speech`() {
        val result = schedule("""{"target":"app","hour":8}""")
        assertEquals("app", result.text("target"))
        assertEquals("scheduled", result.text("status"))
        assertEquals("alarm", result.text("kind"))
        schedule("""{"kind":"alarm","ai_message":true,"local_datetime":"2026-12-29T00:00:07"}""")
        assertEquals(Instant.parse("2026-12-28T16:00:07Z").toEpochMilli(), scheduled.last().triggerAt)
        schedule("""{"target":"app","kind":"alarm","after_minutes":0.5}""")
        assertEquals(clock.millis() + 30000, scheduled.last().triggerAt)
        assertTrue(scheduled.all { it.kind == "alarm" && it.aiMessage && it.conversationId == conversation.toString() })
        assertTrue(launches.isEmpty())
    }

    @Test
    fun `denied app scheduling cannot be mistaken for a registered alarm`() {
        val args = Json.parseToJsonElement("""{"target":"app","hour":8}""").jsonObject
        val denied = buildJsonObject { put("error", "exact alarm permission denied") }
        val result = setAlarm(args, TimeSpecResolver(clock), { error("no Clock fallback") }, conversation) { denied }
        assertEquals(denied, result)
    }

    @Test
    fun `legacy reminder and morning brief remain app only`() {
        schedule("""{"trigger_at":${clock.millis() + 60000}}""")
        assertEquals(clock.millis() + 60000, scheduled.single().triggerAt)
        assertEquals("reminder", scheduled.single().kind)
        assertFalse(scheduled.single().aiMessage)
        schedule("""{"kind":"reminder","hour":8,"preset":"morning_brief","repeat":"none","note":"早安"}""")
        val brief = scheduled.last()
        assertTrue(brief.aiMessage)
        assertEquals("daily", brief.repeat)
        assertEquals("早安", brief.note)
        assertTrue(launches.isEmpty())
    }

    @Test
    fun `expired daily epoch keeps local time and milliseconds across spring DST`() {
        val ny = Clock.fixed(Instant.parse("2027-03-14T11:00:00Z"), ZoneId.of("America/New_York"))
        val past = Instant.parse("2027-03-10T13:00:12.345Z").toEpochMilli()
        val result = schedule("""{"trigger_at":$past,"repeat":"daily"}""", ny)
        assertEquals("2027-03-14T12:00:12.345Z", result.text("trigger_at"))
        assertEquals("daily", scheduled.single().repeat)
        assertEquals(result.getValue("trigger_at_millis").jsonPrimitive.long, scheduled.single().triggerAt)
    }

    @Test
    fun `morning brief rolls an expired epoch to tomorrow even with repeat none`() {
        val past = Instant.parse("2026-12-28T00:00:00Z").toEpochMilli()
        val result = schedule("""{"trigger_at":$past,"preset":"morning_brief","repeat":"none"}""")
        assertEquals("2026-12-29T00:00:00Z", result.text("trigger_at"))
        assertEquals("daily", scheduled.single().repeat)
        assertTrue(scheduled.single().aiMessage)
    }

    @Test
    fun `invalid times return field errors without launching or registering`() {
        for ((input, error) in listOf(
            """{"hour":24,"minute":0}""" to "Invalid hour",
            """{"hour":1,"minute":60}""" to "Invalid hour",
            """{"local_datetime":"2026-02-30T07:00"}""" to "Invalid local_datetime",
            """{"trigger_at":${clock.millis()}}""" to "trigger_at must be in the future",
            """{"trigger_at":1,"repeat":"none"}""" to "trigger_at must be in the future",
            """{"local_datetime":"2026-12-28T08:00","repeat":"daily"}""" to "local_datetime must be in the future",
            """{"delay_seconds":0}""" to "delay_seconds must be positive",
            """{"after_minutes":-1}""" to "after_minutes must give a positive duration",
        )) {
            val result = schedule(input)
            assertTrue(input, result.text("error").startsWith(error))
            assertFalse("status" in result || "trigger_at" in result)
        }
        assertTrue(launches.isEmpty() && scheduled.isEmpty())
    }

    @Test
    fun `invalid or unrepresentable requests fail before dispatch`() {
        for (input in listOf(
            """{"hour":7,"after_minutes":2}""", """{"kind":"timer","delay_seconds":86401}""",
            """{"action":"set_timer","after_minutes":0.01}""", """{"target":"other","hour":7}""",
            """{"target":"system_clock","ai_message":true,"hour":8}""", """{"kind":"other","hour":8}""",
            """{"target":"app","kind":"timer","after_minutes":1}""",
            """{"target":"system_clock","local_datetime":"2026-12-31T08:01"}""",
        )) assertTrue(input, "error" in schedule(input))
        assertTrue(launches.isEmpty() && scheduled.isEmpty())
    }
}
