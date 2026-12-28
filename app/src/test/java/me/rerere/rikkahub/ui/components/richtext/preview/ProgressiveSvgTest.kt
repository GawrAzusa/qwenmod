package me.rerere.rikkahub.ui.components.richtext.preview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgressiveSvgTest {
    @Test
    fun `waits for a root and a complete graphic`() {
        for (code in listOf(
            "<svg",
            """<svg width="10"""",
            "<svg></svg>",
            "<svg/>",
            "<svg><g/>",
            "<svg><rect",
        )) {
            assertNull(code, extractProgressiveSvg(code))
        }
    }

    @Test
    fun `closes container elements after the last complete graphic`() {
        val prefix = """<svg><g id="outer"><g><rect width="10"/>"""
        assertEquals(
            "$prefix</g></g></svg>",
            extractProgressiveSvg(prefix + """<rect x="1"""),
        )
        assertEquals(
            "<svg><path/></svg>",
            extractProgressiveSvg("<svg><path/><g><rect"),
        )
    }

    @Test
    fun `publishes atomic elements only after their closing tags`() {
        val rect = "<svg><rect/>"
        val defs = "<defs><linearGradient id='paint'><stop offset='0'/></linearGradient>"
        val text = "<text><![CDATA[a < b]]><tspan>label</tspan>"

        assertNull(extractProgressiveSvg("<svg>$defs"))
        assertNull(extractProgressiveSvg("<svg>$text"))
        assertNull(extractProgressiveSvg("<svg>$defs<rect/></defs></svg>"))
        assertEquals("$rect</svg>", extractProgressiveSvg(rect + defs))
        assertEquals("<svg>$defs</defs><rect/></svg>", extractProgressiveSvg("<svg>$defs</defs><rect/>"))
        assertEquals("$rect</svg>", extractProgressiveSvg(rect + text))
        assertEquals("$rect$text</text></svg>", extractProgressiveSvg("$rect$text</text><path"))
    }

    @Test
    fun `skips comments and respects quoted tag delimiters`() {
        val root = """<svg aria-label="a > b">"""
        val comment = "<!-- <path/> -->"
        assertNull(extractProgressiveSvg(root + comment))
        assertEquals(
            "$root$comment<circle/></svg>",
            extractProgressiveSvg("<!-- <svg> -->$root$comment<circle/><!-- <rect/>"),
        )
    }

    @Test
    fun `preserves a complete document including title and style`() {
        val svg = """
            <svg viewBox="0 0 120 60" xmlns="http://www.w3.org/2000/svg">
              <style>.wire { stroke: red; }</style>
              <title>Rectifier</title>
              <g><rect width="120" height="60"/><text>Label</text></g>
              <!-- footer -->
            </svg>
        """.trimIndent()
        assertEquals(svg, extractProgressiveSvg(svg))
    }

    @Test
    fun `strips SVG scripts before anything is inserted into the DOM`() {
        val svg = """<svg><script>alert(1)</script><rect/></svg>"""
        val result = extractProgressiveSvg(svg)
        assertNotNull(result)
        assertFalse(result!!.contains("script"))
        assertFalse(result.contains("alert"))
    }

    @Test
    fun `estimates viewBox and width-height aspect ratios`() {
        assertEquals(2f, estimateSvgAspectRatio("""<svg viewBox="0 0 200 100"></svg>""")!!, 0.001f)
        assertEquals(0.5f, estimateSvgAspectRatio("""<svg width="100" height="200"></svg>""")!!, 0.001f)
        assertNull(estimateSvgAspectRatio("<svg></svg>"))
        assertNull(estimateSvgAspectRatio("not an svg"))
    }

    @Test
    fun `every streaming prefix of a diagram is safe to process`() {
        val svg = """
            <svg viewBox="0 0 320 140" xmlns="http://www.w3.org/2000/svg">
              <defs><linearGradient id="wire"><stop offset="0" stop-color="#f00"/></linearGradient></defs>
              <g id="rectifier">
                <line x1="10" y1="20" x2="80" y2="20" stroke="url(#wire)"/>
                <rect x="80" y="10" width="40" height="20"/>
                <circle cx="160" cy="70" r="18"/>
                <path d="M 180 70 L 220 40 L 220 100 Z"/>
              </g>
              <text x="20" y="130">Three-phase bridge</text>
            </svg>
        """.trimIndent()
        var sawPrefix = false
        for (length in 1..svg.length) {
            val prefix = extractProgressiveSvg(svg.substring(0, length))
            if (prefix != null) {
                sawPrefix = true
                assertTrue(prefix.endsWith("</svg>"))
            }
        }
        assertTrue(sawPrefix)
        assertEquals(svg, extractProgressiveSvg(svg))
    }

}
