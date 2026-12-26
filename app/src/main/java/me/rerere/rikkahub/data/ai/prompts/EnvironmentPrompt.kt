package me.rerere.rikkahub.data.ai.prompts

/**
 * R38.7 #4：工具定义里不再放会变化的日期/时区文本，统一迁到 system prompt。
 * 工具 JSON 保持逐字节稳定，跨天也不失效；日期与设备时区由每轮 system prompt 提供。
 */
object EnvironmentPrompt {
    fun build(
        today: String,
        timeZoneId: String,
        utcOffset: String,
    ): String = buildString {
        appendLine("Device environment:")
        appendLine("- Today is $today.")
        appendLine("- Device timezone is '$timeZoneId' (UTC offset $utcOffset).")
        append("- Times without an explicit offset are interpreted in this timezone.")
    }
}