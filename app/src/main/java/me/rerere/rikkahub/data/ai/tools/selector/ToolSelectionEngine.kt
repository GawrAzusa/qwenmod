package me.rerere.rikkahub.data.ai.tools.selector

/**
 * R38 第二层路由器：纯函数，不碰 Android / 网络，方便单测和回放。
 *
 * 优先级：core（不占 K）> 强制保留（审批恢复）> 技能链 > 粘滞 > 关键词（每域 ≤3）> MCP 零候选填空。
 * 普通路由硬上限 K=8；只有明确点名 server 或全量逃生才允许 over_k。
 */
object ToolSelectionEngine {
    const val DEFAULT_K = 8
    const val DEFAULT_DOMAIN_QUOTA = 3
    const val MAX_STICKY = 8

    fun select(
        input: ToolSelectionInput,
        k: Int = DEFAULT_K,
        domainQuota: Int = DEFAULT_DOMAIN_QUOTA,
    ): ToolSelectionResult {
        val available = input.availableSpecs.distinctBy { it.name }
        val result = selectRouted(input, k, domainQuota)
        // R38.6 ④：普通路由除 core 外一个工具都没选中，且消息带任务特征时，仅本轮直接升档。
        if (result.mode == ToolInjectionMode.ROUTER &&
            input.fullEscapeReason == null &&
            !input.escalationActive &&
            input.explicitCommand == null
        ) {
            val coreNames = orderedCore(available).toSet()
            val hasNonCore = result.selectedNames.any { it !in coreNames }
            if (!hasNonCore) {
                val sources = TaskFallbackDetector.detect(input.userText, input.attachments)
                if (sources.isNotEmpty()) {
                    return fullEscape(available.map { it.name }, FullEscapeReason.TASK_FALLBACK, overK = false)
                        .copy(fallbackSources = sources)
                }
            }
        }
        return result
    }

    private fun selectRouted(
        input: ToolSelectionInput,
        k: Int,
        domainQuota: Int,
    ): ToolSelectionResult {
        val available = input.availableSpecs.distinctBy { it.name }
        val byName = available.associateBy { it.name }
        val allNames = available.map { it.name }

        // 1. 全量逃生：自愈 / 自动升档 / `/tools all`
        if (input.fullEscapeReason != null || input.escalationActive) {
            val reason = input.fullEscapeReason ?: FullEscapeReason.ESCALATION
            return fullEscape(allNames, reason, overK = false)
        }
        if (input.explicitCommand == ExplicitToolCommand.All) {
            return fullEscape(allNames, FullEscapeReason.MANUAL_ALL, overK = false)
                .copy(explicitCommand = ExplicitToolCommand.All)
        }

        // 2. 点名 server（`/tools <server>`、`@server`、消息里的独立 server token）
        val serverMentioned = ServerNameMatcher.mentionedServers(input.userText, input.mcpServerNames) +
            ServerNameMatcher.mentionedByAtSign(input.userText, input.mcpServerNames)
        val commandServer = (input.explicitCommand as? ExplicitToolCommand.Server)?.let { command ->
            input.mcpServerNames.firstOrNull { it.equals(command.name, ignoreCase = true) }
        }
        val namedServers = buildSet {
            addAll(serverMentioned)
            if (commandServer != null) add(commandServer)
        }
        if (namedServers.isNotEmpty()) {
            val core = orderedCore(available)
            val serverTools = available
                .filter { spec -> spec.serverName != null && namedServers.any { it.equals(spec.serverName, ignoreCase = true) } }
                .map { it.name }
            val selected = (core + serverTools).distinct()
            return ToolSelectionResult(
                selectedNames = selected,
                mode = ToolInjectionMode.OVER_K,
                explicitCommand = input.explicitCommand,
                overK = true,
                selectedBySource = buildMap {
                    if (core.isNotEmpty()) put(ToolSelectionSource.CORE, core)
                    if (serverTools.isNotEmpty()) put(ToolSelectionSource.SERVER_OVERRIDE, serverTools)
                },
                namedServers = namedServers,
            )
        }

        // 3. core：固定置前、不占 K
        val core = orderedCore(available)
        val declaredSkillTools = input.skillToolNames.filter { it in byName }.distinct().sorted()
        // 3.5 技能链声明依赖 > K：整批技能依赖全量注入，记 over_k（仅技能链这一条允许 over_k）。
        if (declaredSkillTools.size > k) {
            val selected = (core + declaredSkillTools).distinct()
            return ToolSelectionResult(
                selectedNames = selected,
                mode = ToolInjectionMode.OVER_K,
                explicitCommand = input.explicitCommand,
                overK = true,
                selectedBySource = buildMap {
                    if (core.isNotEmpty()) put(ToolSelectionSource.CORE, core)
                    put(ToolSelectionSource.SKILL, declaredSkillTools)
                },
            )
        }
        val selectedSources = linkedMapOf<ToolSelectionSource, MutableList<String>>()
        if (core.isNotEmpty()) selectedSources[ToolSelectionSource.CORE] = core.toMutableList()
        val selected = LinkedHashSet<String>(core)

        // 4. 强制保留（审批恢复/续写）> 技能链 > 粘滞，均占 K、不受域配额限制
        val forced = input.forcedToolNames
            .filter { it in byName && it !in selected }
            .sorted()
        val skillCandidates = buildList {
            addAll(declaredSkillTools)
            val mentionSkill = input.userText.lowercase().let { text ->
                text.contains("技能") || text.contains("skill") ||
                    input.enabledSkillNames.any { name -> name.isNotBlank() && input.userText.contains(name, ignoreCase = true) }
            }
            if (mentionSkill && "use_skill" in byName) add("use_skill")
        }.distinct().filter { it !in selected && it !in forced }.sorted()

        val sticky = input.stickyToolNames
            .asSequence()
            .filter { it in byName }
            .distinct()
            .take(MAX_STICKY)
            .filter { it !in selected && it !in forced && it !in skillCandidates }
            .toList()

        val truncatedByK = mutableListOf<String>()
        val truncatedDomainGroups = linkedSetOf<String>()
        fun groupOf(name: String): String = byName[name]?.quotaGroup ?: "unknown"
        fun addWithK(source: ToolSelectionSource, names: List<String>) {
            for (name in names) {
                if (selected.size - core.size >= k) {
                    truncatedByK += name
                    truncatedDomainGroups += groupOf(name)
                } else {
                    selected += name
                    selectedSources.getOrPut(source) { mutableListOf() }.add(name)
                }
            }
        }
        addWithK(ToolSelectionSource.FORCED, forced)
        addWithK(ToolSelectionSource.SKILL, skillCandidates)
        addWithK(ToolSelectionSource.STICKY, sticky)

        // 4.5 R38.7.1 ③：意图级工具包整包预注入（占 K、不受单域配额；命中后剩余空位再由关键词填）
        val intentMatches = IntentToolPackages.detect(input.userText, available)
        val intentNames = intentMatches
            .flatMap { it.toolNames }
            .distinct()
            .filter { it !in selected }
        addWithK(ToolSelectionSource.INTENT_PACKAGE, intentNames)

        // 5. 关键词打分（所有可用工具都算，方便回放/埋点看到候选分数）
        val text = input.userText.lowercase()
        val matchedKeywords = linkedMapOf<String, MutableList<String>>()
        val scores = linkedMapOf<String, Int>()
        for (spec in available) {
            var score = 0
            val hits = mutableListOf<String>()
            for (keyword in spec.keywords) {
                if (text.contains(keyword.text.lowercase())) {
                    score += keyword.weight
                    hits += keyword.text
                }
            }
            val negHits = spec.negativeKeywords.filter { text.contains(it.lowercase()) }
            if (negHits.isNotEmpty()) {
                score -= negHits.size * 2
            }
            // 附件直接映射到文件/语音域
            if (spec.domain in attachmentDomains(input.attachments)) {
                score += 5
                hits += "attachment"
            }
            scores[spec.name] = score
            if (hits.isNotEmpty()) matchedKeywords[spec.name] = hits
        }

        // 5.5 工作流工具族补全：命中（关键词或 sticky/forced/skill）任一非 core 工具时，
        // 同域整族按分数/名字顺序补进 K，不受单域配额 3 限制（workspace 6 件、memory 6 件均 ≤ K）。
        val familyScores = linkedMapOf<String, Int>()
        for (spec in available) {
            if (spec.domain !in BuiltInToolRouting.FAMILY_DOMAINS) continue
            val keywordScore = scores[spec.name] ?: 0
            val selectedNonCore = spec.name in selected && spec.name !in core
            if (keywordScore > 0 || selectedNonCore) {
                familyScores[spec.domain] = maxOf(familyScores[spec.domain] ?: 0, keywordScore.coerceAtLeast(1))
            }
        }
        val expandedFamilies = linkedSetOf<String>()
        for ((domain, _) in familyScores.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })) {
            val family = available
                .filter { it.domain == domain && it.name !in selected }
                .sortedWith(compareByDescending<ToolRoutingSpec> { scores[it.name] ?: 0 }.thenBy { it.name })
            var addedAny = false
            for (spec in family) {
                if (selected.size - core.size >= k) {
                    truncatedByK += spec.name
                    truncatedDomainGroups += spec.quotaGroup
                    continue
                }
                selected += spec.name
                selectedSources.getOrPut(ToolSelectionSource.FAMILY) { mutableListOf() }.add(spec.name)
                addedAny = true
            }
            if (addedAny) expandedFamilies += domain
        }

        val domainCounts = mutableMapOf<String, Int>()
        val truncatedByDomain = mutableListOf<String>()
        val keywordCandidates = available
            .asSequence()
            .filter { it.name !in selected }
            .filter { (scores[it.name] ?: 0) > 0 }
            .sortedWith(compareByDescending<ToolRoutingSpec> { scores[it.name] ?: 0 }.thenBy { it.name })
            .toList()

        for (spec in keywordCandidates) {
            val group = spec.quotaGroup
            if ((domainCounts[group] ?: 0) >= domainQuota) {
                truncatedByDomain += spec.name
                truncatedDomainGroups += group
                continue
            }
            if (selected.size - core.size >= k) {
                truncatedByK += spec.name
                truncatedDomainGroups += group
                continue
            }
            selected += spec.name
            selectedSources.getOrPut(ToolSelectionSource.KEYWORD) { mutableListOf() }.add(spec.name)
            domainCounts[group] = (domainCounts[group] ?: 0) + 1
        }

        // 6. MCP 零候选工具：只在 K 还有空位时填充，并记 no_keyword_tool
        val zeroCandidateNames = available
            .filter { it.zeroCandidateFallback && (scores[it.name] ?: 0) <= 0 }
            .map { it.name }
        if (selected.size - core.size < k) {
            val fillers = available
                .asSequence()
                .filter { it.zeroCandidateFallback && it.name !in selected && (scores[it.name] ?: 0) <= 0 }
                .sortedBy { it.name }
                .toList()
            for (spec in fillers) {
                if (selected.size - core.size >= k) {
                    truncatedByK += spec.name
                    truncatedDomainGroups += spec.quotaGroup
                    continue
                }
                val group = spec.quotaGroup
                if ((domainCounts[group] ?: 0) >= domainQuota) {
                    truncatedDomainGroups += group
                    continue
                }
                selected += spec.name
                selectedSources.getOrPut(ToolSelectionSource.MCP_FALLBACK) { mutableListOf() }.add(spec.name)
                domainCounts[group] = (domainCounts[group] ?: 0) + 1
            }
        }

        return ToolSelectionResult(
            selectedNames = orderSelected(selected, core),
            mode = ToolInjectionMode.ROUTER,
            explicitCommand = input.explicitCommand,
            overK = false,
            selectedBySource = selectedSources.mapValues { it.value.toList() },
            matchedKeywords = matchedKeywords.mapValues { it.value.toList() },
            scores = scores.toMap(),
            truncatedByDomain = truncatedByDomain.distinct(),
            truncatedByK = truncatedByK.distinct(),
            truncatedDomains = truncatedDomainGroups,
            namedServers = emptySet(),
            noKeywordTools = zeroCandidateNames,
            expandedFamilies = expandedFamilies,
            matchedIntentPackages = intentMatches.map { it.packageId.wireName },
        )
    }

    private fun fullEscape(
        allNames: List<String>,
        reason: FullEscapeReason,
        overK: Boolean,
    ): ToolSelectionResult = ToolSelectionResult(
        selectedNames = allNames,
        mode = ToolInjectionMode.FULL_ESCAPE,
        fullEscapeReason = reason,
        overK = overK,
        selectedBySource = mapOf(ToolSelectionSource.FULL_ESCAPE to allNames),
    )

    private fun orderedCore(available: List<ToolRoutingSpec>): List<String> {
        val availableCore = available.filter { it.core }.map { it.name }.toSet()
        val known = BuiltInToolRouting.CORE_TOOL_NAMES.filter { it in availableCore }
        val extra = availableCore.filter { it !in known }.sorted()
        return known + extra
    }

    /** core 固定在前且保持注册顺序，其余动态工具按工具名字典序。 */
    private fun orderSelected(selected: Set<String>, core: List<String>): List<String> {
        val dynamic = selected.filter { it !in core }.sorted()
        return core + dynamic
    }

    private fun attachmentDomains(attachments: Set<AttachmentKind>): Set<String> = buildSet {
        if (AttachmentKind.IMAGE in attachments || AttachmentKind.DOCUMENT in attachments) add("files")
        if (AttachmentKind.AUDIO in attachments) add("voice")
    }
}