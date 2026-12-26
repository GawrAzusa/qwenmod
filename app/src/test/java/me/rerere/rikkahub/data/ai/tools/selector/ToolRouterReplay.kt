package me.rerere.rikkahub.data.ai.tools.selector

import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * R38.7.2 回放评测与发版门槛（纯 JVM）。
 *
 * 门槛口径来自《R38 设计指南》§4：
 * 1) holdout 召回 ≥95%（按工具计平均，逐工具至少 1 条；未覆盖工具单列）
 * 2) 负向误触发 ≤10%
 * 3) 埋点齐备
 * 4) router 轮完整请求折算成本 < 全量基线（平均 ≤30%、p95 ≤60% 为辅助口径）
 * 5) 全模式实际总成本 < 全量基线（含重试请求；manual_all/over_k 单列不入对比）
 * 6) 真机抽样：no_keyword_tool 空位注入 + server 点名全量注入（本类先做纯逻辑验证，真机栏另记）
 */
object ToolRouterReplay {
    const val FULL_BASELINE_TOKENS = 17_760 // 3.7.0 真机 full_baseline_token_est
    const val SCHEMA_TOKENS_PER_TOOL = 250
    private const val EXTRA_TOKENS_FOR_FIRST = 10 // 71×250 + 10 = 17,760

    val schemaTokens: Map<String, Int> = run {
        val names = ToolRouterReplayFixtures.availableSpecs.map { it.name }.sorted()
        names.mapIndexed { index, name ->
            name to SCHEMA_TOKENS_PER_TOOL + if (index < EXTRA_TOKENS_FOR_FIRST) 1 else 0
        }.toMap()
    }

    data class Outcome(
        val case: ReplayCase?,
        val index: Int,
        val text: String,
        val result: ToolSelectionResult,
        val manifest: ToolManifest,
        val injectedSchemaTokens: Int,
        val fullBaselineTokens: Int,
        val telemetryIssues: List<String>,
    ) {
        val requestTokens: Int get() = injectedSchemaTokens + manifest.tokenEst
        val costRatio: Double get() = requestTokens.toDouble() / fullBaselineTokens
        val hit: Boolean get() = case?.let { it.tool in result.selectedNames } ?: (result.selectedNames.none { it !in BuiltInToolRouting.CORE_TOOL_NAMES } && result.mode == ToolInjectionMode.ROUTER)
    }

    data class RecallMetrics(
        val toolCount: Int,
        val coveredTools: Int,
        val hitTools: Int,
        val averageRecall: Double,
        val ci95Low: Double,
        val ci95High: Double,
        val uncoveredTools: List<String>,
        val missedTools: List<String>,
    )

    data class NegativeMetrics(
        val total: Int,
        val falseTriggers: Int,
        val rate: Double,
        val falseCases: List<String>,
    )

    data class CostMetrics(
        val routerCount: Int,
        val averageRatio: Double,
        val p95Ratio: Double,
        val maxRatio: Double,
        val averageBelowBaseline: Boolean,
        val auxiliaryThresholdsPass: Boolean,
    )

    data class AllModeMetrics(
        val includedRequests: Int,
        val extraRetryRequests: Int,
        val actualTokens: Long,
        val baselineTokens: Long,
        val excludedOverKOrManualAll: Int,
        val actualBelowBaseline: Boolean,
    )

    data class TailMetrics(
        val stickyCount: Int,
        val turns: Int,
        val averageRatio: Double,
        val p95Ratio: Double,
        val stickyNeverDropped: Boolean,
    )

    data class GateResult(
        val holdoutRecallPass: Boolean,
        val negativePass: Boolean,
        val telemetryPass: Boolean,
        val routerCostPass: Boolean,
        val allModeCostPass: Boolean,
        val localDeviceSamplingPass: Boolean,
    ) {
        val localFivePass: Boolean
            get() = holdoutRecallPass && negativePass && telemetryPass && routerCostPass && allModeCostPass
        val allLocalPass: Boolean get() = localFivePass && localDeviceSamplingPass
    }

    data class Report(
        val caseCount: Int,
        val baseCount: Int,
        val holdoutCount: Int,
        val negativeCount: Int,
        val groupStats: List<Triple<String, Int, Int>>,
        val recall: RecallMetrics,
        val negative: NegativeMetrics,
        val telemetryIssues: List<String>,
        val routerCost: CostMetrics,
        val allMode: AllModeMetrics,
        val stickyTailTypical: TailMetrics,
        val stickyTailWorst: TailMetrics,
        val realNoKeywordToolCount: Int,
        val localNoKeywordFallbackPass: Boolean,
        val localServerOverridePass: Boolean,
        val gates: GateResult,
    ) {
        fun render(): String = buildString {
            appendLine("R38.7.2 回放门槛报告")
            appendLine("样本：总 ${caseCount}（base ${baseCount} + holdout ${holdoutCount}），负向 ${negativeCount}")
            appendLine("按域：${groupStats.joinToString { "${it.first}:${it.second}/${it.third}" }}")
            appendLine("holdout 召回：${"%.1f".format(recall.averageRecall * 100)}% (${recall.hitTools}/${recall.toolCount}, 覆盖 ${recall.coveredTools})，95%CI=[${"%.1f".format(recall.ci95Low * 100)}%, ${"%.1f".format(recall.ci95High * 100)}%]")
            appendLine("未命中工具：${recall.missedTools.ifEmpty { listOf("无") }}；未覆盖：${recall.uncoveredTools.ifEmpty { listOf("无") }}")
            appendLine("负向误触发：${negative.falseTriggers}/${negative.total} = ${"%.1f".format(negative.rate * 100)}%")
            negative.falseCases.forEach { appendLine("  - 误触发：$it") }
            appendLine("埋点缺口：${telemetryIssues.ifEmpty { listOf("无") }}")
            appendLine("router 成本：n=${routerCost.routerCount}，平均=${"%.1f".format(routerCost.averageRatio * 100)}%，p95=${"%.1f".format(routerCost.p95Ratio * 100)}%，max=${"%.1f".format(routerCost.maxRatio * 100)}%")
            appendLine("全模式总成本：${allMode.actualTokens} / ${allMode.baselineTokens} tokens（${allMode.includedRequests} 请求 + ${allMode.extraRetryRequests} 重试；排除 ${allMode.excludedOverKOrManualAll} 个 over_k/manual_all）")
            appendLine("粘滞尾巴（10 轮纯聊）：典型=${"%.1f".format(stickyTailTypical.averageRatio * 100)}%/p95=${"%.1f".format(stickyTailTypical.p95Ratio * 100)}%；8 个粘滞=${"%.1f".format(stickyTailWorst.averageRatio * 100)}%/p95=${"%.1f".format(stickyTailWorst.p95Ratio * 100)}%")
            appendLine("no_keyword_tool 真实池数量=${realNoKeywordToolCount}；本地空位注入=${localNoKeywordFallbackPass}；server 点名全量=${localServerOverridePass}")
            appendLine("六项门槛（本机五项）：召回=${gates.holdoutRecallPass} 负向=${gates.negativePass} 埋点=${gates.telemetryPass} router成本=${gates.routerCostPass} 全模式成本=${gates.allModeCostPass}；真机抽样（本机逻辑）=${gates.localDeviceSamplingPass}")
            appendLine("真机抽样栏：待装机后按 no_keyword_tool 实际池与 server 点名补实测记录")
        }
    }

    fun run(
        loggerSource: String,
        extraRetryRequests: Int = 2,
    ): Report {
        val fixtures = ToolRouterReplayFixtures
        val fullBaseline = schemaTokens.values.sum()
        require(fullBaseline == FULL_BASELINE_TOKENS) {
            "schema token model mismatch: $fullBaseline != $FULL_BASELINE_TOKENS"
        }

        val corpusOutcomes = fixtures.cases.mapIndexed { index, case ->
            evaluate(index, case.text, case)
        }
        val negativeOutcomes = fixtures.negativeCases.mapIndexed { index, text ->
            evaluate(fixtures.cases.size + index, text, null)
        }

        val groupStats = fixtures.cases
            .groupBy { it.group }
            .toSortedMap()
            .map { (group, rows) -> Triple(group, rows.size, rows.count { it.split == ReplaySplit.HOLDOUT }) }

        val recall = recall(fixtures.availableSpecs.map { it.name }, fixtures.cases, corpusOutcomes)
        val negative = negative(negativeOutcomes)
        val allTelemetryIssues = (corpusOutcomes + negativeOutcomes).flatMap { it.telemetryIssues }.distinct()
        val telemetryIssues = (allTelemetryIssues + loggerSchemaGaps(loggerSource)).distinct()
        val routerCost = routerCost(corpusOutcomes + negativeOutcomes)
        val allMode = allModeCost(corpusOutcomes + negativeOutcomes, extraRetryRequests)
        val typicalSticky = listOf("mcp__pix__search_illust", "mcp__pix__get_illust_detail")
        val worstSticky = fixtures.mcpSpecs.map { it.name }.take(8)
        val tailTypical = stickyTail(typicalSticky)
        val tailWorst = stickyTail(worstSticky)
        val noKwPass = noKeywordFallbackCheck(fixtures.availableSpecs)
        val serverPass = serverOverrideCheck(fixtures.availableSpecs, fixtures.mcpServerNames)

        val gates = GateResult(
            holdoutRecallPass = recall.averageRecall >= 0.95 && recall.uncoveredTools.isEmpty(),
            negativePass = negative.rate <= 0.10,
            telemetryPass = telemetryIssues.isEmpty(),
            routerCostPass = routerCost.averageBelowBaseline,
            allModeCostPass = allMode.actualBelowBaseline,
            localDeviceSamplingPass = noKwPass && serverPass,
        )

        return Report(
            caseCount = fixtures.cases.size,
            baseCount = fixtures.cases.count { it.split == ReplaySplit.BASE },
            holdoutCount = fixtures.cases.count { it.split == ReplaySplit.HOLDOUT },
            negativeCount = fixtures.negativeCases.size,
            groupStats = groupStats,
            recall = recall,
            negative = negative,
            telemetryIssues = telemetryIssues,
            routerCost = routerCost,
            allMode = allMode,
            stickyTailTypical = tailTypical,
            stickyTailWorst = tailWorst,
            realNoKeywordToolCount = fixtures.availableSpecs.count { it.zeroCandidateFallback },
            localNoKeywordFallbackPass = noKwPass,
            localServerOverridePass = serverPass,
            gates = gates,
        )
    }

    private fun evaluate(index: Int, text: String, case: ReplayCase?): Outcome {
        val fixtures = ToolRouterReplayFixtures
        val result = ToolSelectionEngine.select(
            ToolSelectionInput(
                userMessageId = case?.id ?: "neg#$index",
                userText = text,
                availableSpecs = fixtures.availableSpecs,
                usedToolNames = emptySet(),
                mcpServerNames = fixtures.mcpServerNames,
            )
        )
        val manifest = ToolManifestBuilder.build(
            mode = result.mode,
            availableSpecs = fixtures.availableSpecs,
            selectedNames = result.selectedNames,
        )
        val injectedTokens = result.selectedNames.sumOf { schemaTokens[it] ?: error("missing schema token: $it") }
        val issues = mutableListOf<String>()
        if (result.selectedNames.isEmpty()) issues += "${case?.id ?: "neg#$index"}: empty selected"
        if (result.selectedBySource.values.flatten().toSet() != result.selectedNames.toSet()) {
            issues += "${case?.id ?: "neg#$index"}: source coverage mismatch"
        }
        if (result.mode == ToolInjectionMode.ROUTER) {
            if (result.scores.keys != fixtures.availableSpecs.map { it.name }.toSet()) {
                issues += "${case?.id ?: "neg#$index"}: scores missing available tools"
            }
            if (result.selectedNames.size < fixtures.availableSpecs.size && !manifest.injected) {
                issues += "${case?.id ?: "neg#$index"}: manifest not injected"
            }
        }
        if (result.mode == ToolInjectionMode.OVER_K && !result.overK) {
            issues += "${case?.id ?: "neg#$index"}: over_k flag missing"
        }
        if (result.mode == ToolInjectionMode.FULL_ESCAPE && result.fullEscapeReason == null) {
            issues += "${case?.id ?: "neg#$index"}: full_escape reason missing"
        }
        if (manifest.injected && (
                manifest.estimatorVersion != ToolRouterCost.VERSION ||
                    manifest.toolCount <= 0 ||
                    manifest.tokenEst <= 0
                )
        ) {
            issues += "${case?.id ?: "neg#$index"}: manifest telemetry malformed"
        }
        return Outcome(
            case = case,
            index = index,
            text = text,
            result = result,
            manifest = manifest,
            injectedSchemaTokens = injectedTokens,
            fullBaselineTokens = fullBaselineTokens(),
            telemetryIssues = issues,
        )
    }

    private fun fullBaselineTokens(): Int = schemaTokens.values.sum()

    private fun recall(
        allTools: List<String>,
        cases: List<ReplayCase>,
        outcomes: List<Outcome>,
    ): RecallMetrics {
        val holdoutOutcomes = outcomes.filter { it.case?.split == ReplaySplit.HOLDOUT }
        val uncovered = mutableListOf<String>()
        val missed = mutableListOf<String>()
        var hitTools = 0
        for (tool in allTools) {
            val rows = holdoutOutcomes.filter { it.case?.tool == tool }
            if (rows.isEmpty()) {
                uncovered += tool
                continue
            }
            if (rows.any { it.hit }) hitTools++ else missed += tool
        }
        val covered = allTools.size - uncovered.size
        val average = if (allTools.isEmpty()) 0.0 else hitTools.toDouble() / allTools.size
        val (lo, hi) = wilson(hitTools, allTools.size)
        return RecallMetrics(
            toolCount = allTools.size,
            coveredTools = covered,
            hitTools = hitTools,
            averageRecall = average,
            ci95Low = lo,
            ci95High = hi,
            uncoveredTools = uncovered,
            missedTools = missed,
        )
    }

    private fun negative(outcomes: List<Outcome>): NegativeMetrics {
        val core = BuiltInToolRouting.CORE_TOOL_NAMES.toSet()
        val falseCases = outcomes.filter { o ->
            o.result.mode != ToolInjectionMode.ROUTER ||
                o.result.namedServers.isNotEmpty() ||
                o.result.matchedIntentPackages.isNotEmpty() ||
                o.result.selectedNames.any { it !in core }
        }.map { it.text }
        val total = outcomes.size
        return NegativeMetrics(
            total = total,
            falseTriggers = falseCases.size,
            rate = if (total == 0) 0.0 else falseCases.size.toDouble() / total,
            falseCases = falseCases,
        )
    }

    private fun routerCost(outcomes: List<Outcome>): CostMetrics {
        val ratios = outcomes
            .filter { it.result.mode == ToolInjectionMode.ROUTER }
            .map { it.costRatio }
            .sorted()
        if (ratios.isEmpty()) {
            return CostMetrics(0, 0.0, 0.0, 0.0, averageBelowBaseline = false, auxiliaryThresholdsPass = false)
        }
        val average = ratios.average()
        val p95 = percentile(ratios, 0.95)
        return CostMetrics(
            routerCount = ratios.size,
            averageRatio = average,
            p95Ratio = p95,
            maxRatio = ratios.last(),
            averageBelowBaseline = average < 1.0,
            auxiliaryThresholdsPass = average <= 0.30 && p95 <= 0.60,
        )
    }

    /**
     * 全模式总账：router/self_heal/escalation/task_fallback 都计入；manual_all 与 over_k 单列剔除。
     * extraRetryRequests 代表 self_heal 额外发出的满量重试请求，同样按全量基线计费。
     */
    private fun allModeCost(outcomes: List<Outcome>, extraRetryRequests: Int): AllModeMetrics {
        var actual = 0L
        var requests = 0
        var excluded = 0
        for (outcome in outcomes) {
            val result = outcome.result
            val excludedRow = result.mode == ToolInjectionMode.OVER_K ||
                (result.mode == ToolInjectionMode.FULL_ESCAPE &&
                    result.fullEscapeReason == FullEscapeReason.MANUAL_ALL)
            if (excludedRow) {
                excluded++
                continue
            }
            requests++
            actual += when (result.mode) {
                ToolInjectionMode.ROUTER -> outcome.requestTokens.toLong()
                ToolInjectionMode.FULL_ESCAPE -> outcome.fullBaselineTokens.toLong()
                ToolInjectionMode.OVER_K -> outcome.requestTokens.toLong()
            }
        }
        actual += extraRetryRequests.toLong() * FULL_BASELINE_TOKENS
        val totalRequests = requests + extraRetryRequests
        val baseline = totalRequests.toLong() * FULL_BASELINE_TOKENS
        return AllModeMetrics(
            includedRequests = requests,
            extraRetryRequests = extraRetryRequests,
            actualTokens = actual,
            baselineTokens = baseline,
            excludedOverKOrManualAll = excluded,
            actualBelowBaseline = actual < baseline,
        )
    }

    private fun stickyTail(sticky: List<String>): TailMetrics {
        val fixtures = ToolRouterReplayFixtures
        val ratios = mutableListOf<Double>()
        var neverDropped = true
        repeat(10) { index ->
            val result = ToolSelectionEngine.select(
                ToolSelectionInput(
                    userMessageId = "tail#$index",
                    userText = "谢谢，辛苦了。",
                    availableSpecs = fixtures.availableSpecs,
                    stickyToolNames = sticky,
                    usedToolNames = sticky.toSet(),
                    mcpServerNames = fixtures.mcpServerNames,
                )
            )
            if (!result.selectedNames.containsAll(sticky)) neverDropped = false
            val manifest = ToolManifestBuilder.build(result.mode, fixtures.availableSpecs, result.selectedNames)
            val injected = result.selectedNames.sumOf { schemaTokens[it] ?: 0 }
            ratios += (injected + manifest.tokenEst).toDouble() / fullBaselineTokens()
        }
        val sorted = ratios.sorted()
        return TailMetrics(
            stickyCount = sticky.size,
            turns = 10,
            averageRatio = ratios.average(),
            p95Ratio = percentile(sorted, 0.95),
            stickyNeverDropped = neverDropped,
        )
    }

    /** 本地验证：合成一个真正无候选词的 MCP 工具，走 K 空位填充与 server 点名两条路。 */
    private fun noKeywordFallbackCheck(baseSpecs: List<ToolRoutingSpec>): Boolean {
        val demo = McpToolRouting.createSpec("demo", "x", null)
        if (!demo.zeroCandidateFallback || demo.keywords.isNotEmpty()) return false
        val specs = baseSpecs + demo
        val servers = baseSpecs.mapNotNull { it.serverName }.toSet() + "demo"
        val fill = ToolSelectionEngine.select(
            ToolSelectionInput(
                userMessageId = "nokw#fill",
                userText = "谢谢，辛苦了。",
                availableSpecs = specs,
                usedToolNames = emptySet(),
                mcpServerNames = servers,
            )
        )
        val filled = fill.mode == ToolInjectionMode.ROUTER &&
            fill.noKeywordTools.contains(demo.name) &&
            fill.selectedNames.contains(demo.name) &&
            fill.selectedBySource[ToolSelectionSource.MCP_FALLBACK].orEmpty().contains(demo.name)
        val named = ToolSelectionEngine.select(
            ToolSelectionInput(
                userMessageId = "nokw#server",
                userText = "看看 demo 里的工具",
                availableSpecs = specs,
                usedToolNames = emptySet(),
                mcpServerNames = servers,
            )
        )
        val serverOk = named.mode == ToolInjectionMode.OVER_K &&
            named.overK &&
            named.namedServers.contains("demo") &&
            named.selectedNames.contains(demo.name) &&
            named.selectedBySource[ToolSelectionSource.SERVER_OVERRIDE].orEmpty().contains(demo.name)
        return filled && serverOk
    }

    private fun serverOverrideCheck(specs: List<ToolRoutingSpec>, servers: Set<String>): Boolean {
        val prompts = mapOf(
            "pix" to "pix 上最近有什么好图",
            "bendi" to "bendi 帮我看看",
            "wiki" to "wiki 页面怎么查",
            "so" to "so 帮我看看",
        )
        return servers.all { server ->
            val result = ToolSelectionEngine.select(
                ToolSelectionInput(
                    userMessageId = "server#$server",
                    userText = prompts.getValue(server),
                    availableSpecs = specs,
                    usedToolNames = emptySet(),
                    mcpServerNames = servers,
                )
            )
            val expected = specs.filter { it.serverName.equals(server, ignoreCase = true) }.map { it.name }.toSet()
            result.mode == ToolInjectionMode.OVER_K &&
                result.overK &&
                result.namedServers.contains(server) &&
                result.selectedNames.containsAll(expected)
        }
    }

    private val requiredLoggerFields = listOf(
        "app_version", "mode", "full_escape_reason", "available_count", "injected",
        "matched_keywords", "scores", "truncated_by_domain", "truncated_by_k",
        "no_keyword_tool", "expanded_families", "intent_packages", "source_counts",
        "manifest_token_est", "manifest_prompt_token_est", "request_tools_token_est",
        "estimator_version", "injected_schema_token_est", "full_baseline_token_est",
        "full_escape_extra_tokens_est", "fallback_baseline_token_est",
        "tools_json_baseline_chars", "skill_mapping_status", "sticky", "forced", "enabled_skills",
    )

    fun loggerSchemaGaps(source: String): List<String> =
        requiredLoggerFields.filter { field -> !source.contains("\"$field\"") }

    private fun percentile(sorted: List<Double>, p: Double): Double {
        if (sorted.isEmpty()) return 0.0
        if (sorted.size == 1) return sorted.first()
        val pos = (sorted.size - 1) * p
        val lower = pos.toInt().coerceIn(0, sorted.size - 1)
        val upper = ceil(pos).toInt().coerceIn(0, sorted.size - 1)
        if (lower == upper) return sorted[lower]
        val weight = pos - lower
        return sorted[lower] * (1 - weight) + sorted[upper] * weight
    }

    private fun wilson(successes: Int, n: Int, z: Double = 1.96): Pair<Double, Double> {
        if (n <= 0) return 0.0 to 0.0
        val p = successes.toDouble() / n
        val denom = 1.0 + z * z / n
        val centre = (p + z * z / (2 * n)) / denom
        val margin = z * sqrt(p * (1 - p) / n + z * z / (4.0 * n * n)) / denom
        return (centre - margin).coerceIn(0.0, 1.0) to (centre + margin).coerceIn(0.0, 1.0)
    }
}