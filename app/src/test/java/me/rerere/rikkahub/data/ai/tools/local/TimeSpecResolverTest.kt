package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

class TimeSpecResolverTest {
    private val clock = Clock.fixed(Instant.parse("2026-12-28T15:48:45Z"), ZoneId.of("Asia/Shanghai"))
    private val resolver = TimeSpecResolver(clock)
    private fun resolve(json: String) = resolver.resolve(Json.parseToJsonElement(json).jsonObject)

    @Test
    fun `delays are relative to the exact instant even over midnight`() {
        assertEquals(clock.millis() + 7000, resolve("""{"delay_seconds":7}"""))
        assertEquals(clock.millis() + 30000, resolve("""{"after_minutes":0.5}"""))
        assertEquals(clock.millis() + 1800000, resolve("""{"after_minutes":30}"""))
        val epoch = clock.millis() + 43
        assertEquals(epoch, resolve("""{"trigger_at":$epoch}"""))
    }

    @Test
    fun `local time rolls only when needed and explicit offsets identify an instant`() {
        assertEquals(Instant.parse("2026-12-28T15:49:00Z").toEpochMilli(), resolve("""{"hour":23,"minute":49}"""))
        assertEquals(Instant.parse("2026-12-29T15:48:00Z").toEpochMilli(), resolve("""{"hour":23,"minute":48}"""))
        val midnight = Instant.parse("2026-12-28T16:00:00Z").toEpochMilli()
        assertEquals(midnight, resolve("""{"hour":0}"""))
        assertEquals(midnight, resolve("""{"local_datetime":"2026-12-29T00:00"}"""))
        assertEquals(midnight + 1000, resolve("""{"local_datetime":"2026-12-29T00:00:01"}"""))
        assertEquals(midnight, resolve("""{"local_datetime":"2026-12-28T11:00:00-05:00"}"""))
        assertEquals(midnight, resolve("""{"local_datetime":"2026-12-28T16:00Z"}"""))
    }

    @Test
    fun `invalid ambiguous past and overflowing dates never wrap`() {
        for (fields in listOf(
            "{}", """{"minute":0}""", """{"hour":24}""", """{"hour":-1}""", """{"hour":1,"minute":60}""",
            """{"delay_seconds":0}""", """{"delay_seconds":0.5}""", """{"after_minutes":-1}""", """{"after_minutes":0}""",
            """{"delay_seconds":1,"after_minutes":1}""", """{"trigger_at":1,"hour":1}""", """{"after_minutes":1,"minute":0}""",
            """{"local_datetime":"2026-02-30T01:00"}""", """{"local_datetime":"2026-12-28T23:47"}""",
            """{"trigger_at":${clock.millis()}}""", """{"trigger_at":null}""", """{"hour":[]}""",
            """{"delay_seconds":${Long.MAX_VALUE}}""", """{"delay_seconds":${Long.MAX_VALUE / 1000}}""", """{"after_minutes":1e50}""",
        )) assertThrows(fields, IllegalArgumentException::class.java) { resolve(fields) }
    }

    @Test
    fun `DST gaps and ambiguous local times require an explicit offset`() {
        val ny = TimeSpecResolver(clock, ZoneId.of("America/New_York"))
        for (date in listOf("2027-03-14T02:30", "2027-11-07T01:30")) {
            assertThrows(IllegalArgumentException::class.java) {
                ny.resolve(Json.parseToJsonElement("""{"local_datetime":"$date"}""").jsonObject)
            }
        }
    }
}
