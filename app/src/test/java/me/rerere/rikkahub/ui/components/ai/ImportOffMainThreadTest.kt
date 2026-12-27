package me.rerere.rikkahub.ui.components.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.ContinuationInterceptor

@OptIn(ExperimentalCoroutinesApi::class, kotlinx.coroutines.DelicateCoroutinesApi::class)
class ImportOffMainThreadTest {
    @Test
    fun `copy runs on the io dispatcher and result is returned to caller`() = runTest {
        newSingleThreadContext("io").use { io ->
            val callerThread = Thread.currentThread()
            var copyThread: Thread? = null
            val discarded = mutableListOf<List<String>>()

            val result = importOffMainThread(
                copy = {
                    copyThread = Thread.currentThread()
                    listOf("a", "b")
                },
                discard = { discarded += it },
                ioDispatcher = io,
            )

            assertEquals(listOf("a", "b"), result)
            assertNotEquals(callerThread, copyThread)
            assertTrue(discarded.isEmpty())
        }
    }

    @Test
    fun `cancelled during copy discards copied files and never returns them`() = runTest {
        assertCancelledCopyIsDiscarded(StandardTestDispatcher(testScheduler))
    }

    @Test
    fun `cancelled during copy on the caller dispatcher is discarded too`() = runTest {
        assertCancelledCopyIsDiscarded(coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
    }

    private suspend fun TestScope.assertCancelledCopyIsDiscarded(io: CoroutineDispatcher) {
        val discarded = mutableListOf<List<String>>()
        var committed: List<String>? = null
        var cancelledError: Throwable? = null
        lateinit var job: Job

        job = launch {
            try {
                committed = importOffMainThread(
                    copy = {
                        // 模拟复制中途离开页面：取消发生时阻塞复制仍会跑完
                        job.cancel()
                        listOf("copied")
                    },
                    discard = { discarded += it },
                    ioDispatcher = io,
                )
            } catch (e: CancellationException) {
                cancelledError = e
                throw e
            }
        }
        job.join()

        assertNull(committed)
        assertEquals(listOf(listOf("copied")), discarded)
        assertTrue(cancelledError is CancellationException)
    }
}
