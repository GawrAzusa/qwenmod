package me.rerere.rikkahub.service

import android.app.Activity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppForegroundTrackerTest {
    @Test
    fun pauseRemovesForegroundImmediatelyBeforeStop() {
        val activity = Activity()
        with(AppForegroundTracker) {
            assertFalse(isResumed())
            onActivityResumed(activity)
            assertTrue(isResumed())
            onActivityPaused(activity)
            assertFalse(isResumed())
            onActivityStopped(activity)
            assertFalse(isResumed())
        }
    }

    @Test
    fun overlappingResumesAreTrackedByInstanceUntilPauseOrDestroy() {
        val first = Activity()
        val second = Activity()
        with(AppForegroundTracker) {
            onActivityResumed(first)
            onActivityResumed(second)
            onActivityPaused(first)
            onActivityDestroyed(first)
            assertTrue(isResumed())
            onActivityDestroyed(second)
            assertFalse(isResumed())
        }
    }
}
