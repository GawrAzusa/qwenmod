package me.rerere.rikkahub.service

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.event.AppEvent
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

class ChatNotificationManagerTest {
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
