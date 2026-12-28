package me.rerere.rikkahub.ui.components.richtext.preview

/*
 * Progressive SVG extraction adapted from LongLongSol/rikkahub branch pr/inline-preview
 * (commit 4435c319, AGPL-3.0). SVG scripts are stripped here instead of being executed.
 */


private val SVG_TAG_REGEX = Regex("""<svg\b([^>]*)>""", RegexOption.IGNORE_CASE)
private val SVG_VIEWBOX_REGEX = Regex("""viewBox\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
private val SVG_WIDTH_REGEX = Regex("""\bwidth\s*=\s*["']\s*([0-9]+(?:\.[0-9]+)?)\s*(?:px)?\s*["']""", RegexOption.IGNORE_CASE)
private val SVG_HEIGHT_REGEX = Regex("""\bheight\s*=\s*["']\s*([0-9]+(?:\.[0-9]+)?)\s*(?:px)?\s*["']""", RegexOption.IGNORE_CASE)
private val SVG_ELEMENT_START = Regex("""</?([\p{L}_:][\p{L}\p{N}_.:-]*)(?=[\s/>])""")
private val SVG_PROGRESSIVE_CONTAINERS = setOf("svg", "g", "a", "switch")
private val SVG_GRAPHICS = setOf(
    "circle", "ellipse", "foreignObject", "image", "line", "path", "polygon", "polyline", "rect", "text", "use",
)
private val SvgScriptRegex = Regex("""(?is)<script\b[^>]*>.*?</script\s*>""")
private val SvgSelfClosingScriptRegex = Regex("""(?is)<script\b[^>]*/\s*>""")
private val SvgTrailingScriptRegex = Regex("""(?is)<script\b.*$""")

private class OpenSvgElement(val name: String, val parent: OpenSvgElement?) {
    val canShowChildren: Boolean = name in SVG_PROGRESSIVE_CONTAINERS && (parent == null || parent.canShowChildren)
}

/** SVG scripts are not executed. SVG is used for diagrams; interactive content belongs in HTML. */
internal fun sanitizeSvgSource(rawCode: String): String =
    rawCode
        .replace(SvgScriptRegex, "")
        .replace(SvgSelfClosingScriptRegex, "")
        .replace(SvgTrailingScriptRegex, "")

/**
 * Returns the longest prefix of an SVG containing only complete, visible elements, closed at the
 * boundary. A partial tag or a graphic whose closing tag hasn't arrived yet is left out.
 */
internal fun extractProgressiveSvg(rawCode: String): String? {
    val source = sanitizeSvgSource(rawCode)
    var cursor = 0
    var rootStart = -1
    var open: OpenSvgElement? = null
    var hasGraphic = false
    var safeEnd = -1
    var safeOpen: OpenSvgElement? = null

    while (true) {
        val start = source.indexOf('<', cursor)
        if (start < 0) break
        val delimiter = when {
            source.startsWith("<!--", start) -> "-->"
            source.startsWith("<![CDATA[", start) -> "]]>"
            source.startsWith("<?", start) -> "?>"
            else -> null
        }
        if (delimiter != null) {
            val end = source.indexOf(delimiter, start + 2)
            if (end < 0) break
            cursor = end + delimiter.length
            continue
        }
        val tag = SVG_ELEMENT_START.matchAt(source, start)
        if (tag == null || (open == null && tag.groupValues[1] != "svg")) {
            if (open != null) break
            cursor = start + 1
            continue
        }
        val name = tag.groupValues[1]
        val end = findMarkupTagEnd(source, tag.range.last + 1)
        if (end < 0) break
        val closing = source[start + 1] == '/'
        val selfClosing = source[end - 1] == '/'

        // SVG raw text elements. Their contents can contain '<' but no nested SVG tags.
        if (!closing && (name == "style" || name == "title" || name == "desc")) {
            val closeStart = findHtmlRawTextClose(source, end + 1, name)
            if (closeStart < 0) break
            val closeEnd = findMarkupTagEnd(source, closeStart + name.length + 2)
            if (closeEnd < 0) break
            cursor = closeEnd + 1
            continue
        }

        cursor = end + 1
        if (open == null) {
            if (closing) continue
            if (selfClosing) return null
            rootStart = start
            open = OpenSvgElement(name, parent = null)
            continue
        }
        if (closing) {
            if (open.name != name) break
            open = open.parent ?: return if (hasGraphic) source.substring(rootStart, cursor) else null
        } else if (!selfClosing) {
            open = OpenSvgElement(name, open)
            continue
        }
        // Only complete elements directly inside progressive containers can advance the cutoff.
        if (open?.canShowChildren == true) {
            hasGraphic = hasGraphic || name in SVG_GRAPHICS
            if (hasGraphic) {
                safeEnd = cursor
                safeOpen = open
            }
        }
    }

    if (safeEnd < 0) return null
    return buildString {
        append(source, rootStart, safeEnd)
        var element = safeOpen
        while (element != null) {
            append("</").append(element.name).append('>')
            element = element.parent
        }
    }
}

internal fun estimateSvgAspectRatio(code: String): Float? {
    val attrs = SVG_TAG_REGEX.find(code)?.groupValues?.getOrNull(1) ?: return null
    SVG_VIEWBOX_REGEX.find(attrs)?.groupValues?.getOrNull(1)?.let { viewBox ->
        val parts = viewBox.trim().split(Regex("""[\s,]+""")).mapNotNull { it.toFloatOrNull() }
        if (parts.size == 4 && parts[2] > 0f && parts[3] > 0f) {
            return parts[2] / parts[3]
        }
    }
    val w = SVG_WIDTH_REGEX.find(attrs)?.groupValues?.getOrNull(1)?.toFloatOrNull()
    val h = SVG_HEIGHT_REGEX.find(attrs)?.groupValues?.getOrNull(1)?.toFloatOrNull()
    if (w != null && h != null && w > 0f && h > 0f) {
        return w / h
    }
    return null
}

