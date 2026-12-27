package me.rerere.rikkahub.ui.assistant

import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.assistant.AssistantVoicePhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiAssistantUiStateTest {
    @Test
    fun speechVisualsGateNoiseAndExpandConversationalLevels() {
        for (raw in listOf(Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY, -1f, 0.20f, 0.24f)) {
            assertEquals(0f, speechVisualLevel(raw), 0f)
        }
        assertEquals(0.4375f, speechVisualLevel(0.38f), 0.0001f)
        assertEquals(0.75f, speechVisualLevel(0.52f), 0.0001f)
        assertEquals(1f, speechVisualLevel(0.80f), 0f)
        assertTrue(speechVisualLevel(0.74f) > 0.85f)
        assertTrue(speechVisualLevel(0.78f) in 0.95f..1f)
        assertEquals(1f, speechVisualLevel(1.5f), 0f)
        val levels = (0..100).map { speechVisualLevel(it / 100f) }
        assertTrue(levels.zipWithNext().all { (a, b) -> a <= b })
    }

    @Test
    fun cardAndOrbHaveQuietIdleBarsAndStrongCenterPeaks() {
        assertEquals(0.524899f, waveformBarHeight(1f, 0.3f, 2, 5), 0.00001f)
        assertEquals(0.376975f, waveformBarHeight(1f, 0.3f, 4, 9), 0.00001f)
        for (bars in listOf(5, 9)) {
            fun peak(raw: Float, index: Int) = (0..360).maxOf { step ->
                waveformBarHeight(speechVisualLevel(raw), (step * Math.PI / 180).toFloat(), index, bars)
            }
            val quiet = peak(0.20f, bars / 2)
            for (i in 0 until bars) {
                assertEquals(
                    waveformBarHeight(0.75f, 0.3f, i, bars),
                    waveformBarHeight(0.75f, (0.3 + 2 * Math.PI).toFloat(), i, bars), 0.00001f,
                )
            }
            val loud = peak(0.78f, bars / 2)
            assertTrue(quiet in 0.12f..0.181f)
            assertTrue(loud >= 4.5f * quiet)
            assertTrue(loud in 0.86f..0.921f)
            assertTrue(loud > peak(0.78f, 0))
            assertTrue(loud > peak(0.78f, bars - 1))
        }
    }

    @Test
    fun glowOnlyRequestsFramesForActiveWorkOrAudibleSpeech() {
        assertFalse(speechCarrierActive(0f))
        assertFalse(speechCarrierActive(0.005f))
        assertTrue(speechCarrierActive(0.0051f))
        assertFalse(shouldAnimateGlow(AssistantPhase.IDLE, 1f, pausedForUser = false))
        assertFalse(shouldAnimateGlow(AssistantPhase.LISTENING, 0f, pausedForUser = false))
        assertFalse(shouldAnimateGlow(AssistantPhase.LISTENING, 0.005f, pausedForUser = false))
        assertTrue(shouldAnimateGlow(AssistantPhase.LISTENING, 0.01f, pausedForUser = false))
        for (phase in listOf(AssistantPhase.THINKING, AssistantPhase.STREAMING, AssistantPhase.SPEAKING)) {
            assertTrue(shouldAnimateGlow(phase, 0f, pausedForUser = false))
        }
        for (phase in AssistantPhase.entries) assertFalse(shouldAnimateGlow(phase, 1f, pausedForUser = true))
        val thinking = GeminiAssistantUiState(phase = AssistantPhase.THINKING)
        assertFalse(thinking.pausedForUser)
        val pending = listOf(UIMessagePart.Tool("call", "lookup", "{}"))
        for (waiting in listOf(thinking.copy(pendingTools = pending), thinking.copy(awaitingScreenDecision = true))) {
            assertTrue(waiting.generating)
            assertFalse(shouldAnimateGlow(waiting.phase, 1f, waiting.pausedForUser))
        }
        assertFalse(OverlayActivity(generating = true, pendingTools = true).animateOrb)
        assertTrue(OverlayActivity(generating = true).animateOrb)
        assertFalse(OverlayActivity(listening = true, audioLevel = 0.2f).animateOrb)
        assertTrue(OverlayActivity(listening = true, audioLevel = 0.7f).animateOrb)
    }

    @Test
    fun glowRejectsMicroNoiseButMapsQuietSpeechExactlyOnce() {
        for (raw in listOf(Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY, -1f, 0f, 0.14f, 0.141f)) {
            assertEquals(0f, glowSpeechVisualLevel(raw), 0f)
        }
        for (sample in 150..160) assertEquals(0f, glowSpeechVisualLevel(sample / 1000f), 0f)
        assertEquals(0.074074f, glowSpeechVisualLevel(0.22f), 0.00001f)
        assertEquals(0.376157f, glowSpeechVisualLevel(0.34f), 0.00001f)
        assertEquals(0.794416f, glowSpeechVisualLevel(0.48f), 0.00001f)
        assertEquals(1f, glowSpeechVisualLevel(0.62f), 0f)
        for (level in listOf(0f, 0.08f, glowSpeechVisualLevel(0.28f), glowSpeechVisualLevel(0.40f), 1f)) {
            val uniforms = auroraUniforms(AssistantPhase.LISTENING, level, 0.125f)
            assertEquals(level, uniforms.amplitude, 0f)
            assertEquals(0.28f + 0.72f * level, uniforms.intensity, 0.0001f)
        }
    }

    @Test
    fun glowRetargetsWithoutCrossingTheNewLevelAndSettlesToSilence() {
        val loud = glowSpeechVisualLevel(0.55f)
        val quiet = glowSpeechVisualLevel(0.30f)
        var level = 0f
        repeat(10) { level = stepGlowEnvelope(level, loud, 10f) }
        // The 90 ms attack already puts us above the new target after 100 ms.
        assertEquals(0.632169f, level, 0.00001f)
        var rising = 0.224f // The interrupted spring's value in the original regression.
        repeat(20) {
            val previous = level
            level = stepGlowEnvelope(level, quiet, 10f)
            assertTrue(level in quiet..previous)
            val lower = rising
            rising = stepGlowEnvelope(rising, quiet, 10f)
            assertTrue(rising in lower..quiet)
        }
        assertEquals(0.421325f, level, 0.00001f)
        assertEquals(quiet, rising, 0f)
        repeat(120) { level = stepGlowEnvelope(level, 0f, 10f) }
        assertEquals(0f, level, 0f)
        assertFalse(shouldAnimateGlow(AssistantPhase.LISTENING, level, pausedForUser = false))
    }

    @Test
    fun auroraParksAtTheCurrentAngleAndLimitsResumeGaps() {
        val phase = 0.43f
        assertEquals(phase, advanceAuroraPhase(phase, 0f), 0f)
        assertEquals(phase + 0.01f, advanceAuroraPhase(phase, 52f), 0.00001f)
        assertEquals(phase + 64f / 5200f, advanceAuroraPhase(phase, 60000f), 0.00001f)
        assertEquals(0.005f, advanceAuroraPhase(0.995f, 52f), 0.00001f)
    }

    @Test
    fun voiceSettingUsesDistinctLocalizedLabels() {
        val state = GeminiAssistantUiState()
        assertEquals(R.string.assistant_overlay_voice_off, state.voiceReplyLabel)
        assertEquals(R.string.assistant_overlay_voice_on, state.copy(ttsEnabled = true).voiceReplyLabel)
        assertEquals(R.string.assistant_overlay_continuous_voice_off, state.continuousVoiceLabel)
        assertEquals(R.string.assistant_overlay_continuous_voice_on, state.copy(continuousVoiceEnabled = true).continuousVoiceLabel)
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
        assertEquals(AssistantMode.MINIMIZED_PILL, GeminiAssistantUiState().mode("", false, true))
        assertEquals(AssistantMode.MINIMIZED_PILL, wake.mode("draft", true, true))
        assertEquals(AssistantMode.EXPANDED_CARD, wake.copy(awaitingScreenDecision = true).mode("", false, true))
        for (card in listOf(
            wake.copy(transcript = "hello"), wake.copy(phase = AssistantPhase.THINKING),
            wake.copy(pendingTools = listOf(UIMessagePart.Tool("id", "test", "{}"))),
            wake.copy(isSharing = true), wake.copy(error = "failure"),
            wake.copy(userAttachments = listOf(UIMessagePart.Image("file:///one.jpg"))),
            wake.copy(reply = listOf(UIMessagePart.Text("reply"))),
        )) {
            assertEquals(AssistantMode.EXPANDED_CARD, card.mode("", false, false))
            assertEquals(AssistantMode.MINIMIZED_PILL, card.mode("", false, true))
        }
    }

    @Test
    fun newMenuAndActiveCardsKeepTheSameFrameAndUsableEditorWidth() {
        assertEquals(26.dp, AssistantCardCornerRadius)
        assertEquals(16.dp, AssistantCardHorizontalPadding)
        assertEquals(6.dp, AssistantHeaderTopPadding)
        assertEquals(10.dp, AssistantCardBottomPadding)
        assertEquals(4.dp, AssistantActionSpacing)
        val empty = GeminiAssistantUiState()
        val modes = listOf(
            empty.mode("", false, false), empty.mode("", true, false),
            empty.copy(transcript = "sent").mode("", false, false),
        )
        for ((width, minEditor) in listOf(320 to 115, 360 to 150)) {
            for (scale in listOf(1f, 1.25f, 2.625f, 3f)) with(Density(scale)) {
                val display = AssistantDragPhysics(IntSize(width.dp.roundToPx(), 1920), IntRect.Zero, imeBottom = 0)
                val card = modes.map { display.surfaceWidth(it, scale) }.distinct().single()
                val editor = card - 2 * AssistantCardHorizontalPadding.roundToPx() -
                    4 * AssistantInlineActionSize.roundToPx() - 2 * AssistantActionSpacing.roundToPx() -
                    AssistantInlineInputInset.roundToPx()
                assertTrue(editor >= minEditor.dp.toPx())
            }
        }
    }

    @Test
    fun compactAndExpandedReplyCapsUseUsableHeightAndDetectOverflow() {
        assertEquals(108f, replyHeightDp(300f, false), 0f)
        assertEquals(122f, replyHeightDp(800f, false), 0.001f)
        assertEquals(135f, replyHeightDp(850f, false), 0.001f)
        assertEquals(136f, replyHeightDp(920f, false), 0f)
        assertEquals(196f, replyHeightDp(300f, true), 0f)
        assertEquals(296.5f, replyHeightDp(850f, true), 0.001f)
        assertEquals(320f, replyHeightDp(920f, true), 0f)
        assertFalse(canExpandReply("x".repeat(110), false))
        assertTrue(canExpandReply("x".repeat(111), false))
        assertFalse(canExpandReply("a\nb\nc", false))
        assertTrue(canExpandReply("a\nb\nc\nd", false))
        assertTrue(canExpandReply("", true))
    }

    @Test
    fun draftIsMultilineOnlyForLongTextOrExplicitLineBreaks() {
        assertFalse(shouldUseMultilineComposer(""))
        assertFalse(shouldUseMultilineComposer("文".repeat(24)))
        assertTrue(shouldUseMultilineComposer("文".repeat(25)))
        assertTrue(shouldUseMultilineComposer("a\n"))
    }

    @Test
    fun wakeAndLiveDictationKeepTheInputAboveTheActions() {
        assertTrue(shouldUseTwoRowComposer(compact = true, listening = false, draft = ""))
        assertTrue(shouldUseTwoRowComposer(compact = true, listening = true, draft = ""))
        assertTrue(shouldUseTwoRowComposer(compact = false, listening = true, draft = "short"))
    }

    @Test
    fun idleCardKeepsOneRowUntilEnterOrTheDraftLengthThreshold() {
        fun twoRows(draft: String) = shouldUseTwoRowComposer(compact = false, listening = false, draft = draft)
        assertFalse(twoRows(""))
        assertFalse(twoRows("short"))
        assertFalse(twoRows("文".repeat(24)))
        assertTrue(twoRows("short\n"))
        assertTrue(twoRows("文".repeat(25)))
    }

    @Test
    fun readingBarRequiresScrollAndNeverHidesActiveControls() {
        fun slim(
            scroll: Int = 25,
            activity: OverlayActivity = OverlayActivity(),
            focused: Boolean = false,
            menu: Boolean = false,
            draft: String = "",
            attachments: Boolean = false,
            dismissed: Boolean = false,
        ) = shouldUseReadingSlimBar(scroll, activity, focused, menu, draft, attachments, dismissed)

        assertFalse(slim(scroll = 24))
        assertTrue(slim(scroll = 25))
        assertFalse(slim(activity = OverlayActivity(generating = true)))
        assertFalse(slim(activity = OverlayActivity(listening = true)))
        assertFalse(slim(focused = true))
        assertFalse(slim(menu = true))
        assertFalse(slim(draft = " "))
        assertFalse(slim(attachments = true))
        assertFalse(slim(dismissed = true))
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

    @Test
    fun screenStaysOnOnlyWhileTheAssistantIsWorking() {
        val idle = GeminiAssistantUiState()
        val thinking = idle.copy(phase = AssistantPhase.THINKING, voicePhase = AssistantVoicePhase.THINKING_STREAMING)
        for (working in listOf(
            thinking,
            idle.copy(phase = AssistantPhase.STREAMING),
            idle.copy(phase = AssistantPhase.SPEAKING),
            idle.copy(voicePhase = AssistantVoicePhase.CONNECTING),
            idle.copy(voicePhase = AssistantVoicePhase.LISTENING),
            idle.copy(voicePhase = AssistantVoicePhase.FINALIZING_ASR),
        )) assertTrue(working.toString(), working.keepScreenOn(readingAloud = false))
        val pending = listOf(UIMessagePart.Tool("tool", "lookup", "{}"))
        for (waiting in listOf(
            idle,
            idle.copy(voicePhase = AssistantVoicePhase.ERROR),
            thinking.copy(pendingTools = pending),
            thinking.copy(awaitingScreenDecision = true),
        )) {
            assertFalse(waiting.toString(), waiting.keepScreenOn(readingAloud = false))
            assertTrue(waiting.toString(), waiting.keepScreenOn(readingAloud = true))
        }
    }
}