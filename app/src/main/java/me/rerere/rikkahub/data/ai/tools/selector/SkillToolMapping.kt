package me.rerere.rikkahub.data.ai.tools.selector

/**
 * R38.7：技能 → 工具映射收尾。
 * 有声明 `allowed-tools` / `tools` 的技能逐个核对声明的工具名：
 * - resolved：在真实可用池中，会注入（计入 over_k 判断）；
 * - unavailable：工具存在但当前不可用（关闭/未授权/MCP 未连等），保留诊断，不注入；
 * - unknown：任何池中都不存在，视为声明笔误；
 * 未声明的技能记为 unmapped，不影响路由。
 */
data class SkillMappingEntry(
    val skillName: String,
    val declaredTools: List<String>,
    val resolvedTools: List<String>,
    val unavailableTools: List<String>,
    val unknownTools: List<String>,
    val status: String,
) {
    val mapped: Boolean get() = status == SkillToolMapping.STATUS_MAPPED
}

data class SkillMappingReport(
    val entries: List<SkillMappingEntry>,
) {
    val resolvedToolNames: Set<String>
        get() = entries.flatMapTo(linkedSetOf()) { it.resolvedTools }

    val unmappedSkills: List<String>
        get() = entries.filter { !it.mapped }.map { it.skillName }

    val unavailableTools: List<String>
        get() = entries.flatMap { it.unavailableTools }.distinct()

    val unknownTools: List<String>
        get() = entries.flatMap { it.unknownTools }.distinct()

    val statusBySkill: Map<String, String>
        get() = entries.associate { it.skillName to it.status }

    companion object {
        val EMPTY = SkillMappingReport(emptyList())
    }
}

object SkillToolMapping {
    const val STATUS_MAPPED = "mapped"
    const val STATUS_UNMAPPED = "unmapped"

    fun resolve(
        enabledSkills: Set<String>,
        declaredBySkill: Map<String, List<String>>,
        availableNames: Set<String>,
        unavailableNames: Set<String> = emptySet(),
    ): SkillMappingReport {
        val entries = enabledSkills.sorted().map { skillName ->
            val declared = declaredBySkill[skillName]
                .orEmpty()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            val resolved = declared.filter { it in availableNames }
            val unavailable = declared.filter { it !in availableNames && it in unavailableNames }
            val unknown = declared.filter { it !in availableNames && it !in unavailableNames }
            SkillMappingEntry(
                skillName = skillName,
                declaredTools = declared,
                resolvedTools = resolved,
                unavailableTools = unavailable,
                unknownTools = unknown,
                status = if (declared.isEmpty()) STATUS_UNMAPPED else STATUS_MAPPED,
            )
        }
        return SkillMappingReport(entries)
    }
}