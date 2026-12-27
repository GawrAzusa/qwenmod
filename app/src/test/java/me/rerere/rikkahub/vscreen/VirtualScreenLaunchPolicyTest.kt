package me.rerere.rikkahub.vscreen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualScreenLaunchPolicyTest {

    @Test
    fun `expected orientation follows created display size`() {
        assertEquals(false, VirtualScreenLaunchPolicy.expectedLandscape(1080, 2400))
        assertEquals(true, VirtualScreenLaunchPolicy.expectedLandscape(2288, 1080))
        assertEquals(null, VirtualScreenLaunchPolicy.expectedLandscape(1080, 1080))
    }

    @Test
    fun `task orientation parses configuration values`() {
        assertEquals(false, VirtualScreenLaunchPolicy.orientationLandscape(1))
        assertEquals(true, VirtualScreenLaunchPolicy.orientationLandscape(2))
        assertEquals(null, VirtualScreenLaunchPolicy.orientationLandscape(0))
    }

    @Test
    fun `stale reuse resets when task orientation differs from new display`() {
        assertTrue(
            VirtualScreenLaunchPolicy.shouldResetStaleOrientation(
                taskLandscape = true,
                expectedLandscape = false,
                manifestLandscape = null,
            )
        )
        assertTrue(
            VirtualScreenLaunchPolicy.shouldResetStaleOrientation(
                taskLandscape = false,
                expectedLandscape = true,
                manifestLandscape = null,
            )
        )
    }

    @Test
    fun `matching orientation is kept`() {
        assertFalse(
            VirtualScreenLaunchPolicy.shouldResetStaleOrientation(
                taskLandscape = false,
                expectedLandscape = false,
                manifestLandscape = null,
            )
        )
        assertFalse(
            VirtualScreenLaunchPolicy.shouldResetStaleOrientation(
                taskLandscape = true,
                expectedLandscape = true,
                manifestLandscape = null,
            )
        )
    }

    @Test
    fun `unknown orientation or square display keeps old behavior`() {
        assertFalse(VirtualScreenLaunchPolicy.shouldResetStaleOrientation(null, false, null))
        assertFalse(VirtualScreenLaunchPolicy.shouldResetStaleOrientation(false, null, null))
        assertFalse(VirtualScreenLaunchPolicy.shouldResetStaleOrientation(null, false, null))
    }

    @Test
    fun `app fixed to opposite manifest orientation is not reset`() {
        assertFalse(
            VirtualScreenLaunchPolicy.shouldResetStaleOrientation(
                taskLandscape = true,
                expectedLandscape = false,
                manifestLandscape = true,
            )
        )
        assertFalse(
            VirtualScreenLaunchPolicy.shouldResetStaleOrientation(
                taskLandscape = false,
                expectedLandscape = true,
                manifestLandscape = false,
            )
        )
    }

    @Test
    fun `fixed manifest same as display still resets stale opposite task`() {
        assertTrue(
            VirtualScreenLaunchPolicy.shouldResetStaleOrientation(
                taskLandscape = true,
                expectedLandscape = false,
                manifestLandscape = false,
            )
        )
        assertTrue(
            VirtualScreenLaunchPolicy.shouldResetStaleOrientation(
                taskLandscape = false,
                expectedLandscape = true,
                manifestLandscape = true,
            )
        )
    }

    @Test
    fun `manifest fixed orientation values are recognised`() {
        for (value in listOf(0, 6, 8, 11)) {
            assertEquals("screenOrientation=$value", true, VirtualScreenLaunchPolicy.fixedManifestLandscape(value))
        }
        for (value in listOf(1, 7, 9, 12)) {
            assertEquals("screenOrientation=$value", false, VirtualScreenLaunchPolicy.fixedManifestLandscape(value))
        }
        for (value in listOf(-1, 2, 3, 4, 5, 10, 13, 14)) {
            assertEquals("screenOrientation=$value", null, VirtualScreenLaunchPolicy.fixedManifestLandscape(value))
        }
    }
}