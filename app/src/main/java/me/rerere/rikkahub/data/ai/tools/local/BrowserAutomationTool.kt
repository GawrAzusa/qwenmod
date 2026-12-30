package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.browser.BrowserAction
import me.rerere.rikkahub.browser.BrowserDefaults
import me.rerere.rikkahub.browser.BrowserEngine
import me.rerere.rikkahub.browser.BrowserRequest
import me.rerere.rikkahub.browser.BrowserResult
import me.rerere.rikkahub.browser.BrowserScrollDirection
import me.rerere.rikkahub.browser.BrowserSnapshotFormatter
import me.rerere.rikkahub.browser.OffscreenWebViewBrowserEngine

const val WEB_BROWSER_TOOL_NAME = "web_browser"

private val SUPPORTED_ACTIONS = listOf(
    "open",
    "navigate",
    "snapshot",
    "click",
    "fill",
    "type",
    "scroll",
    "back",
    "clear_data",
    "close",
)

private val SCROLL_DIRECTIONS = listOf("down", "up", "top", "bottom")

/**
 * Builds the `web_browser` offscreen automated browser tool backed by [OffscreenWebViewBrowserEngine].
 *
 * Runs completely in the background without Shizuku, foreground focus theft, or `MediaProjection`
 * screen-capture prompts, and enforces strict SSRF guards allowing only public `http://` and `https://` URLs.
 */
fun buildBrowserAutomationTool(
    context: Context,
    engine: BrowserEngine = OffscreenWebViewBrowserEngine.shared(context),
): Tool = buildBrowserAutomationTool(engine)

fun buildBrowserAutomationTool(
    engine: BrowserEngine,
): Tool = Tool(
    name = WEB_BROWSER_TOOL_NAME,
    description = """
        Background offscreen automated web browser for dynamic web pages, multi-step navigation,
        clicking links/buttons, filling forms, and reading rendered DOM content without interrupting
        the user's screen. Only public http:// and https:// URLs are allowed.
        Workflow:
        1. Call action="open" (or "navigate") with url="https://..." to load a page and receive its initial snapshot
           (title, URL, scrollY/maxScrollY, numbered interactive elements [1]..[N] with stable data-ref attributes,
           and noise-stripped readable text).
        2. Interact using action="click" (by ref or CSS selector), action="fill" (or "type", by ref or selector with text and optional submit=true),
           action="scroll" (direction="down"|"up"|"top"|"bottom" or delta_y pixels), action="snapshot", or action="back".
        3. Call action="clear_data" to wipe cookies/storage/cache, or action="close" when finished to release the session immediately.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(SUPPORTED_ACTIONS.map(::JsonPrimitive)))
                    put(
                        "description",
                        "Browser operation: 'open'/'navigate', 'snapshot', 'click', 'fill'/'type', 'scroll', 'back', 'clear_data', or 'close'.",
                    )
                })
                put("url", buildJsonObject {
                    put("type", "string")
                    put("description", "Public http:// or https:// URL to open (required for 'open'/'navigate').")
                })
                put("ref", buildJsonObject {
                    put("type", "integer")
                    put("description", "Interactive element reference number from the latest snapshot (e.g. 1 for [1]) for 'click' or 'fill'/'type'.")
                })
                put("selector", buildJsonObject {
                    put("type", "string")
                    put("description", "CSS selector fallback for 'click', 'fill'/'type', or target scroll container for 'scroll'.")
                })
                put("text", buildJsonObject {
                    put("type", "string")
                    put("description", "Text value or <select> option value/label to enter for 'fill'/'type'.")
                })
                put("submit", buildJsonObject {
                    put("type", "boolean")
                    put("description", "When true on 'fill'/'type', presses Enter and submits the enclosing form after filling (default false).")
                })
                put("direction", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(SCROLL_DIRECTIONS.map(::JsonPrimitive)))
                    put("description", "Scroll direction for 'scroll': 'down' (default), 'up', 'top', or 'bottom'.")
                })
                put("delta_y", buildJsonObject {
                    put("type", "integer")
                    put("description", "Optional scroll amount in CSS pixels for 'scroll' (positive or negative when direction is omitted).")
                })
                put("max_chars", buildJsonObject {
                    put("type", "integer")
                    put(
                        "description",
                        "Maximum readable text characters returned in snapshot (default ${BrowserDefaults.DEFAULT_SNAPSHOT_MAX_CHARS}, max ${BrowserDefaults.MAX_SNAPSHOT_MAX_CHARS}).",
                    )
                })
                put("timeout_ms", buildJsonObject {
                    put("type", "integer")
                    put(
                        "description",
                        "Per-step timeout in milliseconds (default ${BrowserDefaults.DEFAULT_STEP_TIMEOUT_MS}, max ${BrowserDefaults.MAX_STEP_TIMEOUT_MS}).",
                    )
                })
            },
            required = listOf("action"),
        )
    },
    isReadOnlySafe = false,
    timeoutMillis = BrowserDefaults.MAX_STEP_TIMEOUT_MS + 5_000L,
    execute = { rawInput ->
        val outputText = executeBrowserToolCall(engine, rawInput)
        listOf(UIMessagePart.Text(outputText))
    },
)

internal suspend fun executeBrowserToolCall(
    engine: BrowserEngine,
    rawInput: JsonElement,
): String {
    val params: JsonObject = runCatching { rawInput.jsonObject }.getOrElse {
        return formatInvalidArgumentError(
            actionName = "unknown",
            error = "Tool arguments must be a JSON object",
        )
    }

    val rawAction = params.stringOrNull("action")
    if (rawAction.isNullOrBlank()) {
        return formatInvalidArgumentError(
            actionName = "unknown",
            error = "Missing required parameter 'action' (expected one of: ${SUPPORTED_ACTIONS.joinToString(", ")})",
        )
    }
    val action = BrowserAction.fromWireName(rawAction)
        ?: return formatInvalidArgumentError(
            actionName = rawAction,
            error = "Unsupported action '$rawAction' (expected one of: ${SUPPORTED_ACTIONS.joinToString(", ")})",
        )

    val rawDirection = params.stringOrNull("direction")
    val direction = if (rawDirection.isNullOrBlank()) {
        null
    } else {
        BrowserScrollDirection.fromWireName(rawDirection)
            ?: return BrowserSnapshotFormatter.formatResult(
                BrowserResult.failure(
                    action = action,
                    error = "Unsupported scroll direction '$rawDirection' (expected one of: ${SCROLL_DIRECTIONS.joinToString(", ")})",
                ),
            )
    }

    val ref = params.flexibleRefOrNull("ref")
    if (params.containsNonNull("ref") && (ref == null || ref <= 0)) {
        return BrowserSnapshotFormatter.formatResult(
            BrowserResult.failure(
                action = action,
                error = "Parameter 'ref' must be a positive integer matching an interactive element [ref] from snapshot",
            ),
        )
    }

    val request = BrowserRequest(
        action = action,
        url = params.stringOrNull("url"),
        ref = ref,
        selector = params.stringOrNull("selector"),
        text = params.stringOrNull("text") ?: params.stringOrNull("value"),
        submit = params.flexibleBoolean("submit", default = false),
        direction = direction,
        deltaY = params.flexibleIntOrNull("delta_y")
            ?: params.flexibleIntOrNull("pixels")
            ?: params.flexibleIntOrNull("amount"),
        maxChars = params.flexibleIntOrNull("max_chars"),
        timeoutMillis = params.flexibleLongOrNull("timeout_ms") ?: params.flexibleLongOrNull("timeout"),
    )

    val result = engine.execute(request)
    return BrowserSnapshotFormatter.formatResult(result)
}

private fun formatInvalidArgumentError(actionName: String, error: String): String =
    "Status: error\nAction: $actionName\nError: $error"

private fun JsonObject.containsNonNull(key: String): Boolean {
    val el = this[key] ?: return false
    return el is JsonPrimitive && (el.isString || el.contentOrNull != null)
}

private fun JsonObject.stringOrNull(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.flexibleIntOrNull(key: String): Int? {
    val prim = this[key] as? JsonPrimitive ?: return null
    return prim.intOrNull ?: prim.contentOrNull?.trim()?.toIntOrNull()
}

private fun JsonObject.flexibleLongOrNull(key: String): Long? {
    val prim = this[key] as? JsonPrimitive ?: return null
    return prim.longOrNull ?: prim.contentOrNull?.trim()?.toLongOrNull()
}

private fun JsonObject.flexibleRefOrNull(key: String): Int? {
    val prim = this[key] as? JsonPrimitive ?: return null
    prim.intOrNull?.let { return it }
    val cleaned = prim.contentOrNull?.trim()?.removeSurrounding("[", "]")?.trim() ?: return null
    return cleaned.toIntOrNull()
}

private fun JsonObject.flexibleBoolean(key: String, default: Boolean): Boolean {
    val prim = this[key] as? JsonPrimitive ?: return default
    prim.booleanOrNull?.let { return it }
    return when (prim.contentOrNull?.trim()?.lowercase()) {
        "true", "1" -> true
        "false", "0" -> false
        else -> default
    }
}
