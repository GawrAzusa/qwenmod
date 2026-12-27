package me.rerere.rikkahub.ui.assistant

import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.assistant.AssistantVoicePhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.uuid.Uuid

class AssistantOrbReplyBubbleTest {
    private val idle = GeminiAssistantUiState()
    private val finished = idle.copy(reply = listOf(UIMessagePart.Text("**hello**")))
    private val streaming = finished.copy(phase = AssistantPhase.STREAMING)
    private val tools = listOf(UIMessagePart.Tool("a", "lookup", "{}"), UIMessagePart.Tool("b", "save", "{}"))
    private fun digest(state: GeminiAssistantUiState) = orbReplyDigest(state) { count, first -> "$count: $first" }
    private fun OrbReplyState.step(state: GeminiAssistantUiState, pill: Boolean = true) = advance(pill, state, digest(state))

    @Test
    fun compactMarkdownKeepsLabelsAndCodeWithoutBreakingEmoji() {
        val raw = "  ## **Title**\n  [look here](https://example.org) __now__ *please* `inline`\n```kt\nval x = 1\n```\n"
        assertEquals("Title\nlook here now please inline\nval x = 1", cleanOrbReplyPreview(raw))
        assertEquals("user_id _", cleanOrbReplyPreview("user_id  _"))
        assertEquals("2 * 3 * 4", cleanOrbReplyPreview("2 * 3 * 4"))
        assertEquals("ok…", cleanOrbReplyPreview("ok😀 tail", 4))
        assertEquals("字".repeat(150), cleanOrbReplyPreview("字".repeat(150)))
        assertEquals("", cleanOrbReplyPreview("test", 0))
    }

    @Test
    fun digestKeepsFullParagraphsAndTheLastLineAcrossMessageParts() {
        val paragraph = "完整正文".repeat(80)
        val reply = listOf(
            UIMessagePart.Text("## **开头**\r\n\r\n  \t\r\n$paragraph\r[链接](https://example.org)\t  _说明_"),
            UIMessagePart.Text("```kt\r\nval user_id = 1\r\n```\r\n\r\n`最后`  __一行__😀"),
        )
        assertEquals("开头\n\n$paragraph\n链接 说明\nval user_id = 1\n\n最后 一行😀", digest(idle.copy(reply = reply))?.text)
    }

    @Test
    fun toolsBeatErrorsAndErrorsBeatTextButPartialRepliesAreSilent() {
        val error = finished.copy(error = "  offline ")
        val pending = streaming.copy(pendingTools = tools, error = "failed")
        assertEquals(OrbReplyDigest(OrbReplyDigest.Kind.TOOL, "2: lookup", "tool:a,b"), digest(pending))
        assertEquals(OrbReplyDigest(OrbReplyDigest.Kind.ERROR, "offline", "err:offline"), digest(error))
        assertEquals("hello", digest(finished)?.text)
        assertEquals(OrbReplyDigest.Kind.REPLY, digest(finished)?.kind)
        assertNull(digest(streaming.copy(error = "failed")))
        assertNull(digest(idle))
        assertNull(digest(idle.copy(reply = listOf(UIMessagePart.Text("```\n```"), UIMessagePart.Image("file:///test")))))
    }

    @Test
    fun minimizingDoesNotReplayCardContentsButBackgroundResultsPopOnlyOnce() {
        for (result in listOf(finished, streaming.copy(pendingTools = tools), finished.copy(error = "offline"))) {
            val event = requireNotNull(digest(result))
            val baseline = OrbReplyState().step(result, pill = false).step(result)
            assertNull(baseline.active(event))
            assertNull(baseline.step(result).active(event))
            val background = OrbReplyState().step(streaming).step(result)
            assertEquals(event, background.active(event))
            val dismissed = background.dismiss(event).step(result)
            assertNull(dismissed.active(event))
            assertNull(background.dismiss(event).step(result, pill = false).step(result).active(event))
        }
    }

    @Test
    fun firstPillFrameOnlySuppressesWhatWasAlreadyRenderedExpanded() {
        val done = idle.copy(reply = listOf(UIMessagePart.Text("done")))
        val event = requireNotNull(digest(done))
        val expanded = OrbReplyState().step(done, pill = false)
        assertNull(expanded.step(done).active(event))
        val generating = expanded.step(streaming, pill = false)
        assertEquals(event, generating.step(done).active(event))
    }

    @Test
    fun continuousCaptureCannotReplayASwipedReplyButGenerationCanRepeatItsText() {
        val done = idle.copy(continuousVoiceEnabled = true, reply = listOf(UIMessagePart.Text("好的")))
        val speaking = done.copy(phase = AssistantPhase.SPEAKING, voicePhase = AssistantVoicePhase.SPEAKING_TTS)
        val event = requireNotNull(digest(speaking))
        val popped = OrbReplyState().step(streaming).step(speaking)
        assertEquals(event, popped.active(event))
        var tracker = popped.dismiss(event)
        for (phase in listOf(
            AssistantVoicePhase.IDLE, AssistantVoicePhase.LISTENING, AssistantVoicePhase.FINALIZING_ASR,
            AssistantVoicePhase.CONNECTING, AssistantVoicePhase.LISTENING,
        )) {
            val capture = done.copy(voicePhase = phase)
            tracker = tracker.step(capture)
            assertNull(phase.name, tracker.active(digest(capture)))
        }
        assertEquals(event, tracker.step(done.copy(phase = AssistantPhase.THINKING)).step(done).active(event))
    }

    @Test
    fun pendingApprovalDoesNotResetItsOwnDismissalWhileGenerationIsSuspended() {
        val pending = streaming.copy(pendingTools = tools)
        val event = requireNotNull(digest(pending))
        val shown = OrbReplyState().step(streaming, pill = false).step(pending)
        assertEquals(event, shown.active(event))
        val dismissed = shown.dismiss(event).step(pending)
        assertNull(dismissed.active(event))
        assertEquals(event, dismissed.step(streaming).step(pending).active(event))
    }

    @Test
    fun differentTurnIdsDistinguishIdenticalRepliesEvenIfGenerationWasNeverObserved() {
        val first = finished.copy(userMessageId = Uuid.fromLongs(0, 1))
        val second = finished.copy(userMessageId = Uuid.fromLongs(0, 2))
        val dismissed = OrbReplyState().step(streaming).step(first).dismiss(requireNotNull(digest(first)))
        val next = requireNotNull(digest(second))
        assertEquals(next, dismissed.step(second).active(next))
    }

    @Test
    fun retryCanRepeatTheSameAsrErrorWithoutUnhidingTheSwipedReply() {
        val failed = finished.copy(voicePhase = AssistantVoicePhase.ERROR, error = "offline")
        val retry = finished.copy(voicePhase = AssistantVoicePhase.LISTENING)
        val error = requireNotNull(digest(failed))
        val dismissed = OrbReplyState().step(streaming).step(finished).dismiss(requireNotNull(digest(finished)))
        val shown = dismissed.step(failed)
        assertEquals(error, shown.active(error))
        val swiped = shown.dismiss(error).step(failed)
        assertNull(swiped.active(error))
        assertNull(swiped.step(retry).active(digest(retry)))
        assertEquals(error, swiped.step(retry).step(failed).active(error))
    }

    @Test
    fun orbAndBubbleAreSeparateTouchTargetsUntilDismissalAtEitherEdge() {
        val space = AssistantDragPhysics(IntSize(400, 800), IntRect(18, 32, 28, 40), imeBottom = 200)
        val size = IntSize(160, 100)
        val left = OrbBubbleLayout(IntRect(18, 32, 78, 92), space, 8)
        val right = OrbBubbleLayout(IntRect(312, 540, 372, 600), space, 8)
        assertEquals(286, left.availableWidth)
        assertEquals(286, right.availableWidth)
        assertEquals(listOf(left.orb, IntRect(86, 32, 246, 132)), left.touchableRects(size))
        assertEquals(listOf(right.orb, IntRect(144, 500, 304, 600)), right.touchableRects(size))
        assertEquals(listOf(left.orb, IntRect(96, 57, 176, 107)), left.touchableRects(size, 0.5f, 10f))
        assertEquals(listOf(right.orb, IntRect(214, 525, 294, 575)), right.touchableRects(size, 0.5f, -10f))
        assertEquals(listOf(right.orb, IntRect(120, 500, 280, 600)), right.touchableRects(size, translationX = -24f))
        val center = OrbBubbleLayout(IntRect(18, 250, 78, 310), space, 8)
        assertEquals(230, center.position(size).y)
        for (layout in listOf(left, right)) assertEquals(listOf(layout.orb), layout.touchableRects(IntSize.Zero))
    }

    @Test
    fun swipeUsesEitherDistanceOrVelocityInBothDirectionsAtDisplayDensity() {
        assertEquals(0f, orbSwipeDirection(95f, 1039f, 2f), 0f)
        assertEquals(-1f, orbSwipeDirection(-96f, 0f, 2f), 0f)
        assertEquals(1f, orbSwipeDirection(4f, 1040f, 2f), 0f)
        assertEquals(-1f, orbSwipeDirection(-4f, -520f, 1f), 0f)
    }
}