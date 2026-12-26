package me.rerere.asr.providers

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import me.rerere.asr.ASRProviderSetting
import me.rerere.asr.ASRProviderSetting.SenseVoice
import me.rerere.asr.ASRStatus
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class SenseVoiceASRControllerTest {
    @get:Rule val temp = TemporaryFolder()
    private val file = ModelFile("model", 3, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")

    @Test fun defaultsAndRoundTrip() {
        val value = Json.decodeFromString<ASRProviderSetting>("""{"type":"sense_voice"}""") as SenseVoice
        assertNotEquals(SenseVoice().id, value.id)
        assertEquals("SenseVoice (本地离线)", value.name)
        assertEquals("auto", value.language)
        assertEquals("auto", value.downloadSource)
        assertTrue(value.useItn)
        assertEquals(1200, value.silenceDurationMs)
        assertEquals(0.45f, value.vadThreshold)
        assertEquals(2, value.numThreads)
        assertTrue(value.supportsServerVadVoiceMode)
        assertTrue(SenseVoice::class in ASRProviderSetting.Types)
        val changed = value.copy(language = "yue", useItn = false, silenceDurationMs = 400,
            vadThreshold = 0.15f, numThreads = 4, downloadSource = "github")
        val json = Json.encodeToString<ASRProviderSetting>(changed)
        assertEquals(changed, Json.decodeFromString<ASRProviderSetting>(json))
        assertEquals(changed.copy(name = "test"), changed.copyProvider(name = "test"))
    }

    @Test fun missingAndSameSizeCorruptionNeverPublished() {
        val dir = temp.newFolder()
        val part = dir.resolve("model.part")
        assertFalse(SenseVoiceModelManager.installed(dir))
        assertFalse(file.matches(part))
        part.writeText("bad")
        assertThrows(IOException::class.java) { file.publish(dir) }
        assertFalse(dir.resolve("model").exists())
        assertFalse(part.exists())
        part.writeText("abc")
        file.publish(dir)
        assertTrue(file.matches(dir.resolve("model")))
        assertFalse(part.exists())
        part.writeText("ab")
        removeSenseFiles(dir)
        assertFalse(dir.exists())
    }

    private fun client(code: Int, body: String, range: String? = null) = OkHttpClient.Builder().addInterceptor {
        val request = it.request()
        assertEquals("bytes=1-", request.header("Range"))
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("test")
            .apply { range?.let { header("Content-Range", it) } }.body(body.toResponseBody()).build()
    }.build()

    @Test fun validRangeAppendsVerifiedSuffix() {
        val dir = temp.newFolder()
        dir.resolve("model.part").writeText("a")
        val progress = mutableListOf<Long>()
        SenseVoiceDownload(dir, client(206, "bc", "bytes 1-2/3")) {
            assertFalse(dir.resolve("model").exists())
            progress.add(it.downloadedBytes)
        }.fetch(file, "https://example.org/model", 0, 3)
        assertEquals(listOf(1L, 3L), progress)
        assertTrue(file.matches(dir.resolve("model")))
    }

    @Test fun ignoredRangeReplacesPartial() {
        val dir = temp.newFolder()
        dir.resolve("model.part").writeText("z")
        SenseVoiceDownload(dir, client(200, "abc")) {}.fetch(file, "https://example.org/model", 0, 3)
        assertEquals("abc", dir.resolve("model").readText())
    }

    @Test fun incorrectRangeKeepsResumePointAndCancelDoesNotPublish() {
        val dir = temp.newFolder()
        dir.resolve("model.part").writeText("a")
        val task = SenseVoiceDownload(dir, client(206, "c", "bytes 2-2/3")) {}
        assertThrows(IOException::class.java) { task.fetch(file, "https://example.org/model", 0, 3) }
        task.cancel()
        assertThrows(CancellationException::class.java) { task.fetch(file, "https://example.org/model", 0, 3) }
        assertEquals("a", dir.resolve("model.part").readText())
        assertFalse(dir.resolve("model").exists())
    }

    @Test fun stripsTagsAndRespectsWordBoundaries() {
        assertEquals("你好", cleanSenseText("<|zh|><|NEUTRAL|><|Speech|><|withitn|> 你好 "))
        assertEquals("", cleanSenseText("<|Noise|>"))
        assertEquals("你好世界", joinSenseText("你好", "世界"))
        assertEquals("今日は", joinSenseText("今日", "は"))
        assertEquals("hello world", joinSenseText("hello", "world"))
        assertEquals("Hello. Again", joinSenseText("Hello.", "Again"))
        assertEquals("AI助手", joinSenseText("AI", "助手"))
    }

    @Test fun missingModelFailsBeforeRecordingWithoutCreatingFiles() = runTest {
        val dir = temp.newFolder().resolve("missing")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = SenseVoiceASRController(true,
            lease = { SenseVoiceModelManager.withEngine(dir, SenseVoice(), block = it) },
            capture = { _, _ -> throw AssertionError("microphone opened") }, main = dispatcher, worker = dispatcher)
        controller.start { throw AssertionError("unexpected transcript") }
        runCurrent()
        assertEquals(ASRStatus.Error, controller.state.value.status)
        assertEquals(MISSING_MODEL, controller.state.value.errorMessage)
        assertFalse(dir.exists())
        controller.dispose()
    }

    // Simulated Silero boundary: positive PCM = speech, zero = silence, endpoint after
    // three quiet frames. The controller, amplitude, queue and coroutine jobs are real.
    private class Engine : SenseEngine {
        private var active = false
        private var quiet = 0
        private var ready = false
        val answers = ArrayDeque(listOf("<|en|>hello", "world"))
        var previews = 0
        override fun accept(samples: FloatArray) {
            assertEquals(512, samples.size)
            if (samples.first() > 0f) {
                assertEquals(0.5f, samples.first())
                active = true
                quiet = 0
            } else if (active && ++quiet == 3) flush()
        }
        override fun speaking() = active
        override fun flush() {
            ready = active
            active = false
        }
        override fun nextSegment() = if (ready) floatArrayOf(1f).also { ready = false } else null
        override fun decode(samples: FloatArray): String {
            if (samples.size == 1) return answers.removeFirst()
            previews++
            return "<|en|>live"
        }
    }

    private class Fixture(val scope: TestScope, singleTurn: Boolean) {
        val engine = Engine()
        private val dispatcher = StandardTestDispatcher(scope.testScheduler)
        private val pending = Channel<ByteArray>(Channel.UNLIMITED)
        val updates = mutableListOf<String>()
        var released = false
        val controller = SenseVoiceASRController(singleTurn, lease = { it(engine) }, capture = { stopping, emit ->
            try {
                while (!stopping()) {
                    val frame = pending.tryReceive().getOrNull()
                    if (frame == null) delay(1) else emit(frame)
                }
            } finally {
                released = true
            }
        }, main = dispatcher, worker = dispatcher)
        val state get() = controller.state.value
        init {
            controller.start { updates.add(it) }
            assertEquals(ASRStatus.Connecting, state.status)
        }
        fun frames(speech: Boolean, count: Int) {
            repeat(count) { pending.trySend(ByteArray(1024).apply { if (speech) this[1] = 64 }) }
            scope.advanceTimeBy(2)
            scope.runCurrent()
        }
    }

    // 录音循环靠虚拟时间推进，断言失败时也要停掉，否则 runTest 收尾会一直转
    private fun TestScope.recording(singleTurn: Boolean, block: (Fixture) -> Unit) {
        val f = Fixture(this, singleTurn)
        try {
            block(f)
        } finally {
            f.controller.dispose()
            runCurrent()
        }
    }

    @Test fun preSpeechSilenceThenPartialAndFinalBeforeSingleTurnIdle() = runTest {
        val f = Fixture(this, true)
        f.frames(false, 800)
        assertEquals(ASRStatus.Listening, f.state.status)
        assertNull(f.state.voiceTurn.itemId)
        assertTrue(f.updates.isEmpty())
        f.frames(true, 1)
        assertTrue(f.state.voiceTurn.itemId != null)
        assertTrue(f.state.amplitudes.last() in 0.01f..1f)
        f.frames(true, 12)
        assertEquals("live", f.state.transcript)
        f.frames(true, 16)
        assertEquals(2, f.engine.previews)
        f.frames(false, 2)
        assertEquals(ASRStatus.Listening, f.state.status)
        f.frames(false, 1)
        assertEquals("hello", f.updates.last())
        assertEquals("hello", f.state.voiceTurn.finalText)
        assertTrue(f.state.voiceTurn.isComplete)
        assertEquals(ASRStatus.Idle, f.state.status)
        assertTrue(f.released)
    }

    @Test fun blankEndpointDoesNotEndSingleTurn() = runTest {
        val f = Fixture(this, true)
        f.engine.answers.addFirst("<|Noise|>")
        f.frames(true, 11)
        f.frames(false, 3)
        assertEquals("", f.state.transcript)
        assertFalse(f.state.voiceTurn.isComplete)
        assertEquals(ASRStatus.Listening, f.state.status)
        f.frames(true, 1)
        f.controller.pauseCapture()
        advanceTimeBy(3)
        assertEquals(ASRStatus.Idle, f.state.status)
        assertEquals("hello", f.state.voiceTurn.finalText)
    }

    @Test fun noiseEndpointReleasesTheVoiceTurn() = runTest {
        for (singleTurn in listOf(true, false)) recording(singleTurn) { f ->
            f.engine.answers.addFirst("<|Noise|>")
            f.frames(true, 11)
            assertTrue(f.state.voiceTurn.itemId != null)
            f.frames(false, 3)
            assertEquals("", f.state.transcript)
            assertNull(f.state.voiceTurn.itemId)
            assertEquals(ASRStatus.Listening, f.state.status)
            f.frames(true, 12)
            f.frames(false, 3)
            assertEquals("hello", f.state.voiceTurn.finalText)
        }
    }

    @Test fun noiseLongerThanTheSegmentLimitReleasesTheVoiceTurnAfterThePause() = runTest {
        recording(singleTurn = true) { f ->
            f.engine.answers.addFirst("<|Noise|>")
            f.frames(true, 782)
            assertTrue(f.state.voiceTurn.itemId != null)
            f.frames(false, 37)
            assertTrue(f.state.voiceTurn.itemId != null)
            f.frames(false, 1)
            assertNull(f.state.voiceTurn.itemId)
            assertEquals(ASRStatus.Listening, f.state.status)
        }
    }

    @Test fun blankTailOfASplitSentenceKeepsWhatWasRecognized() = runTest {
        recording(singleTurn = true) { f ->
            f.engine.answers.clear()
            f.engine.answers.addAll(listOf("hello", "<|Noise|>"))
            f.frames(true, 782)
            assertEquals("hello", f.state.transcript)
            f.frames(true, 12)
            f.frames(false, 3)
            assertEquals("hello", f.state.voiceTurn.finalText)
            assertEquals(ASRStatus.Idle, f.state.status)
        }
    }

    @Test fun multiTurnAccumulatesAndFlushesOnStop() = runTest {
        val f = Fixture(this, false)
        f.frames(true, 12)
        f.frames(false, 3)
        assertEquals(ASRStatus.Listening, f.state.status)
        assertEquals("hello", f.state.transcript)
        f.frames(true, 13)
        assertEquals("hello live", f.state.transcript)
        f.controller.stop()
        assertEquals(ASRStatus.Stopping, f.state.status)
        advanceTimeBy(3)
        assertEquals("hello world", f.updates.last())
        assertEquals(ASRStatus.Idle, f.state.status)
        assertTrue(f.released)
    }

    @Test fun continuousSpeechLimitIsNotAnEndpoint() = runTest {
        val f = Fixture(this, true)
        f.frames(true, 782)
        assertEquals(ASRStatus.Listening, f.state.status)
        assertEquals("hello", f.state.transcript)
        assertFalse(f.state.voiceTurn.isComplete)
        f.frames(true, 12)
        f.frames(false, 3)
        assertEquals("hello world", f.state.voiceTurn.finalText)
        assertEquals(ASRStatus.Idle, f.state.status)
    }

    @Test fun silenceAfterLongChunkStillUsesConfiguredPause() = runTest {
        val f = Fixture(this, true)
        f.frames(true, 782)
        f.frames(false, 37)
        assertFalse(f.state.voiceTurn.isComplete)
        f.frames(false, 1)
        assertEquals("hello", f.state.voiceTurn.finalText)
        assertEquals(ASRStatus.Idle, f.state.status)
    }

    @Test fun disposeDoesNotFlushOrPublishLateResults() = runTest {
        val f = Fixture(this, false)
        f.frames(true, 1)
        f.controller.dispose()
        runCurrent()
        assertTrue(f.released)
        assertTrue(f.updates.isEmpty())
        assertFalse(f.state.isAvailable)
        assertEquals(ASRStatus.Idle, f.state.status)
    }
}
