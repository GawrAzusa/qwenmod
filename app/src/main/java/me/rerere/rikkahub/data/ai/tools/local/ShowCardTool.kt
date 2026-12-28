package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.RikkaCardProtocol
import me.rerere.ai.ui.RikkaCardValidator
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toPlainTextSummary

/**
 * #25：AI 在对话中生成受控结构化卡片的唯一通用工具。
 *
 * 工具只负责严格校验并返回字段错误；成功渲染由 groupMessageParts() -> CardBlock -> RikkaCardView 完成。
 */
internal fun buildShowCardTool(): Tool = Tool(
    name = "show_card",
    description = """
        Show one native structured card inside the chat. Use it only when a compact visual summary is clearly better than plain text, especially for: weather, morning greeting/briefing, today's calendar schedule, phone device status (battery/storage/memory), or a short status alert. Do not use it for simple answers, long prose, code, or data that needs a real chart (use chart_display). Never invent data; leave unknown fields out or use "—". Never output HTML, CSS, JS, Markdown, images, URLs or colors.

        Card protocol rikka.card/v1. Top-level fields: schema ("rikka.card/v1"), template, theme, header, hero, metrics, body, list, actions, footer. Only these fields are allowed.
        - template: "hero-metric" (needs hero: one big number), "digest" (needs body or list: summary + rows), "alert" (needs body, hero or list: emphasized status).
        - theme: sunny | rain | snow | night | neutral. Host controls all colors and dark mode.
        - header: {title (required, <=24 chars), subtitle (<=32), icon}.
        - hero: {label (<=12), value (required, <=12), unit (<=6), badge (<=16)}.
        - metrics: up to 4 of {label (<=12), value (required, <=16)}.
        - body: <=160 chars.
        - list: up to 5 of {label (required, <=16), value (<=24), icon}.
        - actions: up to 2 of {label (<=10), action: "copy"|"open", target}. copy target is the text to copy (<=200). open target must be one of: home, history, settings, web-server, stats, assistant-tools. No arbitrary URLs/Intents.
        - footer: {source (<=32), updatedAt (<=24)}.
        - Allowed icons: ${RikkaCardProtocol.icons.joinToString(", ")}. Unknown icons are not allowed.
        Keep text short and specific; use the user's language. Call show_card once per card. When it succeeds, do NOT repeat the card's data in your reply—just add a brief sentence or next step.

        Golden example 1 — weather (hero-metric):
        {"schema":"rikka.card/v1","template":"hero-metric","theme":"rain","header":{"title":"郑州 · 今日天气","subtitle":"12月28日 周一","icon":"cloud-rain"},"hero":{"label":"当前","value":"18","unit":"°C","badge":"多云转小雨"},"metrics":[{"label":"最高/最低","value":"20° / 12°"},{"label":"降水概率","value":"80%"},{"label":"风力","value":"东北风 3 级"}],"body":"傍晚有雨，出门记得带伞；早晚温差 8℃。","list":[{"label":"今天","value":"20° / 12°","icon":"rain"},{"label":"明天","value":"18° / 10°","icon":"cloud"}],"actions":[{"label":"复制天气","action":"copy","target":"郑州今日 18℃，多云转小雨"}],"footer":{"source":"Open-Meteo","updatedAt":"08:00"}}

        Golden example 2 — calendar schedule (digest):
        {"schema":"rikka.card/v1","template":"digest","theme":"neutral","header":{"title":"今日日程","subtitle":"12月28日 周一 · 共 3 项","icon":"calendar"},"list":[{"label":"09:30 项目例会","value":"会议室 A","icon":"clock"},{"label":"14:00 设计评审","value":"线上","icon":"link"},{"label":"19:00 健身","value":"—","icon":"check"}],"body":"上午有一场线下会议，下午线上评审，晚上留了健身时间。","actions":[{"label":"查看全部","action":"open","target":"home"}],"footer":{"source":"系统日历","updatedAt":"08:00"}}

        Device status example (alert): use alert template with theme sunny/neutral and a body like "电池 18%，建议尽快充电；存储剩余 12 GB。".
    """.trimIndent(),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("schema", stringProperty("Always '${RikkaCardProtocol.SCHEMA}'.", enumValues = listOf(RikkaCardProtocol.SCHEMA)))
                put("template", stringProperty("Card layout variant.", enumValues = RikkaCardProtocol.templates))
                put("theme", stringProperty("Host color theme.", enumValues = RikkaCardProtocol.themes))
                put("header", buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {
                        put("title", stringProperty("Card title, <=${RikkaCardProtocol.MAX_TITLE} chars."))
                        put("subtitle", stringProperty("Optional subtitle, <=${RikkaCardProtocol.MAX_SUBTITLE} chars."))
                        put("icon", iconProperty())
                    })
                    put("required", buildJsonArray { add("title") })
                })
                put("hero", buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {
                        put("label", stringProperty("Small label above the value, <=${RikkaCardProtocol.MAX_HERO_LABEL} chars."))
                        put("value", stringProperty("Main metric value, <=${RikkaCardProtocol.MAX_HERO_VALUE} chars."))
                        put("unit", stringProperty("Optional unit, <=${RikkaCardProtocol.MAX_HERO_UNIT} chars."))
                        put("badge", stringProperty("Optional short status badge, <=${RikkaCardProtocol.MAX_HERO_BADGE} chars."))
                    })
                    put("required", buildJsonArray { add("value") })
                })
                put("metrics", buildJsonObject {
                    put("type", "array")
                    put("maxItems", RikkaCardProtocol.MAX_METRICS)
                    put("items", buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            put("label", stringProperty("Metric label, <=${RikkaCardProtocol.MAX_METRIC_LABEL} chars."))
                            put("value", stringProperty("Metric value, <=${RikkaCardProtocol.MAX_METRIC_VALUE} chars."))
                        })
                        put("required", buildJsonArray { add("label"); add("value") })
                    })
                })
                put("body", stringProperty("Short explanation, <=${RikkaCardProtocol.MAX_BODY} chars."))
                put("list", buildJsonObject {
                    put("type", "array")
                    put("maxItems", RikkaCardProtocol.MAX_LIST_ITEMS)
                    put("items", buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            put("label", stringProperty("Row label, <=${RikkaCardProtocol.MAX_LIST_LABEL} chars."))
                            put("value", stringProperty("Optional row value, <=${RikkaCardProtocol.MAX_LIST_VALUE} chars."))
                            put("icon", iconProperty())
                        })
                        put("required", buildJsonArray { add("label") })
                    })
                })
                put("actions", buildJsonObject {
                    put("type", "array")
                    put("maxItems", RikkaCardProtocol.MAX_ACTIONS)
                    put("items", buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            put("label", stringProperty("Button label, <=${RikkaCardProtocol.MAX_ACTION_LABEL} chars."))
                            put(
                                "action",
                                stringProperty("copy = copy target text; open = open a whitelisted in-app screen.", enumValues = listOf("copy", "open")),
                            )
                            put(
                                "target",
                                stringProperty(
                                    "Text to copy (<=${RikkaCardProtocol.MAX_ACTION_TARGET} chars), or one of: " +
                                        RikkaCardProtocol.openTargets.keys.joinToString(),
                                ),
                            )
                        })
                        put("required", buildJsonArray { add("label"); add("action"); add("target") })
                    })
                })
                put("footer", buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {
                        put("source", stringProperty("Data source, <=${RikkaCardProtocol.MAX_FOOTER_SOURCE} chars."))
                        put("updatedAt", stringProperty("Updated time, <=${RikkaCardProtocol.MAX_FOOTER_UPDATED_AT} chars."))
                    })
                })
            },
            required = listOf("schema", "template", "header"),
        )
    },
    execute = { args ->
        val validation = RikkaCardValidator.validate(args, strict = true)
        val card = validation.card
        val payload = if (card == null) {
            buildJsonObject {
                put("error", "INVALID_CARD")
                put("message", validation.errors.joinToString("; "))
                put(
                    "errors",
                    buildJsonArray { validation.errors.forEach { add(it) } },
                )
            }
        } else {
            buildJsonObject {
                put("success", true)
                put("message", "Card displayed to the user.")
                put("summary", card.toPlainTextSummary())
            }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    },
)

private fun stringProperty(
    description: String,
    enumValues: List<String>? = null,
): JsonObject = buildJsonObject {
    put("type", "string")
    put("description", description)
    if (enumValues != null) {
        put("enum", buildJsonArray { enumValues.forEach { add(it) } })
    }
}

private fun iconProperty(): JsonObject = stringProperty(
    description = "Optional host-provided icon enum.",
    enumValues = RikkaCardProtocol.icons,
)