package me.rerere.rikkahub.ui.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiAssistantUiStateTest {
    @Test
    fun voiceReplyLabelSeparatesTheSettingFromItsValue() {
        val state = GeminiAssistantUiState()
        assertEquals("语音回复：关", state.voiceReplyLabel)
        assertEquals("语音回复：开", state.copy(ttsEnabled = true).voiceReplyLabel)
    }

    @Test
    fun glowIsSubtleAtRestAndTracksOnlyLiveMicrophoneLevels() {
        val idle = GeminiAssistantUiState(audioLevel = 1f)
        assertTrue(idle.glowAlpha in 0.18f..0.24f)
        for (phase in listOf(AssistantPhase.THINKING, AssistantPhase.STREAMING)) {
            assertTrue(idle.copy(phase = phase).glowAlpha in 0.55f..0.85f)
        }
        val listening = idle.copy(phase = AssistantPhase.LISTENING)
        assertEquals(0.55f, listening.copy(audioLevel = -1f).glowAlpha, 0.001f)
        assertEquals(0.70f, listening.copy(audioLevel = 0.5f).glowAlpha, 0.001f)
        assertEquals(0.85f, listening.copy(audioLevel = 2f).glowAlpha, 0.001f)
    }

    @Test
    fun wakeAndRestoreNeverSummonIme() {
        val wake = AssistantPanel()
        assertEquals(AssistantMode.LISTENING_CAPSULE, wake.mode)
        assertFalse(wake.keyboard)
        assertEquals(wake, wake.minimize().restore())
        val card = wake.expand()
        assertEquals(AssistantMode.EXPANDED_CARD, card.mode)
        assertFalse(card.keyboard)
        val typing = card.toggleKeyboard()
        assertTrue(typing.keyboard)
        val pill = typing.minimize()
        assertEquals(AssistantMode.MINIMIZED_PILL, pill.mode)
        assertFalse(pill.keyboard)
        assertEquals(card, pill.restore())
        assertEquals(card, typing.toggleKeyboard())
    }
}
