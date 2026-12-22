package me.rerere.ai.provider.providers.claude

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.registry.tokenize

/**
 * 各 Claude 模型接受的 thinking 类型，依据官方 "Thinking types by model" 表
 */
internal enum class ClaudeThinkingSupport {
    /** 开启思考只能用 enabled + budget_tokens，adaptive 返回 400；可用 disabled 关闭（4.5 及更早） */
    BUDGET,

    /**
     * 接受 adaptive，也能用 disabled 关闭
     *
     * Opus 5、Haiku 5.5 的 disabled 只在 effort 为 high 及以下时可用，xhigh/max 返回 400；
     * 它们的默认 effort 都不高于 high，所以 OFF 档发 disabled 时不要同时发 effort
     */
    ADAPTIVE,

    /** 无法关闭思考，disabled 返回 400；OFF 档改为不传 thinking 并把 effort 设为 low（降低开销的替代做法） */
    ADAPTIVE_ALWAYS_ON,
}

/**
 * [isClaude]：模型 id 能认出是 Claude，否则是经 Anthropic 兼容端点接入的其他模型
 *
 * [supportsXHighEffort]：官方 effort 文档写明 4.7 及之后的模型支持 xhigh，
 * Opus 4.6、Sonnet 4.6 和 Mythos Preview 只支持到 max、不支持 xhigh（发了返回 400）
 */
internal data class ClaudeModelCapabilities(
    val isClaude: Boolean,
    val thinking: ClaudeThinkingSupport,
    val supportsXHighEffort: Boolean,
)

private val CLAUDE_FAMILIES = setOf("opus", "sonnet", "haiku", "fable", "mythos")

// budget_tokens 的下限
private const val MIN_THINKING_BUDGET_TOKENS = 1_024

/**
 * 按模型 id 中的系列名和版本号判断，兼容 claude-opus-4-5-20251101、anthropic/claude-opus-4.5、
 * us.anthropic.claude-haiku-4-5-20251001-v1:0、claude-3-7-sonnet 等写法
 *
 * 不是 Claude 的模型（经 Anthropic 兼容端点接入的 DeepSeek、GLM 等）沿用 [ClaudeThinkingSupport.ADAPTIVE]
 * 且 effort 原样发送，它们靠 disabled 关闭思考。是 Claude 但认不出系列或版本的（含 claude-mythos-preview）
 * 按 [ClaudeThinkingSupport.ADAPTIVE_ALWAYS_ON] 且不支持 xhigh 处理：这样发出的请求在 4.6 及之后所有 Claude 模型上都合法，
 * 4.5 及更早的模型 id 都带版本号，能认出来
 */
internal fun claudeModelCapabilities(modelId: String): ClaudeModelCapabilities {
    val tokens = tokenize(modelId).filter { it.first().isLetterOrDigit() }
    val familyIndex = tokens.indexOfFirst { it in CLAUDE_FAMILIES }
    val conservative = ClaudeModelCapabilities(
        isClaude = true,
        thinking = ClaudeThinkingSupport.ADAPTIVE_ALWAYS_ON,
        supportsXHighEffort = false,
    )
    if (familyIndex < 0) {
        return if ("claude" in tokens) {
            conservative
        } else {
            ClaudeModelCapabilities(
                isClaude = false,
                thinking = ClaudeThinkingSupport.ADAPTIVE,
                supportsXHighEffort = true,
            )
        }
    }
    val family = tokens[familyIndex]
    val version = claudeVersion(tokens, familyIndex) ?: return conservative
    val thinking = when {
        family == "fable" || family == "mythos" -> ClaudeThinkingSupport.ADAPTIVE_ALWAYS_ON
        version < 406 -> ClaudeThinkingSupport.BUDGET
        // Haiku 5.5 仍接受 disabled
        family == "haiku" -> ClaudeThinkingSupport.ADAPTIVE
        version < 505 -> ClaudeThinkingSupport.ADAPTIVE
        else -> ClaudeThinkingSupport.ADAPTIVE_ALWAYS_ON
    }
    return ClaudeModelCapabilities(isClaude = true, thinking = thinking, supportsXHighEffort = version >= 407)
}

/** 版本号编码为 major * 100 + minor；新写法版本在系列名之后，3.x 旧写法在之前 */
private fun claudeVersion(tokens: List<String>, familyIndex: Int): Int? {
    fun versionAt(index: Int): Int? = tokens.getOrNull(index)
        ?.takeIf { token -> token.length <= 2 && token.all { it.isDigit() } }
        ?.toInt()

    versionAt(familyIndex + 1)?.let { major ->
        return major * 100 + (versionAt(familyIndex + 2) ?: 0)
    }
    val before = versionAt(familyIndex - 1) ?: return null
    val beforeMajor = versionAt(familyIndex - 2)
    return if (beforeMajor != null) beforeMajor * 100 + before else before * 100
}

/**
 * 生成请求里的 thinking 与 output_config 字段，不需要的字段不出现在结果里
 *
 * AUTO 在 [ClaudeThinkingSupport.BUDGET] 模型上不传 thinking，沿用模型自身默认（不思考），与其他 provider 的 AUTO 语义一致
 *
 * budget_tokens 必须小于 [maxTokens]，留不出 1024 的下限时不传 thinking
 *
 * 不支持 xhigh 的模型把 XHIGH 降到 high 而不是升到 max：不超过用户选的开销，max 的花费可能远高于 xhigh
 */
internal fun claudeThinkingFields(
    capabilities: ClaudeModelCapabilities,
    level: ReasoningLevel,
    maxTokens: Int,
): Map<String, JsonElement> {
    val support = capabilities.thinking
    val disabled = buildJsonObject { put("type", "disabled") }
    val adaptive = buildJsonObject {
        put("type", "adaptive")
        put("display", "summarized")
    }
    fun effort(value: String) = buildJsonObject { put("effort", value) }

    return when (level) {
        ReasoningLevel.OFF -> when (support) {
            ClaudeThinkingSupport.BUDGET, ClaudeThinkingSupport.ADAPTIVE -> mapOf("thinking" to disabled)
            ClaudeThinkingSupport.ADAPTIVE_ALWAYS_ON -> mapOf("output_config" to effort(ReasoningLevel.LOW.effort))
        }

        ReasoningLevel.AUTO -> when (support) {
            ClaudeThinkingSupport.BUDGET -> emptyMap()
            else -> mapOf("thinking" to adaptive)
        }

        else -> when (support) {
            ClaudeThinkingSupport.BUDGET -> {
                val budget = level.budgetTokens
                    .coerceAtLeast(MIN_THINKING_BUDGET_TOKENS)
                    .coerceAtMost(maxTokens - 1)
                if (budget < MIN_THINKING_BUDGET_TOKENS) {
                    emptyMap()
                } else {
                    mapOf(
                        "thinking" to buildJsonObject {
                            put("type", "enabled")
                            put("budget_tokens", budget)
                        }
                    )
                }
            }

            else -> {
                val effortLevel = if (level == ReasoningLevel.XHIGH && !capabilities.supportsXHighEffort) {
                    ReasoningLevel.HIGH
                } else {
                    level
                }
                mapOf("thinking" to adaptive, "output_config" to effort(effortLevel.effort))
            }
        }
    }
}
