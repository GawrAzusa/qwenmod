package me.rerere.rikkahub.browser

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode

data class SanitizedBrowserContent(
    val text: String,
    val truncated: Boolean,
    val originalLength: Int,
)

object BrowserContentSanitizer {
    private const val TRUNCATION_SUFFIX = "\n...[truncated]"
    private val INLINE_DATA_URI_REGEX = Regex("(?i)data:[\\w.+/-]+(?:;[\\w=.+-]+)*,[^\\s<>\"']{24,}")
    private val HORIZONTAL_WHITESPACE_REGEX = Regex("[ \t\u000B\u000C\u00A0]+")
    private val EXCESS_NEWLINES_REGEX = Regex("\n{3,}")
    private val BLOCKED_HTML_SELECTOR =
        "script,style,noscript,svg,canvas,template,iframe,object,embed,[hidden],[aria-hidden=true],input[type=hidden]"
    private val BLOCK_TAGS = setOf(
        "p", "div", "section", "article", "main", "header", "footer", "aside", "nav",
        "h1", "h2", "h3", "h4", "h5", "h6", "li", "tr", "pre", "blockquote", "hr",
        "table", "ul", "ol", "dl", "dt", "dd", "figcaption", "details", "summary", "form",
    )

    fun sanitizeReadableText(
        rawText: String,
        maxChars: Int = BrowserDefaults.DEFAULT_SNAPSHOT_MAX_CHARS,
    ): SanitizedBrowserContent {
        val effectiveLimit = maxChars.coerceIn(
            BrowserDefaults.MIN_SNAPSHOT_MAX_CHARS,
            BrowserDefaults.MAX_SNAPSHOT_MAX_CHARS,
        )
        if (rawText.isBlank()) {
            return SanitizedBrowserContent(text = "", truncated = false, originalLength = 0)
        }

        val cleanedChars = StringBuilder(rawText.length)
        var i = 0
        while (i < rawText.length) {
            val ch = rawText[i]
            when {
                ch == '\r' -> {
                    cleanedChars.append('\n')
                    if (i + 1 < rawText.length && rawText[i + 1] == '\n') i++
                }
                ch == '\n' || ch == '\t' -> cleanedChars.append(ch)
                ch.code < 0x20 || ch.code == 0x7F || ch == '\u200B' || ch == '\uFEFF' -> {
                    // Strip non-printable control and zero-width characters
                }
                else -> cleanedChars.append(ch)
            }
            i++
        }

        val withoutDataBlobs = INLINE_DATA_URI_REGEX.replace(cleanedChars.toString(), "[data-uri]")
        val normalizedLines = withoutDataBlobs
            .lineSequence()
            .map { line -> HORIZONTAL_WHITESPACE_REGEX.replace(line, " ").trim() }
            .joinToString("\n")
        val normalized = EXCESS_NEWLINES_REGEX.replace(normalizedLines, "\n\n").trim()
        val originalLength = normalized.length
        if (originalLength <= effectiveLimit) {
            return SanitizedBrowserContent(
                text = normalized,
                truncated = false,
                originalLength = originalLength,
            )
        }

        val headBudget = (effectiveLimit - TRUNCATION_SUFFIX.length).coerceAtLeast(1)
        val sliced = normalized.substring(0, headBudget).trimEnd()
        val finalContent = if (sliced.length + TRUNCATION_SUFFIX.length <= effectiveLimit) {
            sliced + TRUNCATION_SUFFIX
        } else {
            normalized.take(effectiveLimit)
        }
        return SanitizedBrowserContent(
            text = finalContent,
            truncated = true,
            originalLength = originalLength,
        )
    }

    fun extractReadableTextFromHtml(
        html: String,
        baseUri: String = "",
        maxChars: Int = BrowserDefaults.DEFAULT_SNAPSHOT_MAX_CHARS,
    ): SanitizedBrowserContent {
        if (html.isBlank()) {
            return SanitizedBrowserContent(text = "", truncated = false, originalLength = 0)
        }
        val doc = Jsoup.parse(html, baseUri)
        doc.select(BLOCKED_HTML_SELECTOR).remove()
        val root: Element = doc.body() ?: doc
        val sb = StringBuilder()

        fun walk(node: Node) {
            when (node) {
                is TextNode -> {
                    val text = node.wholeText
                    if (text.isNotEmpty()) sb.append(text)
                }
                is Element -> {
                    val tag = node.normalName()
                    if (isInlineStyleHidden(node.attr("style"))) return
                    if (tag == "br") {
                        sb.append('\n')
                        return
                    }
                    val isBlock = tag in BLOCK_TAGS
                    if (isBlock && sb.isNotEmpty() && sb.last() != '\n') {
                        sb.append('\n')
                    }
                    for (child in node.childNodes()) {
                        walk(child)
                    }
                    if ((tag == "td" || tag == "th") && sb.isNotEmpty() && sb.last() != '\t' && sb.last() != '\n') {
                        sb.append("  ")
                    }
                    if (isBlock && sb.isNotEmpty() && sb.last() != '\n') {
                        sb.append('\n')
                    }
                }
            }
        }

        walk(root)
        return sanitizeReadableText(sb.toString(), maxChars = maxChars)
    }

    internal fun isInlineStyleHidden(styleAttr: String?): Boolean {
        if (styleAttr.isNullOrBlank()) return false
        val compact = styleAttr.lowercase().replace(" ", "")
        return "display:none" in compact || "visibility:hidden" in compact
    }
}

object BrowserSnapshotFormatter {
    fun formatElementLine(element: BrowserInteractiveElement): String = buildString {
        append('[')
        append(element.ref)
        append("] ")
        append(element.role)
        if (!element.inputType.isNullOrBlank() &&
            (element.role == "input" || element.tag == "input")
        ) {
            append('[')
            append(element.inputType)
            append(']')
        }
        if (element.label.isNotBlank()) {
            append(" \"")
            append(escapeOneLine(element.label, 120))
            append('"')
        }
        if (!element.name.isNullOrBlank()) {
            append(" name=\"")
            append(escapeOneLine(element.name, 60))
            append('"')
        }
        if (!element.placeholder.isNullOrBlank()) {
            append(" placeholder=\"")
            append(escapeOneLine(element.placeholder, 80))
            append('"')
        }
        if (element.value != null && (element.role in setOf("input", "textarea", "select") || element.value.isNotEmpty())) {
            val shownValue = if (element.inputType.equals("password", ignoreCase = true)) {
                if (element.value.isEmpty()) "" else "••••"
            } else {
                escapeOneLine(element.value, 80)
            }
            append(" value=\"")
            append(shownValue)
            append('"')
        }
        if (element.checked != null) {
            append(" checked=")
            append(element.checked)
        }
        if (element.options.isNotEmpty()) {
            val preview = element.options.take(6).joinToString(", ") { escapeOneLine(it, 32) }
            val more = if (element.options.size > 6) ", ..." else ""
            append(" options=[")
            append(preview)
            append(more)
            append(']')
        }
        if (!element.href.isNullOrBlank()) {
            append(" -> ")
            append(escapeOneLine(element.href, 160))
        }
        if (element.disabled) {
            append(" (disabled)")
        }
        append(" (data-ref=\"")
        append(element.ref)
        append("\")")
    }

    fun formatSnapshot(snapshot: BrowserSnapshot): String = buildString {
        appendLine("Title: ${snapshot.title.ifBlank { "(untitled)" }}")
        appendLine("URL: ${snapshot.url.ifBlank { "about:blank" }}")
        appendLine("Scroll: ${snapshot.scrollY}/${snapshot.maxScrollY} (viewport ${snapshot.viewportWidth}x${snapshot.viewportHeight})")

        if (snapshot.capturedDialogs.isNotEmpty()) {
            appendLine()
            appendLine("Captured JS Dialogs (${snapshot.capturedDialogs.size}):")
            for (dialog in snapshot.capturedDialogs) {
                appendLine("- [${dialog.type}] ${escapeOneLine(dialog.message, 240)} (auto-dismissed)")
            }
        }

        appendLine()
        appendLine("Interactive Elements (${snapshot.elements.size}):")
        if (snapshot.elements.isEmpty()) {
            appendLine("(none)")
        } else {
            for (element in snapshot.elements) {
                appendLine(formatElementLine(element))
            }
        }

        appendLine()
        if (snapshot.contentTruncated) {
            appendLine("Readable Content (truncated to ${snapshot.content.length} of ${snapshot.originalContentLength} chars):")
        } else {
            appendLine("Readable Content (${snapshot.content.length} chars):")
        }
        if (snapshot.content.isEmpty()) {
            append("(empty)")
        } else {
            append(snapshot.content)
        }
    }

    fun formatResult(result: BrowserResult): String = buildString {
        appendLine("Status: ${if (result.ok) "ok" else "error"}")
        appendLine("Action: ${result.action.wireName}")
        if (!result.ok) {
            appendLine("Error: ${result.error ?: "Unknown browser error"}")
            result.snapshot?.let { snap ->
                appendLine()
                append(formatSnapshot(snap))
            }
            return@buildString
        }
        if (!result.message.isNullOrBlank()) {
            appendLine("Message: ${result.message}")
        }
        result.snapshot?.let { snap ->
            append(formatSnapshot(snap))
        }
    }.trimEnd()

    private fun escapeOneLine(input: String, maxLen: Int): String {
        val singleLine = input
            .replace('\r', ' ')
            .replace('\n', ' ')
            .replace('\t', ' ')
            .replace('"', '\'')
            .replace(Regex("\\s+"), " ")
            .trim()
        return if (singleLine.length <= maxLen) {
            singleLine
        } else {
            singleLine.take((maxLen - 3).coerceAtLeast(1)) + "..."
        }
    }
}
