package me.rerere.rikkahub.data.ai.tools.local

import android.content.ContextWrapper
import android.content.Intent
import android.provider.AlarmClock
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.assistant.AssistantStageLatencyLogger
import me.rerere.rikkahub.assistant.CLOCK_CONFIRMATION
import me.rerere.rikkahub.assistant.TOOL_OUTPUT_FAILED
import me.rerere.rikkahub.assistant.TOOL_PREVIEW_SHA256
import me.rerere.rikkahub.assistant.ToolOutcome
import me.rerere.rikkahub.assistant.clockConfirmation
import me.rerere.rikkahub.assistant.clockOutcome
import me.rerere.rikkahub.assistant.parseJsonObjectOrNull
import me.rerere.rikkahub.assistant.previewBinding
import me.rerere.rikkahub.assistant.toolOutcome
import me.rerere.rikkahub.data.ai.ContextOffloadPolicy
import me.rerere.rikkahub.data.ai.tools.toolPreviewMetadata
import me.rerere.rikkahub.data.ai.tools.withOutputTruncation
import me.rerere.rikkahub.ui.assistant.AssistantPhase
import me.rerere.rikkahub.ui.assistant.GeminiAssistantUiState
import me.rerere.rikkahub.ui.assistant.OrbReplyDigest
import me.rerere.rikkahub.ui.assistant.orbReplyDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import kotlin.uuid.Uuid

class AlarmToolTest {
    @get:Rule
    val outputFolder = TemporaryFolder()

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

    private suspend fun Tool.runSet(spec: String): JsonObject {
        val output = execute(Json.parseToJsonElement(spec)).single() as UIMessagePart.Text
        return Json.parseToJsonElement(output.text).jsonObject
    }

    @Test
    fun `rounded relative alarm explains the delay and rejects same turn corrections`() = runTest {
        val now = Clock.fixed(Instant.parse("2026-12-28T16:08:30Z"), clock.zone)
        val tool = buildAlarmTool(ContextWrapper(null), conversation, now) { launches.add(it) }
        val relative = """{"action":"set","after_minutes":5}"""
        val first = tool.runSet(relative)
        assertEquals(AlarmClock.ACTION_SET_ALARM, launches.single().action)
        assertEquals(mapOf(AlarmClock.EXTRA_HOUR to 0, AlarmClock.EXTRA_MINUTES to 14), launches.single().numbers)
        assertEquals("2026-12-29T00:14", first.text("scheduled_local_time"))
        assertEquals("intent_sent", first.text("status"))
        assertEquals(AlarmClock.ACTION_SET_ALARM, first.text("intent_action"))
        for (spec in listOf("""{"action":"set","hour":0,"minute":13}""", relative)) {
            val retry = tool.runSet(spec)
            assertEquals(1, launches.size)
            assertEquals(JsonPrimitive(true), retry["deduplicated"])
            assertEquals("intent_sent", retry.text("status"))
            assertEquals(JsonPrimitive(0), retry["hour"])
            assertEquals(JsonPrimitive(14), retry["minute"])
            assertEquals(first.text("scheduled_local_time"), retry.text("scheduled_local_time"))
            assertEquals(first.text("trigger_at"), retry.text("trigger_at"))
            assertTrue(retry.text("note").contains("00:14"))
        }
        assertEquals("2026-12-29T00:08:30", first.text("requested_at_local"))
        assertEquals("2026-12-29T00:13:30", first.text("exact_target_local"))
        assertEquals(JsonPrimitive(true), first["rounded_up_to_whole_minute"])
        assertTrue(first.text("note").contains("00:14"))
        assertTrue(first.text("note").contains("do NOT call alarm_reminder"))
    }

    private val relativeWake = """{"action":"set","after_minutes":5,"label":"wake"}"""

    @Test
    fun `only exact minutes can correct the raw target of a rounded relative alarm`() = runTest {
        val now = Clock.fixed(Instant.parse("2026-12-28T16:08:30Z"), clock.zone)
        val tool = buildAlarmTool(ContextWrapper(null), conversation, now) { launches.add(it) }
        tool.runSet(relativeWake)
        val correction = tool.runSet("""{"action":"set","local_datetime":"2026-12-29T00:13","label":"wake"}""")
        assertEquals(JsonPrimitive(true), correction["deduplicated"])
        assertEquals("2026-12-29T00:14", correction.text("scheduled_local_time"))
        tool.runSet("""{"action":"set","local_datetime":"2026-12-29T00:12:30","label":"wake"}""")
        assertEquals(listOf(14, 13), launches.map { it.numbers[AlarmClock.EXTRA_MINUTES] })
        assertTrue(launches.all { it.action == AlarmClock.ACTION_SET_ALARM && it.numbers[AlarmClock.EXTRA_HOUR] == 0 })
    }

    @Test
    fun `rounded explicit alarms are independent of relative alarms in either order`() = runTest {
        val now = Clock.fixed(Instant.parse("2026-12-28T16:08:30Z"), clock.zone)
        for (label in listOf("", "wake")) {
            val explicit = if (label.isEmpty()) {
                """{"action":"set","local_datetime":"2026-12-29T00:13:45"}"""
            } else {
                """{"action":"set","local_datetime":"2026-12-29T00:13:45","label":"wake"}"""
            }
            val requests = listOf(relativeWake to "wake", explicit to label.ifEmpty { DEFAULT_ALARM_LABEL })
            for (order in listOf(requests, requests.reversed())) {
                val sent = mutableListOf<SystemClockIntent>()
                val tool = buildAlarmTool(ContextWrapper(null), conversation, now) { sent.add(it) }
                val results = order.map { tool.runSet(it.first) }
                assertEquals(order.map { it.second }, sent.map { it.label })
                assertEquals(listOf(14, 14), sent.map { it.numbers[AlarmClock.EXTRA_MINUTES] })
                for ((index, result) in results.withIndex()) {
                    val seconds = if (order[index].first == relativeWake) 30 else 45
                    assertEquals("2026-12-29T00:13:$seconds", result.text("exact_target_local"))
                    assertFalse("deduplicated" in result)
                }
            }
        }
    }

    @Test
    fun `an unrounded relative alarm cannot absorb an unlabeled alarm across labels`() = runTest {
        val now = Clock.fixed(Instant.parse("2026-12-28T16:08:00Z"), clock.zone)
        val tool = buildAlarmTool(ContextWrapper(null), conversation, now) { launches.add(it) }
        tool.runSet(relativeWake)
        tool.runSet("""{"action":"set","hour":0,"minute":13}""")
        assertEquals(listOf("wake", DEFAULT_ALARM_LABEL), launches.map { it.label })
    }

    @Test
    fun `same label explicit retries match the exact target not just the clock minute`() = runTest {
        val now = Clock.fixed(Instant.parse("2026-12-28T16:08:30Z"), clock.zone)
        val tool = buildAlarmTool(ContextWrapper(null), conversation, now) { launches.add(it) }
        for (seconds in listOf(30, 45)) {
            val target = "2026-12-29T00:13:$seconds"
            val request = """{"action":"set","local_datetime":"$target"}"""
            assertEquals(target, tool.runSet(request).text("exact_target_local"))
            assertEquals(JsonPrimitive(true), tool.runSet(request)["deduplicated"])
        }
        assertEquals(2, launches.size)
    }

    @Test
    fun `both whole minute aliases still correct a named rounded relative alarm`() = runTest {
        val now = Clock.fixed(Instant.parse("2026-12-28T16:08:30Z"), clock.zone)
        val tool = buildAlarmTool(ContextWrapper(null), conversation, now) { launches.add(it) }
        tool.runSet(relativeWake)
        for (minute in listOf(13, 14)) {
            val result = tool.runSet("""{"action":"set","hour":0,"minute":$minute}""")
            assertEquals(JsonPrimitive(true), result["deduplicated"])
            assertEquals("wake", result.text("label"))
        }
        assertEquals(1, launches.size)
    }

    private fun rebuild(result: JsonObject, zone: ZoneId = clock.zone): Tool {
        val call = UIMessagePart.Tool("prior", ALARM_TOOL_NAME, relativeWake, listOf(UIMessagePart.Text(result.toString())))
        val history = listOf(UIMessage.user("wake"), UIMessage(role = MessageRole.ASSISTANT, parts = listOf(call)))
        val restored = SentSystemAlarms().apply { restoreFromTurnMessages(history) }
        return buildAlarmTool(ContextWrapper(null), conversation, clock.withZone(zone)) { launches.add(it) }
            .withSentSystemAlarms(restored)
    }

    @Test
    fun `timers deduplicate only matching durations and effective labels within a turn`() = runTest {
        val tool = buildAlarmTool(ContextWrapper(null), conversation, clock) { launches.add(it) }
        val first = tool.runSet("""{"action":"set_timer","delay_seconds":300,"label":" tea "}""")
        val duplicate = tool.runSet("""{"action":"set_timer","after_minutes":5,"label":"tea"}""")
        assertEquals(AlarmClock.ACTION_SET_TIMER, launches.single().action)
        assertEquals(JsonPrimitive(true), duplicate["deduplicated"])
        assertEquals(first["trigger_at"], duplicate["trigger_at"])
        tool.runSet("""{"action":"set_timer","delay_seconds":301,"label":"tea"}""")
        tool.runSet("""{"action":"set_timer","delay_seconds":300,"label":"Tea"}""")
        tool.runSet("""{"action":"set","kind":"alarm","after_minutes":5,"label":"tea"}""")
        assertEquals(3, launches.count { it.action == AlarmClock.ACTION_SET_TIMER })
        assertEquals(1, launches.count { it.action == AlarmClock.ACTION_SET_ALARM })
    }

    @Test
    fun `timer survives approval with raw or offloaded output and rejects altered receipts`() = runTest {
        val label = "t".repeat(3000)
        val input = """{"action":"set_timer","delay_seconds":300,"label":" $label "}"""
        val retry = """{"action":"set","kind":"timer","after_minutes":5,"label":"$label"}"""
        val first = schedule(input)
        val call = UIMessagePart.Tool("prior", ALARM_TOOL_NAME, input, listOf(UIMessagePart.Text(first.toString())))
        val history = listOf(UIMessage.user("tea"), UIMessage.assistant("").copy(parts = listOf(call))) +
            List(4) { UIMessage.assistant("later") }
        val compact = ContextOffloadPolicy.apply(history)
        val resume = Clock.fixed(clock.instant().plusSeconds(45), clock.zone)
        for (messages in listOf(history, compact)) {
            val restored = SentSystemAlarms().apply { restoreFromTurnMessages(messages) }
            val tool = buildAlarmTool(ContextWrapper(null), conversation, resume) { launches.add(it) }
                .withSentSystemAlarms(restored)
            val duplicate = tool.runSet(retry)
            assertEquals(1, launches.size)
            assertEquals(JsonPrimitive(true), duplicate["deduplicated"])
            assertEquals(first["trigger_at"], duplicate["trigger_at"])
        }
        val preview = compact[1].getTools().single().output.single() as UIMessagePart.Text
        val metadata = requireNotNull(preview.metadata)
        assertTrue(metadata.toString().encodeToByteArray().size < 1024)
        val receipt = metadata.getValue(SYSTEM_ALARM_RECEIPT).jsonObject
        assertEquals("timer", receipt.text("kind"))
        assertEquals(JsonPrimitive(300), receipt["duration_seconds"])
        assertEquals(JsonPrimitive(clock.millis()), receipt["requested_at_millis"])
        val args = Json.parseToJsonElement(input).jsonObject
        assertEquals(first, SystemAlarmReceipt.restore(args, metadata))
        val changed = Json.parseToJsonElement(input.replace("300", "301")).jsonObject
        assertNull(SystemAlarmReceipt.restore(changed, metadata))
        assertNull(SystemAlarmReceipt.restore(Json.parseToJsonElement(retry).jsonObject, metadata))
        val fields = listOf(
            "kind", "duration_seconds", "trigger_at", "requested_at_millis", "scheduled_zone_id", "label_sha256", "call_sha256",
        )
        for (key in fields) {
            val altered = JsonObject(receipt + (key to JsonPrimitive(0)))
            val meta = JsonObject(metadata + (SYSTEM_ALARM_RECEIPT to altered))
            assertNull(key, SystemAlarmReceipt.restore(args, meta))
        }
    }

    @Test
    fun `inconsistent timer calls cannot suppress a fresh timer before or after offload`() = runTest {
        checkInvalidHistory("set_timer", AlarmClock.ACTION_SET_TIMER)
    }

    @Test
    fun `inconsistent alarm calls cannot suppress a fresh alarm before or after offload`() = runTest {
        checkInvalidHistory("set", AlarmClock.ACTION_SET_ALARM)
    }

    private fun alarmPart(input: String, raw: JsonObject, metadata: JsonObject? = null) = UIMessagePart.Tool(
        "call", ALARM_TOOL_NAME, input, listOf(UIMessagePart.Text(raw.toString(), metadata = metadata)),
    )

    private suspend fun rejectClockResult(part: UIMessagePart.Tool, expected: ToolOutcome) {
        val args = parseJsonObjectOrNull(part.input)
        assertEquals(expected, toolOutcome(part.toolName, args, part.output))
        val projected = ContextOffloadPolicy.apply(history(part))
        val calls = listOf(projected, ContextOffloadPolicy.apply(projected)).map { turn ->
            val call = turn[1].getTools().single()
            val meta = (call.output.single() as UIMessagePart.Text).metadata
            assertEquals(mapOf(TOOL_OUTPUT_FAILED to JsonPrimitive(true)), meta)
            call
        }
        val trace = AssistantStageLatencyLogger({ 0L }) { _, _ -> }.start(false)
        for (call in calls + part) {
            trace.instrument(Tool(call.toolName, "") { call.output }).execute(args ?: JsonNull)
            assertTrue(trace.snapshot().events.last().endsWith("ok=false"))
            assertNotEquals(OrbReplyDigest.Kind.DONE, orbDigest(call)?.kind)
            if (args != null && part.toolName == ALARM_TOOL_NAME && args["target"] != JsonPrimitive("app")) {
                assertDispatch("rejected result", call, args)
            }
        }
    }

    @Test
    fun `only earlier dispatches in this turn confirm retries and rounded corrections`() = runTest {
        val now = Clock.fixed(Instant.parse("2026-12-28T16:08:30Z"), clock.zone)
        for (label in listOf("private", "private".repeat(5000))) {
            val relative = """{"action":"set","after_minutes":5,"label":"$label"}"""
            val correction = """{"action":"set","hour":0,"minute":13,"label":"$label"}"""
            val timer = """{"action":"set_timer","delay_seconds":301,"label":"$label"}"""
            for ((input, retry) in listOf(relative to relative, relative to correction, timer to timer)) {
                val trace = AssistantStageLatencyLogger({ 0L }) { _, _ -> }.start(false)
                val sent = SentSystemAlarms()
                val tool = trace.instrument(buildAlarmTool(ContextWrapper(null), conversation, now) { launches.add(it) }
                    .withSentSystemAlarms(sent))
                val original = alarmPart(input, tool.runSet(input))
                val raw = tool.runSet(retry)
                assertEquals(JsonPrimitive(true), raw["deduplicated"])
                assertTrue(trace.snapshot().events.last().endsWith("ok=true"))
                val duplicate = alarmPart(retry, raw)
                assertEquals(OrbReplyDigest.Kind.DONE, orbDigest(duplicate, original)?.kind)
                assertNull(orbDigest(duplicate))
                val args = duplicate.inputAsJson().jsonObject
                val confirmed = clockOutcome(ALARM_TOOL_NAME, args, duplicate.output, sent)
                assertTrue(confirmed is ToolOutcome.Confirmed)
                assertEquals(clockConfirmation(ALARM_TOOL_NAME, args, raw), confirmed.clock)
                val messages = listOf(UIMessage.user("wake"), UIMessage.assistant("").copy(parts = listOf(original)),
                    UIMessage.assistant("").copy(parts = listOf(duplicate))) + List(4) { UIMessage.assistant("later") }
                val compact = ContextOffloadPolicy.apply(messages)
                for (turn in listOf(compact, ContextOffloadPolicy.apply(compact))) {
                    val first = turn[1].getTools().single()
                    val last = turn[2].getTools().single()
                    assertEquals(OrbReplyDigest.Kind.DONE, orbDigest(last, first)?.kind)
                    val metadata = requireNotNull((last.output.single() as UIMessagePart.Text).metadata)
                    assertEquals(JsonPrimitive(false), metadata[TOOL_OUTPUT_FAILED])
                    assertEquals(confirmed.clock, clockOutcome(ALARM_TOOL_NAME, args, last.output, sent).clock)
                    val receipt = metadata.getValue(SYSTEM_ALARM_RECEIPT).jsonObject
                    assertEquals(JsonPrimitive(true), receipt["deduplicated"])
                    assertFalse(receipt.toString().contains("private"))
                    assertNull(SystemAlarmReceipt.restore(args, metadata))
                    for (key in listOf("call_sha256", "original_call_sha256")) {
                        val invalid = JsonObject(metadata + (SYSTEM_ALARM_RECEIPT to JsonObject(receipt - key)))
                        val output = (last.output.single() as UIMessagePart.Text).copy(metadata = invalid)
                        assertEquals(ToolOutcome.Unconfirmed, clockOutcome(ALARM_TOOL_NAME, args, listOf(output), sent))
                        assertNull(orbDigest(last.copy(output = listOf(output)), first))
                    }
                    assertTrue(CLOCK_CONFIRMATION in metadata)
                    assertNull(orbDigest(last))
                    val restored = SentSystemAlarms().apply { restoreFromTurnMessages(turn) }
                    val resumed = buildAlarmTool(ContextWrapper(null), conversation, now) { error("sent again") }
                        .withSentSystemAlarms(restored)
                    assertEquals(raw, resumed.runSet(retry))
                    val reset = turn.toMutableList().apply { add(2, UIMessage.user("new turn")) }
                    val isolated = ContextOffloadPolicy.apply(reset)[3].getTools().single()
                    assertNull((isolated.output.single() as UIMessagePart.Text).metadata?.get(CLOCK_CONFIRMATION))
                }
                rejectClockResult(duplicate, ToolOutcome.Unconfirmed)
            }
        }
    }

    @Test
    fun `non-object and non-preview text cannot borrow a valid clock receipt`() = runTest {
        val bodies = listOf(
            """[{"error":"NO_CLOCK_APP"}]""", "null", "\"ok\"", "123", "true", "false", "\"\"", "", "   ",
            "not a preview", "[offloaded result]", "[Tool output truncated: 40000 characters total]",
            "[Tool output offloaded: tool=other, chars=2000] preview",
            """[{"error":"NO_CLOCK_APP","pad":"${"x".repeat(33_000)}"}]""",
        )
        for (input in listOf(relativeWake, """{"action":"set_timer","delay_seconds":300}""")) {
            val valid = alarmPart(input, schedule(input))
            val args = valid.inputAsJson().jsonObject
            val metadata = toolPreviewMetadata(ALARM_TOOL_NAME, args, valid.output)
            assertEquals(JsonPrimitive(false), metadata[TOOL_OUTPUT_FAILED])
            assertTrue(CLOCK_CONFIRMATION in metadata && SYSTEM_ALARM_RECEIPT in metadata)
            for (body in bodies) {
                val part = valid.copy(output = listOf(UIMessagePart.Text(body, metadata = metadata)))
                rejectClockResult(part, ToolOutcome.Unconfirmed)
            }
        }
    }

    @Test
    fun `inline offloaded and truncated receipts cannot confirm substituted preview bodies`() = runTest {
        val context = object : ContextWrapper(null) {
            override fun getFilesDir() = outputFolder.root
        }
        val error = """[{"error":"NO_CLOCK_APP"}]"""
        val header = "[Tool output offloaded: tool=$ALARM_TOOL_NAME, chars=2000] "
        for (action in listOf("set_timer", "set")) {
            fun call(size: Int): UIMessagePart.Tool {
                val input = """{"action":"$action","delay_seconds":300,"label":"${"a".repeat(size)}"}"""
                return alarmPart(input, schedule(input))
            }
            val inline = call(3)
            val short = call(1500)
            val offloaded = offload(short)
            val long = call(33_000)
            val truncated = Tool(ALARM_TOOL_NAME, "") { long.output }.withOutputTruncation(context)
                .execute(long.inputAsJson()).single() as UIMessagePart.Text
            assertTrue(truncated.text.startsWith("[Tool output truncated:"))
            val projected = offload(long.copy(output = listOf(truncated)))
            val again = offload(long.copy(output = listOf(projected)))
            assertEquals(projected, again)
            val bodies = listOf(
                header + error, header + "x", header + error.padEnd(200),
                offloaded.text.dropLast(200) + error.padEnd(200),
                truncated.text.dropLast(4096) + error.padEnd(4096),
            )
            val inlineMeta = toolPreviewMetadata(ALARM_TOOL_NAME, inline.inputAsJson().jsonObject, inline.output)
            val raw = (inline.output.single() as UIMessagePart.Text).copy(metadata = inlineMeta)
            for ((source, text) in listOf(inline to raw, short to offloaded, long to truncated, long to again)) {
                val metadata = requireNotNull(text.metadata)
                assertTrue(CLOCK_CONFIRMATION in metadata && SYSTEM_ALARM_RECEIPT in metadata)
                assertEquals(source !== inline, TOOL_PREVIEW_SHA256 in metadata)
                val args = source.inputAsJson().jsonObject
                assertTrue(clockOutcome(ALARM_TOOL_NAME, args, listOf(text)) is ToolOutcome.Confirmed)
                for (body in bodies) {
                    val changed = source.copy(output = listOf(text.copy(text = body)))
                    rejectClockResult(changed, ToolOutcome.Unconfirmed)
                }
            }
        }
    }

    @Test
    fun `corrupt input cannot confirm a raw schedule or retain evidence`() = runTest {
        val raw = schedule("""{"target":"app","after_minutes":5,"label":"${"x".repeat(1500)}"}""")
        for (name in listOf(ALARM_TOOL_NAME, SELF_WAKE_TOOL_NAME)) {
            rejectClockResult(alarmPart("{", raw).copy(toolName = name), ToolOutcome.Unconfirmed)
        }
    }

    @Test
    fun `app and wake confirmations require agreement to the millisecond through offload`() = runTest {
        val at = clock.millis() + 300_123L
        val raw = schedule("""{"trigger_at":$at,"label":"${"x".repeat(33_000)}"}""")
        for (name in listOf(ALARM_TOOL_NAME, SELF_WAKE_TOOL_NAME)) {
            val call = alarmPart("""{"action":"set","target":"app","trigger_at":$at}""", raw).copy(toolName = name)
            val args = call.inputAsJson().jsonObject
            assertEquals(JsonPrimitive(at), clockOutcome(name, args, listOf(offload(call))).clock?.get("trigger_at"))
            rejectClockResult(call.copy(input = call.input.replace("$at", "${at + 1}")), ToolOutcome.Unconfirmed)
            for (bad in listOf(JsonPrimitive(at - 1), JsonPrimitive("$at"), JsonPrimitive(1.5), JsonPrimitive(true), JsonNull)) {
                val changed = JsonObject(raw + ("trigger_at_millis" to bad))
                rejectClockResult(alarmPart(call.input, changed).copy(toolName = name), ToolOutcome.Unconfirmed)
            }
        }
    }

    @Test
    fun `scheduled times honor the request zone repeat and resolver contract`() {
        val at = clock.millis() + 390_000L // 00:05 Shanghai
        fun check(name: String, spec: String, valid: Boolean, extra: String = "") {
            val args = Json.parseToJsonElement("""{"target":"app"$spec}""").jsonObject
            val raw = Json.parseToJsonElement("""{"status":"scheduled","trigger_at":$at$extra}""").jsonObject
            assertEquals("$name $spec $extra", valid, clockConfirmation(name, args, raw) != null)
        }
        for (name in listOf(ALARM_TOOL_NAME, SELF_WAKE_TOOL_NAME)) {
            val zone = ""","timezone":"Asia/Shanghai""""
            val local = ""","local_datetime":"2026-12-29T00:05:00""""
            check(name, local, true)
            check(name, local, true, zone)
            check(name, local + zone, false, ""","timezone":"Asia/Singapore"""")
            check(name, local, false, ""","timezone":"Asia/Tokyo"""")
            check(name, ""","local_datetime":"2026-12-29T00:05:00+09:00"""", false)
            check(name, ""","local_datetime":"2026-12-31T00:05:00"""", false)
            check(name, ""","hour":0,"minute":5""", true, zone)
            check(name, ""","hour":0,"minute":6""", false, zone)
            check(name, ""","hour":0,"minute":5,"second":1""", false, zone)
            check(name, ""","after_minutes":6.5""", true, ""","requested_at_millis":${clock.millis()}""")
            check(name, ""","after_minutes":6.5""", false, ""","requested_at_millis":${clock.millis() + 1}""")
            check(name, ""","delay_seconds":300,"after_minutes":5""", false)
            check(name, ""","after_minutes":0""", false)
            check(name, ""","delay_seconds":-1""", false)
            check(name, ""","delay_seconds":300""", false, ""","repeat":"daily"""")
        }
        check(SELF_WAKE_TOOL_NAME, "", false)
        check(SELF_WAKE_TOOL_NAME, ""","delay_seconds":299""", false)
        check(SELF_WAKE_TOOL_NAME, ""","delay_seconds":300,"repeat":"daily"""", false)
        val daily = ""","repeat":"daily","timezone":"Asia/Shanghai""""
        val prior = at - 86_400_000L
        check(ALARM_TOOL_NAME, ""","trigger_at":$prior""" + daily, true, daily)
        check(ALARM_TOOL_NAME, ""","trigger_at":${prior + 1}""" + daily, false, daily)
        check(ALARM_TOOL_NAME, ""","trigger_at":$prior""" + daily, false, ""","repeat":"none"""")
    }

    private fun appPreview(): UIMessagePart.Tool {
        val raw = buildJsonObject {
            put("status", "scheduled")
            put("kind", "alarm")
            put("trigger_at", clock.millis() + 300_000L)
            put("note", "x".repeat(1500))
        }
        val call = alarmPart("""{"action":"set","target":"app","extra":[{"a":1,"b":2}]}""", raw)
        return call.copy(output = listOf(offload(call)))
    }

    @Test
    fun `a bound app preview cannot be replaced with its raw summary`() = runTest {
        val call = appPreview()
        val text = call.output.single() as UIMessagePart.Text
        val summary = requireNotNull(text.metadata).getValue(CLOCK_CONFIRMATION)
        rejectClockResult(call.copy(output = listOf(text.copy(text = summary.toString()))), ToolOutcome.Unconfirmed)
    }

    @Test
    fun `app preview binds the time and arguments but not JSON key order`() = runTest {
        val call = appPreview()
        val text = call.output.single() as UIMessagePart.Text
        val metadata = requireNotNull(text.metadata)
        val summary = metadata.getValue(CLOCK_CONFIRMATION).jsonObject
        val reordered = Json.parseToJsonElement("""{"extra":[{"b":2,"a":1}],"target":"app","action":"set"}""").jsonObject
        assertEquals(summary, clockOutcome(ALARM_TOOL_NAME, reordered, call.output).clock)
        val changed = JsonObject(summary + ("trigger_at" to JsonPrimitive(clock.millis() + 600_000L)))
        val edited = text.copy(metadata = JsonObject(metadata + (CLOCK_CONFIRMATION to changed)))
        rejectClockResult(call.copy(output = listOf(edited)), ToolOutcome.Unconfirmed)
        val otherArgs = JsonObject(reordered + ("label" to JsonPrimitive("different")))
        rejectClockResult(call.copy(input = otherArgs.toString()), ToolOutcome.Unconfirmed)
    }

    @Test
    fun `clock evidence cannot complete a web search`() = runTest {
        val input = """{"action":"set","after_minutes":5,"label":"${"x".repeat(1500)}"}"""
        val call = alarmPart(input, schedule(input))
        val text = offload(call)
        val metadata = requireNotNull(text.metadata)
        val search = call.copy(toolName = "search_web")
        for (key in listOf(CLOCK_CONFIRMATION, SYSTEM_ALARM_RECEIPT, TOOL_PREVIEW_SHA256)) {
            val evidence = JsonObject(mapOf(key to metadata.getValue(key), TOOL_OUTPUT_FAILED to JsonPrimitive(false)))
            rejectClockResult(search.copy(output = listOf(text.copy(metadata = evidence))), ToolOutcome.Unconfirmed)
        }
        rejectClockResult(search.copy(output = listOf(text)), ToolOutcome.Unconfirmed)
    }

    @Test
    fun `system preview cannot be replaced by raw or legacy alarm JSON`() = runTest {
        val input = """{"action":"set","after_minutes":5,"label":"${"x".repeat(1500)}"}"""
        val raw = schedule(input)
        val call = alarmPart(input, raw)
        val preview = offload(call)
        val reordered = JsonObject(call.inputAsJson().jsonObject.toList().reversed().toMap())
        assertTrue(clockOutcome(ALARM_TOOL_NAME, reordered, listOf(preview)) is ToolOutcome.Confirmed)
        for (body in listOf(raw, JsonObject(raw - "note" - "scheduled_local_time"))) {
            rejectClockResult(alarmPart(input, body, preview.metadata), ToolOutcome.Unconfirmed)
        }
    }

    @Test
    fun `preview text and hash cannot cross alarm times or original and duplicate receipts`() = runTest {
        val tool = buildAlarmTool(ContextWrapper(null), conversation, clock) { launches.add(it) }
            .withSentSystemAlarms(SentSystemAlarms())
        suspend fun call(minutes: Int): UIMessagePart.Tool {
            val input = """{"action":"set","after_minutes":$minutes,"label":"${"x".repeat(1500)}"}"""
            return alarmPart(input, tool.runSet(input))
        }
        val first = call(5)
        val original = requireNotNull(offload(first).metadata)
        for (other in listOf(call(6), call(5))) {
            val messages = history(first).toMutableList().apply {
                add(2, UIMessage.assistant("").copy(parts = listOf(other)))
            }
            val donor = ContextOffloadPolicy.apply(messages)[2].getTools().single()
            assertEquals(OrbReplyDigest.Kind.DONE, orbDigest(donor, first)?.kind)
            val text = donor.output.single() as UIMessagePart.Text
            val donorMetadata = requireNotNull(text.metadata)
            val receipt = donorMetadata.getValue(SYSTEM_ALARM_RECEIPT).jsonObject
            assertEquals(first.input == other.input, receipt["deduplicated"] == JsonPrimitive(true))
            val hash = donorMetadata.getValue(TOOL_PREVIEW_SHA256)
            val splice = text.copy(metadata = JsonObject(original + (TOOL_PREVIEW_SHA256 to hash)))
            rejectClockResult(first.copy(output = listOf(splice)), ToolOutcome.Unconfirmed)
        }
    }

    @Test
    fun `absolute timer retries ignore subsecond drift but fresh timers still require whole seconds`() = runTest {
        checkTimerRetry(5, 5, duplicate = true, elapsedMillis = 60_123L)
        launches.clear()
        val now = Clock.fixed(Instant.parse("2026-12-28T00:01:00.123Z"), ZoneId.of("UTC"))
        val fresh = schedule("""{"action":"set_timer","local_datetime":"2026-12-28T00:06:00"}""", now)
        assertTrue(fresh.text("error").contains("whole seconds"))
        assertTrue(launches.isEmpty())
    }

    @Test
    fun `same absolute timer deadline survives a minute of clock drift`() = runTest {
        checkTimerRetry(5, 5, duplicate = true)
    }

    @Test
    fun `different absolute timer deadlines with equal remaining durations both launch`() = runTest {
        checkTimerRetry(5, 6, duplicate = false)
    }

    @Test
    fun `relative timer does not reuse an absolute timer with the same duration`() = runTest {
        checkTimerRetry(5, null, duplicate = false)
    }

    @Test
    fun `absolute retry may reuse the exact deadline of a relative timer`() = runTest {
        checkTimerRetry(null, 5, duplicate = true)
    }

    @Test
    fun `timer retries require the same zone live and after approval or truncation`() = runTest {
        val context = object : ContextWrapper(null) {
            override fun getFilesDir() = outputFolder.root
        }
        val start = Clock.fixed(Instant.parse("2026-12-28T00:00:00Z"), clock.zone)
        val deadline = start.millis() + 300_000L
        val specs = listOf(
            """"delay_seconds":300""", """"trigger_at":$deadline""",
            """"local_datetime":"2026-12-28T09:05:00"""", """"hour":9,"minute":5""",
        )
        for (spec in specs) for (size in listOf(1500, 33_000)) {
            val input = """{"action":"set_timer",$spec,"label":"${"t".repeat(size)}"}"""
            val args = Json.parseToJsonElement(input).jsonObject
            val live = SentSystemAlarms()
            fun tool(time: Clock, state: SentSystemAlarms) =
                buildAlarmTool(context, conversation, time) { launches.add(it) }.withSentSystemAlarms(state)
            val original = tool(start, live)
            val part = UIMessagePart.Tool("timer", ALARM_TOOL_NAME, input, original.withOutputTruncation(context).execute(args))
            val raw = history(part)
            val compact = ContextOffloadPolicy.apply(raw)
            val states = listOf(live) + listOf(raw, compact, ContextOffloadPolicy.apply(compact)).map { messages ->
                SentSystemAlarms().apply { restoreFromTurnMessages(messages) }
            }
            for (state in states) {
                launches.clear()
                val later = Clock.offset(start, java.time.Duration.ofMillis(60_123))
                val duplicate = tool(later, state).runSet(input)
                assertEquals(JsonPrimitive(true), duplicate["deduplicated"])
                assertTrue(launches.isEmpty())
                val receipt = requireNotNull(state.captureDuplicate(args, duplicate))
                val summary = requireNotNull(clockConfirmation(ALARM_TOOL_NAME, args, duplicate))
                for (zone in listOf("Asia/Singapore", "Asia/Tokyo")) {
                    val changed = "scheduled_zone_id" to JsonPrimitive(zone)
                    assertNull(state.restoreDuplicate(args, summary, JsonObject(receipt + changed)))
                    assertNull(state.restoreRawDuplicate(args, JsonObject(duplicate + changed)))
                    val fresh = tool(start.withZone(ZoneId.of(zone)), state).runSet(input)
                    assertEquals("$spec $zone", JsonPrimitive(zone), fresh["scheduled_zone_id"])
                    assertNull(fresh["deduplicated"])
                }
                assertEquals(2, launches.size)
                assertEquals(JsonPrimitive(start.zone.id), receipt["scheduled_zone_id"])
            }
        }
    }

    private suspend fun checkTimerRetry(first: Int?, second: Int?, duplicate: Boolean, elapsedMillis: Long = 60_000L) {
        val start = Clock.fixed(Instant.parse("2026-12-28T00:00:00Z"), ZoneId.of("UTC"))
        val later = Clock.offset(start, java.time.Duration.ofMillis(elapsedMillis))
        for (label in listOf("tea", "tea".repeat(11_000))) {
            for (form in listOf("local_datetime", "hour", "trigger_at")) {
                val hourSpec = form == "hour"
                fun input(minute: Int?) = buildJsonObject {
                    put("action", if (hourSpec) "set" else "set_timer")
                    if (hourSpec) put("kind", "timer")
                    put("label", label)
                    when {
                        minute == null -> put("delay_seconds", 300)
                        hourSpec -> {
                            put("hour", 0)
                            put("minute", minute)
                        }
                        form == "trigger_at" -> put(form, start.millis() + minute * 60_000L)
                        else -> put(form, "2026-12-28T00:0$minute:00")
                    }
                }.toString()
                val sent = SentSystemAlarms()
                val trace = AssistantStageLatencyLogger({ 0L }) { _, _ -> }.start(false)
                fun tool(now: Clock, state: SentSystemAlarms) = trace.instrument(
                    buildAlarmTool(ContextWrapper(null), conversation, now) { launches.add(it) }.withSentSystemAlarms(state),
                )
                launches.clear()
                val original = input(first)
                val retry = input(second)
                val initial = alarmPart(original, tool(start, sent).runSet(original))
                val raw = tool(later, sent).runSet(retry)
                assertEquals(if (duplicate) 1 else 2, launches.size)
                assertEquals(raw["error"]?.toString(), JsonPrimitive("intent_sent"), raw["status"])
                assertEquals(if (duplicate) JsonPrimitive(true) else null, raw["deduplicated"])
                assertTrue(trace.snapshot().events.last().endsWith("ok=true"))
                val last = alarmPart(retry, raw)
                val messages = history(initial).toMutableList().apply { add(2, UIMessage.assistant("").copy(parts = listOf(last))) }
                val compact = ContextOffloadPolicy.apply(messages)
                for (turn in listOf(messages, compact, ContextOffloadPolicy.apply(compact))) {
                    val prior = turn[1].getTools().single()
                    val call = turn[2].getTools().single()
                    val restored = SentSystemAlarms().apply { restoreFromTurnMessages(turn) }
                    assertEquals(OrbReplyDigest.Kind.DONE, orbDigest(call, prior)?.kind)
                    for (part in listOf(prior, call)) {
                        val args = part.inputAsJson().jsonObject
                        assertTrue(clockOutcome(ALARM_TOOL_NAME, args, part.output, restored) is ToolOutcome.Confirmed)
                        if (turn !== messages) {
                            val meta = requireNotNull((part.output.single() as UIMessagePart.Text).metadata)
                            assertTrue(CLOCK_CONFIRMATION in meta && SYSTEM_ALARM_RECEIPT in meta)
                        }
                    }
                    val resumed = tool(later, restored).runSet(retry)
                    assertEquals(JsonPrimitive(true), resumed["deduplicated"])
                    assertEquals(raw["trigger_at_millis"], resumed["trigger_at_millis"])
                    assertTrue(trace.snapshot().events.last().endsWith("ok=true"))
                }
                assertEquals(if (duplicate) 1 else 2, launches.size)
            }
        }
    }

    @Test
    fun `raw failures and contradictory actions override valid receipts`() = runTest {
        val args = Json.parseToJsonElement(relativeWake).jsonObject
        val valid = alarmPart(relativeWake, schedule(relativeWake))
        val metadata = toolPreviewMetadata(ALARM_TOOL_NAME, args, valid.output)
        assertTrue(SYSTEM_ALARM_RECEIPT in metadata)
        val malformed = UIMessagePart.Text("  {", metadata = metadata)
        rejectClockResult(valid.copy(output = listOf(malformed)), ToolOutcome.Unconfirmed)
        val other = schedule(relativeWake, Clock.offset(clock, java.time.Duration.ofSeconds(1)))
        rejectClockResult(alarmPart(relativeWake, other, metadata), ToolOutcome.Unconfirmed)
        for ((body, expected) in listOf(
            """{"error":"NO_CLOCK_APP"}""" to ToolOutcome.Failure,
            """{"action":"cancel","status":"intent_sent","target":"app","kind":"alarm","hour":7,"minute":15}""" to ToolOutcome.Unconfirmed,
        )) {
            val raw = Json.parseToJsonElement(body).jsonObject
            for (result in listOf(raw, JsonObject(raw + ("note" to JsonPrimitive("x".repeat(33_000)))))) {
                rejectClockResult(alarmPart(relativeWake, result, metadata), expected)
            }
        }
    }

    @Test
    fun `legacy display fields may be omitted but never changed`() = runTest {
        val raw = schedule(relativeWake)
        for (key in listOf("note", "scheduled_local_time")) {
            val original = alarmPart(relativeWake, JsonObject(raw - key))
            val restored = SentSystemAlarms().apply { restoreFromTurnMessages(history(original)) }
            val tool = buildAlarmTool(ContextWrapper(null), conversation, clock) { error("sent again") }
                .withSentSystemAlarms(restored)
            assertEquals(JsonPrimitive(true), tool.runSet(relativeWake)["deduplicated"])
            for (bad in listOf(JsonPrimitive("wrong"), JsonPrimitive(1))) {
                rejectClockResult(alarmPart(relativeWake, JsonObject(raw + (key to bad))), ToolOutcome.Unconfirmed)
            }
        }
    }

    @Test
    fun `statusless timer cannot change requested duration through set`() = runTest {
        val input = """{"action":"set","kind":"timer","delay_seconds":301}"""
        val raw = Json.parseToJsonElement("""{"action":"set","kind":"timer","duration_seconds":601}""").jsonObject
        for (metadata in listOf(null, ToolOutcome.Confirmed(raw).previewMetadata())) {
            for (result in listOf(raw, JsonObject(raw + ("note" to JsonPrimitive("x".repeat(33_000)))))) {
                rejectClockResult(alarmPart(input, result, metadata), ToolOutcome.Unconfirmed)
            }
        }
    }

    private fun history(part: UIMessagePart.Tool) = listOf(
        UIMessage.user("wake"), UIMessage.assistant("").copy(parts = listOf(part)),
    ) + List(4) { UIMessage.assistant("later") }

    private fun offload(part: UIMessagePart.Tool): UIMessagePart.Text {
        val compact = ContextOffloadPolicy.apply(history(part))
        val preview = compact[1].getTools().single().output.single() as UIMessagePart.Text
        assertTrue(preview.text.startsWith("[Tool output offloaded:"))
        return preview
    }

    private suspend fun assertDispatch(case: String, part: UIMessagePart.Tool, retry: JsonObject): SystemClockIntent {
        val resume = Clock.fixed(clock.instant().plusSeconds(45), clock.zone)
        val restored = SentSystemAlarms().apply { restoreFromTurnMessages(history(part)) }
        val sent = mutableListOf<SystemClockIntent>()
        val result = buildAlarmTool(ContextWrapper(null), conversation, resume) { sent.add(it) }
            .withSentSystemAlarms(restored).runSet(retry.toString())
        assertEquals(case, "intent_sent", result.text("status"))
        assertFalse(case, "deduplicated" in result)
        assertEquals(case, 1, sent.size)
        return sent.single()
    }

    @Test
    fun `seconds timer rejects an injected minute count`() = runTest {
        checkConfirmation("set_timer", 301, mapOf("after_minutes" to 10, "hour" to 7))
    }

    @Test
    fun `whole minute timer rejects extra seconds and altered minutes`() = runTest {
        checkConfirmation("set_timer", 300, mapOf("duration_seconds" to 301, "after_minutes" to 10))
    }

    @Test
    fun `alarm rejects timer fields and changed clock time`() = runTest {
        checkConfirmation("set", 300, mapOf("duration_seconds" to 301, "after_minutes" to 10, "hour" to 7, "minute" to 9))
    }

    private suspend fun checkConfirmation(action: String, seconds: Int, changes: Map<String, Int>) {
        val args = buildJsonObject {
            put("action", action)
            if (seconds == 300) put("after_minutes", 5) else put("delay_seconds", seconds)
            put("label", "x".repeat(1500))
        }
        val result = schedule(args.toString())
        val raw = UIMessagePart.Text(result.toString())
        val call = UIMessagePart.Tool("prior", ALARM_TOOL_NAME, args.toString(), listOf(raw))
        val preview = offload(call)
        val metadata = requireNotNull(preview.metadata)
        val confirmation = metadata.getValue(CLOCK_CONFIRMATION).jsonObject
        assertEquals(result, SystemAlarmReceipt.restore(args, metadata))
        assertEquals(confirmation, clockOutcome(ALARM_TOOL_NAME, args, listOf(preview)).clock)
        assertEquals(metadata, offload(call.copy(output = listOf(preview))).metadata)

        suspend fun reject(case: String, changed: JsonObject) {
            val output = listOf(preview.copy(metadata = changed))
            val prior = call.copy(output = output)
            assertNull(case, SystemAlarmReceipt.restore(args, changed))
            assertDispatch(case, prior, args)
            assertNull(case, clockOutcome(ALARM_TOOL_NAME, args, output).clock)
            for (text in listOf(preview.text, "[Tool output truncated: " + "x".repeat(1500))) {
                val part = preview.copy(text = text, metadata = changed)
                val projected = offload(call.copy(output = listOf(part))).metadata.orEmpty()
                assertFalse(case, CLOCK_CONFIRMATION in projected)
                assertFalse(case, SYSTEM_ALARM_RECEIPT in projected)
            }
        }
        for ((key, value) in changes) {
            val bad = JsonObject(confirmation + (key to JsonPrimitive(value)))
            reject(key, JsonObject(metadata + (CLOCK_CONFIRMATION to bad)))
            val unreceipted = JsonObject(mapOf(CLOCK_CONFIRMATION to bad))
            val original = call.copy(output = listOf(raw.copy(metadata = unreceipted)))
            assertDispatch("raw $key", original, args)
            val compact = offload(original).metadata.orEmpty()
            assertFalse(key, CLOCK_CONFIRMATION in compact || SYSTEM_ALARM_RECEIPT in compact)
        }
        for (bad in listOf(
            JsonPrimitive("invalid"), JsonObject(confirmation - "status"),
            JsonObject(confirmation + ("label" to JsonPrimitive("extra"))),
            JsonObject(confirmation + ("target" to JsonPrimitive("app"))),
        )) reject(bad.toString(), JsonObject(metadata + (CLOCK_CONFIRMATION to bad)))
        if (action == "set_timer" && seconds == 300) {
            val redundant = JsonObject(confirmation + ("duration_seconds" to JsonPrimitive(300)))
            reject("extra matching seconds", JsonObject(metadata + (CLOCK_CONFIRMATION to redundant)))
        }
        val receipt = metadata.getValue(SYSTEM_ALARM_RECEIPT).jsonObject
        reject("invalid receipt", JsonObject(metadata + (SYSTEM_ALARM_RECEIPT to JsonObject(receipt - "call_sha256"))))
    }

    private fun orbDigest(part: UIMessagePart.Tool, vararg earlier: UIMessagePart.Tool): OrbReplyDigest? = orbReplyDigest(
        GeminiAssistantUiState(
            phase = AssistantPhase.STREAMING,
            userMessageId = conversation,
            reply = earlier.toList() + part.copy(startedAt = kotlin.time.Instant.fromEpochMilliseconds(1)),
        ),
        clock.zone,
    ) { _, _ -> "approval" }

    @Test
    fun `raw confirmations reject contradictory and mistyped time fields`() = runTest {
        val timerRetry = Json.parseToJsonElement("""{"action":"set_timer","delay_seconds":301}""").jsonObject
        val alarmRetry = Json.parseToJsonElement("""{"action":"set","hour":7,"minute":15}""").jsonObject
        suspend fun check(name: String, args: String, body: String, retry: JsonObject? = null) {
            val input = Json.parseToJsonElement(args).jsonObject
            val rawPart = UIMessagePart.Tool("prior", name, args, listOf(UIMessagePart.Text(body)))
            assertNull(body, clockOutcome(name, input, rawPart.output).clock)
            assertNotEquals(body, OrbReplyDigest.Kind.DONE, orbDigest(rawPart)?.kind)
            if (retry != null) assertDispatch(body, rawPart, retry)
            val rawJson = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return
            assertNull(body, clockConfirmation(name, input, rawJson))
            val longJson = JsonObject(rawJson + ("note" to JsonPrimitive("x".repeat(1500))))
            val longPart = UIMessagePart.Tool("prior", name, args, listOf(UIMessagePart.Text(longJson.toString())))
            assertNull(body, clockConfirmation(name, input, longJson))
            assertNull(body, clockOutcome(name, input, longPart.output).clock)
            val offloaded = offload(longPart)
            val meta = offloaded.metadata.orEmpty()
            assertFalse(body, CLOCK_CONFIRMATION in meta)
            assertFalse(body, SYSTEM_ALARM_RECEIPT in meta)
            if (retry != null) assertDispatch("offloaded $body", longPart.copy(output = listOf(offloaded)), retry)
        }
        check(SELF_WAKE_TOOL_NAME, """{"action":1}""", """{"status":"scheduled","kind":"self_wake","trigger_at":123}""")
        check(SELF_WAKE_TOOL_NAME, """{"action":"schedule"}""", """{"action":false,"kind":"self_wake","trigger_at":123}""")
        for (time in listOf(
            """"duration_seconds":301,"after_minutes":10""", """"duration_seconds":301,"after_minutes":null""",
            """"duration_seconds":301,"hour":0""", """"duration_seconds":301,"minute":0""",
            """"duration_seconds":0""", """"duration_seconds":-1""", """"duration_seconds":"301"""",
            """"after_minutes":5""", """"duration_seconds":300,"after_minutes":0""",
        )) check(ALARM_TOOL_NAME, """{"action":"set_timer"}""", """{"kind":"timer",$time}""", timerRetry)
        for (kind in listOf("alarm", "reminder", "self_wake")) {
            val name = if (kind == "self_wake") SELF_WAKE_TOOL_NAME else ALARM_TOOL_NAME
            val retry = alarmRetry.takeIf { name == ALARM_TOOL_NAME }
            for (time in listOf(
                """"hour":7,"minute":15,"duration_seconds":301""", """"hour":7,"minute":15,"after_minutes":5""",
                """"hour":24,"minute":0""", """"hour":0,"minute":60""", """"hour":"7","minute":15""",
                """"hour":7,"minute":15,"local_datetime":"other"""",
                """"hour":7,"minute":15,"local_datetime":"other""",
            )) check(name, """{"action":"set"}""", """{"kind":"$kind",$time}""", retry)
        }
    }

    @Test
    fun `absolute timer duration cannot redefine its request instant`() = runTest {
        val trigger = clock.instant().plusSeconds(300).toEpochMilli()
        for ((key, value) in listOf(
            "local_datetime" to JsonPrimitive("2026-12-29T00:03:30"),
            "trigger_at" to JsonPrimitive(trigger),
        )) {
            val args = buildJsonObject {
                put("action", "set_timer")
                put(key, value)
                put("label", "t".repeat(1500))
            }
            val first = schedule(args.toString())
            assertEquals(JsonPrimitive(300), first["duration_seconds"])
            val altered = JsonObject(first + ("duration_seconds" to JsonPrimitive(301)))
            val retry = JsonObject(args - key + ("delay_seconds" to JsonPrimitive(301)))
            checkReplayRejected(args, first, args, altered, retry)
        }
    }

    @Test
    fun `fractional delay cannot move the original alarm request within the same second`() = runTest {
        val args = buildJsonObject {
            put("action", "set")
            put("after_minutes", 5)
            put("label", "a".repeat(1500))
        }
        val first = schedule(args.toString())
        assertEquals("2026-12-29T00:04", first.text("scheduled_local_time"))
        for (minutes in listOf(4.99, 5.001)) {
            val changed = JsonObject(args + ("after_minutes" to JsonPrimitive(minutes)))
            checkReplayRejected(args, first, changed, first, changed)
        }
    }

    private suspend fun checkReplayRejected(
        original: JsonObject,
        first: JsonObject,
        input: JsonObject,
        output: JsonObject,
        retry: JsonObject,
    ) {
        fun call(args: JsonObject, result: JsonObject) = UIMessagePart.Tool(
            "prior", ALARM_TOOL_NAME, args.toString(), listOf(UIMessagePart.Text(result.toString())),
        )
        suspend fun assertFresh(case: String, part: UIMessagePart.Tool) {
            val sent = assertDispatch(case, part, retry)
            if (retry.text("action") == "set_timer") {
                assertEquals(case, AlarmClock.ACTION_SET_TIMER, sent.action)
                assertEquals(case, 301, sent.numbers[AlarmClock.EXTRA_LENGTH])
            } else {
                assertEquals(case, AlarmClock.ACTION_SET_ALARM, sent.action)
                assertEquals(case, 0, sent.numbers[AlarmClock.EXTRA_HOUR])
                assertEquals(case, 5, sent.numbers[AlarmClock.EXTRA_MINUTES])
            }
        }
        val raw = call(input, output)
        assertFresh("raw", raw)
        assertNull(SystemAlarmReceipt.capture(input, output))
        val preview = offload(raw)
        assertFalse(SYSTEM_ALARM_RECEIPT in requireNotNull(preview.metadata))
        assertFresh("first offload", raw.copy(output = listOf(preview)))

        val valid = offload(call(original, first))
        val metadata = requireNotNull(valid.metadata)
        val receipt = metadata.getValue(SYSTEM_ALARM_RECEIPT).jsonObject
        assertEquals(JsonPrimitive(clock.millis()), first["requested_at_millis"])
        assertEquals(first["requested_at_millis"], receipt["requested_at_millis"])
        assertEquals(first, SystemAlarmReceipt.restore(original, metadata))
        val changed = if (input == original) {
            JsonObject(receipt + ("duration_seconds" to JsonPrimitive(301)))
        } else receipt
        val altered = JsonObject(metadata + (SYSTEM_ALARM_RECEIPT to changed))
        assertNull(SystemAlarmReceipt.restore(input, altered))
        assertFresh("post-receipt", raw.copy(output = listOf(valid.copy(metadata = altered))))
    }

    @Test
    fun `only a bounded numeric dispatch sample can restore timers and alarms`() = runTest {
        val sampled = Clock.fixed(clock.instant().plusMillis(753), clock.zone)
        for (action in listOf("set_timer", "set")) {
            val args = buildJsonObject {
                put("action", action)
                put("delay_seconds", 300)
                put("label", "x".repeat(1500))
            }
            val result = schedule(args.toString(), sampled)
            val output = UIMessagePart.Text(result.toString())
            val call = UIMessagePart.Tool("prior", ALARM_TOOL_NAME, args.toString(), listOf(output))
            val preview = offload(call)
            val metadata = requireNotNull(preview.metadata)
            val receipt = metadata.getValue(SYSTEM_ALARM_RECEIPT).jsonObject
            val key = "requested_at_millis"
            assertEquals(JsonPrimitive(sampled.millis()), result[key])
            assertEquals(result[key], receipt[key])
            assertEquals(result, SystemAlarmReceipt.restore(args, metadata))
            for (bad in listOf(null, JsonPrimitive(sampled.millis().toString()), JsonPrimitive(sampled.millis() + 1))) {
                fun change(fields: JsonObject) = JsonObject(if (bad == null) fields - key else fields + (key to bad))
                val raw = change(result)
                assertNull(SystemAlarmReceipt.capture(args, raw))
                assertDispatch("raw $action $bad", call.copy(output = listOf(UIMessagePart.Text(raw.toString()))), args)
                val meta = JsonObject(metadata + (SYSTEM_ALARM_RECEIPT to change(receipt)))
                assertNull(SystemAlarmReceipt.restore(args, meta))
                val saved = call.copy(output = listOf(preview.copy(metadata = meta)))
                assertDispatch("receipt $action $bad", saved, args)
            }
            for (instant in listOf(Instant.EPOCH, Instant.now().plusSeconds(86_400))) {
                val invalid = schedule(args.toString(), Clock.fixed(instant, clock.zone))
                assertEquals("intent_sent", invalid.text("status"))
                assertNull(SystemAlarmReceipt.capture(args, invalid))
                val raw = call.copy(output = listOf(UIMessagePart.Text(invalid.toString())))
                assertDispatch("out of range $action $instant", raw, args)
            }
        }
    }

    private suspend fun checkInvalidHistory(action: String, intent: String) {
        val args = buildJsonObject {
            put("action", action)
            put("delay_seconds", 300)
            put("label", "a".repeat(1500))
        }
        val result = schedule(args.toString())
        val output = UIMessagePart.Text(result.toString())
        val call = UIMessagePart.Tool("prior", ALARM_TOOL_NAME, args.toString(), listOf(output))
        val validPreview = offload(call)
        val metadata = requireNotNull(validPreview.metadata)
        assertEquals(result, SystemAlarmReceipt.restore(args, metadata))
        suspend fun assertFresh(case: String, part: UIMessagePart.Tool) {
            val sent = assertDispatch(case, part, args)
            assertEquals(case, intent, sent.action)
            if (action == "set_timer") assertEquals(case, 300, sent.numbers[AlarmClock.EXTRA_LENGTH])
        }
        for ((key, value) in listOf(
            "target" to JsonPrimitive("app"), "target" to JsonPrimitive("other"),
            "repeat" to JsonPrimitive("daily"), "repeat" to JsonPrimitive("weekly"),
            "ai_message" to JsonPrimitive(true), "preset" to JsonPrimitive("morning_brief"),
            "preset" to JsonPrimitive("other"), "kind" to JsonPrimitive("reminder"),
            "kind" to JsonPrimitive("unknown"), "days" to JsonPrimitive(8),
            "ai_message" to JsonPrimitive("invalid"), "target" to buildJsonObject {},
            "action" to JsonPrimitive("cancel"), "delay_seconds" to JsonPrimitive(301),
            "hour" to JsonPrimitive(7), "label" to JsonPrimitive("other"),
        )) {
            val case = "$action $key=$value"
            val changed = JsonObject(args + (key to value))
            val raw = call.copy(input = changed.toString())
            assertNull("raw outcome $case", clockOutcome(ALARM_TOOL_NAME, changed, raw.output).clock)
            assertFresh("raw $case", raw)
            assertNull(case, SystemAlarmReceipt.capture(changed, result))
            val preview = offload(raw)
            val previewMeta = requireNotNull(preview.metadata)
            assertFalse(case, CLOCK_CONFIRMATION in previewMeta)
            assertFalse(case, SYSTEM_ALARM_RECEIPT in previewMeta)
            assertNull("preview outcome $case", clockOutcome(ALARM_TOOL_NAME, changed, listOf(preview)).clock)
            assertFresh("offloaded $case", raw.copy(output = listOf(preview)))
            assertNull(case, SystemAlarmReceipt.restore(changed, metadata))
            assertNull("validPreview outcome $case", clockOutcome(ALARM_TOOL_NAME, changed, listOf(validPreview)).clock)
            assertFresh("post-receipt $case", raw.copy(output = listOf(validPreview)))

            // Older versions could bind a real result to an invalid call on first offload.
            val digest = MessageDigest.getInstance("SHA-256").digest("$changed\n$result".encodeToByteArray()).toHexString()
            val saved = metadata.getValue(SYSTEM_ALARM_RECEIPT).jsonObject
            val oldReceipt = JsonObject(saved + ("call_sha256" to JsonPrimitive(digest)))
            val oldMetadata = JsonObject(metadata + (SYSTEM_ALARM_RECEIPT to oldReceipt))
            assertNull("old receipt $case", SystemAlarmReceipt.restore(changed, oldMetadata))
        }
    }

    @Test
    fun `offloaded system alarm restores its trimmed label only from matching input and valid receipt`() = runTest {
        val label = "a".repeat(33_000)
        val input = """{"action":"set","after_minutes":5,"label":"  $label  "}"""
        val first = Clock.fixed(Instant.parse("2026-12-28T16:08:30Z"), clock.zone)
        val result = schedule(input, first)
        val call = UIMessagePart.Tool("prior", ALARM_TOOL_NAME, input, listOf(UIMessagePart.Text(result.toString())))
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(call))
        val compact = ContextOffloadPolicy.apply(listOf(message) + List(4) { UIMessage.user("later") }).first()
        val preview = compact.getTools().single().output.single() as UIMessagePart.Text
        val metadata = requireNotNull(preview.metadata)
        assertTrue(metadata.toString().encodeToByteArray().size < 1024)
        val resume = Clock.fixed(Instant.parse("2026-12-28T16:13:01Z"), clock.zone)
        fun restore(args: String = input, meta: JsonObject = metadata): Tool {
            val prior = call.copy(input = args, output = listOf(preview.copy(metadata = meta)))
            val restored = SentSystemAlarms().apply {
                restoreFromTurnMessages(listOf(UIMessage.user("wake"), message.copy(parts = listOf(prior))))
            }
            return buildAlarmTool(ContextWrapper(null), conversation, resume) { launches.add(it) }
                .withSentSystemAlarms(restored)
        }
        val correction = restore().runSet("""{"action":"set","hour":0,"minute":13}""")
        assertEquals(1, launches.size)
        assertEquals(JsonPrimitive(true), correction["deduplicated"])
        assertTrue(correction.text("label") == label)
        assertEquals(result["trigger_at"], correction["trigger_at"])
        assertEquals(result["exact_target_local"], correction["exact_target_local"])
        assertEquals("Duplicate skipped. ${result.text("note")}", correction.text("note"))

        val receipt = metadata.getValue("rikkahub.systemAlarm").jsonObject
        assertTrue(receipt.text("label_sha256").matches(Regex("[a-f0-9]{64}")))
        for ((key, invalid) in mapOf(
            "label_sha256" to JsonPrimitive("0".repeat(64)),
            "scheduled_zone_id" to JsonPrimitive("Bad/Zone"),
            "status" to JsonPrimitive("scheduled"),
            "kind" to JsonPrimitive("timer"),
            "trigger_at" to JsonPrimitive(0),
            "exact_target_local" to JsonPrimitive("not a date"),
            "rounded_up_to_whole_minute" to JsonPrimitive("true"),
            "daily" to JsonPrimitive(true),
        )) {
            val tampered = JsonObject(receipt + (key to invalid))
            val meta = JsonObject(metadata + ("rikkahub.systemAlarm" to tampered))
            assertFalse(key, "deduplicated" in restore(meta = meta).runSet(input))
        }
        val missingHash = JsonObject(receipt - "label_sha256")
        val incomplete = JsonObject(metadata + ("rikkahub.systemAlarm" to missingHash))
        assertFalse("deduplicated" in restore(meta = incomplete).runSet(input))
        for (args in listOf("{}", input.replace(label, "other"), input.replace("5,", "6,"))) {
            assertFalse("deduplicated" in restore(args).runSet(input))
        }
    }

    @Test
    fun `same id alarm previews restore each matching receipt but reject mismatched input`() = runTest {
        val calls = listOf("a", "b").map { prefix ->
            val input = """{"action":"set","after_minutes":5,"label":"${prefix.repeat(33_000)}"}"""
            UIMessagePart.Tool("", ALARM_TOOL_NAME, input, listOf(UIMessagePart.Text(schedule(input).toString())))
        }
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = calls)
        val previews = ContextOffloadPolicy.apply(listOf(message) + List(4) { UIMessage.user("later") }).first().getTools()
        for (preview in previews) {
            val text = preview.output.single() as UIMessagePart.Text
            assertTrue(SYSTEM_ALARM_RECEIPT in requireNotNull(text.metadata))
        }
        fun restore(parts: List<UIMessagePart.Tool>): Tool {
            val restored = SentSystemAlarms().apply {
                restoreFromTurnMessages(listOf(UIMessage.user("wake"), message.copy(parts = parts)))
            }
            return buildAlarmTool(ContextWrapper(null), conversation, clock) { launches.add(it) }
                .withSentSystemAlarms(restored)
        }
        for (id in listOf("", "  ", "reused")) {
            val tool = restore(previews.map { it.copy(toolCallId = id) })
            for (call in calls) assertEquals(JsonPrimitive(true), tool.runSet(call.input)["deduplicated"])
        }
        assertEquals(2, launches.size)
        val mismatched = previews.first().copy(input = calls.first().input.replace("5,", "6,"))
        val tool = restore(listOf(mismatched, previews.last()))
        assertFalse("deduplicated" in tool.runSet(mismatched.input))
        assertEquals(JsonPrimitive(true), tool.runSet(calls.last().input)["deduplicated"])
        assertEquals(3, launches.size)
    }

    @Test
    fun `approval rebuild distinguishes zone IDs even at the same offset`() = runTest {
        val sent = schedule(relativeWake)
        assertEquals(JsonPrimitive(true), rebuild(sent).runSet(relativeWake)["deduplicated"])
        val retry = rebuild(sent, ZoneId.of("Asia/Singapore")).runSet(relativeWake)
        assertEquals(2, launches.size)
        assertFalse("deduplicated" in retry)
        assertEquals("Asia/Shanghai", sent.text("scheduled_zone_id"))
        assertEquals("Asia/Singapore", retry.text("scheduled_zone_id"))
    }

    @Test
    fun `invalid persisted zone never falls back to an offset`() = runTest {
        val sent = schedule(relativeWake)
        val malformed = JsonObject(sent + ("scheduled_zone_id" to JsonPrimitive("Invalid/Zone")))
        assertFalse("deduplicated" in rebuild(malformed).runSet(relativeWake))
        assertEquals(2, launches.size)
    }

    @Test
    fun `legacy formatted time one second off trigger cannot suppress a retry`() = runTest {
        val legacy = schedule(relativeWake) - "scheduled_local_time" - "scheduled_zone_id"
        val mismatch = JsonObject(legacy + ("formatted_time" to JsonPrimitive("2026-12-29 00:04:01 +08:00")))
        assertEquals("2026-12-29 00:04:00 +08:00", legacy.getValue("formatted_time").jsonPrimitive.content)
        assertFalse("deduplicated" in rebuild(mismatch).runSet(relativeWake))
        assertEquals(2, launches.size)
    }

    @Test
    fun `relative retries across a minute boundary return the first dispatch`() = runTest {
        var now = Clock.fixed(Instant.parse("2026-12-28T16:08:59Z"), clock.zone)
        val tool = buildAlarmTool(ContextWrapper(null), conversation, clockProvider = { now }) { launches.add(it) }
        val relative = """{"action":"set","after_minutes":5}"""
        val first = tool.runSet(relative)
        assertEquals("2026-12-29T00:14", first.text("scheduled_local_time"))

        now = Clock.fixed(Instant.parse("2026-12-28T16:09:01Z"), clock.zone)
        for (spec in listOf(relative, """{"action":"set","delay_seconds":300}""")) {
            val retry = tool.runSet(spec)
            assertEquals(1, launches.size)
            assertEquals(JsonPrimitive(true), retry["deduplicated"])
            assertEquals(first.text("requested_at_local"), retry.text("requested_at_local"))
            assertEquals(first.text("scheduled_local_time"), retry.text("scheduled_local_time"))
            assertEquals(first.text("trigger_at"), retry.text("trigger_at"))
        }
    }

    @Test
    fun `relative retry returns the sent alarm even if recomputing would skip the next occurrence`() = runTest {
        var now = Clock.fixed(Instant.parse("2026-12-28T16:08:00Z"), clock.zone)
        val tool = buildAlarmTool(ContextWrapper(null), conversation, clockProvider = { now }) { launches.add(it) }
        val spec = """{"action":"set","delay_seconds":86400}"""
        val first = tool.runSet(spec)
        assertEquals("2026-12-30T00:08", first.text("scheduled_local_time"))

        now = Clock.fixed(Instant.parse("2026-12-28T16:09:01Z"), clock.zone)
        val retry = tool.runSet(spec)
        assertEquals(JsonPrimitive(true), retry["deduplicated"])
        assertEquals(first.text("trigger_at"), retry.text("trigger_at"))
        assertEquals(1, launches.size)
    }

    @Test
    fun `relative keys require a successful launch and match zone repeat and trimmed label`() = runTest {
        var now = clock
        val tool = buildAlarmTool(ContextWrapper(null), conversation, clockProvider = { now }) {
            launches.add(it)
            launches.size > 1
        }
        val spec = """{"action":"set","after_minutes":5,"label":"A"}"""
        assertEquals("NO_CLOCK_APP", tool.runSet(spec).text("error"))
        assertEquals("intent_sent", tool.runSet(spec).text("status"))
        now = Clock.fixed(clock.instant().plusSeconds(60), clock.zone)
        val retry = tool.runSet("""{"action":"set","delay_seconds":300,"label":" A "}""")
        assertEquals(JsonPrimitive(true), retry["deduplicated"])
        tool.runSet("""{"action":"set","after_minutes":5,"label":"B"}""")
        tool.runSet("""{"action":"set","after_minutes":5,"label":"A","repeat":"daily"}""")
        now = now.withZone(ZoneId.of("Asia/Tokyo"))
        assertEquals("2026-12-29T01:05", tool.runSet(spec).text("scheduled_local_time"))
        assertEquals(listOf("A", "A", "B", "A", "A"), launches.map { it.label })
        assertEquals(listOf(false, false, false, true, false), launches.map { it.daily })
    }

    @Test
    fun `adjacent relative delays never consume rounding aliases in either order`() = runTest {
        val now = Clock.fixed(Instant.parse("2026-12-28T16:08:30Z"), clock.zone)
        for (secondLabel in listOf("B", "A")) {
            val alarms = listOf(5 to "A", 4 to secondLabel)
            for (order in listOf(alarms, alarms.reversed())) {
                val sent = mutableListOf<SystemClockIntent>()
                val tool = buildAlarmTool(ContextWrapper(null), conversation, now) { sent.add(it) }
                for ((delay, label) in order) {
                    tool.runSet("""{"action":"set","after_minutes":$delay,"label":"$label"}""")
                }
                assertEquals(order.map { it.second }, sent.map { it.label })
                val expectedMinutes = if (order == alarms) listOf(14, 13) else listOf(13, 14)
                assertEquals(expectedMinutes, sent.map { it.numbers[AlarmClock.EXTRA_MINUTES] })
            }
        }
    }

    @Test
    fun `only compatible explicit corrections match a rounded relative alarm`() = runTest {
        val now = Clock.fixed(Instant.parse("2026-12-28T16:08:30Z"), clock.zone)
        val tool = buildAlarmTool(ContextWrapper(null), conversation, now) { launches.add(it) }
        val first = tool.runSet("""{"action":"set","after_minutes":5,"label":"起床"}""")
        for (spec in listOf(
            """{"action":"set","hour":0,"minute":13}""",
            """{"action":"set","hour":0,"minute":13,"label":"起床"}""",
            """{"action":"set","local_datetime":"2026-12-29T00:13","label":" 起床 "}""",
            """{"action":"set","target":"system_clock","kind":"alarm","trigger_at":${Instant.parse("2026-12-28T16:13:00Z").toEpochMilli()}}""",
        )) {
            val retry = tool.runSet(spec)
            assertEquals(JsonPrimitive(true), retry["deduplicated"])
            assertEquals(first.text("trigger_at"), retry.text("trigger_at"))
            assertEquals("起床", retry.text("label"))
        }
        assertEquals(1, launches.size)
        val other = tool.runSet("""{"action":"set","hour":0,"minute":13,"label":"吃药"}""")
        assertFalse("deduplicated" in other)
        assertEquals(listOf("起床", "吃药"), launches.map { it.label })
        assertEquals(listOf(14, 13), launches.map { it.numbers[AlarmClock.EXTRA_MINUTES] })
        val otherRetry = tool.runSet("""{"action":"set","hour":0,"minute":13,"label":"吃药"}""")
        assertEquals(JsonPrimitive(true), otherRetry["deduplicated"])
        assertEquals("吃药", otherRetry.text("label"))
        val unnamedCorrection = tool.runSet("""{"action":"set","hour":0,"minute":13}""")
        assertEquals(JsonPrimitive(true), unnamedCorrection["deduplicated"])
        assertEquals("起床", unnamedCorrection.text("label"))
        assertEquals(2, launches.size)
    }

    @Test
    fun `different relative requests landing in the same rounded minute dispatch in both orders`() = runTest {
        val crossMinute = listOf(
            Instant.parse("2026-12-28T16:08:59Z") to ("""{"action":"set","after_minutes":5,"label":"A"}""" to "A"),
            Instant.parse("2026-12-28T16:09:01Z") to ("""{"action":"set","after_minutes":4}""" to DEFAULT_ALARM_LABEL),
        )
        for (order in listOf(crossMinute, crossMinute.reversed())) {
            val sent = mutableListOf<SystemClockIntent>()
            var now = Clock.fixed(order.first().first, clock.zone)
            val tool = buildAlarmTool(ContextWrapper(null), conversation, clockProvider = { now }) { sent.add(it) }
            for ((instant, specAndLabel) in order) {
                now = Clock.fixed(instant, clock.zone)
                val result = tool.runSet(specAndLabel.first)
                assertFalse("deduplicated" in result)
                assertEquals("2026-12-29T00:14", result.text("scheduled_local_time"))
                assertEquals(specAndLabel.second, result.text("label"))
            }
            assertEquals(order.map { it.second.second }, sent.map { it.label })
            assertEquals(listOf(14, 14), sent.map { it.numbers[AlarmClock.EXTRA_MINUTES] })
        }

        val fixedNow = Clock.fixed(Instant.parse("2026-12-28T16:08:30Z"), clock.zone)
        for (secondSpec in listOf(
            """{"action":"set","delay_seconds":301}""" to DEFAULT_ALARM_LABEL,
            """{"action":"set","delay_seconds":301,"label":"A"}""" to "A",
        )) {
            val pair = listOf("""{"action":"set","delay_seconds":300,"label":"A"}""" to "A", secondSpec)
            for (order in listOf(pair, pair.reversed())) {
                val sent = mutableListOf<SystemClockIntent>()
                val tool = buildAlarmTool(ContextWrapper(null), conversation, fixedNow) { sent.add(it) }
                for ((spec, expectedLabel) in order) {
                    val result = tool.runSet(spec)
                    assertFalse("deduplicated" in result)
                    assertEquals(expectedLabel, result.text("label"))
                }
                assertEquals(order.map { it.second }, sent.map { it.label })
                assertEquals(2, sent.size)
                for ((spec, expectedLabel) in order) {
                    val retry = tool.runSet(spec)
                    assertEquals(JsonPrimitive(true), retry["deduplicated"])
                    assertEquals(expectedLabel, retry.text("label"))
                }
                assertEquals(2, sent.size)
            }
        }
    }

    @Test
    fun `relative default label and explicit named label stay symmetric while default rounding corrections deduplicate`() = runTest {
        val now = Clock.fixed(Instant.parse("2026-12-28T16:08:30Z"), clock.zone)
        val pair = listOf(
            """{"action":"set","after_minutes":5}""" to DEFAULT_ALARM_LABEL,
            """{"action":"set","hour":0,"minute":14,"label":"A"}""" to "A",
        )
        for (order in listOf(pair, pair.reversed())) {
            val sent = mutableListOf<SystemClockIntent>()
            val tool = buildAlarmTool(ContextWrapper(null), conversation, now) { sent.add(it) }
            for ((spec, expectedLabel) in order) {
                val result = tool.runSet(spec)
                assertFalse("deduplicated" in result)
                assertEquals(expectedLabel, result.text("label"))
            }
            assertEquals(order.map { it.second }, sent.map { it.label })
            assertEquals(2, sent.size)
        }

        val sent = mutableListOf<SystemClockIntent>()
        val tool = buildAlarmTool(ContextWrapper(null), conversation, now) { sent.add(it) }
        val first = tool.runSet("""{"action":"set","after_minutes":5}""")
        for (correction in listOf(
            """{"action":"set","hour":0,"minute":13}""",
            """{"action":"set","hour":0,"minute":13,"label":"闹钟"}""",
            """{"action":"set","hour":0,"minute":14}""",
            """{"action":"set","hour":0,"minute":14,"label":"闹钟"}""",
        )) {
            val retry = tool.runSet(correction)
            assertEquals(JsonPrimitive(true), retry["deduplicated"])
            assertEquals(first.text("trigger_at"), retry.text("trigger_at"))
            assertEquals(DEFAULT_ALARM_LABEL, retry.text("label"))
        }
        assertEquals(1, sent.size)
    }

    @Test
    fun `rounding corrections across raw target minute boundary deduplicate without swallowing distinct alarms`() = runTest {
        for (boundary in listOf(
            Instant.parse("2026-12-28T16:12:59Z"), // 00:12:59 before raw target minute
            Instant.parse("2026-12-28T16:13:00Z"), // 00:13:00 exact raw target minute
            Instant.parse("2026-12-28T16:13:01Z"), // 00:13:01 after raw target minute, before 00:14
            Instant.parse("2026-12-28T16:13:59Z"), // 00:13:59 last second before scheduled 00:14
        )) {
            val sent = mutableListOf<SystemClockIntent>()
            var now = Clock.fixed(Instant.parse("2026-12-28T16:08:30Z"), clock.zone)
            val tool = buildAlarmTool(ContextWrapper(null), conversation, clockProvider = { now }) { sent.add(it) }
            val first = tool.runSet("""{"action":"set","after_minutes":5}""")
            assertEquals("2026-12-29T00:14", first.text("scheduled_local_time"))
            now = Clock.fixed(boundary, clock.zone)
            val correction = tool.runSet("""{"action":"set","hour":0,"minute":13}""")
            assertEquals(boundary.toString(), JsonPrimitive(true), correction["deduplicated"])
            assertEquals(boundary.toString(), first.text("trigger_at"), correction.text("trigger_at"))
            assertEquals(boundary.toString(), 1, sent.size)
        }

        // Short sub-minute delay: 00:08:30 + 20s -> 00:09, then 00:08:32 date-less 00:08 correction
        run {
            val sent = mutableListOf<SystemClockIntent>()
            var now = Clock.fixed(Instant.parse("2026-12-28T16:08:30Z"), clock.zone)
            val tool = buildAlarmTool(ContextWrapper(null), conversation, clockProvider = { now }) { sent.add(it) }
            val first = tool.runSet("""{"action":"set","delay_seconds":20}""")
            assertEquals("2026-12-29T00:09", first.text("scheduled_local_time"))
            now = Clock.fixed(Instant.parse("2026-12-28T16:08:32Z"), clock.zone)
            val correction = tool.runSet("""{"action":"set","hour":0,"minute":8}""")
            assertEquals(JsonPrimitive(true), correction["deduplicated"])
            assertEquals(first.text("trigger_at"), correction.text("trigger_at"))
            assertEquals(1, sent.size)
        }

        // Must NOT swallow explicit next-day dates, different labels, different repeat, different zones, or post-expiry calls
        val tomorrowEpoch = Instant.parse("2026-12-29T16:13:00Z").toEpochMilli()
        for ((checkName, secondNow, secondSpec) in listOf(
            Triple("explicit_local_datetime_tomorrow", Clock.fixed(Instant.parse("2026-12-28T16:13:01Z"), clock.zone), """{"action":"set","local_datetime":"2026-12-30T00:13"}"""),
            Triple("explicit_trigger_at_tomorrow", Clock.fixed(Instant.parse("2026-12-28T16:13:01Z"), clock.zone), """{"action":"set","target":"system_clock","kind":"alarm","trigger_at":$tomorrowEpoch}"""),
            Triple("different_explicit_label", Clock.fixed(Instant.parse("2026-12-28T16:13:01Z"), clock.zone), """{"action":"set","hour":0,"minute":13,"label":"起床"}"""),
            Triple("different_repeat_daily", Clock.fixed(Instant.parse("2026-12-28T16:13:01Z"), clock.zone), """{"action":"set","hour":0,"minute":13,"repeat":"daily"}"""),
            Triple("different_zone_tokyo", Clock.fixed(Instant.parse("2026-12-28T16:13:01Z"), ZoneId.of("Asia/Tokyo")), """{"action":"set","hour":0,"minute":13}"""),
            Triple("after_scheduled_alarm_expired", Clock.fixed(Instant.parse("2026-12-28T16:14:00Z"), clock.zone), """{"action":"set","hour":0,"minute":13}"""),
        )) {
            val sent = mutableListOf<SystemClockIntent>()
            var now = Clock.fixed(Instant.parse("2026-12-28T16:08:30Z"), clock.zone)
            val tool = buildAlarmTool(ContextWrapper(null), conversation, clockProvider = { now }) { sent.add(it) }
            tool.runSet("""{"action":"set","after_minutes":5}""")
            now = secondNow
            val second = tool.runSet(secondSpec)
            assertFalse(checkName, "deduplicated" in second)
            assertEquals(checkName, "intent_sent", second.text("status"))
            assertEquals(checkName, 2, sent.size)
        }
    }

    @Test
    fun `legacy raw results without a dispatch timestamp cannot suppress a retry`() = runTest {
        val partialLegacyOutput = buildJsonObject {
            put("target", SYSTEM_CLOCK)
            put("intent_action", AlarmClock.ACTION_SET_ALARM)
            put("status", "intent_sent")
            put("trigger_at", "2026-12-28T16:14:00Z")
            put("label", DEFAULT_ALARM_LABEL)
        }.toString()
        val formattedLegacyOutput = buildJsonObject {
            put("target", SYSTEM_CLOCK)
            put("intent_action", AlarmClock.ACTION_SET_ALARM)
            put("status", "intent_sent")
            put("kind", "alarm")
            put("label", "早起")
            put("repeat", "none")
            put("trigger_at", "2026-12-28T16:14:00Z")
            put("formatted_time", "2026-12-29 00:14:00 +08:00")
        }.toString()
        val messages = listOf(
            UIMessage.user("设闹钟"),
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Notice("notice", "mid-turn notice"))),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Tool(
                        toolCallId = "legacy-partial",
                        toolName = ALARM_TOOL_NAME,
                        input = """{"action":"set","after_minutes":5}""",
                        output = listOf(UIMessagePart.Text(partialLegacyOutput)),
                    ),
                    UIMessagePart.Tool(
                        toolCallId = "legacy-formatted",
                        toolName = ALARM_TOOL_NAME,
                        input = """{"action":"set","after_minutes":5,"label":"早起"}""",
                        output = listOf(UIMessagePart.Text(formattedLegacyOutput)),
                    ),
                ),
            ),
        )
        val restored = SentSystemAlarms().apply { restoreFromTurnMessages(messages) }
        val sent = mutableListOf<SystemClockIntent>()
        val now = Clock.fixed(Instant.parse("2026-12-28T16:13:01Z"), clock.zone)
        val tool = buildAlarmTool(ContextWrapper(null), conversation, now) { sent.add(it) }
            .withSentSystemAlarms(restored)

        for (call in messages.last().getTools()) {
            val args = Json.parseToJsonElement(call.input).jsonObject
            val output = call.output.single() as UIMessagePart.Text
            assertNull(SystemAlarmReceipt.capture(args, Json.parseToJsonElement(output.text).jsonObject))
            assertFalse("deduplicated" in tool.runSet(call.input))
        }
        assertEquals(listOf(DEFAULT_ALARM_LABEL, "早起"), sent.map { it.label })
    }

    @Test
    fun `different labels at one real minute retain all dispatches including default label in any order`() = runTest {
        val a = """{"action":"set","hour":7,"label":"A"}""" to "A"
        val b = """{"action":"set","hour":7,"label":"B"}""" to "B"
        val unnamed = """{"action":"set","hour":7}""" to DEFAULT_ALARM_LABEL
        for (order in listOf(listOf(a, b, unnamed), listOf(unnamed, a, b))) {
            val sent = mutableListOf<SystemClockIntent>()
            val tool = buildAlarmTool(ContextWrapper(null), conversation, clock) { sent.add(it) }
            for ((spec, expectedLabel) in order) {
                val result = tool.runSet(spec)
                assertFalse("deduplicated" in result)
                assertEquals(expectedLabel, result.text("label"))
            }
            assertEquals(order.map { it.second }, sent.map { it.label })
            for ((spec, expectedLabel) in order) {
                val retry = tool.runSet(spec)
                assertEquals(JsonPrimitive(true), retry["deduplicated"])
                assertEquals(expectedLabel, retry.text("label"))
            }
            assertEquals(3, sent.size)
        }
    }

    @Test
    fun `adjacent explicit minutes and different repeat schedules stay distinct`() = runTest {
        val tool = buildAlarmTool(ContextWrapper(null), conversation, clock) { launches.add(it) }
        val first = tool.runSet("""{"action":"set","hour":7,"minute":0}""")
        tool.runSet("""{"action":"set","hour":7,"minute":1}""")
        assertEquals(listOf(0, 1), launches.map { it.numbers[AlarmClock.EXTRA_MINUTES] })
        assertEquals(JsonPrimitive(false), first["rounded_up_to_whole_minute"])
        assertEquals("2026-12-29T07:00:00", first.text("exact_target_local"))
        assertTrue(first.text("note").contains("07:00"))
        tool.runSet("""{"action":"set","hour":7,"minute":0,"repeat":"daily"}""")
        assertEquals(listOf(false, false, true), launches.map { it.daily })
    }

    @Test
    fun `only successful dispatches in this tool instance suppress retries`() = runTest {
        val spec = """{"action":"set","hour":7}"""
        fun newTool() = buildAlarmTool(ContextWrapper(null), conversation, clock) {
            launches.add(it)
            launches.size > 1
        }
        val tool = newTool()
        assertEquals("NO_CLOCK_APP", tool.runSet(spec).text("error"))
        assertEquals("intent_sent", tool.runSet(spec).text("status"))
        assertEquals(JsonPrimitive(true), tool.runSet(spec)["deduplicated"])
        assertEquals(2, launches.size)
        assertEquals("intent_sent", newTool().runSet(spec).text("status"))
        assertEquals(3, launches.size)
    }

    @Test
    fun `reused alarm samples the current zone once per set`() = runTest {
        var current = clock
        var samples = 0
        val tool = buildAlarmTool(
            ContextWrapper(null), conversation,
            clockProvider = { samples++; current },
            launcher = { launches.add(it) },
        )
        val pastDaily = Instant.parse("2026-12-27T23:03:00Z").toEpochMilli()
        assertEquals(0, samples)
        suspend fun runSet(spec: String): JsonObject {
            val before = samples
            val result = tool.runSet(spec)
            assertEquals(before + 1, samples)
            return result
        }
        suspend fun checkZone(
            nextHourTrigger: String,
            nextHourFormatted: String,
            localTrigger: String,
            localFormatted: String,
            dailyEpochFormatted: String,
            dailyEpochHour: Int,
        ) {
            for (spec in listOf(
                """{"action":"set","hour":0,"minute":30}""",
                """{"action":"set","hour":0,"minute":30,"repeat":"daily"}""",
            )) {
                val result = runSet(spec)
                assertEquals(spec, nextHourTrigger, result.text("trigger_at"))
                assertEquals(spec, nextHourFormatted, result.text("formatted_time"))
            }
            assertTrue(launches.last().daily)
            val local = runSet("""{"action":"set","local_datetime":"2026-12-29T07:03"}""")
            assertEquals(localTrigger, local.text("trigger_at"))
            assertEquals(localFormatted, local.text("formatted_time"))
            val dailyEpoch = runSet(
                """{"action":"set","target":"system_clock","kind":"alarm","trigger_at":$pastDaily,"repeat":"daily"}""",
            )
            assertEquals("2026-12-28T23:03:00Z", dailyEpoch.text("trigger_at"))
            assertEquals(dailyEpochFormatted, dailyEpoch.text("formatted_time"))
            assertEquals(dailyEpochHour, launches.last().numbers[AlarmClock.EXTRA_HOUR])
            assertTrue(launches.last().daily)
        }
        checkZone(
            nextHourTrigger = "2026-12-28T16:30:00Z",
            nextHourFormatted = "2026-12-29 00:30:00 +08:00",
            localTrigger = "2026-12-28T23:03:00Z",
            localFormatted = "2026-12-29 07:03:00 +08:00",
            dailyEpochFormatted = "2026-12-29 07:03:00 +08:00",
            dailyEpochHour = 7,
        )
        current = current.withZone(ZoneId.of("Asia/Tokyo"))
        checkZone(
            nextHourTrigger = "2026-12-29T15:30:00Z",
            nextHourFormatted = "2026-12-30 00:30:00 +09:00",
            localTrigger = "2026-12-28T22:03:00Z",
            localFormatted = "2026-12-29 07:03:00 +09:00",
            dailyEpochFormatted = "2026-12-29 08:03:00 +09:00",
            dailyEpochHour = 8,
        )
        assertEquals(8, launches.size)

        val fixedTool = buildAlarmTool(ContextWrapper(null), conversation, clock) { launches.add(it) }
        val savedZone = java.util.TimeZone.getDefault()
        try {
            val targetLocal = Instant.now().atZone(ZoneId.of("Asia/Tokyo"))
                .plusHours(3).withSecond(0).withNano(0).toLocalDateTime()
            val defaultSpec = """{"action":"set","local_datetime":"$targetLocal"}"""
            val defaultTool = buildAlarmTool(ContextWrapper(null), conversation) { launches.add(it) }

            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Shanghai"))
            val shanghai = Json.parseToJsonElement(
                (defaultTool.execute(Json.parseToJsonElement(defaultSpec)).single() as UIMessagePart.Text).text,
            ).jsonObject
            val expectedShanghai = targetLocal.atZone(ZoneId.of("Asia/Shanghai")).toInstant()
            assertEquals(expectedShanghai.toString(), shanghai.text("trigger_at"))
            assertTrue(shanghai.text("formatted_time").endsWith(" +08:00"))

            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Tokyo"))
            val tokyo = Json.parseToJsonElement(
                (defaultTool.execute(Json.parseToJsonElement(defaultSpec)).single() as UIMessagePart.Text).text,
            ).jsonObject
            assertEquals(expectedShanghai.minusSeconds(3600).toString(), tokyo.text("trigger_at"))
            assertTrue(tokyo.text("formatted_time").endsWith(" +09:00"))

            val fixed = Json.parseToJsonElement(
                (fixedTool.execute(Json.parseToJsonElement("""{"action":"set","local_datetime":"2026-12-29T07:03"}""")).single() as UIMessagePart.Text).text,
            ).jsonObject
            assertEquals("2026-12-28T23:03:00Z", fixed.text("trigger_at"))
        } finally {
            java.util.TimeZone.setDefault(savedZone)
        }
    }

    @Test
    fun `daily alarm already passed today rolls to tomorrow across spring DST`() {
        val ny = Clock.fixed(Instant.parse("2027-03-13T14:00:00Z"), ZoneId.of("America/New_York"))
        val dailyHour = schedule("""{"action":"set","hour":8,"minute":0,"repeat":"daily"}""", ny)
        assertEquals("2027-03-14T12:00:00Z", dailyHour.text("trigger_at"))
        assertEquals("2027-03-14 08:00:00 -04:00", dailyHour.text("formatted_time"))
        assertTrue(launches.single().daily)
        val past = Instant.parse("2027-03-13T13:00:12.345Z").toEpochMilli()
        val dailyEpoch = schedule("""{"trigger_at":$past,"repeat":"daily"}""", ny)
        assertEquals("2027-03-14T12:00:12.345Z", dailyEpoch.text("trigger_at"))
        assertEquals("2027-03-14 08:00:12 -04:00", dailyEpoch.text("formatted_time"))
        assertEquals("daily", scheduled.single().repeat)
    }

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
            """{"action":"set","target":"system_clock","trigger_at":${clock.millis() + 300000}}""",
            """{"target":"system_clock","after_minutes":5}""",
            """{"delay_seconds":300,"label":"闹钟"}""",
            """{"action":"set","delay_seconds":300}""",
            """{"after_minutes":5}""",
            """{"local_datetime":"2026-12-29T00:03:30"}""",
            """{"hour":0,"minute":4}""",
        )) {
            val result = schedule(input)
            assertEquals(AlarmClock.ACTION_SET_ALARM, launches.last().action)
            assertTrue(launches.last().skipUi)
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
    fun `epoch alarms without a system target preserve the exact time and ring in app`() {
        val epoch = Instant.parse("2027-01-01T08:30:12.345Z").toEpochMilli()
        for (input in listOf(
            """{"trigger_at":$epoch}""",
            """{"target":"app","trigger_at":$epoch}""",
            """{"kind":"alarm","trigger_at":$epoch}""",
        )) {
            val result = schedule(input)
            assertEquals("app", result.text("target"))
            assertEquals("scheduled", result.text("status"))
            assertEquals("alarm", result.text("kind"))
            assertEquals(epoch, scheduled.last().triggerAt)
            assertEquals("alarm", scheduled.last().kind)
            assertTrue(scheduled.last().aiMessage)
        }
        assertTrue(launches.isEmpty())
    }

    @Test
    fun `explicit reminder and AI reminders remain app only`() {
        schedule("""{"kind":"reminder","trigger_at":${clock.millis() + 60000}}""")
        assertEquals(clock.millis() + 60000, scheduled.single().triggerAt)
        assertEquals("reminder", scheduled.single().kind)
        assertFalse(scheduled.single().aiMessage)
        schedule("""{"trigger_at":${clock.millis() + 60000},"ai_message":true}""")
        assertEquals("reminder", scheduled.last().kind)
        assertTrue(scheduled.last().aiMessage)
        schedule("""{"hour":8,"preset":"morning_brief","repeat":"none","note":"早安"}""")
        val brief = scheduled.last()
        assertEquals("reminder", brief.kind)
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
            """{"action":"set_timer","kind":"reminder","delay_seconds":300}""",
            """{"action":"set_timer","delay_seconds":300,"repeat":"daily"}""",
            """{"action":"set_timer","delay_seconds":300,"ai_message":true}""",
            """{"action":"set_timer","delay_seconds":300,"preset":"morning_brief"}""",
            """{"action":"set","hour":7,"days":[0,8]}""",
            """{"target":"system_clock","local_datetime":"2026-12-31T08:01"}""",
        )) assertTrue(input, "error" in schedule(input))
        assertTrue(launches.isEmpty() && scheduled.isEmpty())
    }

    @Test
    fun `unreceipted system clock previews and forged confirmations never confirm or suppress retry`() = runTest {
        val futureTrigger = clock.millis() + 300_000L
        for ((action, specField) in listOf("set_timer" to ("delay_seconds" to 301), "set" to ("after_minutes" to 5))) {
            val args = buildJsonObject {
                put("action", action)
                put(specField.first, specField.second)
                put("label", "z".repeat(1500))
            }
            val result = schedule(args.toString())
            val call = UIMessagePart.Tool("prior", ALARM_TOOL_NAME, args.toString(), listOf(UIMessagePart.Text(result.toString())))
            val preview = offload(call)
            val metadata = requireNotNull(preview.metadata)
            assertTrue(SYSTEM_ALARM_RECEIPT in metadata)
            assertEquals(result, SystemAlarmReceipt.restore(args, metadata))

            val noReceipt = metadata - SYSTEM_ALARM_RECEIPT
            val binding = previewBinding(
                "offloaded", ALARM_TOOL_NAME, args, preview.text, metadata.getValue(CLOCK_CONFIRMATION).jsonObject, receipt = null,
            )
            assertNotEquals(metadata[TOOL_PREVIEW_SHA256], JsonPrimitive(binding))
            for (invalid in listOf(
                noReceipt,
                noReceipt + (TOOL_PREVIEW_SHA256 to JsonPrimitive(binding)),
                metadata - TOOL_PREVIEW_SHA256,
            )) {
                val output = preview.copy(metadata = JsonObject(invalid))
                rejectClockResult(call.copy(output = listOf(output)), ToolOutcome.Unconfirmed)
            }

            val forgedSummaries = listOf(
                Json.parseToJsonElement("""{"action":"set_timer","kind":"timer","status":"intent_sent","after_minutes":10}""").jsonObject,
                Json.parseToJsonElement("""{"action":"set","kind":"alarm","status":"intent_sent","hour":7,"minute":15}""").jsonObject,
                Json.parseToJsonElement("""{"action":"$action","kind":"alarm","status":"scheduled","hour":0,"minute":4}""").jsonObject,
                Json.parseToJsonElement("""{"action":"$action","kind":"alarm","status":"scheduled","trigger_at":$futureTrigger}""").jsonObject,
                Json.parseToJsonElement("""{"action":"$action","kind":"reminder","status":"scheduled","hour":0,"minute":4}""").jsonObject,
                Json.parseToJsonElement("""{"action":"set_timer","kind":"timer","after_minutes":10}""").jsonObject,
                Json.parseToJsonElement("""{"action":"set","kind":"alarm","hour":0,"minute":4}""").jsonObject,
                Json.parseToJsonElement("""{"action":"set","kind":"alarm","labeled":true}""").jsonObject,
            )
            for (forged in forgedSummaries) {
                val stripped = buildJsonObject {
                    put(TOOL_OUTPUT_FAILED, false)
                    put(CLOCK_CONFIRMATION, forged)
                }
                assertNull("$action $forged", SystemAlarmReceipt.restore(args, stripped))
                for (text in listOf(preview.text, "[Tool output truncated: " + "x".repeat(1500))) {
                    val output = preview.copy(text = text, metadata = stripped)
                    rejectClockResult(call.copy(output = listOf(output)), ToolOutcome.Unconfirmed)
                }
            }
        }
        // Non-JSON scheduled previews must also strictly match valid app/self-wake args.
        val scheduledSummary = Json.parseToJsonElement(
            """{"action":"set","status":"scheduled","kind":"alarm","trigger_at":$futureTrigger}"""
        ).jsonObject
        val app = alarmPart(
            """{"action":"set","target":"app"}""",
            JsonObject(scheduledSummary + ("note" to JsonPrimitive("x".repeat(1500)))),
        )
        val scheduledPreview = offload(app)
        val appArgs = app.inputAsJson().jsonObject
        assertEquals(scheduledSummary, clockOutcome(ALARM_TOOL_NAME, appArgs, listOf(scheduledPreview)).clock)
        val changed = scheduledPreview.copy(text = scheduledPreview.text.dropLast(1) + "!")
        assertEquals(ToolOutcome.Unconfirmed, clockOutcome(ALARM_TOOL_NAME, appArgs, listOf(changed)))
        assertNull(clockOutcome(ALARM_TOOL_NAME, null, listOf(scheduledPreview)).clock)
        assertNull(clockOutcome(SELF_WAKE_TOOL_NAME, null, listOf(scheduledPreview)).clock)
        for (badAppArgs in listOf(
            """{"action":"set","target":"other"}""",
            """{"action":"set","kind":"reminder"}""",
            """{"action":"set","preset":"morning_brief"}""",
        )) {
            val parsed = Json.parseToJsonElement(badAppArgs).jsonObject
            assertNull(badAppArgs, clockOutcome(ALARM_TOOL_NAME, parsed, listOf(scheduledPreview)).clock)
        }
    }

    @Test
    fun `raw system alarm results reject missing clock fields and contradictory action or target`() = runTest {
        val futureTrigger = clock.millis() + 300_000L
        val shortArgs = Json.parseToJsonElement("""{"action":"set","kind":"alarm","target":"system_clock","hour":7,"minute":15}""").jsonObject
        val longArgs = JsonObject(shortArgs + ("label" to JsonPrimitive("a".repeat(1500))))
        val reproPayloads = listOf(
            """{"kind":"alarm","status":"intent_sent","target":"system_clock","trigger_at":0}""",
            """{"action":"cancel","status":"intent_sent","target":"app","kind":"alarm","hour":7,"minute":15}""",
            """{"status":"intent_sent","target":"app","kind":"alarm","hour":7,"minute":15}""",
            """{"action":"cancel","status":"intent_sent","target":"system_clock","kind":"alarm","hour":7,"minute":15}""",
            """{"status":"intent_sent","delivery":"app","kind":"alarm","hour":7,"minute":15}""",
            """{"status":"intent_sent","intent_action":"${AlarmClock.ACTION_SET_TIMER}","kind":"alarm","hour":7,"minute":15}""",
            """{"status":"intent_sent","target":"system_clock","kind":"alarm","trigger_at":$futureTrigger}""",
            """{"status":"intent_sent","target":"system_clock","kind":"alarm","hour":7,"trigger_at":$futureTrigger}""",
            """{"action":1,"status":"intent_sent","target":"system_clock","kind":"alarm","hour":7,"minute":15}""",
            """{"status":"intent_sent","target":true,"kind":"alarm","hour":7,"minute":15}""",
        )
        for (args in listOf(shortArgs, longArgs)) {
            for (rawText in reproPayloads) {
                val baseJson = Json.parseToJsonElement(rawText).jsonObject
                val paddedJson = JsonObject(baseJson + ("note" to JsonPrimitive("n".repeat(1500))))
                for (candidate in listOf(baseJson, paddedJson)) {
                    val case = "${args.keys} -> $rawText (len=${candidate.toString().length})"
                    val call = UIMessagePart.Tool("prior", ALARM_TOOL_NAME, args.toString(), listOf(UIMessagePart.Text(candidate.toString())))
                    assertNull(case, clockConfirmation(ALARM_TOOL_NAME, args, candidate))
                    assertNull(case, clockOutcome(ALARM_TOOL_NAME, args, call.output).clock)
                    assertNull(case, SystemAlarmReceipt.capture(args, candidate))
                    assertNotEquals(case, OrbReplyDigest.Kind.DONE, orbDigest(call)?.kind)
                    val compact = ContextOffloadPolicy.apply(history(call))[1].getTools().single().output.single() as UIMessagePart.Text
                    val compactMeta = compact.metadata.orEmpty()
                    assertFalse(case, CLOCK_CONFIRMATION in compactMeta)
                    assertFalse(case, SYSTEM_ALARM_RECEIPT in compactMeta)
                    val sent = assertDispatch(case, call, args)
                    assertEquals(case, AlarmClock.ACTION_SET_ALARM, sent.action)
                    assertEquals(case, 7, sent.numbers[AlarmClock.EXTRA_HOUR])
                    assertEquals(case, 15, sent.numbers[AlarmClock.EXTRA_MINUTES])
                }
            }
        }
        // Contradictory returned action/target across management actions must also fail closed.
        for ((argsText, resultText) in listOf(
            """{"action":"list","target":"system_clock"}""" to """{"entries":[]}""",
            """{"action":"list"}""" to """{"entries":[],"target":"system_clock"}""",
            """{"action":"list"}""" to """{"action":"cancel","entries":[]}""",
            """{"action":"cancel","id":1,"target":"system_clock"}""" to """{"cancelled":1}""",
            """{"action":"cancel","id":1}""" to """{"cancelled":1,"target":"system_clock"}""",
            """{"action":"open_system_alarms"}""" to """{"status":"intent_sent","target":"app"}""",
            """{"action":"open_system_alarms"}""" to """{"action":"list","status":"intent_sent"}""",
        )) {
            val mArgs = Json.parseToJsonElement(argsText).jsonObject
            val mRes = Json.parseToJsonElement(resultText).jsonObject
            assertNull("$argsText -> $resultText", clockConfirmation(ALARM_TOOL_NAME, mArgs, mRes))
            assertNull("$argsText -> $resultText", clockOutcome(ALARM_TOOL_NAME, mArgs, listOf(UIMessagePart.Text(resultText))).clock)
        }
    }
}
