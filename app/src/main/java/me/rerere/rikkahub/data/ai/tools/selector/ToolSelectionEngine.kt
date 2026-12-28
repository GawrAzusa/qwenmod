package me.rerere.rikkahub.data.ai.tools.selector

/**
 * R38 第二层路由器：纯函数，不碰 Android / 网络，方便单测和回放。
 *
 * 优先级：core（不占 K）> 强制保留（审批恢复）> 技能链 > 最近用过的工具（工具族除外）> 意图包 > 命中的工具族 >
 * 关键词（每域 ≤3）> 本会话用过或命中过的工具族 > MCP 零候选填空
 *
 * 普通路由硬上限 K=8；点名 server、全量逃生、技能声明或强制保留的工具本身超过 K 时才会超出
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
            // A direct clock request already has a handler. Do not escalate “定时提醒” to the full MCP pool.
            val clockHit = result.selectedNames.any {
                it in BuiltInToolRouting.timeConsumers && (result.scores[it] ?: 0) > 0
            }
            if (!hasNonCore && !clockHit) {
                val sources = TaskFallbackDetector.detect(input.userText, input.attachments)
                if (sources.isNotEmpty()) {
                    return fullEscape(available.map { it.name }, FullEscapeReason.TASK_FALLBACK, overK = false)
                        .copy(fallbackSources = sources, familyHits = result.familyHits)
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
        val forcedAvailable = input.forcedToolNames.filter { it in byName }.sorted()

        // 0. 关键词打分（所有可用工具都算，方便回放/埋点看到候选分数）和意图包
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
        val intentMatches = IntentToolPackages.detect(input.userText, available)
        val intentToolNames = intentMatches.flatMap { it.toolNames }.distinct()
        // 全量注入的轮次也要知道消息命中了哪些工具族，所以在选择之前判断
        val hitNames = (forcedAvailable + intentToolNames).toSet()
        val familyHits = available
            .filter { it.domain in BuiltInToolRouting.FAMILY_DOMAINS }
            .filter { (scores[it.name] ?: 0) > 0 || (it.name in hitNames && !it.core) }
            .mapTo(linkedSetOf()) { it.domain }

        // 1. 全量逃生：自愈 / 自动升档 / `/tools all`
        if (input.fullEscapeReason != null || input.escalationActive) {
            val reason = input.fullEscapeReason ?: FullEscapeReason.ESCALATION
            return fullEscape(allNames, reason, overK = false).copy(familyHits = familyHits)
        }
        if (input.explicitCommand == ExplicitToolCommand.All) {
            return fullEscape(allNames, FullEscapeReason.MANUAL_ALL, overK = false)
                .copy(explicitCommand = ExplicitToolCommand.All, familyHits = familyHits)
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
            val selected = (core + serverTools + forcedAvailable).distinct()
            return ToolSelectionResult(
                selectedNames = selected,
                mode = ToolInjectionMode.OVER_K,
                explicitCommand = input.explicitCommand,
                overK = true,
                selectedBySource = buildMap {
                    if (core.isNotEmpty()) put(ToolSelectionSource.CORE, core)
                    if (serverTools.isNotEmpty()) put(ToolSelectionSource.SERVER_OVERRIDE, serverTools)
                    val forced = forcedAvailable - (core + serverTools).toSet()
                    if (forced.isNotEmpty()) put(ToolSelectionSource.FORCED, forced)
                },
                familyHits = familyHits,
                namedServers = namedServers,
            )
        }

        // 3. core：固定置前、不占 K
        val core = orderedCore(available)
        val declaredSkillTools = input.skillToolNames.filter { it in byName }.distinct().sorted()
        // 3.5 技能链声明依赖 > K：整批技能依赖全量注入，记 over_k（仅技能链这一条允许 over_k）。
        if (declaredSkillTools.size > k) {
            val selected = (core + declaredSkillTools + forcedAvailable).distinct()
            return ToolSelectionResult(
                selectedNames = selected,
                mode = ToolInjectionMode.OVER_K,
                explicitCommand = input.explicitCommand,
                overK = true,
                selectedBySource = buildMap {
                    if (core.isNotEmpty()) put(ToolSelectionSource.CORE, core)
                    put(ToolSelectionSource.SKILL, declaredSkillTools)
                    val forced = forcedAvailable - (core + declaredSkillTools).toSet()
                    if (forced.isNotEmpty()) put(ToolSelectionSource.FORCED, forced)
                },
                familyHits = familyHits,
            )
        }
        val selectedSources = linkedMapOf<ToolSelectionSource, MutableList<String>>()
        if (core.isNotEmpty()) selectedSources[ToolSelectionSource.CORE] = core.toMutableList()
        val selected = LinkedHashSet<String>(core)

        // 4. 强制保留（审批恢复/续写）> 技能链 > 最近用过的工具，均占 K、不受域配额限制
        // 工具族成员多，最近用过的放到 5.9 用剩下的名额，否则会把当轮命中的挤掉
        val forced = forcedAvailable.filter { it !in selected }
        val skillCandidates = buildList {
            addAll(declaredSkillTools)
            val mentionSkill = input.userText.lowercase().let { text ->
                text.contains("技能") || text.contains("skill") ||
                    input.enabledSkillNames.any { name -> name.isNotBlank() && input.userText.contains(name, ignoreCase = true) }
            }
            if (mentionSkill && "use_skill" in byName) add("use_skill")
        }.distinct().filter { it !in selected && it !in forced }.sorted()

        val (usedFamilyTools, sticky) = input.stickyToolNames
            .asSequence()
            .filter { it in byName }
            .distinct()
            .take(MAX_STICKY)
            .filter { it !in selected && it !in forced && it !in skillCandidates }
            .partition { byName.getValue(it).domain in BuiltInToolRouting.FAMILY_DOMAINS }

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
        // 已经批准的调用必须能执行，所以不受 K 截断
        if (forced.isNotEmpty()) {
            selected += forced
            selectedSources[ToolSelectionSource.FORCED] = forced.toMutableList()
        }
        addWithK(ToolSelectionSource.SKILL, skillCandidates)
        addWithK(ToolSelectionSource.STICKY, sticky)

        // 4.5 R38.7.1 ③：意图级工具包整包预注入（占 K、不受单域配额；命中后剩余空位再由关键词填）
        addWithK(ToolSelectionSource.INTENT_PACKAGE, intentToolNames.filter { it !in selected })

        // 5.5 工具族补全：消息命中族内任一工具的关键词（常驻的 memory_search 也算），或意图包、forced、技能声明
        // 带进了族里的非常驻工具时，整族按分数、最近用过、注册顺序补进 K，不受单域配额 3 限制
        // 技能声明每一轮都在，不代表这一轮的话题，所以只参与补全，不算命中
        val skillFamilies = skillCandidates.map { byName.getValue(it).domain }
            .filter { it in BuiltInToolRouting.FAMILY_DOMAINS }
        val familyScores = (familyHits + skillFamilies).associateWith { domain ->
            available.filter { it.domain == domain }.maxOf { scores[it.name] ?: 0 }.coerceAtLeast(1)
        }
        val expandedFamilies = linkedSetOf<String>()
        for ((domain, _) in familyScores.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })) {
            val family = available
                .filter { it.domain == domain && it.name !in selected }
                .sortedWith(
                    compareByDescending<ToolRoutingSpec> { scores[it.name] ?: 0 }
                        .thenByDescending { it.name in usedFamilyTools }
                )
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

        // 5.9 本会话用过或命中过的工具族：同一话题换了措辞时写工具不能被剥掉，但只用剩下的名额
        // 各族轮流取一个，免得互相挤光；族内先放最近用过的，再按注册顺序。填不下不算截断，否则会误触发自动升档
        val lingeringFamilies = (usedFamilyTools.map { byName.getValue(it).domain } + input.stickyFamilyDomains)
            .distinct()
            .map { domain -> available.filter { it.domain == domain && !it.core }.map { it.name } }
        val lingeringQueues = lingeringFamilies.map { family ->
            (usedFamilyTools.filter { it in family } + family).distinct().filter { it !in selected }
        }
        // 保留原先时间关键词直接命中时的补位预算；仅随日历等预载的依赖不挤占最近用过的工具。
        val dynamic = selected - core.toSet()
        val directDependencies = BuiltInToolRouting.dependenciesOf(dynamic).count {
            it in core && (scores[it] ?: 0) > 0
        }
        val freeSlots = (k - dynamic.size - directDependencies).coerceAtLeast(0)
        val lingering = (0 until freeSlots)
            .flatMap { round -> lingeringQueues.mapNotNull { it.getOrNull(round) } }
            .take(freeSlots)
        if (lingering.isNotEmpty()) {
            selected += lingering
            selectedSources[ToolSelectionSource.STICKY_FAMILY] = lingering.toMutableList()
        }

        // 6. MCP 零候选工具：只在 K 还有空位时填充，并记 no_keyword_tool。只是填空位，放不下不计入截断域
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
                    continue
                }
                val group = spec.quotaGroup
                if ((domainCounts[group] ?: 0) >= domainQuota) continue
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
            familyHits = familyHits,
            familyEssentials = (usedFamilyTools + lingeringFamilies.flatMap { it.take(2) }).toSet(),
            matchedIntentPackages = intentMatches.map { it.packageId.wireName },
        )
    }

    /**
     * 工具定义在请求前缀最前面，清单一变整段历史的提示词缓存都要重建。这一轮需要的工具上一轮都已经注入时，
     * 原样沿用上一轮的清单 [previousNames]，不为了去掉几个工具而改变它；不能沿用时返回 null
     */
    fun carryOver(
        routed: ToolSelectionResult,
        previous: ToolSelectionResult?,
        previousNames: List<String>,
        availableSpecs: List<ToolRoutingSpec>,
        k: Int = DEFAULT_K,
    ): ToolSelectionResult? {
        if (routed.mode != ToolInjectionMode.ROUTER || previous?.mode != ToolInjectionMode.ROUTER) return null
        val byName = availableSpecs.associateBy { it.name }
        if (previousNames.any { it !in byName }) return null
        // 上一轮中途补入过多（比如自愈换成全量）时会超过名额
        val core = orderedCore(availableSpecs).toSet()
        if (previousNames.count { it !in core } > k) return null
        // 工具族补位和 MCP 填空放进多少只看剩几个名额，不算这一轮需要；保留的族只要求基本的都在
        val fillers = listOf(ToolSelectionSource.STICKY_FAMILY, ToolSelectionSource.MCP_FALLBACK)
            .flatMap { routed.selectedBySource[it].orEmpty() }
        val needed = routed.selectedNames - fillers.toSet() + routed.familyEssentials
        if (!previousNames.containsAll(needed)) return null
        return routed.withInjected(previousNames, ToolSelectionSource.CARRIED_OVER)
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
        // Also handle caller-supplied specs without the registry's core flag. Never synthesize a disabled tool.
        val dependencies = BuiltInToolRouting.dependenciesOf(available.filterNot { it.isMcp }.map { it.name })
        val availableCore = available.filter {
            it.core || (!it.isMcp && it.name in dependencies)
        }.mapTo(linkedSetOf()) { it.name }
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
