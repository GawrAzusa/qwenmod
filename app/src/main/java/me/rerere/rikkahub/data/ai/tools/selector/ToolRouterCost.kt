package me.rerere.rikkahub.data.ai.tools.selector

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import kotlin.math.ceil

/**
 * R38.6 成本估算口径：只做稳定的相对比较，不依赖具体 provider 的 tokenizer。
 * 中文按 1 字 ≈ 1 token，其它字符按 4 字符 ≈ 1 token，另加固定项开销。
 * 口径变化必须升级 [VERSION]，events 的 estimator_version 用于分版本对账。
 */
object ToolRouterCost {
    const val VERSION = "r38.6-cjk1-ascii4-v1"

    fun estimateTokens(text: String): Int {
        if (text.isBlank()) return 0
        var cjk = 0
        var other = 0
        for (ch in text) {
            if (ch.isCjkLike()) cjk++ else other++
        }
        return cjk + ceil(other / 4.0).toInt() + 4
    }

    fun estimateToolDefinitionTokens(tool: Tool): Int = measureTool(tool).definitionTokens

    /**
     * 一次序列化同时得到 token 估算与字段级 JSON 长度，供五后端 tools JSON 基线换算，
     * 避免为了记基线把同一份 schema 再序列化多次。
     */
    fun measureTool(tool: Tool): ToolDefinitionMetrics {
        val schema = runCatching { tool.parameters() }.getOrNull()
        val schemaText = runCatching {
            if (schema == null) "{}" else Json.encodeToString(InputSchema.serializer(), schema)
        }.getOrDefault("{}")
        return ToolDefinitionMetrics(
            definitionTokens = estimateTokens(tool.name) + estimateTokens(tool.description) + estimateTokens(schemaText),
            nameJsonChars = Json.encodeToString(tool.name).length,
            descriptionJsonChars = Json.encodeToString(tool.description).length,
            schemaJsonChars = schemaText.length,
        )
    }

    private fun Char.isCjkLike(): Boolean {
        val code = code
        return this.code > 0x7F && (
            code in 0x4E00..0x9FFF ||
                code in 0x3400..0x4DBF ||
                code in 0x3000..0x303F ||
                code in 0xFF00..0xFFEF
            )
    }
}

data class ToolDefinitionMetrics(
    val definitionTokens: Int,
    val nameJsonChars: Int,
    val descriptionJsonChars: Int,
    val schemaJsonChars: Int,
)

/** R38.6 ④：task_fallback 成本只记相对“同轮 router（core）＋清单”的增量，清单不重复计费。 */
object ToolFallbackCost {
    fun routerWithManifestBaseline(coreSchemaTokens: Int, counterfactualManifest: ToolManifest): Int =
        coreSchemaTokens + if (counterfactualManifest.injected) counterfactualManifest.tokenEst else 0

    fun extraTokens(fullBaselineTokens: Int, fallbackBaselineTokens: Int): Int =
        (fullBaselineTokens - fallbackBaselineTokens).coerceAtLeast(0)
}