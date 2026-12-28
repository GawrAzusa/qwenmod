package me.rerere.rikkahub.ui.components.richtext.preview

/*
 * Streaming HTML extraction adapted from LongLongSol/rikkahub branch pr/inline-preview
 * (commit 4435c319, AGPL-3.0). Extended here with script extraction, body attributes,
 * SVG script stripping and a CSP/network-isolated reconciliation shell.
 */

import java.net.URI
import me.rerere.rikkahub.ui.components.cards.CARD_ASSET_BASE_URL
import me.rerere.rikkahub.ui.components.cards.CARD_HOST
import me.rerere.rikkahub.ui.components.cards.CardLocalAssets

internal data class InlineHtmlScript(
    val src: String? = null,
    val code: String = "",
    val inHead: Boolean = false,
    val type: String? = null,
    val async: Boolean = false,
    val defer: Boolean = false,
)

internal data class ProgressiveHtmlSnapshot(
    val styles: String,
    val bodyHtml: String,
    val hasScript: Boolean,
    val scripts: List<InlineHtmlScript> = emptyList(),
    val bodyAttributes: Map<String, String> = emptyMap(),
    val stylesheets: List<String> = emptyList(),
)

private val htmlVoidElements = setOf(
    "area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "param", "source", "track", "wbr",
)
private val visibleHtmlElements = setOf(
    "audio", "button", "embed", "hr", "img", "input", "meter", "progress", "select", "table", "textarea", "video",
)
private val htmlRawTextElements = setOf("textarea", "title", "xmp", "iframe", "noembed", "noscript")

private class OpenHtmlElement(
    val name: String,
    val parent: OpenHtmlElement?,
    val previousWithSameName: OpenHtmlElement?,
)

/**
 * Extracts the safe prefix of an HTML document while it is still streaming.
 *
 * The parser only publishes completed visible nodes. A partially written tag, comment or raw
 * text block never reaches the DOM, so the preview cannot flicker through broken intermediate
 * markup. When the fence closes, [completeProgressiveHtml] returns everything that parsed.
 */
internal fun extractProgressiveHtml(rawCode: String): ProgressiveHtmlSnapshot? =
    parseProgressiveHtml(rawCode, complete = false)

internal fun completeProgressiveHtml(rawCode: String): ProgressiveHtmlSnapshot =
    checkNotNull(parseProgressiveHtml(rawCode, complete = true))

private fun parseProgressiveHtml(rawCode: String, complete: Boolean): ProgressiveHtmlSnapshot? {
    val styles = StringBuilder()
    val body = StringBuilder()
    val scripts = ArrayList<InlineHtmlScript>()
    val stylesheets = ArrayList<String>()
    val bodyAttributes = LinkedHashMap<String, String>()
    val openByName = HashMap<String, OpenHtmlElement>()
    var open: OpenHtmlElement? = null
    var safeOpen: OpenHtmlElement? = null
    var safeEnd = 0
    var hasVisibleContent = false
    var hasTextOnLine = false
    var inBody = true // A fragment can start directly with content.
    var explicitBody = false
    var bodyEnded = false
    var svgDepth = 0
    var hasScript = false

    fun markSafe() {
        if (svgDepth == 0 && (hasVisibleContent || complete)) {
            safeOpen = open
            safeEnd = body.length
            hasTextOnLine = false
        }
    }

    fun resetBody() {
        body.setLength(0)
        openByName.clear()
        open = null
        safeOpen = null
        safeEnd = 0
        hasVisibleContent = false
        hasTextOnLine = false
    }

    var index = 0
    while (index < rawCode.length) {
        val char = rawCode[index]
        if (char != '<') {
            if (inBody) {
                body.append(char)
                if (svgDepth == 0) {
                    if (!char.isWhitespace()) {
                        hasVisibleContent = true
                        hasTextOnLine = true
                    } else if (char == '\n' && hasTextOnLine) {
                        markSafe()
                    }
                }
            }
            index++
            continue
        }

        val start = index
        if (rawCode.startsWith("<!--", start)) {
            val end = rawCode.indexOf("-->", start + 4)
            if (end == -1) break
            index = end + 3
            continue
        }
        if (svgDepth > 0 && rawCode.startsWith("<![CDATA[", start)) {
            val end = rawCode.indexOf("]]>", start + 9)
            if (end == -1) break
            index = end + 3
            body.append(rawCode, start, index)
            continue
        }
        val next = rawCode.getOrNull(start + 1) ?: break
        if (next == '!' || next == '?') {
            val end = findMarkupTagEnd(rawCode, start + 2)
            if (end == -1) break
            index = end + 1
            continue
        }

        val closing = next == '/'
        val nameStart = start + if (closing) 2 else 1
        val first = rawCode.getOrNull(nameStart) ?: break
        if (first !in 'a'..'z' && first !in 'A'..'Z') {
            if (inBody) {
                body.append('<')
                if (svgDepth == 0) {
                    hasVisibleContent = true
                    hasTextOnLine = true
                }
            }
            index++
            continue
        }
        var nameEnd = nameStart + 1
        while (nameEnd < rawCode.length && !rawCode[nameEnd].isHtmlTagDelimiter()) nameEnd++
        val name = rawCode.substring(nameStart, nameEnd).lowercase()
        val tagEnd = findMarkupTagEnd(rawCode, nameEnd)
        if (tagEnd == -1) break
        val startTagEnd = tagEnd + 1
        val selfClosing = rawCode[tagEnd - 1] == '/'

        if (svgDepth > 0) {
            if (!closing && name == "script") {
                hasScript = true
                val closeStart = findHtmlRawTextClose(rawCode, startTagEnd, name)
                if (closeStart == -1) break
                val closeEnd = findMarkupTagEnd(rawCode, closeStart + name.length + 2)
                if (closeEnd == -1) break
                index = closeEnd + 1
                continue
            }
            if (!closing && name == "style") {
                val closeStart = findHtmlRawTextClose(rawCode, startTagEnd, name)
                if (closeStart == -1) break
                val closeEnd = findMarkupTagEnd(rawCode, closeStart + name.length + 2)
                if (closeEnd == -1) break
                if (inBody) body.append(rawCode, start, closeEnd + 1)
                index = closeEnd + 1
                continue
            }
            index = startTagEnd
            if (inBody) body.append(rawCode, start, startTagEnd)
            if (name == "svg") {
                if (closing) {
                    svgDepth--
                    if (svgDepth == 0) {
                        hasVisibleContent = true
                        markSafe()
                    }
                } else if (!selfClosing) {
                    svgDepth++
                }
            }
            continue
        }

        // Script and style tags are special even inside <head>.
        if (!closing && (name == "script" || name == "style")) {
            val closeStart = findHtmlRawTextClose(rawCode, startTagEnd, name)
            if (closeStart == -1) {
                if (name == "script") hasScript = true
                break
            }
            val closeEnd = findMarkupTagEnd(rawCode, closeStart + name.length + 2)
            if (closeEnd == -1) {
                if (name == "script") hasScript = true
                break
            }
            if (name == "script") {
                hasScript = true
                val startTag = rawCode.substring(start, startTagEnd)
                val scriptCode = rawCode.substring(startTagEnd, closeStart)
                scripts += InlineHtmlScript(
                    src = startTag.attributeValue("src"),
                    code = scriptCode,
                    inHead = !inBody,
                    type = startTag.attributeValue("type"),
                    async = startTag.hasBooleanAttribute("async"),
                    defer = startTag.hasBooleanAttribute("defer"),
                )
            } else if (inBody || !explicitBody) {
                if (styles.isNotEmpty()) styles.append('\n')
                styles.append(rawCode, startTagEnd, closeStart)
            }
            index = closeEnd + 1
            continue
        }

        if (!closing && name in htmlRawTextElements) {
            val closeStart = findHtmlRawTextClose(rawCode, startTagEnd, name)
            if (closeStart == -1) break
            val closeEnd = findMarkupTagEnd(rawCode, closeStart + name.length + 2)
            if (closeEnd == -1) break
            if (inBody) {
                body.append(rawCode, start, closeEnd + 1)
                if (name in visibleHtmlElements || name == "xmp") hasVisibleContent = true
                markSafe()
            }
            index = closeEnd + 1
            continue
        }

        // Keep only allowlisted local stylesheet links. They are rewritten to CSS @import
        // directives by the preview shell, which avoids arbitrary network loads and keeps
        // stylesheet loading inside the existing CSP/style-src policy.
        if (!closing && name == "link") {
            val startTag = rawCode.substring(start, startTagEnd)
            val rel = startTag.attributeValue("rel").orEmpty()
            val href = startTag.attributeValue("href")
            if (href != null && isAllowedStylesheetLink(href, rel) && href !in stylesheets) {
                stylesheets += href
            }
            index = startTagEnd
            continue
        }

        when {
            closing && (name == "body" || name == "html") -> {
                if (inBody) markSafe()
                inBody = false
                bodyEnded = true
                index = startTagEnd
            }
            !closing && !explicitBody && !bodyEnded && (name == "html" || name == "head" || name == "body") -> {
                resetBody()
                explicitBody = name == "body"
                inBody = explicitBody
                if (name == "body") {
                    val startTag = rawCode.substring(start, startTagEnd)
                    startTag.attributeValue("class")?.let { bodyAttributes["class"] = it }
                    startTag.attributeValue("id")?.let { bodyAttributes["id"] = it }
                    startTag.attributeValue("style")?.let { bodyAttributes["style"] = it }
                    startTag.attributeValue("dir")?.let { bodyAttributes["dir"] = it }
                    startTag.attributeValue("lang")?.let { bodyAttributes["lang"] = it }
                }
                index = startTagEnd
            }
            closing && name == "head" && !explicitBody && !bodyEnded -> {
                resetBody()
                inBody = true
                index = startTagEnd
            }
            !inBody -> {
                index = startTagEnd
            }
            else -> {
                index = startTagEnd
                body.append(rawCode, start, startTagEnd)
                when {
                    name == "svg" && !closing -> {
                        if (selfClosing) {
                            hasVisibleContent = true
                            markSafe()
                        } else {
                            svgDepth = 1
                        }
                    }
                    closing -> {
                        val matching = openByName[name]
                        if (matching != null) {
                            // Each opening tag can be popped at most once, even with omitted end tags.
                            while (open !== matching.parent) {
                                val element = checkNotNull(open)
                                val previous = element.previousWithSameName
                                if (previous == null) {
                                    openByName.remove(element.name)
                                } else {
                                    openByName[element.name] = previous
                                }
                                open = element.parent
                            }
                        }
                        markSafe()
                    }
                    else -> {
                        if (name in visibleHtmlElements) hasVisibleContent = true
                        if (selfClosing || name in htmlVoidElements) {
                            markSafe()
                        } else {
                            val element = OpenHtmlElement(name, open, openByName[name])
                            open = element
                            openByName[name] = element
                        }
                    }
                }
            }
        }
    }

    if (complete && inBody) markSafe()
    if (!complete && safeEnd == 0) return null
    if (complete && safeEnd == 0) safeEnd = body.length
    body.setLength(safeEnd)
    var element = safeOpen
    while (element != null) {
        body.append("</").append(element.name).append('>')
        element = element.parent
    }
    return ProgressiveHtmlSnapshot(
        styles = styles.toString(),
        bodyHtml = body.toString(),
        hasScript = hasScript,
        scripts = scripts,
        bodyAttributes = bodyAttributes,
        stylesheets = stylesheets,
    )
}

private fun Char.isHtmlTagDelimiter(): Boolean = isWhitespace() || this == '/' || this == '>' || this == '<'

internal fun findHtmlRawTextClose(code: String, start: Int, name: String): Int {
    val closingTag = "</$name"
    var index = code.indexOf('<', start)
    while (index != -1) {
        if (code.regionMatches(index, closingTag, 0, closingTag.length, ignoreCase = true) &&
            code.getOrNull(index + closingTag.length)?.isHtmlTagDelimiter() == true
        ) {
            return index
        }
        index = code.indexOf('<', index + 1)
    }
    return -1
}

internal fun findMarkupTagEnd(code: String, start: Int): Int {
    var quote: Char? = null
    for (index in start until code.length) {
        val char = code[index]
        if (quote != null) {
            if (char == quote) quote = null
        } else {
            when (char) {
                '\'', '"' -> quote = char
                '>' -> return index
                '<' -> return -1
            }
        }
    }
    return -1
}

private val stylesheetRelRegex = Regex("""(^|\s)stylesheet($|\s)""", RegexOption.IGNORE_CASE)

internal fun isAllowedStylesheetLink(href: String, rel: String): Boolean =
    stylesheetRelRegex.containsMatchIn(rel.trim()) && isAllowedLocalAssetUrl(href)

/**
 * Validates a URL that may be loaded by an inline preview. Only bundled preview assets,
 * Bundled Scheme C card libraries on `cards.rikkahub.invalid`, and `/assets/` paths are
 * accepted. URL credentials, custom ports and encoded traversal segments are rejected.
 */
internal fun isAllowedLocalAssetUrl(rawUrl: String): Boolean {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty() || '\\' in trimmed || '\u0000' in trimmed) return false
    val lower = trimmed.lowercase()
    if ("%2e" in lower || "%2f" in lower || "%5c" in lower) return false
    if (CardLocalAssets.resolveLocalAssetPath(trimmed) != null) return true
    if (trimmed.startsWith("/assets/")) {
        val assetPath = trimmed.removePrefix("/assets/")
        return assetPath.isNotEmpty() && ".." !in assetPath && !assetPath.startsWith('/')
    }
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
    if (!uri.scheme.equals("https", ignoreCase = true)) return false
    if (uri.rawUserInfo != null || uri.port != -1) return false
    val host = uri.host ?: return false
    val path = uri.rawPath ?: return false
    if (!path.startsWith("/assets/")) return false
    if (host.equals(CARD_HOST, ignoreCase = true)) {
        return CardLocalAssets.resolveAllowedAssetPath(trimmed) != null
    }
    if (host.equals("rikkahub.local", ignoreCase = true) ||
        host.endsWith(".rikkahub.local", ignoreCase = true)
    ) {
        val assetPath = path.removePrefix("/assets/")
        return assetPath.isNotEmpty() && ".." !in assetPath && !assetPath.startsWith('/')
    }
    return false
}

/**
 * Returns the absolute URL that the preview WebView should request. Bundled card libraries are
 * normalized onto the dedicated card origin even when the HTML used a bare relative filename
 * (`chart.umd.min.js`) or a root-relative `/assets/...` path.
 */
internal fun canonicalizeAllowedLocalAssetUrl(rawUrl: String): String? {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty() || '\\' in trimmed || '\u0000' in trimmed) return null
    CardLocalAssets.resolveLocalAssetPath(trimmed)?.let { assetPath ->
        return CARD_ASSET_BASE_URL + assetPath
    }
    return trimmed.takeIf { isAllowedLocalAssetUrl(it) }
}

private val AttributeRegexCache = java.util.concurrent.ConcurrentHashMap<String, Regex>()

private fun String.attributeValue(name: String): String? {
    val regex = AttributeRegexCache.getOrPut(name) {
        Regex(
            """[\s/]${Regex.escape(name)}\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""",
            RegexOption.IGNORE_CASE,
        )
    }
    val match = regex.find(this) ?: return null
    return match.groupValues.drop(1).firstOrNull { it.isNotEmpty() } ?: ""
}

private fun String.hasBooleanAttribute(name: String): Boolean =
    Regex("""[\s/]${Regex.escape(name)}(?:[\s/>=])""", RegexOption.IGNORE_CASE).containsMatchIn(this)
