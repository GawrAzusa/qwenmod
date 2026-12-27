package me.rerere.rikkahub.ui.assistant

import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.assistant.AssistantVoicePhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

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
        assertEquals("Title look here now please inline val x = 1", cleanOrbReplyPreview(raw))
        assertEquals("user_id _", cleanOrbReplyPreview("user_id  _"))
        assertEquals("2 * 3 * 4", cleanOrbReplyPreview("2 * 3 * 4"))
        assertEquals("ok…", cleanOrbReplyPreview("ok😀 tail", 4))
        assertEquals(140, cleanOrbReplyPreview("字".repeat(150)).length)
        assertEquals("", cleanOrbReplyPreview("test", 0))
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
    fun identicalRepliesCanPopAgainOnEachNewTurn() {
        val event = requireNotNull(digest(finished))
        val dismissed = OrbReplyState().step(streaming).step(finished).dismiss(event)
        for (start in listOf(
            streaming,
            idle.copy(voicePhase = AssistantVoicePhase.LISTENING),
            idle.copy(voicePhase = AssistantVoicePhase.FINALIZING_ASR),
        )) {
            assertEquals(event, dismissed.step(start).step(finished).active(event))
        }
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
