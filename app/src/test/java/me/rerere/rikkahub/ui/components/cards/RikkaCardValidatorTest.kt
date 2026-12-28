package me.rerere.rikkahub.ui.components.cards

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.RikkaCardTemplate
import me.rerere.ai.ui.RikkaCardTheme
import me.rerere.ai.ui.RikkaCardValidator
import me.rerere.ai.ui.toPlainTextSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RikkaCardValidatorTest {
    private val json = Json

    private fun weatherCard(): JsonObject = json.parseToJsonElement(
        """
        {
          "schema": "rikka.card/v1",
          "template": "hero-metric",
          "theme": "rain",
          "header": {"title": "郑州 · 今日天气", "subtitle": "12月28日 周一", "icon": "cloud-rain"},
          "hero": {"label": "当前", "value": "18", "unit": "°C", "badge": "多云转小雨"},
          "metrics": [
            {"label": "最高/最低", "value": "20° / 12°"},
            {"label": "降水概率", "value": "80%"},
            {"label": "风力", "value": "东北风 3 级"}
          ],
          "body": "傍晚有雨，出门记得带伞。",
          "list": [
            {"label": "今天", "value": "20° / 12°", "icon": "rain"},
            {"label": "明天", "value": "18° / 10°", "icon": "cloud"}
          ],
          "actions": [
            {"label": "复制天气", "action": "copy", "target": "郑州今日 18℃"},
            {"label": "查看日程", "action": "open", "target": "home"}
          ],
          "footer": {"source": "Open-Meteo", "updatedAt": "08:00"}
        }
        """.trimIndent()
    ).jsonObject

    @Test
    fun `valid hero metric weather card passes strict validation`() {
        val result = RikkaCardValidator.validate(weatherCard(), strict = true)
        assertTrue(result.errors.toString(), result.isValid)
        val card = result.card!!
        assertEquals(RikkaCardTemplate.HeroMetric, card.template)
        assertEquals(RikkaCardTheme.Rain, card.theme)
        assertEquals("郑州 · 今日天气", card.header.title)
        assertEquals("18", card.hero!!.value)
        assertEquals(3, card.metrics.size)
        assertEquals(2, card.listItems.size)
        assertEquals(2, card.actions.size)
        val summary = card.toPlainTextSummary()
        assertTrue(summary.contains("郑州 · 今日天气"))
        assertTrue(summary.contains("当前：18°C"))
        assertTrue(summary.contains("今天：20° / 12°"))
    }

    @Test
    fun `strict rejects unknown fields wrong schema bad enum and unsafe open target`() {
        val withColor = weatherCard().toMutableMap().apply {
            put("css", json.parseToJsonElement("\"body{color:red}\""))
        }
        val colorResult = RikkaCardValidator.validate(JsonObject(withColor), strict = true)
        assertFalse(colorResult.isValid)
        assertTrue(colorResult.errors.any { "unknown field 'css'" in it })

        val wrongSchema = weatherCard().toMutableMap().apply {
            put("schema", json.parseToJsonElement("\"rikka.card/v2\""))
        }
        assertFalse(RikkaCardValidator.validate(JsonObject(wrongSchema), strict = true).isValid)

        val badTheme = weatherCard().toMutableMap().apply {
            put("theme", json.parseToJsonElement("\"neon\""))
        }
        val themeResult = RikkaCardValidator.validate(JsonObject(badTheme), strict = true)
        assertFalse(themeResult.isValid)
        assertTrue(themeResult.errors.any { "theme must be one of" in it })

        val badAction = weatherCard().toMutableMap().apply {
            put(
                "actions",
                json.parseToJsonElement("""[{"label":"打开","action":"open","target":"https://evil.example"}]"""),
            )
        }
        val actionResult = RikkaCardValidator.validate(JsonObject(badAction), strict = true)
        assertFalse(actionResult.isValid)
        assertTrue(actionResult.errors.any { "actions[0].target must be one of" in it })

        val badIcon = weatherCard().toMutableMap().apply {
            put("header", json.parseToJsonElement("""{"title":"天气","icon":"hacker"}"""))
        }
        val iconResult = RikkaCardValidator.validate(JsonObject(badIcon), strict = true)
        assertFalse(iconResult.isValid)
        assertTrue(iconResult.errors.any { "header.icon must be one of" in it })
    }

    @Test
    fun `strict rejects overlong fields and over-limit collections with field paths`() {
        val card = weatherCard().toMutableMap().apply {
            put("body", json.parseToJsonElement("\"" + "雨".repeat(161) + "\""))
            put(
                "metrics",
                buildJsonArray {
                    repeat(5) { index ->
                        add(buildJsonObject {
                            put("label", "指标$index")
                            put("value", "值")
                        })
                    }
                },
            )
        }
        val result = RikkaCardValidator.validate(JsonObject(card), strict = true)
        assertFalse(result.isValid)
        assertTrue(result.errors.any { it == "body exceeds 160 chars" })
        assertTrue(result.errors.any { it == "metrics can contain at most 4 items" })
    }

    @Test
    fun `lenient normalizes unknown theme icon invalid action and overlong text`() {
        val card = weatherCard().toMutableMap().apply {
            put("theme", json.parseToJsonElement("\"neon\""))
            put("body", json.parseToJsonElement("\"" + "雨".repeat(180) + "\""))
            put("header", json.parseToJsonElement("""{"title":"天气","icon":"hacker"}"""))
            put(
                "actions",
                json.parseToJsonElement(
                    """[{"label":"打开","action":"open","target":"https://evil.example"},{"label":"复制","action":"copy","target":"ok"}]"""
                ),
            )
        }
        val result = RikkaCardValidator.validate(JsonObject(card), strict = false)
        assertTrue(result.errors.toString(), result.isValid)
        val normalized = result.card!!
        assertEquals(RikkaCardTheme.Neutral, normalized.theme)
        assertNull(normalized.header.icon)
        assertEquals(160, normalized.body!!.length)
        assertEquals(1, normalized.actions.size)
        assertEquals("copy", normalized.actions.single().action)
    }

    @Test
    fun `template-specific required content is enforced`() {
        val heroWithoutHero = weatherCard().toMutableMap().apply { remove("hero") }
        assertFalse(RikkaCardValidator.validate(JsonObject(heroWithoutHero), strict = true).isValid)

        val digestEmpty = buildJsonObject {
            put("schema", "rikka.card/v1")
            put("template", "digest")
            put("header", buildJsonObject { put("title", "今日日程") })
        }
        val digestResult = RikkaCardValidator.validate(digestEmpty, strict = true)
        assertFalse(digestResult.isValid)
        assertTrue(digestResult.errors.any { "digest template requires body or list" in it })

        val alertEmpty = buildJsonObject {
            put("schema", "rikka.card/v1")
            put("template", "alert")
            put("header", buildJsonObject { put("title", "设备异常") })
        }
        assertFalse(RikkaCardValidator.validate(alertEmpty, strict = true).isValid)
    }

    @Test
    fun `missing metric value is rejected while blank value is normalized to dash`() {
        val blankValue = weatherCard().toMutableMap().apply {
            put(
                "metrics",
                json.parseToJsonElement("""[{"label":"电量","value":"  "}]"""),
            )
        }
        val blankResult = RikkaCardValidator.validate(JsonObject(blankValue), strict = true)
        assertTrue(blankResult.errors.toString(), blankResult.isValid)
        assertEquals("—", blankResult.card!!.metrics.single().value)

        val missingValue = weatherCard().toMutableMap().apply {
            put("metrics", json.parseToJsonElement("""[{"label":"电量"}]"""))
        }
        val missingResult = RikkaCardValidator.validate(JsonObject(missingValue), strict = true)
        assertFalse(missingResult.isValid)
        assertTrue(missingResult.errors.any { it == "metrics[0].value is required" })
    }

    private val kotlinx.serialization.json.JsonElement.jsonObject: JsonObject
        get() = this as JsonObject
}