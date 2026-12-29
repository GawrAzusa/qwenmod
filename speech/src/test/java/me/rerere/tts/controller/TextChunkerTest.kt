package me.rerere.tts.controller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TextChunkerTest {
    @Test
    fun onlyTheOpeningClauseIsEmittedEarly() {
        val chunks = TextChunker().split("哼，听好了，本小姐弄好啦！你再检查一下。\n\n这是第二段，保持连贯。")
        assertEquals(listOf("哼，听好了，", "本小姐弄好啦！你再检查一下。", "这是第二段，保持连贯。"), chunks.map { it.text })
        assertEquals(listOf(0, 1, 2), chunks.map { it.index })
    }

    @Test
    fun punctuationBoundariesDoNotBreakNumbers() {
        val chunker = TextChunker()
        for (mark in "。！？，、：；.!?:;,\n") {
            val prefix = "数值约为3.14和5,315"
            assertEquals(listOf((prefix + mark).trim(), "下一句"), chunker.split("$prefix${mark}下一句").map { it.text })
        }
    }

    @Test
    fun respectsParagraphsAndLengthBudgetAfterFirstChunk() {
        val chunker = TextChunker(maxChunkLength = 8)
        assertEquals(listOf("本小姐弄好啦！", "第一句。第二句。", "第三句。"),
            chunker.split("本小姐弄好啦！第一句。第二句。第三句。").map { it.text })
        assertEquals(listOf("嗯。", "第一句话说完。继续。"), TextChunker().split("嗯。\n\n第一句话说完。继续。").map { it.text })
        assertTrue(chunker.split("  \n").isEmpty())
    }
}
