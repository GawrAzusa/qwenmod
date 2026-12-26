package me.rerere.rikkahub.ui.assistant

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.StagedChatFile
import me.rerere.rikkahub.ui.assistant.AssistantAttachmentBridge.Mode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

class AssistantAttachmentTransferTest {
    @get:Rule val cache = TemporaryFolder()
    @get:Rule val upload = TemporaryFolder()
    private val first = AttachmentSource("first.txt", "text/plain") { "done".byteInputStream() }

    private val registrations = mutableListOf<Triple<File, String, String>>()

    private fun promote(items: List<StagedChatFile>): List<String> {
        var index = 0
        return FilesManager.promoteStagedFiles(
            upload.root, items, fileName = { _, _ -> "${++index}.txt" },
            copy = { _, _ -> error("same-volume promotion should rename, not copy") },
        ) { file, name, mime ->
            assertEquals(items.size, upload.root.listFiles()!!.size)
            registrations += Triple(file, name, mime)
        }.map { it.path }
    }

    private fun rollback(paths: List<String>) {
        assertEquals(registrations.map { it.first.path }, paths)
        paths.forEach { assertTrue(File(it).delete()) }
    }

    private fun assertClean() {
        assertTrue(cache.root.listFiles()!!.isEmpty())
        assertTrue(upload.root.listFiles()!!.isEmpty())
    }

    @Test
    fun cancelRemovesCompletedStagingWhileSecondProviderIsBlocked() = runTest {
        val bridge = AssistantAttachmentBridge
        val type = GeminiAssistantSessionDriver::class.java
        val driver = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
            error("detached driver called: $method")
        } as GeminiAssistantSessionDriver
        val stash = AssistantAttachmentBridge.Stash(Uuid.random(), "draft", emptyList(), null, false, false, null) {}
        val request = bridge.begin(stash, driver)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blocked = AttachmentSource("second.txt", "text/plain") {
            started.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            "more".byteInputStream()
        }
        var promotions = 0
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val transfer = AssistantAttachmentTransfer(Dispatchers.IO) { assertEquals(request, it) }
        try {
            assertTrue(bridge.detach(driver))
            transfer.start(request, { "error:$it" }, { error("unexpected delivery") }) { staging ->
                importAssistantFiles(
                    cache.root, Mode.DOCUMENT, listOf(first, blocked), staging,
                    promoteBatch = { items ->
                        promotions++
                        promote(items)
                    },
                    delete = ::rollback,
                )
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertTrue(bridge.isPicking.value)
            val completed = cache.root.listFiles()!!.single { it.length() > 0 }
            assertEquals("done", completed.readText())
            assertTrue(upload.root.listFiles()!!.isEmpty())
            transfer.cancel(request)
            assertFalse(bridge.isPicking.value)
            assertTrue(upload.root.listFiles()!!.isEmpty())
            assertFalse(completed.exists())
            assertEquals(1L, release.count)
            release.countDown()
            requireNotNull(transfer.copy).join()
            assertEquals(0, promotions)
            assertTrue(registrations.isEmpty())
            assertClean()
        } finally {
            release.countDown()
            transfer.copy?.join()
            bridge.discard()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun partialProviderReadRemovesStagingWithoutPromoting() = runTest {
        val broken = AttachmentSource("second.pdf", "application/pdf") {
            assertTrue(upload.root.listFiles()!!.isEmpty())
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
                promoteBatch = ::promote, delete = ::rollback,
            )
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals("provider interrupted", failure?.message)
        assertTrue(registrations.isEmpty())
        assertClean()
    }

    @Test
    fun failedFallbackWriteRemovesPartialAndPriorUploadsWithoutRegistration() = runTest {
        val second = AttachmentSource("second.txt", "text/plain") { "more".byteInputStream() }
        val third = AttachmentSource("third.txt", "text/plain") { "last".byteInputStream() }
        val failure = runCatching {
            importAssistantFiles(
                cache.root, Mode.DOCUMENT, listOf(first, second, third),
                promoteBatch = { items ->
                    val crossVolume = object : File(items[1].file.path) {
                        override fun renameTo(dest: File) = false
                    }
                    val batch = items.toMutableList()
                    batch[1] = items[1].copy(file = crossVolume)
                    FilesManager.promoteStagedFiles(
                        upload.root, batch, fileName = { name, _ -> name },
                        copy = { from, to ->
                            assertEquals("done", upload.root.resolve(first.name).readText())
                            assertEquals(second.name, to.name)
                            to.outputStream().use { output ->
                                from.inputStream().use { output.write(it.read()) }
                                assertEquals(1L, to.length())
                                throw IOException("disk full")
                            }
                        },
                    ) { file, name, mime -> registrations += Triple(file, name, mime) }.map { it.path }
                },
                delete = { error("failed promotion must roll back its own files") },
            )
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals("disk full", failure?.message)
        assertTrue(registrations.isEmpty())
        assertClean()
    }

    @Test
    fun cancelledReadStopsBeforeNextChunkAndRemovesStaging() = runTest {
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
                promoteBatch = ::promote, delete = ::rollback,
            )
        }
        transfer.join()
        assertTrue(transfer.isCancelled)
        assertEquals(1, reads)
        assertTrue(registrations.isEmpty())
        assertClean()
    }

    @Test
    fun cancellationDuringFinalPromotionAlsoRollsBackTheReturnedFile() = runTest {
        val transfer = launch(start = CoroutineStart.UNDISPATCHED) {
            val job = coroutineContext.job
            importAssistantFiles(
                cache.root, Mode.DOCUMENT, listOf(first),
                promoteBatch = { promote(it).also { job.cancel() } },
                delete = ::rollback,
            )
        }
        transfer.join()
        assertTrue(transfer.isCancelled)
        assertClean()
    }

    @Test
    fun abortDuringPromotionRollsBackTheEntireReturnedBatch() = runTest {
        val staging = StagingSession()
        val failure = runCatching {
            importAssistantFiles(
                cache.root, Mode.DOCUMENT, listOf(first, first), staging,
                promoteBatch = { items -> promote(items).also { staging.abort() } },
                delete = ::rollback,
            )
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(2, registrations.size)
        assertClean()
    }

    @Test
    fun duplicateDisplayNamesUseSeparateCompleteFilesAndRetainOriginalMimeTypes() = runTest {
        val sources = listOf(
            AttachmentSource("我的 notes.txt", "text/plain") { "first".byteInputStream() },
            AttachmentSource("我的 notes.txt", "text/markdown") { "second".byteInputStream() },
        )
        val result = importAssistantFiles(
            cache.root, Mode.DOCUMENT, sources,
            promoteBatch = { items ->
                assertEquals(2, items.size)
                assertEquals(items.map { it.file }.toSet(), cache.root.listFiles()!!.toSet())
                promote(items)
            },
            delete = { error("successful batch belongs to the driver") },
        )
        assertEquals(listOf("first", "second"), registrations.map { it.first.readText() })
        assertEquals(sources.map { it.name }, registrations.map { it.second })
        assertEquals(sources.map { it.mime }, registrations.map { it.third })
        assertEquals(
            listOf(
                UIMessagePart.Document(upload.root.resolve("1.txt").path, "我的 notes.txt", "text/plain"),
                UIMessagePart.Document(upload.root.resolve("2.txt").path, "我的 notes.txt", "text/markdown"),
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
            promoteBatch = { error("not validated") }, delete = { error("no uploads") },
        )
        assertEquals(R.string.assistant_overlay_attachment_unsupported, rejected.error)
        assertClean()
    }
}
