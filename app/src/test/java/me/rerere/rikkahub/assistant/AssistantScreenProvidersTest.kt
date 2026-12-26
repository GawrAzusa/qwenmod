package me.rerere.rikkahub.assistant

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.phoneuse.PhoneElement
import me.rerere.rikkahub.phoneuse.PhoneScreen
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

    // 弹层背后的文字先被遍历到，条数又有上限，不能把弹层自己的文字挤掉
    @Test fun textFallbackReadsCoveredTextsAfterVisibleOnes() {
        fun text(index: Int, label: String, covered: Boolean) = PhoneElement(
            index = index, className = "TextView", label = label, resourceId = null,
            left = 0, top = 0, right = 100, bottom = 100,
            clickable = false, editable = false, scrollable = false, checked = null, focused = false, covered = covered,
        )
        val screen = PhoneScreen(
            packageName = "com.demo", appLabel = "Demo", packages = setOf("com.demo"), width = 1080, height = 2400,
            keyboardVisible = false, truncated = false,
            elements = List(100) { text(it, "背后$it", covered = true) } + text(100, "弹层标题", covered = false),
        )
        val lines = screen.assistantText().lines()
        assertEquals(listOf("Demo", "弹层标题", "背后0"), lines.take(3))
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
        val payload = manager.providePayloadForTurn(null, hide) as AssistantScreenPayload
        assertEquals(UIMessagePart.Image(url = "file:///screen2.jpg"), payload.part)
        payload.commit()
        manager.clear()
        assertNull(manager.attachedScreen.value)
        assertNull(manager.providePayloadForTurn(null, hide))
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
        val payload = manager.providePayloadForTurn(null, hide) as AssistantScreenPayload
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
        val payload = manager.providePayloadForTurn(null, hide) as AssistantScreenPayload
        assertEquals(previous.payload.part, payload.part)
    }

    @Test fun overlappingPhoneUseAndCaptureKeepOverlaysHiddenUntilLastRelease() = runTest {
        val phone = PhoneUseManager()
        val manager = AssistantScreenContextManager(store, phone::acquireActingLease) {
            AccessibleScreen({ byteArrayOf(1) }, { "" })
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
            val manager = AssistantScreenContextManager(store, acquireActingLease = {
                val lease = phone.acquireActingLease()
                events.add("acting=${phone.acting.value}")
                AutoCloseable {
                    lease.close()
                    events.add("acting=${phone.acting.value}")
                }
            }) {
                AccessibleScreen(
                    pixels = {
                        assertTrue(phone.acting.value && hidden)
                        events.add("pixels")
                        if (outcome == "denied") throw SecurityException()
                        byteArrayOf(1)
                    },
                    text = { error("unexpected fallback") },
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

    @Test fun turnDrainsBeforeHideAndPersistsOnlyTheNewFrame() = runTest {
        lateinit var persisted: ByteArray
        val recordingStore = ScreenStore({ bytes ->
            persisted = bytes
            store.save(bytes)
        }, store.delete)
        val share = AssistantScreenShareController(recordingStore, StandardTestDispatcher(testScheduler)) {}
        val preview = byteArrayOf(1)
        val clean = byteArrayOf(2)
        var drained = false
        val session = share.beginSession(
            drain = {
                assertFalse(hidden)
                drained = true
            },
            readFrame = {
                assertTrue(drained && hidden)
                clean
            },
        ) {}
        session.publish(preview)
        assertTrue(writes.isEmpty())
        val payload = share.providePayloadForTurn { capture ->
            assertTrue(drained)
            hide {
                capture().also { assertSame(clean, share.latestFrame.value?.jpeg) }
            }
        }
        assertTrue(payload is AssistantScreenPayload)
        assertEquals(listOf(listOf<Byte>(2)), writes)
        assertFalse(hidden)
        assertArrayEquals(byteArrayOf(0), preview)
        assertArrayEquals(byteArrayOf(0), persisted)
        share.stopSharing()
        assertArrayEquals(byteArrayOf(0), clean)
    }

    @Test fun sharingYieldsBothOverlaysAndBlocksIdleReadsUntilTheTurnOwnsItsCopy() = runTest {
        val phone = PhoneUseManager()
        val manager = AssistantScreenContextManager(store, phone::acquireActingLease) { null }
        val share = AssistantScreenShareController(store, StandardTestDispatcher(testScheduler)) {}
        val reads = mutableListOf<Boolean>()
        val clean = byteArrayOf(2)
        val session = share.beginSession(readFrame = {
            assertEquals(hidden, phone.acting.value)
            reads.add(hidden)
            when {
                !hidden -> byteArrayOf(1)
                reads.size == 2 -> null // The compositor is still catching up.
                else -> clean
            }
        }) {}
        session.sample()
        assertTrue(writes.isEmpty())
        val turn = async { manager.providePayloadForTurn(share, hide) }
        runCurrent()
        assertTrue(hidden && phone.acting.value)
        val background = async { session.sample() }
        runCurrent()
        assertFalse(background.isCompleted)
        assertTrue(turn.await() is AssistantScreenPayload)
        background.await()
        assertEquals(listOf(false, true, true, false), reads)
        assertFalse(hidden || phone.acting.value)
        assertArrayEquals(byteArrayOf(0), clean)
        assertEquals(listOf(listOf<Byte>(2)), writes)
        share.stopSharing()
    }

    @Test fun stalledReaderNeverPersistsThePreHidePreview() = runTest {
        val share = AssistantScreenShareController(store, StandardTestDispatcher(testScheduler)) {}
        val session = share.beginSession(readFrame = { null }) {}
        session.publish(byteArrayOf(5))
        val result = share.providePayloadForTurn(hide)
        assertEquals(280L, testScheduler.currentTime)
        assertFalse(hidden)
        assertTrue("unexpected preview writes: $writes", writes.isEmpty())
        assertSame(ScreenTurnResult.Stalled, result)
        assertTrue(share.isSharing.value)
        val pending = async { share.providePayloadForTurn(hide) }
        runCurrent()
        assertTrue(hidden)
        session.ended()
        share.beginSession(readFrame = { byteArrayOf(6) }) {}.publish(byteArrayOf(6))
        assertNull(pending.await())
        assertFalse(hidden)
        assertTrue(writes.isEmpty())
        share.stopSharing()
    }

    @Test fun stopOnRestoreRevokesTheJustCapturedFrame() = runTest {
        val share = AssistantScreenShareController(store, StandardTestDispatcher(testScheduler)) {}
        val incoming = byteArrayOf(3)
        share.beginSession(readFrame = { incoming }) {}
        val result = share.providePayloadForTurn { capture ->
            hide(capture).also { share.stopSharing() }
        }
        assertNull(result)
        assertFalse(hidden)
        assertArrayEquals(byteArrayOf(0), incoming)
        assertTrue(writes.isEmpty())
    }

    @Test fun cancelWhileHiddenReleasesBothOverlaysAndReaderWithoutWriting() = runTest {
        val phone = PhoneUseManager()
        val manager = AssistantScreenContextManager(store, phone::acquireActingLease) { null }
        val share = AssistantScreenShareController(store, StandardTestDispatcher(testScheduler)) {}
        val session = share.beginSession(readFrame = { byteArrayOf(4) }) {}
        val turn = async { manager.providePayloadForTurn(share, hide) }
        runCurrent()
        assertTrue(hidden && phone.acting.value)
        turn.cancelAndJoin()
        assertFalse(hidden || phone.acting.value)
        assertNull(share.latestFrame.value)
        session.sample()
        assertNotNull(share.latestFrame.value)
        assertTrue(writes.isEmpty())
        share.stopSharing()
    }

    @Test fun cancelDuringSharedSaveWipesCopyAndDeletesUnsentFile() = runTest {
        val saving = CompletableDeferred<ByteArray>()
        val finish = CompletableDeferred<Unit>()
        val slowStore = ScreenStore({ bytes ->
            saving.complete(bytes)
            finish.await()
            "file:///pending"
        }, store.delete)
        val share = AssistantScreenShareController(slowStore, StandardTestDispatcher(testScheduler)) {}
        val clean = byteArrayOf(3)
        share.beginSession(readFrame = { clean }) {}
        val turn = async { share.providePayloadForTurn(hide) }
        val copy = saving.await()
        assertFalse(hidden)
        assertNotSame(clean, copy)
        assertArrayEquals(clean, copy)
        turn.cancel()
        finish.complete(Unit)
        turn.join()
        assertEquals(listOf("file:///pending"), discarded)
        assertArrayEquals(byteArrayOf(0), copy)
        share.stopSharing()
        assertArrayEquals(byteArrayOf(0), clean)
    }

    @Test fun sharedFramesStayInRamUntilTurnAndStopWipesAndRejectsLateFrames() = runTest {
        val share = AssistantScreenShareController(store, StandardTestDispatcher(testScheduler)) {}
        var released = 0
        val session = share.beginSession(readFrame = { byteArrayOf(2) }) { released++ }
        val old = byteArrayOf(1)
        session.publish(old)
        session.publish(byteArrayOf(1))
        assertSame(old, share.latestFrame.value!!.jpeg)
        val latest = byteArrayOf(2)
        session.publish(latest)
        assertArrayEquals(byteArrayOf(0), old)
        assertTrue(writes.isEmpty())
        assertTrue(share.isSharing.value)
        val payload = share.providePayloadForTurn(hide) as AssistantScreenPayload
        assertEquals(UIMessagePart.Image(url = "file:///screen1.jpg"), payload.part)
        assertEquals(listOf(listOf<Byte>(2)), writes)
        share.stopSharing()
        share.stopSharing()
        assertEquals(1, released)
        assertFalse(share.isSharing.value)
        assertArrayEquals(byteArrayOf(0), latest)
        assertNull(share.latestFrame.value)
        assertNull(share.providePayloadForTurn(hide))
        share.beginSession(readFrame = { null }) { released++ }
        session.publish(byteArrayOf(5))
        assertNull(share.latestFrame.value)
        share.stopSharing()
    }

    @Test fun singleShotOverridesOnlyOneSharedTurn() = runTest {
        val share = AssistantScreenShareController(store, StandardTestDispatcher(testScheduler)) {}
        val manager = AssistantScreenContextManager(store) { null }
        share.beginSession(readFrame = { byteArrayOf(7) }) {}.publish(byteArrayOf(5))
        manager.setSystemSource { byteArrayOf(4) }
        manager.captureSingleScreen(hide)
        (manager.providePayloadForTurn(share, hide) as AssistantScreenPayload).commit()
        assertEquals(1, writes.size)
        assertTrue(manager.providePayloadForTurn(share, hide) is AssistantScreenPayload)
        assertEquals(listOf(listOf<Byte>(4), listOf<Byte>(7)), writes)
        share.stopSharing()
    }

    @Test fun stopDuringMaterializationRevokesUnsentFile() = runTest {
        val gate = CompletableDeferred<Unit>()
        val saving = CompletableDeferred<Unit>()
        val slowStore = ScreenStore({ saving.complete(Unit); gate.await(); "file:///pending" }, store.delete)
        val share = AssistantScreenShareController(slowStore, StandardTestDispatcher(testScheduler)) {}
        share.beginSession(readFrame = { byteArrayOf(6) }) {}
        val pending = async { share.providePayloadForTurn(hide) }
        saving.await()
        share.stopSharing()
        gate.complete(Unit)
        assertNull(pending.await())
        assertEquals(listOf("file:///pending"), discarded)
    }
}
