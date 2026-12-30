package me.rerere.rikkahub.browser

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

@Serializable
internal data class RawDomSnapshotPayload(
    val title: String = "",
    val url: String = "",
    val readyState: String = "",
    val scrollY: Int = 0,
    val maxScrollY: Int = 0,
    val viewportWidth: Int = BrowserDefaults.DEFAULT_VIEWPORT_WIDTH,
    val viewportHeight: Int = BrowserDefaults.DEFAULT_VIEWPORT_HEIGHT,
    val elements: List<BrowserInteractiveElement> = emptyList(),
    val text: String = "",
)

@Serializable
internal data class RawDomActionPayload(
    val ok: Boolean = false,
    val error: String? = null,
    val message: String? = null,
    val submitted: Boolean = false,
    val scrollY: Int? = null,
    val maxScrollY: Int? = null,
    val href: String? = null,
)

/**
 * Self-contained JavaScript snippets evaluated inside the offscreen Android `WebView`
 * via `WebView.evaluateJavascript`.
 */
internal object BrowserScripts {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    /**
     * Decodes the JSON-encoded value string returned by Android `WebView.evaluateJavascript`.
     */
    fun decodeEvaluateJavascriptResult(raw: String?): String? {
        val trimmed = raw?.trim() ?: return null
        if (trimmed.isEmpty() || trimmed == "null" || trimmed == "undefined") return null
        return runCatching {
            when (val element = json.parseToJsonElement(trimmed)) {
                is JsonNull -> null
                is JsonPrimitive -> element.content
                else -> element.toString()
            }
        }.getOrElse { trimmed }
    }

    fun parseSnapshotPayload(rawJson: String): RawDomSnapshotPayload =
        json.decodeFromString(RawDomSnapshotPayload.serializer(), rawJson)

    fun parseActionPayload(rawJson: String): RawDomActionPayload =
        json.decodeFromString(RawDomActionPayload.serializer(), rawJson)

    fun readyStateScript(): String =
        "(function(){return document && document.readyState ? String(document.readyState) : 'loading';})()"

    /**
     * Assigns stable `data-ref` (and `data-rikkahub-ref`) attributes to interactive elements
     * in DOM order, preserving previously assigned numbers across snapshots on the same document,
     * and extracts noise-stripped readable text plus scroll metrics.
     */
    fun snapshotScript(
        maxElements: Int = 150,
        maxRawTextChars: Int = 60_000,
    ): String = """
        (function() {
            var doc = document;
            var win = window;
            var vw = Math.max(1, Math.round(win.innerWidth || ${BrowserDefaults.DEFAULT_VIEWPORT_WIDTH}));
            var vh = Math.max(1, Math.round(win.innerHeight || ${BrowserDefaults.DEFAULT_VIEWPORT_HEIGHT}));
            var scroller = doc.scrollingElement || doc.documentElement || doc.body;
            var scrollY = Math.max(0, Math.round(win.scrollY || win.pageYOffset || (scroller ? scroller.scrollTop : 0) || 0));
            var scrollHeight = Math.max(vh, Math.round((scroller ? scroller.scrollHeight : 0) || (doc.body ? doc.body.scrollHeight : 0) || vh));
            var maxScrollY = Math.max(0, scrollHeight - vh);

            function isVisible(el) {
                if (!el || el.nodeType !== 1) return false;
                if (el.hidden || el.getAttribute('aria-hidden') === 'true') return false;
                var cur = el;
                while (cur && cur.nodeType === 1) {
                    if (cur.hidden) return false;
                    var tag = cur.tagName;
                    if (tag === 'TEMPLATE' || tag === 'SCRIPT' || tag === 'STYLE' || tag === 'NOSCRIPT') return false;
                    var st = win.getComputedStyle ? win.getComputedStyle(cur) : null;
                    if (st && (st.display === 'none' || st.visibility === 'hidden')) return false;
                    cur = cur.parentElement;
                }
                return true;
            }

            function cleanOneLine(s, limit) {
                if (!s) return '';
                var out = String(s).replace(/\s+/g, ' ').trim();
                return out.length > limit ? out.slice(0, limit) : out;
            }

            function labelFor(el) {
                var aria = el.getAttribute('aria-label');
                if (aria) return cleanOneLine(aria, 140);
                var labelledBy = el.getAttribute('aria-labelledby');
                if (labelledBy) {
                    var parts = labelledBy.split(/\s+/);
                    var texts = [];
                    for (var i = 0; i < parts.length; i++) {
                        var refEl = doc.getElementById(parts[i]);
                        if (refEl && refEl.innerText) texts.push(refEl.innerText);
                    }
                    if (texts.length) return cleanOneLine(texts.join(' '), 140);
                }
                if (el.id) {
                    try {
                        var assoc = doc.querySelector('label[for="' + el.id.replace(/"/g, '\\"') + '"]');
                        if (assoc && assoc.innerText) return cleanOneLine(assoc.innerText, 140);
                    } catch (_) {}
                }
                var parentLabel = el.closest ? el.closest('label') : null;
                if (parentLabel && parentLabel.innerText) {
                    return cleanOneLine(parentLabel.innerText, 140);
                }
                var txt = el.innerText || el.textContent || '';
                if (txt && txt.trim()) return cleanOneLine(txt, 140);
                var title = el.getAttribute('title') || el.getAttribute('alt') || el.value || '';
                return cleanOneLine(title, 140);
            }

            function classifyInteractive(el) {
                var tag = el.tagName.toLowerCase();
                var roleAttr = (el.getAttribute('role') || '').toLowerCase();
                if (tag === 'a' && el.hasAttribute('href')) return 'link';
                if (roleAttr === 'link') return 'link';
                if (tag === 'button' || tag === 'summary') return 'button';
                if (tag === 'select') return 'select';
                if (tag === 'textarea') return 'textarea';
                if (tag === 'input') {
                    var t = (el.getAttribute('type') || 'text').toLowerCase();
                    if (t === 'hidden') return null;
                    if (t === 'submit' || t === 'button' || t === 'reset' || t === 'image') return 'button';
                    return 'input';
                }
                if (roleAttr === 'button' || roleAttr === 'tab' || roleAttr === 'menuitem' || roleAttr === 'option' || roleAttr === 'switch' || roleAttr === 'checkbox') {
                    return 'button';
                }
                if (el.isContentEditable && el.getAttribute('contenteditable') !== 'false') {
                    return 'input';
                }
                return null;
            }

            if (typeof win.__rikkahubNextRef !== 'number' || win.__rikkahubNextRef < 1) {
                win.__rikkahubNextRef = 1;
            }

            var selector = 'a[href],button,input:not([type="hidden"]),textarea,select,summary,[role="button"],[role="link"],[role="tab"],[role="menuitem"],[role="switch"],[role="checkbox"],[contenteditable="true"]';
            var candidates = doc.body ? doc.body.querySelectorAll(selector) : [];
            var seenRefs = {};
            var elements = [];

            for (var i = 0; i < candidates.length && elements.length < $maxElements; i++) {
                var el = candidates[i];
                if (!isVisible(el)) continue;
                var kind = classifyInteractive(el);
                if (!kind) continue;

                var existing = parseInt(el.getAttribute('data-rikkahub-ref') || '', 10);
                var refId;
                if (!isNaN(existing) && existing > 0 && !seenRefs[existing]) {
                    refId = existing;
                    if (refId >= win.__rikkahubNextRef) {
                        win.__rikkahubNextRef = refId + 1;
                    }
                } else {
                    while (seenRefs[win.__rikkahubNextRef]) {
                        win.__rikkahubNextRef++;
                    }
                    refId = win.__rikkahubNextRef++;
                }
                seenRefs[refId] = true;
                el.setAttribute('data-rikkahub-ref', String(refId));
                el.setAttribute('data-ref', String(refId));

                var tag = el.tagName.toLowerCase();
                var inputType = tag === 'input' ? ((el.getAttribute('type') || 'text').toLowerCase()) : (el.isContentEditable ? 'contenteditable' : null);
                var val = null;
                if (kind === 'input' || kind === 'textarea' || kind === 'select') {
                    if (inputType === 'password') {
                        val = el.value ? '••••' : '';
                    } else if (el.isContentEditable && tag !== 'input' && tag !== 'textarea') {
                        val = cleanOneLine(el.innerText || el.textContent || '', 120);
                    } else {
                        val = cleanOneLine(el.value || '', 120);
                    }
                }
                var checked = null;
                if (tag === 'input' && (inputType === 'checkbox' || inputType === 'radio')) {
                    checked = !!el.checked;
                }
                var opts = [];
                if (tag === 'select' && el.options) {
                    for (var oi = 0; oi < el.options.length && opts.length < 12; oi++) {
                        var opt = el.options[oi];
                        var optText = cleanOneLine(opt.text || opt.value || '', 48);
                        if (optText) opts.push(opt.value && opt.value !== optText ? (opt.value + ':' + optText) : optText);
                    }
                }
                var href = null;
                if (kind === 'link') {
                    var rawHref = el.href || el.getAttribute('href') || '';
                    if (/^https?:\/\//i.test(rawHref)) {
                        href = rawHref;
                    }
                }
                var label = labelFor(el);
                if (tag === 'select' && label.length > 80) {
                    label = cleanOneLine(el.getAttribute('aria-label') || el.getAttribute('name') || '', 80);
                }

                elements.push({
                    ref: refId,
                    role: kind,
                    tag: tag,
                    inputType: inputType,
                    label: label,
                    placeholder: el.getAttribute('placeholder') ? cleanOneLine(el.getAttribute('placeholder'), 100) : null,
                    name: el.getAttribute('name') ? cleanOneLine(el.getAttribute('name'), 80) : null,
                    value: val,
                    href: href,
                    checked: checked,
                    disabled: !!el.disabled || el.getAttribute('aria-disabled') === 'true',
                    options: opts
                });
            }

            var blockedTags = {SCRIPT:1, STYLE:1, NOSCRIPT:1, SVG:1, CANVAS:1, TEMPLATE:1, IFRAME:1, OBJECT:1, EMBED:1};
            var blockTags = {P:1, DIV:1, SECTION:1, ARTICLE:1, MAIN:1, HEADER:1, FOOTER:1, ASIDE:1, NAV:1, H1:1, H2:1, H3:1, H4:1, H5:1, H6:1, LI:1, TR:1, PRE:1, BLOCKQUOTE:1, HR:1, TABLE:1, UL:1, OL:1, DL:1, DT:1, DD:1, FIGCAPTION:1, DETAILS:1, SUMMARY:1, FORM:1};
            var textParts = [];
            var totalChars = 0;

            function appendChunk(str) {
                if (!str || totalChars >= $maxRawTextChars) return;
                var rem = $maxRawTextChars - totalChars;
                var chunk = str.length > rem ? str.slice(0, rem) : str;
                textParts.push(chunk);
                totalChars += chunk.length;
            }

            function walkText(node) {
                if (!node || totalChars >= $maxRawTextChars) return;
                if (node.nodeType === 3) {
                    appendChunk(node.nodeValue);
                    return;
                }
                if (node.nodeType !== 1) return;
                var tName = node.tagName;
                if (blockedTags[tName]) return;
                if (node.hidden || node.getAttribute('aria-hidden') === 'true') return;
                if (tName === 'INPUT' && (node.getAttribute('type') || '').toLowerCase() === 'hidden') return;
                var st = win.getComputedStyle ? win.getComputedStyle(node) : null;
                if (st && (st.display === 'none' || st.visibility === 'hidden')) return;
                if (tName === 'BR') {
                    appendChunk('\n');
                    return;
                }
                var isBlock = !!blockTags[tName];
                if (isBlock) appendChunk('\n');
                var children = node.childNodes;
                for (var c = 0; c < children.length; c++) {
                    walkText(children[c]);
                    if (totalChars >= $maxRawTextChars) break;
                }
                if (tName === 'TD' || tName === 'TH') appendChunk('  ');
                if (isBlock) appendChunk('\n');
            }

            if (doc.body) {
                walkText(doc.body);
            }

            return JSON.stringify({
                title: doc.title || '',
                url: (win.location && win.location.href) ? String(win.location.href) : '',
                readyState: doc.readyState || '',
                scrollY: scrollY,
                maxScrollY: maxScrollY,
                viewportWidth: vw,
                viewportHeight: vh,
                elements: elements,
                text: textParts.join('')
            });
        })()
    """.trimIndent()

    fun clickScript(ref: Int?, selector: String?): String {
        val targetSetup = buildTargetResolverJs(ref, selector)
        return """
            (function() {
                $targetSetup
                if (el.disabled || el.getAttribute('aria-disabled') === 'true') {
                    return JSON.stringify({ok: false, error: 'Target element is disabled'});
                }
                try { el.scrollIntoView({block: 'center', inline: 'center'}); } catch (_) {}
                if (el.tagName === 'A' && el.getAttribute('target') === '_blank') {
                    el.removeAttribute('target');
                }
                try { el.focus(); } catch (_) {}
                var rect = el.getBoundingClientRect ? el.getBoundingClientRect() : {left: 0, top: 0, width: 0, height: 0};
                var cx = rect.left + rect.width / 2;
                var cy = rect.top + rect.height / 2;
                var evInit = {bubbles: true, cancelable: true, view: window, clientX: cx, clientY: cy};
                try {
                    if (typeof PointerEvent === 'function') {
                        el.dispatchEvent(new PointerEvent('pointerdown', evInit));
                    }
                    el.dispatchEvent(new MouseEvent('mousedown', evInit));
                    if (typeof PointerEvent === 'function') {
                        el.dispatchEvent(new PointerEvent('pointerup', evInit));
                    }
                    el.dispatchEvent(new MouseEvent('mouseup', evInit));
                } catch (_) {}
                el.click();
                var label = (el.innerText || el.getAttribute('aria-label') || el.value || el.tagName || '').replace(/\s+/g, ' ').trim().slice(0, 80);
                var href = (el.tagName === 'A' && el.href) ? String(el.href) : null;
                return JSON.stringify({
                    ok: true,
                    message: 'Clicked ' + targetDesc + (label ? (' "' + label + '"') : ''),
                    href: href
                });
            })()
        """.trimIndent()
    }

    fun fillScript(ref: Int?, selector: String?, text: String, submit: Boolean): String {
        val targetSetup = buildTargetResolverJs(ref, selector)
        val escapedText = JsonPrimitive(text).toString()
        val submitFlag = if (submit) "true" else "false"
        return """
            (function() {
                $targetSetup
                var valueToSet = $escapedText;
                var shouldSubmit = $submitFlag;
                if (el.disabled || el.readOnly || el.getAttribute('aria-disabled') === 'true') {
                    return JSON.stringify({ok: false, error: 'Target element is disabled or read-only'});
                }
                try { el.scrollIntoView({block: 'center', inline: 'center'}); } catch (_) {}
                try { el.focus(); } catch (_) {}

                var tag = el.tagName.toLowerCase();
                if (tag === 'select') {
                    var matched = null;
                    var lowered = valueToSet.trim().toLowerCase();
                    for (var i = 0; i < el.options.length; i++) {
                        var opt = el.options[i];
                        if (opt.value === valueToSet || (opt.text && opt.text.trim() === valueToSet)) {
                            matched = opt.value;
                            break;
                        }
                    }
                    if (matched === null) {
                        for (var j = 0; j < el.options.length; j++) {
                            var opt2 = el.options[j];
                            if (opt2.value.toLowerCase() === lowered || (opt2.text && opt2.text.trim().toLowerCase() === lowered)) {
                                matched = opt2.value;
                                break;
                            }
                        }
                    }
                    if (matched === null) {
                        return JSON.stringify({ok: false, error: 'No matching <select> option found for "' + valueToSet + '"'});
                    }
                    var selSetter = Object.getOwnPropertyDescriptor(window.HTMLSelectElement.prototype, 'value');
                    if (selSetter && selSetter.set) selSetter.set.call(el, matched);
                    else el.value = matched;
                    el.dispatchEvent(new Event('input', {bubbles: true}));
                    el.dispatchEvent(new Event('change', {bubbles: true}));
                } else if (tag === 'input' || tag === 'textarea') {
                    var proto = tag === 'textarea' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
                    var desc = proto ? Object.getOwnPropertyDescriptor(proto, 'value') : null;
                    if (desc && desc.set) desc.set.call(el, valueToSet);
                    else el.value = valueToSet;
                    el.dispatchEvent(new Event('input', {bubbles: true}));
                    el.dispatchEvent(new Event('change', {bubbles: true}));
                } else if (el.isContentEditable) {
                    el.textContent = valueToSet;
                    el.dispatchEvent(new Event('input', {bubbles: true}));
                    el.dispatchEvent(new Event('change', {bubbles: true}));
                } else {
                    return JSON.stringify({ok: false, error: 'Element <' + tag + '> is not fillable (expected input, textarea, select, or contenteditable)'});
                }

                var didSubmit = false;
                if (shouldSubmit) {
                    var keyInit = {key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true};
                    el.dispatchEvent(new KeyboardEvent('keydown', keyInit));
                    el.dispatchEvent(new KeyboardEvent('keypress', keyInit));
                    el.dispatchEvent(new KeyboardEvent('keyup', keyInit));
                    if (el.form) {
                        if (typeof el.form.requestSubmit === 'function') {
                            el.form.requestSubmit();
                        } else {
                            el.form.submit();
                        }
                        didSubmit = true;
                    }
                }

                return JSON.stringify({
                    ok: true,
                    submitted: didSubmit || shouldSubmit,
                    message: 'Filled ' + targetDesc + (shouldSubmit ? ' and submitted' : '')
                });
            })()
        """.trimIndent()
    }

    fun scrollScript(
        direction: BrowserScrollDirection?,
        deltaY: Int?,
        selector: String?,
    ): String {
        val dirStr = JsonPrimitive(direction?.wireName ?: "").toString()
        val deltaLiteral = deltaY?.toString() ?: "null"
        val selectorLiteral = if (selector.isNullOrBlank()) "null" else JsonPrimitive(selector).toString()
        return """
            (function() {
                var dir = $dirStr;
                var explicitDelta = $deltaLiteral;
                var sel = $selectorLiteral;
                var vh = Math.max(100, Math.round(window.innerHeight || ${BrowserDefaults.DEFAULT_VIEWPORT_HEIGHT}));
                var defaultStep = Math.max(120, Math.round(vh * 0.8));

                var container = null;
                if (sel) {
                    try { container = document.querySelector(sel); } catch (e) {
                        return JSON.stringify({ok: false, error: 'Invalid scroll selector: ' + e.message});
                    }
                    if (!container) {
                        return JSON.stringify({ok: false, error: 'Scroll container not found: ' + sel});
                    }
                }

                var rootScroller = document.scrollingElement || document.documentElement || document.body;
                if (!container) {
                    var rootScrollable = rootScroller && (rootScroller.scrollHeight > vh + 4);
                    if (!rootScrollable && document.body) {
                        var best = null;
                        var bestArea = 0;
                        var all = document.body.querySelectorAll('*');
                        for (var i = 0; i < all.length && i < 600; i++) {
                            var cand = all[i];
                            var st = window.getComputedStyle ? window.getComputedStyle(cand) : null;
                            if (st && (st.overflowY === 'auto' || st.overflowY === 'scroll') && cand.scrollHeight > cand.clientHeight + 5) {
                                var area = cand.clientWidth * cand.clientHeight;
                                if (area > bestArea) {
                                    best = cand;
                                    bestArea = area;
                                }
                            }
                        }
                        if (best) container = best;
                    }
                }

                var target = container || rootScroller;
                var maxScroll = container
                    ? Math.max(0, Math.round(container.scrollHeight - container.clientHeight))
                    : Math.max(0, Math.round(((rootScroller ? rootScroller.scrollHeight : vh) || vh) - vh));

                if (dir === 'top') {
                    if (container) container.scrollTo(0, 0);
                    else window.scrollTo(0, 0);
                } else if (dir === 'bottom') {
                    if (container) container.scrollTo(0, maxScroll);
                    else window.scrollTo(0, maxScroll);
                } else {
                    var delta;
                    if (dir === 'up') {
                        delta = -Math.abs(explicitDelta !== null ? explicitDelta : defaultStep);
                    } else if (dir === 'down') {
                        delta = Math.abs(explicitDelta !== null ? explicitDelta : defaultStep);
                    } else {
                        delta = explicitDelta !== null ? explicitDelta : defaultStep;
                    }
                    if (container) container.scrollBy(0, delta);
                    else window.scrollBy(0, delta);
                }

                var newScrollY = container
                    ? Math.max(0, Math.round(container.scrollTop || 0))
                    : Math.max(0, Math.round(window.scrollY || window.pageYOffset || (target ? target.scrollTop : 0) || 0));

                return JSON.stringify({
                    ok: true,
                    scrollY: newScrollY,
                    maxScrollY: maxScroll,
                    message: 'Scrolled to ' + newScrollY + '/' + maxScroll
                });
            })()
        """.trimIndent()
    }

    private fun buildTargetResolverJs(ref: Int?, selector: String?): String {
        return when {
            ref != null -> """
                var targetDesc = '[ref=$ref]';
                var el = document.querySelector('[data-rikkahub-ref="$ref"]') || document.querySelector('[data-ref="$ref"]');
                if (!el) {
                    return JSON.stringify({ok: false, error: 'Element with ref [$ref] not found in current DOM; take a fresh snapshot first'});
                }
            """.trimIndent()
            !selector.isNullOrBlank() -> {
                val escapedSelector = JsonPrimitive(selector).toString()
                """
                    var selStr = $escapedSelector;
                    var targetDesc = 'selector ' + selStr;
                    var el = null;
                    try {
                        el = document.querySelector(selStr);
                    } catch (e) {
                        return JSON.stringify({ok: false, error: 'Invalid CSS selector: ' + e.message});
                    }
                    if (!el) {
                        return JSON.stringify({ok: false, error: 'Element matching selector ' + selStr + ' not found'});
                    }
                """.trimIndent()
            }
            else -> """
                return JSON.stringify({ok: false, error: 'Either ref or selector is required'});
            """.trimIndent()
        }
    }
}
