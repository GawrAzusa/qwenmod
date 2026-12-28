package me.rerere.rikkahub.data.ai.tools

import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.local.SentSystemAlarms
import me.rerere.rikkahub.data.ai.tools.local.withSentSystemAlarms
import me.rerere.rikkahub.data.ai.tools.selector.ToolManifest
import me.rerere.rikkahub.data.ai.tools.selector.ToolManifestBuilder
import me.rerere.rikkahub.data.ai.tools.selector.ToolRequest
import me.rerere.rikkahub.data.ai.tools.selector.ToolRoutingSpec
import me.rerere.rikkahub.data.ai.tools.selector.ToolSelectionResult
import me.rerere.rikkahub.data.ai.tools.selector.ToolSelectionSource
import java.time.LocalDate
import java.time.ZoneId

/**
 * 一轮对话当前注入的工具，声明、审批、执行和系统提示词里的未注入清单都读这一份
 *
 * 中途补入只改这里，并通过 [onInjected] 交出完整清单记进会话状态：审批后恢复执行、中途压缩都会重建上下文，
 * 要靠它还原出内容和顺序都相同的工具
 */
class TurnToolSet(
    selection: ToolSelectionResult,
    private val allTools: List<Tool>,
    availableSpecs: List<ToolRoutingSpec>,
    private val onInjected: (injectedNames: List<String>, declaredNames: Set<String>, selfHealed: Boolean) -> Unit,
    onRequested: (ToolRequest, added: List<String>, skipped: List<String>) -> Unit,
    private val toolPrompt: (Tool) -> String = { "" },
) {
    private val sentSystemAlarms = SentSystemAlarms()
    private var turnStateRestored = false
    private val toolsByName = allTools.map { it.withSentSystemAlarms(sentSystemAlarms) }.associateBy { it.name }

    internal fun restoreTurnState(messages: List<UIMessage>) {
        if (turnStateRestored) return
        turnStateRestored = true
        sentSystemAlarms.restoreFromTurnMessages(messages)
    }
    private val candidates = availableSpecs.filter { it.name in toolsByName }
    private var injectedNames: List<String> = selection.selectedNames
    private val initialNames = injectedNames - selection.selectedBySource[ToolSelectionSource.MID_TURN].orEmpty().toSet()
    internal var systemPrompts = prompts(initialNames)
        private set

    private class CachedSystemMessage(val date: LocalDate, val zone: ZoneId, val message: UIMessage)
    private var systemMessage: CachedSystemMessage? = null

    // Freeze the transformed prefix only while its local date and zone still match the live timestamp.
    internal fun freezeSystemMessage(messages: List<UIMessage>, date: LocalDate, zone: ZoneId): List<UIMessage> {
        val index = messages.indexOfFirst { it.role == MessageRole.SYSTEM }
        if (index < 0) return messages
        val cached = systemMessage
        if (cached != null && cached.date == date && cached.zone == zone) {
            return messages.toMutableList().apply { this[index] = cached.message }
        }
        systemMessage = CachedSystemMessage(date, zone, messages[index])
        return messages
    }

    private fun prompts(names: List<String>) = names.mapNotNull { toolsByName[it] }.map(toolPrompt).filterNot { it.isBlank() }

    // 模型从清单里点菜后把对应 schema 补进来，从下一次请求开始可用
    private val requestTools = createRequestToolsTool(
        availableSpecs = availableSpecs,
        allToolsByName = toolsByName,
        activeToolNames = { injectedNames.toSet() },
        onAdded = { added -> inject(injectedNames + added.map { it.name }) },
        onRequested = onRequested,
    ).let { request ->
        request.copy(execute = { args ->
            val previousSize = injectedNames.size
            val result = request.execute(args)
            // 只把本次新解锁的使用说明放进工具结果，避免改写已缓存的系统消息。
            val added = prompts(injectedNames.drop(previousSize))
            if (added.isEmpty()) result else {
                val text = result.single() as UIMessagePart.Text
                listOf(text.copy(text = text.text + "\n" + added.joinToString("\n")))
            }
        })
    }

    // 同轮点菜时冻结清单；重建时若无可补入的工具，不再提示调用已撤下的 request_tools。
    var manifest: ToolManifest = if (hasRemaining()) {
        ToolManifestBuilder.build(selection.mode, candidates, initialNames)
    } else ToolManifest.EMPTY
        private set

    /** 按发给模型的顺序；还有工具没注入的普通路由轮，末尾带着 request_tools */
    var tools: List<Tool> = buildTools()
        private set

    /** 这一轮声明过的工具名，包括重建上下文之前的；后来断开或不再声明的也留着，用来判断模型有没有调用没见过的工具 */
    var declaredNames: Set<String> = selection.declaredNames + tools.map { it.name }
        private set

    // 自愈显式切换全量模式，保留既有契约：不再向模型声明点菜入口和清单。
    fun injectAll() {
        manifest = ToolManifest.EMPTY
        systemMessage = null
        // 自愈重试没有 request_tools 结果，需把全部工具说明放回系统消息。
        val names = allTools.map { it.name }.distinct()
        systemPrompts = prompts(names)
        inject(names, selfHealed = true)
    }

    private fun inject(names: List<String>, selfHealed: Boolean = false) {
        injectedNames = names
        tools = buildTools()
        declaredNames = declaredNames + tools.map { it.name }
        onInjected(names, declaredNames, selfHealed)
    }

    private fun hasRemaining() = candidates.any { it.name !in injectedNames }

    private fun buildTools(): List<Tool> {
        val injected = injectedNames.mapNotNull { toolsByName[it] }
        return if (manifest.injected && hasRemaining()) injected + requestTools else injected
    }
}
