package me.rerere.rikkahub.ui.assistant

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.ai.ui.UIMessagePart
import me.rerere.asr.ASRController
import me.rerere.asr.ASRState
import me.rerere.asr.ASRStatus
import me.rerere.asr.ASRVoiceTurn
import me.rerere.rikkahub.assistant.AccessibleScreen
import me.rerere.rikkahub.assistant.AssistantCapture
import me.rerere.rikkahub.assistant.AssistantScreenContextManager
import me.rerere.rikkahub.assistant.AssistantScreenShareController
import me.rerere.rikkahub.assistant.AssistantShareConsent
import me.rerere.rikkahub.assistant.AssistantVoiceCoordinator
import me.rerere.rikkahub.assistant.ScreenCaptureStatus
import me.rerere.rikkahub.assistant.ScreenStore
import me.rerere.rikkahub.assistant.AssistantVoicePhase
import me.rerere.rikkahub.service.TurnResult
import me.rerere.rikkahub.service.VoiceTurnHandle
import me.rerere.rikkahub.service.completeVoiceReply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class WakeSessionDriverTest {
    private class Rig(scope: CoroutineScope) : ASRController {
        override val state = MutableStateFlow(ASRState())
        var permission = true
        var recordings = 0
        var disposed = 0
        var hidden = false
        var released = false
        var stoppedTts = false
        var response: String? = null
        val id = Uuid.random()
        var completion: CompletableDeferred<String?>? = null
        var interrupted = false
        val spoken = mutableListOf<String>()
        var consent: String? = null
        val sent = mutableListOf<List<UIMessagePart>>()
        val discarded = mutableListOf<String>()
        val chat = MutableStateFlow(GeminiAssistantUiState())
        val store = ScreenStore({ bytes -> "file:///${bytes.single()}.jpg" }, { discarded.add(it) })
        var screenshotError: Exception? = null
        val screen = AssistantScreenContextManager(store) {
            AccessibleScreen({
                check(hidden)
                screenshotError?.let { throw it }
                byteArrayOf(2)
            }, { "" })
        }
        val share = AssistantScreenShareController(store) { consent = it }
        val driver: GeminiAssistantSessionDriver = WakeSessionDriver(
            scope, MutableStateFlow(AssistantScreenSnapshot()),
            hideOverlay = { capture ->
                hidden = true
                try {
                    capture()
                } finally {
                    hidden = false
                }
            },
            frameTimeoutMessage = "frame timeout",
            screenManager = screen,
            shareController = share,
            conversation = chat,
            toolApproval = { _, _ -> error("unexpected approval") },
            createVoice = { supplier ->
                AssistantVoiceCoordinator(
                    scope = scope,
                    hasPermission = { permission },
                    createCapture = { AssistantCapture(this, true) },
                    screenContextSupplier = supplier,
                    send = {
                        sent.add(it)
                        VoiceTurnHandle(id, completion ?: CompletableDeferred(response)) { interrupted = true }
                    },
                    speak = {
                        spoken.add(it)
                        try {
                            awaitCancellation()
                        } finally {
                            stoppedTts = true
                        }
                    },
                    noSpeechTimeoutMs = 10_000,
                )
            },
        )

        override fun start(onTranscriptChange: (String) -> Unit) {
            recordings++
            state.value = ASRState(status = ASRStatus.Listening)
        }
        override fun pauseCapture() = Unit
        override fun stop() = Unit
        override fun dispose() {
            disposed++
        }

        fun finish(text: String) {
            state.value = state.value.copy(voiceTurn = ASRVoiceTurn("turn", true, text))
        }
    }

    @Test
    fun preexistingStreamCannotSupplyReplyOrBeInterrupted() = runTest {
        val rig = Rig(backgroundScope)
        val driver = rig.driver
        rig.completion = CompletableDeferred()
        rig.chat.value = GeminiAssistantUiState(
            phase = AssistantPhase.STREAMING, userMessageId = Uuid.random(), reply = listOf(UIMessagePart.Text("other")),
        )
        driver.setTtsEnabled(true)
        driver.onShow(false)
        runCurrent()
        rig.finish("mine")
        runCurrent()
        assertTrue(driver.state.value.reply.isEmpty())
        assertEquals(AssistantPhase.THINKING, driver.state.value.phase)
        rig.chat.value = rig.chat.value.copy(phase = AssistantPhase.IDLE)
        runCurrent()
        assertTrue(rig.spoken.isEmpty())
        assertEquals(AssistantPhase.THINKING, driver.state.value.phase)
        driver.stopGeneration()
        runCurrent()
        assertTrue(rig.interrupted)
        rig.completion!!.complete("too late")
        runCurrent()
        assertTrue(rig.spoken.isEmpty())
        assertEquals(AssistantPhase.IDLE, driver.state.value.phase)
    }

    @Test
    fun failedStreamPreservesPartialButNeverSpeaksIt() = runTest {
        val rig = Rig(backgroundScope)
        val reply = CompletableDeferred<String?>()
        rig.completion = reply
        rig.driver.setTtsEnabled(true)
        rig.driver.onShow(false)
        runCurrent()
        rig.finish("question")
        runCurrent()
        val partial = listOf(UIMessagePart.Text("incomplete"))
        rig.chat.value = GeminiAssistantUiState(phase = AssistantPhase.STREAMING, userMessageId = rig.id, reply = partial)
        runCurrent()
        assertEquals(partial, rig.driver.state.value.reply)
        reply.completeVoiceReply(TurnResult.Failed(IllegalStateException("stream broke")), { "approval" }) { "incomplete" }
        runCurrent()
        assertEquals(AssistantVoicePhase.ERROR, rig.driver.state.value.voicePhase)
        assertEquals("stream broke", rig.driver.state.value.error)
        assertEquals(partial, rig.driver.state.value.reply)
        assertTrue(rig.spoken.isEmpty())
    }

    @Test
    fun captureFailureAtEndpointHoldsTranscriptUntilRetryOrTextOnly() = runTest {
        for ((error, status) in listOf(
            SecurityException() to ScreenCaptureStatus.NO_PERMISSION,
            IllegalStateException("Screenshot failed (code 6).") to ScreenCaptureStatus.PROTECTED_SCREEN,
            IllegalStateException("unavailable") to ScreenCaptureStatus.CAPTURE_FAILED,
        )) {
            val rig = Rig(backgroundScope)
            val driver = rig.driver
            driver.onShow(false)
            runCurrent()
            rig.screenshotError = error
            driver.captureScreen(false)
            rig.finish("read this")
            runCurrent()
            assertTrue(rig.sent.isEmpty())
            advanceTimeBy(61)
            runCurrent()
            assertEquals(status, driver.state.value.captureStatus)
            assertEquals("read this", driver.state.value.transcript)
            assertTrue(driver.state.value.awaitingScreenDecision)
            assertTrue(rig.sent.isEmpty())
            val text = UIMessagePart.Text("read this")
            if (status == ScreenCaptureStatus.NO_PERMISSION) {
                driver.sendTextOnly()
                runCurrent()
                assertEquals(listOf(text), rig.sent.single())
            } else {
                rig.screenshotError = null
                driver.captureScreen(true)
                advanceTimeBy(61)
                runCurrent()
                assertEquals(listOf(UIMessagePart.Image("file:///2.jpg"), text), rig.sent.single())
            }
            assertFalse(driver.state.value.awaitingScreenDecision)
            driver.onHide()
        }
    }

    @Test
    fun autoListenRetakeVoiceAndTypedSharedTurnsThenClose() = runTest {
        val rig = Rig(backgroundScope)
        val driver = rig.driver
        driver.onShow(false)
        runCurrent()
        assertEquals(1, rig.recordings)
        rig.state.value = rig.state.value.copy(transcript = "看", amplitudes = listOf(0.6f))
        runCurrent()
        assertEquals(AssistantPhase.LISTENING, driver.state.value.phase)
        assertEquals("看", driver.state.value.partialTranscript)
        assertEquals(0.6f, driver.state.value.audioLevel, 0.001f)
        rig.screen.setSystemSource { byteArrayOf(1) }
        assertNull(driver.state.value.attachedScreen)
        driver.captureScreen(false)
        runCurrent()
        assertEquals("file:///1.jpg", driver.state.value.attachedScreen?.thumbnailUri)
        driver.captureScreen(true)
        runCurrent()
        assertTrue(rig.hidden)
        rig.finish("看一下")
        runCurrent()
        assertTrue(rig.sent.isEmpty())
        advanceTimeBy(61)
        runCurrent()
        assertFalse(rig.hidden)
        assertEquals(listOf("file:///1.jpg"), rig.discarded)
        assertEquals(listOf(UIMessagePart.Image("file:///2.jpg"), UIMessagePart.Text("看一下")), rig.sent.single())
        assertNull(driver.state.value.attachedScreen)
        assertEquals(1, rig.disposed)

        driver.setSharing(true)
        val session = checkNotNull(AssistantShareConsent.take(rig.consent)).beginSession { rig.released = true }
        runCurrent()
        assertTrue(driver.state.value.isSharing)
        var accepted = false
        driver.send("文字") { accepted = true }
        runCurrent()
        assertFalse(accepted)
        session.publish(byteArrayOf(3))
        runCurrent()
        assertTrue(accepted)
        assertEquals(listOf(UIMessagePart.Image("file:///3.jpg"), UIMessagePart.Text("文字")), rig.sent.last())
        driver.listen()
        runCurrent()
        val latest = byteArrayOf(4)
        session.publish(latest)
        driver.setTtsEnabled(true)
        rig.response = "回复"
        rig.finish("再看")
        runCurrent()
        assertEquals(3, rig.sent.size)
        assertEquals(listOf(UIMessagePart.Image("file:///4.jpg"), UIMessagePart.Text("再看")), rig.sent.last())
        assertEquals(AssistantPhase.SPEAKING, driver.state.value.phase)
        driver.onHide()
        runCurrent()
        assertTrue(rig.stoppedTts)
        assertTrue(rig.released)
        assertEquals(0.toByte(), latest.single())
        assertFalse(driver.state.value.isSharing)
        assertEquals(AssistantPhase.IDLE, driver.state.value.phase)
    }

    @Test
    fun deniedMicrophoneAllowsTypingAndHideRevokesConsentAndCapture() = runTest {
        val rig = Rig(backgroundScope)
        rig.permission = false
        rig.driver.onShow(false)
        runCurrent()
        assertTrue(rig.driver.state.value.microphoneRequired)
        assertEquals(0, rig.recordings)
        rig.driver.send("typed") {}
        runCurrent()
        assertEquals(listOf(UIMessagePart.Text("typed")), rig.sent.single())
        rig.permission = true
        rig.driver.listen()
        runCurrent()
        assertFalse(rig.driver.state.value.microphoneRequired)
        rig.screen.setSystemSource { byteArrayOf(5) }
        rig.driver.captureScreen(false)
        runCurrent()
        rig.driver.setSharing(true)
        rig.driver.onHide()
        rig.finish("late")
        runCurrent()
        assertEquals(1, rig.sent.size)
        assertEquals(1, rig.disposed)
        assertNull(AssistantShareConsent.take(rig.consent))
        assertEquals(listOf("file:///5.jpg"), rig.discarded)
    }

    @Test
    fun streamingShowsInlineAndLocalToolImagesAndKeepsApproval() = runTest {
        val rig = Rig(backgroundScope)
        val image = UIMessagePart.Image("file:///generated.png")
        val tool = UIMessagePart.Tool("1", "generate_image", "{}", listOf(image))
        val text = UIMessagePart.Text("drawing")
        val inline = UIMessagePart.Image("file:///inline.png")
        val pending = UIMessagePart.Tool("2", "ask_user", "{}")
        rig.chat.value = GeminiAssistantUiState(
            phase = AssistantPhase.STREAMING,
            reply = listOf(text, tool, inline).assistantReplyParts(),
            pendingTools = listOf(pending),
        )
        runCurrent()
        assertEquals(AssistantPhase.STREAMING, rig.driver.state.value.phase)
        assertEquals(listOf(text, tool, image, inline), rig.driver.state.value.reply)
        assertEquals(listOf(pending), rig.driver.state.value.pendingTools)
    }
}
