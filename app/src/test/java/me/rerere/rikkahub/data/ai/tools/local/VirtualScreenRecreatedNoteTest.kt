package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualScreenRecreatedNoteTest {
    @Test
    fun `note is empty when the session was reused`() {
        assertEquals("", virtualScreenRecreatedNote(null))
    }

    @Test
    fun `note names the recreated display for the model`() {
        val note = virtualScreenRecreatedNote(27)
        assertTrue(note.contains("session_recreated: displayId=27"))
    }
}