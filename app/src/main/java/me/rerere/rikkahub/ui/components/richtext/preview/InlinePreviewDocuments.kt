package me.rerere.rikkahub.ui.components.richtext.preview

import org.json.JSONArray
import org.json.JSONObject
import me.rerere.rikkahub.ui.components.cards.CARD_ASSET_BASE_URL

/** Each preview gets its own origin, so localStorage/cookies cannot leak between components. */
internal fun newPreviewOrigin(): String {
    val id = java.util.UUID.randomUUID().toString().replace("-", "").take(12)
    return "https://p-$id.rikkahub.local"
}

internal data class InlinePreviewTheme(
    val dark: Boolean,
    val surface: String,
    val onSurface: String,
    val primary: String,
)

internal const val INLINE_PREVIEW_CSP =
    "default-src 'none'; " +
        "script-src 'unsafe-inline' 'unsafe-eval' 'self' https://rikkahub.local https://cards.rikkahub.invalid/assets/; " +
        "style-src 'unsafe-inline' 'self' https://rikkahub.local https://cards.rikkahub.invalid/assets/; " +
        "img-src data: blob: 'self' https://rikkahub.local https://cards.rikkahub.invalid/assets/; " +
        "font-src data: 'self' https://rikkahub.local https://cards.rikkahub.invalid/assets/; " +
        "media-src data: blob: 'self' https://rikkahub.local https://cards.rikkahub.invalid/assets/; " +
        "connect-src 'none'; frame-src 'none'; child-src 'none'; worker-src 'none'; " +
        "object-src 'none'; base-uri 'self'; form-action 'none'"

private fun baseCss(theme: InlinePreviewTheme, fullscreen: Boolean): String = """
    :root { color-scheme: ${if (theme.dark) "dark" else "light"}; }
    html, body { margin: 0; padding: 0; background: transparent; }
    html { -webkit-text-size-adjust: 100%; }
    body { color: ${theme.onSurface}; }
    a { color: ${theme.primary}; }
    ${if (fullscreen) "html, body { width: 100%; height: 100%; }" else ""}
""".trimIndent()

internal fun buildInlineHtmlShell(theme: InlinePreviewTheme): String = """
    <!DOCTYPE html>
    <html>
    <head>
      <meta charset="UTF-8">
      <meta name="viewport" content="width=device-width, initial-scale=1.0">
      <meta http-equiv="Content-Security-Policy" content="$INLINE_PREVIEW_CSP">
      <style>${baseCss(theme, fullscreen = false)}</style>
      <style id="rikka-streaming-styles"></style>
      <script>
      (function() {
        var bridge = window.AndroidPreviewBridge;
        if (!bridge) return;
        var body, styleElement, template, observer;
        var lastStyles = '';
        var lastBody = null;
        var lastHeight = 0;
        var lastWidth = 0;
        var measureScheduled = false;

        function parseHeight() {
          if (!body) return 0;
          var bodyRect = body.getBoundingClientRect();
          var bodyStyle = window.getComputedStyle(body);
          var maxBottom = 0;
          for (var i = 0; i < body.children.length; i++) {
            var child = body.children[i];
            var tag = (child.tagName || '').toUpperCase();
            if (tag === 'SCRIPT' || tag === 'STYLE' || tag === 'LINK' || tag === 'META') continue;
            var rect = child.getBoundingClientRect();
            if (rect.height <= 0) continue;
            var childStyle = window.getComputedStyle(child);
            var marginBottom = parseFloat(childStyle.marginBottom) || 0;
            maxBottom = Math.max(maxBottom, rect.bottom - bodyRect.top + marginBottom);
          }
          var marginTop = parseFloat(bodyStyle.marginTop) || 0;
          var marginBottom = parseFloat(bodyStyle.marginBottom) || 0;
          var borderBottom = parseFloat(bodyStyle.borderBottomWidth) || 0;
          var paddingBottom = parseFloat(bodyStyle.paddingBottom) || 0;
          if (maxBottom > 0) {
            // bodyRect.top already includes the body's top margin; adding marginTop again
            // would make the chat grow on every measurement.
            return Math.ceil(bodyRect.top + maxBottom + paddingBottom + borderBottom + marginBottom);
          }
          return Math.ceil(bodyRect.height + marginTop + marginBottom);
        }

        function measure() {
          measureScheduled = false;
          if (!body || !bridge) return;
          var height = parseHeight();
          var width = Math.round(window.innerWidth);
          if (height > 0 && (Math.abs(height - lastHeight) >= 2 || width !== lastWidth)) {
            lastHeight = height;
            lastWidth = width;
            bridge.onContentHeight(height, width);
          }
        }

        function scheduleMeasure() {
          if (measureScheduled) return;
          measureScheduled = true;
          window.requestAnimationFrame(measure);
        }

        function applyBodyAttributes(attributes) {
          var names = ['class', 'id', 'style', 'dir', 'lang'];
          for (var i = 0; i < names.length; i++) {
            var name = names[i];
            if (Object.prototype.hasOwnProperty.call(attributes || {}, name)) {
              body.setAttribute(name, attributes[name]);
            } else {
              body.removeAttribute(name);
            }
          }
        }

        function removeInjectedScripts() {
          var scripts = document.querySelectorAll('script[data-rikka-script="1"]');
          for (var i = 0; i < scripts.length; i++) scripts[i].remove();
        }

        function syncAttributes(current, next) {
          for (var i = 0; i < current.attributes.length; i++) {
            var attribute = current.attributes[i];
            if (!next.hasAttribute(attribute.name)) current.removeAttribute(attribute.name);
          }
          for (var j = 0; j < next.attributes.length; j++) {
            var incoming = next.attributes[j];
            if (current.getAttribute(incoming.name) !== incoming.value) {
              current.setAttribute(incoming.name, incoming.value);
            }
          }
        }

        function reconcileNode(current, incoming) {
          if (current.nodeType !== incoming.nodeType || current.nodeName !== incoming.nodeName) {
            current.parentNode.replaceChild(document.importNode(incoming, true), current);
            return;
          }
          if (current.nodeType === 3 || current.nodeType === 8 || current.nodeType === 4) {
            if (current.nodeValue !== incoming.nodeValue) current.nodeValue = incoming.nodeValue;
            return;
          }
          if (current.nodeType === 1) {
            syncAttributes(current, incoming);
            reconcileChildren(current, incoming);
          }
        }

        function reconcileChildren(current, incoming) {
          while (current.childNodes.length > incoming.childNodes.length) {
            current.removeChild(current.lastChild);
          }
          for (var i = 0; i < incoming.childNodes.length; i++) {
            var child = current.childNodes[i];
            var next = incoming.childNodes[i];
            if (!child) {
              current.appendChild(document.importNode(next, true));
            } else {
              reconcileNode(child, next);
            }
          }
        }

        function applyContent(stylesCss, bodyHtml, attributes) {
          applyBodyAttributes(attributes);
          if (stylesCss !== lastStyles) {
            styleElement.textContent = stylesCss;
            lastStyles = stylesCss;
          }
          if (bodyHtml !== lastBody) {
            removeInjectedScripts();
            template.innerHTML = bodyHtml;
            reconcileChildren(body, template.content);
            template.innerHTML = '';
            lastBody = bodyHtml;
          }
        }

        function runScripts(scripts) {
          if (!scripts || !scripts.length) return;
          var index = 0;
          var finished = false;
          function finish() {
            if (finished) return;
            finished = true;
            window.setTimeout(function() {
              document.dispatchEvent(new Event('DOMContentLoaded', { bubbles: true }));
              window.dispatchEvent(new Event('load'));
              scheduleMeasure();
            }, 0);
          }
          function next() {
            if (index >= scripts.length) {
              finish();
              return;
            }
            var spec = scripts[index++];
            var element = document.createElement('script');
            element.setAttribute('data-rikka-script', '1');
            if (spec.type) element.type = spec.type;
            var parent = spec.inHead ? document.head : body;
            if (spec.src) {
              var settled = false;
              function done() {
                if (settled) return;
                settled = true;
                next();
              }
              element.src = spec.src;
              element.async = false;
              element.addEventListener('load', done);
              element.addEventListener('error', done);
              parent.appendChild(element);
              window.setTimeout(done, 5000);
            } else {
              element.text = spec.code || '';
              parent.appendChild(element);
              next();
            }
          }
          next();
        }

        function init() {
          if (!document.body || window.__rikkaShellReady) return;
          window.__rikkaShellReady = true;
          body = document.body;
          styleElement = document.getElementById('rikka-streaming-styles');
          template = document.createElement('template');
          if (!styleElement) return;
          if (typeof ResizeObserver !== 'undefined') {
            observer = new ResizeObserver(scheduleMeasure);
            observer.observe(body);
          }
          window.addEventListener('resize', scheduleMeasure);
          if (document.fonts && document.fonts.ready) document.fonts.ready.then(scheduleMeasure);

          window.__rikkaUpdateHtml = function(stylesCss, bodyHtml, attributes) {
            applyContent(stylesCss, bodyHtml, attributes);
            scheduleMeasure();
          };
          window.__rikkaCompleteHtml = function(stylesCss, bodyHtml, attributes, scripts) {
            applyContent(stylesCss, bodyHtml, attributes);
            runScripts(scripts);
            scheduleMeasure();
          };
          scheduleMeasure();
        }

        if (document.readyState === 'loading') {
          document.addEventListener('DOMContentLoaded', init, { once: true });
        } else {
          init();
        }
      })();
      </script>
    </head>
    <body></body>
    </html>
""".trimIndent()

internal fun buildInlineSvgShell(theme: InlinePreviewTheme): String = """
    <!DOCTYPE html>
    <html>
    <head>
      <meta charset="UTF-8">
      <meta name="viewport" content="width=device-width, initial-scale=1.0">
      <meta http-equiv="Content-Security-Policy" content="$INLINE_PREVIEW_CSP">
      <style>
        ${baseCss(theme, fullscreen = false)}
        html, body { overflow: hidden; }
        body > svg { display: block; width: 100%; height: auto !important; max-width: 100%; }
      </style>
      <script>
      (function() {
        var bridge = window.AndroidPreviewBridge;
        if (!bridge) return;
        var svg = null;
        var lastHeight = 0;
        var lastWidth = 0;
        var measureScheduled = false;
        var parser = new DOMParser();
        var svgNamespace = 'http://www.w3.org/2000/svg';

        function measure() {
          measureScheduled = false;
          if (!svg) return;
          var rect = svg.getBoundingClientRect();
          var height = Math.ceil(rect.height);
          var width = Math.round(window.innerWidth);
          if (height > 0 && (Math.abs(height - lastHeight) >= 2 || width !== lastWidth)) {
            lastHeight = height;
            lastWidth = width;
            bridge.onContentHeight(height, width);
          }
        }

        function scheduleMeasure() {
          if (measureScheduled) return;
          measureScheduled = true;
          window.requestAnimationFrame(measure);
        }

        function syncAttribute(current, next, attribute) {
          var oldValue = current.getAttributeNS(attribute.namespaceURI, attribute.localName);
          var newValue = next.getAttributeNS(attribute.namespaceURI, attribute.localName);
          if (oldValue !== newValue) {
            current.setAttributeNS(attribute.namespaceURI, attribute.name, attribute.value);
          }
        }

        function reconcile(current, next) {
          if (current.nodeType !== next.nodeType || current.nodeName !== next.nodeName) {
            current.parentNode.replaceChild(document.importNode(next, true), current);
            return;
          }
          if (current.nodeType === 3 || current.nodeType === 4) {
            if (current.nodeValue !== next.nodeValue) current.nodeValue = next.nodeValue;
            return;
          }
          if (current.nodeType === 1) {
            for (var i = 0; i < current.attributes.length; i++) {
              var attribute = current.attributes[i];
              if (!next.hasAttributeNS(attribute.namespaceURI, attribute.localName)) {
                current.removeAttributeNS(attribute.namespaceURI, attribute.localName);
              }
            }
            for (var j = 0; j < next.attributes.length; j++) {
              syncAttribute(current, next, next.attributes[j]);
            }
            while (current.childNodes.length > next.childNodes.length) {
              current.removeChild(current.lastChild);
            }
            for (var k = 0; k < next.childNodes.length; k++) {
              var child = current.childNodes[k];
              var incoming = next.childNodes[k];
              if (!child) {
                current.appendChild(document.importNode(incoming, true));
              } else {
                reconcile(child, incoming);
              }
            }
          }
        }

        function updateSvg(markup) {
          var doc = parser.parseFromString(markup, 'image/svg+xml');
          if (doc.querySelector('parsererror')) return false;
          var next = doc.documentElement;
          if (!next || next.localName !== 'svg') return false;
          if (!next.namespaceURI) {
            var serialized = new XMLSerializer().serializeToString(next);
            doc = parser.parseFromString(
              serialized.replace(/^<svg/, '<svg xmlns="' + svgNamespace + '"'),
              'image/svg+xml'
            );
            if (doc.querySelector('parsererror')) return false;
            next = doc.documentElement;
          }
          if (next.namespaceURI !== svgNamespace) return false;
          if (!next.hasAttribute('viewBox') && next.hasAttribute('width') && next.hasAttribute('height')) {
            var width = next.width.baseVal;
            var height = next.height.baseVal;
            if (width.unitType !== SVGLength.SVG_LENGTHTYPE_PERCENTAGE &&
                height.unitType !== SVGLength.SVG_LENGTHTYPE_PERCENTAGE &&
                width.value > 0 && height.value > 0) {
              next.setAttribute('viewBox', [0, 0, width.value, height.value].join(' '));
            }
          }
          if (svg) {
            reconcile(svg, next);
          } else {
            svg = document.importNode(next, true);
            document.body.appendChild(svg);
            if (typeof ResizeObserver !== 'undefined') {
              new ResizeObserver(scheduleMeasure).observe(svg);
            }
          }
          scheduleMeasure();
          return true;
        }

        function init() {
          window.__rikkaUpdateSvg = updateSvg;
          window.addEventListener('resize', scheduleMeasure);
          scheduleMeasure();
        }

        if (document.readyState === 'loading') {
          document.addEventListener('DOMContentLoaded', init, { once: true });
        } else {
          init();
        }
      })();
      </script>
    </head>
    <body></body>
    </html>
""".trimIndent()

private fun ProgressiveHtmlSnapshot.effectiveStyles(): String {
    val imports = stylesheets.mapNotNull { canonicalizeAllowedLocalAssetUrl(it) }.distinct()
    if (imports.isEmpty()) return styles
    return buildString {
        imports.forEach { href ->
            append("@import url(\"")
            append(href.replace("\\", "\\\\").replace("\"", "\\\""))
            append("\");\n")
        }
        append(styles)
    }
}

private val mathDelimiterRegex = Regex("""\\\(|\\\[|\$\$|\\begin\{""")

private val autoMathRenderScript = """
    (function() {
      try {
        if (typeof window.renderMathInElement !== 'function') return;
        window.renderMathInElement(document.body, {
          delimiters: [
            { left: '$$', right: '$$', display: true },
            { left: '\\[', right: '\\]', display: true },
            { left: '\\(', right: '\\)', display: false }
          ],
          throwOnError: false,
          strict: 'ignore'
        });
        window.dispatchEvent(new Event('resize'));
      } catch (_) {}
    })();
""".trimIndent()

private val autoMathScripts = listOf(
    InlineHtmlScript(src = "${CARD_ASSET_BASE_URL}katex.min.js"),
    InlineHtmlScript(src = "${CARD_ASSET_BASE_URL}mhchem.min.js"),
    InlineHtmlScript(src = "${CARD_ASSET_BASE_URL}katex-auto-render.min.js"),
    InlineHtmlScript(code = autoMathRenderScript),
)

internal fun ProgressiveHtmlSnapshot.withAutoMath(complete: Boolean): ProgressiveHtmlSnapshot {
    if (!complete || bodyHtml.isBlank()) return this
    if (!mathDelimiterRegex.containsMatchIn(bodyHtml)) return this
    val alreadyUsesKatex = scripts.any { script ->
        script.src?.contains("katex", ignoreCase = true) == true ||
            script.code.contains("katex", ignoreCase = true)
    }
    if (alreadyUsesKatex) return this
    val hasKatexCss = stylesheets.any { it.contains("katex.min.css", ignoreCase = true) }
    return copy(
        stylesheets = if (hasKatexCss) stylesheets else stylesheets + "${CARD_ASSET_BASE_URL}katex.min.css",
        scripts = scripts + autoMathScripts,
    )
}

internal fun allowedScripts(scripts: List<InlineHtmlScript>): List<InlineHtmlScript> =
    scripts.mapNotNull { script ->
        val src = script.src ?: return@mapNotNull script
        val canonical = canonicalizeAllowedLocalAssetUrl(src) ?: return@mapNotNull null
        if (canonical == src) script else script.copy(src = canonical)
    }

internal fun buildHtmlUpdateScript(snapshot: ProgressiveHtmlSnapshot, complete: Boolean): String {
    val prepared = snapshot.withAutoMath(complete)
    val styles = JSONObject.quote(prepared.effectiveStyles())
    val body = JSONObject.quote(prepared.bodyHtml)
    val attributes = JSONObject(prepared.bodyAttributes).toString()
    if (!complete) {
        return "window.__rikkaUpdateHtml && window.__rikkaUpdateHtml($styles, $body, $attributes);"
    }
    val scripts = allowedScripts(prepared.scripts)
    if (scripts.isEmpty()) {
        return "window.__rikkaUpdateHtml && window.__rikkaUpdateHtml($styles, $body, $attributes);"
    }
    val scriptArray = JSONArray()
    scripts.forEach { script ->
        val spec = JSONObject()
        script.src?.let { spec.put("src", it) }
        if (script.code.isNotEmpty()) spec.put("code", script.code)
        spec.put("inHead", script.inHead)
        script.type?.let { spec.put("type", it) }
        if (script.async) spec.put("async", true)
        if (script.defer) spec.put("defer", true)
        scriptArray.put(spec)
    }
    return "window.__rikkaCompleteHtml && window.__rikkaCompleteHtml($styles, $body, $attributes, $scriptArray);"
}

internal fun buildSvgUpdateScript(markup: String): String =
    "window.__rikkaUpdateSvg && window.__rikkaUpdateSvg(${JSONObject.quote(markup)});"

private fun htmlEscape(value: String): String = buildString(value.length + 16) {
    value.forEach { char ->
        when (char) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            else -> append(char)
        }
    }
}

private fun attributesToHtml(attributes: Map<String, String>): String =
    attributes.entries.joinToString(" ") { (key, value) -> "$key=\"${htmlEscape(value)}\"" }.let {
        if (it.isBlank()) "" else " $it"
    }

private fun scriptHtml(script: InlineHtmlScript): String {
    val attributes = buildString {
        script.src?.let { append(" src=\"${htmlEscape(it)}\"") }
        script.type?.let { append(" type=\"${htmlEscape(it)}\"") }
        if (script.async) append(" async")
        if (script.defer) append(" defer")
    }
    return if (script.src != null) {
        "<script$attributes></script>"
    } else {
        "<script$attributes>${script.code}</script>"
    }
}

internal fun buildStandaloneHtml(
    code: String,
    previewLanguage: String,
    theme: InlinePreviewTheme,
): String? = when (previewLanguage) {
    "html" -> {
        val snapshot = runCatching { completeProgressiveHtml(code) }.getOrNull() ?: return null
        val prepared = snapshot.withAutoMath(complete = true)
        val scripts = allowedScripts(prepared.scripts)
        buildString {
            append("<!DOCTYPE html><html><head><meta charset=\"UTF-8\">")
            append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\">")
            append("<meta http-equiv=\"Content-Security-Policy\" content=\"$INLINE_PREVIEW_CSP\">")
            append("<style>${baseCss(theme, fullscreen = true)}</style>")
            append("<style>${prepared.effectiveStyles()}</style>")
            scripts.filter { it.inHead }.forEach { append(scriptHtml(it)) }
            append("</head><body${attributesToHtml(prepared.bodyAttributes)}>")
            append(prepared.bodyHtml)
            scripts.filterNot { it.inHead }.forEach { append(scriptHtml(it)) }
            append("</body></html>")
        }
    }
    "svg" -> {
        val svg = extractProgressiveSvg(code) ?: sanitizeSvgSource(code)
        buildString {
            append("<!DOCTYPE html><html><head><meta charset=\"UTF-8\">")
            append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\">")
            append("<meta http-equiv=\"Content-Security-Policy\" content=\"$INLINE_PREVIEW_CSP\">")
            append("<style>${baseCss(theme, fullscreen = true)}")
            append("body { display: grid; place-items: center; padding: 16px; box-sizing: border-box; }")
            append("body > svg { display: block; max-width: 100%; max-height: 100%; width: auto; height: auto; }")
            append("</style></head><body>$svg")
            append("<script>(function(){var s=document.querySelector('body>svg');")
            append("if(!s||s.hasAttribute('viewBox')||!s.hasAttribute('width')||!s.hasAttribute('height'))return;")
            append("var w=s.width.baseVal,h=s.height.baseVal;")
            append("if(w.unitType!==SVGLength.SVG_LENGTHTYPE_PERCENTAGE&&h.unitType!==SVGLength.SVG_LENGTHTYPE_PERCENTAGE&&w.value>0&&h.value>0){")
            append("s.setAttribute('viewBox',[0,0,w.value,h.value].join(' '));}})();</script>")
            append("</body></html>")
        }
    }
    else -> null
}
