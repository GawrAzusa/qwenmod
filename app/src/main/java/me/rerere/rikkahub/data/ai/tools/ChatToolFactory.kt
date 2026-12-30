package me.rerere.rikkahub.data.ai.tools

import android.content.Context
import android.util.Log
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.assistant.TOOL_PREVIEW_SHA256
import me.rerere.rikkahub.assistant.ToolOutcome
import me.rerere.rikkahub.assistant.canonical
import me.rerere.rikkahub.assistant.previewBinding
import me.rerere.rikkahub.assistant.toolOutcome
import me.rerere.rikkahub.data.ai.ContextOffloadPolicy
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.tools.local.LocalTools
import me.rerere.rikkahub.data.ai.tools.local.SYSTEM_ALARM_RECEIPT
import me.rerere.rikkahub.data.ai.tools.local.SentSystemAlarms
import me.rerere.rikkahub.data.ai.tools.local.SystemAlarmReceipt
import me.rerere.rikkahub.data.ai.tools.selector.BuiltInToolRouting
import me.rerere.rikkahub.data.ai.tools.selector.ConversationRoutingSnapshot
import me.rerere.rikkahub.data.ai.tools.selector.FullEscapeReason
import me.rerere.rikkahub.data.ai.tools.selector.McpToolRouting
import me.rerere.rikkahub.data.ai.tools.selector.SkillToolMapping
import me.rerere.rikkahub.data.ai.tools.selector.ToolFallbackCost
import me.rerere.rikkahub.data.ai.tools.selector.ToolInjectionMode
import me.rerere.rikkahub.data.ai.tools.selector.ToolManifestBuilder
import me.rerere.rikkahub.data.ai.tools.selector.ToolRouterCost
import me.rerere.rikkahub.data.ai.tools.selector.ToolRouterLogger
import me.rerere.rikkahub.data.ai.tools.selector.ToolRoutingSpec
import me.rerere.rikkahub.data.ai.tools.selector.ToolsJsonBaseline
import me.rerere.rikkahub.data.ai.tools.selector.ToolSelectionEngine
import me.rerere.rikkahub.data.ai.tools.selector.ToolSelectionInput
import me.rerere.rikkahub.data.ai.tools.selector.ToolSelectionResult
import me.rerere.rikkahub.data.ai.tools.selector.ToolSelectionSessionState
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.repository.memoryId
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.service.BackgroundShellManager
import me.rerere.workspace.WorkspaceShellStatus
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlin.uuid.Uuid

private const val TAG = "ChatToolFactory"
private const val MAX_TOOL_OUTPUT_CHARS = 32 * 1024
private const val TOOL_OUTPUT_PREVIEW_CHARS = 4 * 1024

// 搜索结果的体积由用户设置的结果数决定，且结果列表 UI 与引用跳转都依赖完整的 JSON 结构，不参与截断
private val TOOLS_WITHOUT_OUTPUT_TRUNCATION = setOf("search_web")

internal fun shouldUseExternalWebSearch(assistant: Assistant, model: Model): Boolean {
    return assistant.enableWebSearch && BuiltInTools.Search !in model.tools
}

class InvalidMcpServerNamesException(val names: List<String>) :
    IllegalStateException("Invalid MCP server names: ${names.joinToString(", ")}")

/** R38：一次工具创建的完整结果，供请求上下文与自愈重试使用。 */
data class ToolCreationResult(
    val allAvailableTools: List<Tool>,
    val availableSpecs: List<ToolRoutingSpec>,
    val unavailableNames: Set<String>,
    val selection: ToolSelectionResult,
    val snapshot: ConversationRoutingSnapshot,
)

/** Creates the complete tool set for one generation run, including approval resumption. */
class ChatToolFactory(
    private val context: Context,
    private val memoryRepository: MemoryRepository,
    private val conversationRepository: ConversationRepository,
    private val localTools: LocalTools,
    private val mcpManager: McpManager,
    private val skillManager: SkillManager,
    private val workspaceRepository: WorkspaceRepository,
    private val backgroundShellManager: BackgroundShellManager,
    private val toolSelectionState: ToolSelectionSessionState,
    private val toolRouterLogger: ToolRouterLogger,
) {
    private data class PhysicalTool(
        val tool: Tool,
        val spec: ToolRoutingSpec,
    )

    /**
     * R38：先盘点当前真正可用的全部工具，再交给 ToolSelector 选择本轮注入子集。
     */
    suspend fun createToolsWithRouting(
        settings: Settings,
        assistant: Assistant,
        model: Model,
        conversationId: Uuid,
        workspaceCwd: String? = null,
        snapshot: ConversationRoutingSnapshot? = null,
    ): ToolCreationResult {
        val workspaceIdStr = assistant.workspaceId?.toString()
        val workspaceTools =
            createWorkspaceToolsIfReady(workspaceIdStr, workspaceCwd, conversationId)
        val allSkills = if (assistant.enabledSkills.isNotEmpty()) skillManager.listSkills() else emptyList()
        val skillWorkspaceBridge = if (workspaceTools.isNotEmpty() && !workspaceIdStr.isNullOrBlank()) {
            workspaceRepository.layout(workspaceIdStr)?.let { wsLayout ->
                LocalSkillWorkspaceBridge(
                    workspaceVisibleSkillsRoot = "${wsLayout.workspaceDir.trimEnd('/')}/.skills",
                    workspaceHostRootProvider = { workspaceRepository.localFilesDir(workspaceIdStr) },
                )
            }
        } else {
            null
        }
        val builtinTools = buildList {
            if (assistant.enableMemory) {
                addAll(buildMemoryTools(memoryRepository, assistant.memoryId))
            }
            if (shouldUseExternalWebSearch(assistant, model)) {
                addAll(createSearchTools(settings))
            }
            addAll(localTools.getTools(assistant.localTools, conversationId, assistant.id.toString()))
            if (assistant.enableRecentChatsReference) {
                addAll(createConversationTools(conversationRepository, assistant.id))
            }
            addAll(workspaceTools)
            if (assistant.enabledSkills.isNotEmpty()) {
                addAll(
                    createSkillTools(
                        enabledSkills = assistant.enabledSkills,
                        allSkills = allSkills,
                        skillWorkspaceBridge = skillWorkspaceBridge,
                    )
                )
            }
        }

        val physical = mutableListOf<PhysicalTool>()
        builtinTools.forEach { tool ->
            val spec = BuiltInToolRouting.specByName[tool.name] ?: fallbackSpec(tool)
            physical += PhysicalTool(tool, spec)
        }

        // 断开的 MCP 服务器在后台重连，这里最多短暂等待，没连上就先不带它的工具
        mcpManager.recoverDisconnectedServers(assistant)
        val unavailableNames = mutableSetOf<String>()
        // R38.2 #5：已连接的 server 只返回当前运行时发现且启用的工具；
        // 断连 server 的已知工具名只进入 unavailable 集合，不进入候选池。
        unavailableNames += mcpManager.getUnavailableToolNames(assistant)
        val mcpTools = mcpManager.getAllAvailableTools(assistant)
        val invalidNames = mcpTools
            .map { it.second }
            .distinct()
            .filter { name -> name.isEmpty() || !name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' } }
        if (invalidNames.isNotEmpty()) {
            throw InvalidMcpServerNamesException(invalidNames)
        }
        val connectedMcpServers = linkedSetOf<String>()
        mcpTools.forEach { (serverId, serverName, tool) ->
            val fullName = McpToolRouting.fullToolName(serverName, tool.name)
            if (!mcpManager.isServerConnected(serverId)) {
                // 未连接 MCP 不进入候选池，但记入 unavailable_tool 判断集合。
                unavailableNames += fullName
                return@forEach
            }
            connectedMcpServers += serverName
            physical += PhysicalTool(
                tool = Tool(
                    name = fullName,
                    description = tool.description ?: "",
                    parameters = { tool.inputSchema },
                    needsApproval = { tool.needsApproval },
                    execute = { mcpManager.callTool(serverId, tool.name, it.jsonObject) },
                ),
                spec = McpToolRouting.createSpec(serverName, tool.name, tool.description),
            )
        }

        // 过长的输出存成文件让模型用 shell 按需读取；没有 shell 时模型读不到文件，只能原样返回。
        // 文件放在本机, 只有本地 Rootfs 挂载了 /tool_outputs, 远程工作区同样读不到
        val canReadToolOutputs = workspaceTools.isNotEmpty() &&
            assistant.workspaceId?.let { workspaceRepository.getById(it.toString()) }?.capabilities()?.rootfs == true
        val finalPhysical = if (canReadToolOutputs) {
            physical.map { it.copy(tool = it.tool.withOutputTruncation(context)) }
        } else {
            physical
        }

        val availableNames = finalPhysical.map { it.spec.name }.toSet()
        // 助手关闭 / 权限不足 / workspace 未就绪 / 虚拟屏不可用等内置工具也归入 unavailable_tool。
        unavailableNames += BuiltInToolRouting.specByName.keys.filter { it !in availableNames }
        unavailableNames += finalPhysical.filter { it.spec.isMcp }.map { it.spec.name }.filter { it !in availableNames }

        val routeSnapshot = snapshot ?: ConversationRoutingSnapshot(
            userMessageId = "adhoc-${conversationId}",
            userText = "",
            attachments = emptySet(),
            stickyToolNames = emptyList(),
            usedToolNames = emptySet(),
            forcedToolNames = emptySet(),
            enabledSkillNames = assistant.enabledSkills,
        )
        // R38.7：技能→工具映射收尾：校验声明名是否存在于可用/不可用池，无声明技能显式记无映射。
        val declaredBySkill = allSkills
            .filter { it.name in assistant.enabledSkills }
            .associate { it.name to it.allowedTools }
        val skillMapping = SkillToolMapping.resolve(
            enabledSkills = assistant.enabledSkills,
            declaredBySkill = declaredBySkill,
            availableNames = availableNames,
            unavailableNames = unavailableNames,
        )
        val selection = toolSelectionState.select(
            conversationId = conversationId.toString(),
            input = ToolSelectionInput(
                userMessageId = routeSnapshot.userMessageId,
                userText = routeSnapshot.userText,
                attachments = routeSnapshot.attachments,
                availableSpecs = finalPhysical.map { it.spec },
                skillToolNames = skillMapping.resolvedToolNames,
                stickyToolNames = routeSnapshot.stickyToolNames,
                usedToolNames = routeSnapshot.usedToolNames,
                forcedToolNames = routeSnapshot.forcedToolNames,
                mcpServerNames = connectedMcpServers,
                enabledSkillNames = routeSnapshot.enabledSkillNames,
            ),
            k = ToolSelectionEngine.DEFAULT_K,
            domainQuota = ToolSelectionEngine.DEFAULT_DOMAIN_QUOTA,
        )
        // R38.6 ①：普通路由轮注入可用未注入工具名清单；成本单独记账，不计入 schema 注入成本。
        val manifest = ToolManifestBuilder.build(
            mode = selection.mode,
            availableSpecs = finalPhysical.map { it.spec },
            selectedNames = selection.selectedNames,
        )
        val toolMetricsByName = finalPhysical.associate { it.spec.name to ToolRouterCost.measureTool(it.tool) }
        val toolMetrics = finalPhysical.map { toolMetricsByName.getValue(it.spec.name) }
        val schemaTokens = toolMetricsByName.mapValues { it.value.definitionTokens }
        val toolsJsonBaselineChars = ToolsJsonBaseline.estimateAll(toolMetrics)
        val injectedSchemaTokens = selection.selectedNames.sumOf { schemaTokens[it] ?: 0 }
        val fullBaselineTokens = finalPhysical.sumOf { schemaTokens[it.spec.name] ?: 0 }
        var fallbackExtraTokens: Int? = null
        var fallbackBaselineTokens: Int? = null
        if (selection.fullEscapeReason == FullEscapeReason.TASK_FALLBACK) {
            // 对照基准＝同轮 router 只注入 core ＋ 清单照常注入；fallback 增量只算多出来的 schema 成本。
            val coreNames = finalPhysical.map { it.spec }.filter { it.core }.map { it.name }.toSet()
            val coreTokens = coreNames.sumOf { schemaTokens[it] ?: 0 }
            val counterfactualManifest = ToolManifestBuilder.build(
                mode = ToolInjectionMode.ROUTER,
                availableSpecs = finalPhysical.map { it.spec },
                selectedNames = coreNames,
            )
            val baseline = ToolFallbackCost.routerWithManifestBaseline(coreTokens, counterfactualManifest)
            fallbackBaselineTokens = baseline
            fallbackExtraTokens = ToolFallbackCost.extraTokens(fullBaselineTokens, baseline)
        }
        toolRouterLogger.logSelection(
            conversationId = conversationId.toString(),
            snapshot = routeSnapshot,
            result = selection,
            command = selection.explicitCommand,
            availableCount = finalPhysical.size,
            manifest = manifest,
            injectedSchemaTokens = injectedSchemaTokens,
            fullBaselineTokens = fullBaselineTokens,
            fullEscapeExtraTokens = fallbackExtraTokens,
            fallbackBaselineTokens = fallbackBaselineTokens,
            skillMapping = skillMapping,
            toolsJsonBaselineChars = toolsJsonBaselineChars,
        )
        Log.i(
            TAG,
            "R38 select: mode=${selection.mode} reason=${selection.fullEscapeReason} " +
                "selected=${selection.selectedNames.size}/${finalPhysical.size} " +
                "truncatedK=${selection.truncatedByK.size} " +
                "truncatedDomain=${selection.truncatedByDomain.size}",
        )
        return ToolCreationResult(
            allAvailableTools = finalPhysical.map { it.tool },
            availableSpecs = finalPhysical.map { it.spec },
            unavailableNames = unavailableNames,
            selection = selection,
            snapshot = routeSnapshot,
        )
    }

    private fun fallbackSpec(tool: Tool) = ToolRoutingSpec(
        name = tool.name,
        domain = "other",
        keywords = McpToolRouting.splitWords(tool.name)
            .filter { it.length >= 2 }
            .map { me.rerere.rikkahub.data.ai.tools.selector.ToolKeyword(it, 1) },
    )

    private suspend fun createWorkspaceToolsIfReady(
        workspaceId: String?,
        cwd: String?,
        conversationId: Uuid,
    ): List<Tool> {
        if (workspaceId.isNullOrBlank()) return emptyList()
        val workspace = workspaceRepository.getById(workspaceId) ?: return emptyList()
        if (workspace.shellStatus != WorkspaceShellStatus.READY.name) {
            Log.d(
                TAG,
                "createWorkspaceToolsIfReady: skip workspace tools, workspace=$workspaceId, status=${workspace.shellStatus}"
            )
            return emptyList()
        }
        return createWorkspaceTools(workspaceId, workspaceRepository, cwd, conversationId, backgroundShellManager)
    }
}

internal fun Tool.withOutputTruncation(context: Context): Tool {
    if (name in TOOLS_WITHOUT_OUTPUT_TRUNCATION) return this
    val original = execute
    return copy(execute = { args ->
        truncateOutput(context, name, args as? JsonObject, original(args), coroutineContext[SentSystemAlarms])
    })
}

internal fun toolPreviewMetadata(
    toolName: String,
    args: JsonObject?,
    output: List<UIMessagePart>,
    sentAlarms: SentSystemAlarms? = null,
    previewText: String? = null,
): JsonObject {
    val outcome = toolOutcome(toolName, args, output, sentAlarms)
    if (outcome !is ToolOutcome.Confirmed) return outcome.previewMetadata()
    if (args == null) return ToolOutcome.Unconfirmed.previewMetadata()
    val kind = previewText?.let { ContextOffloadPolicy.previewKind(toolName, it) }
    val metadata = outcome.previewMetadata().toMutableMap()
    val receipt = outcome.systemDispatch?.let { dispatch ->
        val receiptArgs = if (kind == null) args else args.canonical()
        if ("deduplicated" in dispatch) {
            sentAlarms?.captureDuplicate(receiptArgs, dispatch)
        } else {
            SystemAlarmReceipt.capture(receiptArgs, dispatch)
        } ?: return ToolOutcome.Unconfirmed.previewMetadata()
    }
    if (receipt != null) metadata[SYSTEM_ALARM_RECEIPT] = receipt
    if (kind != null) {
        val binding = previewBinding(kind, toolName, args, previewText, requireNotNull(outcome.clock), receipt)
        metadata[TOOL_PREVIEW_SHA256] = JsonPrimitive(binding)
    }
    return JsonObject(metadata)
}

private fun truncationHeader(totalChars: Int, fileName: String) = buildString {
    appendLine("[Tool output truncated: $totalChars characters total]")
    appendLine("Full output saved to: /tool_outputs/$fileName")
    appendLine("Use shell to read: `cat /tool_outputs/$fileName`")
    appendLine("Use shell to search: `grep \"pattern\" /tool_outputs/$fileName`")
    appendLine()
}

private val truncatedOutput = Regex(
    """^\[Tool output truncated: ([1-9][0-9]*) characters total]\nFull output saved to: /tool_outputs/""" +
        """([a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}\.txt)""",
)

internal fun isTruncatedToolOutput(text: String): Boolean {
    val (_, count, fileName) = truncatedOutput.find(text)?.groupValues ?: return false
    val total = count.toIntOrNull() ?: return false
    if (total <= MAX_TOOL_OUTPUT_CHARS) return false
    val header = truncationHeader(total, fileName)
    return text.length == header.length + TOOL_OUTPUT_PREVIEW_CHARS && text.startsWith(header)
}

private fun truncateOutput(
    context: Context,
    toolName: String,
    args: JsonObject?,
    output: List<UIMessagePart>,
    sentAlarms: SentSystemAlarms?,
): List<UIMessagePart> {
    val textParts = output.filterIsInstance<UIMessagePart.Text>()
    val totalChars = textParts.sumOf { it.text.length }
    if (totalChars <= MAX_TOOL_OUTPUT_CHARS) return output

    val fileName = "${Uuid.random()}.txt"
    Log.i(TAG, "truncateOutput: saving $totalChars chars to $fileName")
    val fullText = textParts.joinToString("\n") { it.text }
    val outputDir = File(context.filesDir, FileFolders.TOOL_OUTPUTS).apply { mkdirs() }
    File(outputDir, fileName).writeText(fullText)

    val truncatedText = truncationHeader(totalChars, fileName) + fullText.take(TOOL_OUTPUT_PREVIEW_CHARS)
    return listOf(
        UIMessagePart.Text(
            text = truncatedText,
            metadata = toolPreviewMetadata(toolName, args, output, sentAlarms, truncatedText),
        )
    ) + output.filter { it !is UIMessagePart.Text }
}
