package me.rerere.rikkahub.skill

import kotlinx.serialization.Serializable

@Serializable
data class SkillStep(
    /** click / long_click / text */
    val action: String,
    val packageName: String? = null,
    val resourceId: String? = null,
    val text: String? = null,
    val desc: String? = null,
    val className: String? = null,
    /** 录制时的屏幕像素坐标 [left, top, right, bottom]，回放时只作消歧/兜底 */
    val bounds: List<Int> = emptyList(),
    /** action=text 时用户输入的内容 */
    val inputText: String? = null,
)

@Serializable
data class Skill(
    val id: String,
    val name: String,
    val description: String = "",
    val packageName: String? = null,
    val steps: List<SkillStep> = emptyList(),
    val createdAt: Long = 0L,
    val useCount: Int = 0,
    val successCount: Int = 0,
) {
    fun summary(): String = buildString {
        append(name)
        if (description.isNotBlank()) append(" — ").append(description)
        append("（").append(steps.size).append(" 步")
        if (packageName != null) append("，").append(packageName)
        append("）")
    }
}