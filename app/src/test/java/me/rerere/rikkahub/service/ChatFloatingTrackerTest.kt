package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.companion.CompanionDanmakuPermissionActivity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.phoneuse.PhoneUseManager
import me.rerere.rikkahub.service.ChatFloatingTracker.Action
import me.rerere.rikkahub.service.ChatFloatingTracker.TrackingState
import me.rerere.rikkahub.ui.floating.FloatingDictationActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ChatFloatingTrackerTest {
    private val a = Uuid.random()
    private val b = Uuid.random()
    private val jobA = a to Any()
    private val jobB = b to Any()

    private fun reduce(vararg actions: Action): TrackingState =
        actions.fold(TrackingState()) { state, action -> state.reduce(action) }

    @Test
    fun `dictation and permission activities cannot dismiss the panel but the main app can`() {
        val events = mutableListOf<Boolean>()
        val visibility = FloatingUiLifecycle { events.add(it) }
        val route = RouteActivity::class.java
        visibility.update(route, true)
        visibility.update(route, false)
        visibility.update(FloatingDictationActivity::class.java, true)
        visibility.update(CompanionDanmakuPermissionActivity::class.java, true)
        visibility.update(CompanionDanmakuPermissionActivity::class.java, false)
        assertEquals(listOf(true, false), events)
        visibility.update(route, true)
        visibility.update(FloatingDictationActivity::class.java, false)
        visibility.update(route, true)
        visibility.update(route, false)
        assertEquals(listOf(true, false, true), events)
        visibility.update(route, false)
        assertEquals(listOf(true, false, true, false), events)
    }

    @Test
    fun `conversation already generating when going to background becomes the target`() {
        val state = reduce(Action.JobsChanged(mapOf(jobA)))
        assertEquals(FloatingChatWindow(a, expanded = false), state.window)
    }

    @Test
    fun `target stays after its generation finishes so the user can reply`() {
        val state = reduce(Action.JobsChanged(mapOf(jobA)), Action.JobsChanged(emptyMap()))
        assertEquals(a, state.window?.conversationId)
    }

    @Test
    fun `newly started conversation replaces the target`() {
        val state = reduce(Action.JobsChanged(mapOf(jobA)), Action.JobsChanged(mapOf(jobA, jobB)))
        assertEquals(b, state.window?.conversationId)
    }

    @Test
    fun `dismissed conversation does not come back until a generation starts`() {
        val dismissed = reduce(Action.JobsChanged(mapOf(jobA, jobB)), Action.Dismiss)
        assertNull(dismissed.window)
        // 只是别的会话结束了，不算开始新的生成
        assertNull(dismissed.reduce(Action.JobsChanged(mapOf(jobA))).window)
        // 回复推进后重新开始生成
        val restarted = dismissed.reduce(Action.JobsChanged(emptyMap())).reduce(Action.JobsChanged(mapOf(jobA)))
        assertEquals(a, restarted.window?.conversationId)
    }

    @Test
    fun `expand focus requires a target and resets on collapse or dismiss`() {
        val request = Action.ExpandFocus(42L)
        val empty = reduce(request)
        assertNull(empty.window)
        assertEquals(0L, empty.focusRequestId)
        assertEquals(FloatingChatWindow(a, false), empty.reduce(Action.JobsChanged(mapOf(jobA))).window)

        val expanded = reduce(Action.JobsChanged(mapOf(jobA)), request)
        assertEquals(FloatingChatWindow(a, true, focusRequestId = 42L), expanded.window)
        assertEquals(FloatingChatWindow(a, false), expanded.reduce(Action.Collapse).window)
        val dismissed = expanded.reduce(Action.Dismiss)
        assertNull(dismissed.window)
        assertEquals(0L, dismissed.focusRequestId)
        val restarted = dismissed.reduce(Action.JobsChanged(emptyMap())).reduce(Action.JobsChanged(mapOf(jobA)))
        assertEquals(FloatingChatWindow(a, false), restarted.window)
    }

    @Test
    fun `panel expands when a phone use turn of the target finishes`() {
        val running = reduce(Action.JobsChanged(mapOf(jobA)))
        assertEquals(true, running.reduce(Action.JobsChanged(emptyMap())) { it == a }.window?.expanded)
        // 普通聊天结束不打扰
        assertEquals(false, running.reduce(Action.JobsChanged(emptyMap())) { false }.window?.expanded)
    }

    @Test
    fun `finishing a conversation that is not the target does not expand`() {
        // b 后开始，是目标；a 结束与悬浮窗无关
        val state = reduce(Action.JobsChanged(mapOf(jobA)), Action.JobsChanged(mapOf(jobA, jobB)))
            .reduce(Action.JobsChanged(mapOf(jobB))) { true }
        assertEquals(FloatingChatWindow(b, expanded = false), state.window)
    }

    @Test
    fun `dismissed target does not expand when its turn finishes`() {
        val state = reduce(Action.JobsChanged(mapOf(jobA)), Action.Dismiss)
            .reduce(Action.JobsChanged(emptyMap())) { true }
        assertNull(state.window)
    }

    private class Hosts {
        val coordinator = AssistantOverlayCoordinator()
        val token = Any()
        val jobs = MutableStateFlow<Map<Uuid, Any>>(emptyMap())
        val backgroundActive = MutableStateFlow(true)
        val manual = MutableStateFlow<FloatingChatWindow?>(null)
        val window = MutableStateFlow<FloatingChatWindow?>(null)
        val visible = mutableListOf<Uuid>()

        suspend fun collect(source: Flow<Map<Uuid, Any>> = jobs) {
            val voice = coordinator.state
            val background = ChatFloatingTracker.trackJobs(source, emptyFlow(), voice, backgroundActive) { true }
            ChatFloatingTracker.coordinatedWindow(flowOf(true), background, manual, voice).collect {
                it?.let { shown -> visible.add(shown.conversationId) }
                window.value = it
            }
        }
    }

    private fun realSession(drainStart: Boolean, drainFinish: Boolean, assistantOwned: Boolean = true) = runTest {
        val manager = ConversationSessionManager(
            backgroundScope, FakeConversationStore(), { Conversation.ofId(it) }, { _, _ -> },
        )
        val session = manager.acquire(a)
        val hosts = Hosts()
        backgroundScope.launch(StandardTestDispatcher(testScheduler)) {
            hosts.collect(manager.getFloatingTrackableJobs())
        }
        runCurrent()
        hosts.coordinator.onVoiceSessionShown(hosts.token)
        runCurrent()
        hosts.coordinator.onVoiceSessionConversationBound(hosts.token, a)
        runCurrent()

        val handle = session.enqueueVoiceTurn(listOf(UIMessagePart.Text("voice")), assistantOwned) {}
        val message = (session.inbox.takeNext() as InboxTurn.Message).message
        // Release cleanup synchronously without allowing the manager's combine to observe null.
        val cleanup = CompletableDeferred<Unit>()
        val old = backgroundScope.launch(Dispatchers.Unconfined) {
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { cleanup.await() }
            }
        }
        try {
            session.setJob(old, message = message)
            assertSame(if (assistantOwned) null else old, session.backgroundTrackableJob.value)
            if (drainStart) runCurrent()
            handle.cancel()
            hosts.coordinator.onVoiceSessionHidden(hosts.token)
            runCurrent()
            assertTrue(old.isCancelled)
            assertFalse(old.isCompleted)
            assertSame(old, session.generationJob.value)
            assertEquals(emptyList<Uuid>(), hosts.visible)
            cleanup.complete(Unit)
            assertTrue(old.isCompleted)
            assertNull(session.generationJob.value)
            if (drainFinish) {
                runCurrent()
                assertEquals(emptyList<Uuid>(), hosts.visible)
            }
            val next = Job()
            session.setJob(next)
            runCurrent()
            assertSame(next, session.backgroundTrackableJob.value)
            assertTrue(next.isActive)
            assertEquals(listOf(a), hosts.visible)
            assertEquals(FloatingChatWindow(a, false, claimEpoch = 1), hosts.window.value)
        } finally {
            cleanup.complete(Unit)
            manager.cleanup()
        }
    }

    @Test
    fun `mode 0 - independent generation after observed cleanup`() =
        realSession(drainStart = true, drainFinish = true)

    @Test
    fun `mode 1 - cancel and hide before publication never shows draining assistant`() =
        realSession(drainStart = false, drainFinish = true)

    @Test
    fun `mode 2 - independent generation replaces assistant before null drains`() =
        realSession(drainStart = true, drainFinish = false)

    @Test
    fun `a claimed ordinary job does not hide its conflated same-id replacement`() =
        realSession(drainStart = true, drainFinish = false, assistantOwned = false)

    @Test
    fun `ordinary tool approval while bound stays suppressed until an independent retry`() =
        ordinaryToolApproval(fromVoiceOverlay = false, finishBeforeSuccessor = false)

    @Test
    fun `voice approval hidden before manager publication stays hidden through completion`() =
        ordinaryToolApproval(fromVoiceOverlay = true, finishBeforeSuccessor = true)

    @Test
    fun `independent successor replaces a hidden voice approval without waiting for cleanup`() =
        ordinaryToolApproval(fromVoiceOverlay = true, finishBeforeSuccessor = false)

    private fun ordinaryToolApproval(fromVoiceOverlay: Boolean, finishBeforeSuccessor: Boolean) = runTest {
        val manager = ConversationSessionManager(
            backgroundScope, FakeConversationStore(), { Conversation.ofId(it) }, { _, _ -> },
        )
        val session = manager.acquire(a)
        val tool = UIMessagePart.Tool("first", "lookup", "{}", approvalState = ToolApprovalState.Pending)
        val reply = UIMessage.assistant("").copy(parts = listOf(tool))
        session.initialize(load = { Conversation.ofId(a).updateCurrentMessages(listOf(UIMessage.user("question"), reply)) })
        val hosts = Hosts()
        backgroundScope.launch(StandardTestDispatcher(testScheduler)) { hosts.collect(manager.getFloatingTrackableJobs()) }
        if (fromVoiceOverlay) {
            hosts.coordinator.onVoiceSessionShown(hosts.token)
            runCurrent()
            hosts.coordinator.onVoiceSessionConversationBound(hosts.token, a)
        } else {
            hosts.coordinator.onVoiceSessionShown(hosts.token, a, minimized = true)
        }
        runCurrent()
        val result = CompletableDeferred<TurnResult>()
        var continuing = false
        try {
            session.launchToolApproval(
                "first", ToolApprovalState.Approved, MutableSharedFlow(),
                hideFromFloatingOverlay = fromVoiceOverlay,
                createJob = { _, block -> backgroundScope.launch(start = CoroutineStart.LAZY) { block() } },
                initialize = { check(session.isInitialized) },
                continueTurn = { continuing = true; result.await() },
                onFailure = { throw it },
            )
            val continuation = checkNotNull(session.getJob())
            if (!fromVoiceOverlay) {
                runCurrent()
                assertSame(continuation, session.backgroundTrackableJob.value)
            }
            // Voice approval and dismissal must happen in one tick, before the manager's combine runs.
            hosts.coordinator.onVoiceSessionHidden(hosts.token)
            runCurrent()
            assertTrue(continuing)
            assertTrue(continuation.isActive)
            assertNull(session.assistantTurn)
            assertEquals(emptyList<Uuid>(), hosts.visible)
            if (fromVoiceOverlay) assertNull(session.backgroundTrackableJob.value)
            if (finishBeforeSuccessor) {
                result.complete(TurnResult.Finished(AgentFinishReason.Completed))
                runCurrent()
                assertTrue(continuation.isCompleted && !continuation.isCancelled)
                assertNull(session.getJob())
                assertNull(hosts.window.value)
                assertEquals(emptyList<Uuid>(), hosts.visible)
            }

            val successor = Job()
            session.setJob(successor)
            runCurrent()
            assertSame(successor, session.backgroundTrackableJob.value)
            assertEquals(listOf(a), hosts.visible)
            assertEquals(FloatingChatWindow(a, false, claimEpoch = 1), hosts.window.value)
        } finally {
            manager.cleanup()
        }
        assertNull(session.backgroundTrackableJob.value)
    }

    private fun withHosts(test: Hosts.() -> Unit) = runBlocking {
        val hosts = Hosts()
        val collector = launch(Dispatchers.Unconfined) { hosts.collect() }
        try {
            hosts.test()
        } finally {
            collector.cancelAndJoin()
        }
    }

    @Test
    fun `manual wake overrides background until voice takes over`() = withHosts {
        jobs.value = mapOf(jobB)
        manual.value = FloatingChatWindow(a, true, 42)
        assertEquals(FloatingChatWindow(a, true, 42), window.value)
        coordinator.onVoiceSessionShown(token)
        assertNull(window.value)
        assertNull(manual.value)
        coordinator.onVoiceSessionMinimizedChanged(token, true)
        assertNull(window.value)
        coordinator.onVoiceSessionConversationBound(token, a)
        assertEquals(b, window.value?.conversationId)
        coordinator.onVoiceSessionMinimizedChanged(token, false)
        assertNull(window.value)
        coordinator.onVoiceSessionHidden(token)
        assertEquals(b, window.value?.conversationId)
    }

    @Test
    fun `voice turn stays hidden as card and orb and after completion and close`() = withHosts {
        coordinator.onVoiceSessionShown(token, a)
        jobs.value = mapOf(jobA)
        assertNull(window.value)
        coordinator.onVoiceSessionMinimizedChanged(token, true)
        assertNull(window.value)
        manual.value = FloatingChatWindow(a, true)
        assertNull(manual.value)
        jobs.value = emptyMap()
        assertNull(window.value)
        coordinator.onVoiceSessionHidden(token)
        assertNull(window.value)
        jobs.value = mapOf(jobA)
        assertEquals(FloatingChatWindow(a, false, claimEpoch = 1), window.value)
    }

    @Test
    fun `binding claims a running target even when voice closes before completion`() = withHosts {
        jobs.value = mapOf(jobA)
        assertEquals(a, window.value?.conversationId)
        coordinator.onVoiceSessionShown(token)
        coordinator.onVoiceSessionConversationBound(token, a)
        coordinator.onVoiceSessionHidden(token)
        assertNull(window.value)
        jobs.value = emptyMap()
        assertNull(window.value)
    }

    @Test
    fun `voice job does not replace an unrelated background task`() = withHosts {
        coordinator.onVoiceSessionShown(token, a, minimized = true)
        jobs.value = mapOf(jobB)
        assertEquals(b, window.value?.conversationId)
        jobs.value = mapOf(jobB, jobA)
        assertEquals(b, window.value?.conversationId)
        coordinator.onVoiceSessionHidden(token)
        assertEquals(b, window.value?.conversationId)
    }

    @Test
    fun `stale session callbacks cannot mutate or hide the replacement`() {
        val coordinator = AssistantOverlayCoordinator()
        val old = Any()
        val current = Any()
        coordinator.onVoiceSessionShown(old, a)
        coordinator.onVoiceSessionShown(current, b)
        coordinator.onVoiceSessionConversationBound(old, a)
        coordinator.onVoiceSessionMinimizedChanged(old, true)
        coordinator.onVoiceSessionHidden(old)
        assertEquals(VoiceOverlaySessionState(current, b), coordinator.state.value.activeSession)
    }

    @Test
    fun `retry takes over before binding and ignores the old minimized session`() = withHosts {
        jobs.value = mapOf(jobB)
        coordinator.onVoiceSessionShown(token, a, minimized = true)
        assertEquals(b, window.value?.conversationId)
        val retry = Any()
        coordinator.onVoiceSessionShown(retry)
        coordinator.onVoiceSessionMinimizedChanged(token, true)
        coordinator.onVoiceSessionConversationBound(token, b)
        coordinator.onVoiceSessionHidden(token)
        assertNull(window.value)
        assertEquals(VoiceOverlaySessionState(retry), coordinator.state.value.activeSession)
        coordinator.onVoiceSessionConversationBound(retry, b)
        coordinator.onVoiceSessionMinimizedChanged(retry, true)
        assertNull(window.value)
        manual.value = FloatingChatWindow(
            a, expanded = true, focusRequestId = 12L, claimEpoch = coordinator.state.value.claimEpochs.getValue(a),
        )
        assertEquals(12L, window.value?.focusRequestId)
        coordinator.onVoiceSessionMinimizedChanged(retry, false)
        assertNull(window.value)
        assertNull(manual.value)
    }

    private fun scheduled(block: Hosts.(drain: () -> Unit) -> Unit) = runTest {
        val hosts = Hosts()
        backgroundScope.launch(StandardTestDispatcher(testScheduler)) { hosts.collect() }
        runCurrent()
        hosts.block { runCurrent() }
    }

    @Test
    fun `ordinary binding drains before dismissal`() = scheduled { drain ->
        coordinator.onVoiceSessionShown(token)
        jobs.value = mapOf(jobA)
        drain()
        coordinator.onVoiceSessionConversationBound(token, a)
        drain()
        coordinator.onVoiceSessionHidden(token)
        drain()
        assertEquals(emptyList<Uuid>(), visible)
    }

    @Test
    fun `conflated bind and hide invalidate even a pending background target`() = scheduled { drain ->
        coordinator.onVoiceSessionShown(token)
        jobs.value = mapOf(jobA)
        drain()
        coordinator.onVoiceSessionConversationBound(token, a)
        coordinator.onVoiceSessionHidden(token)
        drain()
        jobs.value = emptyMap()
        drain()
        assertEquals(emptyList<Uuid>(), visible)
    }

    @Test
    fun `jobs and hide race before the next drain`() = scheduled { drain ->
        coordinator.onVoiceSessionShown(token)
        coordinator.onVoiceSessionConversationBound(token, a)
        drain()
        jobs.value = mapOf(jobA)
        coordinator.onVoiceSessionHidden(token)
        drain()
        jobs.value = emptyMap()
        drain()
        assertEquals(emptyList<Uuid>(), visible)
    }

    @Test
    fun `preclaimed failed initialization does not resurrect the cancelled job`() = scheduled { drain ->
        coordinator.onVoiceSessionShown(token, a)
        jobs.value = mapOf(jobA)
        coordinator.onVoiceSessionHidden(token)
        drain()
        assertEquals(emptyList<Uuid>(), visible)
    }

    @Test
    fun `retry swaps ownership without exposing a background window`() = scheduled { drain ->
        coordinator.onVoiceSessionShown(token, a)
        jobs.value = mapOf(jobA, jobB)
        drain()
        val retry = Any()
        coordinator.onVoiceSessionShown(retry)
        coordinator.onVoiceSessionHidden(token)
        drain()
        assertEquals(emptyList<Uuid>(), visible)
        coordinator.onVoiceSessionConversationBound(retry, b)
        coordinator.onVoiceSessionHidden(retry)
        drain()
        assertEquals(emptyList<Uuid>(), visible)
    }

    @Test
    fun `minimized orb allows unrelated work only`() = scheduled { drain ->
        coordinator.onVoiceSessionShown(token, a, minimized = true)
        jobs.value = mapOf(jobB, jobA)
        drain()
        assertEquals(b, window.value?.conversationId)
        coordinator.onVoiceSessionHidden(token)
        drain()
        assertEquals(listOf(b), visible)
    }

    @Test
    fun `an independent generation after drain is eligible on the same id`() = scheduled { drain ->
        coordinator.onVoiceSessionShown(token, a)
        jobs.value = mapOf(jobA)
        drain()
        coordinator.onVoiceSessionHidden(token)
        drain()
        jobs.value = emptyMap()
        drain()
        assertEquals(emptyList<Uuid>(), visible)
        jobs.value = mapOf(jobA)
        drain()
        assertEquals(FloatingChatWindow(a, false, claimEpoch = 1), window.value)
    }

    @Test
    fun `nested captures preserve the minimized owner and unrelated panel`() = scheduled { drain ->
        coordinator.onVoiceSessionShown(token, a, minimized = true)
        manual.value = FloatingChatWindow(b, true, 77)
        drain()
        val before = coordinator.state.value
        coordinator.beginCaptureHide()
        coordinator.beginCaptureHide()
        drain()
        coordinator.endCaptureHide()
        assertEquals(true, coordinator.state.value.capturingOverlayScreen)
        coordinator.endCaptureHide()
        drain()
        assertEquals(before, coordinator.state.value)
        assertEquals(FloatingChatWindow(b, true, 77), window.value)
    }

    @Test
    fun `cancelled capture does not restore either overlay during another phone use lease`() = runTest {
        val coordinator = AssistantOverlayCoordinator()
        val phone = PhoneUseManager()
        val hidden = mutableListOf<Boolean>()
        backgroundScope.launch { coordinator.screenHidden(phone.acting).collect { hidden.add(it) } }
        runCurrent()
        val capture = launch { coordinator.withCaptureHidden { awaitCancellation() } }
        runCurrent()
        val lease = phone.acquireActingLease()
        runCurrent()
        capture.cancelAndJoin()
        runCurrent()
        assertEquals(0, coordinator.state.value.captureHideCount)
        assertEquals(listOf(false, true), hidden)
        lease.close()
        runCurrent()
        assertEquals(listOf(false, true, false), hidden)
    }

    @Test
    fun `foreground resets the target but not the ownership of a draining voice turn`() = scheduled { drain ->
        coordinator.onVoiceSessionShown(token, a)
        jobs.value = mapOf(jobA)
        drain()
        coordinator.onVoiceSessionHidden(token)
        backgroundActive.value = false
        drain()
        backgroundActive.value = true
        drain()
        assertEquals(emptyList<Uuid>(), visible)
        backgroundActive.value = false
        jobs.value = emptyMap()
        drain()
        jobs.value = mapOf(jobA)
        drain()
        assertNull(window.value)
        backgroundActive.value = true
        drain()
        assertEquals(listOf(a), visible)
    }

    @Test
    fun `a completed voice job does not suppress a new start batched with dismissal`() = scheduled { drain ->
        coordinator.onVoiceSessionShown(token, a)
        jobs.value = mapOf(jobA)
        drain()
        jobs.value = emptyMap()
        drain()
        coordinator.onVoiceSessionHidden(token)
        jobs.value = mapOf(jobA)
        drain()
        assertEquals(listOf(a), visible)
    }
}
