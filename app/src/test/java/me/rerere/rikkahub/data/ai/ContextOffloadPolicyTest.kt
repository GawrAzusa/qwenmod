package me.rerere.rikkahub.data.ai

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextOffloadPolicyTest {
    private val image = UIMessagePart.Image("data:image/png;base64,SECRET")
    private val recent = List(4) { UIMessage.user("recent") }
    private fun tool(vararg parts: UIMessagePart) = UIMessagePart.Tool("id", "lookup", "{}", parts.toList())
    private fun message(vararg parts: UIMessagePart) = UIMessage.assistant("").copy(parts = parts.toList())

    @Test
    fun oversizedImageClosesRemainingBudgetEvenForAnOlderSmallImage() {
        val photos = listOf("small", "large", "newest").map { message(UIMessagePart.Image(it)) }
        val checked = mutableListOf<String>()
        val result = ContextOffloadPolicy.apply(photos + List(3) { message() }) { url ->
            checked.add(url)
            when (url) {
                "newest" -> 12L * 1024 * 1024
                "large" -> 9L * 1024 * 1024
                else -> 1L
            }
        }
        assertEquals(listOf("newest", "large"), checked)
        assertTrue(result.take(2).all { it.parts.single() is UIMessagePart.Text })
        assertSame(photos.last(), result[2])
    }
    @Test
    fun onlyRequestCopiesLoseOldScreenshotsAndLargeOutputs() {
        val output = tool(UIMessagePart.Text("a".repeat(70)), image, UIMessagePart.Text("b".repeat(1131)))
        val old = message(output)
        val photo = UIMessage.user("photo").copy(parts = listOf(image))
        val input = listOf(photo, old, old, photo) + recent.take(2)
        val result = ContextOffloadPolicy.apply(input)
        val stub = (result[0].parts.single() as UIMessagePart.Text).text
        assertTrue(stub.contains(photo.id.toString()))
        assertFalse(stub.contains("SECRET"))
        val folded = result[1].getTools().single()
        assertEquals("id", folded.toolCallId)
        val text = (folded.output.first() as UIMessagePart.Text).text
        assertTrue(text.contains("lookup") && text.contains("1201"))
        assertTrue(text.endsWith("a".repeat(70) + "b".repeat(130)))
        assertTrue((folded.output.last() as UIMessagePart.Text).text.contains("image offloaded"))
        assertSame(output, old.getTools().single())
        assertSame(image, output.output[1])
        assertSame(image, photo.parts.single())
        assertEquals(input.takeLast(4), result.takeLast(4))
    }

    @Test
    fun thresholdAndShortJsonAreUntouched() {
        val short = tool(UIMessagePart.Text("{\"ok\":true}"))
        val boundary = tool(UIMessagePart.Text("x".repeat(1200)))
        val old = message(short, boundary)
        assertEquals(old, ContextOffloadPolicy.apply(listOf(old) + recent).first())
    }

    @Test
    fun newestImagesWinAcrossToolAndMessageBoundaries() {
        val pictures = List(6) { UIMessagePart.Image("content://photo/$it") }
        val input = listOf(message(pictures[0], tool(pictures[1], pictures[2]))) +
            List(3) { message() } + message(*pictures.drop(3).toTypedArray())
        val result = ContextOffloadPolicy.apply(input)
        assertTrue(result.first().parts.first() is UIMessagePart.Text)
        val output = result.first().getTools().single().output
        assertTrue(output.first() is UIMessagePart.Text)
        assertSame(pictures[2], output.last())
        assertEquals(pictures.drop(3), result.last().parts)
    }

    @Test
    fun byteBudgetDoesNotReadHistoricalImagesOrKeepOlderOnOverflow() {
        val sizes = mutableListOf<String>()
        val photos = listOf("old", "one", "two", "three", "four").map { message(UIMessagePart.Image(it)) }
        val result = ContextOffloadPolicy.apply(photos) {
            sizes.add(it)
            10L * 1024 * 1024
        }
        assertEquals(listOf("four", "three"), sizes)
        assertTrue(result.first().parts.single() is UIMessagePart.Text)
        assertEquals(photos.takeLast(4), result.takeLast(4))
    }

    @Test
    fun latestUserPhotosAndOversizedImageSurviveEvenOutsideRecentWindow() {
        val photos = List(5) { UIMessagePart.Image("content://photo/$it") }
        val user = UIMessage.user("photo").copy(parts = photos)
        assertSame(user, ContextOffloadPolicy.apply(listOf(user)).single())
        val oversized = user.copy(parts = listOf(image))
        val synthetic = UIMessage.user("injected").copy(isSynthetic = true)
        val input = listOf(oversized, message(image)) + List(3) { message() } + synthetic
        val projected = ContextOffloadPolicy.apply(input) { 21L * 1024 * 1024 }
        assertSame(oversized, projected.first())
        assertTrue(projected[1].parts.single() is UIMessagePart.Text)
        assertSame(image, input[1].parts.single())
    }

    @Test
    fun recentMessagesKeepAllImagesAndFullToolOutputEvenWhenOverBudget() {
        val full = tool(image, UIMessagePart.Text("x".repeat(5000)))
        val input = List(5) { message(image, full) }
        val result = ContextOffloadPolicy.apply(input)
        input.indices.drop(1).forEach { assertSame(input[it], result[it]) }
        val historical = result.first().getTools().single().output
        assertTrue((historical.first() as UIMessagePart.Text).text.contains("Historical image offloaded"))
        assertTrue((historical.last() as UIMessagePart.Text).text.contains("Tool output offloaded"))
        assertSame(full, input.first().getTools().single())
    }
}
