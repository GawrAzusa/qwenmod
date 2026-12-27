package me.rerere.rikkahub.ui.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeScreenEdgeAuroraTest {
    @Test
    fun surgeCoversWakeAndGivesWayToVoiceWithoutAddingBrightness() {
        assertEquals(1720, WakeSurgeMs)
        for (step in 0..100) {
            val level = step / 100f
            val ambient = edgeAuroraEnvelope(AssistantPhase.LISTENING, true, level, false).ambientTarget
            assertEquals(0.36f + 0.28f * level, ambient, 0.0001f)
            assertEquals(0.82f, edgeAuroraIntensity(0.82f, ambient, false, false), 0f)
            assertEquals(ambient, edgeAuroraIntensity(0f, ambient, false, false), 0f)
            assertTrue(edgeAuroraIntensity(1f - level, ambient, false, false) in 0f..1f)
        }
    }

    @Test
    fun onlyFiniteNormalizedAudioReachesTheShader() {
        fun sample(level: Float) = edgeAuroraEnvelope(AssistantPhase.IDLE, true, level, false)
        for (invalid in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, -1f)) {
            assertEquals(EdgeAuroraEnvelope(0f, 0.36f), sample(invalid))
        }
        assertEquals(1f, sample(2f).amplitude, 0f)
        assertEquals(0.64f, sample(2f).ambientTarget, 0.0001f)
    }

    @Test
    fun captureAndMaximizeOverrideEvenPeakWakeLight() {
        assertEquals(0f, edgeAuroraIntensity(1f, 0.64f, true, false), 0f)
        assertEquals(0f, edgeAuroraIntensity(1f, 0.64f, false, true), 0f)
    }

    @Test
    fun thinkingGlowsButReadingAndMinimizedStatesLetTheClockStop() {
        assertEquals(0.30f, edgeAuroraEnvelope(AssistantPhase.THINKING, false, 1f, false).ambientTarget, 0f)
        for (phase in listOf(AssistantPhase.IDLE, AssistantPhase.STREAMING, AssistantPhase.SPEAKING)) {
            val ambient = edgeAuroraEnvelope(phase, false, 1f, false).ambientTarget
            assertEquals(0f, edgeAuroraIntensity(0f, ambient, false, false), 0f)
        }
        assertEquals(0f, edgeAuroraEnvelope(AssistantPhase.LISTENING, true, 1f, true).ambientTarget, 0f)
        assertEquals(0f, edgeAuroraEnvelope(AssistantPhase.THINKING, false, 0f, true).ambientTarget, 0f)
    }
}
