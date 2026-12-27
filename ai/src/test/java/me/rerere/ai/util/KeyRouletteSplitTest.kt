package me.rerere.ai.util

import org.junit.Assert.assertEquals
import org.junit.Test

class KeyRouletteSplitTest {
    private fun pickedKeys(keys: String): Set<String> {
        val roulette = KeyRoulette.default()
        return (1..300).map { roulette.next(keys) }.toSet()
    }

    @Test
    fun `full width commas separate keys like half width ones`() {
        assertEquals(setOf("k1", "k2", "k3"), pickedKeys("k1，k2，k3"))
        assertEquals(setOf("k1", "k2"), pickedKeys("k1 ， k2，"))
    }

    @Test
    fun `existing separators still work and keys keep their punctuation`() {
        assertEquals(setOf("sk-a_b.c", "k2", "k3", "k4"), pickedKeys("sk-a_b.c, k2\nk3\tk4"))
        assertEquals(setOf("only-key"), pickedKeys("  only-key  "))
    }
}
