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
import me.rerere.rikkahub.ui.floating.FloatingDictationHost
import me.rerere.rikkahub.ui.floating.FloatingVoiceInput
import me.rerere.asr.ASRController
import me.rerere.asr.ASRState
import me.rerere.asr.ASRStatus
import me.rerere.asr.ASRVoiceTurn
import me.rerere.asr.calculateRmsAmplitude
import me.rerere.rikkahub.R
import me.rerere.rikkahub.overlayTestStrings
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

    private class Rig(
        scope: CoroutineScope,
        realtime: Boolean = true,
        autoPlay: Boolean = false,
        strings: (Int) -> String = { "resource:$it" },
    ) {
        val diagnostics = mutableListOf<String>()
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
            strings = strings,
            logAsrFailure = { diagnostics.add(it) },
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

    private fun CoroutineScope.wake(
        initial: () -> Boolean = { false },
        load: (suspend () -> Boolean?)? = null,
        save: (Boolean) -> Unit = {},
    ) = AssistantVoiceCoordinator(
        scope = this,
        hasPermission = { true },
        strings = { "resource:$it" },
        createCapture = { error("Unexpected recording") },
        screenContextSupplier = { null },
        send = { null },
        noSpeechTimeoutMs = 1_000,
        initialTtsEnabled = initial,
        loadInitialTtsEnabled = load,
        onTtsEnabledChanged = save,
    )

    @Test fun voiceReplyChoiceSurvivesNewWakesInBothDirections() = runTest {
        val changes = mutableListOf<Boolean>()
        fun nextWake(default: Boolean) = wake(
            initial = { changes.lastOrNull() ?: default },
            save = { changes.add(it) },
        )
        nextWake(false).setTtsEnabled(true)
        val second = nextWake(false)
        assertTrue(second.ttsEnabled.value)
        second.setTtsEnabled(false)
        assertFalse(nextWake(true).ttsEnabled.value)
        assertEquals(listOf(true, false), changes)
    }

    @Test fun lateAutoplayDefaultOnlyAppliesBeforeAnExplicitChoice() = runTest {
        val loaded = CompletableDeferred<Boolean>()
        val untouched = wake(load = { loaded.await() })
        val toggled = wake(load = { loaded.await() })
        runCurrent()
        assertFalse(untouched.ttsEnabled.value)
        toggled.setTtsEnabled(true)
        toggled.setTtsEnabled(false)
        loaded.complete(true)
        runCurrent()
        assertTrue(untouched.ttsEnabled.value)
        assertFalse(toggled.ttsEnabled.value)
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

    @Test fun floatingRecorderRequiresAnAuthorizedTapAndDropsLateTextOnTypingOrHide() = runTest {
        val recorders = mutableListOf<Recorder>()
        val queued = mutableListOf<List<UIMessagePart>>()
        var granted = false
        var prompts = 0
        var created = 0
        val mic = FloatingVoiceInput({ granted }, { prompts++ }) {
            created++
            AssistantVoiceCoordinator(
                scope = backgroundScope, hasPermission = { granted }, strings = { "resource:$it" },
                createCapture = { AssistantCapture(Recorder().also { recorders.add(it) }, true) },
                screenContextSupplier = { null }, send = { queued.add(it); null }, noSpeechTimeoutMs = 1_000,
            )
        }
        runCurrent()
        assertEquals(0, created)
        mic.tap()
        assertEquals(1, prompts)
        assertEquals(0, created)
        granted = true
        for (cancel in listOf(mic::cancel, mic::close)) {
            mic.tap()
            runCurrent()
            val recorder = recorders.last()
            recorder.state.value = recorder.state.value.copy(transcript = "partial", amplitudes = listOf(0.5f))
            runCurrent()
            assertEquals("partial", mic.voice?.partialTranscript?.value)
            assertEquals(0.5f, mic.voice!!.audioLevel.value, 0f)
            cancel()
            recorder.state.value = ASRState(voiceTurn = ASRVoiceTurn("late", true, "discard"))
            runCurrent()
            assertTrue(recorder.disposed)
            assertTrue(queued.isEmpty())
        }
        assertNull(mic.voice)
        mic.tap()
        runCurrent()
        mic.tap()
        runCurrent()
        val recorder = recorders.last()
        assertEquals(1, recorder.stops)
        recorder.state.value = ASRState(voiceTurn = ASRVoiceTurn("manual", true, "next"))
        runCurrent()
        mic.close()
        assertEquals(listOf(listOf(UIMessagePart.Text("next"))), queued)
        assertEquals(2, created)
    }

    private class Panel(scope: CoroutineScope) {
        val host = FloatingDictationHost()
        val recorder = Recorder()
        val sent = mutableListOf<List<UIMessagePart>>()
        var granted = true
        var launches = 0
        var finishes = 0
        var requests = 0
        lateinit var token: String
        val mic = FloatingVoiceInput({ granted }, { requests++ }) {
            AssistantVoiceCoordinator(
                scope = scope, hasPermission = { granted }, strings = { "resource:$it" },
                acquireMicrophoneHost = { lost -> host.acquire(lost) { token = it; launches++ } },
                createCapture = { AssistantCapture(recorder, true) },
                screenContextSupplier = { null }, send = { sent.add(it); null }, noSpeechTimeoutMs = 1_000,
            )
        }

        fun attach() = check(host.attach(token) { finishes++ })
    }

    @Test fun floatingTapWaitsForTopThenReleasesBeforeFinalAndDropsLateResultOnHide() = runTest {
        val panel = Panel(backgroundScope)
        panel.granted = false
        panel.mic.tap()
        runCurrent()
        assertEquals(1, panel.requests)
        assertEquals(0, panel.launches)
        panel.granted = true
        panel.mic.tap()
        runCurrent()
        assertEquals(1, panel.launches)
        panel.attach()
        panel.host.resumed("stale")
        runCurrent()
        assertEquals(AssistantVoicePhase.CONNECTING, panel.mic.voice?.voicePhase?.value)
        assertEquals(ASRStatus.Idle, panel.recorder.state.value.status)
        panel.host.resumed(panel.token)
        runCurrent()
        assertEquals(ASRStatus.Listening, panel.recorder.state.value.status)
        panel.recorder.pcm(0, 64)
        runCurrent()
        assertTrue(panel.mic.voice!!.audioLevel.value > 0f)
        panel.mic.tap()
        runCurrent()
        assertEquals(1, panel.finishes)
        panel.host.lost(panel.token)
        assertEquals(AssistantVoicePhase.FINALIZING_ASR, panel.mic.voice?.voicePhase?.value)
        panel.mic.close()
        panel.recorder.state.value = ASRState(voiceTurn = ASRVoiceTurn("late", true, "discard"))
        runCurrent()
        assertTrue(panel.recorder.disposed)
        assertTrue(panel.sent.isEmpty())
        assertEquals(1, panel.finishes)
    }

    @Test fun abandonedOrTimedOutHostCannotStartAudioOrReclaimAnotherTap() = runTest {
        val panel = Panel(backgroundScope)
        panel.mic.tap()
        runCurrent()
        val old = panel.token
        panel.mic.close()
        runCurrent()
        assertFalse(panel.host.attach(old) { fail("late activity") })
        panel.mic.tap()
        runCurrent()
        panel.attach()
        panel.host.resumed(old)
        panel.host.lost(old)
        advanceTimeBy(2_501)
        runCurrent()
        assertEquals(1, panel.finishes)
        assertEquals("resource:${R.string.assistant_overlay_mic_unavailable}", panel.mic.voice?.errorMessage?.value)
        panel.host.resumed(panel.token)
        runCurrent()
        assertEquals(ASRStatus.Idle, panel.recorder.state.value.status)
        assertTrue(panel.sent.isEmpty())
    }

    @Test fun losingTopOrClosingThePanelWhileListeningRevokesRecording() = runTest {
        for (loseTop in listOf(true, false)) {
            val panel = Panel(backgroundScope)
            panel.mic.tap()
            runCurrent()
            panel.attach()
            panel.host.resumed(panel.token)
            runCurrent()
            assertEquals(ASRStatus.Listening, panel.recorder.state.value.status)
            if (loseTop) panel.host.lost(panel.token) else panel.mic.close()
            panel.recorder.state.value = ASRState(voiceTurn = ASRVoiceTurn("late", true, "discard"))
            runCurrent()
            assertEquals(1, panel.finishes)
            assertTrue(panel.recorder.disposed)
            assertTrue(panel.sent.isEmpty())
        }
    }

    @Test fun microphonePermissionMustStillBeGrantedWhenTheHostBecomesTop() = runTest {
        val panel = Panel(backgroundScope)
        panel.mic.tap()
        runCurrent()
        panel.attach()
        panel.granted = false
        panel.host.resumed(panel.token)
        runCurrent()
        assertEquals(ASRStatus.Idle, panel.recorder.state.value.status)
        assertEquals(1, panel.finishes)
        assertEquals("resource:${R.string.assistant_wake_mic_permission}", panel.mic.voice?.errorMessage?.value)
        assertTrue(panel.sent.isEmpty())
    }

    @Test fun requestMemoryFailureOnTheVoiceHandleDoesNotOverrideTheLocalizedChatError() = runTest {
        val rig = Rig(backgroundScope)
        rig.voice.submitText("question")
        runCurrent()
        rig.reply.completeExceptionally(IllegalStateException("Out of memory while building the request.", OutOfMemoryError()))
        runCurrent()
        assertEquals("resource:${R.string.error_title_generation}", rig.voice.errorMessage.value)
    }

    @Test fun adapterFailureUsesTheSelectedLocaleAndKeepsDiagnosticsSeparate() = runTest {
        for ((directory, expected) in listOf(
            "values" to "Could not start speech recognition. Try again.",
            "values-zh" to "无法启动语音识别，请重试",
        )) {
            val rig = Rig(backgroundScope, strings = overlayTestStrings(directory))
            rig.voice.startListening()
            runCurrent()
            val raw = "Failed to initialize ASR session"
            rig.recorder.state.value = ASRState(status = ASRStatus.Error, errorMessage = raw)
            runCurrent()
            assertEquals(expected, rig.voice.errorMessage.value)
            assertEquals(listOf(raw), rig.diagnostics)
            assertTrue(rig.recorder.disposed)
            assertTrue(rig.sent.isEmpty())
        }
    }

    @Test fun adapterFailureCategoriesResolveDuringFinalization() = runTest {
        val cases = mapOf(
            "Microphone permission is required" to R.string.assistant_wake_mic_permission,
            "Failed to finish ASR session" to R.string.assistant_wake_asr_finish_failed,
            "Timed out waiting for final ASR result" to R.string.assistant_wake_asr_timeout,
            "ASR websocket failed" to R.string.assistant_wake_asr_network,
            "Audio recording failed" to R.string.assistant_wake_asr_audio_failed,
            "AudioRecord read error: -3" to R.string.assistant_wake_asr_audio_failed,
            "Invalid ASR response" to R.string.assistant_wake_asr_invalid_response,
            "Unsupported ASR response type: 7" to R.string.assistant_wake_asr_invalid_response,
            "The Volcengine ASR endpoint is outdated. Change the WebSocket URL" to R.string.assistant_wake_asr_endpoint,
            "ASR error 42: detail" to R.string.assistant_wake_asr_failed,
        )
        for ((message, reason) in cases) {
            val rig = Rig(backgroundScope)
            rig.voice.startListening()
            runCurrent()
            rig.voice.stopListeningAndSendNow()
            runCurrent()
            assertEquals(AssistantVoicePhase.FINALIZING_ASR, rig.voice.voicePhase.value)
            rig.recorder.state.value = ASRState(status = ASRStatus.Error, errorMessage = message)
            runCurrent()
            assertEquals("resource:$reason", rig.voice.errorMessage.value)
            assertEquals(listOf(message), rig.diagnostics)
            assertTrue(rig.sent.isEmpty())
        }
    }

    @Test fun microphoneAndAsrFailuresUseTheHostStringResolver() = runTest {
        val rig = Rig(backgroundScope)
        rig.permission = false
        rig.voice.startListening()
        runCurrent()
        assertEquals("resource:${R.string.assistant_wake_mic_permission}", rig.voice.errorMessage.value)
        rig.permission = true
        rig.voice.retry()
        runCurrent()
        rig.recorder.state.value = ASRState(status = ASRStatus.Error)
        runCurrent()
        assertEquals("resource:${R.string.assistant_wake_asr_failed}", rig.voice.errorMessage.value)
        assertTrue(rig.sent.isEmpty())
    }
}
