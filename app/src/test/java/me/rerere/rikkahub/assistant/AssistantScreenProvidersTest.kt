package me.rerere.rikkahub.assistant

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.phoneuse.PhoneUseManager
import org.junit.Assert.*
import org.junit.Test

class AssistantScreenProvidersTest {
    private val writes = mutableListOf<List<Byte>>()
    private val discarded = mutableListOf<String>()
    private val store = ScreenStore(
        save = { writes.add(it.toList()); "file:///screen${writes.size}.jpg" },
        delete = { discarded.add(it) },
    )
    private var hidden = false
    private val hide: HideAssistantOverlay = { capture ->
        hidden = true
        try { capture() } finally { hidden = false }
    }

    @Test fun systemFirstThenRetakeHidesOverlayAndClearDiscardsUnsentOnly() = runTest {
        val clock = testScheduler
        val manager = AssistantScreenContextManager(store) {
            AccessibleScreen(
                pixels = {
                    assertTrue(hidden)
                    assertEquals(60L, clock.currentTime)
                    byteArrayOf(2)
                },
                text = { error("no text needed") },
            )
        }
        manager.setSystemSource { byteArrayOf(1) }
        assertEquals(ScreenCaptureStatus.ATTACHED, manager.captureSingleScreen(hide))
        assertEquals("file:///screen1.jpg", manager.attachedScreen.value?.thumbnailUri)
        assertEquals(0L, clock.currentTime)
        manager.setSystemSource { byteArrayOf(3) }
        assertEquals(ScreenCaptureStatus.ATTACHED, manager.retake(hide))
        assertFalse(hidden)
        assertEquals(listOf(listOf<Byte>(1), listOf<Byte>(2)), writes)
        assertEquals(listOf("file:///screen1.jpg"), discarded)
        val payload = manager.providePayloadForTurn()
        assertEquals(UIMessagePart.Image(url = "file:///screen2.jpg"), payload?.part)
        checkNotNull(payload).commit()
        manager.clear()
        assertNull(manager.attachedScreen.value)
        assertNull(manager.providePayloadForTurn())
        assertEquals(1, discarded.size)
    }

    @Test fun rateLimitFallsBackToTextAndSecureOrMissingScreensAreDistinct() = runTest {
        var text = "app: hello"
        var error = "Screenshot requested too frequently."
        var connected = true
        val manager = AssistantScreenContextManager(store) {
            if (connected) AccessibleScreen({ error(error) }, { text }) else null
        }
        manager.setSystemSource { null }
        assertEquals(ScreenCaptureStatus.ATTACHED, manager.captureSingleScreen(hide))
        assertTrue(manager.attachedScreen.value!!.isTextFallback)
        val payload = checkNotNull(manager.providePayloadForTurn())
        assertTrue((payload.part as UIMessagePart.Text).text.contains(text))
        payload.commit()
        text = ""
        assertEquals(ScreenCaptureStatus.CAPTURE_FAILED, manager.retake(hide))
        error = "Screenshot failed (code 6)."
        assertEquals(ScreenCaptureStatus.PROTECTED_SCREEN, manager.retake(hide))
        connected = false
        assertEquals(ScreenCaptureStatus.NO_PERMISSION, manager.retake(hide))
        assertNull(manager.attachedScreen.value)
        assertTrue(writes.isEmpty())
    }

    @Test fun failedRetakeKeepsPreviousFileAndReportsFailure() = runTest {
        val manager = AssistantScreenContextManager(store) { AccessibleScreen({ throw SecurityException() }, { "" }) }
        manager.setSystemSource { byteArrayOf(1) }
        manager.captureSingleScreen(hide)
        val previous = checkNotNull(manager.attachedScreen.value)
        val retake = async { manager.retake(hide) }
        runCurrent()
        assertEquals(ScreenCaptureStatus.CAPTURING, manager.status.value)
        assertSame(previous, manager.attachedScreen.value)
        assertEquals(ScreenCaptureStatus.NO_PERMISSION, retake.await())
        assertSame(previous, manager.attachedScreen.value)
        assertTrue(discarded.isEmpty())
        manager.confirmExistingAttachment()
        assertEquals(previous.payload.part, manager.providePayloadForTurn()?.part)
    }

    @Test fun overlappingPhoneUseAndCaptureKeepOverlaysHiddenUntilLastRelease() = runTest {
        val phone = PhoneUseManager()
        val manager = AssistantScreenContextManager(store) {
            AccessibleScreen({ byteArrayOf(1) }, { "" }, phone::acquireActingLease)
        }
        phone.setActing(true)
        val capture = async { manager.captureSingleScreen(hide) }
        runCurrent()
        assertTrue(hidden)
        phone.setActing(false)
        assertTrue(phone.acting.value)
        assertEquals(ScreenCaptureStatus.ATTACHED, capture.await())
        assertFalse(phone.acting.value)

        val action = phone.acquireActingLease()
        val second = phone.acquireActingLease()
        action.close()
        action.close()
        assertEquals(ScreenCaptureStatus.ATTACHED, manager.retake(hide))
        assertTrue(phone.acting.value)
        second.close()
        assertFalse(phone.acting.value)
    }

    @Test fun floatingAndNativeWindowsYieldTogetherEvenOnFailureAndCancellation() = runTest {
        val phone = PhoneUseManager()
        for (outcome in listOf("success", "denied", "cancel")) {
            val events = mutableListOf<String>()
            val manager = AssistantScreenContextManager(store) {
                AccessibleScreen(
                    pixels = {
                        assertTrue(phone.acting.value && hidden)
                        events.add("pixels")
                        if (outcome == "denied") throw SecurityException()
                        byteArrayOf(1)
                    },
                    text = { error("unexpected fallback") },
                    acquireActingLease = {
                        val lease = phone.acquireActingLease()
                        events.add("acting=${phone.acting.value}")
                        AutoCloseable {
                            lease.close()
                            events.add("acting=${phone.acting.value}")
                        }
                    },
                )
            }
            val pending = async { manager.captureSingleScreen(hide) }
            runCurrent()
            assertTrue(phone.acting.value && hidden)
            if (outcome == "cancel") {
                pending.cancel()
                pending.join()
                assertEquals(listOf("acting=true", "acting=false"), events)
            } else {
                val expected = if (outcome == "denied") ScreenCaptureStatus.NO_PERMISSION else ScreenCaptureStatus.ATTACHED
                assertEquals(expected, pending.await())
                assertEquals(listOf("acting=true", "pixels", "acting=false"), events)
            }
            assertFalse(phone.acting.value)
            assertFalse(hidden)
        }
    }

    @Test fun clearedPendingCaptureCannotReattach() = runTest {
        val manager = AssistantScreenContextManager(store) { AccessibleScreen({ byteArrayOf(8) }, { "" }) }
        val pending = async { manager.captureSingleScreen(hide) }
        runCurrent()
        manager.clear()
        pending.await()
        assertNull(manager.attachedScreen.value)
        assertEquals(ScreenCaptureStatus.IDLE, manager.status.value)
    }

    @Test fun sharedFramesStayInRamUntilTurnAndStopWipesAndRejectsLateFrames() = runTest {
        val share = AssistantScreenShareController(store) {}
        var released = 0
        val session = share.beginSession { released++ }
        val old = byteArrayOf(1)
        session.publish(old)
        session.publish(byteArrayOf(1))
        assertSame(old, share.latestFrame.value!!.jpeg)
        val latest = byteArrayOf(2)
        session.publish(latest)
        assertArrayEquals(byteArrayOf(0), old)
        assertTrue(writes.isEmpty())
        assertTrue(share.isSharing.value)
        assertEquals(UIMessagePart.Image(url = "file:///screen1.jpg"), share.providePayloadForTurn()?.part)
        assertEquals(listOf(listOf<Byte>(2)), writes)
        share.stopSharing()
        share.stopSharing()
        assertEquals(1, released)
        assertFalse(share.isSharing.value)
        assertArrayEquals(byteArrayOf(0), latest)
        assertNull(share.latestFrame.value)
        assertNull(share.providePayloadForTurn())
        share.beginSession { released++ }
        session.publish(byteArrayOf(5))
        assertNull(share.latestFrame.value)
        share.stopSharing()
    }

    @Test fun singleShotOverridesOnlyOneSharedTurn() = runTest {
        val share = AssistantScreenShareController(store) {}
        val manager = AssistantScreenContextManager(store) { null }
        share.beginSession {}.publish(byteArrayOf(7))
        manager.setSystemSource { byteArrayOf(4) }
        manager.captureSingleScreen(hide)
        checkNotNull(manager.providePayloadForTurn(share)).commit()
        assertEquals(1, writes.size)
        assertNotNull(manager.providePayloadForTurn(share))
        assertEquals(listOf(listOf<Byte>(4), listOf<Byte>(7)), writes)
        share.stopSharing()
    }

    @Test fun stopDuringMaterializationRevokesUnsentFile() = runTest {
        val gate = CompletableDeferred<Unit>()
        val share = AssistantScreenShareController(ScreenStore({ gate.await(); "file:///pending" }, { discarded.add(it) })) {}
        share.beginSession {}.publish(byteArrayOf(6))
        val pending = async { share.providePayloadForTurn() }
        runCurrent()
        share.stopSharing()
        gate.complete(Unit)
        assertNull(pending.await())
        assertEquals(listOf("file:///pending"), discarded)
    }
}
