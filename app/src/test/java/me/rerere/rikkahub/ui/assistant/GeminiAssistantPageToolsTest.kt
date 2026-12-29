package me.rerere.rikkahub.ui.assistant

import android.accessibilityservice.AccessibilityService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
import me.rerere.rikkahub.assistant.AssistantVoiceCoordinator
import me.rerere.rikkahub.assistant.LongScreenshotOutcome
import me.rerere.rikkahub.assistant.LongScreenshotRunner
import me.rerere.rikkahub.assistant.PageNode
import me.rerere.rikkahub.assistant.PageTree
import me.rerere.rikkahub.assistant.ScreenStore
import me.rerere.rikkahub.service.VoiceTurnHandle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.uuid.Uuid

class GeminiAssistantPageToolsTest {
    internal class Wake(scope: CoroutineScope, runner: LongScreenshotRunner? = null) : ASRController {
        override val state = MutableStateFlow(ASRState())
        var hidden = false
        var disposed = false
        var protected = false
        var page: PageTree? = null
        var savedHtml: String? = null
        var screenshots = 0
        val spoken = mutableListOf<List<UIMessagePart>>()
        val sent = mutableListOf<List<UIMessagePart>>()
        val discarded = mutableListOf<UIMessagePart>()
        private val store = ScreenStore(
            save = { check(!hidden); "file:///frame${it.single()}.jpg" },
            delete = { discarded.add(UIMessagePart.Image(it)) },
        )
        val manager = AssistantScreenContextManager(store, saveHtml = {
            check(!hidden)
            savedHtml = it
            "file:///upload/page.html"
        }) {
            AccessibleScreen(
                pixels = {
                    check(hidden)
                    screenshots++
                    if (protected) error("Screenshot failed (code ${AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW}).")
                    byteArrayOf(3)
                },
                text = { error("unexpected generic text fallback") },
                page = { check(hidden); page },
            )
        }
        override fun start(onTranscriptChange: (String) -> Unit) {
            state.value = ASRState(status = ASRStatus.Listening)
        }
        override fun pauseCapture() = Unit
        override fun stop() = Unit
        override fun dispose() { disposed = true }

        private fun localized(id: Int) = when (id) {
            R.string.assistant_page_summary -> "总结当前页面"
            R.string.assistant_page_protected -> "受保护页面无法读取屏幕内容"
            else -> "resource:$id"
        }

        val driver = WakeSessionDriver(
            scope, MutableStateFlow(AssistantScreenSnapshot()),
            hideOverlay = { capture ->
                hidden = true
                try { capture() } finally { hidden = false }
            },
            frameTimeoutMessage = "timeout",
            strings = ::localized,
            screenManager = manager,
            shareController = AssistantScreenShareController(store) { error("no sharing") },
            conversation = MutableStateFlow(GeminiAssistantUiState()),
            toolApproval = { _, _ -> error("no approval") },
            ordinaryTask = { null }, cancelOwnTurns = { false }, stopConversation = {}, releaseConversation = {},
            shouldAutoListenOnWake = { false },
            discardUserAttachments = { discarded.addAll(it) },
            longScreenshotRunner = runner,
            createVoice = { supplier ->
                AssistantVoiceCoordinator(
                    scope = scope, hasPermission = { true }, strings = ::localized,
                    createCapture = { AssistantCapture(this, true) }, screenContextSupplier = supplier,
                    send = { parts ->
                        check(!hidden)
                        sent.add(parts)
                        VoiceTurnHandle(Uuid.random(), CompletableDeferred("summary"))
                    },
                    sendSpoken = { parts ->
                        spoken.add(parts)
                        VoiceTurnHandle(Uuid.random(), CompletableDeferred("reply"))
                    },
                    noSpeechTimeoutMs = 10_000,
                )
            },
        )
    }

    @Test
    fun onlyAsrSubmissionUsesSpokenPathForTheSameShortText() = runTest {
        val wake = Wake(backgroundScope)
        wake.driver.send("你好") {}
        runCurrent()
        assertEquals(listOf(UIMessagePart.Text("你好")), wake.sent.single())
        assertTrue(wake.spoken.isEmpty())
        wake.driver.listen()
        runCurrent()
        wake.state.value = wake.state.value.copy(voiceTurn = ASRVoiceTurn("turn", true, "你好"))
        runCurrent()
        assertEquals(wake.sent.single(), wake.spoken.single())
    }

    @Test
    fun summaryCancelsMicAndSubmitsFreshImageWithContextButNotDraftFiles() = runTest {
        val wake = Wake(backgroundScope)
        val driver = wake.driver
        val draft = UIMessagePart.Image("file:///draft.jpg")
        driver.addUserAttachments(listOf(draft))
        driver.listen()
        runCurrent()
        assertTrue(driver.state.value.listening)
        wake.manager.setSystemSource { byteArrayOf(1) }
        wake.page = PageTree(PageNode("article", "Read me", domain = "example.org"), "browser", "Headline")
        driver.summarizeCurrentPage()
        driver.summarizeCurrentPage()
        runCurrent()
        assertTrue(wake.disposed)
        assertTrue(wake.hidden)
        advanceTimeBy(100)
        runCurrent()
        assertFalse(wake.hidden)
        assertEquals(1, wake.screenshots)
        val parts = wake.sent.single()
        assertEquals(2, parts.size)
        assertEquals(UIMessagePart.Image("file:///frame3.jpg"), parts.first())
        val prompt = (parts.last() as UIMessagePart.Text).text
        assertTrue(prompt.startsWith("总结当前页面"))
        assertTrue("Read me" in prompt && "Headline" in prompt && "https://example.org/" in prompt)
        assertEquals(listOf(draft), driver.state.value.userAttachments)
        assertFalse(driver.state.value.pageBusy)
    }

    @Test
    fun protectedEmptyPageNeverReusesWakePixelsOrSendsABogusTurn() = runTest {
        val wake = Wake(backgroundScope)
        runCurrent()
        wake.manager.setSystemSource { byteArrayOf(1) }
        wake.protected = true
        wake.driver.summarizeCurrentPage()
        advanceTimeBy(100)
        runCurrent()
        assertFalse(wake.hidden)
        assertTrue(wake.sent.isEmpty())
        assertEquals("受保护页面无法读取屏幕内容", wake.driver.state.value.error)
        assertFalse(wake.driver.state.value.pageBusy)
        wake.driver.readCurrentHtml()
        advanceTimeBy(100)
        runCurrent()
        assertEquals("resource:${R.string.assistant_page_html_unavailable}", wake.driver.state.value.error)
        assertFalse(wake.driver.state.value.hasAttachments)
    }

    @Test
    fun textOnlyAndImageOnlySummariesRemainUseful() = runTest {
        val wake = Wake(backgroundScope)
        wake.protected = true
        wake.page = PageTree(PageNode("p", "Visible summary data"), "browser")
        wake.driver.summarizeCurrentPage()
        advanceTimeBy(100)
        runCurrent()
        assertTrue("Visible summary data" in (wake.sent.single().single() as UIMessagePart.Text).text)
        wake.page = null
        wake.protected = false
        wake.driver.summarizeCurrentPage()
        advanceTimeBy(100)
        runCurrent()
        assertEquals(UIMessagePart.Text("总结当前页面"), wake.sent.last().last())
        assertTrue(wake.sent.last().first() is UIMessagePart.Image)
    }

    @Test
    fun htmlStaysRemovableUntilFollowUpAndUsesTheDocumentPromptPath() = runTest {
        val wake = Wake(backgroundScope)
        val driver = wake.driver
        wake.page = PageTree(PageNode("article", "Visible article"), "webview")
        driver.readCurrentHtml()
        runCurrent()
        assertTrue(driver.state.value.isReadingHtml)
        assertFalse(driver.state.value.canSend("too early"))
        driver.send("too early") {}
        advanceTimeBy(100)
        val loaded = driver.state.first { !it.isReadingHtml }
        assertTrue(loaded.canSend("question"))
        assertTrue(wake.sent.isEmpty())
        assertEquals(0, wake.screenshots)
        assertTrue("<article>Visible article</article>" in wake.savedHtml.orEmpty())
        val file = loaded.userAttachments.single() as UIMessagePart.Document
        assertEquals("current-page.html", file.fileName)
        assertEquals("text/html", file.mime)
        assertTrue(file.url.startsWith("file:///"))
        driver.removeUserAttachment(file)
        runCurrent()
        assertEquals(listOf(file), wake.discarded)
        assertFalse(driver.state.value.hasAttachments)
        driver.readCurrentHtml()
        runCurrent()
        advanceTimeBy(100)
        driver.state.first { !it.isReadingHtml }
        driver.send("question") {}
        runCurrent()
        assertEquals(listOf(file, UIMessagePart.Text("question")), wake.sent.single())
        assertTrue(driver.state.value.userAttachments.isEmpty())
    }

    @Test
    fun documentChipAndTransformerAreWiredInProduction() {
        // The plain JVM android.jar cannot execute android.net.Uri or Compose. Guard those integration seams here.
        val source = File("src/main/java/me/rerere/rikkahub")
        val overlay = source.resolve("ui/assistant/UnifiedAssistantOverlay.kt").readText()
            .substringAfter("state.userAttachments.forEach").substringBefore("private fun AttachmentChip")
        assertTrue("driver.removeUserAttachment(part)" in overlay && "Text(part.fileName" in overlay)
        assertTrue("is UIMessagePart.Image -> AsyncImage" in overlay)
        val factory = source.resolve("data/ai/ChatRequestFactory.kt").readText()
        assertTrue("DocumentAsPromptTransformer," in factory && "transformers = inputTransformers" in factory)
        val transformer = source.resolve("data/ai/transformers/DocumentAsPromptTransformer.kt").readText()
        assertTrue("else -> file.readText()" in transformer && "UIMessagePart.Text(prompt)" in transformer)
    }

    @Test
    fun stoppingLongScreenshotFinishesExistingFramesAndAttachesPreview() = runTest {
        val finish = CompletableDeferred<Unit>()
        val wake = Wake(backgroundScope, LongScreenshotRunner { hide, stop, progress ->
            assertFalse(stop())
            hide { progress(2); null }
            finish.await()
            assertTrue(stop())
            LongScreenshotOutcome.Attached("file:///stitched.jpg", 2)
        })
        val driver = wake.driver
        driver.captureLongScreenshot()
        runCurrent()
        assertFalse(wake.hidden)
        assertTrue(driver.state.value.isCapturingLongScreenshot)
        assertTrue(driver.state.value.needsCard)
        assertFalse(driver.state.value.canSend("text"))
        assertEquals(2, driver.state.value.longScreenshotFrameCount)
        driver.stopLongScreenshot()
        finish.complete(Unit)
        runCurrent()
        assertFalse(driver.state.value.isCapturingLongScreenshot)
        assertEquals(0, driver.state.value.longScreenshotFrameCount)
        assertEquals(UIMessagePart.Image("file:///stitched.jpg"), driver.state.value.userAttachments.single())
        assertTrue(wake.sent.isEmpty())
    }

    @Test
    fun dismissalCancelsPendingCaptureAndRestoresOverlay() = runTest {
        val wake = Wake(backgroundScope)
        wake.driver.summarizeCurrentPage()
        assertTrue(wake.hidden)
        wake.driver.onHide()
        advanceTimeBy(100)
        runCurrent()
        assertFalse(wake.hidden)
        assertTrue(wake.sent.isEmpty())
        assertFalse(wake.driver.state.value.pageBusy)
    }

    @Test
    fun cancellationFailureAndSinglePageNoticeAreDistinct() = runTest {
        var result: LongScreenshotOutcome = LongScreenshotOutcome.Cancelled
        val driver = Wake(backgroundScope, LongScreenshotRunner { _, _, _ -> result }).driver
        driver.captureLongScreenshot()
        runCurrent()
        assertFalse(driver.state.value.hasAttachments)
        assertNull(driver.state.value.error)
        result = LongScreenshotOutcome.Failed("no screen")
        driver.captureLongScreenshot()
        runCurrent()
        assertEquals("no screen", driver.state.value.error)
        result = LongScreenshotOutcome.Attached("file:///single.jpg", 1, true, "only one page")
        driver.captureLongScreenshot()
        runCurrent()
        assertNull(driver.state.value.error)
        assertEquals("only one page", driver.state.value.pageNotice)
        assertTrue(driver.state.value.hasAttachments)
    }
}
