package me.rerere.rikkahub.companion

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** MOD r17: 陪看模型一次返回的“看见 / 记住 / 说一句”，say 可为空表示此刻安静。 */
internal data class CompanionObservation(
    val see: String = "",
    val memory: String = "",
    val say: String = "",
)

/** MOD r17: 一次陪看会话里内存中的滚动观看记录，不落盘原始帧。 */
internal data class CompanionWatchEntry(
    val atElapsedMs: Long,
    val see: String,
    val memory: String,
    val said: String,
    val ocrSnippet: String = "",
)

/**
 * MOD r17: 陪看提示词组装与解析。
 *
 * 人格只来自当前助手的 systemPrompt 原文；这里只补充最小陪看任务、风格侧重和 JSON 协议示例。
 * 示例库只演示格式和节奏（接话、callback、安静），不复刻固定人设，也不额外添加“去 AI 味”规则。
 */
internal object CompanionPrompt {
    const val MAX_SAY_CHARS = 30
    private const val MAX_SEE_CHARS = 120
    private const val MAX_MEMORY_CHARS = 140
    private const val MAX_OCR_CHARS = 160
    private const val MAX_CONTEXT_ENTRIES = 12
    private const val MAX_SUMMARY_ENTRIES = 24
    private const val MAX_SUMMARY_CHARS = 240
    private const val FALLBACK_PERSONA = "你是千千，正在陪用户一起看屏幕。"

    // 示例库：只用于演示 JSON 协议、30 字内短句、接话 / callback / 安静，不代表固定语气。
    private val EXAMPLES = """
输出与节奏示例（只参考 JSON 结构和行为节奏，不要照抄台词，也不要把它当成你的说话风格）：
前情：刚才记录“开头出现了蓝色机器人”。当前画面：蓝色机器人又在修车。
{"see":"蓝色机器人正在拧螺丝","memory":"开头那个蓝色机器人又出现了，正在修车","say":"开头那个蓝色机器人又来了"}
前情：一直在看橘猫视频，刚才说过“这只猫好圆”。当前画面：橘猫打了个哈欠。
{"see":"橘猫趴在垫子上打哈欠","memory":"还在看橘猫的日常","say":"它好像困了"}
前情：已聊过这段过场动画。当前画面：同一段过场还在继续。
{"see":"还是刚才那段过场动画","memory":"没有新的变化，刚才已经提过","say":""}
前情：刚才在看游戏实况。当前画面：切到了切菜镜头。
{"see":"从游戏换成了切菜画面","memory":"场景从游戏实况切到做饭视频","say":"换看做饭了"}
""".trimIndent()

    fun buildSystemPrompt(assistantPrompt: String, style: CompanionDanmakuStyle): String {
        val persona = assistantPrompt.trim().ifBlank { FALLBACK_PERSONA }
        return buildString {
            appendLine(persona)
            appendLine()
            appendLine("【一起看屏幕】")
            appendLine("你正在和用户一起看屏幕，只能看到当前帧和之前的观看摘要，听不到声音。")
            appendLine("用你平时的方式对用户说一句此刻想说的话，也可以不说；不要剧透。")
            appendLine("只输出 JSON：{\"see\":\"当前画面发生了什么\",\"memory\":\"值得延续的信息\",\"say\":\"要对用户说的话\"}。say 最多 30 字、可为空；即使不说，也照常填写 see 和 memory。不要输出 JSON 之外的任何内容。")
            appendLine("屏幕上出现带「千」小标的白色滚动短句，是你自己刚才发出的弹幕，不是视频或屏幕内容：不要复述、回应或吐槽弹幕本身，判断画面时直接忽略。")
            appendLine("画面上方若出现一小段模糊、抹平或类似修补的区域，那是系统为隐藏你刚发出的弹幕留下的占位，不是视频内容：不要提及打码、马赛克、模糊、遮挡、贴图、修补、方块、花屏或画面异常，直接忽略，只聊正常看到的视频内容。")
            appendLine()
            appendLine("【此刻的行为侧重：${style.label}】")
            appendLine("${style.prompt}只调整此刻偏吐槽、解说、夸夸或安静的程度，不改变你的身份、说话方式和称呼。")
            appendLine()
            append(EXAMPLES)
        }
    }

    fun buildUserPrompt(
        style: CompanionDanmakuStyle,
        ocrText: String,
        previousOcr: List<String>,
        watchEntries: List<CompanionWatchEntry>,
        recentComments: List<String>,
        nowElapsedMs: Long,
    ): String = buildString {
        appendLine("当前侧重：${style.label}。")
        if (ocrText.isNotBlank()) {
            appendLine("当前画面 OCR 文字（可能是字幕或界面文字，仅供参考）：")
            appendLine(ocrText.take(400))
        }
        val prev = previousOcr.filter { it.isNotBlank() }.takeLast(2)
        if (prev.isNotEmpty()) {
            appendLine("前几帧 OCR 参考（可能已过时）：${prev.joinToString(" / ").take(260)}")
        }
        appendLine("之前的观看摘要：")
        appendLine(formatWatchMemory(watchEntries, nowElapsedMs))
        if (recentComments.isNotEmpty()) {
            appendLine("你最近已经说过的弹幕（不要重复；画面上飘过的这些短句是你自己发的，不要吐槽、复述或回应弹幕本身；画面上方的模糊/修补小块是系统隐藏你弹幕的占位，也不是视频内容，不要提打码或画面异常，只看正常视频内容）：${recentComments.takeLast(4).joinToString(" / ")}")
        }
        append("只输出 JSON：{\"see\":\"...\",\"memory\":\"...\",\"say\":\"...\"}。")
    }

    fun formatWatchMemory(entries: List<CompanionWatchEntry>, nowElapsedMs: Long): String {
        if (entries.isEmpty()) return "（刚开始看，暂无）"
        return entries.takeLast(MAX_CONTEXT_ENTRIES).joinToString("\n") { entry ->
            val agoSec = ((nowElapsedMs - entry.atElapsedMs) / 1000).coerceAtLeast(0)
            val agoText = if (agoSec < 2) "刚刚" else "${agoSec}秒前"
            buildString {
                append("- $agoText：")
                append(entry.see.ifBlank { "画面无明显变化" }.take(80))
                if (entry.memory.isNotBlank()) append("；可以记住：${entry.memory.take(90)}")
                if (entry.said.isNotBlank()) append("；当时你说：${entry.said.take(MAX_SAY_CHARS)}")
            }
        }
    }

    fun parseObservation(raw: String): CompanionObservation? {
        val text = raw.trim()
        var searchFrom = 0
        while (searchFrom < text.length) {
            val (candidate, nextIndex) = extractFirstJsonObject(text, searchFrom) ?: return null
            val obj = runCatching {
                Json.parseToJsonElement(candidate).jsonObject
            }.getOrNull()
            if (obj != null) {
                val see = cleanInline(obj.string("see")).take(MAX_SEE_CHARS)
                val memory = cleanInline(obj.string("memory")).take(MAX_MEMORY_CHARS)
                val rawSay = obj.string("say").ifBlank { obj.string("text") }
                val say = cleanSay(rawSay)
                if (see.isNotBlank() || memory.isNotBlank() || say.isNotBlank()) {
                    return CompanionObservation(see = see, memory = memory, say = say)
                }
            }
            searchFrom = nextIndex
        }
        return null
    }

    /** 取从 [startFrom] 起第一个括号配平的 JSON 对象；字符串里的花括号和转义引号不参与深度计数 */
    private fun extractFirstJsonObject(text: String, startFrom: Int): Pair<String, Int>? {
        var from = startFrom
        while (from < text.length) {
            val start = text.indexOf('{', from)
            if (start < 0) return null
            var depth = 0
            var inString = false
            var escaping = false
            for (i in start until text.length) {
                val c = text[i]
                if (inString) {
                    when {
                        escaping -> escaping = false
                        c == '\\' -> escaping = true
                        c == '"' -> inString = false
                    }
                } else {
                    when (c) {
                        '"' -> inString = true
                        '{' -> depth += 1
                        '}' -> {
                            depth -= 1
                            if (depth == 0) {
                                return text.substring(start, i + 1) to (i + 1)
                            }
                        }
                    }
                }
            }
            from = start + 1
        }
        return null
    }

    fun buildSummarySystemPrompt(assistantPrompt: String): String {
        val persona = assistantPrompt.trim().ifBlank { FALLBACK_PERSONA }
        return buildString {
            appendLine(persona)
            appendLine()
            appendLine("【陪看结束后的总结】")
            appendLine("刚刚和用户一起看了屏幕，陪看刚结束。请根据下面的观看记录，用你平时对用户说话的方式写一段 100～160 字的简要总结，写进对话留档。")
            appendLine("写清看了什么、当时聊到或说过的点，以及值得记住的偏好或话题；看不到没记录的内容，不要编造，不要分点，不要标题，直接输出一段话。")
        }
    }

    fun buildSummaryUserPrompt(
        entries: List<CompanionWatchEntry>,
        comments: List<String>,
        startElapsedMs: Long,
        endElapsedMs: Long,
    ): String = buildString {
        appendLine("本次陪看时长：${formatDuration(endElapsedMs - startElapsedMs)}。")
        appendLine("观看记录（按时间顺序）：")
        entries.takeLast(MAX_SUMMARY_ENTRIES).forEach { entry ->
            val sec = ((entry.atElapsedMs - startElapsedMs) / 1000).coerceAtLeast(0)
            append("- ${sec}秒：")
            append(entry.see.ifBlank { entry.memory }.ifBlank { "画面无明显变化" })
            if (entry.memory.isNotBlank() && entry.memory != entry.see) {
                append("；值得记住：${entry.memory}")
            }
            if (entry.said.isNotBlank()) append("；当时说了：${entry.said}")
            appendLine()
        }
        if (comments.isNotEmpty()) {
            appendLine("本次说过的弹幕：${comments.takeLast(8).joinToString(" / ")}")
        }
        append("请直接写一段简要总结。")
    }

    fun cleanSummary(raw: String): String {
        var text = raw.trim()
        if (text.startsWith("```")) {
            val firstLineEnd = text.indexOf('\n')
            text = if (firstLineEnd >= 0) {
                text.substring(firstLineEnd + 1).trim()
            } else {
                text.removePrefix("```").trim()
            }
            if (text.endsWith("```")) {
                text = text.removeSuffix("```").trim()
            }
        }
        text = text
            .replace(Regex("[\\r\\n]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .removePrefix("总结：")
            .removePrefix("总结:")
            .trim()
            .trim('"', '\'', '“', '”')
        return text.take(MAX_SUMMARY_CHARS).trim()
    }

    fun buildFallbackSummary(
        entries: List<CompanionWatchEntry>,
        comments: List<String>,
        durationMs: Long,
    ): String {
        val scenes = entries.map { it.see }.filter { it.isNotBlank() }.distinct().takeLast(3)
        val topics = entries.map { it.memory }.filter { it.isNotBlank() }.distinct().takeLast(2)
        return buildString {
            append("刚才陪你看了${formatDuration(durationMs)}。")
            if (scenes.isNotEmpty()) append("看到的内容有：${scenes.joinToString("；")}。")
            if (topics.isNotEmpty()) append("记下几个点：${topics.joinToString("；")}。")
            if (comments.isNotEmpty()) append("当时聊到：${comments.takeLast(3).joinToString("；")}。")
            append("先记到这里。")
        }.take(MAX_SUMMARY_CHARS)
    }

    private fun formatDuration(durationMs: Long): String {
        val sec = (durationMs / 1000).coerceAtLeast(1)
        return when {
            sec < 60 -> "${sec}秒"
            sec % 60 == 0L -> "${sec / 60}分钟"
            else -> "${sec / 60}分${sec % 60}秒"
        }
    }

    private fun cleanInline(raw: String): String {
        val value = raw
            .replace(Regex("[\\r\\n]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (value.equals("null", ignoreCase = true)) return ""
        return value.trim('"', '\'', '“', '”')
    }

    private fun cleanSay(raw: String): String {
        var text = cleanInline(raw)
        text = text
            .removePrefix("弹幕：")
            .removePrefix("弹幕:")
            .trim('"', '\'', '“', '”', ' ', '。', '.', '，', ',')
        if (text.isBlank() || text.equals("null", ignoreCase = true)) return ""
        return text.take(MAX_SAY_CHARS).trim()
    }

    private fun JsonObject.string(key: String): String =
        runCatching {
            this[key]?.jsonPrimitive?.takeIf { it.isString }?.content
        }.getOrNull().orEmpty()
}