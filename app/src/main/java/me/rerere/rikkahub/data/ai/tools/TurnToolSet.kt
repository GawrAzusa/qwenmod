package me.rerere.rikkahub.data.ai.tools

import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.tools.selector.ToolManifest
import me.rerere.rikkahub.data.ai.tools.selector.ToolManifestBuilder
import me.rerere.rikkahub.data.ai.tools.selector.ToolRequest
import me.rerere.rikkahub.data.ai.tools.selector.ToolRoutingSpec
import me.rerere.rikkahub.data.ai.tools.selector.ToolSelectionResult

/**
 * 一轮对话当前注入的工具，声明、审批、执行和系统提示词里的未注入清单都读这一份
 *
 * 中途补入只改这里，并通过 [onInjected] 交出完整清单记进会话状态：审批后恢复执行、中途压缩都会重建上下文，
 * 要靠它还原出内容和顺序都相同的工具
 */
class TurnToolSet(
    private val selection: ToolSelectionResult,
    private val allTools: List<Tool>,
    private val availableSpecs: List<ToolRoutingSpec>,
    private val onInjected: (injectedNames: List<String>, declaredNames: Set<String>) -> Unit,
    onRequested: (ToolRequest, added: List<String>, skipped: List<String>) -> Unit,
) {
    private val toolsByName = allTools.associateBy { it.name }
    private var injectedNames: List<String> = selection.selectedNames

    // 模型从清单里点菜后把对应 schema 补进来，从下一次请求开始可用
    private val requestTools = createRequestToolsTool(
        availableSpecs = availableSpecs,
        allToolsByName = toolsByName,
        activeToolNames = { injectedNames.toSet() },
        onAdded = { added -> inject(injectedNames + added.map { it.name }) },
        onRequested = onRequested,
    )

    var manifest: ToolManifest = buildManifest()
        private set

    /** 按发给模型的顺序；还有工具没注入的普通路由轮，末尾带着 request_tools */
    var tools: List<Tool> = buildTools()
        private set

    /** 这一轮声明过的工具名，包括重建上下文之前的；后来断开或不再声明的也留着，用来判断模型有没有调用没见过的工具 */
    var declaredNames: Set<String> = selection.declaredNames + tools.map { it.name }
        private set

    fun injectAll() = inject(allTools.map { it.name }.distinct())

    private fun inject(names: List<String>) {
        injectedNames = names
        manifest = buildManifest()
        tools = buildTools()
        declaredNames = declaredNames + tools.map { it.name }
        onInjected(names, declaredNames)
    }

    private fun buildManifest() = ToolManifestBuilder.build(selection.mode, availableSpecs, injectedNames)

    private fun buildTools(): List<Tool> {
        val injected = injectedNames.mapNotNull { toolsByName[it] }
        return if (manifest.injected) injected + requestTools else injected
    }
}
