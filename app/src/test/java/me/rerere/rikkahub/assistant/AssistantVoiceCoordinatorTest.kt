package me.rerere.rikkahub.assistant

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.ai.ui.UIMessagePart
import me.rerere.asr.ASRController
import me.rerere.asr.ASRState
import me.rerere.asr.ASRStatus
import me.rerere.asr.ASRVoiceTurn
import me.rerere.asr.calculateRmsAmplitude
import me.rerere.rikkahub.service.VoiceTurnHandle
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class AssistantVoiceCoordinatorTest {
    private class Recorder : ASRController {
        override val state = MutableStateFlow(ASRState())
        var disposed = false
        var paused = false
        var stops = 0
        override fun start(onTranscriptChange: (String) -> Unit) {
            state.value = ASRState(status = ASRStatus.Listening)
        }
        override fun stop() {
            stops++
            state.value = state.value.copy(status = ASRStatus.Stopping)
        }
        override fun pauseCapture() { paused = true }
        override fun dispose() { disposed = true }
        fun pcm(vararg bytes: Byte) {
            state.value = state.value.copy(amplitudes = listOf(calculateRmsAmplitude(bytes, bytes.size)))
        }
    }

    private class Rig(scope: CoroutineScope, realtime: Boolean = true, autoPlay: Boolean = false) {
        val recorder = Recorder()
        val sent = mutableListOf<List<UIMessagePart>>()
        val reply = CompletableDeferred<String?>()
        var permission = true
        var interrupted = false
        val spoken = mutableListOf<String>()
        var playbackStopped = false
        var payload: AssistantScreenPayload? = null
        var requested = 0
        val voice = AssistantVoiceCoordinator(
            scope = scope,
            hasPermission = { permission },
            createCapture = { AssistantCapture(recorder, realtime) },
            screenContextSupplier = { requested++; payload },
            send = {
                sent.add(it)
                VoiceTurnHandle(Uuid.random(), reply) { interrupted = true }
            },
            autoPlay = { autoPlay },
            speak = { spoken.add(it); try { awaitCancellation() } finally { playbackStopped = true } },
            noSpeechTimeoutMs = 1_000,
        )
    }

    @Test fun defaultKeyboardAndVoiceStaySilent() = runTest {
        for (typed in listOf(true, false)) {
            val r = Rig(backgroundScope)
            if (typed) r.voice.submitText("keyboard") else {
                r.voice.startListening()
                runCurrent()
                r.recorder.state.value = ASRState(voiceTurn = ASRVoiceTurn("a", true, "voice"))
            }
            r.reply.complete("answer")
            runCurrent()
            assertEquals(1, r.sent.size)
            assertTrue(r.spoken.isEmpty())
            assertEquals(AssistantVoicePhase.IDLE, r.voice.voicePhase.value)
        }
    }

    @Test fun keyboardAutoplayRequiresBothPreferenceAndSessionSpeaker() = runTest {
        val r = Rig(this, autoPlay = true)
        assertTrue(r.voice.ttsEnabled.value)
        r.reply.complete("read once")
        r.voice.submitText("first")
        runCurrent()
        assertEquals(listOf("read once"), r.spoken)
        r.voice.setTtsEnabled(false)
        runCurrent()
        r.voice.submitText("second")
        runCurrent()
        assertTrue(r.playbackStopped)
        assertEquals(2, r.sent.size)
        assertEquals(listOf("read once"), r.spoken)
    }

    @Test fun sessionOptInIsVoiceOnlyAndMutingStopsAndPreventsPlayback() = runTest {
        val r = Rig(this)
        assertFalse(r.voice.ttsEnabled.value)
        r.voice.setTtsEnabled(true)
        r.reply.complete("answer")
        r.voice.submitText("typed")
        runCurrent()
        assertTrue(r.spoken.isEmpty())
        for (i in 1..2) {
            r.voice.startListening()
            runCurrent()
            r.recorder.state.value = ASRState(voiceTurn = ASRVoiceTurn("a", true, "voice"))
            runCurrent()
            assertEquals(listOf("answer"), r.spoken)
            r.voice.setTtsEnabled(false)
            runCurrent()
            assertTrue(r.playbackStopped)
            assertEquals(AssistantVoicePhase.IDLE, r.voice.voicePhase.value)
        }
        assertEquals(3, r.sent.size)
    }

    @Test fun cancelledGenerationIsNotSpokenOrReportedAsSuccessfulText() = runTest {
        val r = Rig(this, autoPlay = true)
        r.voice.submitText("question")
        runCurrent()
        r.reply.cancel()
        runCurrent()
        assertEquals(AssistantVoicePhase.IDLE, r.voice.voicePhase.value)
        assertNull(r.voice.errorMessage.value)
        assertTrue(r.spoken.isEmpty())
    }

    @Test fun synchronousCancellationAndScopeTeardownTargetTheSubmittedTurn() = runTest {
        for (interrupt in listOf(true, false)) {
            val job = Job()
            val r = Rig(CoroutineScope(job + UnconfinedTestDispatcher(testScheduler)))
            r.voice.submitText("voice")
            assertEquals(1, r.sent.size)
            if (interrupt) r.voice.interruptResponse() else job.cancel()
            assertTrue(r.interrupted)
            job.cancel()
        }
    }

    @Test fun vadWaitsForFinalAndSendsImageExactlyOnce() = runTest {
        val r = Rig(this, autoPlay = true)
        val image = UIMessagePart.Image(url = "file:///screen.jpg")
        r.payload = AssistantScreenPayload(image)
        r.voice.startListening()
        assertEquals(AssistantVoicePhase.CONNECTING, r.voice.voicePhase.value)
        runCurrent()
        assertEquals(AssistantVoicePhase.LISTENING, r.voice.voicePhase.value)
        r.recorder.pcm(-1, 127, 0, -128)
        runCurrent()
        assertEquals(1f, r.voice.audioLevel.value, 0.001f)
        val state = r.recorder.state
        state.value = state.value.copy(transcript = "hel", voiceTurn = ASRVoiceTurn("a"))
        runCurrent()
        assertEquals("hel", r.voice.partialTranscript.value)
        advanceTimeBy(2_000)
        state.value = state.value.copy(voiceTurn = state.value.voiceTurn.stopped("a"))
        runCurrent()
        assertTrue(r.recorder.paused)
        assertEquals(AssistantVoicePhase.FINALIZING_ASR, r.voice.voicePhase.value)
        assertEquals(0, r.requested)
        state.value = state.value.copy(voiceTurn = state.value.voiceTurn.completed("a", " hello "))
        runCurrent()
        assertTrue(r.recorder.disposed)
        assertEquals("hello", r.voice.lastUserTranscript.value)
        assertEquals(listOf(image, UIMessagePart.Text("hello")), r.sent.single())
        assertEquals(AssistantVoicePhase.THINKING_STREAMING, r.voice.voicePhase.value)
        r.reply.complete("world")
        runCurrent()
        assertEquals(AssistantVoicePhase.SPEAKING_TTS, r.voice.voicePhase.value)
        r.voice.interruptResponse()
        runCurrent()
        assertTrue(r.playbackStopped)
        assertEquals(AssistantVoicePhase.IDLE, r.voice.voicePhase.value)
    }

    @Test fun idleTimeoutDisposesWithoutFlushOrSend() = runTest {
        for (realtime in listOf(true, false)) {
            val r = Rig(this, realtime)
            r.voice.startListening()
            runCurrent()
            r.recorder.pcm(0, 0)
            advanceTimeBy(1_001)
            assertTrue(r.recorder.disposed)
            assertEquals(0, r.recorder.stops)
            assertEquals(0, r.requested)
            assertTrue(r.sent.isEmpty())
            assertEquals(AssistantVoicePhase.IDLE, r.voice.voicePhase.value)
        }
    }

    @Test fun httpSilenceRestartsOnSpeechAndWaitsForFlush() = runTest {
        val r = Rig(this, realtime = false)
        r.voice.startListening()
        runCurrent()
        repeat(2) {
            r.recorder.pcm(0, 64)
            runCurrent()
            r.recorder.pcm(0, 0)
            advanceTimeBy(800)
            assertEquals(0, r.recorder.stops)
        }
        advanceTimeBy(101)
        assertEquals(1, r.recorder.stops)
        assertTrue(r.sent.isEmpty())
        r.recorder.state.value = ASRState(status = ASRStatus.Idle, transcript = "done")
        runCurrent()
        assertEquals(listOf(UIMessagePart.Text("done")), r.sent.single())
        r.voice.interruptResponse()
        runCurrent()
        assertTrue(r.interrupted)
    }

    @Test fun manualStopAndEmptyFinalNeverSendPartial() = runTest {
        val r = Rig(this, realtime = false)
        r.voice.startListening()
        runCurrent()
        r.voice.stopListeningAndSendNow()
        runCurrent()
        assertEquals(1, r.recorder.stops)
        r.recorder.state.value = ASRState(status = ASRStatus.Idle, transcript = "  ")
        runCurrent()
        assertTrue(r.sent.isEmpty())
        assertEquals(0, r.requested)
    }

    @Test fun permissionRetryCancelAndLateFinal() = runTest {
        val r = Rig(this)
        r.permission = false
        r.voice.startListening()
        runCurrent()
        assertEquals(AssistantVoicePhase.ERROR, r.voice.voicePhase.value)
        assertNotNull(r.voice.errorMessage.value)
        r.permission = true
        r.voice.retry()
        runCurrent()
        assertNull(r.voice.errorMessage.value)
        r.voice.cancelListening()
        r.recorder.state.value = ASRState(voiceTurn = ASRVoiceTurn("a", true, "late"))
        runCurrent()
        assertTrue(r.recorder.disposed)
        assertTrue(r.sent.isEmpty())
        assertEquals(0f, r.voice.audioLevel.value, 0f)
    }

    @Test fun typedTextReplacesRecordingAndUsesSameSupplier() = runTest {
        val r = Rig(this)
        r.payload = AssistantScreenPayload(UIMessagePart.Text("屏幕文字"))
        r.voice.startListening()
        runCurrent()
        r.voice.submitText(" 输入 ")
        r.reply.complete(null)
        runCurrent()
        assertTrue(r.recorder.disposed)
        assertEquals(listOf(UIMessagePart.Text("屏幕文字"), UIMessagePart.Text("输入")), r.sent.single())
        assertEquals(AssistantVoicePhase.IDLE, r.voice.voicePhase.value)
    }
}
