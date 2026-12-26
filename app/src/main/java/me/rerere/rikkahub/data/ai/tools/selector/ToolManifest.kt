package me.rerere.rikkahub.data.ai.tools.selector

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

data class ManifestGroup(
    val key: String,
    val label: String,
    val tools: List<String>,
)

/**
 * R38.6 ①：普通路由轮随请求注入的“可用未注入”工具清单（无 schema）。
 * [tokenEst] 是清单文本 + request_tools 定义的总常驻开销，单独记账，不混进注入 schema 成本。
 */
data class ToolManifest(
    val injected: Boolean = false,
    val toolCount: Int = 0,
    val groups: List<ManifestGroup> = emptyList(),
    val text: String = "",
    val chars: Int = 0,
    val promptTokenEst: Int = 0,
    val requestToolsTokenEst: Int = 0,
    val tokenEst: Int = 0,
    val estimatorVersion: String = ToolRouterCost.VERSION,
) {
    companion object {
        val EMPTY = ToolManifest()
    }
}

object ToolManifestBuilder {
    fun build(
        mode: ToolInjectionMode,
        availableSpecs: List<ToolRoutingSpec>,
        selectedNames: Collection<String>,
    ): ToolManifest {
        // 只有普通路由轮需要清单：over_k / full_escape 要么点名 server、要么本就全量，避免重复成本。
        if (mode != ToolInjectionMode.ROUTER) return ToolManifest.EMPTY
        val selected = selectedNames.toSet()
        val remaining = availableSpecs
            .asSequence()
            .filter { it.name != RequestToolsProtocol.NAME && it.name !in selected }
            .distinctBy { it.name }
            .sortedBy { it.name }
            .toList()
        if (remaining.isEmpty()) return ToolManifest.EMPTY

        val grouped = linkedMapOf<String, Pair<String, MutableList<String>>>()
        for (spec in remaining) {
            val key: String
            val label: String
            if (spec.isMcp) {
                val server = spec.serverName ?: "mcp"
                key = "server:$server"
                label = "server:$server"
            } else {
                key = "domain:${spec.domain}"
                label = spec.domain
            }
            grouped.getOrPut(key) { label to mutableListOf() }.second += spec.name
        }
        val groups = grouped.entries
            .sortedBy { it.key }
            .map { (key, value) -> ManifestGroup(key, value.first, value.second.distinct().sorted()) }

        val text = buildString {
            appendLine("【可用未注入工具清单】以下工具当前可用但未注入（只列名字，无 schema），共 ${remaining.size} 个：")
            groups.forEach { group ->
                appendLine("- ${group.label}: ${group.tools.joinToString(", ")}")
            }
            append("需要时先调用 ${RequestToolsProtocol.NAME}，参数 tools=[精确工具名]、servers=[MCP server 名] 或 domains=[域/分组名]；补入后本轮即可直接调用。")
        }
        val promptTokens = ToolRouterCost.estimateTokens(text)
        val requestToolsTokens = RequestToolsProtocol.definitionTokenEst()
        return ToolManifest(
            injected = true,
            toolCount = remaining.size,
            groups = groups,
            text = text,
            chars = text.length,
            promptTokenEst = promptTokens,
            requestToolsTokenEst = requestToolsTokens,
            tokenEst = promptTokens + requestToolsTokens,
            estimatorVersion = ToolRouterCost.VERSION,
        )
    }
}

data class ToolRequest(
    val tools: List<String> = emptyList(),
    val servers: List<String> = emptyList(),
    val domains: List<String> = emptyList(),
) {
    val isEmpty: Boolean get() = tools.isEmpty() && servers.isEmpty() && domains.isEmpty()
}

/**
 * R38.6 最小点菜协议：模型看到清单后，通过 request_tools 请求补入本轮工具。
 * 只接受 tools（精确工具名）/ servers（MCP server 名）/ domains（内置域或 server 名）。
 */
object RequestToolsProtocol {
    const val NAME = "request_tools"
    const val DESCRIPTION =
        "Request additional available tools that are listed in the available-but-not-injected manifest. " +
            "Provide exact tool names in tools, MCP server names in servers, or route domains/groups in domains. " +
            "Requested tool schemas are added to the current turn immediately; then call them to continue the task."
    const val PARAMETERS_HINT =
        """{"type":"object","properties":{"tools":{"type":"array","items":{"type":"string"},"description":"Exact tool names from the manifest"},"servers":{"type":"array","items":{"type":"string"},"description":"MCP server names; adds all tools of each server"},"domains":{"type":"array","items":{"type":"string"},"description":"Route domains or group names from the manifest"}}}"""

    fun definitionTokenEst(): Int =
        ToolRouterCost.estimateTokens(NAME + "\n" + DESCRIPTION + "\n" + PARAMETERS_HINT)

    fun parse(args: JsonElement): ToolRequest {
        val obj = args as? JsonObject ?: return ToolRequest()
        return ToolRequest(
            tools = obj.stringList("tools"),
            servers = obj.stringList("servers"),
            domains = obj.stringList("domains"),
        )
    }

    fun resolveNames(
        request: ToolRequest,
        availableSpecs: List<ToolRoutingSpec>,
        alreadyInjected: Set<String>,
    ): List<String> {
        val byName = availableSpecs.associateBy { it.name }
        val byLowerName = availableSpecs.associateBy { it.name.lowercase() }
        val matched = linkedSetOf<String>()
        request.tools.forEach { raw ->
            val name = raw.trim()
            if (name.isEmpty()) return@forEach
            val spec = byName[name] ?: byLowerName[name.lowercase()]
            if (spec != null) matched += spec.name
        }
        request.servers.forEach { raw ->
            val server = raw.trim().removePrefix("server:").removePrefix("mcp:")
            if (server.isEmpty()) return@forEach
            availableSpecs.forEach { spec ->
                if (spec.isMcp && spec.serverName?.equals(server, ignoreCase = true) == true) {
                    matched += spec.name
                }
            }
        }
        request.domains.forEach { raw ->
            val token = raw.trim()
            if (token.isEmpty()) return@forEach
            availableSpecs.forEach { spec ->
                val matchesDomain = spec.domain.equals(token, ignoreCase = true) ||
                    (spec.isMcp && spec.serverName?.equals(token, ignoreCase = true) == true) ||
                    "domain:${spec.domain}".equals(token, ignoreCase = true) ||
                    (spec.isMcp && "server:${spec.serverName}".equals(token, ignoreCase = true))
                if (matchesDomain) matched += spec.name
            }
        }
        return matched
            .filter { it !in alreadyInjected && it != NAME }
            .sorted()
    }

    private fun JsonObject.stringList(key: String): List<String> {
        val array = this[key] as? JsonArray ?: return emptyList()
        return array.mapNotNull { element ->
            val primitive = element as? JsonPrimitive ?: return@mapNotNull null
            if (!primitive.isString) return@mapNotNull null
            primitive.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        }.distinct()
    }
}

/**
 * R38.6 ④：空路由任务词兜底。只在普通路由除 core 外一个工具都没选中时调用。
 * 命中来源分成任务动词 / 附件 / URL，事件里单列，便于区分真实任务与随口闲聊。
 */
object TaskFallbackDetector {
    private val TASK_VERBS = listOf(
        // 中文：优先多字动词，避免“写诗/看图”这类普通聊天误触发
        "整理", "备份", "归档", "汇总", "总结", "生成", "创建", "新建", "写入", "保存",
        "导出", "导入", "转换", "格式化", "搜索", "查找", "下载", "上传", "安装", "配置",
        "修改", "编辑", "删除", "清理", "移动", "复制", "重命名", "压缩", "解压", "发送",
        "安排", "记录", "翻译", "提取", "分析", "统计", "检查", "扫描", "同步", "合并",
        "拆分", "批量", "写文件", "建文件", "建个文件", "写个文件", "处理文件", "做个表格",
        "写个脚本", "跑个脚本", "执行命令", "定时",
        // English
        "organize", "backup", "archive", "summarize", "create file", "write file", "save",
        "export", "import", "convert", "format", "search", "find file", "download", "upload",
        "install", "configure", "modify", "edit file", "delete", "clean up", "move file",
        "copy file", "rename", "compress", "extract", "send", "schedule", "record",
        "translate", "analyze", "statistics", "check", "scan", "sync", "merge", "split",
    )
    private val URL_REGEX = Regex("https?://\\S+", RegexOption.IGNORE_CASE)

    fun detect(userText: String, attachments: Set<AttachmentKind>): List<String> {
        val sources = mutableListOf<String>()
        val lower = userText.lowercase()
        if (TASK_VERBS.any { lower.contains(it.lowercase()) }) sources += "task_verb"
        if (attachments.isNotEmpty()) sources += "attachment"
        if (URL_REGEX.containsMatchIn(userText)) sources += "url"
        return sources
    }
}