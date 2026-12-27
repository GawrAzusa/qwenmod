package me.rerere.rikkahub.utils

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException

class WriteExportTest {
    @Test
    fun `written content reaches the target and the target is kept`() = runTest {
        val target = ByteArrayOutputStream()
        var targetDeleted = false

        writeTargetOrDelete(
            openTarget = { target },
            deleteTarget = { targetDeleted = true },
            ioDispatcher = StandardTestDispatcher(testScheduler),
        ) { it.write("a,b".toByteArray()) }

        assertEquals("a,b", target.toString())
        assertFalse(targetDeleted)
    }

    @Test
    fun `target written halfway is deleted when writing fails`() = runTest {
        var targetDeleted = false
        val result = runCatching {
            writeTargetOrDelete(
                openTarget = { ByteArrayOutputStream() },
                deleteTarget = { targetDeleted = true },
                ioDispatcher = StandardTestDispatcher(testScheduler),
            ) {
                it.write(1)
                throw IOException("connection reset")
            }
        }

        assertEquals("connection reset", result.exceptionOrNull()?.message)
        assertTrue(targetDeleted)
    }

    @Test
    fun `target written halfway is deleted when the export is cancelled`() = runTest {
        var targetDeleted = false
        var finished = false
        lateinit var job: Job
        job = launch {
            writeTargetOrDelete(
                openTarget = { ByteArrayOutputStream() },
                deleteTarget = { targetDeleted = true },
                ioDispatcher = StandardTestDispatcher(testScheduler),
            ) {
                it.write(1)
                // 写到一半离开页面
                job.cancel()
                yield()
                finished = true
            }
        }
        job.join()

        assertTrue(job.isCancelled)
        assertFalse(finished)
        assertTrue(targetDeleted)
    }

    @Test
    fun `target that cannot be opened is left alone`() = runTest {
        var targetDeleted = false
        val result = runCatching {
            writeTargetOrDelete(
                openTarget = { throw FileNotFoundException("cannot truncate") },
                deleteTarget = { targetDeleted = true },
                ioDispatcher = StandardTestDispatcher(testScheduler),
            ) {}
        }

        assertTrue(result.exceptionOrNull() is FileNotFoundException)
        assertFalse(targetDeleted)
    }

    @Test
    fun `failure to delete the half written target is attached to the original error`() = runTest {
        val result = runCatching {
            writeTargetOrDelete(
                openTarget = { ByteArrayOutputStream() },
                deleteTarget = { throw IllegalStateException("cannot delete") },
                ioDispatcher = StandardTestDispatcher(testScheduler),
            ) { throw IOException("disk full") }
        }

        val error = result.exceptionOrNull()
        assertEquals("disk full", error?.message)
        assertEquals(listOf("cannot delete"), error?.suppressed?.map { it.message })
    }

    @Test
    fun `export failure is reported once`() = runTest {
        val failures = mutableListOf<Exception>()

        assertFalse(reportExportFailure(onFailure = { failures += it }) { throw IOException("disk full") })
        assertTrue(reportExportFailure(onFailure = { failures += it }) {})

        assertEquals(listOf("disk full"), failures.map { it.message })
    }

    @Test
    fun `cancellation is rethrown instead of reported as a failure`() = runTest {
        val failures = mutableListOf<Exception>()

        try {
            reportExportFailure(onFailure = { failures += it }) { throw CancellationException("left the page") }
            fail("cancellation should propagate")
        } catch (error: CancellationException) {
            assertEquals("left the page", error.message)
        }
        assertTrue(failures.isEmpty())
    }
}
