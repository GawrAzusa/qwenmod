package me.rerere.rikkahub.ui.assistant

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.assistant.AssistantAttachmentBridge.Mode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.io.InputStream

class AssistantAttachmentTransferTest {
    @get:Rule val cache = TemporaryFolder()

    @Test
    fun partialProviderReadDoesNotStartAnyUploadsAndRemovesAllStagingFiles() = runTest {
        val first = AttachmentSource("first.txt", "text/plain") { "done".byteInputStream() }
        val broken = AttachmentSource("second.pdf", "application/pdf") {
            object : InputStream() {
                var firstChunk = true
                override fun read(): Int = error("expected buffered read")
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (!firstChunk) throw IOException("provider interrupted")
                    firstChunk = false
                    b[off] = 42
                    return 1
                }
            }
        }
        val failure = runCatching {
            importAssistantFiles(
                cache.root, Mode.DOCUMENT, listOf(first, broken),
                create = { error("partial batch must not reach uploads") },
                delete = { error("no uploads to delete") },
            )
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals("provider interrupted", failure?.message)
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }

    @Test
    fun cancelledReadStopsBeforeNextChunkAndDeletesStaging() = runTest {
        var reads = 0
        var uploaded = false
        val transfer = launch(start = CoroutineStart.UNDISPATCHED) {
            val job = coroutineContext.job
            val source = AttachmentSource("camera.jpg", "image/jpeg") {
                object : InputStream() {
                    override fun read(): Int = error("expected buffered read")
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (++reads > 1) return -1
                        job.cancel()
                        b[off] = 42
                        return 1
                    }
                }
            }
            importAssistantFiles(
                cache.root, Mode.CAMERA, listOf(source),
                create = { uploaded = true; listOf("file:///upload/camera.jpg") }, delete = {},
            )
        }
        transfer.join()
        assertTrue(transfer.isCancelled)
        assertEquals(1, reads)
        assertTrue(!uploaded)
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }

    @Test
    fun duplicateDisplayNamesUseSeparateCompleteFilesAndRetainOriginalMimeTypes() = runTest {
        val sources = listOf(
            AttachmentSource("我的 notes.txt", "text/plain") { "first".byteInputStream() },
            AttachmentSource("我的 notes.txt", "text/markdown") { "second".byteInputStream() },
        )
        val result = importAssistantFiles(
            cache.root, Mode.DOCUMENT, sources,
            create = { files ->
                assertEquals(listOf("我的 notes.txt", "我的 notes.txt"), files.map { it.name })
                assertEquals(listOf("first", "second"), files.map { it.readText() })
                listOf("file:///upload/1.txt", "file:///upload/2.txt")
            },
            delete = { error("successful batch belongs to the driver") },
        )
        assertEquals(
            listOf(
                UIMessagePart.Document("file:///upload/1.txt", "我的 notes.txt", "text/plain"),
                UIMessagePart.Document("file:///upload/2.txt", "我的 notes.txt", "text/markdown"),
            ), result.parts,
        )
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }

    @Test
    fun invalidDocumentRejectsWholeBatchBeforeOpeningAndShortLocalCopyRollsBack() = runTest {
        val photo = AttachmentSource("photo.jpg", "image/jpeg") { "photo".byteInputStream() }
        val unsupported = AttachmentSource("unknown.bin", "application/octet-stream") { error("not validated") }
        val rejected = importAssistantFiles(
            cache.root, Mode.DOCUMENT, listOf(unsupported),
            create = { error("not validated") }, delete = { error("no uploads") },
        )
        assertEquals(R.string.assistant_overlay_attachment_unsupported, rejected.error)
        val deleted = mutableListOf<String>()
        val partial = importAssistantFiles(
            cache.root, Mode.GALLERY, listOf(photo, photo),
            create = { listOf("file:///upload/1.jpg") }, delete = { deleted += it },
        )
        assertEquals(R.string.assistant_overlay_attachment_failed, partial.error)
        assertTrue(partial.parts.isEmpty())
        assertEquals(listOf("file:///upload/1.jpg"), deleted)
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }
}
