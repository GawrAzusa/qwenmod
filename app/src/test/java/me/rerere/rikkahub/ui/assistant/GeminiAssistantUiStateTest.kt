package me.rerere.rikkahub.ui.assistant

import androidx.compose.ui.unit.dp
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
    fun onlyListeningAndGeneratingHaveAHalo() {
        for (phase in AssistantPhase.entries) {
            val state = GeminiAssistantUiState(phase = phase)
            val strength = glowStrength(state.listening, state.generating, 1f)
            when (phase) {
                AssistantPhase.LISTENING -> assertEquals(0.85f, strength, 0.001f)
                AssistantPhase.THINKING, AssistantPhase.STREAMING -> assertEquals(0.65f, strength, 0.001f)
                else -> {
                    assertEquals(0f, strength, 0f)
                    assertEquals(0 to 15, computeGlowAlphas(strength, 0.125f))
                    assertEquals(0 to 15, computeGlowAlphas(strength, 0.375f))
                }
            }
        }
        assertEquals(0.55f, glowStrength(true, false, -1f), 0.001f)
        assertEquals(0.70f, glowStrength(true, false, 0.5f), 0.001f)
        assertEquals(0.85f, glowStrength(true, false, 2f), 0.001f)
    }

    @Test
    fun haloAndTonalWashBreatheSmoothlyAndBrightenWithStrength() {
        val strengths = listOf(0.55f, 0.65f, 0.85f, 1f)
        for (strength in strengths) {
            val mid = computeGlowAlphas(strength, 0f)
            val peak = computeGlowAlphas(strength, 0.125f)
            val trough = computeGlowAlphas(strength, 0.375f)
            assertTrue("halo: $peak, $mid, $trough", peak.first > mid.first && mid.first > trough.first)
            assertTrue("wash: $peak, $mid, $trough", peak.second > mid.second && mid.second > trough.second)
            assertEquals(mid, computeGlowAlphas(strength, 1f))
            assertEquals(peak, computeGlowAlphas(strength, 0.625f))

            // Sample the full orbit, including the wrap, to catch abrupt steps.
            var previous = mid
            for (step in 1..256) {
                val current = computeGlowAlphas(strength, step / 256f)
                assertTrue(current.first in 1..82 && current.second in 20..61)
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
    fun conversationAndConfirmationExpandButListeningAloneStaysCompact() {
        val wake = AssistantPanel()
        assertEquals(AssistantMode.LISTENING_CAPSULE, wake.mode)
        assertEquals(wake, wake.minimize().restore())
        val card = wake.expand()
        assertEquals(AssistantMode.EXPANDED_CARD, card.mode)
        assertEquals(AssistantMode.MINIMIZED_PILL, card.minimize().mode)
        assertEquals(card, card.minimize().restore())
        val state = GeminiAssistantUiState(phase = AssistantPhase.LISTENING, partialTranscript = "hello")
        assertFalse(state.needsCard)
        assertTrue(state.copy(transcript = "hello").needsCard)
        assertTrue(state.copy(phase = AssistantPhase.THINKING).needsCard)
        assertTrue(state.copy(awaitingScreenDecision = true).needsCard)
        assertTrue(state.copy(isSharing = true).needsCard)
    }

    @Test
    fun queueSendRequiresBothHostSupportAndNonBlankDraftDuringGeneration() {
        assertTrue(showOverlaySend(false, false, ""))
        assertFalse(showOverlaySend(true, false, "reply"))
        assertFalse(showOverlaySend(true, true, "  "))
        assertTrue(showOverlaySend(true, true, "reply"))
    }

    @Test
    fun measuredBarReservesPlusOnlyWhenNeededAndDoesNotSkipPriorities() {
        val widths = listOf(100, 120, 50)
        fun fit(space: Int, primary: Int? = 90) = inlineActionCount(space, primary, widths, plus = 40, spacing = 6)
        assertEquals(2, inlineActionCount(500, 90, widths, plus = 40, spacing = 6, trayOpen = true))
        assertEquals(3, fit(378))
        assertEquals(2, fit(377))
        assertEquals(1, fit(300))
        assertEquals(1, fit(242))
        assertEquals(0, fit(241))
        assertEquals(0, fit(90))
        assertEquals(3, fit(282, null))
        assertEquals(1, fit(146, null))
        assertEquals(0, inlineActionCount(0, null, emptyList(), 40, 6))
    }

    @Test
    fun trayUsesOnlyOccupiedColumnsAndRespectsItsWidthCap() {
        assertEquals(2, overlayTrayColumns(4, wide = false))
        assertEquals(4, overlayTrayColumns(4, wide = true))
        for (wide in listOf(false, true)) {
            assertEquals(1, overlayTrayColumns(0, wide)) // outgoing empty tray during exit animation
            for (count in 1..3) assertEquals(count, overlayTrayColumns(count, wide))
            assertEquals(if (wide) 4 else 3, overlayTrayColumns(5, wide))
        }
    }

    @Test
    fun floatingReadAndOpenPromoteInOrderAcrossNarrowCompactAndExpandedWidths() {
        // Subtract card padding, stop + send, and right-cluster clearance before promotion.
        fun promoted(width: Int) = inlineActionCount(
            available = width - 28 - 88 - 24, primary = 90, secondary = listOf(106, 154), plus = 40, spacing = 6,
        )
        assertEquals(0, promoted(296))
        assertEquals(1, promoted(416))
        assertEquals(2, promoted(655))
        assertEquals(0, inlineActionCount(260, 90, listOf(140, 32), 40, 6))
    }

    @Test
    fun onlyQueueCapableHostsCanSendAnAttachedScreenWhileStreaming() {
        assertTrue(showOverlaySend(true, true, "", hasAttachment = true))
        assertFalse(showOverlaySend(true, false, "", hasAttachment = true))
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

    @Test
    fun capsuleAndShortImeReserveControlsBeforeHistoryOrLongDrafts() {
        val capsule = OverlayViewport(600.dp, capsule = true, trayOpen = false)
        assertTrue(capsule.inlineControls)
        assertEquals(1, capsule.maxLines)
        assertEquals(92.dp, capsule.handleHeight + capsule.inputLimit + capsule.actionReserve + capsule.bottom)
        val short = OverlayViewport(108.dp, capsule = false, trayOpen = false)
        assertTrue(short.singleActionRow)
        assertEquals(2, short.maxLines)
        assertEquals(48.dp, short.inputLimit)
        assertEquals(40.dp, 108.dp - short.inputLimit - short.handleHeight - short.bottom)
        for (height in listOf(136, 180, 220, 240, 320, 360, 600)) {
            val tray = OverlayViewport(height.dp, capsule = false, trayOpen = true)
            val header = if (tray.inlineControls) 0.dp else 48.dp
            val spare = height.dp - tray.handleHeight - header - tray.bottom - tray.inputLimit - tray.actionReserve
            assertTrue(spare >= 96.dp)
        }
        assertEquals(4, OverlayViewport(600.dp, capsule = false, trayOpen = false).maxLines)
    }
}
