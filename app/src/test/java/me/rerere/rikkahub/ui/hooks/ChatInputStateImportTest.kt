package me.rerere.rikkahub.ui.hooks

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatInputStateImportTest {
    @Test
    fun `input is importing while a copy is in progress and resets after success`() = runTest {
        val state = ChatInputState()
        val gate = CompletableDeferred<Unit>()
        val job = launch { state.trackImport { gate.await() } }
        runCurrent()

        assertTrue(state.isImporting())
        gate.complete(Unit)
        job.join()
        assertFalse(state.isImporting())
    }

    @Test
    fun `importing resets when the copy fails`() = runTest {
        val state = ChatInputState()
        val result = runCatching { state.trackImport { error("disk full") } }

        assertEquals("disk full", result.exceptionOrNull()?.message)
        assertFalse(state.isImporting())
    }

    @Test
    fun `importing resets when the copy is cancelled`() = runTest {
        val state = ChatInputState()
        val job = launch { state.trackImport { CompletableDeferred<Unit>().await() } }
        runCurrent()
        assertTrue(state.isImporting())

        job.cancel()
        job.join()
        assertFalse(state.isImporting())
    }

    @Test
    fun `concurrent imports keep the input blocked until the last one ends`() = runTest {
        val state = ChatInputState()
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        launch { state.trackImport { first.await() } }
        launch { state.trackImport { second.await() } }
        runCurrent()

        first.complete(Unit)
        runCurrent()
        assertTrue(state.isImporting())
        second.complete(Unit)
        runCurrent()
        assertFalse(state.isImporting())
    }
}
