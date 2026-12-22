package me.rerere.ai.provider.providers.claude

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.ReasoningLevel

/**
 * Claude 模型的 thinking 协议能力。
 *
 * Anthropic 在不同代际的模型上接受的 thinking 参数并不一样：
 * - 4.5 及更早只接受 `enabled + budget_tokens`，传 `adaptive` 会 400；
 * - 4.6~5.x 支持 `adaptive`，但部分模型不能关闭（`disabled` 会 400）；
 * - 4.6 不支持 `xhigh` effort，5.x 及 4.7+ 支持。
 */
internal enum class ClaudeThinkingSupport {
    /** 只能 `enabled + budget_tokens`（Claude 4.5 及更早） */
    MANUAL_EXTENDED,

    /** 支持 `adaptive`，也允许 `disabled` 关闭 */
    ADAPTIVE,

    /** `adaptive` 始终开启，传 `disabled` 会 400 */
    ADAPTIVE_ALWAYS_ON,
}

internal data class ClaudeThinkingCapabilities(
    val support: ClaudeThinkingSupport,
    val supportsXhighEffort: Boolean,
)

internal data class ClaudeThinkingPayload(
    val thinking: JsonObject?,
    val outputConfig: JsonObject?,
)

internal object ClaudeThinkingConfig {
    private const val MIN_EXTENDED_BUDGET_TOKENS = 1_024
    private const val DEFAULT_EXTENDED_BUDGET_TOKENS = 8_000
    private val families = setOf("opus", "sonnet", "haiku", "fable", "mythos")

    internal data class ModelVersion(
        val family: String,
        val major: Int,
        val minor: Int,
    )

    /**
     * 从模型 ID 中解析系列和主/次版本，兼容 Anthropic 官方、Bedrock、Vertex、OpenRouter 等命名：
     * `claude-opus-4-5-20251101`、`anthropic/claude-opus-4.5`、`claude-3-5-sonnet-20241022`、
     * `us.anthropic.claude-sonnet-4-5-20250929-v1:0` 等。
     */
    fun parseModelVersion(modelId: String): ModelVersion? {
        val normalized = modelId.lowercase()
            .replace('.', '-')
            .replace('_', '-')
        val tokens = normalized.split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }
        val familyIndex = tokens.indexOfFirst { it in families }
        if (familyIndex < 0) return null
        val family = tokens[familyIndex]

        fun isVersionNumber(token: String) = token.length <= 2 && token.all { it.isDigit() }

        // 官方/Bedrock 风格：claude-opus-4-5-20251101
        val after = mutableListOf<String>()
        var afterIndex = familyIndex + 1
        while (afterIndex < tokens.size && isVersionNumber(tokens[afterIndex])) {
            after.add(tokens[afterIndex])
            afterIndex++
        }

        // Claude 3.x 风格：claude-3-5-sonnet-20241022
        val before = mutableListOf<String>()
        var beforeIndex = familyIndex - 1
        while (beforeIndex >= 0 && isVersionNumber(tokens[beforeIndex])) {
            before.add(0, tokens[beforeIndex])
            beforeIndex--
        }

        val versionTokens = after.ifEmpty { before }
        if (versionTokens.isEmpty()) {
            // Mythos Preview 等没有版本号的新系列，按始终开启 adaptive 处理
            return if (family == "fable" || family == "mythos") {
                ModelVersion(family = family, major = 5, minor = 0)
            } else {
                null
            }
        }
        val major = versionTokens[0].toIntOrNull() ?: return null
        val minor = versionTokens.getOrNull(1)?.toIntOrNull() ?: 0
        return ModelVersion(family = family, major = major, minor = minor)
    }

    fun capabilities(modelId: String): ClaudeThinkingCapabilities {
        val version = parseModelVersion(modelId)
            // 解析不了的自定义别名保持旧行为（adaptive），避免把可用模型改坏
            ?: return ClaudeThinkingCapabilities(
                support = ClaudeThinkingSupport.ADAPTIVE,
                supportsXhighEffort = true,
            )

        if (version.family == "fable" || version.family == "mythos") {
            return ClaudeThinkingCapabilities(
                support = ClaudeThinkingSupport.ADAPTIVE_ALWAYS_ON,
                supportsXhighEffort = true,
            )
        }

        // Claude 4.5 及更早只能使用手动 extended thinking
        if (version.major < 4 || (version.major == 4 && version.minor <= 5)) {
            return ClaudeThinkingCapabilities(
                support = ClaudeThinkingSupport.MANUAL_EXTENDED,
                supportsXhighEffort = false,
            )
        }

        val supportsXhigh = version.major > 4 || version.minor >= 7
        val alwaysOn = version.major >= 6 ||
            (version.major == 5 &&
                (version.family == "opus" || version.family == "sonnet") &&
                version.minor >= 5)

        return ClaudeThinkingCapabilities(
            support = if (alwaysOn) {
                ClaudeThinkingSupport.ADAPTIVE_ALWAYS_ON
            } else {
                ClaudeThinkingSupport.ADAPTIVE
            },
            supportsXhighEffort = supportsXhigh,
        )
    }

    fun buildPayload(
        modelId: String,
        reasoningLevel: ReasoningLevel,
        maxTokens: Int,
    ): ClaudeThinkingPayload {
        val capabilities = capabilities(modelId)
        return when (capabilities.support) {
            ClaudeThinkingSupport.MANUAL_EXTENDED -> buildExtendedPayload(reasoningLevel, maxTokens)
            ClaudeThinkingSupport.ADAPTIVE -> buildAdaptivePayload(
                capabilities = capabilities,
                reasoningLevel = reasoningLevel,
                allowDisabled = true,
            )
            ClaudeThinkingSupport.ADAPTIVE_ALWAYS_ON -> buildAdaptivePayload(
                capabilities = capabilities,
                reasoningLevel = reasoningLevel,
                allowDisabled = false,
            )
        }
    }

    private fun buildExtendedPayload(
        reasoningLevel: ReasoningLevel,
        maxTokens: Int,
    ): ClaudeThinkingPayload {
        if (reasoningLevel == ReasoningLevel.OFF) {
            return ClaudeThinkingPayload(
                thinking = buildJsonObject { put("type", "disabled") },
                outputConfig = null,
            )
        }
        if (maxTokens <= MIN_EXTENDED_BUDGET_TOKENS) {
            // budget_tokens 必须 >=1024 且小于 max_tokens，放不下时只能关闭思考
            return ClaudeThinkingPayload(
                thinking = buildJsonObject { put("type", "disabled") },
                outputConfig = null,
            )
        }
        val desiredBudget = if (reasoningLevel == ReasoningLevel.AUTO) {
            DEFAULT_EXTENDED_BUDGET_TOKENS
        } else {
            reasoningLevel.budgetTokens
        }
        val budget = desiredBudget.coerceIn(MIN_EXTENDED_BUDGET_TOKENS, maxTokens - 1)
        return ClaudeThinkingPayload(
            thinking = buildJsonObject {
                put("type", "enabled")
                put("budget_tokens", budget)
            },
            outputConfig = null,
        )
    }

    private fun buildAdaptivePayload(
        capabilities: ClaudeThinkingCapabilities,
        reasoningLevel: ReasoningLevel,
        allowDisabled: Boolean,
    ): ClaudeThinkingPayload {
        if (reasoningLevel == ReasoningLevel.OFF) {
            if (allowDisabled) {
                return ClaudeThinkingPayload(
                    thinking = buildJsonObject { put("type", "disabled") },
                    outputConfig = null,
                )
            }
            // 无法关闭思考的模型（如 Opus 5.5/Sonnet 5.5）用允许的最低档：adaptive + low
            return ClaudeThinkingPayload(
                thinking = adaptiveThinking(),
                outputConfig = effortConfig("low"),
            )
        }

        if (reasoningLevel == ReasoningLevel.AUTO) {
            return ClaudeThinkingPayload(
                thinking = adaptiveThinking(),
                outputConfig = null,
            )
        }

        val effort = if (reasoningLevel == ReasoningLevel.XHIGH && !capabilities.supportsXhighEffort) {
            // Claude 4.6 / Sonnet 4.6 不支持 xhigh，降到它支持的 high
            ReasoningLevel.HIGH.effort
        } else {
            reasoningLevel.effort
        }
        return ClaudeThinkingPayload(
            thinking = adaptiveThinking(),
            outputConfig = effortConfig(effort),
        )
    }

    private fun adaptiveThinking() = buildJsonObject {
        put("type", "adaptive")
        put("display", "summarized")
    }

    private fun effortConfig(effort: String) = buildJsonObject {
        put("effort", effort)
    }
}