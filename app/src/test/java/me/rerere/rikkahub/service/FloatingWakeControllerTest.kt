package me.rerere.rikkahub.service

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class FloatingWakeControllerTest {
    @Test
    fun startNewAssistantConversationSelectsOnlyAFreshInitializedIdAndRebindsTheWake() = runTest {
        val coordinator = AssistantOverlayCoordinator()
        val old = Uuid.random()
        val oldToken = Any()
        coordinator.onVoiceSessionShown(oldToken, old, minimized = true)
        val initialized = mutableListOf<Uuid>()
        var selected = old
        val onNewChat: suspend () -> Uuid = {
            rotateAssistantConversation(
                initialize = { initialized.add(it) },
                select = { assertEquals(initialized.last(), it); selected = it },
            )
        }
        val newToken = Any()
        coordinator.onVoiceSessionShown(newToken)
        val next = onNewChat()
        coordinator.onVoiceSessionConversationBound(newToken, next)
        coordinator.onVoiceSessionHidden(oldToken)
        coordinator.onVoiceSessionConversationBound(oldToken, old)
        assertTrue(old != next)
        assertEquals(next, selected)
        assertEquals(VoiceOverlaySessionState(newToken, next), coordinator.state.value.activeSession)
        assertTrue(next != onNewChat())
        assertEquals(2, initialized.distinct().size)
    }

    @Test
    fun failedNewConversationNeverReplacesTheCurrentSelection() = runTest {
        val old = Uuid.random()
        var selected = old
        val result = runCatching {
            rotateAssistantConversation(initialize = { error("write failed") }, select = { selected = it })
        }
        assertEquals("write failed", result.exceptionOrNull()?.message)
        assertEquals(old, selected)
    }

    @Test
    fun eitherVoicePreferenceCanStartListeningButOnlyWithAnAsrProvider() {
        assertTrue(shouldAutoListenOnWake(true, true))
        assertFalse(shouldAutoListenOnWake(true, false))
        assertFalse(shouldAutoListenOnWake(false, true))
        assertFalse(shouldAutoListenOnWake(false, false))
        assertTrue(shouldAutoListenOnWake(false, true, continuousVoicePref = true))
        assertFalse(shouldAutoListenOnWake(false, false, continuousVoicePref = true))
        assertFalse(shouldAutoListenOnWake(true, false, continuousVoicePref = true))
    }

    @Test
    fun legacyVolumeWakeStillOpensSameConversationAfterPersistenceFailure() = runTest {
        val id = Uuid.random()
        val events = mutableListOf<String>()
        wakeLegacyConversation(
            conversationId = id,
            initialize = { assertEquals(id, it); error("write failed") },
            onFailure = { events.add(it.message.orEmpty()) },
            wake = { events.add(it.toString()) },
        )
        assertEquals(listOf("write failed", id.toString()), events)
    }

    @Test
    fun coldAssistantWakeWaitsForDiskEvenWithFloatingChatDisabled() = runTest {
        val store = MutableStateFlow(Settings.dummy())
        assertTrue(store.value.init)
        assertFalse(store.value.displaySetting.enableFloatingChatWindow)
        val wake = async { awaitWakeSettings { store.first { !it.init } } }
        runCurrent()
        assertFalse(wake.isCompleted)
        val loaded = Settings()
        store.value = loaded
        assertSame(loaded, wake.await())
    }

    @Test
    fun loadedSettingsReturnImmediately() = runTest {
        val loaded = Settings()
        assertSame(loaded, awaitWakeSettings { loaded })
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun readFailureIsVisibleAndBoundedInsteadOfUsingDummy() = runTest {
        val result = runCatching { awaitWakeSettings { awaitCancellation() } }
        assertEquals(R.string.assistant_wake_settings_timeout, (result.exceptionOrNull() as WakeFailure).reason)
        assertEquals(3_000L, testScheduler.currentTime)
    }

    @Test
    fun disabledEntryReportsItsOwnLocalizedReasonBeforeLoading() = runTest {
        val result = runCatching { awaitWakeSettings(entryEnabled = false) { error("must not load") } }
        assertEquals(R.string.assistant_wake_entry_disabled, (result.exceptionOrNull() as WakeFailure).reason)
    }
}