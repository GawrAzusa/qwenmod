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
    fun haloAndEdgeBreatheSmoothlyAndBrightenWithStrength() {
        val idle = GeminiAssistantUiState()
        val strengths = listOf(
            idle.glowAlpha,
            idle.copy(phase = AssistantPhase.LISTENING, audioLevel = 0f).glowAlpha,
            idle.copy(phase = AssistantPhase.STREAMING).glowAlpha,
            idle.copy(phase = AssistantPhase.LISTENING, audioLevel = 1f).glowAlpha,
        )
        for (strength in strengths) {
            val mid = computeGlowAlphas(strength, 0f)
            val peak = computeGlowAlphas(strength, 0.125f)
            val trough = computeGlowAlphas(strength, 0.375f)
            assertTrue("halo: $peak, $mid, $trough", peak.first > mid.first && mid.first > trough.first)
            assertTrue("edge: $peak, $mid, $trough", peak.second > mid.second && mid.second > trough.second)
            assertEquals(mid, computeGlowAlphas(strength, 1f))
            assertEquals(peak, computeGlowAlphas(strength, 0.625f))

            // Sample the full orbit, including the wrap, to catch abrupt steps.
            var previous = mid
            for (step in 1..256) {
                val current = computeGlowAlphas(strength, step / 256f)
                assertTrue(current.first in 0..255 && current.second in 0..255)
                assertTrue(current.first - previous.first in -3..3)
                assertTrue(current.second - previous.second in -3..3)
                previous = current
            }
        }
        strengths.map { computeGlowAlphas(it, 0.125f) }.zipWithNext { lower, higher ->
            assertTrue(lower.first < higher.first && lower.second < higher.second)
        }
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
