package me.rerere.rikkahub.data.ai.tools.selector

import java.util.concurrent.ConcurrentHashMap

/**
 * R38 会话级路由状态：自动升档计数、一次性 `/tools` 命令、当前这一轮的工具清单和要保留的工具族
 * 最近用过的工具不在这里，由历史推导
 * 纯 JVM 逻辑，方便单测；Android 侧只在 ChatService/ChatToolFactory 中调用。
 */
class ToolSelectionSessionState {
    private data class ConvState(
        var consecutiveMisses: Int = 0,
        var escalationRemaining: Int = 0,
        var lastMessageId: String? = null,
        var lastResult: ToolSelectionResult? = null,
        // 这一轮当前注入的工具，按发给模型的顺序；中途补入、工具断开之后和 lastResult 不同，下一轮拿它比较
        var injectedNames: List<String> = emptyList(),
        var selfHealedFullInjection: Boolean = false,
        // 这一轮更早声明过的工具，中途补入和重建上下文时更新，后来断开或不再声明的也留着
        var declaredNames: Set<String> = emptySet(),
        // 本会话用过或命中过的记忆/日历等多步工作流域，后续轮次用剩下的名额保留（避免同话题换措辞后写族被剥掉）
        val stickyFamilies: MutableSet<String> = linkedSetOf(),
        val overrides: MutableMap<String, ExplicitToolCommand> = mutableMapOf(),
        val nextTurnOverride: MutableMap<String, ExplicitToolCommand> = mutableMapOf(),
        val outcomeRecorded: ArrayDeque<String> = ArrayDeque(),
        val turnMisses: MutableMap<String, MutableSet<RouterMissKind>> = mutableMapOf(),
    )

    private val states = ConcurrentHashMap<String, ConvState>()

    /** 模型调用日志里用于推断本轮是否出现可自愈的 miss，以及是否计入连续 miss。 */
    data class MissClassification(
        val kinds: Set<RouterMissKind>,
        val counted: Boolean,
        val selfHealRequested: Boolean,
        val missingTools: List<String>,
    )

    /**
     * `/tools all` 或 `/tools <server>` 在发送路径上解析后注册到具体用户消息 id：
     * 只对这条消息对应的一轮生效，压缩等同一轮重复选择也不会丢。
     */
    fun registerTurnOverride(
        conversationId: String,
        userMessageId: String,
        command: ExplicitToolCommand,
    ) {
        val state = states.computeIfAbsent(conversationId) { ConvState() }
        synchronized(state) {
            state.overrides[userMessageId] = command
            if (state.lastMessageId == userMessageId) state.lastResult = null
        }
    }

    fun registerNextTurnOverride(
        conversationId: String,
        command: ExplicitToolCommand,
    ) {
        val state = states.computeIfAbsent(conversationId) { ConvState() }
        synchronized(state) {
            state.nextTurnOverride[conversationId] = command
        }
    }

    fun select(
        conversationId: String,
        input: ToolSelectionInput,
        k: Int = ToolSelectionEngine.DEFAULT_K,
        domainQuota: Int = ToolSelectionEngine.DEFAULT_DOMAIN_QUOTA,
    ): ToolSelectionResult {
        val state = states.computeIfAbsent(conversationId) { ConvState() }
        synchronized(state) {
            val last = state.lastResult
            if (last != null && state.lastMessageId == input.userMessageId) return state.restoreTurn(last, input)
            val override = input.explicitCommand
                ?: state.overrides.remove(input.userMessageId)
                ?: state.nextTurnOverride.remove(conversationId)
            // 常驻工具每一轮都在，用过它不需要为此保留整族
            state.stickyFamilies += input.availableSpecs
                .filter { it.name in input.usedToolNames && it.domain in BuiltInToolRouting.FAMILY_DOMAINS && !it.core }
                .map { it.domain }
            val useEscalation = state.escalationRemaining > 0 && override == null && input.fullEscapeReason == null
            val routed = ToolSelectionEngine.select(
                input = input.copy(
                    explicitCommand = override,
                    escalationActive = useEscalation,
                    stickyFamilyDomains = state.stickyFamilies.toSet(),
                ),
                k = k,
                domainQuota = domainQuota,
            )
            val selected = ToolSelectionEngine.carryOver(
                routed = routed,
                previous = last,
                previousNames = state.injectedNames,
                availableSpecs = input.availableSpecs,
                k = k,
            ) ?: routed
            val result = selected.copy(
                toolListChanged = if (last == null) null else selected.selectedNames != state.injectedNames,
            )
            state.stickyFamilies += result.familyHits
            if (result.mode == ToolInjectionMode.FULL_ESCAPE &&
                result.fullEscapeReason == FullEscapeReason.ESCALATION
            ) {
                state.escalationRemaining = (state.escalationRemaining - 1).coerceAtLeast(0)
            }
            state.lastMessageId = input.userMessageId
            state.lastResult = result
            state.injectedNames = result.selectedNames
            state.selfHealedFullInjection = false
            state.declaredNames = emptySet()
            return result
        }
    }

    /**
     * 本轮中途补入工具（request_tools 点菜、自愈换全量）之后记下完整清单 [toolNames]，按发给模型的顺序，
     * 以及到这时为止声明过的 [declaredNames]。同一轮再次选择时照它们还原
     */
    fun recordInjected(
        conversationId: String,
        userMessageId: String,
        toolNames: List<String>,
        declaredNames: Set<String>,
        selfHealed: Boolean = false,
    ) {
        val state = states[conversationId] ?: return
        synchronized(state) {
            if (state.lastMessageId != userMessageId) return
            state.injectedNames = toolNames
            state.selfHealedFullInjection = selfHealed
            state.declaredNames = declaredNames
        }
    }

    /**
     * 同一轮里压缩、审批恢复会再次 createContext：结果是首次选择加上中途补入和必须保留的工具，不重新路由，
     * 也不消耗升档轮次。顺序保持不变，补进来的接在后面，不额外破坏提示词缓存
     *
     * 已经不可用的工具直接去掉，同一轮里又恢复时只带回调用过的
     */
    private fun ConvState.restoreTurn(first: ToolSelectionResult, input: ToolSelectionInput): ToolSelectionResult {
        val available = input.availableSpecs.mapTo(linkedSetOf()) { it.name }
        declaredNames = declaredNames + injectedNames
        // 自愈没有点菜结果承载使用说明；恢复全量声明和系统提示，但保留首轮路由模式用于统计。
        val extra = if (selfHealedFullInjection) available else input.forcedToolNames.sorted()
        val source = if (selfHealedFullInjection) ToolSelectionSource.FULL_ESCAPE else ToolSelectionSource.MID_TURN
        injectedNames = (injectedNames + extra).distinct().filter { it in available }
        return first.withInjected(injectedNames, source).copy(
            toolListChanged = null,
            declaredNames = declaredNames,
        )
    }

    /** 记录本轮观察到的 miss 类型，供自愈成功后仍在回合结束时计入连续 miss。 */
    fun markTurnMiss(
        conversationId: String,
        userMessageId: String,
        kinds: Set<RouterMissKind>,
    ) {
        if (kinds.isEmpty()) return
        val state = states.computeIfAbsent(conversationId) { ConvState() }
        synchronized(state) {
            state.turnMisses.getOrPut(userMessageId) { linkedSetOf() }.addAll(kinds)
        }
    }

    fun hasCountedMiss(conversationId: String, userMessageId: String): Boolean {
        val kinds = states[conversationId]?.let { state ->
            synchronized(state) { state.turnMisses[userMessageId]?.toSet() }
        }.orEmpty()
        return kinds.any {
            it == RouterMissKind.MISSING_INJECTED_TOOL || it == RouterMissKind.NO_TOOL_TEXT
        }
    }

    fun hasAnyMiss(conversationId: String, userMessageId: String): Boolean {
        val kinds = states[conversationId]?.let { state ->
            synchronized(state) { state.turnMisses[userMessageId]?.toSet() }
        }.orEmpty()
        return kinds.isNotEmpty()
    }

    /**
     * 一轮结束后记结果。同一用户消息只记一次，审批恢复重复 finish 不会重复累计。
     * - router 轮：有计入计数的 miss 就 +1；存在但不计入的 miss（参数/不可用/编造）保持原计数；
     *   完全无 miss（或 over_k 轮无 miss）才归零；连续 2 轮触发随后 3 轮升档，降档后从零起算。
     * - full_escape 轮（含自动升档/手动全量）：不累计也不清零。
     * - full_escape 轮（含自动升档/手动全量）：不累计也不清零。
     * - 当轮自愈成功不影响计数：该轮仍按 miss 信号正常 +1；升档也可由“截断涉及 ≥2 域”直接触发。
     */
    fun recordTurnOutcome(
        conversationId: String,
        userMessageId: String,
        mode: ToolInjectionMode,
        missCounted: Boolean,
        hadMiss: Boolean = missCounted,
        truncatedDomainCount: Int = 0,
    ) {
        val state = states[conversationId] ?: return
        synchronized(state) {
            if (userMessageId in state.outcomeRecorded) return
            state.outcomeRecorded.addLast(userMessageId)
            while (state.outcomeRecorded.size > 16) state.outcomeRecorded.removeFirst()
            state.turnMisses.remove(userMessageId)
            if (mode == ToolInjectionMode.FULL_ESCAPE) return
            if (missCounted) {
                state.consecutiveMisses += 1
            } else if (!hadMiss) {
                state.consecutiveMisses = 0
            }
            if (state.escalationRemaining == 0 &&
                (state.consecutiveMisses >= ESCALATION_TRIGGER_MISSES || truncatedDomainCount >= 2)
            ) {
                state.escalationRemaining = ESCALATION_TURNS
                state.consecutiveMisses = 0
            }
        }
    }

    fun reset(conversationId: String) {
        states.remove(conversationId)
    }

    fun debugSnapshot(conversationId: String): DebugState? = states[conversationId]?.let { state ->
        synchronized(state) {
            DebugState(
                consecutiveMisses = state.consecutiveMisses,
                escalationRemaining = state.escalationRemaining,
                lastMessageId = state.lastMessageId,
                lastResult = state.lastResult,
                stickyFamilies = state.stickyFamilies.toSet(),
            )
        }
    }

    data class DebugState(
        val consecutiveMisses: Int,
        val escalationRemaining: Int,
        val lastMessageId: String?,
        val lastResult: ToolSelectionResult?,
        val stickyFamilies: Set<String> = emptySet(),
    )

    companion object {
        const val ESCALATION_TRIGGER_MISSES = 2
        const val ESCALATION_TURNS = 3
    }
}

/** R38 miss 分类器：把模型行为拆成补全量可自愈 / 不可用 / 编造 / 参数错误 / 显式无工具文本。 */
object ToolRouterMissClassifier {
    private val noToolTextSignals = listOf(
        "无法访问工具",
        "无法使用工具",
        "没有可用工具",
        "没有工具可用",
        "无工具可用",
        "没有这个工具",
        "不能访问工具",
        "cannot access tools",
        "cannot access any tools",
        "don't have access to tools",
        "do not have access to tools",
        "no tools available",
    )

    private val invalidParamsSignals = listOf(
        "invalid arguments",
        "invalid argument",
        "invalid params",
        "invalid parameters",
        "invalid tool arguments",
        "missing required",
        "required parameter",
        "schema validation",
        "参数错误",
        "缺少参数",
        "参数校验失败",
        "参数不合法",
        "invalid schema",
        "invalid function call",
        "invalid tool call",
        "invalid parameter",
        "invalid function arguments",
    )

    /** R38.7 provider invalid 边界：只有“工具名无效”信号才可能走补全量自愈；schema/参数错一律归 INVALID_PARAMS。 */
    private val providerInvalidNameSignals = listOf(
        "invalid tool name",
        "unknown tool",
        "tool not found",
        "function not found",
        "no such tool",
        "invalid function name",
        "工具名无效",
        "无效的工具名",
        "未知工具",
        "工具不存在",
    )

    fun classify(
        assistantText: String,
        toolCalls: List<Pair<String, String?>>,
        selectedNames: Set<String>,
        availableNames: Set<String>,
        unavailableNames: Set<String> = emptySet(),
    ): ToolSelectionSessionState.MissClassification {
        val kinds = linkedSetOf<RouterMissKind>()
        val missing = mutableListOf<String>()
        for ((name, outputText) in toolCalls) {
            when {
                name in selectedNames -> {
                    val out = outputText.orEmpty().lowercase()
                    if (invalidParamsSignals.any { out.contains(it) }) {
                        kinds += RouterMissKind.INVALID_PARAMS
                    }
                }
                name in availableNames -> {
                    kinds += RouterMissKind.MISSING_INJECTED_TOOL
                    missing += name
                }
                name in unavailableNames -> kinds += RouterMissKind.UNAVAILABLE_TOOL
                else -> kinds += RouterMissKind.HALLUCINATED_TOOL
            }
        }
        if (toolCalls.isEmpty()) {
            val text = assistantText.lowercase()
            val invalidParams = invalidParamsSignals.any { text.contains(it) }
            val invalidName = !invalidParams && providerInvalidNameSignals.any { text.contains(it) }
            when {
                invalidParams -> kinds += RouterMissKind.INVALID_PARAMS
                invalidName -> {
                    // provider 报错文本通常带出错工具名；按该名字在可用/不可用/已注入池中的位置分流
                    val unavailable = unavailableNames.filter { it.isNotBlank() && text.contains(it.lowercase()) }
                    val availableUnselected = availableNames.filter {
                        it.isNotBlank() && it !in selectedNames && text.contains(it.lowercase())
                    }
                    val selected = selectedNames.filter { it.isNotBlank() && text.contains(it.lowercase()) }
                    when {
                        availableUnselected.isNotEmpty() -> {
                            kinds += RouterMissKind.MISSING_INJECTED_TOOL
                            missing += availableUnselected
                        }
                        unavailable.isNotEmpty() -> kinds += RouterMissKind.UNAVAILABLE_TOOL
                        selected.isNotEmpty() -> kinds += RouterMissKind.INVALID_PARAMS
                        else -> kinds += RouterMissKind.HALLUCINATED_TOOL
                    }
                }
                noToolTextSignals.any { text.contains(it) } -> kinds += RouterMissKind.NO_TOOL_TEXT
            }
        }
        val counted = kinds.any {
            it == RouterMissKind.MISSING_INJECTED_TOOL || it == RouterMissKind.NO_TOOL_TEXT
        }
        return ToolSelectionSessionState.MissClassification(
            kinds = kinds,
            counted = counted,
            selfHealRequested = counted,
            missingTools = missing.distinct(),
        )
    }
}