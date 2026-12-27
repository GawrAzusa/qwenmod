package me.rerere.rikkahub.data.files

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.coroutines.EmptyCoroutineContext

class Base64ImageConversionTest {
    private val png = UIMessagePart.Image("data:image/png;base64,QUJD")

    @Test
    fun `an image that cannot be saved leaves a visible placeholder in its place`() = runTest {
        val message =
            assistant(UIMessagePart.Image("data:image/svg+xml;utf8,<svg/>"), UIMessagePart.Text("caption"), png)
        val failures = mutableListOf<Throwable>()

        val converted = listOf(message).convertBase64Images(
            context = EmptyCoroutineContext,
            convert = { part ->
                if (part.url.contains("svg")) throw IllegalArgumentException("Unsupported data image URL")
                part.copy(url = "file:///upload/saved.png")
            },
            discard = { fail("Nothing to discard") },
            onFailure = { failures += it },
        )

        assertEquals(
            listOf(
                UIMessagePart.Text("[Image could not be saved: image/svg+xml]"),
                UIMessagePart.Text("caption"),
                UIMessagePart.Image("file:///upload/saved.png"),
            ),
            converted.single().parts,
        )
        assertEquals(1, failures.size)
    }

    @Test
    fun `the placeholder never carries the image data`() {
        assertEquals(
            UIMessagePart.Text("[Image could not be saved: unknown type]"),
            unsavedImagePlaceholder("data:" + "A".repeat(100_000)),
        )
        assertEquals(
            UIMessagePart.Text("[Image could not be saved: unknown type]"),
            unsavedImagePlaceholder("data:text/html,<b>hi</b>"),
        )
    }

    @Test
    fun `cancellation noticed only when the result comes back still deletes the files`() = runTest {
        val discarded = mutableListOf<String>()
        lateinit var converting: Job
        converting = launch {
            listOf(assistant(png)).convertBase64Images(
                // 在别的线程里转完，回到调用方时才发现已经取消
                context = Dispatchers.Default,
                convert = { part ->
                    converting.cancel()
                    part.copy(url = "file:///upload/1.png")
                },
                discard = { discarded += it },
                onFailure = { fail("Cancellation must not become a placeholder") },
            )
        }
        converting.join()

        assertEquals(listOf("file:///upload/1.png"), discarded)
    }

    @Test
    fun `cancelled at the second image the files already made are deleted`() = runTest {
        val discarded = mutableListOf<String>()
        var calls = 0

        try {
            listOf(assistant(png, png)).convertBase64Images(
                context = EmptyCoroutineContext,
                convert = { part ->
                    if (++calls == 2) throw CancellationException("stopped")
                    part.copy(url = "file:///upload/$calls.png")
                },
                discard = { discarded += it },
                onFailure = { fail("Cancellation must not become a placeholder") },
            )
            fail("Cancellation must propagate")
        } catch (e: CancellationException) {
            assertEquals("stopped", e.message)
        }

        assertEquals(listOf("file:///upload/1.png"), discarded)
    }

    @Test
    fun `cancelling between messages deletes the files of the earlier ones and stops converting`() = runTest {
        val discarded = mutableListOf<String>()
        val converted = mutableListOf<String>()
        lateinit var converting: Job
        converting = launch {
            listOf(assistant(png), assistant(png)).convertBase64Images(
                context = EmptyCoroutineContext,
                convert = { part ->
                    converting.cancel()
                    "file:///upload/${converted.size + 1}.png".also { converted += it }.let { part.copy(url = it) }
                },
                discard = { discarded += it },
                onFailure = { fail("Cancellation must not become a placeholder") },
            )
        }
        converting.join()

        assertEquals(listOf("file:///upload/1.png"), converted)
        assertEquals(converted, discarded)
        assertTrue(converting.isCancelled)
    }

    private fun assistant(vararg parts: UIMessagePart) = UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList())
}
