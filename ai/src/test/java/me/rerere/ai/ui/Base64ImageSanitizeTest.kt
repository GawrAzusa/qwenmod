package me.rerere.ai.ui

import me.rerere.ai.core.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class Base64ImageSanitizeTest {
    @Test
    fun `withoutBase64ImageParts strips only data images`() {
        val message = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Text("hello"),
                UIMessagePart.Image("data:image/png;base64,AAA"),
                UIMessagePart.Image("file:///tmp/a.png"),
                UIMessagePart.Image("https://example.com/a.png"),
            ),
        )

        val sanitized = message.withoutBase64ImageParts()

        assertFalse(sanitized.hasBase64Part())
        assertEquals(3, sanitized.parts.size)
        assertTrue(sanitized.parts[0] is UIMessagePart.Text)
        assertEquals("file:///tmp/a.png", (sanitized.parts[1] as UIMessagePart.Image).url)
        assertEquals("https://example.com/a.png", (sanitized.parts[2] as UIMessagePart.Image).url)
    }

    @Test
    fun `message without base64 images is returned unchanged`() {
        val message = UIMessage.user("plain")

        assertSame(message, message.withoutBase64ImageParts())
    }
}