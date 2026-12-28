package me.rerere.rikkahub.ui.components.cards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CardLocalAssetsTest {
    @Test
    fun `whitelist accepts bundled Scheme C libs and fonts`() {
        assertEquals(
            "chart.umd.min.js",
            CardLocalAssets.resolveAllowedAssetPath("${CARD_ASSET_BASE_URL}chart.umd.min.js"),
        )
        assertEquals(
            "katex.min.js",
            CardLocalAssets.resolveAllowedAssetPath("${CARD_ASSET_BASE_URL}katex.min.js"),
        )
        assertEquals(
            "katex.min.css",
            CardLocalAssets.resolveAllowedAssetPath("${CARD_ASSET_BASE_URL}katex.min.css"),
        )
        assertEquals(
            "katex-auto-render.min.js",
            CardLocalAssets.resolveAllowedAssetPath("${CARD_ASSET_BASE_URL}katex-auto-render.min.js"),
        )
        assertEquals(
            "mhchem.min.js",
            CardLocalAssets.resolveAllowedAssetPath("${CARD_ASSET_BASE_URL}mhchem.min.js"),
        )
        assertEquals(
            "rikka-plot.min.js",
            CardLocalAssets.resolveAllowedAssetPath("${CARD_ASSET_BASE_URL}rikka-plot.min.js"),
        )
        assertEquals(
            "fonts/KaTeX_Main-Regular.woff2",
            CardLocalAssets.resolveAllowedAssetPath("${CARD_ASSET_BASE_URL}fonts/KaTeX_Main-Regular.woff2"),
        )
        assertEquals(26, CardLocalAssets.ALLOWED_ASSET_PATHS.size)
    }

    @Test
    fun `whitelist resolves relative card references to bundled libraries`() {
        assertEquals("chart.umd.min.js", CardLocalAssets.resolveLocalAssetPath("chart.umd.min.js"))
        assertEquals("chart.umd.min.js", CardLocalAssets.resolveLocalAssetPath("./chart.umd.min.js"))
        assertEquals("chart.umd.min.js", CardLocalAssets.resolveLocalAssetPath("/assets/chart.umd.min.js"))
        assertEquals("chart.umd.min.js", CardLocalAssets.resolveLocalAssetPath("/assets/cards/chart.umd.min.js"))
        assertEquals("katex.min.css", CardLocalAssets.resolveLocalAssetPath("assets/katex.min.css"))
        assertEquals(
            "katex.min.css",
            CardLocalAssets.resolveLocalAssetPath("https://p-abc123.rikkahub.local/assets/katex.min.css"),
        )
        assertNull(CardLocalAssets.resolveLocalAssetPath("../chart.umd.min.js"))
        assertNull(CardLocalAssets.resolveLocalAssetPath("/assets/../html/mermaid.min.js"))
        assertNull(CardLocalAssets.resolveLocalAssetPath("https://evil.example/chart.umd.min.js"))
    }

    @Test
    fun `whitelist rejects traversal encoded segments wrong host and non-assets`() {
        assertNull(CardLocalAssets.resolveAllowedAssetPath("http://cards.rikkahub.invalid/assets/chart.umd.min.js"))
        assertNull(CardLocalAssets.resolveAllowedAssetPath("https://rikkahub.local/assets/html/mermaid.min.js"))
        assertNull(CardLocalAssets.resolveAllowedAssetPath("https://cards.rikkahub.invalid/assets/../html/mermaid.min.js"))
        assertNull(CardLocalAssets.resolveAllowedAssetPath("https://cards.rikkahub.invalid/assets/%2e%2e/katex.min.js"))
        assertNull(CardLocalAssets.resolveAllowedAssetPath("https://cards.rikkahub.invalid/assets/fonts/KaTeX_Main-Regular.ttf"))
        assertNull(CardLocalAssets.resolveAllowedAssetPath("https://cards.rikkahub.invalid/assets/unknown.js"))
        assertNull(CardLocalAssets.resolveAllowedAssetPath("https://cards.rikkahub.invalid:8443/assets/katex.min.js"))
        assertNull(CardLocalAssets.resolveAllowedAssetPath("https://user@cards.rikkahub.invalid/assets/katex.min.js"))
    }
}