package me.rerere.rikkahub.utils

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream

class ExportViaTempFileTest {
    @get:Rule
    val temp = TemporaryFolder()

    // 只看被测代码建的 zip，不断言目录为空：Windows 上安全软件扫描新文件时会在同目录短暂留下自己的 *.tmp 条目
    private fun File.zipsLeft() = listFiles().orEmpty().map { it.name }.filter { it.endsWith(".zip") }

    private fun archiveIn(cache: File): () -> File = { File(cache, "backup.zip").apply { createNewFile() } }

    @Test
    fun `existing target is left alone when packaging fails`() = runTest {
        val cache = temp.newFolder()
        var targetOpened = false
        var targetDeleted = false
        val result = runCatching {
            exportViaTempFile(
                newTempFile = archiveIn(cache),
                fillTempFile = {
                    it.writeBytes(ByteArray(4))
                    throw IOException("snapshot failed")
                },
                openTarget = {
                    targetOpened = true
                    ByteArrayOutputStream()
                },
                deleteTarget = { targetDeleted = true },
                ioDispatcher = StandardTestDispatcher(testScheduler),
            )
        }

        assertTrue(result.exceptionOrNull() is IOException)
        assertFalse(targetOpened)
        assertFalse(targetDeleted)
        assertEquals(emptyList<String>(), cache.zipsLeft())
    }

    @Test
    fun `packaging can be cancelled and leaves no archive or target change`() = runTest {
        val cache = temp.newFolder()
        var targetOpened = false
        var targetDeleted = false
        var packagingFinished = false
        lateinit var job: Job
        job = launch {
            exportViaTempFile(
                newTempFile = archiveIn(cache),
                fillTempFile = {
                    it.writeBytes(ByteArray(8))
                    job.cancel()
                    yield()
                    packagingFinished = true
                },
                openTarget = {
                    targetOpened = true
                    ByteArrayOutputStream()
                },
                deleteTarget = { targetDeleted = true },
                ioDispatcher = StandardTestDispatcher(testScheduler),
            )
        }
        job.join()

        assertTrue(job.isCancelled)
        assertFalse(packagingFinished)
        assertEquals(emptyList<String>(), cache.zipsLeft())
        assertFalse(targetOpened)
        assertFalse(targetDeleted)
    }

    @Test
    fun `archive created right before cancellation is still removed`() = runTest {
        val cache = temp.newFolder()
        var packagingStarted = false
        lateinit var job: Job
        job = launch {
            exportViaTempFile(
                newTempFile = {
                    job.cancel()
                    archiveIn(cache)()
                },
                fillTempFile = { packagingStarted = true },
                openTarget = { ByteArrayOutputStream() },
                deleteTarget = {},
                ioDispatcher = StandardTestDispatcher(testScheduler),
            )
        }
        job.join()

        assertFalse(packagingStarted)
        assertEquals(emptyList<String>(), cache.zipsLeft())
    }

    @Test
    fun `target is deleted only when writing it failed halfway`() = runTest {
        val cache = temp.newFolder()
        var targetDeleted = false
        val result = runCatching {
            exportViaTempFile(
                newTempFile = archiveIn(cache),
                fillTempFile = { it.writeBytes(ByteArray(8)) },
                openTarget = { failingOutput() },
                deleteTarget = { targetDeleted = true },
                ioDispatcher = StandardTestDispatcher(testScheduler),
            )
        }

        assertTrue(result.exceptionOrNull() is IOException)
        assertTrue(targetDeleted)
        assertEquals(emptyList<String>(), cache.zipsLeft())
    }

    @Test
    fun `target that cannot be opened is not deleted`() = runTest {
        val cache = temp.newFolder()
        var targetDeleted = false
        val result = runCatching {
            exportViaTempFile(
                newTempFile = archiveIn(cache),
                fillTempFile = { it.writeBytes(ByteArray(8)) },
                openTarget = { throw IOException("cannot truncate") },
                deleteTarget = { targetDeleted = true },
                ioDispatcher = StandardTestDispatcher(testScheduler),
            )
        }

        assertTrue(result.exceptionOrNull() is IOException)
        assertFalse(targetDeleted)
        assertEquals(emptyList<String>(), cache.zipsLeft())
    }

    @Test
    fun `successful export writes the archive and removes the temp file`() = runTest {
        val cache = temp.newFolder()
        val target = ByteArrayOutputStream()
        var targetDeleted = false
        exportViaTempFile(
            newTempFile = archiveIn(cache),
            fillTempFile = { it.writeBytes(byteArrayOf(7, 8, 9)) },
            openTarget = { target },
            deleteTarget = { targetDeleted = true },
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        assertArrayEquals(byteArrayOf(7, 8, 9), target.toByteArray())
        assertFalse(targetDeleted)
        assertEquals(emptyList<String>(), cache.zipsLeft())
    }

    @Test
    fun `leaving after the target was fully written keeps it`() = runTest {
        val cache = temp.newFolder()
        val target = ByteArrayOutputStream()
        var targetDeleted = false
        var cancelled: Throwable? = null
        lateinit var job: Job
        job = launch {
            try {
                exportViaTempFile(
                    newTempFile = archiveIn(cache),
                    fillTempFile = { it.writeBytes(byteArrayOf(1)) },
                    openTarget = {
                        object : OutputStream() {
                            override fun write(b: Int) = target.write(b)
                            override fun close() = job.cancel()
                        }
                    },
                    deleteTarget = { targetDeleted = true },
                    ioDispatcher = StandardTestDispatcher(testScheduler),
                )
            } catch (e: CancellationException) {
                cancelled = e
                throw e
            }
        }
        job.join()

        assertTrue(cancelled is CancellationException)
        assertEquals(1, target.size())
        assertFalse(targetDeleted)
        assertEquals(emptyList<String>(), cache.zipsLeft())
    }

    private fun failingOutput(): OutputStream = object : OutputStream() {
        override fun write(b: Int) = throw IOException("disk full")
    }
}
