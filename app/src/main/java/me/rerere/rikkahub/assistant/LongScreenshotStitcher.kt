package me.rerere.rikkahub.assistant

import kotlin.math.abs
import kotlin.math.roundToInt

/** Streaming ARGB stitcher. Only output rows and the last screen's small signatures survive append. */
internal class LongScreenshotStitcher(
    private val maxFrames: Int = 7,
    private val minScrollPx: Int = 24,
) {
    init {
        require(maxFrames in 1..8 && minScrollPx > 0)
    }

    class Frame(val width: Int, val height: Int, val pixels: IntArray) {
        init {
            require(width > 0 && height > 0 && width.toLong() * height == pixels.size.toLong())
        }

        fun bounded(): Frame {
            val (w, h) = workingSize(width, height)
            if (w == width && h == height) return this
            val result = IntArray(w * h)
            for (y in 0 until h) {
                val start = (y.toLong() * height / h).toInt() * width
                for (x in 0 until w) result[y * w + x] = pixels[start + (x.toLong() * width / w).toInt()]
            }
            return Frame(w, h, result)
        }
    }

    companion object {
        private const val HEIGHT_LIMIT = 8192

        fun workingSize(width: Int, height: Int): Pair<Int, Int> {
            require(width > 0 && height > 0)
            val scale = minOf(1.0, 1080.0 / width, 2880.0 / height)
            return (width * scale).roundToInt().coerceAtLeast(1) to
                (height * scale).roundToInt().coerceAtLeast(1)
        }
    }

    private val rows = ArrayList<IntArray>()
    private var previous: Array<Signature>? = null
    val width get() = rows.first().size
    val height get() = rows.size
    var frameCount = 0
        private set
    var isBottomReached = false
        private set
    val canAppend get() = !isBottomReached && frameCount < maxFrames && height < HEIGHT_LIMIT
    fun row(y: Int): IntArray = rows[y]

    fun append(input: Frame) {
        check(canAppend)
        val frame = input.bounded()
        val old = previous
        val h = frame.height
        require(old == null || (frame.width == width && old.size == h)) { "Screen dimensions changed" }
        val next = Array(h) { Signature(frame, it) }
        if (old == null) {
            addRows(frame, 0, h)
        } else {
            val topLimit = h * 28 / 100
            val statusLimit = h * 6 / 100
            var top = 0
            var end = h
            while (top < topLimit && old[top].similar(next[top], 3)) top++
            if (top < statusLimit) {
                var probe = top
                while (probe < statusLimit && !old[probe].similarStatusBar(next[probe], 3)) probe++
                var probeEnd = probe
                while (probeEnd < statusLimit && old[probeEnd].similarStatusBar(next[probeEnd], 3)) probeEnd++
                if (probeEnd - probe >= maxOf(4, statusLimit / 4)) {
                    top = probeEnd
                    while (top < topLimit && old[top].similar(next[top], 3)) top++
                }
            }
            while (h - end < h / 4 && old[end - 1].similar(next[end - 1], 3)) end--
            val gestureFloor = (h - h * 3 / 100).coerceAtLeast(top)
            for (y in gestureFloor until end) {
                if (old[y].isFloatingGesturePill(next[y])) {
                    end = (y - 4).coerceAtLeast(gestureFloor)
                    break
                }
            }
            val shift = findShift(old, next, top, end)
            if (shift != null && shift < minScrollPx) {
                isBottomReached = true
                return
            }
            // Replace, rather than duplicate, the footer. On a jump there is no safe overlap
            // to discard, so retain the full moving band. Always reserve space for the footer.
            val start = end - (shift ?: (end - top))
            val count = minOf(end - start, HEIGHT_LIMIT - height)
            rows.subList(height - (h - end), height).clear()
            addRows(frame, start, start + count)
            addRows(frame, end, h)
        }
        previous = next
        frameCount++
    }

    private fun addRows(frame: Frame, start: Int, end: Int) {
        for (y in start until end) {
            rows.add(frame.pixels.copyOfRange(y * frame.width, (y + 1) * frame.width))
        }
    }

    /** A few averaged RGB bins tolerate JPEG noise without losing horizontal text edges. */
    private class Signature(frame: Frame, y: Int) {
        private val bins = minOf(frame.width, 32)
        private val rgb = IntArray(bins * 3)
        val textured: Boolean

        init {
            val base = y * frame.width
            var contrast = 0
            for (bin in 0 until bins) {
                val start = base + bin * frame.width / bins
                val end = base + (bin + 1) * frame.width / bins
                val i = bin * 3
                for (x in start until end) {
                    val color = frame.pixels[x]
                    rgb[i] += color ushr 16 and 255
                    rgb[i + 1] += color ushr 8 and 255
                    rgb[i + 2] += color and 255
                }
                for (k in i..i + 2) {
                    rgb[k] /= end - start
                    if (bin != 0) contrast = maxOf(contrast, abs(rgb[k] - rgb[k - 3]))
                }
            }
            textured = contrast >= 12
        }

        fun similar(other: Signature, tolerance: Int): Boolean =
            similarRange(other, 0, rgb.size, tolerance)

        /** Status-bar indicators (e.g. wake mic privacy pill or clock tick) mutate only one side. */
        fun similarStatusBar(other: Signature, tolerance: Int): Boolean {
            val mid = (bins / 2) * 3
            return similar(other, tolerance) ||
                (mid > 0 && (similarRange(other, 0, mid, tolerance) || similarRange(other, mid, rgb.size, tolerance)))
        }

        /** Edge-to-edge Android 15+ draws a centered gesture pill directly over scrolling content. */
        fun isFloatingGesturePill(other: Signature): Boolean {
            if (bins < 16) return false
            val c0 = bins * 13 / 32
            val c1 = (bins * 19 / 32).coerceAtLeast(c0 + 2)
            if (!similarRange(other, c0 * 3, c1 * 3, 8)) return false
            for (b in c0 + 1 until c1) {
                for (k in 0..2) if (abs(rgb[b * 3 + k] - rgb[c0 * 3 + k]) > 8) return false
            }
            fun meanLuma(b0: Int, b1: Int): Int {
                var sum = 0
                for (b in b0 until b1) sum += rgb[b * 3] + rgb[b * 3 + 1] + rgb[b * 3 + 2]
                return sum / ((b1 - b0) * 3)
            }
            val pill = meanLuma(c0, c1)
            val left = meanLuma(bins * 6 / 32, bins * 11 / 32)
            val right = meanLuma(bins * 21 / 32, bins * 26 / 32)
            return abs(pill - left) >= 24 && abs(pill - right) >= 24
        }

        private fun similarRange(other: Signature, start: Int, end: Int, tolerance: Int): Boolean {
            var budget = tolerance * (end - start)
            for (i in start until end) {
                budget -= abs(rgb[i] - other.rgb[i])
                if (budget < 0) return false
            }
            return true
        }
    }

    private fun findShift(old: Array<Signature>, next: Array<Signature>, top: Int, end: Int): Int? {
        if ((top until end).all { old[it].similar(next[it], 3) }) return 0
        fun features(rows: Array<Signature>) = BooleanArray(end) { y ->
            rows[y].textured || (y > top && !rows[y].similar(rows[y - 1], 12))
        }
        val before = features(old)
        val after = features(next)
        val band = end - top
        var best: Int? = null
        var bestScore = 0.0
        // Compare the previous suffix against the incoming prefix. Flat whitespace never
        // earns a vote. Prefer well-supported matches over tiny accidental suffixes.
        for (dy in 0..(band - maxOf(6, band / 32))) {
            val overlap = band - dy
            val step = maxOf(1, overlap / 160)
            var matches = 0
            var votes = 0
            for (y in top until end - dy step step) {
                if (!before[y + dy] && !after[y]) continue
                votes++
                if (old[y + dy].similar(next[y], 8)) matches++
            }
            if (matches < 4 || matches * 5 < votes * 4) continue
            val score = matches.toDouble() / (votes + 3)
            if (score > bestScore) {
                best = dy
                bestScore = score
            }
        }
        return best
    }
}
