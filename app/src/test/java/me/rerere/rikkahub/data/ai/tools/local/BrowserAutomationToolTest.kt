package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.browser.BrowserAction
import me.rerere.rikkahub.browser.BrowserEngine
import me.rerere.rikkahub.browser.BrowserInteractiveElement
import me.rerere.rikkahub.browser.BrowserRequest
import me.rerere.rikkahub.browser.BrowserResult
import me.rerere.rikkahub.browser.BrowserScrollDirection
import me.rerere.rikkahub.browser.BrowserSnapshot
import me.rerere.rikkahub.browser.CapturedJsDialog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserAutomationToolTest {

    private class RecordingBrowserEngine(
        private val responder: (BrowserRequest) -> BrowserResult,
    ) : BrowserEngine {
        val requests = mutableListOf<BrowserRequest>()
        var closed = false

        override suspend fun execute(request: BrowserRequest): BrowserResult {
            requests.add(request)
            return responder(request)
        }

        override suspend fun close() {
            closed = true
        }
    }

    private fun sampleSnapshot(
        url: String = "https://example.com/",
        title: String = "Example Domain",
        scrollY: Int = 0,
        maxScrollY: Int = 1200,
    ) = BrowserSnapshot(
        url = url,
        title = title,
        scrollY = scrollY,
        maxScrollY = maxScrollY,
        elements = listOf(
            BrowserInteractiveElement(
                ref = 1,
                role = "link",
                tag = "a",
                label = "More information...",
                href = "https://www.iana.org/domains/example",
            ),
            BrowserInteractiveElement(
                ref = 2,
                role = "input",
                tag = "input",
                inputType = "text",
                label = "Query",
                name = "q",
                placeholder = "Search...",
                value = "",
            ),
        ),
        content = "Example Domain\nThis domain is for use in illustrative examples.",
        capturedDialogs = listOf(CapturedJsDialog("confirm", "Continue?")),
    )

    @Test
    fun exposesExpectedWebBrowserToolSchemaAndMetadata() {
        val engine = RecordingBrowserEngine { req -> BrowserResult.success(req.action) }
        val tool = buildBrowserAutomationTool(engine)

        assertEquals("web_browser", tool.name)
        assertFalse(tool.isReadOnlySafe)
        assertTrue((tool.timeoutMillis ?: 0L) >= 30_000L)

        val schema = tool.parameters() as InputSchema.Obj
        assertEquals(listOf("action"), schema.required)
        val actionsEnum = schema.properties["action"]!!
            .jsonObject["enum"]!!
            .jsonArray
            .map { it.jsonPrimitive.content }
        assertTrue(
            actionsEnum.containsAll(
                listOf("open", "navigate", "snapshot", "click", "fill", "type", "scroll", "back", "clear_data", "close"),
            ),
        )
        assertTrue("url" in schema.properties)
        assertTrue("ref" in schema.properties)
        assertTrue("selector" in schema.properties)
        assertTrue("text" in schema.properties)
        assertTrue("submit" in schema.properties)
        assertTrue("direction" in schema.properties)
        assertTrue("delta_y" in schema.properties)
        assertTrue("max_chars" in schema.properties)
        assertTrue("timeout_ms" in schema.properties)
    }

    @Test
    fun dispatchesAllActionsAndAliasesAndFormatsSnapshotsCleanly() = runTest {
        val engine = RecordingBrowserEngine { req ->
            when (req.action) {
                BrowserAction.OPEN -> BrowserResult.success(req.action, "Opened ${req.url}", sampleSnapshot(url = req.url.orEmpty()))
                BrowserAction.SNAPSHOT -> BrowserResult.success(req.action, snapshot = sampleSnapshot())
                BrowserAction.CLICK -> BrowserResult.success(req.action, "Clicked ref=${req.ref ?: req.selector}", sampleSnapshot())
                BrowserAction.FILL -> BrowserResult.success(req.action, "Filled '${req.text}' submit=${req.submit}", sampleSnapshot())
                BrowserAction.SCROLL -> BrowserResult.success(req.action, "Scrolled", sampleSnapshot(scrollY = 640))
                BrowserAction.BACK -> BrowserResult.success(req.action, "Back ok", sampleSnapshot())
                BrowserAction.CLEAR_DATA -> BrowserResult.success(req.action, "Cleared data")
                BrowserAction.CLOSE -> BrowserResult.success(req.action, "Closed session")
            }
        }
        val tool = buildBrowserAutomationTool(engine)

        // 1. navigate alias -> OPEN
        val openParts = tool.execute(
            buildJsonObject {
                put("action", "navigate")
                put("url", "https://example.com/")
                put("max_chars", 12000)
                put("timeout_ms", 20000)
            },
        )
        val openText = (openParts.single() as UIMessagePart.Text).text
        assertEquals(BrowserAction.OPEN, engine.requests.last().action)
        assertEquals("https://example.com/", engine.requests.last().url)
        assertEquals(12000, engine.requests.last().maxChars)
        assertEquals(20000L, engine.requests.last().timeoutMillis)
        assertTrue(openText.contains("Status: ok"))
        assertTrue(openText.contains("Title: Example Domain"))
        assertTrue(openText.contains("Scroll: 0/1200"))
        assertTrue(openText.contains("[1] link \"More information...\" -> https://www.iana.org/domains/example (data-ref=\"1\")"))
        assertTrue(openText.contains("[2] input[text] \"Query\" name=\"q\" placeholder=\"Search...\" value=\"\" (data-ref=\"2\")"))
        assertTrue(openText.contains("- [confirm] Continue? (auto-dismissed)"))

        // 2. type alias -> FILL with string-wrapped "[2]" ref and submit=true
        val fillParts = tool.execute(
            buildJsonObject {
                put("action", "type")
                put("ref", "[2]")
                put("text", "rikkahub browser")
                put("submit", true)
            },
        )
        val fillText = (fillParts.single() as UIMessagePart.Text).text
        assertEquals(BrowserAction.FILL, engine.requests.last().action)
        assertEquals(2, engine.requests.last().ref)
        assertEquals("rikkahub browser", engine.requests.last().text)
        assertTrue(engine.requests.last().submit)
        assertTrue(fillText.contains("Status: ok"))

        // 3. click, scroll, snapshot, back, clear_data, close
        tool.execute(buildJsonObject { put("action", "click"); put("ref", 1) })
        assertEquals(BrowserAction.CLICK, engine.requests.last().action)
        assertEquals(1, engine.requests.last().ref)

        tool.execute(buildJsonObject { put("action", "scroll"); put("direction", "down"); put("delta_y", 500) })
        assertEquals(BrowserAction.SCROLL, engine.requests.last().action)
        assertEquals(BrowserScrollDirection.DOWN, engine.requests.last().direction)
        assertEquals(500, engine.requests.last().deltaY)

        tool.execute(buildJsonObject { put("action", "snapshot") })
        assertEquals(BrowserAction.SNAPSHOT, engine.requests.last().action)

        tool.execute(buildJsonObject { put("action", "back") })
        assertEquals(BrowserAction.BACK, engine.requests.last().action)

        tool.execute(buildJsonObject { put("action", "clear_data") })
        assertEquals(BrowserAction.CLEAR_DATA, engine.requests.last().action)

        val closeParts = tool.execute(buildJsonObject { put("action", "close") })
        assertEquals(BrowserAction.CLOSE, engine.requests.last().action)
        assertTrue((closeParts.single() as UIMessagePart.Text).text.contains("Closed session"))
    }

    @Test
    fun rejectsMalformedArgumentsUnsupportedActionsAndNonPositiveRefsGracefully() = runTest {
        val engine = RecordingBrowserEngine { req ->
            BrowserResult.failure(req.action, "Engine error")
        }
        val tool = buildBrowserAutomationTool(engine)

        // Non-object JSON input
        val nonObj = (tool.execute(JsonArray(listOf(JsonPrimitive("open")))).single() as UIMessagePart.Text).text
        assertTrue(nonObj.contains("Status: error"))
        assertTrue(nonObj.contains("JSON object"))

        // Missing action
        val missingAction = (tool.execute(buildJsonObject { put("url", "https://example.com") }).single() as UIMessagePart.Text).text
        assertTrue(missingAction.contains("Status: error"))
        assertTrue(missingAction.contains("Missing required parameter 'action'"))

        // Unknown action
        val badAction = (tool.execute(buildJsonObject { put("action", "eval_arbitrary_root") }).single() as UIMessagePart.Text).text
        assertTrue(badAction.contains("Status: error"))
        assertTrue(badAction.contains("Unsupported action"))

        // Invalid scroll direction
        val badDir = (tool.execute(buildJsonObject { put("action", "scroll"); put("direction", "diagonal") }).single() as UIMessagePart.Text).text
        assertTrue(badDir.contains("Status: error"))
        assertTrue(badDir.contains("Unsupported scroll direction"))

        // Invalid non-positive ref
        val badRef = (tool.execute(buildJsonObject { put("action", "click"); put("ref", 0) }).single() as UIMessagePart.Text).text
        assertTrue(badRef.contains("Status: error"))
        assertTrue(badRef.contains("positive integer"))
        assertTrue("Engine should not have been invoked for invalid parameters", engine.requests.isEmpty())
    }
}
