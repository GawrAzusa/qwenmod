package me.rerere.rikkahub.ui.components.richtext.preview

import org.json.JSONObject

/**
 * Builds the runtime call that pushes a new theme into an already-loaded preview document.
 * The document is not reloaded, so card state and listeners survive an app theme switch.
 */
internal fun buildInlineThemeUpdateScript(theme: InlinePreviewTheme): String {
    val colors = JSONObject()
    theme.allCssVariables().forEach { (name, value) -> colors.put(name, value) }
    val payload = colors.toString()
        .replace("\u2028", "\\u2028")
        .replace("\u2029", "\\u2029")
    val scheme = JSONObject.quote(theme.schemeName)
    return "window.__rikkaApplyTheme && window.__rikkaApplyTheme($scheme,$payload);"
}

/**
 * Theme bridge adapted from upstream rikkahub/rikkahub @ a30dba5 CardDocumentBuilder.RUNTIME_SCRIPT.
 *
 * It is injected in the shell <head> before any card script, so parse-time reads see the
 * document-time :root variables, RikkaCardTheme, and a prefers-color-scheme implementation that
 * follows the app theme instead of the system WebView setting.
 */
internal val INLINE_PREVIEW_THEME_RUNTIME_SCRIPT = """
    (() => {
      'use strict';
      const root = document.documentElement;
      let currentTheme = root.dataset.theme === 'dark' ? 'dark' : 'light';
      const CSS_VARIABLE_NAMES = [
        '--md-background', '--md-on-background', '--md-surface',
        '--md-surface-container-lowest', '--md-surface-container-low',
        '--md-surface-container', '--md-surface-container-high',
        '--md-surface-container-highest', '--md-on-surface',
        '--md-on-surface-variant', '--md-primary', '--md-on-primary',
        '--md-primary-container', '--md-on-primary-container',
        '--md-secondary', '--md-on-secondary', '--md-secondary-container',
        '--md-on-secondary-container', '--md-tertiary', '--md-on-tertiary',
        '--md-tertiary-container', '--md-on-tertiary-container',
        '--md-outline', '--md-outline-variant', '--md-error',
        '--md-on-error', '--md-error-container', '--md-on-error-container',
        '--rikka-background', '--rikka-foreground', '--rikka-accent',
        '--rikka-font-family', '--rikka-font-size'
      ];
      let currentColors = {};
      try {
        const computed = getComputedStyle(root);
        for (const name of CSS_VARIABLE_NAMES) {
          const value = computed.getPropertyValue(name).trim();
          if (value) currentColors[name] = value;
        }
      } catch (_) {}
      const originalMediaTexts = new WeakMap();
      const schemeQueryRe = /\(\s*prefers-color-scheme\s*:\s*(dark|light)\s*\)/gi;
      const matchMediaRecords = new Set();
      const nativeMatchMedia = typeof window.matchMedia === 'function' ? window.matchMedia.bind(window) : null;
      function rewriteSchemeQuery(query, theme) {
        return String(query).replace(schemeQueryRe, (_, target) =>
          target.toLowerCase() === theme ? '(min-width: 0px)' : 'not all'
        );
      }
      function syncCssMediaRules(theme) {
        for (const sheet of Array.from(document.styleSheets || [])) {
          let rules;
          try {
            rules = sheet.cssRules;
          } catch (_) {
            continue;
          }
          if (!rules) continue;
          const visit = list => {
            for (const rule of Array.from(list)) {
              if (rule.type === 4 && rule.media) {
                const base = originalMediaTexts.get(rule) ?? rule.media.mediaText;
                schemeQueryRe.lastIndex = 0;
                if (schemeQueryRe.test(base)) {
                  schemeQueryRe.lastIndex = 0;
                  originalMediaTexts.set(rule, base);
                  rule.media.mediaText = rewriteSchemeQuery(base, theme);
                }
                schemeQueryRe.lastIndex = 0;
              }
              if (rule.cssRules && rule.cssRules.length) visit(rule.cssRules);
            }
          };
          visit(rules);
        }
      }
      function notifyMatchMedia(theme) {
        for (const rec of Array.from(matchMediaRecords)) {
          const next = rec.evaluate(theme);
          if (next !== rec.matches) {
            rec.matches = next;
            const event = { matches: next, media: rec.media, type: 'change' };
            if (typeof rec.mql.onchange === 'function') {
              try { rec.mql.onchange(event); } catch (_) {}
            }
            for (const fn of Array.from(rec.listeners)) {
              try { fn(event); } catch (_) {}
            }
          }
        }
      }
      if (nativeMatchMedia) {
        window.matchMedia = query => {
          const text = String(query);
          schemeQueryRe.lastIndex = 0;
          if (!schemeQueryRe.test(text)) {
            schemeQueryRe.lastIndex = 0;
            return nativeMatchMedia(text);
          }
          schemeQueryRe.lastIndex = 0;
          const listeners = new Set();
          const evaluate = theme => nativeMatchMedia(rewriteSchemeQuery(text, theme)).matches;
          const rec = { media: text, matches: false, evaluate, listeners, mql: null };
          let onchange = null;
          const updateSubscription = () => {
            if (listeners.size || onchange !== null) {
              if (!matchMediaRecords.has(rec)) {
                rec.matches = evaluate(currentTheme);
                matchMediaRecords.add(rec);
              }
            } else {
              matchMediaRecords.delete(rec);
            }
          };
          const mql = {
            get media() { return text; },
            get matches() { return evaluate(currentTheme); },
            get onchange() { return onchange; },
            set onchange(fn) {
              onchange = typeof fn === 'function' ? fn : null;
              updateSubscription();
            },
            addEventListener(type, fn) { if (type === 'change') mql.addListener(fn); },
            removeEventListener(type, fn) { if (type === 'change') mql.removeListener(fn); },
            addListener(fn) {
              if (typeof fn !== 'function') return;
              listeners.add(fn);
              updateSubscription();
            },
            removeListener(fn) {
              listeners.delete(fn);
              updateSubscription();
            },
            dispatchEvent() { return true; },
          };
          rec.mql = mql;
          return mql;
        };
      }
      window.RikkaCardTheme = Object.freeze({
        get theme() { return currentTheme; },
        get dark() { return currentTheme === 'dark'; },
        get colors() { return Object.assign({}, currentColors); },
      });
      window.__rikkaApplyTheme = (theme, colors) => {
        const nextTheme = theme === 'dark' ? 'dark' : 'light';
        const changed = nextTheme !== currentTheme;
        currentTheme = nextTheme;
        currentColors = colors || {};
        root.dataset.theme = nextTheme;
        root.classList.toggle('dark', nextTheme === 'dark');
        root.classList.toggle('light', nextTheme === 'light');
        root.style.colorScheme = nextTheme;
        root.style.setProperty('--md-is-dark', nextTheme === 'dark' ? '1' : '0');
        for (const [name, color] of Object.entries(currentColors)) root.style.setProperty(name, color);
        syncCssMediaRules(nextTheme);
        if (changed) notifyMatchMedia(nextTheme);
        try {
          window.dispatchEvent(new CustomEvent('rikka-theme-change', {
            detail: { theme: nextTheme, dark: nextTheme === 'dark', colors: Object.assign({}, currentColors) }
          }));
        } catch (_) {}
      };
      window.__rikkaSyncThemeCss = () => syncCssMediaRules(currentTheme);
      syncCssMediaRules(currentTheme);
      if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', () => {
          syncCssMediaRules(currentTheme);
        }, { once: true });
      }
      try {
        const observer = new MutationObserver(() => syncCssMediaRules(currentTheme));
        if (document.head) {
          observer.observe(document.head, { childList: true, subtree: true });
        }
      } catch (_) {}
    })();
""".trimIndent()