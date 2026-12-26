package me.rerere.rikkahub.ui.assistant

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.ui.assistant.AssistantAttachmentBridge.Mode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream

class AssistantAttachmentTransferTest {
    @get:Rule val cache = TemporaryFolder()
    @get:Rule val upload = TemporaryFolder()
    private val first = AttachmentSource("first.txt", "text/plain") { "done".byteInputStream() }

    private fun promote(staged: File, name: String, mime: String): String {
        assertEquals(first.mime, mime)
        val dest = upload.root.resolve(name)
        return FilesManager.promoteStagedFile(staged, dest, copy = { _, _ ->
            error("same-volume promotion should rename, not copy")
        }) { dest.path }
    }

    private fun rollback(paths: List<String>) {
        assertEquals(listOf(upload.root.resolve(first.name).path), paths)
        paths.forEach { assertTrue(File(it).delete()) }
    }

    private fun assertClean() {
        assertTrue(cache.root.listFiles()!!.isEmpty())
        assertTrue(upload.root.listFiles()!!.isEmpty())
    }

    @Test
    fun partialProviderReadRollsBackPreviousUploadAndRemovesStaging() = runTest {
        val broken = AttachmentSource("second.pdf", "application/pdf") {
            assertEquals("done", upload.root.resolve(first.name).readText())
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
                promote = ::promote, delete = ::rollback,
            )
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals("provider interrupted", failure?.message)
        assertClean()
    }

    @Test
    fun failedFallbackWriteDeletesPartialDestinationBeforeRollingBackPreviousUpload() = runTest {
        val second = AttachmentSource("second.txt", "text/plain") { "more".byteInputStream() }
        val partial = upload.root.resolve(second.name)
        val failure = runCatching {
            importAssistantFiles(
                cache.root, Mode.DOCUMENT, listOf(first, second),
                promote = { staged, name, mime ->
                    if (name == first.name) {
                        promote(staged, name, mime)
                    } else {
                        val crossVolume = object : File(staged.path) {
                            override fun renameTo(dest: File) = false
                        }
                        FilesManager.promoteStagedFile(crossVolume, partial, copy = { from, to ->
                            to.outputStream().use { output ->
                                from.inputStream().use { output.write(it.read()) }
                                assertEquals(1L, to.length())
                                throw IOException("disk full")
                            }
                        }) { error("partial upload must not be registered") }
                    }
                },
                delete = { paths ->
                    assertTrue(!partial.exists())
                    rollback(paths)
                },
            )
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals("disk full", failure?.message)
        assertClean()
    }

    @Test
    fun cancelledReadStopsBeforeNextChunkAndRollsBackPreviousUpload() = runTest {
        var reads = 0
        val transfer = launch(start = CoroutineStart.UNDISPATCHED) {
            val job = coroutineContext.job
            val source = AttachmentSource("second.txt", "text/plain") {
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
                cache.root, Mode.DOCUMENT, listOf(first, source),
                promote = ::promote, delete = ::rollback,
            )
        }
        transfer.join()
        assertTrue(transfer.isCancelled)
        assertEquals(1, reads)
        assertClean()
    }

    @Test
    fun cancellationDuringFinalPromotionAlsoRollsBackTheReturnedFile() = runTest {
        val transfer = launch(start = CoroutineStart.UNDISPATCHED) {
            val job = coroutineContext.job
            importAssistantFiles(
                cache.root, Mode.DOCUMENT, listOf(first),
                promote = { staged, name, mime -> promote(staged, name, mime).also { job.cancel() } },
                delete = ::rollback,
            )
        }
        transfer.join()
        assertTrue(transfer.isCancelled)
        assertClean()
    }

    @Test
    fun duplicateDisplayNamesUseSeparateCompleteFilesAndRetainOriginalMimeTypes() = runTest {
        val sources = listOf(
            AttachmentSource("我的 notes.txt", "text/plain") { "first".byteInputStream() },
            AttachmentSource("我的 notes.txt", "text/markdown") { "second".byteInputStream() },
        )
        val promoted = mutableListOf<String>()
        val result = importAssistantFiles(
            cache.root, Mode.DOCUMENT, sources,
            promote = { file, name, mime ->
                assertEquals(listOf(file), cache.root.listFiles()!!.toList())
                assertEquals("我的 notes.txt", name)
                assertEquals(sources[promoted.size].mime, mime)
                promoted += file.readText()
                "file:///upload/${promoted.size}.txt"
            },
            delete = { error("successful batch belongs to the driver") },
        )
        assertEquals(listOf("first", "second"), promoted)
        assertEquals(
            listOf(
                UIMessagePart.Document("file:///upload/1.txt", "我的 notes.txt", "text/plain"),
                UIMessagePart.Document("file:///upload/2.txt", "我的 notes.txt", "text/markdown"),
            ), result.parts,
        )
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }

    @Test
    fun invalidDocumentRejectsWholeBatchBeforeOpening() = runTest {
        val valid = AttachmentSource("valid.txt", "text/plain") { error("not validated") }
        val unsupported = AttachmentSource("unknown.bin", "application/octet-stream") { error("not validated") }
        val rejected = importAssistantFiles(
            cache.root, Mode.DOCUMENT, listOf(valid, unsupported),
            promote = { _, _, _ -> error("not validated") }, delete = { error("no uploads") },
        )
        assertEquals(R.string.assistant_overlay_attachment_unsupported, rejected.error)
        assertClean()
    }
}
