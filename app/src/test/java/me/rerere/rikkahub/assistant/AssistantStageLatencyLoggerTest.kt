package me.rerere.rikkahub.assistant

import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.TimedAssistantProvider
import me.rerere.rikkahub.service.VoiceTurnHandle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantStageLatencyLoggerTest {
    private var now = 100L
    private val lines = mutableListOf<String>()
    private val logger = AssistantStageLatencyLogger({ now }) { tag, line ->
        assertEquals("QwenAssistantPerf", tag)
        lines.add(line)
    }

    @Test
    fun completedSilentTurnAllowsFirstFrameButDoesNotWaitForAnInvisibleOrbForever() = runTest {
        val id = Uuid.random()
        val coordinator = AssistantVoiceCoordinator(
            scope = this, hasPermission = { false }, strings = { error("unexpected error") },
            createCapture = { error("typed turn") }, screenContextSupplier = { null },
            send = {
                requireNotNull(this).enqueued(id)
                VoiceTurnHandle(id, CompletableDeferred("done"))
            },
            latency = logger, noSpeechTimeoutMs = 1000,
        )
        coordinator.submitText("timer")
        yield()
        val turn = requireNotNull(logger.find(id))
        now += 16
        turn.bubbleVisible(OrbStage.TOOL_DONE)
        assertTrue(turn.snapshot().events.last().endsWith("confirm_visible_ms=16"))
        assertTrue(turn.snapshot().finished)
        coordinator.submitText("hidden")
        yield()
        val hidden = requireNotNull(logger.find(id))
        delay(1000)
        assertTrue(hidden.snapshot().finished)
        assertTrue(hidden.snapshot().events.last().endsWith("confirm_visible_ms=-1"))
    }

    @Test
    fun lateCallbacksCannotChangeTheArchivedSummary() {
        val turn = logger.start(voice = false)
        val round = turn.roundStart()
        turn.finish()
        val archived = turn.snapshot()
        turn.bubbleVisible(OrbStage.TOOL_DONE)
        turn.firstAudio()
        round.end()
        turn.finish()
        assertEquals(archived, turn.snapshot())
        assertEquals(archived.events, lines)
        assertTrue(lines.last().endsWith("confirm_visible_ms=-1"))
    }

    @Test
    fun nonStreamingResponseIsNotAFirstToken() = runBlocking {
        val delegate = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
            override suspend fun generateText(
                providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams,
            ): TextGenerationResult {
                now += 30
                return TextGenerationResult("id", "test", UIMessage.assistant("complete"), "stop")
            }
            override suspend fun streamText(
                providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams,
            ) = error("not streaming")
        }
        val timed = TimedAssistantProvider(delegate, logger.start(voice = false))
        timed.generateText(ProviderSetting.OpenAI(), listOf(UIMessage.user("hi")), TextGenerationParams(Model(modelId = "test")))
        assertTrue(lines.last().endsWith("llm_round_end round=1 duration_ms=30"))
        assertFalse(lines.any { "llm_ttft" in it })
    }

    @Test
    fun largeJsonUsesTopLevelFailureFieldsNotSubstringMatches() = runBlocking {
        val turn = logger.start(voice = false)
        val long = "x".repeat(9000)
        for ((json, ok) in listOf(
            """{"label":"$long","ok":false}""" to false,
            """{"label":"$long","info":{"error":"detail"},"ok":true}""" to true,
        )) {
            turn.instrument(Tool("search_web", "") { listOf(UIMessagePart.Text(json)) }).execute(JsonPrimitive(1))
            assertTrue(lines.last().endsWith("ok=$ok"))
        }
    }

    @Test
    fun measuresActualStagesOnceAndRejectsSensitiveNamesAndPayloads() = runBlocking {
        val secret = "SECRET_USER_SPEECH"
        val id = Uuid.random()
        val turn = logger.start(voice = true)
        now += 7
        turn.enqueued(id)
        assertSame(turn, logger.find(id))
        val round = turn.roundStart()
        now += 12
        round.firstToken()
        round.firstToken()
        now += 8
        round.end()
        val tool = Tool("alarm_reminder", secret) {
            now += 4
            listOf(UIMessagePart.Text("{\"label\":\"$secret\"}"))
        }
        turn.bubbleVisible(OrbStage.TOOL_RUNNING)
        turn.instrument(tool).execute(buildJsonObject {
            put("target", "app")
            put("label", secret)
        })
        turn.bubbleVisible(OrbStage.TOOL_DONE)
        turn.bubbleVisible(OrbStage.TOOL_DONE)
        val second = turn.roundStart()
        now += 5
        second.end()
        turn.instrument(Tool(secret, secret) {
            listOf(UIMessagePart.Text("{\"error\":\"$secret\"}"))
        }).execute(JsonPrimitive(secret))
        turn.bubbleVisible(OrbStage.FINAL_REPLY)
        turn.firstAudio()
        turn.firstAudio()
        turn.finish()
        turn.finish()
        val snapshot = logger.snapshots().single()
        assertTrue(snapshot.finished)
        assertEquals(lines, snapshot.events)
        assertTrue(lines.all { "turnTraceId=${snapshot.turnTraceId}" in it && '\n' !in it })
        assertFalse(lines.any { secret in it || id.toString() in it })
        fun once(match: String) = assertEquals(match, 1, lines.count { match in it })
        once("asr_done")
        once("turn_enqueued duration_ms=7")
        once("llm_ttft")
        once("llm_ttft round=1 ttft_ms=12")
        once("llm_round_end round=1 duration_ms=20")
        once("tool_start round=1 tool=alarm_reminder")
        once("tool_end round=1 tool=alarm_reminder duration_ms=4 ok=true")
        once("tool_end round=2 tool=other duration_ms=0 ok=false")
        once("orb_bubble_visible stage=tool_done elapsed_from_enqueue_ms=24")
        once("tts_first_audio elapsed_from_enqueue_ms=29")
        once("turn_summary rounds=2 tools=[alarm_reminder,other] total_ms=36 confirm_visible_ms=24")
    }

    @Test
    fun ringContainsOnlyLatestTwentyIncludingInFlight() {
        val ids = List(22) { Uuid.random() }
        ids.forEachIndexed { i, id ->
            val turn = logger.start(voice = false)
            turn.enqueued(id)
            if (i < 21) turn.finish()
        }
        val snapshots = logger.snapshots()
        assertEquals(20, snapshots.size)
        assertEquals(20, snapshots.map { it.turnTraceId }.distinct().size)
        assertNull(logger.find(ids[1]))
        assertFalse(snapshots.last().finished)
        assertTrue(snapshots.first().finished)
        assertFalse(lines.any { "asr_done" in it })
    }

    @Test
    fun thrownToolFailureIsNotSwallowedOrLogged() = runBlocking {
        val turn = logger.start(voice = false)
        turn.enqueued(Uuid.random())
        turn.roundStart().end()
        val error = IllegalStateException("/private/token")
        val tool = turn.instrument(Tool("search_web", "") { throw error })
        assertSame(error, runCatching { tool.execute(JsonPrimitive("key")) }.exceptionOrNull())
        assertTrue(lines.last().contains("ok=false"))
        assertFalse(lines.any { "/private" in it })
    }
}
