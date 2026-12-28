package me.rerere.rikkahub.ui.assistant

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.asr.ASRController
import me.rerere.asr.ASRState
import me.rerere.asr.ASRStatus
import me.rerere.asr.ASRVoiceTurn
import me.rerere.rikkahub.R
import me.rerere.rikkahub.assistant.AccessibleScreen
import me.rerere.rikkahub.assistant.AssistantCapture
import me.rerere.rikkahub.assistant.AssistantScreenContextManager
import me.rerere.rikkahub.assistant.AssistantScreenShareController
import me.rerere.rikkahub.assistant.AssistantShareConsent
import me.rerere.rikkahub.assistant.AssistantTurnContext
import me.rerere.rikkahub.assistant.AssistantVoiceCoordinator
import me.rerere.rikkahub.assistant.AssistantVoicePhase
import me.rerere.rikkahub.assistant.ScreenCaptureStatus
import me.rerere.rikkahub.assistant.ScreenStore
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.deleteMessage
import me.rerere.rikkahub.data.model.insertContextCheckpoint
import me.rerere.rikkahub.data.model.pendingToolCalls
import me.rerere.rikkahub.data.model.selectBranch
import me.rerere.rikkahub.data.model.withToolApproval
import me.rerere.rikkahub.overlayTestStrings
import me.rerere.rikkahub.service.ConversationSession
import me.rerere.rikkahub.service.FakeConversationStore
import me.rerere.rikkahub.service.InboxTurn
import me.rerere.rikkahub.service.SessionActivity
import me.rerere.rikkahub.service.TurnResult
import me.rerere.rikkahub.service.VoiceTurnHandle
import me.rerere.rikkahub.service.WakeSessionToken
import me.rerere.rikkahub.service.WakeStartup
import me.rerere.rikkahub.service.checkVoiceAdmission
import me.rerere.rikkahub.service.completeVoiceReply
import me.rerere.rikkahub.service.deliverTurnResult
import me.rerere.rikkahub.service.launchToolApproval
import me.rerere.rikkahub.service.shouldAutoListenOnWake
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class WakeSessionDriverTest {
    @Test
    fun backPreventsLateAutoListenAndCancelsOnlyUncommittedMic() = runTest {
        val preference = CompletableDeferred<Boolean>()
        val starting = Rig(backgroundScope, shouldAutoListenOnWake = { preference.await() })
        starting.driver.onShow(false)
        runCurrent()
        starting.driver.onMinimizeFromBack()
        preference.complete(true)
        runCurrent()
        assertEquals(0, starting.recordings)
        for (status in listOf(ASRStatus.Connecting, ASRStatus.Listening)) {
            val rig = Rig(backgroundScope)
            rig.startStatus = status
            rig.driver.onShow(false)
            runCurrent()
            assertEquals(1, rig.recordings)
            rig.driver.onMinimizeFromBack()
            runCurrent()
            rig.finish("late")
            runCurrent()
            assertEquals(1, rig.disposed)
            assertEquals(AssistantVoicePhase.IDLE, rig.driver.state.value.voicePhase)
            assertTrue(rig.sent.isEmpty())
            assertEquals(0, rig.cancels)
        }
    }

    @Test
    fun backPreservesFinalizationAndGenerationThenStopsPlaybackWithoutLosingReply() = runTest {
        val rig = Rig(backgroundScope)
        val driver = rig.driver
        val completion = CompletableDeferred<String?>()
        rig.completion = completion
        driver.setTtsEnabled(true)
        driver.listen()
        runCurrent()
        driver.listen()
        runCurrent()
        driver.onMinimizeFromBack()
        runCurrent()
        assertEquals(AssistantVoicePhase.FINALIZING_ASR, driver.state.value.voicePhase)
        rig.finish("question")
        runCurrent()
        assertEquals(listOf(UIMessagePart.Text("question")), rig.sent.single())
        driver.onMinimizeFromBack()
        runCurrent()
        assertEquals(AssistantVoicePhase.THINKING_STREAMING, driver.state.value.voicePhase)
        val answer = listOf(UIMessagePart.Text("answer"))
        rig.chat.value = GeminiAssistantUiState(userMessageId = rig.id, reply = answer)
        completion.complete("answer")
        runCurrent()
        assertEquals(AssistantVoicePhase.SPEAKING_TTS, driver.state.value.voicePhase)
        driver.onMinimizeFromBack()
        runCurrent()
        assertTrue(rig.stoppedTts)
        assertEquals(AssistantVoicePhase.IDLE, driver.state.value.voicePhase)
        assertEquals(answer, driver.state.value.reply)
        assertEquals(0, rig.cancels)
        assertEquals(0, rig.conversationStops)
    }

    @Test
    fun backKeepsPendingToolApprovalAndItsWaiter() = runTest {
        val turn = pauseForApproval()
        turn.driver.onMinimizeFromBack()
        runCurrent()
        assertTrue(turn.driver.state.value.awaitingToolApproval)
        assertTrue(turn.handle.completion.isActive)
        assertEquals(0, turn.rig.cancels)
    }

    @Test
    fun hardwareWakeDoesNotFlushAnActiveRecording() = runTest {
        val rig = Rig(backgroundScope)
        rig.startStatus = ASRStatus.Connecting
        val driver = rig.driver
        driver.wakeVoiceFromHardware()
        runCurrent()
        driver.wakeVoiceFromHardware()
        runCurrent()
        assertEquals(AssistantVoicePhase.CONNECTING, driver.state.value.voicePhase)
        rig.state.value = ASRState(status = ASRStatus.Listening, transcript = "partial")
        runCurrent()
        driver.wakeVoiceFromHardware()
        runCurrent()
        assertEquals(AssistantVoicePhase.LISTENING, driver.state.value.voicePhase)
        assertEquals("partial", driver.state.value.partialTranscript)
        driver.listen()
        runCurrent()
        driver.wakeVoiceFromHardware()
        runCurrent()
        assertEquals(AssistantVoicePhase.FINALIZING_ASR, driver.state.value.voicePhase)
        assertEquals(1, rig.recordings)
        assertEquals(0, rig.disposed)
        assertTrue(rig.sent.isEmpty())
        rig.finish("final")
        runCurrent()
        assertEquals(listOf(UIMessagePart.Text("final")), rig.sent.single())
    }

    @Test
    fun hardwareWakeReplacesTypingFocusChecksPermissionAndKeepsFiles() = runTest {
        val rig = Rig(backgroundScope, shouldAutoListenOnWake = { false })
        val file = UIMessagePart.Image("file:///preview")
        rig.driver.addUserAttachments(listOf(file))
        rig.driver.onShow(false)
        runCurrent()
        assertTrue(rig.driver.requestInitialTypingFocus.value)
        rig.permission = false
        rig.driver.wakeVoiceFromHardware()
        runCurrent()
        assertFalse(rig.driver.requestInitialTypingFocus.value)
        assertTrue(rig.driver.state.value.microphoneRequired)
        assertEquals(0, rig.recordings)
        rig.permission = true
        rig.driver.wakeVoiceFromHardware()
        runCurrent()
        assertFalse(rig.driver.state.value.microphoneRequired)
        assertEquals(AssistantVoicePhase.LISTENING, rig.driver.state.value.voicePhase)
        assertEquals(listOf(file), rig.driver.state.value.userAttachments)
    }

    @Test
    fun hardwareWakePreservesApprovalAndItsWaiter() = runTest {
        val turn = pauseForApproval()
        turn.driver.wakeVoiceFromHardware()
        runCurrent()
        assertTrue(turn.driver.state.value.awaitingToolApproval)
        assertEquals(1, turn.rig.recordings)
        assertTrue(turn.handle.completion.isActive)
        assertEquals(0, turn.rig.cancels)
    }

    @Test
    fun hardwareWakeOnlyDetachesTheWaiterWhenTheNextTurnCanQueue() = runTest {
        var paused = false
        val rig = Rig(backgroundScope, checkAdmission = { check(!paused) { "resume queue" } })
        val first = CompletableDeferred<String?>()
        rig.completion = first
        rig.driver.send("first") {}
        runCurrent()
        paused = true
        rig.driver.wakeVoiceFromHardware()
        runCurrent()
        assertEquals(0, rig.recordings)
        assertEquals("resume queue", rig.driver.state.value.error)
        assertEquals(AssistantVoicePhase.THINKING_STREAMING, rig.driver.state.value.voicePhase)
        paused = false
        rig.driver.wakeVoiceFromHardware()
        runCurrent()
        assertEquals(AssistantVoicePhase.LISTENING, rig.driver.state.value.voicePhase)
        assertNull(rig.driver.state.value.error)
        rig.completion = CompletableDeferred()
        rig.finish("second")
        runCurrent()
        assertEquals(2, rig.sent.size)
        assertTrue(first.complete("old reply"))
        runCurrent()
        assertEquals(AssistantVoicePhase.THINKING_STREAMING, rig.driver.state.value.voicePhase)
        assertEquals(0, rig.cancels)
        assertEquals(0, rig.conversationStops)
        rig.completion!!.complete("new reply")
        runCurrent()
        assertEquals(AssistantVoicePhase.IDLE, rig.driver.state.value.voicePhase)
    }

    private class VoicePrefs {
        var speaker = false
        var continuous = false
    }

    private class Rig(
        scope: CoroutineScope,
        conversation: Flow<GeminiAssistantUiState>? = null,
        approval: (String, Boolean) -> Unit = { _, _ -> error("unexpected approval") },
        enqueue: ((List<UIMessagePart>) -> VoiceTurnHandle)? = null,
        strings: (Int) -> String = { "resource:$it" },
        shouldAutoListenOnWake: suspend () -> Boolean = { true },
        prefs: VoicePrefs = VoicePrefs(),
        currentTask: () -> SessionActivity? = { null },
        onCancel: () -> Boolean = { false },
        onLeave: () -> Unit = {},
        checkAdmission: () -> Unit = {},
    ) : ASRController {
        override val state = MutableStateFlow(ASRState())
        var permission = true
        val asrFailures = mutableListOf<String>()
        var startStatus = ASRStatus.Listening
        var recordings = 0
        var disposed = 0
        var hidden = false
        var released = false
        var conversationStops = 0
        var stoppedTts = false
        var playback = CompletableDeferred<Unit>()
        var response: String? = null
        val id = Uuid.random()
        var completion: CompletableDeferred<String?>? = null
        var cancels = 0
        val spoken = mutableListOf<String>()
        var consent: String? = null
        val sent = mutableListOf<List<UIMessagePart>>()
        val discarded = mutableListOf<String>()
        val removedFiles = mutableListOf<UIMessagePart>()
        val chat = MutableStateFlow(GeminiAssistantUiState())
        val saved = mutableListOf<String>()
        val store = ScreenStore(
            save = { bytes -> "file:///${bytes.single()}.jpg".also { saved.add(it) } },
            delete = { discarded.add(it) },
        )
        var screenshotError: Exception? = null
        val screen = AssistantScreenContextManager(store) {
            AccessibleScreen({
                check(hidden)
                screenshotError?.let { throw it }
                byteArrayOf(2)
            }, { "" })
        }
        val share = AssistantScreenShareController(
            store, StandardTestDispatcher(scope.coroutineContext[TestCoroutineScheduler]),
        ) { consent = it }
        lateinit var screenForTurn: suspend () -> AssistantTurnContext?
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
            strings = strings,
            screenManager = screen,
            shareController = share,
            conversation = conversation ?: chat,
            toolApproval = approval,
            ordinaryTask = currentTask,
            cancelOwnTurns = {
                cancels++
                onCancel()
            },
            stopConversation = { conversationStops++ },
            releaseConversation = onLeave,
            shouldAutoListenOnWake = shouldAutoListenOnWake,
            discardUserAttachments = { removedFiles.addAll(it) },
            createVoice = { supplier ->
                screenForTurn = supplier
                AssistantVoiceCoordinator(
                    scope = scope,
                    hasPermission = { permission },
                    strings = strings,
                    logAsrFailure = { asrFailures.add(it) },
                    createCapture = { AssistantCapture(this, true) },
                    screenContextSupplier = supplier,
                    checkAdmission = checkAdmission,
                    initialTtsEnabled = { prefs.speaker },
                    onTtsEnabledChanged = { prefs.speaker = it },
                    initialContinuousVoiceEnabled = { prefs.continuous },
                    onContinuousVoiceEnabledChanged = { prefs.continuous = it },
                    send = { parts ->
                        if (enqueue != null) enqueue(parts) else {
                            checkAdmission()
                            sent.add(parts)
                            VoiceTurnHandle(id, completion ?: CompletableDeferred(response))
                        }
                    },
                    speak = {
                        spoken.add(it)
                        try {
                            playback.await()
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
            state.value = ASRState(status = startStatus)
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
    fun rapidAndDuplicateChipRemovalsOnlyDeleteTheTappedFiles() = runTest {
        val rig = Rig(backgroundScope)
        val first = UIMessagePart.Image("file:///first.jpg")
        val second = UIMessagePart.Image("file:///second.jpg")
        val third = UIMessagePart.Image("file:///third.jpg")
        rig.driver.addUserAttachments(listOf(first, second, third))
        runCurrent()
        val chips = rig.driver.state.value.userAttachments
        rig.driver.removeUserAttachment(chips[0])
        rig.driver.removeUserAttachment(chips[1])
        rig.driver.removeUserAttachment(chips[0])
        runCurrent()
        assertEquals(listOf(third), rig.driver.state.value.userAttachments)
        assertEquals(listOf(first, second), rig.removedFiles)
    }

    @Test
    fun invalidChipIndexesAfterRemovalAreIgnored() = runTest {
        val rig = Rig(backgroundScope)
        val first = UIMessagePart.Image("file:///first.jpg")
        val second = UIMessagePart.Image("file:///second.jpg")
        rig.driver.addUserAttachments(listOf(first, second))
        rig.driver.removeUserAttachment(0)
        rig.driver.removeUserAttachment(1)
        rig.driver.removeUserAttachment(-1)
        runCurrent()
        assertEquals(listOf(second), rig.driver.state.value.userAttachments)
        assertEquals(listOf(first), rig.removedFiles)
    }

    @Test
    fun textOnlyAfterFailedRetakeDoesNotSendOrConsumeUserFiles() = runTest {
        val rig = Rig(backgroundScope)
        val parts = listOf(UIMessagePart.Image("file:///private.jpg"), UIMessagePart.Document("file:///x.pdf", "x.pdf"))
        val driver = rig.driver
        runCurrent()
        rig.screen.setSystemSource { byteArrayOf(1) }
        driver.captureScreen(false)
        driver.addUserAttachments(parts)
        runCurrent()
        rig.screenshotError = IllegalStateException("unavailable")
        driver.captureScreen(true)
        var sent = false
        driver.send("  hello  ") { sent = true }
        advanceTimeBy(61)
        runCurrent()
        assertTrue(driver.state.value.awaitingScreenDecision)
        driver.sendTextOnly()
        runCurrent()
        assertEquals(listOf(UIMessagePart.Text("hello")), rig.sent.single())
        assertTrue(sent)
        assertEquals(parts, driver.state.value.userAttachments)
        assertTrue(rig.removedFiles.isEmpty())
        assertEquals(listOf("file:///1.jpg"), rig.discarded)
        driver.send("") {}
        runCurrent()
        assertEquals(parts, rig.sent.last())
        assertTrue(driver.state.value.userAttachments.isEmpty())
    }

    @Test
    fun textOnlyWithBlankDraftWhileSharingDoesNotSendFilesOrClearDraft() = runTest {
        val rig = Rig(backgroundScope)
        val parts = listOf(UIMessagePart.Document("file:///keep.pdf", "keep.pdf"))
        rig.driver.addUserAttachments(parts)
        rig.share.beginSession(readFrame = { null }) {}.publish(byteArrayOf(5))
        var sent = false
        rig.driver.send("   ") { sent = true }
        advanceTimeBy(280)
        runCurrent()
        assertTrue(rig.driver.state.value.awaitingScreenDecision)
        rig.driver.sendTextOnly()
        runCurrent()
        assertEquals(emptyList<List<UIMessagePart>>(), rig.sent)
        assertFalse(sent)
        assertFalse(rig.driver.state.value.awaitingScreenDecision)
        assertEquals(parts, rig.driver.state.value.userAttachments)
        assertTrue(rig.removedFiles.isEmpty())
        rig.driver.onHide()
    }

    @Test
    fun imageAndDocumentPreviewRemovalAndAttachmentOnlyConsumptionAreDistinct() = runTest {
        val rig = Rig(backgroundScope)
        val photo = UIMessagePart.Image("file:///photo.jpg")
        val file = UIMessagePart.Document("file:///note.txt", "note.txt")
        val driver = rig.driver
        driver.addUserAttachments(listOf(photo, file))
        runCurrent()
        assertEquals(listOf(photo, file), driver.state.value.userAttachments)
        driver.removeUserAttachment(0)
        runCurrent()
        assertEquals(listOf(file), driver.state.value.userAttachments)
        assertEquals(listOf(photo), rig.removedFiles)
        var sent = false
        driver.send("") { sent = true }
        runCurrent()
        assertTrue(sent)
        assertEquals(listOf(file), rig.sent.single())
        assertTrue(driver.state.value.userAttachments.isEmpty())
        driver.addUserAttachments(listOf(photo))
        driver.clearUserAttachments()
        runCurrent()
        assertEquals(listOf(photo, photo), rig.removedFiles)
        assertTrue(driver.state.value.userAttachments.isEmpty())
    }

    @Test
    fun backDuringSlowImportResumesDetachedDraftImmediatelyAndDiscardsLateUploads() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val resumed = mutableListOf<String>()
        val rig = Rig(backgroundScope)
        val before = UIMessagePart.Image("file:///before.jpg")
        val late = UIMessagePart.Document("file:///late.pdf", "late.pdf")
        val transfer = AssistantAttachmentTransfer(dispatcher) { resumed += it }
        val release = CompletableDeferred<Unit>()
        try {
            rig.driver.addUserAttachments(listOf(before))
            val request = rig.driver.stashAttachments(rig.id, "keep this")
            rig.driver.onHide()
            val started = CompletableDeferred<Unit>()
            transfer.start(request, { "error:$it" }, { rig.removedFiles += it }) {
                // FilesManager is a blocking call and can still return uploads after cancellation.
                withContext(NonCancellable) {
                    started.complete(Unit)
                    release.await()
                }
                AttachmentResult(listOf(late))
            }
            runCurrent()
            assertTrue(started.isCompleted)
            transfer.cancel(request)
            assertFalse(AssistantAttachmentBridge.isPicking.value)
            assertEquals(listOf(request), resumed)
            val stash = requireNotNull(AssistantAttachmentBridge.take(request))
            assertEquals("keep this", stash.draft)
            assertEquals(listOf(before), stash.userAttachments)
            assertTrue(stash.result.isEmpty())
            assertNull(stash.error)
            release.complete(Unit)
            runCurrent()
            assertTrue(requireNotNull(transfer.copy).isCancelled)
            assertEquals(listOf(late), rig.removedFiles)
            assertEquals(listOf(request), resumed)
            val next = Rig(backgroundScope)
            next.driver.restoreAttachments(stash)
            runCurrent()
            assertEquals(listOf(before), next.driver.state.value.userAttachments)
            assertEquals(0, next.recordings)
        } finally {
            release.complete(Unit)
            runCurrent()
            AssistantAttachmentBridge.discard()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun transferSettlesWithoutActivityWaiterAndRejectsLateResultsAfterReplacement() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val rig = Rig(backgroundScope)
        val image = UIMessagePart.Image("file:///first.jpg")
        val late = UIMessagePart.Image("file:///late.jpg")
        try {
            fun begin(part: UIMessagePart): AssistantAttachmentTransfer {
                val request = rig.driver.stashAttachments(rig.id, "live")
                return AssistantAttachmentTransfer(dispatcher) { error("already visible") }.apply {
                    start(request, { "error:$it" }, { rig.removedFiles += it }) { AttachmentResult(listOf(part)) }
                }
            }
            begin(image)
            runCurrent()
            assertFalse(AssistantAttachmentBridge.isPicking.value)
            assertEquals(listOf(image), rig.driver.state.value.userAttachments)
            val cancelled = begin(late)
            requireNotNull(cancelled.copy).cancel() // ViewModel scope cancelled before IO starts
            runCurrent()
            assertFalse(AssistantAttachmentBridge.isPicking.value)
            assertTrue(rig.removedFiles.isEmpty())
            begin(late)
            AssistantAttachmentBridge.discard()
            val newer = rig.driver.stashAttachments(rig.id, "newer")
            runCurrent()
            assertTrue(AssistantAttachmentBridge.isPending(newer))
            assertEquals(listOf(image), rig.driver.state.value.userAttachments)
            assertEquals(listOf(late), rig.removedFiles)
        } finally {
            AssistantAttachmentBridge.discard()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun failedResumeStaysPeekableForRetryButCloseReleasesBothOldAndNewFiles() = runTest {
        val rig = Rig(backgroundScope)
        val photo = UIMessagePart.Image("file:///before.jpg")
        val added = UIMessagePart.Document("file:///added.pdf", "added.pdf")
        runCurrent()
        rig.screen.setSystemSource { byteArrayOf(1) }
        rig.driver.captureScreen(false)
        rig.driver.addUserAttachments(listOf(photo))
        runCurrent()
        val request = rig.driver.stashAttachments(rig.id, "hidden draft")
        try {
            rig.driver.onHide()
            val attempts = mutableListOf<String>()
            val startup = WakeStartup { id, newChat ->
                assertFalse(newChat)
                attempts += requireNotNull(AssistantAttachmentBridge.peek(requireNotNull(id))).draft
            }
            startup.end() // framework hide while the picker is still active
            assertTrue(AssistantAttachmentBridge.isPicking.value)
            assertTrue(AssistantAttachmentBridge.complete(request, listOf(added), null) { startup.begin(it) })
            startup.retry() // startup failed before take()
            assertEquals(listOf("hidden draft", "hidden draft"), attempts)
            assertEquals(request, AssistantAttachmentBridge.readyId)
            startup.end(incomingResume = request) // onPrepareShow must leave the request for onShow
            assertEquals(request, AssistantAttachmentBridge.readyId)
            val replacement = WakeStartup { id, _ -> assertEquals(request, id) }
            replacement.begin(request)
            startup.end() // late destruction of the old session
            assertEquals(request, AssistantAttachmentBridge.readyId)
            replacement.end()
            replacement.end()
            assertNull(AssistantAttachmentBridge.readyId)
            assertNull(AssistantAttachmentBridge.peek(request))
            assertEquals(listOf(photo, added), rig.removedFiles)
            assertEquals(listOf("file:///1.jpg"), rig.discarded)
        } finally {
            AssistantAttachmentBridge.discard()
        }
    }

    @Test
    fun retryPreservesNewChatUntilSuccessOrDismissal() {
        val attempts = mutableListOf<Boolean>()
        val startup = WakeStartup { id, newChat ->
            assertNull(id)
            attempts += newChat
        }
        startup.begin(newChat = true)
        startup.retry()
        startup.clear()
        startup.retry()
        startup.begin(newChat = true)
        startup.end()
        startup.retry()
        assertEquals(listOf(true, true, false, true, false), attempts)
    }

    @Test
    fun hiddenPickerRestoresOriginalDraftFilesScreenAndVoiceSettingsExactlyOnceWithoutMic() = runTest {
        val first = Rig(backgroundScope)
        val photo = UIMessagePart.Image("file:///photo.jpg")
        val doc = UIMessagePart.Document("file:///guide.pdf", "guide.pdf", "application/pdf")
        runCurrent()
        first.screen.setSystemSource { byteArrayOf(1) }
        first.driver.captureScreen(false)
        first.driver.addUserAttachments(listOf(photo))
        first.driver.setContinuousVoiceEnabled(true)
        runCurrent()
        val preview = requireNotNull(first.driver.state.value.attachedScreen)
        val request = first.driver.stashAttachments(first.id, "unfinished")
        try {
            first.driver.onHide()
            assertTrue(first.discarded.isEmpty())
            assertTrue(first.removedFiles.isEmpty())
            var resumed: String? = null
            assertTrue(AssistantAttachmentBridge.complete(request, listOf(doc), null) { resumed = it })
            assertEquals(request, resumed)
            assertFalse(AssistantAttachmentBridge.complete(request, listOf(doc), null) { error("duplicate") })
            val stash = requireNotNull(AssistantAttachmentBridge.take(request))
            assertNull(AssistantAttachmentBridge.take(request))
            assertSame(preview, stash.attachedScreen)
            assertEquals(first.id, stash.conversationId)
            assertEquals("unfinished", stash.draft)
            val next = Rig(backgroundScope)
            next.driver.restoreAttachments(stash)
            runCurrent()
            assertEquals(0, next.recordings)
            assertFalse(next.driver.requestInitialTypingFocus.value)
            assertTrue(next.driver.state.value.ttsEnabled)
            assertTrue(next.driver.state.value.continuousVoiceEnabled)
            assertSame(preview, next.driver.state.value.attachedScreen)
            assertEquals(listOf(photo, doc), next.driver.state.value.userAttachments)
            next.driver.send(stash.draft) {}
            runCurrent()
            assertEquals(listOf(photo, doc, preview.payload.part, UIMessagePart.Text(stash.draft)), next.sent.single())
            assertNull(next.driver.state.value.attachedScreen)
            assertTrue(next.driver.state.value.userAttachments.isEmpty())
            next.driver.onHide()
            assertTrue(first.discarded.isEmpty())
        } finally {
            AssistantAttachmentBridge.discard()
        }
    }

    @Test
    fun visiblePickerAppendsDirectlyAndStaleOrFailedRequestsCannotReplaceFiles() = runTest {
        val rig = Rig(backgroundScope)
        val image = UIMessagePart.Image("file:///photo.jpg")
        val driver = rig.driver
        try {
            val request = driver.stashAttachments(rig.id, "hello")
            assertTrue(AssistantAttachmentBridge.complete(request, listOf(image), null) { error("already visible") })
            val second = driver.stashAttachments(rig.id, "hello")
            assertFalse(AssistantAttachmentBridge.complete(request, listOf(image), null) { error("stale") })
            assertTrue(AssistantAttachmentBridge.complete(second, emptyList(), "unsupported") { error("already visible") })
            runCurrent()
            assertEquals(listOf(image), driver.state.value.userAttachments)
            assertEquals("unsupported", driver.state.value.error)
            assertNull(AssistantAttachmentBridge.readyId)
            driver.onHide()
            assertEquals(listOf(image), rig.removedFiles)
        } finally {
            AssistantAttachmentBridge.discard()
        }
    }

    @Test
    fun continuousPreferenceStartsNextWakeWithoutAutoListenAndWaitsForEachReplyAndEcho() = runTest {
        val prefs = VoicePrefs()
        fun wake() = Rig(
            backgroundScope, prefs = prefs,
            shouldAutoListenOnWake = {
                shouldAutoListenOnWake(autoListenPref = false, hasSelectedAsrProvider = true, continuousVoicePref = prefs.continuous)
            },
        )
        val first = wake()
        first.driver.setContinuousVoiceEnabled(true)
        assertTrue(prefs.continuous)
        assertTrue(prefs.speaker)
        first.driver.onHide()

        val next = wake()
        next.driver.onShow(false)
        runCurrent()
        assertTrue(next.driver.state.value.continuousVoiceEnabled)
        assertTrue(next.driver.state.value.ttsEnabled)
        assertFalse(next.driver.requestInitialTypingFocus.value)
        for (i in 1..2) {
            assertEquals(AssistantVoicePhase.LISTENING, next.driver.state.value.voicePhase)
            val reply = CompletableDeferred<String?>()
            next.completion = reply
            next.playback = CompletableDeferred()
            next.finish("question $i")
            runCurrent()
            assertEquals(AssistantVoicePhase.THINKING_STREAMING, next.driver.state.value.voicePhase)
            reply.complete("answer $i")
            runCurrent()
            assertEquals(AssistantVoicePhase.SPEAKING_TTS, next.driver.state.value.voicePhase)
            advanceTimeBy(500)
            assertEquals(i, next.recordings)
            next.playback.complete(Unit)
            runCurrent()
            advanceTimeBy(300)
            assertEquals(i, next.recordings)
            runCurrent()
            assertEquals(i + 1, next.recordings)
        }
        next.finish("")
        runCurrent()
        assertEquals(AssistantVoicePhase.IDLE, next.driver.state.value.voicePhase)
        assertEquals(3, next.disposed)
        assertEquals(listOf("question 1", "question 2"), next.sent.map { (it.single() as UIMessagePart.Text).text })
        assertEquals(listOf("answer 1", "answer 2"), next.spoken)

        next.driver.setTtsEnabled(false)
        next.driver.onHide()
        val muted = wake()
        muted.driver.onShow(false)
        runCurrent()
        muted.response = "silent"
        muted.finish("another")
        runCurrent()
        assertFalse(muted.driver.state.value.ttsEnabled)
        assertTrue(muted.spoken.isEmpty())
        assertEquals(2, muted.recordings)
        muted.driver.setContinuousVoiceEnabled(false)
        assertFalse(prefs.continuous)
        muted.finish("last")
        runCurrent()
        assertEquals(2, muted.sent.size)
        assertEquals(AssistantVoicePhase.IDLE, muted.driver.state.value.voicePhase)
    }

    @Test
    fun micInterruptsPlaybackAndKeepsLoopButStopCancelsOnlyCurrentResponse() = runTest {
        val prefs = VoicePrefs()
        val rig = Rig(backgroundScope, prefs = prefs)
        val driver = rig.driver
        driver.setContinuousVoiceEnabled(true)
        driver.listen()
        runCurrent()
        rig.response = "first"
        rig.finish("one")
        runCurrent()
        assertEquals(AssistantVoicePhase.SPEAKING_TTS, driver.state.value.voicePhase)
        driver.listen()
        runCurrent()
        assertTrue(rig.stoppedTts)
        assertEquals(AssistantVoicePhase.LISTENING, driver.state.value.voicePhase)
        rig.response = ""
        rig.finish("two")
        runCurrent()
        assertEquals(3, rig.recordings)
        rig.completion = CompletableDeferred()
        rig.finish("three")
        runCurrent()
        driver.stopGeneration()
        runCurrent()
        assertEquals(1, rig.cancels)
        assertEquals(AssistantVoicePhase.IDLE, driver.state.value.voicePhase)
        assertTrue(prefs.continuous)

        driver.listen()
        runCurrent()
        rig.stoppedTts = false
        rig.completion = null
        rig.response = "last"
        rig.finish("four")
        runCurrent()
        driver.stopGeneration()
        runCurrent()
        assertTrue(rig.stoppedTts)
        assertEquals(AssistantVoicePhase.IDLE, driver.state.value.voicePhase)
        assertEquals(4, rig.recordings)
        assertTrue(driver.state.value.continuousVoiceEnabled)
        assertTrue(prefs.continuous)
    }

    @Test
    fun typingOrDisablingDuringGenerationPlaybackOrEchoLetsReplyFinishWithoutReopeningMic() = runTest {
        val actions = listOf<(GeminiAssistantSessionDriver) -> Unit>(
            { it.cancelListeningForTyping() },
            { it.setContinuousVoiceEnabled(false) },
        )
        for (action in actions) for (stage in listOf("generation", "speech", "echo")) {
            val rig = Rig(backgroundScope)
            val driver = rig.driver
            val reply = CompletableDeferred<String?>()
            rig.completion = reply
            driver.setContinuousVoiceEnabled(true)
            driver.listen()
            runCurrent()
            rig.finish("question")
            runCurrent()
            if (stage == "generation") action(driver)
            reply.complete("answer")
            runCurrent()
            if (stage == "speech") action(driver)
            runCurrent()
            assertEquals(AssistantVoicePhase.SPEAKING_TTS, driver.state.value.voicePhase)
            assertEquals(0, rig.cancels)
            assertFalse(rig.stoppedTts)
            rig.playback.complete(Unit)
            runCurrent()
            if (stage == "echo") action(driver)
            advanceTimeBy(301)
            assertEquals(listOf("answer"), rig.spoken)
            assertEquals(AssistantVoicePhase.IDLE, driver.state.value.voicePhase)
            assertEquals(1, rig.recordings)
        }
    }

    @Test
    fun permissionLostDuringEchoStopsQuietly() = runTest {
        val rig = Rig(backgroundScope)
        rig.driver.setContinuousVoiceEnabled(true)
        rig.driver.listen()
        runCurrent()
        rig.response = "answer"
        rig.playback.complete(Unit)
        rig.finish("question")
        runCurrent()
        rig.permission = false
        advanceTimeBy(301)
        assertEquals(AssistantVoicePhase.IDLE, rig.driver.state.value.voicePhase)
        assertNull(rig.driver.state.value.error)
        assertEquals(1, rig.recordings)
    }

    @Test
    fun enablingContinuousVoiceWaitsForApprovalAndScreenDecisions() {
        val idle = GeminiAssistantUiState()
        val tool = UIMessagePart.Tool("tool", "lookup", "{}", approvalState = ToolApprovalState.Pending)
        assertTrue(idle.canListenOnContinuousEnable(playing = false, draft = ""))
        assertFalse(idle.copy(pendingTools = listOf(tool)).canListenOnContinuousEnable(playing = false, draft = ""))
        assertFalse(idle.copy(awaitingScreenDecision = true).canListenOnContinuousEnable(playing = false, draft = ""))
    }

    @Test
    fun pendingApprovalBlocksAutoListenIncludingContinuousWake() = runTest {
        val tool = UIMessagePart.Tool("tool", "lookup", "{}", approvalState = ToolApprovalState.Pending)
        for (continuous in listOf(false, true)) {
            val rig = Rig(backgroundScope, prefs = VoicePrefs().apply { this.continuous = continuous })
            rig.chat.value = GeminiAssistantUiState(pendingTools = listOf(tool))
            rig.driver.onShow(false)
            runCurrent()
            val state = rig.driver.state.value
            assertEquals(continuous, state.continuousVoiceEnabled)
            assertEquals(listOf(tool), state.pendingTools)
            assertEquals(0, rig.recordings)
            assertEquals(AssistantVoicePhase.IDLE, state.voicePhase)
            assertFalse(rig.driver.requestInitialTypingFocus.value)
        }
    }

    @Test
    fun approvalArrivingWhileWakePreferenceLoadsBlocksAutoListen() = runTest {
        val decision = CompletableDeferred<Boolean>()
        val rig = Rig(backgroundScope, shouldAutoListenOnWake = { decision.await() })
        rig.driver.onShow(false)
        runCurrent()
        val tool = UIMessagePart.Tool("tool", "lookup", "{}", approvalState = ToolApprovalState.Pending)
        rig.chat.value = GeminiAssistantUiState(pendingTools = listOf(tool))
        decision.complete(true)
        runCurrent()
        assertEquals(listOf(tool), rig.driver.state.value.pendingTools)
        assertEquals(0, rig.recordings)
    }

    @Test
    fun screenDecisionBlocksContinuousWakeBeforeAndDuringPreferenceLoad() = runTest {
        val autoListen = CompletableDeferred<Boolean>()
        var preferenceReads = 0
        val rig = Rig(
            backgroundScope,
            shouldAutoListenOnWake = {
                preferenceReads++
                autoListen.await()
            },
            prefs = VoicePrefs().apply { continuous = true },
        )
        val driver = rig.driver
        driver.onShow(false)
        runCurrent()
        assertEquals(1, preferenceReads)

        // Request the screen without an active voice turn so generating cannot mask the decision.
        rig.screenshotError = SecurityException()
        driver.captureScreen(false)
        backgroundScope.launch { rig.screenForTurn() }
        advanceTimeBy(61)
        runCurrent()
        assertTrue(driver.state.value.continuousVoiceEnabled)
        assertTrue(driver.state.value.awaitingScreenDecision)
        assertFalse(driver.state.value.generating)
        autoListen.complete(true)
        runCurrent()
        assertEquals(0, rig.recordings)

        driver.onShow(false)
        runCurrent()
        assertEquals(1, preferenceReads)
        assertEquals(0, rig.recordings)
        assertTrue(driver.state.value.awaitingScreenDecision)
        driver.sendTextOnly()
    }

    @Test
    fun voiceWakeStartsListeningWithoutRequestingTypingFocus() = runTest {
        val rig = Rig(backgroundScope, shouldAutoListenOnWake = { true })
        rig.driver.onShow(false)
        runCurrent()
        assertEquals(1, rig.recordings)
        assertEquals(AssistantVoicePhase.LISTENING, rig.driver.state.value.voicePhase)
        assertFalse(rig.driver.requestInitialTypingFocus.value)
    }

    @Test
    fun typingWakeSkipsMicrophoneEvenWithoutPermissionAndAllowsManualListening() = runTest {
        val rig = Rig(backgroundScope, shouldAutoListenOnWake = { false })
        rig.permission = false
        rig.driver.onShow(false)
        runCurrent()
        assertEquals(0, rig.recordings)
        assertFalse(rig.driver.state.value.microphoneRequired)
        assertEquals(AssistantVoicePhase.IDLE, rig.driver.state.value.voicePhase)
        assertNull(rig.driver.state.value.error)
        assertTrue(rig.driver.requestInitialTypingFocus.value)
        rig.driver.cancelListening() // Text field gained focus.
        assertFalse(rig.driver.requestInitialTypingFocus.value)
        rig.permission = true
        rig.driver.listen()
        runCurrent()
        assertEquals(1, rig.recordings)
        assertEquals(AssistantVoicePhase.LISTENING, rig.driver.state.value.voicePhase)
    }

    @Test
    fun typingWakeDoesNotFocusFromKeyguardOrDuringGeneration() = runTest {
        for (keyguard in listOf(true, false)) {
            val rig = Rig(backgroundScope, shouldAutoListenOnWake = { false })
            if (!keyguard) rig.chat.value = GeminiAssistantUiState(phase = AssistantPhase.STREAMING)
            rig.driver.onShow(keyguard)
            runCurrent()
            assertFalse(rig.driver.requestInitialTypingFocus.value)
            assertEquals(0, rig.recordings)
            assertEquals(AssistantVoicePhase.IDLE, rig.driver.state.value.voicePhase)
        }
    }

    @Test
    fun manualMicSupersedesPendingTypingWake() = runTest {
        val decision = CompletableDeferred<Boolean>()
        val rig = Rig(backgroundScope, shouldAutoListenOnWake = { decision.await() })
        rig.driver.onShow(false)
        runCurrent()
        rig.driver.listen()
        decision.complete(false)
        runCurrent()
        assertEquals(1, rig.recordings)
        assertFalse(rig.driver.requestInitialTypingFocus.value)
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
        assertEquals(0, rig.recordings)
        assertEquals(AssistantPhase.STREAMING, driver.state.value.phase)
        driver.listen()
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
        assertEquals(1, rig.cancels)
        rig.completion!!.complete("too late")
        runCurrent()
        assertTrue(rig.spoken.isEmpty())
        assertEquals(AssistantPhase.IDLE, driver.state.value.phase)
    }

    @Test
    fun anotherTurnsFailureIsShownWithoutItsReply() = runTest {
        val rig = Rig(backgroundScope)
        rig.completion = CompletableDeferred()
        rig.driver.listen()
        runCurrent()
        rig.finish("mine")
        runCurrent()
        rig.chat.value = GeminiAssistantUiState(
            userMessageId = Uuid.random(), reply = listOf(UIMessagePart.Text("other")), error = "failed",
        )
        runCurrent()
        assertEquals("failed", rig.driver.state.value.error)
        assertTrue(rig.driver.state.value.reply.isEmpty())
    }

    @Test
    fun readingTheOwnReplyStaysVisibleWhenAnotherTurnStarts() = runTest {
        val rig = Rig(backgroundScope)
        rig.response = "answer"
        rig.driver.setTtsEnabled(true)
        rig.driver.listen()
        runCurrent()
        rig.finish("mine")
        runCurrent()
        assertEquals(listOf("answer"), rig.spoken)
        rig.chat.value = GeminiAssistantUiState(phase = AssistantPhase.THINKING, userMessageId = Uuid.random())
        runCurrent()
        assertEquals(AssistantPhase.SPEAKING, rig.driver.state.value.phase)
    }

    @Test
    fun compressionCheckpointsDoNotReplaceTheSubmittedUserDuringOrAfterStreaming() = runTest {
        val rig = Rig(backgroundScope)
        val completion = CompletableDeferred<String?>()
        rig.completion = completion
        rig.driver.send("mine") {}
        runCurrent()
        val user = UIMessage.user("mine").copy(id = rig.id)
        val reply = UIMessage.assistant("part")
        val checkpoint = UIMessage.user("checkpoint").copy(isContextCheckpoint = true)
        val conversation = Conversation.ofId(Uuid.random()).updateCurrentMessages(listOf(user, reply, checkpoint))
        rig.chat.value = conversation.assistantState(reply.id, generating = true)
        runCurrent()
        assertEquals(reply.parts, rig.driver.state.value.reply)
        assertEquals(AssistantPhase.STREAMING, rig.driver.state.value.phase)
        rig.chat.value = conversation.assistantState(null, generating = true)
        runCurrent()
        assertEquals(reply.parts, rig.driver.state.value.reply)
        val rest = UIMessage.assistant("two")
        val finished = conversation.updateCurrentMessages(
            conversation.currentMessages + rest + checkpoint.copy(id = Uuid.random()),
        )
        rig.chat.value = finished.assistantState(rest.id, generating = false)
        completion.complete("part two")
        runCurrent()
        assertEquals(user.id, rig.driver.state.value.userMessageId)
        assertEquals(reply.parts + rest.parts, rig.driver.state.value.reply)
        assertEquals(AssistantPhase.IDLE, rig.driver.state.value.phase)
    }

    // Exercise ChatService's production dispatch/approval functions with a real inbox and job slot.
    // Only the Android launcher, persistence and model stream are substituted.
    private class ApprovalTurn(scope: CoroutineScope) {
        private val initial = Conversation.ofId(Uuid.random())
        val session = ConversationSession(initial.id, initial, scope, FakeConversationStore(), {})
        var foreground = true
        val globalPlayback = MutableSharedFlow<Uuid>(replay = 1)
        val result = CompletableDeferred<TurnResult>()
        lateinit var handle: VoiceTurnHandle
        private val tool = UIMessagePart.Tool("tool", "lookup", "{}", approvalState = ToolApprovalState.Pending)
        private val reply = UIMessage.assistant("").copy(parts = listOf(tool))
        val rig = Rig(
            scope,
            conversation = combine(session.state, session.generationJob) { conversation, job ->
                conversation.assistantState(session.replyMessageId.value, job != null)
            },
            enqueue = { parts ->
                handle = session.enqueueVoiceTurn(parts)
                val queued = (session.inbox.takeNext() as InboxTurn.Message).message
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    session.initialize(load = { initial })
                    val user = UIMessage.user("question").copy(id = queued.id, parts = queued.parts)
                    session.update { it.updateCurrentMessages(listOf(user)) }
                    session.publishReply(coroutineContext.job, Uuid.random(), reply)
                    session.deliverTurnResult(
                        queued, TurnResult.Finished(AgentFinishReason.AwaitingApproval(setOf("tool"))), globalPlayback,
                    )
                }
                session.setJob(job, message = queued)
                handle
            },
            approval = { key, approved ->
                session.launchToolApproval(
                    key, if (approved) ToolApprovalState.Approved else ToolApprovalState.Denied("no"), globalPlayback,
                    appInForeground = { foreground },
                    hideFromFloatingOverlay = true,
                    createJob = { _, block -> scope.launch(start = CoroutineStart.LAZY) { block() } },
                    initialize = { check(session.isInitialized) },
                    continueTurn = {
                        updateReply("stream")
                        val outcome = result.await()
                        if (outcome is TurnResult.Finished) updateReply("final answer")
                        outcome
                    },
                    onFailure = { throw it },
                )
            },
            currentTask = { session.ordinaryTask },
            onCancel = { session.cancelFromAssistant {} },
            onLeave = { session.releaseAssistantOwnership() },
        )
        val driver get() = rig.driver

        private fun updateReply(text: String) {
            session.update { it.upsertMessage(it.messageNodes.last().id, UIMessage.assistant(text).copy(id = reply.id)) }
        }
    }

    private fun TestScope.pauseForApproval(): ApprovalTurn {
        val turn = ApprovalTurn(backgroundScope)
        turn.driver.onShow(false)
        runCurrent()
        turn.rig.finish("question")
        runCurrent()
        assertNull(turn.session.getJob())
        assertFalse(turn.handle.completion.isCompleted)
        assertEquals(turn.handle.turnId, turn.driver.state.value.userMessageId)
        assertTrue(turn.driver.state.value.awaitingToolApproval)
        assertNull(turn.driver.state.value.error)
        assertTrue(turn.globalPlayback.replayCache.isEmpty())
        return turn
    }

    private fun TestScope.approveAfterCompression(retainSuffix: Boolean): ApprovalTurn {
        val turn = pauseForApproval()
        val session = turn.session
        val compression = CompletableDeferred<Unit>()
        session.setJob(compression, activity = SessionActivity.Compressing)
        assertSame(turn.handle.completion, session.assistantTurn?.reply)
        assertTrue(turn.handle.completion.isActive)
        if (retainSuffix) {
            session.update { checkNotNull(it.insertContextCheckpoint(it.messageNodes.first().id, "summary")) }
            compression.complete(Unit)
        } else {
            compression.completeExceptionally(IllegalStateException("compression rejected"))
        }
        runCurrent()
        assertNull(session.getJob())
        assertSame(turn.handle.completion, session.assistantTurn?.reply)
        assertTrue(turn.handle.completion.isActive)
        assertTrue(turn.driver.state.value.awaitingToolApproval)
        turn.driver.setTtsEnabled(false)
        turn.driver.approve("tool", true)
        runCurrent()
        assertEquals(AssistantPhase.STREAMING, turn.driver.state.value.phase)
        assertSame(turn.handle.completion, session.assistantTurn?.reply)
        return turn
    }

    @Test
    fun dismissingQueuedApprovalLeavesManualCompressionRunning() = runTest {
        val turn = pauseForApproval()
        val session = turn.session
        val summary = CompletableDeferred<String>()
        val compression = backgroundScope.launch(start = CoroutineStart.LAZY) {
            val text = summary.await()
            session.update { checkNotNull(it.insertContextCheckpoint(it.messageNodes.first().id, text)) }
        }
        session.setJob(compression, activity = SessionActivity.Compressing)
        runCurrent()
        turn.driver.approve("tool", true)
        runCurrent()
        val approval = checkNotNull(session.getJob())
        assertTrue(approval !== compression && approval.isActive)
        assertTrue(turn.handle.completion.isActive)

        turn.driver.onClose()
        turn.driver.onHide()
        runCurrent()
        assertTrue(approval.isCancelled)
        assertTrue(turn.handle.completion.isCancelled)
        assertTrue(compression.isActive)
        assertSame(compression, session.getJob())
        assertEquals(SessionActivity.Compressing, session.activity.value)
        assertNull(session.assistantTurn)
        assertTrue(session.state.value.pendingToolCalls.isEmpty())

        summary.complete("summary")
        runCurrent()
        assertTrue(compression.isCompleted && !compression.isCancelled)
        assertTrue(session.state.value.currentMessages.any { it.isContextCheckpoint })
        assertNull(session.getJob())
        assertTrue(turn.globalPlayback.replayCache.isEmpty())
    }

    @Test
    fun retainedApprovalAfterCompressionKeepsMutedPlaybackLocal() = runTest {
        val turn = approveAfterCompression(retainSuffix = true)
        turn.result.complete(TurnResult.Finished(AgentFinishReason.Completed))
        runCurrent()
        assertEquals("final answer", turn.handle.completion.await())
        assertTrue(turn.rig.spoken.isEmpty())
        assertTrue(turn.globalPlayback.replayCache.isEmpty())
    }

    @Test
    fun rejectedCompressionLeavesApprovalContinuationInterruptible() = runTest {
        val turn = approveAfterCompression(retainSuffix = false)
        val continuation = checkNotNull(turn.session.getJob())
        turn.driver.stopGeneration()
        runCurrent()
        assertTrue(continuation.isCancelled)
        assertTrue(turn.handle.completion.isCancelled)
        assertEquals(AssistantPhase.IDLE, turn.driver.state.value.phase)
        assertTrue(turn.globalPlayback.replayCache.isEmpty())
    }

    private suspend fun TestScope.removeApproval(transform: (Conversation) -> Conversation) {
        val turn = pauseForApproval()
        assertTrue(turn.session.inbox.state.value.items.isEmpty())
        assertEquals(AssistantPhase.THINKING, turn.driver.state.value.phase)
        turn.session.update(transform)
        assertTrue(turn.handle.completion.isCancelled)
        assertNull(turn.session.assistantTurn)
        turn.session.flush()
        runCurrent()
        assertNull(turn.session.getJob())
        assertEquals(AssistantVoicePhase.IDLE, turn.driver.state.value.voicePhase)
        assertEquals(AssistantPhase.IDLE, turn.driver.state.value.phase)
        assertTrue(turn.globalPlayback.replayCache.isEmpty())
    }

    @Test
    fun deletingPendingReplySettlesWakeWithoutAnotherTurn() = runTest {
        removeApproval { checkNotNull(it.deleteMessage(it.currentMessages.last().id)) }
    }

    @Test
    fun switchingAwayFromPendingReplySettlesWakeWithoutAnotherTurn() = runTest {
        removeApproval { conversation ->
            val node = conversation.messageNodes.last()
            val branches = node.copy(messages = node.messages + UIMessage.assistant("alternate"))
            conversation.copy(messageNodes = conversation.messageNodes.dropLast(1) + branches)
                .selectBranch(node.id, branches.messages.lastIndex)
        }
    }

    @Test
    fun ordinaryApprovalStillNotifiesChatPage() = runTest {
        val turn = ApprovalTurn(backgroundScope)
        val tool = UIMessagePart.Tool("tool", "lookup", "{}", approvalState = ToolApprovalState.Pending)
        val conversation = Conversation.ofId(turn.session.id).updateCurrentMessages(
            listOf(UIMessage.user("chat"), UIMessage.assistant("").copy(parts = listOf(tool))),
        )
        turn.session.initialize(load = { conversation })
        turn.driver.approve("tool", true)
        turn.result.complete(TurnResult.Finished(AgentFinishReason.Completed))
        runCurrent()
        assertEquals(listOf(turn.session.id), turn.globalPlayback.replayCache)
        assertTrue(turn.rig.spoken.isEmpty())
    }

    @Test
    fun approvedContinuationUsesOnlySessionPlaybackPolicy() = runTest {
        for (enabled in listOf(false, true)) {
            val turn = pauseForApproval()
            turn.driver.setTtsEnabled(enabled)
            turn.driver.approve("tool", true)
            runCurrent()
            assertEquals(AssistantPhase.STREAMING, turn.driver.state.value.phase)
            assertEquals(turn.handle.turnId, turn.session.assistantTurn?.id)
            assertFalse(turn.handle.completion.isCompleted)
            turn.result.complete(TurnResult.Finished(AgentFinishReason.Completed))
            runCurrent()
            assertEquals("final answer", turn.handle.completion.await())
            assertNull(turn.session.assistantTurn)
            assertEquals(if (enabled) listOf("final answer") else emptyList(), turn.rig.spoken)
            assertTrue(turn.globalPlayback.replayCache.isEmpty())
            turn.driver.onHide()
        }
    }

    @Test
    fun maximizingPreservesPendingApprovalAndChecksForegroundWhenChatResumesIt() = runTest {
        for (foreground in listOf(false, true)) {
            val turn = pauseForApproval()
            turn.driver.onHide()
            runCurrent()
            val session = turn.session
            assertNull(session.assistantTurn)
            assertNull(turn.handle.completion.await())
            assertEquals("tool", session.state.value.pendingToolCalls.single().toolCallId)
            turn.driver.approve("tool", true)
            runCurrent()
            turn.foreground = foreground
            val completed = TurnResult.Finished(AgentFinishReason.Completed)
            turn.result.complete(completed)
            runCurrent()
            assertEquals("final answer", session.state.value.currentMessages.last().toText())
            assertEquals(if (foreground) listOf(session.id) else emptyList(), turn.globalPlayback.replayCache)
            assertTrue(turn.rig.spoken.isEmpty())

            session.inbox.enqueue(listOf(UIMessagePart.Text("ordinary")))
            val ordinary = (session.inbox.takeNext() as InboxTurn.Message).message
            val job = CompletableDeferred<Unit>()
            session.setJob(job, message = ordinary)
            val done = MutableSharedFlow<Uuid>(replay = 1)
            session.deliverTurnResult(ordinary, completed, done) { false }
            job.complete(Unit)
            assertEquals(listOf(session.id), done.replayCache)
        }
    }

    @Test
    fun maximizingBeforeOrDuringApprovalStreamTransfersTheSameJobWithoutSpeaking() = runTest {
        for (alreadyStreaming in listOf(false, true)) {
            val turn = pauseForApproval()
            turn.driver.setTtsEnabled(true)
            turn.driver.approve("tool", true)
            if (alreadyStreaming) runCurrent()
            val job = checkNotNull(turn.session.getJob())
            assertNull(turn.session.backgroundTrackableJob.value)
            turn.driver.onHide()
            runCurrent()
            assertNull(turn.session.assistantTurn)
            assertTrue(job.isActive)
            assertSame(job, turn.session.backgroundTrackableJob.value)
            assertNull(turn.handle.completion.await())
            turn.result.complete(TurnResult.Finished(AgentFinishReason.Completed))
            runCurrent()
            assertTrue(job.isCompleted && !job.isCancelled)
            assertEquals(listOf(turn.session.id), turn.globalPlayback.replayCache)
            assertTrue(turn.rig.spoken.isEmpty())
        }
    }

    @Test
    fun backgroundingAfterMaximizeSilencesPlaybackWithoutCancellingApprovalStream() = runTest {
        val turn = pauseForApproval()
        turn.driver.approve("tool", true)
        runCurrent()
        val job = checkNotNull(turn.session.getJob())
        turn.driver.onHide()
        turn.foreground = false
        turn.result.complete(TurnResult.Finished(AgentFinishReason.Completed))
        runCurrent()
        assertTrue(job.isCompleted && !job.isCancelled)
        assertEquals("final answer", turn.session.state.value.currentMessages.last().toText())
        assertTrue(turn.globalPlayback.replayCache.isEmpty())
        assertTrue(turn.rig.spoken.isEmpty())
    }

    @Test
    fun ordinaryCloseStillCancelsOwnedStream() = runTest {
        val turn = pauseForApproval()
        turn.driver.approve("tool", true)
        runCurrent()
        val job = checkNotNull(turn.session.getJob())
        turn.driver.onClose()
        turn.driver.onHide()
        runCurrent()
        assertTrue(job.isCancelled)
        assertTrue(turn.handle.completion.isCancelled)
        assertTrue(turn.globalPlayback.replayCache.isEmpty())
    }

    @Test
    fun stopInterruptsTheOwnedApprovalContinuation() = runTest {
        val turn = pauseForApproval()
        turn.driver.approve("tool", true)
        runCurrent()
        val continuation = checkNotNull(turn.session.getJob())
        assertTrue(continuation.isActive)
        assertEquals(AssistantVoicePhase.THINKING_STREAMING, turn.driver.state.value.voicePhase)
        turn.driver.stopGeneration()
        runCurrent()
        assertTrue(continuation.isCancelled)
        assertTrue(turn.handle.completion.isCancelled)
        assertEquals(AssistantPhase.IDLE, turn.driver.state.value.phase)
        assertTrue(turn.globalPlayback.replayCache.isEmpty())
    }

    @Test
    fun stopOrCloseRevokesPendingApprovalAndIgnoresLateTap() = runTest {
        for (close in listOf(false, true)) {
            val turn = pauseForApproval()
            if (close) turn.driver.onClose() else turn.driver.stopGeneration()
            assertTrue(turn.handle.completion.isCancelled)
            // A tap can arrive before the overlay collects the updated conversation.
            turn.driver.approve("tool", true)
            turn.driver.approve("tool", false)
            assertNull(turn.session.getJob())
            runCurrent()
            assertTrue(turn.driver.state.value.pendingTools.isEmpty())
            assertNull(turn.session.getJob())
            assertTrue(turn.globalPlayback.replayCache.isEmpty())
        }
    }

    @Test
    fun denialContinuationReportsFailureWithoutSpeakingPartialText() = runTest {
        val turn = pauseForApproval()
        turn.driver.setTtsEnabled(true)
        turn.driver.approve("tool", false)
        runCurrent()
        assertEquals(turn.handle.turnId, turn.session.assistantTurn?.id)
        turn.result.complete(TurnResult.Failed(IllegalStateException("continuation failed")))
        runCurrent()
        assertEquals("continuation failed", turn.driver.state.value.error)
        assertEquals(AssistantVoicePhase.ERROR, turn.driver.state.value.voicePhase)
        assertTrue(turn.rig.spoken.isEmpty())
        assertTrue(turn.globalPlayback.replayCache.isEmpty())
    }

    @Test
    fun missingModelOnReplyUsesTheSelectedLocaleWithoutAChatTitle() = runTest {
        for ((directory, reason) in listOf("values" to "No chat model selected", "values-zh" to "未选择聊天模型")) {
            val strings = overlayTestStrings(directory)
            val rig = Rig(backgroundScope, strings = strings)
            val reply = CompletableDeferred<String?>()
            rig.completion = reply
            rig.driver.send("question") {}
            runCurrent()
            rig.chat.value = GeminiAssistantUiState(userMessageId = rig.id)
            reply.completeVoiceReply(TurnResult.Failed(IllegalStateException("No chat model selected"))) { "" }
            runCurrent()
            assertEquals(AssistantVoicePhase.ERROR, rig.driver.state.value.voicePhase)
            assertEquals(reason, rig.driver.state.value.error)
            rig.chat.value = GeminiAssistantUiState(userMessageId = Uuid.random(), error = "different turn")
            runCurrent()
            assertEquals(reason, rig.driver.state.value.error)
            val title = strings(R.string.error_title_generation)
            rig.chat.value = GeminiAssistantUiState(userMessageId = rig.id, error = title)
            runCurrent()
            assertEquals(title, rig.driver.state.value.error)
        }
    }

    @Test
    fun failedReplyKeepsMatchingLocalizedChatTitleEvenWhenCompletionArrivesLast() = runTest {
        for (directory in listOf("values", "values-zh")) {
            val strings = overlayTestStrings(directory)
            val title = strings(R.string.error_title_generation)
            for (raw in listOf("No chat model selected", "provider diagnostic")) {
                val rig = Rig(backgroundScope, strings = strings)
                val reply = CompletableDeferred<String?>()
                rig.completion = reply
                rig.driver.onShow(false)
                runCurrent()
                rig.finish("question")
                runCurrent()
                rig.chat.value = GeminiAssistantUiState(userMessageId = rig.id, error = title)
                runCurrent()
                assertEquals(title, rig.driver.state.value.error)
                reply.completeVoiceReply(TurnResult.Failed(IllegalStateException(raw))) { "" }
                runCurrent()
                assertEquals(AssistantVoicePhase.ERROR, rig.driver.state.value.voicePhase)
                assertEquals(title, rig.driver.state.value.error)
                assertTrue(rig.spoken.isEmpty())
            }
        }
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
        reply.completeVoiceReply(TurnResult.Failed(IllegalStateException("stream broke"))) { "incomplete" }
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
    fun admissionRejectionKeepsPreviewAndRollsBackOnlyNewSharedFiles() = runTest {
        val conversation = Conversation.ofId(Uuid.random())
        val session = ConversationSession(conversation.id, conversation, backgroundScope, FakeConversationStore(), {})
        session.inbox.enqueue(listOf(UIMessagePart.Text("queued")))
        session.inbox.pause()
        var rejectOnSend = false
        var checks = 0
        val rig = Rig(backgroundScope) {
            if (rejectOnSend && ++checks == 2) session.inbox.pause()
            session.checkVoiceAdmission { "blocked" }
        }
        val driver = rig.driver
        runCurrent()
        rig.screen.setSystemSource { byteArrayOf(1) }
        driver.captureScreen(false)
        runCurrent()
        driver.send("first") { error("not accepted") }
        runCurrent()
        assertEquals("file:///1.jpg", driver.state.value.attachedScreen?.thumbnailUri)
        assertTrue(rig.discarded.isEmpty())
        session.inbox.resume()
        rejectOnSend = true
        driver.send("race") { error("not accepted") }
        runCurrent()
        assertEquals("file:///1.jpg", driver.state.value.attachedScreen?.thumbnailUri)
        assertTrue(rig.sent.isEmpty())
        rejectOnSend = false
        session.inbox.resume()
        driver.send("retry") {}
        runCurrent()
        assertEquals(UIMessagePart.Image("file:///1.jpg"), rig.sent.single().first())
        assertNull(driver.state.value.attachedScreen)
        rig.share.beginSession(readFrame = { byteArrayOf(2) }) {}.publish(byteArrayOf(5))
        session.inbox.pause()
        driver.send("blocked") { error("not accepted") }
        runCurrent()
        assertEquals(listOf("file:///1.jpg"), rig.saved)
        session.inbox.resume()
        rejectOnSend = true
        checks = 0
        driver.send("race") { error("not accepted") }
        advanceTimeBy(40)
        runCurrent()
        assertEquals(listOf("file:///1.jpg", "file:///2.jpg"), rig.saved)
        assertEquals(listOf("file:///2.jpg"), rig.discarded)
        assertEquals(1, rig.sent.size)
        driver.onHide()
    }

    @Test
    fun failedRetakeAtEndpointRequiresExplicitChoiceBeforeSending() = runTest {
        for (action in listOf("retry", "existing", "text")) {
            val rig = Rig(backgroundScope)
            val driver = rig.driver
            driver.onShow(false)
            runCurrent()
            rig.screen.setSystemSource { byteArrayOf(1) }
            driver.captureScreen(false)
            runCurrent()
            val original = checkNotNull(driver.state.value.attachedScreen)
            rig.screenshotError = when (action) {
                "retry" -> SecurityException()
                "existing" -> IllegalStateException("Screenshot failed (code 6).")
                else -> IllegalStateException("unavailable")
            }
            driver.captureScreen(true)
            rig.finish("read this")
            runCurrent()
            assertEquals(ScreenCaptureStatus.CAPTURING, driver.state.value.captureStatus)
            advanceTimeBy(61)
            runCurrent()
            assertTrue(rig.sent.isEmpty())
            assertTrue(rig.discarded.isEmpty())
            assertEquals(original, driver.state.value.attachedScreen)
            assertTrue(driver.state.value.awaitingScreenDecision)
            val text = UIMessagePart.Text("read this")
            val expected = when (action) {
                "retry" -> {
                    rig.screenshotError = null
                    driver.captureScreen(true)
                    advanceTimeBy(61)
                    listOf(UIMessagePart.Image("file:///2.jpg"), text)
                }
                "existing" -> {
                    driver.sendExistingScreen()
                    listOf(original.payload.part, text)
                }
                else -> {
                    driver.sendTextOnly()
                    listOf(text)
                }
            }
            runCurrent()
            assertEquals(expected, rig.sent.single())
            assertFalse(driver.state.value.awaitingScreenDecision)
            assertEquals(ScreenCaptureStatus.IDLE, driver.state.value.captureStatus)
            assertNull(driver.state.value.attachedScreen)
            assertEquals(if (action == "existing") emptyList() else listOf("file:///1.jpg"), rig.discarded)
            driver.onHide()
        }
    }

    private fun TestScope.stalledSharedTurn(readFrame: () -> ByteArray? = { null }): Rig {
        val rig = Rig(backgroundScope)
        rig.share.beginSession(readFrame = {
            check(rig.hidden)
            readFrame()
        }) {}.publish(byteArrayOf(5))
        rig.driver.send("read this") {}
        advanceTimeBy(280)
        runCurrent()
        assertFalse(rig.hidden)
        assertTrue(rig.saved.isEmpty())
        assertTrue(rig.sent.isEmpty())
        assertTrue(rig.driver.state.value.awaitingScreenDecision)
        assertNull(rig.driver.state.value.attachedScreen)
        assertEquals("read this", rig.driver.state.value.transcript)
        return rig
    }

    @Test
    fun stalledSharedTurnRetriesWithOnlyTheFreshHiddenFrame() = runTest {
        var next: ByteArray? = null
        val rig = stalledSharedTurn { next }
        next = byteArrayOf(7)
        rig.driver.captureScreen(true)
        runCurrent()
        assertTrue(rig.hidden)
        advanceTimeBy(40)
        runCurrent()
        assertFalse(rig.hidden)
        assertFalse(rig.driver.state.value.awaitingScreenDecision)
        assertEquals(listOf("file:///7.jpg"), rig.saved)
        assertEquals(listOf(UIMessagePart.Image("file:///7.jpg"), UIMessagePart.Text("read this")), rig.sent.single())
        rig.driver.onHide()
    }

    @Test
    fun stalledSharedTurnSendsOnlyTextOnExplicitChoiceAndKeepsSharing() = runTest {
        val rig = stalledSharedTurn()
        rig.driver.sendTextOnly()
        runCurrent()
        assertEquals(listOf(UIMessagePart.Text("read this")), rig.sent.single())
        assertTrue(rig.saved.isEmpty())
        assertFalse(rig.driver.state.value.awaitingScreenDecision)
        assertTrue(rig.driver.state.value.isSharing)
        rig.driver.onHide()
    }

    @Test
    fun existingWithoutAnAttachmentRetriesAndEmptyFramesStillRequireAChoice() = runTest {
        val rig = stalledSharedTurn { byteArrayOf() }
        rig.driver.sendExistingScreen()
        runCurrent()
        assertTrue(rig.hidden)
        advanceTimeBy(280)
        runCurrent()
        assertFalse(rig.hidden)
        assertTrue(rig.driver.state.value.awaitingScreenDecision)
        rig.driver.setSharing(false)
        rig.driver.captureScreen(true)
        runCurrent()
        assertTrue(rig.driver.state.value.awaitingScreenDecision)
        rig.driver.stopGeneration()
        runCurrent()
        assertFalse(rig.driver.state.value.awaitingScreenDecision)
        assertTrue(rig.saved.isEmpty())
        assertTrue(rig.sent.isEmpty())
        rig.driver.onHide()
    }

    private fun TestScope.stopSharingDuringRetry(): Rig {
        val rig = stalledSharedTurn { null }
        rig.driver.captureScreen(true)
        runCurrent()
        assertTrue(rig.hidden)
        advanceTimeBy(80)
        rig.driver.setSharing(false)
        advanceTimeBy(16) // Let the suspended reader observe the stop on its next poll.
        runCurrent()
        assertFalse(rig.hidden)
        assertTrue(rig.saved.isEmpty())
        assertTrue("Unexpected send: ${rig.sent}", rig.sent.isEmpty())
        assertTrue(rig.driver.state.value.awaitingScreenDecision)
        return rig
    }

    @Test
    fun sharingStoppedDuringRetryRequiresAFreshFrameAfterRestart() = runTest {
        val rig = stopSharingDuringRetry()
        rig.driver.captureScreen(true)
        runCurrent()
        assertTrue(rig.driver.state.value.awaitingScreenDecision)
        assertTrue(rig.sent.isEmpty())

        val session = rig.share.beginSession(readFrame = {
            check(rig.hidden)
            byteArrayOf(1)
        }) {}
        rig.driver.captureScreen(true)
        runCurrent()
        assertFalse(rig.hidden)
        assertTrue(rig.sent.isEmpty())
        session.publish(byteArrayOf(9))
        advanceTimeBy(40)
        runCurrent()
        assertFalse(rig.hidden)
        assertFalse(rig.driver.state.value.awaitingScreenDecision)
        assertEquals(listOf("file:///1.jpg"), rig.saved)
        assertEquals(listOf(UIMessagePart.Image("file:///1.jpg"), UIMessagePart.Text("read this")), rig.sent.single())
        rig.driver.onHide()
    }

    @Test
    fun sharingStoppedDuringRetrySendsTextOnlyOnExplicitChoice() = runTest {
        val rig = stopSharingDuringRetry()
        rig.driver.sendTextOnly()
        runCurrent()
        assertFalse(rig.driver.state.value.awaitingScreenDecision)
        assertTrue(rig.saved.isEmpty())
        assertEquals(listOf(UIMessagePart.Text("read this")), rig.sent.single())
        rig.driver.onHide()
    }

    @Test
    fun missingFirstSharedFrameStillReportsConsentStartupTimeout() = runTest {
        val rig = Rig(backgroundScope)
        rig.share.beginSession(readFrame = { error("still waiting for the first preview") }) {}
        rig.driver.send("read this") {}
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals("frame timeout", rig.driver.state.value.error)
        assertFalse(rig.driver.state.value.awaitingScreenDecision)
        assertTrue(rig.saved.isEmpty())
        assertTrue(rig.sent.isEmpty())
        rig.driver.onHide()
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
        var cleanFrame = 3
        val session = checkNotNull(AssistantShareConsent.take(rig.consent)).beginSession(
            readFrame = {
                check(rig.hidden)
                byteArrayOf(cleanFrame.toByte())
            },
            release = { rig.released = true },
        )
        runCurrent()
        assertTrue(driver.state.value.isSharing)
        var accepted = false
        driver.send("文字") { accepted = true }
        runCurrent()
        assertFalse(accepted)
        session.publish(byteArrayOf(8))
        runCurrent()
        assertTrue(rig.hidden)
        advanceTimeBy(41)
        assertFalse(rig.hidden)
        assertTrue(accepted)
        assertEquals(listOf(UIMessagePart.Image("file:///3.jpg"), UIMessagePart.Text("文字")), rig.sent.last())
        driver.listen()
        runCurrent()
        cleanFrame = 4
        val latest = byteArrayOf(9)
        session.publish(latest)
        driver.setTtsEnabled(true)
        rig.response = "回复"
        rig.finish("再看")
        runCurrent()
        assertTrue(rig.hidden)
        advanceTimeBy(41)
        assertFalse(rig.hidden)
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

    @Test
    fun streamingInputCancelsPartialAndFinalizingSpeechBeforeLateFinal() = runTest {
        for (finalizing in listOf(false, true)) {
            val rig = Rig(backgroundScope)
            rig.chat.value = GeminiAssistantUiState(phase = AssistantPhase.STREAMING)
            runCurrent()
            rig.driver.onShow(false)
            runCurrent()
            assertEquals(0, rig.recordings)
            rig.driver.listen()
            runCurrent()
            rig.state.value = rig.state.value.copy(transcript = "partial")
            runCurrent()
            assertTrue(rig.driver.state.value.listening)
            assertEquals("partial", rig.driver.state.value.partialTranscript)
            if (finalizing) {
                rig.driver.listen()
                runCurrent()
                assertEquals(AssistantVoicePhase.FINALIZING_ASR, rig.driver.state.value.voicePhase)
            }
            rig.driver.cancelListening()
            rig.finish("late")
            runCurrent()
            assertEquals(1, rig.disposed)
            assertTrue(rig.sent.isEmpty())
            assertEquals(AssistantPhase.STREAMING, rig.driver.state.value.phase)
            assertEquals(AssistantVoicePhase.IDLE, rig.driver.state.value.voicePhase)
        }
    }

    @Test
    fun typingWhileConnectingOnABusyConversationIgnoresALateFinal() = runTest {
        val rig = Rig(backgroundScope)
        rig.startStatus = ASRStatus.Connecting
        rig.chat.value = GeminiAssistantUiState(phase = AssistantPhase.STREAMING)
        rig.driver.onShow(false)
        runCurrent()
        rig.driver.listen()
        runCurrent()
        assertEquals(AssistantVoicePhase.CONNECTING, rig.driver.state.value.voicePhase)
        assertTrue(rig.driver.state.value.voiceBusy)
        rig.driver.cancelListening()
        rig.finish("late")
        runCurrent()
        assertEquals(1, rig.disposed)
        assertTrue(rig.sent.isEmpty())
        assertTrue(rig.driver.state.value.generating)
        assertFalse(rig.driver.state.value.voiceBusy)
    }

    @Test
    fun nonNullAdapterFailureUsesTheHostStringResolver() = runTest {
        val rig = Rig(backgroundScope)
        rig.chat.value = GeminiAssistantUiState(
            phase = AssistantPhase.STREAMING, userMessageId = rig.id, error = "earlier generation failed",
        )
        rig.driver.onShow(false)
        runCurrent()
        rig.driver.listen()
        runCurrent()
        rig.state.value = ASRState(status = ASRStatus.Error, errorMessage = "Failed to initialize ASR session")
        runCurrent()
        assertEquals(AssistantVoicePhase.ERROR, rig.driver.state.value.voicePhase)
        assertEquals(listOf("Failed to initialize ASR session"), rig.asrFailures)
        assertEquals("resource:${R.string.assistant_wake_asr_start_failed}", rig.driver.state.value.error)
        assertTrue(rig.sent.isEmpty())
    }

    @Test
    fun deniedScreenConsentUsesTheHostStringResolver() = runTest {
        val rig = Rig(backgroundScope)
        rig.driver.setSharing(true)
        AssistantShareConsent.reject(checkNotNull(rig.consent), R.string.assistant_wake_share_denied)
        runCurrent()
        assertEquals("resource:${R.string.assistant_wake_share_denied}", rig.driver.state.value.error)
        assertFalse(rig.driver.state.value.isSharing)
    }

    /** 放大到一半时按 Home、锁屏或再按电源键，以及放大之后再唤起，都会在同一个对话上再走一次离开或关闭 */
    @Test
    fun aTurnHandedOverIsNeverTakenBackByALaterWake() = runTest {
        for (foreground in listOf(false, true)) {
            val turn = pauseForApproval()
            val session = turn.session
            turn.driver.approve("tool", true)
            runCurrent()
            val job = checkNotNull(session.getJob())
            val token = WakeSessionToken().apply { openingFullChat = true }
            // 窗口提前收起时先收掉令牌，放大动画和看门狗随后才到
            token.openingFullChat = false
            turn.driver.onHide()
            assertFalse(token.consumeOpenChat(token))
            assertSame(job, session.backgroundTrackableJob.value)

            val next = Rig(
                backgroundScope,
                currentTask = { session.ordinaryTask },
                onCancel = { session.cancelFromAssistant { error("nothing is queued") } },
                onLeave = { session.releaseAssistantOwnership() },
            )
            next.driver.onHide()
            next.driver.onClose()
            next.driver.onHide()
            assertTrue(job.isActive)
            assertSame(job, session.backgroundTrackableJob.value)
            turn.foreground = foreground
            turn.result.complete(TurnResult.Finished(AgentFinishReason.Completed))
            runCurrent()
            assertEquals("final answer", session.state.value.currentMessages.last().toText())
            assertEquals(if (foreground) listOf(session.id) else emptyList(), turn.globalPlayback.replayCache)
        }
    }

    @Test
    fun stopInALaterWakeReachesTheTurnHandedOver() = runTest {
        val turn = pauseForApproval()
        turn.driver.approve("tool", true)
        runCurrent()
        turn.driver.onHide()
        val next = Rig(
            backgroundScope,
            currentTask = { turn.session.ordinaryTask },
            onCancel = { turn.session.cancelFromAssistant { error("nothing is queued") } },
        )
        next.driver.stopGeneration()
        assertEquals(1, next.conversationStops)
    }

    @Test
    fun leavingBeforeSendingDropsTheInput() = runTest {
        val listening = Rig(backgroundScope)
        listening.driver.onShow(false)
        runCurrent()
        assertEquals(1, listening.recordings)
        listening.driver.onHide()
        listening.finish("late")
        runCurrent()
        assertTrue(listening.sent.isEmpty())
        assertEquals(1, listening.disposed)

        val choosing = stalledSharedTurn()
        choosing.driver.onHide()
        choosing.driver.sendTextOnly()
        runCurrent()
        assertTrue(choosing.sent.isEmpty())
    }

    @Test
    fun stopLeavesACompressionAloneWhileTheAssistantHasItsOwnInput() = runTest {
        var hasOwnTurn = true
        val rig = Rig(backgroundScope, currentTask = { SessionActivity.Compressing }, onCancel = { hasOwnTurn })
        rig.driver.stopGeneration()
        assertEquals(0, rig.conversationStops)

        // 截图还没决定，输入没有发出去，会话里还没有自己的回合
        hasOwnTurn = false
        rig.screenshotError = IllegalStateException("unavailable")
        rig.driver.captureScreen(false)
        rig.driver.send("mine") {}
        advanceTimeBy(61)
        runCurrent()
        assertTrue(rig.driver.state.value.awaitingScreenDecision)
        rig.driver.stopGeneration()
        assertEquals(0, rig.conversationStops)
        assertTrue(rig.sent.isEmpty())

        rig.driver.stopGeneration()
        assertEquals(1, rig.conversationStops)
    }

    @Test
    fun stopNeverReachesATaskThatStartsAfterItsOwnInputIsWithdrawn() = runTest {
        var task: SessionActivity? = null
        val rig = Rig(backgroundScope, currentTask = { task }, onCancel = {
            task = SessionActivity.Generating
            true
        })
        rig.driver.stopGeneration()
        assertEquals(1, rig.cancels)
        assertEquals(0, rig.conversationStops)
    }

    @Test
    fun stopReachesATaskStartedBeforeTheWake() = runTest {
        var task: SessionActivity? = SessionActivity.Generating
        val rig = Rig(backgroundScope, currentTask = { task })
        rig.completion = CompletableDeferred()
        rig.driver.stopGeneration()
        assertEquals(1, rig.conversationStops)

        rig.driver.send("mine") {}
        runCurrent()
        rig.driver.stopGeneration()
        assertEquals(2, rig.cancels)
        assertEquals(2, rig.conversationStops)

        rig.driver.setTtsEnabled(true)
        rig.completion = CompletableDeferred("answer")
        rig.driver.listen()
        runCurrent()
        rig.finish("mine")
        runCurrent()
        assertEquals(listOf("answer"), rig.spoken)
        rig.driver.stopGeneration()
        runCurrent()
        assertTrue(rig.stoppedTts)
        assertEquals(2, rig.cancels)
        assertEquals(2, rig.conversationStops)

        task = null
        rig.driver.stopGeneration()
        assertEquals(2, rig.conversationStops)
    }

    @Test
    fun stopWithdrawsOnlyTheOwnTurnWhileItWaitsForCompression() = runTest {
        val turn = pauseForApproval()
        val compression = CompletableDeferred<Unit>()
        turn.session.setJob(compression, activity = SessionActivity.Compressing)
        turn.driver.stopGeneration()
        runCurrent()
        assertTrue(turn.handle.completion.isCancelled)
        assertTrue(compression.isActive)
        assertEquals(0, turn.rig.conversationStops)
        turn.driver.stopGeneration()
        assertEquals(1, turn.rig.conversationStops)
    }

    private enum class EarlierStop { APPROVAL, FAILURE }

    /** 前面的普通任务停下来后，排在后面的助手回合先收到失败，消息还留在队列里 */
    private inner class BlockedTurn(private val test: TestScope, private val stop: EarlierStop) {
        private val earlierTool = UIMessagePart.Tool("earlier", "lookup", "{}", approvalState = ToolApprovalState.Pending)
        private val initial = Conversation.ofId(Uuid.random()).updateCurrentMessages(listOf(UIMessage.user("earlier")))
        val session = ConversationSession(initial.id, initial, test.backgroundScope, FakeConversationStore(), {})
        val generationDone = MutableSharedFlow<Uuid>(replay = 1)
        val result = CompletableDeferred<TurnResult>()
        val rig = Rig(
            test.backgroundScope,
            conversation = combine(session.state, session.generationJob) { conversation, job ->
                conversation.assistantState(session.replyMessageId.value, job != null)
            },
            approval = { toolCallId, _ ->
                session.tryUpdate { it.withToolApproval(toolCallId, ToolApprovalState.Approved) }
                session.setJob(CompletableDeferred<Unit>())
            },
            enqueue = { parts -> session.enqueueVoiceTurn(parts) },
            currentTask = { session.ordinaryTask },
            onCancel = { session.cancelFromAssistant {} },
            onLeave = { session.releaseAssistantOwnership() },
        )
        val queue get() = session.inbox.state.value.messages

        suspend fun block() {
            session.initialize(load = { initial })
            val earlier = CompletableDeferred<Unit>()
            session.setJob(earlier)
            test.runCurrent()
            rig.driver.listen()
            test.runCurrent()
            rig.finish("later")
            test.runCurrent()
            assertTrue(queue.single().assistantOwned)
            when (stop) {
                EarlierStop.APPROVAL -> {
                    val reply = UIMessage.assistant("").copy(parts = listOf(earlierTool))
                    session.update { it.updateCurrentMessages(it.currentMessages + reply) }
                    session.inbox.failReplyWaiters("approval")
                }
                EarlierStop.FAILURE -> session.inbox.pause()
            }
            earlier.complete(Unit)
            test.runCurrent()
            assertEquals(AssistantVoicePhase.ERROR, rig.driver.state.value.voicePhase)
            assertEquals(1, queue.size)
        }

        /** 前面的任务处理好之后，排队的回合开始运行 */
        fun dispatch(): Job {
            session.tryUpdate { it.withToolApproval("earlier", ToolApprovalState.Approved) }
            session.inbox.resume()
            val queued = (session.inbox.takeNext() as InboxTurn.Message).message
            val job = test.backgroundScope.launch(start = CoroutineStart.LAZY) {
                val user = UIMessage.user("later").copy(id = queued.id)
                session.update { it.updateCurrentMessages(it.currentMessages + user) }
                val nodeId = Uuid.random()
                val tool = UIMessagePart.Tool("later", "lookup", "{}", approvalState = ToolApprovalState.Pending)
                val outcome = result.await()
                val waiting = outcome is TurnResult.Finished && outcome.reason is AgentFinishReason.AwaitingApproval
                val reply = UIMessage.assistant("answer").let { if (waiting) it.copy(parts = listOf(tool)) else it }
                session.publishReply(coroutineContext.job, nodeId, reply)
                session.deliverTurnResult(queued, outcome, generationDone) { true }
            }
            session.setJob(job, message = queued)
            // 点一下输入框，错误提示消失后才会显示停止按钮
            rig.driver.cancelListening()
            test.runCurrent()
            assertTrue(rig.driver.state.value.generating)
            return job
        }
    }

    @Test
    fun anEarlierQuestionStaysVisibleWhileTheNextInputIsQueued() = runTest {
        val turn = BlockedTurn(this, EarlierStop.APPROVAL)
        turn.block()
        assertEquals("earlier", turn.rig.driver.state.value.pendingTools.single().toolCallId)
        assertTrue(turn.rig.driver.state.value.reply.isEmpty())
    }

    @Test
    fun approvingAnEarlierQuestionShowsItsProgress() = runTest {
        val turn = BlockedTurn(this, EarlierStop.APPROVAL)
        turn.block()
        turn.rig.driver.approve("earlier", true)
        runCurrent()
        val state = turn.rig.driver.state.value
        assertEquals(AssistantPhase.THINKING, state.phase)
        assertNull(state.error)
        assertTrue(state.pendingTools.isEmpty())
        assertTrue(state.reply.isEmpty())
    }

    @Test
    fun closingWithdrawsQueuedInputWhoseWaiterAlreadyFailed() = runTest {
        for (stop in EarlierStop.entries) {
            val turn = BlockedTurn(this, stop)
            turn.block()
            turn.rig.driver.onClose()
            turn.rig.driver.onHide()
            assertTrue(stop.name, turn.queue.isEmpty())
            assertEquals(stop == EarlierStop.APPROVAL, turn.session.state.value.pendingToolCalls.isNotEmpty())
        }
    }

    @Test
    fun stoppingWithdrawsQueuedInputWhoseWaiterAlreadyFailed() = runTest {
        for (stop in EarlierStop.entries) {
            val turn = BlockedTurn(this, stop)
            turn.block()
            turn.rig.driver.stopGeneration()
            assertTrue(stop.name, turn.queue.isEmpty())
            assertEquals(stop == EarlierStop.APPROVAL, turn.session.state.value.pendingToolCalls.isNotEmpty())
            assertEquals(0, turn.rig.conversationStops)
        }
    }

    @Test
    fun leavingKeepsQueuedInputWhoseWaiterAlreadyFailed() = runTest {
        for (stop in EarlierStop.entries) {
            val turn = BlockedTurn(this, stop)
            turn.block()
            turn.rig.driver.onHide()
            val message = turn.queue.single()
            assertFalse(stop.name, message.assistantOwned)
            assertNull(stop.name, message.reply)
        }
    }

    @Test
    fun stopReachesTheOwnTurnWhoseWaiterFailedBeforeItRan() = runTest {
        for (stop in EarlierStop.entries) {
            val turn = BlockedTurn(this, stop)
            turn.block()
            val job = turn.dispatch()
            turn.rig.driver.stopGeneration()
            runCurrent()
            assertTrue(stop.name, job.isCancelled)
            assertNull(turn.session.getJob())
            assertEquals(0, turn.rig.conversationStops)
        }
    }

    @Test
    fun leavingReleasesTheOwnTurnWhoseWaiterFailedBeforeItRan() = runTest {
        for (stop in EarlierStop.entries) {
            val turn = BlockedTurn(this, stop)
            turn.block()
            val job = turn.dispatch()
            turn.rig.driver.onHide()
            assertSame(job, turn.session.backgroundTrackableJob.value)
            turn.result.complete(TurnResult.Finished(AgentFinishReason.Completed))
            runCurrent()
            assertEquals("answer", turn.session.state.value.currentMessages.last().toText())
            assertEquals(stop.name, listOf(turn.session.id), turn.generationDone.replayCache)
        }
    }

    @Test
    fun closingRevokesAQuestionOfTheOwnTurnWhoseWaiterFailedBeforeItRan() = runTest {
        val turn = BlockedTurn(this, EarlierStop.FAILURE)
        turn.block()
        turn.dispatch()
        turn.result.complete(TurnResult.Finished(AgentFinishReason.AwaitingApproval(setOf("later"))))
        runCurrent()
        assertNull(turn.session.getJob())
        assertEquals("later", turn.session.state.value.pendingToolCalls.single().toolCallId)
        turn.rig.driver.onClose()
        turn.rig.driver.onHide()
        assertTrue(turn.session.state.value.pendingToolCalls.isEmpty())
        assertNull(turn.session.assistantTurn)
    }
}
