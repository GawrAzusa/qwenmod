package me.rerere.rikkahub.ui.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiAssistantUiStateTest {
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
