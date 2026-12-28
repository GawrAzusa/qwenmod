package me.rerere.rikkahub.ui.components.richtext.preview

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InlinePreviewMarkupTest {
    @Test
    fun `recognizes preview languages and their aliases`() {
        assertEquals("html", previewLanguageOf("HTML"))
        assertEquals("html", previewLanguageOf("xhtml"))
        assertEquals("svg", previewLanguageOf("SVG"))
        assertEquals("mermaid", previewLanguageOf("mermaid"))
        assertNull(previewLanguageOf("javascript"))
    }

    @Test
    fun `detects preview fences including indented ones`() {
        assertTrue(containsInlinePreviewFence("before\n```html\n<div/>\n```"))
        assertTrue(containsInlinePreviewFence("- item\n    ```svg\n<svg/>\n```"))
        assertTrue(containsInlinePreviewFence("~~~MERMAID\ngraph TD\nA-->B\n~~~"))
        assertFalse(containsInlinePreviewFence("```kotlin\nval x = 1\n```"))
        assertFalse(containsInlinePreviewFence("plain prose with html inside"))
    }

    @Test
    fun `converts CSS viewport pixels into compose dp`() {
        assertEquals(100f, cssHeightToDp(300f, 1024f, 341.333f), 0.5f)
        assertEquals(300f, cssHeightToDp(300f, 400f, 400f), 0.001f)
        assertEquals(0f, cssHeightToDp(0f, 400f, 400f), 0.001f)
    }

    @Test
    fun `initial SVG height is derived from the aspect ratio but never becomes a huge placeholder`() {
        assertEquals(180.dp, initialPreviewHeight("svg", 2f, 360.dp))
        assertEquals(48.dp, initialPreviewHeight("svg", 100f, 360.dp))
        assertEquals(320.dp, initialPreviewHeight("svg", 0.01f, 360.dp))
        assertEquals(96.dp, initialPreviewHeight("html", 2f, 360.dp))
    }

    @Test
    fun `height state ignores invalid or tiny measurements and reports changes`() {
        val state = InlinePreviewHeightState(96.dp)
        assertFalse(state.measured)
        state.submit(40.dp)
        assertEquals(48.dp, state.height)
        assertTrue(state.measured)
        state.submit(40.dp)
        assertEquals(48.dp, state.height)
        state.submit(210.dp)
        assertEquals(210.dp, state.height)
        state.submit(Float.NaN.dp)
        assertEquals(210.dp, state.height)
    }

    @Test
    fun `height cache is bounded and round trips values`() {
        InlinePreviewHeightCache.clear()
        InlinePreviewHeightCache.put("key", 123.dp)
        assertEquals(123.dp, InlinePreviewHeightCache.get("key"))
        repeat(100) { InlinePreviewHeightCache.put("k$it", (it + 1).dp) }
        assertTrue(InlinePreviewHeightCache.size() <= 64)
        InlinePreviewHeightCache.clear()
        assertEquals(0, InlinePreviewHeightCache.size())
    }

    @Test
    fun `each preview gets a distinct local origin for storage isolation`() {
        val first = newPreviewOrigin()
        val second = newPreviewOrigin()
        assertTrue(first.startsWith("https://p-"))
        assertTrue(first.endsWith(".rikkahub.local"))
        assertTrue(second.endsWith(".rikkahub.local"))
        assertTrue(first != second)
    }

}
