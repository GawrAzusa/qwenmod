package me.rerere.rikkahub.assistant

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private const val HEADER = 0xff3366ff.toInt()
private const val FOOTER = 0xffee3366.toInt()

internal fun longPage(offset: Int, height: Int = 280): LongScreenshotStitcher.Frame {
    val width = 96
    val pixels = IntArray(width * height) { i ->
        val y = i / width
        when {
            y < 48 -> HEADER
            y >= height - 32 -> FOOTER
            else -> {
                val line = y + offset
                val gray = ((line * 73 + i % width * (line % 23 + 1)) and 255)
                0xff000000.toInt() or (gray * 0x010101)
            }
        }
    }
    return LongScreenshotStitcher.Frame(width, height, pixels)
}

class LongScreenshotStitcherTest {
    @Test fun stickyBarsAppearOnceAndEveryContentRowIsContinuous() {
        val stitcher = LongScreenshotStitcher()
        for (offset in listOf(0, 87, 186, 224)) stitcher.append(longPage(offset))
        assertEquals(4, stitcher.frameCount)
        assertEquals(504, stitcher.height)
        val expected = longPage(0, height = 504)
        for (y in 0 until stitcher.height) {
            assertArrayEquals("row $y", expected.pixels.copyOfRange(y * 96, (y + 1) * 96), stitcher.row(y))
        }
    }

    @Test fun identicalAndSubThresholdScrollAreTerminalAndNeverAppended() {
        for (shift in listOf(0, 1, 23)) {
            val stitcher = LongScreenshotStitcher()
            stitcher.append(longPage(0))
            stitcher.append(longPage(shift))
            assertTrue(stitcher.isBottomReached)
            assertFalse(stitcher.canAppend)
            assertEquals(1, stitcher.frameCount)
            assertEquals(280, stitcher.height)
        }
        val stitcher = LongScreenshotStitcher()
        stitcher.append(longPage(0))
        stitcher.append(longPage(24))
        assertEquals(304, stitcher.height)
    }

    @Test fun blankRowsCannotVoteForFalseOverlapOnJump() {
        val stitcher = LongScreenshotStitcher()
        for (offset in listOf(0, 600)) {
            val frame = longPage(offset)
            for (y in 55..240) {
                if (y % 32 < 26) frame.pixels.fill(-1, y * 96, (y + 1) * 96)
            }
            stitcher.append(frame)
        }
        assertFalse(stitcher.isBottomReached)
        assertEquals(480, stitcher.height)
        assertEquals(longPage(600).pixels[48 * 96], stitcher.row(248)[0])
        assertEquals(FOOTER, stitcher.row(448)[0])
    }

    @Test fun mildCompressionNoiseAndWhitespacePreserveAlignment() {
        val stitcher = LongScreenshotStitcher()
        for (offset in listOf(0, 102)) {
            val frame = longPage(offset)
            for (y in 48 until 248) {
                if ((y + offset) % 30 < 18) frame.pixels.fill(-1, y * 96, (y + 1) * 96)
                if (offset != 0) for (x in 0 until 96) {
                    frame.pixels[y * 96 + x] = frame.pixels[y * 96 + x] xor 0x030303
                }
            }
            stitcher.append(frame)
        }
        assertEquals(382, stitcher.height)
    }

    @Test fun eightLargeFramesStreamIntoCappedOutputKeepingTheLastNavbar() {
        val stitcher = LongScreenshotStitcher(maxFrames = 8)
        val width = 1440
        val height = 3200
        val pixels = IntArray(width * height)
        repeat(8) { frame ->
            for (y in 0 until height) {
                val line = y + frame * 1200
                val color = when {
                    y < 200 -> HEADER
                    y >= 3000 -> FOOTER
                    else -> 0xff000000.toInt() or ((line * 104729) and 0xffffff)
                }
                pixels.fill(color, y * width, (y + 1) * width)
            }
            assertTrue(stitcher.canAppend)
            stitcher.append(LongScreenshotStitcher.Frame(width, height, pixels))
            assertTrue(stitcher.height <= 8192)
        }
        assertEquals(8, stitcher.frameCount)
        assertEquals(1080, stitcher.width)
        assertEquals(8192, stitcher.height)
        assertEquals(FOOTER, stitcher.row(8191)[0])
        assertFalse(stitcher.canAppend)
    }

    @Test fun defaultLimitStopsEvenWhenHeightBudgetRemains() {
        val stitcher = LongScreenshotStitcher()
        repeat(7) { stitcher.append(longPage(it * 80)) }
        assertEquals(7, stitcher.frameCount)
        assertFalse(stitcher.canAppend)
        assertFalse(stitcher.isBottomReached)
    }

    @Test fun statusBarPrivacyIndicatorChangeStillStripsStickyHeaderAndAlignsSeam() {
        fun pageWithStatusBar(offset: Int, micPillOnRight: Boolean): LongScreenshotStitcher.Frame {
            val width = 96
            val height = 400
            val base = longPage(offset, height = height)
            for (y in 0 until 20) {
                for (x in 0 until width) {
                    base.pixels[y * width + x] = when {
                        micPillOnRight && y < 3 -> 0xff1f2d40.toInt()
                        micPillOnRight && y in 5..15 && x >= width * 2 / 3 -> 0xff1e8e3e.toInt()
                        else -> 0xff223344.toInt()
                    }
                }
            }
            return base
        }

        val stitcher = LongScreenshotStitcher()
        val first = pageWithStatusBar(offset = 0, micPillOnRight = true)
        val second = pageWithStatusBar(offset = 110, micPillOnRight = false)
        stitcher.append(first)
        stitcher.append(second)

        assertEquals(2, stitcher.frameCount)
        assertEquals(510, stitcher.height)
        for (y in 48 until stitcher.height - 32) {
            assertFalse("unexpected duplicate sticky header at row $y", stitcher.row(y)[0] == HEADER)
        }
    }

    @Test fun edgeToEdgeFloatingGesturePillIsStrippedFromIntermediateSeams() {
        val pill = 0xff5c5c5c.toInt()
        fun edgeToEdgePage(offset: Int): LongScreenshotStitcher.Frame {
            val width = 96
            val height = 400
            val pixels = IntArray(width * height) { i ->
                val x = i % width
                val y = i / width
                when {
                    y < 48 -> HEADER
                    y in 391..394 && x in 36 until 60 -> pill
                    else -> {
                        val line = y + offset
                        val gray = 140 + ((line * 73 + x * (line % 23 + 1)) % 110)
                        0xff000000.toInt() or (gray * 0x010101)
                    }
                }
            }
            return LongScreenshotStitcher.Frame(width, height, pixels)
        }

        val stitcher = LongScreenshotStitcher()
        stitcher.append(edgeToEdgePage(0))
        stitcher.append(edgeToEdgePage(120))

        assertEquals(2, stitcher.frameCount)
        assertEquals(520, stitcher.height)
        for (y in 48 until stitcher.height - 12) {
            assertFalse("unexpected intermediate gesture pill at row $y", stitcher.row(y)[48] == pill)
        }
        assertEquals(pill, stitcher.row(512)[48])
    }
}
