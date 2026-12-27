package me.rerere.rikkahub.data.ai.tools.selector

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.io.File

/**
 * R38.1：读取 `events.jsonl` 并按 injection_mode 分面板聚合。
 * 纯 JVM 逻辑，方便单测；UI 或日志查看器只消费 [Summary]。
 */
object ToolRouterStats {
    data class Summary(
        val appVersionFilter: String? = null,
        val selectionByMode: Map<String, Int> = emptyMap(),
        val fullEscapeByReason: Map<String, Int> = emptyMap(),
        val routerMissEvents: Int = 0,
        val countMissTurns: Int = 0,
        val selfHealEvents: Int = 0,
        val escalatedTurns: Int = 0,
        val expandedFamilyTurns: Int = 0,
        val expandedFamilies: Map<String, Int> = emptyMap(),
        val noKeywordToolTurns: Int = 0,
        val noKeywordTools: Map<String, Int> = emptyMap(),
        val truncatedByDomainTurns: Int = 0,
        val truncatedByKTurns: Int = 0,
        val totalSelections: Int = 0,
        // 有上一轮可比的轮次，以及其中工具列表和上一轮不同的
        val toolListComparedTurns: Int = 0,
        val toolListChangedTurns: Int = 0,
        val mcpDegradedEvents: Int = 0,
        val mcpDegradedByReason: Map<String, Int> = emptyMap(),
        val mcpRecoveredEvents: Int = 0,
        val mcpRecoveryAvgMs: Double = 0.0,
        val mcpRecoveryMaxMs: Long = 0L,
        // R38.6 ①/④ 成本分账：清单与 fallback 增量各记一笔，不混算
        val estimatorVersions: Set<String> = emptySet(),
        val manifestInjectedTurns: Int = 0,
        val manifestEmptyTurns: Int = 0,
        val manifestToolCountTotal: Long = 0L,
        val manifestCharsTotal: Long = 0L,
        val manifestTokenEstTotal: Long = 0L,
        val routerFullBaselineTokenEst: Long = 0L,
        val routerInjectedTokenEst: Long = 0L,
        val taskFallbackTurns: Int = 0,
        val taskFallbackExtraTokenEst: Long = 0L,
        val toolRequestEvents: Int = 0,
        // R38.7：not_injected 单独统计（来自 router_miss）与技能映射核对
        val notInjectedEvents: Int = 0,
        val notInjectedTools: Map<String, Int> = emptyMap(),
        val toolCallDroppedEvents: Int = 0,
        val toolCallDroppedTools: Map<String, Int> = emptyMap(),
        val toolCallDroppedByReason: Map<String, Int> = emptyMap(),
        val skillUnmappedSelections: Int = 0,
        val skillInvalidToolSelections: Int = 0,
        val skillUnmappedSkills: Map<String, Int> = emptyMap(),
        // R38.7.1 ③：意图工具包命中统计
        val intentPackageSelections: Int = 0,
        val intentPackages: Map<String, Int> = emptyMap(),
    ) {
        /** 扣除清单成本后的 router 净节省；清单空轮按 0 计，不污染分母。 */
        val routerNetSavingTokenEst: Long
            get() = routerFullBaselineTokenEst - routerInjectedTokenEst - manifestTokenEstTotal

        /** self_heal + escalation 占全量轮次比例（观察项，告警线 15%）。 */
        val failureTurnRatio: Double
            get() {
                val total = totalSelections
                if (total <= 0) return 0.0
                val failed = selectionByMode["full_escape"] ?: 0
                return failed.toDouble() / total
            }

        fun format(): String = buildString {
            appendLine(
                "事件版本过滤：" + when (appVersionFilter) {
                    null -> "全部版本"
                    ToolRouterExport.LEGACY_VERSION -> "legacy（无 app_version）"
                    else -> appVersionFilter
                }
            )
            appendLine("总选择轮次：$totalSelections")
            appendLine("按模式：" + (if (selectionByMode.isEmpty()) "暂无" else selectionByMode.entries.joinToString("  ") { "${it.key}=${it.value}" }))
            if (fullEscapeByReason.isNotEmpty()) {
                appendLine("全量原因：" + fullEscapeByReason.entries.joinToString("  ") { "${it.key}=${it.value}" })
            }
            appendLine("router_miss 事件：$routerMissEvents（计入连续 miss 的轮次：$countMissTurns）")
            appendLine("自愈事件：$selfHealEvents　升档轮次：$escalatedTurns")
            appendLine("工作流工具族整族注入轮次：$expandedFamilyTurns" + (if (expandedFamilies.isEmpty()) "" else "（" + expandedFamilies.entries.joinToString("，") { "${it.key}=${it.value}" } + "）"))
            appendLine("no_keyword_tool 轮次：$noKeywordToolTurns" + (if (noKeywordTools.isEmpty()) "" else "（" + noKeywordTools.entries.sortedByDescending { it.value }.take(8).joinToString("，") { "${it.key}=${it.value}" } + "）"))
            appendLine("截断轮次：domain=$truncatedByDomainTurns　k=$truncatedByKTurns")
            if (estimatorVersions.isNotEmpty()) {
                appendLine("成本估算口径：${estimatorVersions.sorted().joinToString(" / ")}")
            }
            appendLine("清单注入轮次：$manifestInjectedTurns（空清单轮：$manifestEmptyTurns）　清单工具名合计：$manifestToolCountTotal　字符：$manifestCharsTotal　估算：$manifestTokenEstTotal tokens")
            appendLine("成本总账（router 轮）：全量基线 ${routerFullBaselineTokenEst} tokens　router 注入 ${routerInjectedTokenEst} tokens　清单 ${manifestTokenEstTotal} tokens　fallback 增量 ${taskFallbackExtraTokenEst} tokens（${taskFallbackTurns} 轮）")
            appendLine("扣除清单成本后的 router 净节省：$routerNetSavingTokenEst tokens（没有计入工具列表变化造成的提示词缓存失效）")
            appendLine("工具列表较上一轮变化：$toolListChangedTurns / $toolListComparedTurns 轮")
            if (toolRequestEvents > 0) {
                appendLine("request_tools 点菜事件：$toolRequestEvents")
            }
            appendLine(
                "not_injected 事件：$notInjectedEvents" +
                    if (notInjectedTools.isEmpty()) "" else "（" + notInjectedTools.entries.sortedByDescending { it.value }.joinToString("，") { "${it.key}=${it.value}" } + "）"
            )
            if (toolCallDroppedEvents > 0) {
                appendLine(
                    "工具调用丢弃事件：$toolCallDroppedEvents（" +
                        toolCallDroppedTools.entries.sortedByDescending { it.value }
                            .joinToString("，") { "${it.key}=${it.value}" } + "）" +
                        "　原因：" + toolCallDroppedByReason.entries.joinToString("  ") { "${it.key}=${it.value}" }
                )
            }
            appendLine(
                "技能映射：无声明 $skillUnmappedSelections 轮" +
                    if (skillUnmappedSkills.isEmpty()) "" else "（" + skillUnmappedSkills.entries.sortedByDescending { it.value }.joinToString("，") { "${it.key}=${it.value}" } + "）" +
                    "　失效工具名 $skillInvalidToolSelections 轮"
            )
            appendLine(
                "意图工具包：$intentPackageSelections 轮" +
                    if (intentPackages.isEmpty()) "" else "（" + intentPackages.entries.sortedByDescending { it.value }.joinToString("，") { "${it.key}=${it.value}" } + "）"
            )
            if (mcpDegradedEvents > 0) {
                appendLine("MCP 降级事件：$mcpDegradedEvents（" + mcpDegradedByReason.entries.joinToString("  ") { "${it.key}=${it.value}" } + "）")
            }
            if (mcpRecoveredEvents > 0) {
                appendLine("MCP 恢复事件：$mcpRecoveredEvents（平均 ${"%.0f".format(mcpRecoveryAvgMs)}ms，最长 ${mcpRecoveryMaxMs}ms）")
            }
            appendLine("失败轮占比（full_escape / 全部）：${"%.1f".format(failureTurnRatio * 100)}%")
        }
    }

    fun read(files: List<File>, appVersion: String? = null): Summary {
        val lines = files.filter { it.isFile }.flatMap { it.readLines() }.asSequence()
        return summarize(lines, appVersion)
    }

    fun summarize(lines: Sequence<String>, appVersion: String? = null): Summary {
        var total = 0
        val modes = linkedMapOf<String, Int>()
        val reasons = linkedMapOf<String, Int>()
        var routerMiss = 0
        var countedMiss = 0
        var selfHeal = 0
        var escalated = 0
        var expandedTurns = 0
        val expanded = linkedMapOf<String, Int>()
        var noKeyTurns = 0
        val noKeyTools = linkedMapOf<String, Int>()
        var truncDomain = 0
        var truncK = 0
        var toolListCompared = 0
        var toolListChanged = 0
        var mcpDegraded = 0
        val mcpDegradedReasons = linkedMapOf<String, Int>()
        var mcpRecovered = 0
        var mcpRecoveryTotalMs = 0L
        var mcpRecoveryMaxMs = 0L
        val estimatorVersions = linkedSetOf<String>()
        var manifestInjectedTurns = 0
        var manifestEmptyTurns = 0
        var manifestToolCountTotal = 0L
        var manifestCharsTotal = 0L
        var manifestTokenEstTotal = 0L
        var routerFullBaselineTokenEst = 0L
        var routerInjectedTokenEst = 0L
        var taskFallbackTurns = 0
        var taskFallbackExtraTokenEst = 0L
        var toolRequestEvents = 0
        var toolCallDroppedEvents = 0
        val toolCallDroppedTools = linkedMapOf<String, Int>()
        val toolCallDroppedReasons = linkedMapOf<String, Int>()
        var notInjectedEvents = 0
        val notInjectedTools = linkedMapOf<String, Int>()
        var skillUnmappedSelections = 0
        var skillInvalidToolSelections = 0
        val skillUnmappedSkills = linkedMapOf<String, Int>()
        var intentPackageSelections = 0
        val intentPackages = linkedMapOf<String, Int>()
        for (raw in lines) {
            if (raw.isBlank()) continue
            val obj = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: continue
            if (appVersion != null && ToolRouterExport.appVersionOf(obj) != appVersion) continue
            when (obj.str("type")) {
                "selection" -> {
                    total++
                    val mode = obj.str("mode") ?: "unknown"
                    modes[mode] = (modes[mode] ?: 0) + 1
                    obj.str("full_escape_reason")?.let { reasons[it] = (reasons[it] ?: 0) + 1 }
                    if (mode == "full_escape" && obj.str("full_escape_reason") == FullEscapeReason.ESCALATION.wireName) {
                        escalated++
                    }
                    val families = obj.stringList("expanded_families")
                    if (families.isNotEmpty()) {
                        expandedTurns++
                        families.forEach { expanded[it] = (expanded[it] ?: 0) + 1 }
                    }
                    val noKey = obj.stringList("no_keyword_tool")
                    if (noKey.isNotEmpty()) {
                        noKeyTurns++
                        noKey.forEach { noKeyTools[it] = (noKeyTools[it] ?: 0) + 1 }
                    }
                    if (obj.stringList("truncated_by_domain").isNotEmpty()) truncDomain++
                    if (obj.stringList("truncated_by_k").isNotEmpty()) truncK++
                    // 旧事件没有这个字段，第一轮和同一轮内的重新选择是 null，都不计入
                    if (obj.str("tools_changed") != null) {
                        toolListCompared++
                        if (obj.boolean("tools_changed")) toolListChanged++
                    }
                    val unmappedSkills = obj.stringList("skill_unmapped")
                    if (unmappedSkills.isNotEmpty()) {
                        skillUnmappedSelections++
                        unmappedSkills.forEach { skillUnmappedSkills[it] = (skillUnmappedSkills[it] ?: 0) + 1 }
                    }
                    if (obj.stringList("skill_unavailable_tools").isNotEmpty() ||
                        obj.stringList("skill_unknown_tools").isNotEmpty()
                    ) {
                        skillInvalidToolSelections++
                    }
                    val intentList = obj.stringList("intent_packages")
                    if (intentList.isNotEmpty()) {
                        intentPackageSelections++
                        intentList.forEach { intentPackages[it] = (intentPackages[it] ?: 0) + 1 }
                    }
                    obj.str("estimator_version")?.let { estimatorVersions += it }
                    if (mode == "router") {
                        routerFullBaselineTokenEst += obj.long("full_baseline_token_est") ?: 0L
                        routerInjectedTokenEst += obj.long("injected_schema_token_est") ?: 0L
                        if (obj.boolean("manifest_injected")) {
                            manifestInjectedTurns++
                            manifestToolCountTotal += obj.long("manifest_tool_count") ?: 0L
                            manifestCharsTotal += obj.long("manifest_chars") ?: 0L
                            manifestTokenEstTotal += obj.long("manifest_token_est") ?: 0L
                        } else {
                            // 空清单轮不注入、不记成本
                            manifestEmptyTurns++
                        }
                    }
                    if (mode == "full_escape" && obj.str("full_escape_reason") == FullEscapeReason.TASK_FALLBACK.wireName) {
                        taskFallbackTurns++
                        taskFallbackExtraTokenEst += obj.long("full_escape_extra_tokens_est") ?: 0L
                        obj.str("estimator_version")?.let { estimatorVersions += it }
                    }
                }
                "router_miss" -> {
                    routerMiss++
                    if (obj.boolean("counted")) countedMiss++
                    val isNotInjected = obj.boolean("not_injected") ||
                        "MISSING_INJECTED_TOOL" in obj.stringList("kinds")
                    if (isNotInjected) {
                        notInjectedEvents++
                        val tools = obj.stringList("not_injected_tools").ifEmpty { obj.stringList("missing_tools") }
                        tools.forEach { notInjectedTools[it] = (notInjectedTools[it] ?: 0) + 1 }
                    }
                }
                "self_heal" -> selfHeal++
                "tool_call_dropped" -> {
                    toolCallDroppedEvents++
                    obj.str("tool")?.let { toolCallDroppedTools[it] = (toolCallDroppedTools[it] ?: 0) + 1 }
                    obj.str("reason")?.let { toolCallDroppedReasons[it] = (toolCallDroppedReasons[it] ?: 0) + 1 }
                }
                "tool_request" -> toolRequestEvents++
                "mcp_degraded" -> {
                    mcpDegraded++
                    obj.str("reason")?.let { reason ->
                        mcpDegradedReasons[reason] = (mcpDegradedReasons[reason] ?: 0) + 1
                    }
                }
                "mcp_recovered" -> {
                    mcpRecovered++
                    val duration = obj.long("recovered_after_ms")?.coerceAtLeast(0L) ?: 0L
                    mcpRecoveryTotalMs += duration
                    if (duration > mcpRecoveryMaxMs) mcpRecoveryMaxMs = duration
                }
            }
        }
        return Summary(
            appVersionFilter = appVersion,
            selectionByMode = modes,
            fullEscapeByReason = reasons,
            routerMissEvents = routerMiss,
            countMissTurns = countedMiss,
            selfHealEvents = selfHeal,
            escalatedTurns = escalated,
            expandedFamilyTurns = expandedTurns,
            expandedFamilies = expanded,
            noKeywordToolTurns = noKeyTurns,
            noKeywordTools = noKeyTools,
            truncatedByDomainTurns = truncDomain,
            truncatedByKTurns = truncK,
            totalSelections = total,
            toolListComparedTurns = toolListCompared,
            toolListChangedTurns = toolListChanged,
            mcpDegradedEvents = mcpDegraded,
            mcpDegradedByReason = mcpDegradedReasons,
            mcpRecoveredEvents = mcpRecovered,
            mcpRecoveryAvgMs = if (mcpRecovered == 0) 0.0 else mcpRecoveryTotalMs.toDouble() / mcpRecovered,
            mcpRecoveryMaxMs = mcpRecoveryMaxMs,
            estimatorVersions = estimatorVersions,
            manifestInjectedTurns = manifestInjectedTurns,
            manifestEmptyTurns = manifestEmptyTurns,
            manifestToolCountTotal = manifestToolCountTotal,
            manifestCharsTotal = manifestCharsTotal,
            manifestTokenEstTotal = manifestTokenEstTotal,
            routerFullBaselineTokenEst = routerFullBaselineTokenEst,
            routerInjectedTokenEst = routerInjectedTokenEst,
            taskFallbackTurns = taskFallbackTurns,
            taskFallbackExtraTokenEst = taskFallbackExtraTokenEst,
            toolRequestEvents = toolRequestEvents,
            notInjectedEvents = notInjectedEvents,
            notInjectedTools = notInjectedTools,
            toolCallDroppedEvents = toolCallDroppedEvents,
            toolCallDroppedTools = toolCallDroppedTools,
            toolCallDroppedByReason = toolCallDroppedReasons,
            skillUnmappedSelections = skillUnmappedSelections,
            skillInvalidToolSelections = skillInvalidToolSelections,
            skillUnmappedSkills = skillUnmappedSkills,
            intentPackageSelections = intentPackageSelections,
            intentPackages = intentPackages,
        )
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeUnless { it == "null" }

    private fun JsonObject.boolean(key: String): Boolean =
        (this[key] as? JsonPrimitive)?.contentOrNull == "true"

    private fun JsonObject.long(key: String): Long? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()

    private fun JsonObject.stringList(key: String): List<String> =
        (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
}