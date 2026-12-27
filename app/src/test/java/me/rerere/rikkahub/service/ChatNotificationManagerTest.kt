package me.rerere.rikkahub.service

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.event.AppEvent
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

class ChatNotificationManagerTest {
    @Test
    fun bindingCancelsAlreadyPostedNotificationsWithoutAnotherGenerationEvent() = runTest {
        val coordinator = AssistantOverlayCoordinator()
        val token = Any()
        val hosted = Uuid.fromLongs(0, 1)
        val other = Uuid.fromLongs(0, 2)
        val cancelled = mutableListOf<Int>()
        val notifications = ChatNotificationOwners { cancelled += it }
        backgroundScope.launch { notifications.observeBindings(coordinator) }
        coordinator.onVoiceSessionShown(token)
        testScheduler.runCurrent()

        notifications.postLiveUpdate(hosted, now = 0) { true }
        notifications.postCompleted(other) { true }
        notifications.postCompleted(hosted) { false }
        coordinator.onVoiceSessionConversationBound(token, hosted)
        testScheduler.runCurrent()
        val liveId = ChatGenerationForegroundService.NOTIFICATION_ID
        assertEquals(listOf(liveId), cancelled)

        coordinator.onVoiceSessionHidden(token)
        testScheduler.runCurrent()
        // The previous bind cleared the throttle even though no generation-ended event arrived.
        notifications.postLiveUpdate(hosted, now = 1) { true }
        coordinator.onVoiceSessionShown(token, other)
        testScheduler.runCurrent()
        assertEquals(listOf(liveId, 1), cancelled)

        notifications.postCompleted(hosted) { true }
        coordinator.onVoiceSessionConversationBound(token, hosted)
        testScheduler.runCurrent()
        assertEquals(listOf(liveId, 1, liveId, 1), cancelled)
        coordinator.onVoiceSessionMinimizedChanged(token, true)
        testScheduler.runCurrent()
        assertEquals(listOf(liveId, 1, liveId, 1), cancelled)
    }

    @Test
    fun bothGenerationEventsBelongOnlyToTheBoundCardOrOrbUntilHidden() {
        val coordinator = AssistantOverlayCoordinator()
        val token = Any()
        val hosted = Uuid.random()
        val other = Uuid.random()
        fun checkEvents(id: Uuid, suppressed: Boolean) {
            val update = AppEvent.ChatGenerationUpdate(id, UIMessage.assistant("partial"), "assistant")
            val ended = AppEvent.ChatGenerationEnded(id, "assistant", "done")
            assertEquals(suppressed, coordinator.isHostedInAssistantOverlay(update.conversationId))
            assertEquals(suppressed, coordinator.isHostedInAssistantOverlay(ended.conversationId))
        }
        coordinator.onVoiceSessionShown(token)
        checkEvents(hosted, false)
        coordinator.onVoiceSessionConversationBound(token, hosted)
        for (minimized in listOf(false, true)) {
            coordinator.onVoiceSessionMinimizedChanged(token, minimized)
            checkEvents(hosted, true)
            checkEvents(other, false)
        }
        coordinator.onVoiceSessionHidden(token)
        checkEvents(hosted, false)
    }
}
