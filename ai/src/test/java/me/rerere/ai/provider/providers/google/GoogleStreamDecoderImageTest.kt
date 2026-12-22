package me.rerere.ai.provider.providers.google

import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.StreamChunk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleStreamDecoderImageTest {
    private fun imageEvent(mime: String, data: String): String =
        """{"candidates":[{"content":{"parts":[{"inlineData":{"mimeType":"$mime","data":"$data"}}]}}]}"""

    @Test
    fun `images streamed in separate events become separate image parts`() {
        val decoder = GoogleStreamDecoder(responseId = "r1", model = "gemini")
        val chunks = mutableListOf<StreamChunk>()
        chunks += decoder.accept(SseEvent(data = imageEvent("image/png", "AAA"))).chunks
        chunks += decoder.accept(SseEvent(data = imageEvent("image/jpeg", "BBB"))).chunks
        chunks += decoder.onClosed()

        val starts = chunks.filterIsInstance<StreamChunk.ImageStart>()
        val deltas = chunks.filterIsInstance<StreamChunk.ImageDelta>()
        assertEquals(2, starts.size)
        assertEquals(2, starts.map { it.id }.toSet().size)
        assertEquals(listOf("AAA", "BBB"), deltas.map { it.data })
        assertEquals(listOf("image/png", "image/jpeg"), starts.map { it.mimeType })
        assertEquals(starts[0].id, deltas[0].id)
        assertEquals(starts[1].id, deltas[1].id)

        val firstEndIndex = chunks.indexOfFirst {
            it is StreamChunk.ImageEnd && it.id == starts[0].id
        }
        val secondStartIndex = chunks.indexOf(starts[1])
        assertTrue("first image must close before second starts", firstEndIndex in 0 until secondStartIndex)
    }
}