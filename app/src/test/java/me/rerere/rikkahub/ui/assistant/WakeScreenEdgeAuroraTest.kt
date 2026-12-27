package me.rerere.rikkahub.ui.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeScreenEdgeAuroraTest {
    @Test
    fun singleSurgeRisesCrestsAndFadesWithTheEntrance() {
        assertEquals(1280, WakeSurgeMs)
        assertEquals(0f, edgeAuroraIntensity(0f), 0f)
        assertEquals(1f, edgeAuroraIntensity(260f), 0.0001f)
        assertEquals(0.82f, edgeAuroraIntensity(720f), 0.0001f)
        assertTrue(edgeAuroraIntensity(960f) in 0.01f..0.81f)
        var previous = 0f
        for (ms in 1..WakeSurgeMs) {
            val value = edgeAuroraIntensity(ms.toFloat())
            assertTrue(value in 0f..1f)
            val change = if (ms <= WakeRiseMs) value - previous else previous - value
            assertTrue("$ms ms: $previous -> $value", change >= -0.00001f)
            previous = value
        }
    }

    @Test
    fun noEdgeAfterEntrance() {
        // The clock is the only input: listening, thinking and playback cannot restart it.
        for (ms in listOf(1280f, 1500f, 4800f, 60_000f)) {
            assertEquals(0f, edgeAuroraIntensity(ms), 0f)
        }
    }
}
