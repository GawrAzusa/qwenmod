package me.rerere.rikkahub.data.ai.tools.selector

/** R38：一次工具选择的结果模式，同时用于埋点与统计分面板。 */
enum class ToolInjectionMode {
    ROUTER,
    OVER_K,
    FULL_ESCAPE,
}

enum class FullEscapeReason(val wireName: String) {
    MANUAL_ALL("manual_all"),
    SELF_HEAL("self_heal"),
    ESCALATION("escalation"),
    TASK_FALLBACK("task_fallback"),
}

enum class ToolSelectionSource {
    CORE,
    FORCED,
    SKILL,
    STICKY,
    INTENT_PACKAGE,
    KEYWORD,
    FAMILY,
    MCP_FALLBACK,
    SERVER_OVERRIDE,
    FULL_ESCAPE,
}

enum class RouterMissKind {
    /** 模型调用了存在且可用、但本轮未注入的工具。 */
    MISSING_INJECTED_TOOL,
    /** 模型调用了本轮不可用的工具（权限/工作区/虚拟屏/未连接等）。 */
    UNAVAILABLE_TOOL,
    /** 模型编造了根本不存在的工具名。 */
    HALLUCINATED_TOOL,
    /** 工具存在且已注入，但参数/schema 错误；不计入连续 miss。 */
    INVALID_PARAMS,
    /** 模型明确说无法访问工具/没有工具。 */
    NO_TOOL_TEXT,
}

enum class AttachmentKind {
    IMAGE,
    DOCUMENT,
    AUDIO,
}

/** 关键词规则：组合词/专有词权重高于宽泛词。 */
data class ToolKeyword(
    val text: String,
    val weight: Int = 1,
) {
    init {
        require(text.length >= 2) { "Tool keyword must contain at least 2 characters: $text" }
    }
}

/**
 * 工具的静态路由元数据。它和 [me.rerere.ai.core.Tool] 分离，避免改 core 的工具结构；
 * 运行时仍然只把真正可用的工具放进候选池。
 */
data class ToolRoutingSpec(
    val name: String,
    val domain: String,
    val quotaGroup: String = domain,
    val keywords: List<ToolKeyword> = emptyList(),
    val negativeKeywords: List<String> = emptyList(),
    val tags: Set<String> = emptySet(),
    val core: Boolean = false,
    val isMcp: Boolean = false,
    val serverName: String? = null,
    val subDomain: String? = null,
    /** MCP 没有可命中关键词时只用于填空位，不抢占关键词候选。 */
    val zeroCandidateFallback: Boolean = false,
)

data class ToolSelectionInput(
    val userMessageId: String,
    val userText: String,
    val attachments: Set<AttachmentKind> = emptySet(),
    val availableSpecs: List<ToolRoutingSpec>,
    val skillToolNames: Set<String> = emptySet(),
    /** 最近一次实际调用工具的集合，按最近使用倒序；最多取 8 个。 */
    val stickyToolNames: List<String> = emptyList(),
    /** 审批恢复时必须保留的工具名（当前助手消息里的工具调用）。 */
    val forcedToolNames: Set<String> = emptySet(),
    /** `/tools all` 或 `/tools <server>` 的本地命令。 */
    val explicitCommand: ExplicitToolCommand? = null,
    /** 自动升档期间选择全量工具。 */
    val escalationActive: Boolean = false,
    /** 已由外层决定的逃生原因（如自愈重试）。 */
    val fullEscapeReason: FullEscapeReason? = null,
    /** 可用 MCP server 名称（用于 @server / 独立 token 点名）。 */
    val mcpServerNames: Set<String> = emptySet(),
    /** 当前助手启用的技能名，用于用户点名技能时保留 use_skill。 */
    val enabledSkillNames: Set<String> = emptySet(),
)

data class ToolSelectionResult(
    val selectedNames: List<String>,
    val mode: ToolInjectionMode,
    val fullEscapeReason: FullEscapeReason? = null,
    /** 本轮命中的本地显式命令（用于埋点归因）。 */
    val explicitCommand: ExplicitToolCommand? = null,
    val overK: Boolean = false,
    val selectedBySource: Map<ToolSelectionSource, List<String>> = emptyMap(),
    val matchedKeywords: Map<String, List<String>> = emptyMap(),
    val scores: Map<String, Int> = emptyMap(),
    val truncatedByDomain: List<String> = emptyList(),
    val truncatedByK: List<String> = emptyList(),
    /** 被域配额或 K 截断的工具所属配额域，用于“截断涉及 ≥2 域”升档触发。 */
    val truncatedDomains: Set<String> = emptySet(),
    val namedServers: Set<String> = emptySet(),
    val noKeywordTools: List<String> = emptyList(),
    /** 命中工作流工具族并整族注入的域（workspace / memory / calendar）。 */
    val expandedFamilies: Set<String> = emptySet(),
    /** R38.6 ④：task_fallback 的触发来源（task_verb / attachment / url）。 */
    val fallbackSources: List<String> = emptyList(),
    /** R38.7.1 ③：本轮命中的意图工具包（file_organize / schedule / research）。 */
    val matchedIntentPackages: List<String> = emptyList(),
)

sealed interface ExplicitToolCommand {
    data object All : ExplicitToolCommand

    data class Server(val name: String) : ExplicitToolCommand
}

data class ParsedToolCommand(
    val command: ExplicitToolCommand,
    /** 去掉 `/tools ...` 前缀后剩余的用户文本。 */
    val remainder: String,
)

object ToolCommandParser {
    private val toolsPrefix = Regex("^\\s*/tools(?:\\s+(all|[A-Za-z0-9_-]+))?(?:\\s+|$)", RegexOption.IGNORE_CASE)

    /**
     * 解析消息开头的 `/tools all` 或 `/tools <server>`。
     * 只有整条消息是命令、或命令后紧跟空白再接正文时才认，避免误伤普通路径文本。
     */
    fun parse(content: String): ParsedToolCommand? {
        val match = toolsPrefix.find(content) ?: return null
        val target = match.groupValues[1].ifBlank { "all" }
        val command = if (target.equals("all", ignoreCase = true)) {
            ExplicitToolCommand.All
        } else {
            ExplicitToolCommand.Server(target.lowercase())
        }
        return ParsedToolCommand(
            command = command,
            remainder = content.substring(match.range.last + 1).trim(),
        )
    }

    /** `/tools <server>` 没有 server 名时由调用方用可用 server 列表兜底报错。 */
    fun parseCommandOnly(content: String): ExplicitToolCommand? = parse(content)?.command
}

/**
 * 工具名是否属于 server：英文按独立 token/词边界（`also`/`sorry` 不算 `so`，`pixel` 不算 `pix`），
 * 中文名按子串判断。`@server` 也会识别。
 */
object ServerNameMatcher {
    fun mentionedServers(text: String, serverNames: Set<String>): Set<String> {
        if (text.isBlank() || serverNames.isEmpty()) return emptySet()
        val lower = text.lowercase()
        return serverNames.filterTo(linkedSetOf()) { server ->
            val normalized = server.lowercase()
            if (normalized.any { it.code > 127 }) {
                lower.contains(normalized)
            } else {
                mentionTokenRegex(normalized).containsMatchIn(text)
            }
        }
    }

    fun mentionedByAtSign(text: String, serverNames: Set<String>): Set<String> {
        val lower = text.lowercase()
        return serverNames.filterTo(linkedSetOf()) { server ->
            val normalized = server.lowercase()
            val pattern = if (normalized.any { it.code > 127 }) {
                "@${Regex.escape(normalized)}"
            } else {
                "(?<![A-Za-z0-9_])@$normalized(?![A-Za-z0-9_])"
            }
            Regex(pattern, RegexOption.IGNORE_CASE).containsMatchIn(lower)
        }
    }

    private fun mentionTokenRegex(server: String): Regex =
        Regex("(?<![A-Za-z0-9_])${Regex.escape(server)}(?![A-Za-z0-9_])", RegexOption.IGNORE_CASE)
}