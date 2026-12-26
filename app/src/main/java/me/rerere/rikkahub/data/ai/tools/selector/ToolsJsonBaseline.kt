package me.rerere.rikkahub.data.ai.tools.selector

/** R38.7 #4：当前仓库里实际存在的五种 tools JSON 封装形态（按 ProviderManager 注册的后端枚举）。 */
enum class ToolWireFormat(val wireName: String) {
    OPENAI_CHAT("openai_chat"),
    OPENAI_RESPONSES("openai_responses"),
    CLAUDE("claude"),
    GEMINI("gemini"),
    GEMINI_INTERACTIONS("gemini_interactions"),
}

/**
 * 用 [ToolDefinitionMetrics] 里已经算好的字段 JSON 长度估算各后端完整 `tools` 数组字符数：
 * 字段本体（name/description/parameters）完全一致，仅外层包装不同；
 * Gemini 实际还会删 schema 关键字，这里按原 schema 计，作为保守上界。
 */
object ToolsJsonBaseline {
    fun estimateAll(metrics: List<ToolDefinitionMetrics>): Map<String, Int> =
        ToolWireFormat.entries.associate { it.wireName to estimateChars(it, metrics) }

    fun estimateChars(format: ToolWireFormat, metrics: List<ToolDefinitionMetrics>): Int {
        if (metrics.isEmpty()) return wrap(format, emptyList()).length
        val zeroItem = wrap(format, listOf(item(format, "\"\"", "\"\"", "{}"))).length
        val fieldDelta = metrics.sumOf {
            (it.nameJsonChars - 2) + (it.descriptionJsonChars - 2) + (it.schemaJsonChars - 2)
        }
        return zeroItem + fieldDelta + (metrics.size - 1)
    }

    private fun wrap(format: ToolWireFormat, items: List<String>): String = when (format) {
        ToolWireFormat.GEMINI -> "[{\"functionDeclarations\":[" + items.joinToString(",") + "]}]"
        else -> "[" + items.joinToString(",") + "]"
    }

    private fun item(
        format: ToolWireFormat,
        nameJson: String,
        descJson: String,
        schemaJson: String,
    ): String = when (format) {
        ToolWireFormat.OPENAI_CHAT ->
            "{\"type\":\"function\",\"function\":{\"name\":$nameJson,\"description\":$descJson,\"parameters\":$schemaJson}}"
        ToolWireFormat.OPENAI_RESPONSES ->
            "{\"type\":\"function\",\"name\":$nameJson,\"description\":$descJson,\"parameters\":$schemaJson,\"strict\":false}"
        ToolWireFormat.CLAUDE ->
            "{\"name\":$nameJson,\"description\":$descJson,\"input_schema\":$schemaJson}"
        ToolWireFormat.GEMINI ->
            "{\"name\":$nameJson,\"description\":$descJson,\"parameters\":$schemaJson}"
        ToolWireFormat.GEMINI_INTERACTIONS ->
            "{\"type\":\"function\",\"name\":$nameJson,\"description\":$descJson,\"parameters\":$schemaJson}"
    }
}