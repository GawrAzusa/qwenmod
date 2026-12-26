package me.rerere.rikkahub.ui.assistant

import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.assistant.AssistantVoicePhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiAssistantUiStateTest {
    @Test
    fun voiceSettingUsesDistinctLocalizedLabels() {
        val state = GeminiAssistantUiState()
        assertEquals(R.string.assistant_overlay_voice_off, state.voiceReplyLabel)
        assertEquals(R.string.assistant_overlay_voice_on, state.copy(ttsEnabled = true).voiceReplyLabel)
    }

    @Test
    fun auroraUsesBoundedAudioAndLoopsAcrossAllActivePhases() {
        for (phase in AssistantPhase.entries) {
            val silent = auroraUniforms(phase, -1f, 0f)
            val loud = auroraUniforms(phase, 2f, 0f)
            assertEquals(0f, silent.amplitude, 0f)
            assertEquals(1f, loud.amplitude, 0f)
            assertEquals(silent, auroraUniforms(phase, Float.NaN, 0f))
            assertEquals(loud.intensity, auroraUniforms(phase, 1f, 1f).intensity, 0.0001f)
            if (phase == AssistantPhase.IDLE) assertEquals(0f, loud.intensity, 0f)
            else assertTrue(loud.intensity > 0f)
            if (phase == AssistantPhase.LISTENING || phase == AssistantPhase.SPEAKING) {
                assertTrue(loud.intensity > silent.intensity)
            }
            var previous = loud.intensity
            for (step in 1..256) {
                val u = auroraUniforms(phase, 1f, step / 256f)
                assertTrue(u.intensity in 0f..1f)
                assertEquals(previous, u.intensity, 0.01f)
                previous = u.intensity
            }
        }
    }

    @Test
    fun typingAttachmentsMenuAndStatusChooseTheCardButMinimizationWins() {
        val wake = GeminiAssistantUiState(phase = AssistantPhase.LISTENING, partialTranscript = "hello")
        assertEquals(AssistantMode.LISTENING_CAPSULE, wake.mode("  ", false, false))
        assertEquals(AssistantMode.EXPANDED_CARD, wake.mode("draft", false, false))
        assertEquals(AssistantMode.EXPANDED_CARD, wake.mode("", true, false))
        for (card in listOf(
            wake.copy(transcript = "hello"), wake.copy(phase = AssistantPhase.THINKING),
            wake.copy(awaitingScreenDecision = true), wake.copy(isSharing = true), wake.copy(error = "failure"),
            wake.copy(userAttachments = listOf(UIMessagePart.Image("file:///one.jpg"))),
            wake.copy(reply = listOf(UIMessagePart.Text("reply"))),
        )) {
            assertEquals(AssistantMode.EXPANDED_CARD, card.mode("", false, false))
            assertEquals(AssistantMode.MINIMIZED_PILL, card.mode("", false, true))
        }
    }

    @Test
    fun compactAndExpandedReplyCapsUseUsableHeightAndDetectOverflow() {
        assertEquals(180f, replyHeightDp(300f, false), 0f)
        assertEquals(198f, replyHeightDp(600f, false), 0.001f)
        assertEquals(220f, replyHeightDp(1280f, false), 0f)
        assertEquals(320f, replyHeightDp(300f, true), 0f)
        assertEquals(544f, replyHeightDp(800f, true), 0.001f)
        assertFalse(canExpandReply("x".repeat(180), false))
        assertTrue(canExpandReply("x".repeat(181), false))
        assertFalse(canExpandReply("a\nb\nc\nd\ne", false))
        assertTrue(canExpandReply("a\nb\nc\nd\ne\nf", false))
        assertTrue(canExpandReply("", true))
    }

    @Test
    fun attachmentOnlyIsSendableUnlessBusy() {
        val wake = GeminiAssistantUiState()
        assertFalse(wake.canSend("   "))
        val attached = wake.copy(userAttachments = listOf(UIMessagePart.Document("file:///code", "code.kt")))
        assertTrue(attached.canSend(""))
        assertFalse(attached.copy(phase = AssistantPhase.STREAMING).canSend(""))
        assertFalse(attached.copy(voicePhase = AssistantVoicePhase.FINALIZING_ASR).canSend(""))
    }

    @Test
    fun recognitionAndGenerationAreIndependent() {
        for (phase in listOf(AssistantPhase.THINKING, AssistantPhase.STREAMING)) {
            val chat = GeminiAssistantUiState(phase = phase)
            val listening = chat.copy(voicePhase = AssistantVoicePhase.LISTENING)
            assertTrue(listening.listening)
            assertTrue(listening.generating)
            assertFalse(listening.voiceBusy)
            assertTrue(chat.copy(voicePhase = AssistantVoicePhase.CONNECTING).voiceBusy)
            assertTrue(chat.copy(voicePhase = AssistantVoicePhase.FINALIZING_ASR).voiceBusy)
            assertFalse(chat.listening)
        }
    }
}
