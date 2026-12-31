package me.rerere.rikkahub.ui.components.richtext.preview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgressiveHtmlTest {
    @Test
    fun `waits for visible static content before publishing a streaming prefix`() {
        for (code in listOf(
            """<div class="opt""",
            "<div>still writing",
            "<html><head><title>Quiz</title><style>body { color: red; }</style></head>",
            "<div> \n <div></div></div>",
            "<!-- <button>Start</button> -->",
            "<body><div><canvas></canvas></div><script>drawMap()</script>",
            "<div><svg><rect /></div>",
        )) {
            assertNull(code, extractProgressiveHtml(code))
        }
    }

    @Test
    fun `keeps completed blocks and blank-closes open elements before a partial tag`() {
        val heading = """<div class="card" data-label="a > b"><h2>Quiz</h2><p>What is 2 + 2?</p>"""
        val buttons = "<button>A. 3</button><button>B. 4</button>"
        val markup = """<!doctype html><HTML><HEAD><STYLE media="all">.card { padding: 1em; }</STYLE></HEAD>""" +
            """<BODY class="quiz">$heading$buttons<style>button { display: block; }</style><button class="opt"""
        val snapshot = extractProgressiveHtml(markup)
        assertNotNull(snapshot)
        assertEquals(".card { padding: 1em; }\nbutton { display: block; }", snapshot!!.styles)
        assertEquals("$heading$buttons</div>", snapshot.bodyHtml)
        assertEquals(mapOf("class" to "quiz"), snapshot.bodyAttributes)
        assertFalse(snapshot.hasScript)
    }

    @Test
    fun `collects scripts without executing or embedding them in the body`() {
        val heading = "<h2>Quiz</h2>"
        val option = "<button>Answer</button>"
        val snapshot = extractProgressiveHtml(
            """$heading<SCRIPT type="module">const html = "<div>";</SCRIPT>$option<script""",
        )
        assertNotNull(snapshot)
        assertEquals("$heading$option", snapshot!!.bodyHtml)
        assertTrue(snapshot.hasScript)
        assertEquals(1, snapshot.scripts.size)
        assertEquals("module", snapshot.scripts.single().type)
        assertTrue(snapshot.scripts.single().inHead == false)
    }

    @Test
    fun `does not publish an unfinished script style or comment`() {
        val heading = "<h2>Quiz</h2>"
        val option = "<button>Answer</button>"
        assertEquals(
            heading,
            extractProgressiveHtml("$heading<script>const html = '$option'")!!.bodyHtml,
        )
        assertEquals(
            heading,
            extractProgressiveHtml("$heading<style>.card { color: red; ")!!.bodyHtml,
        )
        assertEquals(
            heading,
            extractProgressiveHtml("$heading<!-- $option")!!.bodyHtml,
        )
    }

    @Test
    fun `extracts head and body scripts in document order`() {
        val snapshot = completeProgressiveHtml(
            """<html><head><script src="/assets/lib.js"></script><style>body{color:red}</style></head>""" +
                """<body><p>Body</p><script>runBody()</script></body></html>""",
        )
        assertEquals("<p>Body</p>", snapshot.bodyHtml)
        assertEquals("body{color:red}", snapshot.styles)
        assertEquals(2, snapshot.scripts.size)
        assertTrue(snapshot.scripts[0].inHead)
        assertEquals("/assets/lib.js", snapshot.scripts[0].src)
        assertFalse(snapshot.scripts[1].inHead)
        assertEquals("runBody()", snapshot.scripts[1].code)
    }

    @Test
    fun `only local asset scripts are accepted for execution`() {
        val scripts = listOf(
            InlineHtmlScript(code = "inline()"),
            InlineHtmlScript(src = "/assets/html/mermaid.min.js"),
            InlineHtmlScript(src = "https://rikkahub.local/assets/lib.js"),
            InlineHtmlScript(src = "https://cards.rikkahub.invalid/assets/katex.min.js"),
            InlineHtmlScript(src = "https://cards.rikkahub.invalid/assets/../evil.js"),
            InlineHtmlScript(src = "https://evil.example/script.js"),
        )
        assertEquals(
            listOf(
                "inline()",
                "/assets/html/mermaid.min.js",
                "https://rikkahub.local/assets/lib.js",
                "https://cards.rikkahub.invalid/assets/katex.min.js",
            ),
            allowedScripts(scripts).map { it.src ?: it.code },
        )
    }

    @Test
    fun `allowlisted local stylesheet links are rewritten to imports and remote links are dropped`() {
        val snapshot = completeProgressiveHtml(
            """<html><head>""" +
                """<link rel="stylesheet" href="https://cards.rikkahub.invalid/assets/katex.min.css">""" +
                """<link rel="stylesheet" href="https://evil.example/x.css">""" +
                """<link rel="stylesheet" href="/assets/cards/katex.min.css">""" +
                """</head><body><p>Body</p></body></html>""",
        )
        assertEquals(
            listOf(
                "https://cards.rikkahub.invalid/assets/katex.min.css",
                "/assets/cards/katex.min.css",
            ),
            snapshot.stylesheets,
        )
        val theme = InlinePreviewTheme(dark = false, surface = "#ffffff", onSurface = "#000000", primary = "#0000ff")
        val html = buildStandaloneHtml(
            code = """<html><head><link rel="stylesheet" href="https://cards.rikkahub.invalid/assets/katex.min.css">""" +
                """<link rel="stylesheet" href="https://evil.example/x.css"></head><body><p>Hi</p></body></html>""",
            previewLanguage = "html",
            theme = theme,
        )
        assertNotNull(html)
        assertTrue(html!!.contains("@import url(\"https://cards.rikkahub.invalid/assets/katex.min.css\")"))
        assertFalse(html.contains("evil.example"))
    }

    @Test
    fun `reports script presence inside inline SVG but strips it from the body`() {
        val snapshot = extractProgressiveHtml(
            """<div><svg><script>evil()</script><rect/></svg></div>""",
        )
        assertNotNull(snapshot)
        assertTrue(snapshot!!.hasScript)
        assertFalse(snapshot.bodyHtml.contains("evil()"))
    }

    @Test
    fun `completion flushes the final text and stops at the document end`() {
        assertEquals(
            "<p>Body</p>",
            extractProgressiveHtml("<html><head><title>Title</title></head><p>Body</p></html><p>Ignored</p>")!!.bodyHtml,
        )
        assertNull(extractProgressiveHtml("<html><body><p>Last line"))
        assertEquals(
            "<p>Last line</p>",
            completeProgressiveHtml("<html><body><p>Last line").bodyHtml,
        )
    }

    @Test
    fun `a canvas-only document becomes available at completion with its script`() {
        val markup = "<body><canvas></canvas><script>drawMap()</script></body>"
        assertNull(extractProgressiveHtml(markup))
        val completed = completeProgressiveHtml(markup)
        assertTrue(completed.hasScript)
        assertEquals("<canvas></canvas>", completed.bodyHtml)
    }

    @Test
    fun `relative card library scripts are normalized and executed in order`() {
        val code = """<div style="height:280px"><canvas id="c"></canvas>""" +
            """<script src="chart.umd.min.js"></script>""" +
            """<script>new Chart(document.getElementById('c'), {type:'bar'});</script></div>"""
        val snapshot = completeProgressiveHtml(code)
        val scripts = allowedScripts(snapshot.scripts)
        assertEquals(
            listOf(
                "https://cards.rikkahub.invalid/assets/chart.umd.min.js",
                null,
            ),
            scripts.map { it.src },
        )
        assertTrue(scripts[1].code.contains("new Chart"))
        val theme = InlinePreviewTheme(dark = true, surface = "#000000", onSurface = "#ffffff", primary = "#ff0000")
        val html = buildStandaloneHtml(code, "html", theme)
        assertNotNull(html)
        assertTrue(html!!.contains("https://cards.rikkahub.invalid/assets/chart.umd.min.js"))
        assertTrue(html.contains("new Chart"))
    }

    @Test
    fun `math-only cards auto-load bundled KaTeX mhchem and auto-render`() {
        val code = """<div><p>燃烧与沉淀（mhchem）：</p><p>\( \ce{2H2 + O2 -> 2H2O} \)</p></div>"""
        val snapshot = completeProgressiveHtml(code)
        val prepared = snapshot.withAutoMath(complete = true)
        val scripts = allowedScripts(prepared.scripts)
        assertEquals(
            listOf(
                "https://cards.rikkahub.invalid/assets/katex.min.js",
                "https://cards.rikkahub.invalid/assets/mhchem.min.js",
                "https://cards.rikkahub.invalid/assets/katex-auto-render.min.js",
                null,
            ),
            scripts.map { it.src },
        )
        assertTrue(scripts.last().code.contains("renderMathInElement"))
        val theme = InlinePreviewTheme(dark = true, surface = "#000000", onSurface = "#ffffff", primary = "#ff0000")
        val html = buildStandaloneHtml(code, "html", theme)
        assertNotNull(html)
        assertTrue(html!!.contains("@import url(\"https://cards.rikkahub.invalid/assets/katex.min.css\")"))
        assertTrue(html.contains("katex-auto-render.min.js"))
        assertTrue(html.contains("renderMathInElement"))
    }

    @Test
    fun `shells carry a network-blocking CSP and streaming update entry points`() {
        val theme = InlinePreviewTheme(dark = true, surface = "#000000", onSurface = "#ffffff", primary = "#ff0000")
        val shell = buildInlineHtmlShell(theme)
        assertTrue(shell.contains("connect-src 'none'"))
        assertTrue(shell.contains("window.__rikkaUpdateHtml"))
        assertTrue(shell.contains("window.__rikkaCompleteHtml"))
        assertTrue(shell.contains("AndroidPreviewBridge"))
        assertTrue(shell.contains("Content-Security-Policy"))
        assertTrue(buildInlineSvgShell(theme).contains("window.__rikkaUpdateSvg"))
    }

    @Test
    fun `inline shells inject md theme variables and runtime bridge at document build time`() {
        val theme = InlinePreviewTheme(
            dark = true,
            surface = "#121212",
            onSurface = "#E6E1E5",
            primary = "#D0BCFF",
            shellBackground = "#1C1B1F",
            colors = mapOf("--md-surface-container-low" to "#1D1B20"),
        )
        val variables = theme.allCssVariables()
        assertEquals(33, variables.size)
        assertEquals("#D0BCFF", variables["--md-primary"])
        assertEquals("#1D1B20", variables["--md-surface-container-low"])
        assertEquals("#1C1B1F", variables["--rikka-background"])
        assertEquals("dark", theme.schemeName)

        val shell = buildInlineHtmlShell(theme)
        assertTrue(shell.contains("""<html data-theme="dark" class="dark" style="color-scheme:dark">"""))
        assertTrue(shell.contains(":root { color-scheme: dark; --md-is-dark: 1;"))
        assertTrue(shell.contains("--md-primary:#D0BCFF;"))
        assertTrue(shell.contains("--rikka-background:#1C1B1F;"))
        assertTrue(shell.contains("window.__rikkaApplyTheme"))
        assertTrue(shell.contains("window.RikkaCardTheme"))
        assertTrue(shell.contains("rikka-theme-change"))
        assertTrue(shell.contains("prefers-color-scheme"))

        val svgShell = buildInlineSvgShell(theme)
        assertTrue(svgShell.contains("""<html data-theme="dark" class="dark" style="color-scheme:dark">"""))
        assertTrue(svgShell.contains("--md-primary:#D0BCFF;"))
        assertTrue(svgShell.contains("window.__rikkaApplyTheme"))

        val standalone = buildStandaloneHtml("<div>hi</div>", "html", theme)
        assertNotNull(standalone)
        assertTrue(standalone!!.contains("--md-primary:#D0BCFF;"))
        assertTrue(standalone.contains("window.__rikkaApplyTheme"))

        val update = buildInlineThemeUpdateScript(
            theme.copy(dark = false, primary = "#6750A4", colors = mapOf("--md-primary" to "#6750A4")),
        )
        assertTrue(update.contains("window.__rikkaApplyTheme"))
        assertTrue(update.contains("\"light\""))
        assertTrue(update.contains("\"--md-primary\":\"#6750A4\""))
    }

    @Test
    fun `standalone HTML keeps local scripts and strips remote ones`() {
        val theme = InlinePreviewTheme(dark = false, surface = "#ffffff", onSurface = "#000000", primary = "#0000ff")
        val html = buildStandaloneHtml(
            code = """<html><body><p>Hi</p><script>local()</script><script src="https://evil.example/x.js"></script></body></html>""",
            previewLanguage = "html",
            theme = theme,
        )
        assertNotNull(html)
        assertTrue(html!!.contains("local()"))
        assertFalse(html.contains("evil.example"))
        assertTrue(html.contains("connect-src 'none'"))
    }

    @Test
    fun `every streaming prefix of a quiz is safe to process`() {
        val quiz = buildString {
            append("<!doctype html><html><head><style>.card{padding:16px} button{display:block}</style></head><body class=\"quiz\">")
            append("<div class=\"card\"><h2>Question 1</h2>")
            append("<button id=\"a\">A</button><button id=\"b\">B</button><button id=\"c\">C</button>")
            append("<p id=\"answer\">Answer explanation</p></div>")
            append("<div class=\"card\"><h2>Question 2</h2><button>A</button><button>B</button></div>")
            append("<div class=\"card\"><h2>Question 3</h2><button>A</button><button>B</button></div>")
            append("<script>document.querySelectorAll('button').forEach(function(b){b.onclick=function(){window.__clicked=true;};});</script>")
            append("</body></html>")
        }
        var sawVisiblePrefix = false
        for (length in 1..quiz.length) {
            val snapshot = extractProgressiveHtml(quiz.substring(0, length))
            if (snapshot != null) {
                sawVisiblePrefix = true
                assertFalse(snapshot.bodyHtml.contains("<script", ignoreCase = true))
                assertTrue(snapshot.bodyHtml.endsWith("</div>"))
            }
        }
        assertTrue(sawVisiblePrefix)
        val final = completeProgressiveHtml(quiz)
        assertTrue(final.bodyHtml.contains("Question 1"))
        assertTrue(final.bodyHtml.contains("Question 2"))
        assertTrue(final.bodyHtml.contains("Question 3"))
        assertTrue(final.bodyHtml.contains("Answer explanation"))
        assertEquals(mapOf("class" to "quiz"), final.bodyAttributes)
        assertEquals(1, final.scripts.size)
        assertTrue(final.scripts.single().code.contains("__clicked"))
    }

}
