package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.selector.RequestToolsProtocol
import me.rerere.rikkahub.data.ai.tools.selector.ToolRequest
import me.rerere.rikkahub.data.ai.tools.selector.ToolRoutingSpec

/**
 * R38.6 ① 最小点菜入口：清单里只有名字，模型需要时调用本工具补入 schema，从下一次请求开始可用
 * 补入的工具整轮有效，下一轮由路由决定要不要沿用
 */
fun createRequestToolsTool(
    availableSpecs: List<ToolRoutingSpec>,
    allToolsByName: Map<String, Tool>,
    activeToolNames: () -> Set<String>,
    onAdded: (List<Tool>) -> Unit,
    onRequested: (ToolRequest, List<String>, List<String>) -> Unit,
): Tool = Tool(
    name = RequestToolsProtocol.NAME,
    description = RequestToolsProtocol.DESCRIPTION,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("tools", buildJsonObject {
                    put("type", "array")
                    put("description", "Exact tool names from the available-but-not-injected manifest")
                    put("items", buildJsonObject { put("type", "string") })
                })
                put("servers", buildJsonObject {
                    put("type", "array")
                    put("description", "MCP server names; adds all tools of each server")
                    put("items", buildJsonObject { put("type", "string") })
                })
                put("domains", buildJsonObject {
                    put("type", "array")
                    put("description", "Route domains or group names from the manifest")
                    put("items", buildJsonObject { put("type", "string") })
                })
            }
        )
    },
    execute = { args ->
        val request = RequestToolsProtocol.parse(args)
        if (request.isEmpty) {
            return@Tool listOf(
                UIMessagePart.Text("request_tools 需要至少提供 tools、servers、domains 之一；请从可用未注入工具清单中选取。")
            )
        }
        val already = activeToolNames()
        val resolvedNames = RequestToolsProtocol.resolveNames(request, availableSpecs, already)
        val addedTools = resolvedNames.mapNotNull { allToolsByName[it] }
        val addedNames = addedTools.map { it.name }
        val addedLower = addedNames.map { it.lowercase() }.toSet()
        val requestedToolTokens = request.tools.map { it.trim() }.filter { it.isNotEmpty() }
        val skipped = requestedToolTokens.filter { token ->
            val specName = availableSpecs.firstOrNull { it.name.equals(token, ignoreCase = true) }?.name
            if (specName == null) {
                true
            } else {
                specName !in addedNames && specName.lowercase() !in addedLower
            }
        }.distinct()
        if (addedTools.isNotEmpty()) onAdded(addedTools)
        onRequested(request, addedNames, skipped)
        val text = buildString {
            if (addedNames.isEmpty()) {
                append("未补入任何工具：请求的工具可能已在本轮注入、名称不匹配或属于不可用工具。")
                if (skipped.isNotEmpty()) append(" 未识别的工具名：${skipped.joinToString(", ")}。")
                append(" 请从清单中复制精确名字，或改用 servers / domains。")
            } else {
                append("已补入本轮工具：${addedNames.joinToString(", ")}。现在可以直接调用它们继续任务。")
                if (skipped.isNotEmpty()) append(" 未识别：${skipped.joinToString(", ")}。")
            }
        }
        listOf(UIMessagePart.Text(text))
    }
)