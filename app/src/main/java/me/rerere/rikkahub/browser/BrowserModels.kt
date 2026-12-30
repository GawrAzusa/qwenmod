package me.rerere.rikkahub.browser

import kotlinx.serialization.Serializable

object BrowserDefaults {
    const val DEFAULT_STEP_TIMEOUT_MS = 15_000L
    const val MAX_STEP_TIMEOUT_MS = 30_000L
    const val DEFAULT_IDLE_TIMEOUT_MS = 3 * 60 * 1_000L
    const val DEFAULT_SNAPSHOT_MAX_CHARS = 16_000
    const val MAX_SNAPSHOT_MAX_CHARS = 28_000
    const val MIN_SNAPSHOT_MAX_CHARS = 64
    const val DEFAULT_VIEWPORT_WIDTH = 1280
    const val DEFAULT_VIEWPORT_HEIGHT = 800
    const val DEFAULT_SETTLE_DELAY_MS = 180L
}

enum class BrowserAction(val wireName: String) {
    OPEN("open"),
    SNAPSHOT("snapshot"),
    CLICK("click"),
    FILL("fill"),
    SCROLL("scroll"),
    BACK("back"),
    CLEAR_DATA("clear_data"),
    CLOSE("close");

    companion object {
        fun fromWireName(raw: String?): BrowserAction? = when (raw?.trim()?.lowercase()) {
            "open", "navigate" -> OPEN
            "snapshot" -> SNAPSHOT
            "click" -> CLICK
            "fill", "type" -> FILL
            "scroll" -> SCROLL
            "back" -> BACK
            "clear_data" -> CLEAR_DATA
            "close" -> CLOSE
            else -> null
        }
    }
}

enum class BrowserScrollDirection(val wireName: String) {
    DOWN("down"),
    UP("up"),
    TOP("top"),
    BOTTOM("bottom");

    companion object {
        fun fromWireName(raw: String?): BrowserScrollDirection? = when (raw?.trim()?.lowercase()) {
            "down" -> DOWN
            "up" -> UP
            "top" -> TOP
            "bottom" -> BOTTOM
            else -> null
        }
    }
}

@Serializable
data class CapturedJsDialog(
    val type: String,
    val message: String,
    val url: String? = null,
)

@Serializable
data class BrowserInteractiveElement(
    val ref: Int,
    val role: String,
    val tag: String,
    val inputType: String? = null,
    val label: String = "",
    val placeholder: String? = null,
    val name: String? = null,
    val value: String? = null,
    val href: String? = null,
    val checked: Boolean? = null,
    val disabled: Boolean = false,
    val options: List<String> = emptyList(),
)

@Serializable
data class BrowserSnapshot(
    val url: String,
    val title: String,
    val scrollY: Int,
    val maxScrollY: Int,
    val viewportWidth: Int = BrowserDefaults.DEFAULT_VIEWPORT_WIDTH,
    val viewportHeight: Int = BrowserDefaults.DEFAULT_VIEWPORT_HEIGHT,
    val elements: List<BrowserInteractiveElement> = emptyList(),
    val content: String = "",
    val contentTruncated: Boolean = false,
    val originalContentLength: Int = content.length,
    val capturedDialogs: List<CapturedJsDialog> = emptyList(),
)

data class BrowserRequest(
    val action: BrowserAction,
    val url: String? = null,
    val ref: Int? = null,
    val selector: String? = null,
    val text: String? = null,
    val submit: Boolean = false,
    val direction: BrowserScrollDirection? = null,
    val deltaY: Int? = null,
    val maxChars: Int? = null,
    val timeoutMillis: Long? = null,
) {
    fun effectiveTimeoutMillis(): Long {
        val raw = timeoutMillis
        if (raw == null || raw <= 0L) return BrowserDefaults.DEFAULT_STEP_TIMEOUT_MS
        return raw.coerceAtMost(BrowserDefaults.MAX_STEP_TIMEOUT_MS)
    }

    fun effectiveMaxChars(): Int {
        val raw = maxChars ?: BrowserDefaults.DEFAULT_SNAPSHOT_MAX_CHARS
        return raw.coerceIn(BrowserDefaults.MIN_SNAPSHOT_MAX_CHARS, BrowserDefaults.MAX_SNAPSHOT_MAX_CHARS)
    }
}

data class BrowserResult(
    val action: BrowserAction,
    val ok: Boolean,
    val message: String? = null,
    val error: String? = null,
    val snapshot: BrowserSnapshot? = null,
) {
    companion object {
        fun success(
            action: BrowserAction,
            message: String? = null,
            snapshot: BrowserSnapshot? = null,
        ): BrowserResult = BrowserResult(
            action = action,
            ok = true,
            message = message,
            snapshot = snapshot,
        )

        fun failure(
            action: BrowserAction,
            error: String,
            snapshot: BrowserSnapshot? = null,
        ): BrowserResult = BrowserResult(
            action = action,
            ok = false,
            error = error,
            snapshot = snapshot,
        )
    }
}

/**
 * Clean abstraction for background offscreen browser automation.
 *
 * [OffscreenWebViewBrowserEngine] powers real Android devices via an offscreen `WebView`, while
 * deterministic implementations / session adapters allow pure JVM testing of all actions,
 * SSRF guards, snapshot truncation, timeout recovery, and idle eviction.
 */
interface BrowserEngine {
    suspend fun execute(request: BrowserRequest): BrowserResult
    suspend fun close()
}
