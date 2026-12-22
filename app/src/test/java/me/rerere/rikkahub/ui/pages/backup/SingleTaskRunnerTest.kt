package me.rerere.rikkahub.ui.pages.backup

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SingleTaskRunnerTest {
    @Test
    fun `second task is rejected while one is running`() = runTest {
        val runner = SingleTaskRunner<String, Int>(this)
        val gate = CompletableDeferred<Unit>()
        var secondRan = false

        assertTrue(runner.start("export") {
            gate.await()
            1
        })
        advanceUntilIdle()
        assertEquals("export", runner.running.value)
        assertFalse(runner.start("import") {
            secondRan = true
            2
        })

        gate.complete(Unit)
        val outcome = runner.outcomes.first()

        assertEquals("export", outcome.kind)
        assertEquals(1, outcome.result.getOrNull())
        assertFalse(secondRan)
        assertNull(runner.running.value)
    }

    @Test
    fun `failure is delivered as outcome and runner accepts the next task`() = runTest {
        val runner = SingleTaskRunner<String, Int>(this)

        assertTrue(runner.start("import") { error("broken zip") })
        advanceUntilIdle()
        assertNull(runner.running.value)
        assertTrue(runner.start("export") { 7 })
        advanceUntilIdle()

        val outcomes = runner.outcomes.take(2).toList()
        assertEquals("import", outcomes[0].kind)
        assertEquals("broken zip", outcomes[0].result.exceptionOrNull()?.message)
        assertEquals("export", outcomes[1].kind)
        assertEquals(7, outcomes[1].result.getOrNull())
    }

    @Test
    fun `out of memory is delivered as a failure instead of escaping`() = runTest {
        val runner = SingleTaskRunner<String, Int>(this)

        assertTrue(runner.start("import") { throw OutOfMemoryError("data.json too large") })
        advanceUntilIdle()

        val outcome = runner.outcomes.first()
        assertTrue(outcome.result.exceptionOrNull() is OutOfMemoryError)
        assertNull(runner.running.value)
    }
}
