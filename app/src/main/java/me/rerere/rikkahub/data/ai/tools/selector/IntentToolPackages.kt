package me.rerere.rikkahub.data.ai.tools.selector

enum class ToolIntentPackage(val wireName: String) {
    FILE_ORGANIZE("file_organize"),
    SCHEDULE("schedule"),
    RESEARCH("research"),
}

data class IntentPackageMatch(
    val packageId: ToolIntentPackage,
    val toolNames: List<String>,
)

/**
 * R38.7.1 ③：意图级工具包（规则版，不依赖单关键词命中）。
 * 文件整理 → workspace 六件 + search_files；
 * 日程 → calendar 四件 + alarm_reminder；
 * 查资料 → search_web + scrape_web + wiki server 工具。
 * 只从本轮真实可用工具里取交集，不给不存在/不可用工具发 schema。
 */
object IntentToolPackages {
    private val fileVerbCn = listOf("整理", "归档", "归类", "备份", "清理", "重命名", "分类", "批量处理")
    private val fileNounCn = listOf("文件", "文件夹", "相册", "图片", "照片", "目录", "资料")
    private val scheduleCn = listOf(
        "日程", "日历", "会议", "开会", "预约", "约个时间", "约时间", "约一下时间",
        "行程", "会面", "面谈", "见个面",
    )
    private val researchCn = listOf(
        "查资料", "查一下资料", "查查资料", "搜资料", "找资料", "查百科", "查维基",
        "维基百科", "做调研", "调研一下", "研究一下", "查论文", "找论文", "查文献",
        "搜索资料", "查找资料", "网上查", "联网查", "搜百科",
    )
    private val fileVerbEn = Regex("\\b(organize|organise|tidy|sort|archive|backup|clean up|rename)\\b", RegexOption.IGNORE_CASE)
    private val fileNounEn = Regex("\\b(files?|folders?|photos?|pictures?|albums?|documents?|director(y|ies))\\b", RegexOption.IGNORE_CASE)
    private val scheduleCnRegex = Regex("(安排|定|约).{0,8}(时间|日程|会议|见面|饭局|约会|几点)")
    private val scheduleEn = Regex(
        "\\b(calendar|schedule|meeting|meetings|appointment|appointments)\\b|" +
            "\\b(book|set up|arrange) a (meeting|call|slot|appointment)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val researchCnRegex = Regex("(查|搜|找).{0,4}(资料|论文|文献|百科|维基)")
    private val researchEn = Regex(
        "\\b(research|look up|lookup|wikipedia|wiki)\\b|" +
            "\\b(find|search for|search|look for) (information|sources|references|articles?|docs?|documentation)\\b",
        RegexOption.IGNORE_CASE,
    )

    fun detect(text: String, available: List<ToolRoutingSpec>): List<IntentPackageMatch> {
        if (text.isBlank() || available.isEmpty()) return emptyList()
        val out = mutableListOf<IntentPackageMatch>()

        val wantsFileOrganize = fileVerbCn.any { text.contains(it) } &&
            fileNounCn.any { text.contains(it) } ||
            (fileVerbEn.containsMatchIn(text) && fileNounEn.containsMatchIn(text))
        if (wantsFileOrganize) {
            val tools = available
                .filter { it.domain == "workspace" || it.name == "search_files" }
                .map { it.name }
                .distinct()
            if (tools.isNotEmpty()) out += IntentPackageMatch(ToolIntentPackage.FILE_ORGANIZE, tools)
        }

        val wantsSchedule = scheduleCn.any { text.contains(it) } ||
            scheduleCnRegex.containsMatchIn(text) ||
            scheduleEn.containsMatchIn(text)
        if (wantsSchedule) {
            val tools = available
                .filter { it.domain == "calendar" || it.name == "alarm_reminder" }
                .map { it.name }
                .distinct()
            if (tools.isNotEmpty()) out += IntentPackageMatch(ToolIntentPackage.SCHEDULE, tools)
        }

        val wantsResearch = researchCn.any { text.contains(it) } ||
            researchCnRegex.containsMatchIn(text) ||
            researchEn.containsMatchIn(text)
        if (wantsResearch) {
            val tools = available
                .filter {
                    it.name == "search_web" ||
                        it.name == "scrape_web" ||
                        it.serverName?.equals("wiki", ignoreCase = true) == true ||
                        it.domain == "mcp:wiki"
                }
                .map { it.name }
                .distinct()
            if (tools.isNotEmpty()) out += IntentPackageMatch(ToolIntentPackage.RESEARCH, tools)
        }
        return out
    }
}