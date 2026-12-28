package me.rerere.ai.ui

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * #25 rikka.card/v1：AI 与宿主共用的受控结构化卡片协议。
 *
 * 视觉由宿主 Compose 渲染器统一决定，模型只能填文本槽位和选择枚举；
 * 不接受颜色、HTML、CSS、JS、图片 URL 或任意 Intent。
 */
object RikkaCardProtocol {
    const val SCHEMA = "rikka.card/v1"

    val templates = listOf("hero-metric", "digest", "alert")
    val themes = listOf("sunny", "rain", "snow", "night", "neutral")
    val icons = listOf(
        "sun", "cloud", "cloud-rain", "rain", "snow", "night",
        "calendar", "clock", "device", "battery", "storage", "memory",
        "alert", "info", "bell", "check", "link", "settings", "weather",
    )

    /** `open` 动作首期严格限定为应用内页面，不支持任意 URL/Intent。 */
    val openTargets = linkedMapOf(
        "home" to "首页",
        "history" to "历史会话",
        "settings" to "设置",
        "web-server" to "Web 服务器设置",
        "stats" to "统计",
        "assistant-tools" to "当前助手的本地工具",
    )

    const val MAX_METRICS = 4
    const val MAX_LIST_ITEMS = 5
    const val MAX_ACTIONS = 2
    const val MAX_TITLE = 24
    const val MAX_SUBTITLE = 32
    const val MAX_HERO_LABEL = 12
    const val MAX_HERO_VALUE = 12
    const val MAX_HERO_UNIT = 6
    const val MAX_HERO_BADGE = 16
    const val MAX_METRIC_LABEL = 12
    const val MAX_METRIC_VALUE = 16
    const val MAX_BODY = 160
    const val MAX_LIST_LABEL = 16
    const val MAX_LIST_VALUE = 24
    const val MAX_ACTION_LABEL = 10
    const val MAX_ACTION_TARGET = 200
    const val MAX_FOOTER_SOURCE = 32
    const val MAX_FOOTER_UPDATED_AT = 24
}

@Serializable
enum class RikkaCardTemplate(val wire: String) {
    @SerialName("hero-metric")
    HeroMetric("hero-metric"),

    @SerialName("digest")
    Digest("digest"),

    @SerialName("alert")
    Alert("alert");

    companion object {
        fun fromWire(value: String): RikkaCardTemplate? = entries.firstOrNull { it.wire == value }
    }
}

@Serializable
enum class RikkaCardTheme(val wire: String) {
    @SerialName("sunny")
    Sunny("sunny"),

    @SerialName("rain")
    Rain("rain"),

    @SerialName("snow")
    Snow("snow"),

    @SerialName("night")
    Night("night"),

    @SerialName("neutral")
    Neutral("neutral");

    companion object {
        fun fromWire(value: String): RikkaCardTheme? = entries.firstOrNull { it.wire == value }
    }
}

@Serializable
data class RikkaCardHeader(
    val title: String,
    val subtitle: String? = null,
    val icon: String? = null,
)

@Serializable
data class RikkaCardHero(
    val label: String? = null,
    val value: String,
    val unit: String? = null,
    val badge: String? = null,
)

@Serializable
data class RikkaCardMetric(
    val label: String,
    val value: String,
)

@Serializable
data class RikkaCardListItem(
    val label: String,
    val value: String? = null,
    val icon: String? = null,
)

@Serializable
data class RikkaCardAction(
    val label: String,
    val action: String,
    val target: String,
)

@Serializable
data class RikkaCardFooter(
    val source: String? = null,
    val updatedAt: String? = null,
)

@Serializable
data class RikkaCard(
    val schema: String = RikkaCardProtocol.SCHEMA,
    val template: RikkaCardTemplate,
    val theme: RikkaCardTheme = RikkaCardTheme.Neutral,
    val header: RikkaCardHeader,
    val hero: RikkaCardHero? = null,
    val metrics: List<RikkaCardMetric> = emptyList(),
    val body: String? = null,
    @SerialName("list")
    val listItems: List<RikkaCardListItem> = emptyList(),
    val actions: List<RikkaCardAction> = emptyList(),
    val footer: RikkaCardFooter? = null,
)

data class RikkaCardValidation(
    val card: RikkaCard?,
    val errors: List<String>,
) {
    val isValid: Boolean get() = card != null && errors.isEmpty()
}

/**
 * Notice.card 的容错序列化器：正常卡片按 rikka.card/v1 存储；
 * 旧数据没有该字段时为 null；损坏/未知 schema 的卡片解码为 null，不让整段会话加载失败。
 */
object RikkaCardJsonSerializer : KSerializer<RikkaCard?> {
    private val cardJson = Json { encodeDefaults = true }

    override val descriptor: SerialDescriptor = JsonElement.serializer().descriptor

    override fun serialize(encoder: Encoder, value: RikkaCard?) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw SerializationException("RikkaCardJsonSerializer only supports JSON")
        if (value == null) {
            jsonEncoder.encodeJsonElement(JsonNull)
        } else {
            jsonEncoder.encodeJsonElement(cardJson.encodeToJsonElement(RikkaCard.serializer(), value))
        }
    }

    override fun deserialize(decoder: Decoder): RikkaCard? {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("RikkaCardJsonSerializer only supports JSON")
        return RikkaCardValidator.parseOrNull(jsonDecoder.decodeJsonElement(), strict = false)
    }
}

object RikkaCardValidator {
    private val topFields = setOf(
        "schema", "template", "theme", "header", "hero", "metrics",
        "body", "list", "actions", "footer",
    )
    private val headerFields = setOf("title", "subtitle", "icon")
    private val heroFields = setOf("label", "value", "unit", "badge")
    private val metricFields = setOf("label", "value")
    private val listFields = setOf("label", "value", "icon")
    private val actionFields = setOf("label", "action", "target")
    private val footerFields = setOf("source", "updatedAt")

    /**
     * @param strict true 用于 show_card 入参校验，任何超长/未知字段/非法枚举都拒绝；
     * false 用于历史数据与渲染兜底：超长截断、未知主题回退 neutral、未知图标清空、非法动作丢弃。
     */
    fun validate(input: JsonElement, strict: Boolean = true): RikkaCardValidation {
        val root = input as? JsonObject
            ?: return RikkaCardValidation(null, listOf("card must be a JSON object"))
        val errors = mutableListOf<String>()
        checkUnknown(root, "", topFields, strict, errors)

        val schema = readString(root, "schema", "schema", RikkaCardProtocol.SCHEMA.length + 16, strict, errors, required = true)
        if (schema != null && schema != RikkaCardProtocol.SCHEMA) {
            return RikkaCardValidation(null, listOf("schema must be '${RikkaCardProtocol.SCHEMA}'"))
        }

        val templateText = readString(root, "template", "template", 24, strict, errors, required = true)
        val template = templateText?.let(RikkaCardTemplate::fromWire)
        if (templateText != null && template == null) {
            errors += "template must be one of ${RikkaCardProtocol.templates.joinToString()}"
        }

        val themeText = readString(root, "theme", "theme", 16, strict, errors)
        val theme = if (themeText == null) {
            RikkaCardTheme.Neutral
        } else {
            RikkaCardTheme.fromWire(themeText) ?: run {
                if (strict) errors += "theme must be one of ${RikkaCardProtocol.themes.joinToString()}"
                RikkaCardTheme.Neutral
            }
        }

        val headerObj = readObject(root, "header", "header", errors)
        var header: RikkaCardHeader? = null
        if (headerObj == null) {
            errors += "header is required"
        } else {
            checkUnknown(headerObj, "header", headerFields, strict, errors)
            val title = readString(
                headerObj, "title", "header.title", RikkaCardProtocol.MAX_TITLE,
                strict, errors, required = true,
            )
            val subtitle = readString(
                headerObj, "subtitle", "header.subtitle", RikkaCardProtocol.MAX_SUBTITLE,
                strict, errors,
            )
            val icon = readIcon(headerObj, "header", "header.icon", strict, errors)
            if (title != null) header = RikkaCardHeader(title, subtitle, icon)
        }

        var hero: RikkaCardHero? = null
        val heroObj = readObject(root, "hero", "hero", errors)
        if (heroObj != null) {
            checkUnknown(heroObj, "hero", heroFields, strict, errors)
            val label = readString(
                heroObj, "label", "hero.label", RikkaCardProtocol.MAX_HERO_LABEL,
                strict, errors,
            )
            val value = readString(
                heroObj, "value", "hero.value", RikkaCardProtocol.MAX_HERO_VALUE,
                strict, errors, required = true,
            )?.ifBlank { "—" }
            val unit = readString(
                heroObj, "unit", "hero.unit", RikkaCardProtocol.MAX_HERO_UNIT,
                strict, errors,
            )
            val badge = readString(
                heroObj, "badge", "hero.badge", RikkaCardProtocol.MAX_HERO_BADGE,
                strict, errors,
            )
            if (value != null) hero = RikkaCardHero(label, value, unit, badge)
        }

        val metrics = mutableListOf<RikkaCardMetric>()
        val metricsArray = readArray(root, "metrics", "metrics", errors)
        if (metricsArray != null) {
            if (strict && metricsArray.size > RikkaCardProtocol.MAX_METRICS) {
                errors += "metrics can contain at most ${RikkaCardProtocol.MAX_METRICS} items"
            }
            metricsArray.forEachIndexed { index, element ->
                if (metrics.size >= RikkaCardProtocol.MAX_METRICS) return@forEachIndexed
                val path = "metrics[$index]"
                val obj = element as? JsonObject
                if (obj == null) {
                    errors += "$path must be an object"
                    return@forEachIndexed
                }
                checkUnknown(obj, path, metricFields, strict, errors)
                val label = readString(
                    obj, "label", "$path.label", RikkaCardProtocol.MAX_METRIC_LABEL,
                    strict, errors, required = true,
                )
                val value = readString(
                    obj, "value", "$path.value", RikkaCardProtocol.MAX_METRIC_VALUE,
                    strict, errors, required = true, allowEmpty = true,
                )
                if (label != null) metrics += RikkaCardMetric(label, value.orEmpty().ifBlank { "—" })
            }
        }

        val body = readString(
            root, "body", "body", RikkaCardProtocol.MAX_BODY, strict, errors, allowEmpty = true,
        )?.takeIf { it.isNotBlank() }

        val items = mutableListOf<RikkaCardListItem>()
        val listArray = readArray(root, "list", "list", errors)
        if (listArray != null) {
            if (strict && listArray.size > RikkaCardProtocol.MAX_LIST_ITEMS) {
                errors += "list can contain at most ${RikkaCardProtocol.MAX_LIST_ITEMS} items"
            }
            listArray.forEachIndexed { index, element ->
                if (items.size >= RikkaCardProtocol.MAX_LIST_ITEMS) return@forEachIndexed
                val path = "list[$index]"
                val obj = element as? JsonObject
                if (obj == null) {
                    errors += "$path must be an object"
                    return@forEachIndexed
                }
                checkUnknown(obj, path, listFields, strict, errors)
                val label = readString(
                    obj, "label", "$path.label", RikkaCardProtocol.MAX_LIST_LABEL,
                    strict, errors, required = true,
                )
                val value = readString(
                    obj, "value", "$path.value", RikkaCardProtocol.MAX_LIST_VALUE,
                    strict, errors, allowEmpty = true,
                )?.ifBlank { "—" }
                val icon = readIcon(obj, path, "$path.icon", strict, errors)
                if (label != null) items += RikkaCardListItem(label, value, icon)
            }
        }

        val actions = mutableListOf<RikkaCardAction>()
        val actionsArray = readArray(root, "actions", "actions", errors)
        if (actionsArray != null) {
            if (strict && actionsArray.size > RikkaCardProtocol.MAX_ACTIONS) {
                errors += "actions can contain at most ${RikkaCardProtocol.MAX_ACTIONS} items"
            }
            actionsArray.forEachIndexed { index, element ->
                if (actions.size >= RikkaCardProtocol.MAX_ACTIONS) return@forEachIndexed
                val path = "actions[$index]"
                val obj = element as? JsonObject
                if (obj == null) {
                    errors += "$path must be an object"
                    return@forEachIndexed
                }
                checkUnknown(obj, path, actionFields, strict, errors)
                val label = readString(
                    obj, "label", "$path.label", RikkaCardProtocol.MAX_ACTION_LABEL,
                    strict, errors, required = true,
                ) ?: return@forEachIndexed
                val action = readString(
                    obj, "action", "$path.action", 16, strict, errors, required = true,
                ) ?: return@forEachIndexed
                if (action != "copy" && action != "open") {
                    if (strict) errors += "$path.action must be one of copy, open"
                    return@forEachIndexed
                }
                val target = readString(
                    obj, "target", "$path.target", RikkaCardProtocol.MAX_ACTION_TARGET,
                    strict, errors, required = true,
                ) ?: return@forEachIndexed
                if (action == "open" && target !in RikkaCardProtocol.openTargets) {
                    if (strict) {
                        errors += "$path.target must be one of ${RikkaCardProtocol.openTargets.keys.joinToString()}"
                    }
                    return@forEachIndexed
                }
                actions += RikkaCardAction(label, action, target)
            }
        }

        var footer: RikkaCardFooter? = null
        val footerObj = readObject(root, "footer", "footer", errors)
        if (footerObj != null) {
            checkUnknown(footerObj, "footer", footerFields, strict, errors)
            val source = readString(
                footerObj, "source", "footer.source", RikkaCardProtocol.MAX_FOOTER_SOURCE,
                strict, errors,
            )
            val updatedAt = readString(
                footerObj, "updatedAt", "footer.updatedAt", RikkaCardProtocol.MAX_FOOTER_UPDATED_AT,
                strict, errors,
            )
            if (source != null || updatedAt != null) footer = RikkaCardFooter(source, updatedAt)
        }

        if (template == RikkaCardTemplate.HeroMetric && hero == null) {
            errors += "hero is required for hero-metric template"
        }
        if (template == RikkaCardTemplate.Digest && body == null && items.isEmpty()) {
            errors += "digest template requires body or list"
        }
        if (template == RikkaCardTemplate.Alert && body == null && hero == null && items.isEmpty()) {
            errors += "alert template requires body, hero, or list"
        }

        if (errors.isNotEmpty() || template == null || header == null) {
            return RikkaCardValidation(null, errors.ifEmpty { listOf("invalid card") })
        }
        return RikkaCardValidation(
            card = RikkaCard(
                schema = RikkaCardProtocol.SCHEMA,
                template = template,
                theme = theme,
                header = header,
                hero = hero,
                metrics = metrics,
                body = body,
                listItems = items,
                actions = actions,
                footer = footer,
            ),
            errors = emptyList(),
        )
    }

    fun parseOrNull(input: JsonElement, strict: Boolean = false): RikkaCard? =
        validate(input, strict = strict).card

    private fun checkUnknown(
        obj: JsonObject,
        path: String,
        allowed: Set<String>,
        strict: Boolean,
        errors: MutableList<String>,
    ) {
        if (!strict) return
        obj.keys.forEach { key ->
            if (key !in allowed) {
                errors += if (path.isEmpty()) "unknown field '$key'" else "$path.$key is not allowed"
            }
        }
    }

    private fun readString(
        obj: JsonObject,
        key: String,
        path: String,
        maxLength: Int,
        strict: Boolean,
        errors: MutableList<String>,
        required: Boolean = false,
        allowEmpty: Boolean = false,
    ): String? {
        val element = obj[key]
        if (element == null || element is JsonNull) {
            if (required) errors += "$path is required"
            return null
        }
        val primitive = element as? JsonPrimitive
        if (primitive == null || !primitive.isString) {
            errors += "$path must be a string"
            return null
        }
        var value = primitive.content.trim()
        if (value.length > maxLength) {
            if (strict) errors += "$path exceeds $maxLength chars"
            value = value.take(maxLength).trimEnd()
        }
        if (value.isEmpty() && !allowEmpty) {
            if (required) errors += "$path must not be empty"
            return null
        }
        return value
    }

    private fun readObject(
        obj: JsonObject,
        key: String,
        path: String,
        errors: MutableList<String>,
    ): JsonObject? {
        val element = obj[key] ?: return null
        if (element is JsonNull) return null
        val value = element as? JsonObject
        if (value == null) {
            errors += "$path must be an object"
            return null
        }
        return value
    }

    private fun readArray(
        obj: JsonObject,
        key: String,
        path: String,
        errors: MutableList<String>,
    ): JsonArray? {
        val element = obj[key] ?: return null
        if (element is JsonNull) return null
        val value = element as? JsonArray
        if (value == null) {
            errors += "$path must be an array"
            return null
        }
        return value
    }

    private fun readIcon(
        obj: JsonObject,
        path: String,
        iconPath: String,
        strict: Boolean,
        errors: MutableList<String>,
    ): String? {
        val icon = readString(obj, "icon", iconPath, 24, strict, errors) ?: return null
        if (icon !in RikkaCardProtocol.icons) {
            if (strict) errors += "$iconPath must be one of ${RikkaCardProtocol.icons.joinToString()}"
            return null
        }
        return icon
    }
}

/** 系统通知摘要：标题单独用 notice.title，这里给“核心数值 + 一句话”，保持短而可扫读。 */
fun RikkaCard.toNotificationSummary(maxLength: Int = 120): String {
    val parts = buildList {
        hero?.let { hero ->
            val value = buildString {
                if (!hero.label.isNullOrBlank()) append(hero.label).append(' ')
                append(hero.value)
                if (!hero.unit.isNullOrBlank()) append(hero.unit)
                if (!hero.badge.isNullOrBlank()) append(" · ").append(hero.badge)
            }
            add(value)
        }
        metrics.take(2).forEach { add("${it.label} ${it.value}") }
        val line = body?.takeIf { it.isNotBlank() }
            ?: listItems.firstOrNull()?.let { item ->
                if (!item.value.isNullOrBlank()) "${item.label} ${item.value}" else item.label
            }
        if (line != null) add(line)
    }
    return parts.joinToString(" · ").ifBlank { header.title }.let { text ->
        if (text.length <= maxLength) text else text.take(maxLength - 1).trimEnd() + "…"
    }
}

/** 纯文本摘要：供模型上下文、系统通知（阶段 2）和导出/降级复用。 */
fun RikkaCard.toPlainTextSummary(): String = buildString {
    append(header.title)
    header.subtitle?.takeIf { it.isNotBlank() }?.let { append("（$it）") }
    hero?.let {
        append('\n')
        if (!it.label.isNullOrBlank()) append(it.label).append("：")
        append(it.value)
        if (!it.unit.isNullOrBlank()) append(it.unit)
        if (!it.badge.isNullOrBlank()) append(" · ").append(it.badge)
    }
    metrics.forEach { metric ->
        append('\n').append(metric.label).append("：").append(metric.value)
    }
    body?.takeIf { it.isNotBlank() }?.let { append('\n').append(it) }
    listItems.forEach { item ->
        append('\n').append(item.label)
        item.value?.takeIf { it.isNotBlank() }?.let { append("：").append(it) }
    }
    footer?.let { footer ->
        val parts = listOfNotNull(
            footer.source?.takeIf { it.isNotBlank() },
            footer.updatedAt?.takeIf { it.isNotBlank() }?.let { "更新于 $it" },
        )
        if (parts.isNotEmpty()) append('\n').append(parts.joinToString(" · "))
    }
}.trim()