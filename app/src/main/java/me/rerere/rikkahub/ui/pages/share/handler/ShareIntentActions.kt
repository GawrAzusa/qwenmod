package me.rerere.rikkahub.ui.pages.share.handler

import android.content.Intent
import android.provider.CalendarContract
import me.rerere.rikkahub.data.ai.tools.normalizeRelativeWorkspacePath
import me.rerere.rikkahub.data.ai.tools.requireNotObsidianProtectedPath
import me.rerere.rikkahub.data.ai.tools.writeLocalWorkspaceAreaMarkdownAtomically
import me.rerere.rikkahub.data.ai.tools.writeMarkdownFileAtomically
import me.rerere.rikkahub.data.ai.tools.writeWorkspaceTextSafely
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.StorageMountKind
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceStorageArea
import java.io.File
import java.io.IOException
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters

enum class ShareActionMode {
    CALENDAR,
    VAULT,
    CHAT,
}

data class ExtractedCalendarDraft(
    val title: String,
    val description: String,
    val location: String?,
    val beginEpochMillis: Long?,
    val endEpochMillis: Long?,
    val allDay: Boolean,
    val hasExplicitDate: Boolean,
    val hasExplicitTime: Boolean,
    val sourceUrl: String?,
    val timeSummary: String,
) {
    val hasExplicitDateTime: Boolean
        get() = hasExplicitDate || hasExplicitTime
}

data class VaultArchiveTarget(
    val id: String,
    val workspaceId: String,
    val workspaceName: String,
    val displayName: String,
    val kind: StorageMountKind,
    val mountPath: String?,
    val guestBaseDir: String,
    val writableMount: Boolean,
    val markdownNoteCount: Int,
    val isSshWorkspace: Boolean,
) {
    val isObsidianVault: Boolean
        get() = kind == StorageMountKind.OBSIDIAN_VAULT

    val isVaultOrMarkdown: Boolean
        get() = kind == StorageMountKind.OBSIDIAN_VAULT || kind == StorageMountKind.MARKDOWN_NOTES
}

data class VaultArchiveResult(
    val workspaceId: String,
    val targetDisplayName: String,
    val savedDisplayPath: String,
    val guestPath: String,
    val relativePath: String,
    val bytesWritten: Long,
)

private val URL_REGEX = Regex("""https?://[^\s<>()"'，。；！？、\]]+""", RegexOption.IGNORE_CASE)

private val EXPLICIT_TITLE_REGEX = Regex(
    """^\s*(?:主题|标题|会议|事项|日程|活动|Subject|Title|Event)\s*[:：]\s*(.+)$""",
    setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE),
)

private val EXPLICIT_LOCATION_REGEX = Regex(
    """(?:^|\n)\s*(?:地点|位置|地址|会议室|会场|场地|Location|Place|Where)\s*[:：]\s*([^\n\r]+)""",
    RegexOption.IGNORE_CASE,
)

private val AT_LOCATION_REGEX = Regex("""(?<![A-Za-z0-9._%+-])@\s*([^\s@，,。；;！!？?\n\r]{2,40})""")
private val DOMAIN_LIKE_REGEX = Regex("""^[A-Za-z0-9.-]+\.[A-Za-z]{2,}$""")

private val FULL_DATE_REGEX = Regex(
    """(?<!\d)(20\d{2})\s*(?:[-/.]\s*(\d{1,2})\s*[-/.]\s*(\d{1,2})|年\s*(\d{1,2})\s*月\s*(\d{1,2})\s*[日号]?)(?!\d)"""
)

private val MONTH_DAY_REGEX = Regex("""(?<!\d)(\d{1,2})\s*月\s*(\d{1,2})\s*[日号]""")

private val SLASH_MONTH_DAY_REGEX = Regex("""(?<![\d/.-])(\d{1,2})/(\d{1,2})(?![\d/.-])""")

private val WEEKDAY_REGEX = Regex("""(下下周|下周|本周|这周|周|星期|礼拜)([一二三四五六日天])""")

private val COLON_TIME_RANGE_REGEX = Regex(
    """(凌晨|早上|上午|中午|下午|傍晚|晚上|今晚)?\s*(?<!\d)([01]?\d|2[0-3])\s*[:：]\s*([0-5]\d)(?:\s*(?:[-~～—至到])\s*(凌晨|早上|上午|中午|下午|傍晚|晚上)?\s*([01]?\d|2[0-3])\s*[:：]\s*([0-5]\d))?(?!\d)"""
)

private val SPOKEN_TIME_RANGE_REGEX = Regex(
    """(凌晨|早上|上午|中午|下午|傍晚|晚上|今晚)?\s*([0-9]{1,2}|[一二两三四五六七八九十]{1,3})\s*[点时](?:(半)|(一刻|三刻)|([0-9]{1,2}|[一二三四五六七八九十]{1,3})\s*分?)?(?:\s*(?:[-~～—至到])\s*(凌晨|早上|上午|中午|下午|傍晚|晚上)?\s*([0-9]{1,2}|[一二两三四五六七八九十]{1,3})\s*[点时](?:(半)|(一刻|三刻)|([0-9]{1,2}|[一二三四五六七八九十]{1,3})\s*分?)?)?"""
)

private val DISPLAY_DATE_TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
private val DISPLAY_DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd")

/**
 * 从系统分享文本/URL 中提取日程草稿线索 (标题、时间段、地点、来源链接)。
 * 未识别到明确日期或时间时不伪造时间戳 (`beginEpochMillis == null`)。
 */
fun extractCalendarDraft(
    rawText: String,
    now: ZonedDateTime = ZonedDateTime.now(),
): ExtractedCalendarDraft {
    val normalizedText = rawText.replace("\r\n", "\n").trim()
    val sourceUrl = URL_REGEX.find(normalizedText)?.value
    val title = extractDraftTitle(normalizedText)
    val location = extractDraftLocation(normalizedText)

    val detectedDate = extractLocalDate(normalizedText, now.toLocalDate())
    val detectedTimeRange = extractLocalTimeRange(normalizedText)

    val hasDate = detectedDate != null
    val hasTime = detectedTimeRange != null

    val beginMillis: Long?
    val endMillis: Long?
    val allDay: Boolean
    val timeSummary: String

    when {
        hasTime -> {
            val baseDate = detectedDate ?: now.toLocalDate()
            val (startLocal, endTarget) = detectedTimeRange
            val startZdt = baseDate.atTime(startLocal).atZone(now.zone)
            val endZdt = if (endTarget != null) {
                val endDate = if (!endTarget.isAfter(startLocal)) baseDate.plusDays(1) else baseDate
                endDate.atTime(endTarget).atZone(now.zone)
            } else {
                startZdt.plusHours(1)
            }
            beginMillis = startZdt.toInstant().toEpochMilli()
            endMillis = endZdt.toInstant().toEpochMilli()
            allDay = false
            val sameDay = startZdt.toLocalDate() == endZdt.toLocalDate()
            timeSummary = if (sameDay) {
                "${DISPLAY_DATE_TIME_FMT.format(startZdt)} - ${endZdt.toLocalTime().format(DateTimeFormatter.ofPattern("HH:mm"))}"
            } else {
                "${DISPLAY_DATE_TIME_FMT.format(startZdt)} - ${DISPLAY_DATE_TIME_FMT.format(endZdt)}"
            }
        }

        hasDate -> {
            val date = detectedDate
            // CalendarContract 全天事件规范要求 UTC 00:00 起止毫秒数
            beginMillis = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
            endMillis = date.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
            allDay = true
            timeSummary = "${DISPLAY_DATE_FMT.format(date)}（全天）"
        }

        else -> {
            beginMillis = null
            endMillis = null
            allDay = false
            timeSummary = "未识别到明确日期时间（可在系统日历或对话中补全）"
        }
    }

    val description = buildString {
        if (normalizedText.isNotEmpty()) {
            append(normalizedText)
        }
        if (sourceUrl != null && !normalizedText.contains(sourceUrl)) {
            if (isNotEmpty()) append("\n\n")
            append("来源: ").append(sourceUrl)
        }
    }

    return ExtractedCalendarDraft(
        title = title,
        description = description,
        location = location,
        beginEpochMillis = beginMillis,
        endEpochMillis = endMillis,
        allDay = allDay,
        hasExplicitDate = hasDate,
        hasExplicitTime = hasTime,
        sourceUrl = sourceUrl,
        timeSummary = timeSummary,
    )
}

data class CalendarInsertExtras(
    val contentUriString: String,
    val title: String,
    val description: String?,
    val location: String?,
    val beginEpochMillis: Long?,
    val endEpochMillis: Long?,
    val allDay: Boolean?,
)

fun buildCalendarInsertExtras(draft: ExtractedCalendarDraft): CalendarInsertExtras =
    CalendarInsertExtras(
        contentUriString = "content://com.android.calendar/events",
        title = draft.title,
        description = draft.description.takeIf { it.isNotBlank() },
        location = draft.location?.takeIf { it.isNotBlank() },
        beginEpochMillis = if (draft.beginEpochMillis != null && draft.endEpochMillis != null) draft.beginEpochMillis else null,
        endEpochMillis = if (draft.beginEpochMillis != null && draft.endEpochMillis != null) draft.endEpochMillis else null,
        allDay = if (draft.beginEpochMillis != null && draft.endEpochMillis != null) draft.allDay else null,
    )

/**
 * 构建拉起 Android 系统日历新建日程页的标准 `ACTION_INSERT` Intent。
 */
fun buildCalendarInsertIntent(draft: ExtractedCalendarDraft): Intent {
    val extras = buildCalendarInsertExtras(draft)
    return Intent(Intent.ACTION_INSERT).apply {
        data = CalendarContract.Events.CONTENT_URI
        putExtra(CalendarContract.Events.TITLE, extras.title)
        extras.description?.let { putExtra(CalendarContract.Events.DESCRIPTION, it) }
        extras.location?.let { putExtra(CalendarContract.Events.EVENT_LOCATION, it) }
        if (extras.beginEpochMillis != null && extras.endEpochMillis != null && extras.allDay != null) {
            putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, extras.beginEpochMillis)
            putExtra(CalendarContract.EXTRA_EVENT_END_TIME, extras.endEpochMillis)
            putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, extras.allDay)
        }
    }
}

/**
 * 构建进入聊天页让 AI 调用日历/提醒工具提炼创建日程的预填提示词。
 */
fun buildAiCalendarPrompt(
    draft: ExtractedCalendarDraft,
    rawText: String,
): String = buildString {
    appendLine("请根据以下分享内容提炼日程信息，核对时间与冲突后帮我创建日历日程（需要时可同时设置提醒）：")
    appendLine()
    appendLine("- 建议标题：${draft.title}")
    appendLine("- 时间线索：${draft.timeSummary}")
    draft.location?.takeIf { it.isNotBlank() }?.let { appendLine("- 地点线索：$it") }
    draft.sourceUrl?.let { appendLine("- 来源链接：$it") }
    if (rawText.isNotBlank()) {
        appendLine()
        appendLine("原始分享内容：")
        appendLine(rawText.trim())
    }
}.trim()

/**
 * 扫描所有工作区及其存储挂载，枚举可用于归档笔记的目标列表，
 * 按 Obsidian Vault > Markdown 笔记库 > 已挂载目录 > 本地工作区 > SSH 工作区 排序。
 */
fun discoverVaultArchiveTargets(workspaces: List<WorkspaceEntity>): List<VaultArchiveTarget> {
    val targets = mutableListOf<VaultArchiveTarget>()
    for (workspace in workspaces) {
        val mounts = workspace.storageMountList()
        if (!workspace.isSsh()) {
            for (mount in mounts) {
                val inspection = mount.resolveEffectiveInspection()
                val alias = mount.displayAlias()
                targets += VaultArchiveTarget(
                    id = "mount:${workspace.id}:${mount.path}",
                    workspaceId = workspace.id,
                    workspaceName = workspace.name,
                    displayName = "${workspace.name} · $alias",
                    kind = inspection.kind,
                    mountPath = mount.path,
                    guestBaseDir = mount.path,
                    writableMount = mount.writable,
                    markdownNoteCount = inspection.markdownNoteCount,
                    isSshWorkspace = false,
                )
            }
        }
        val hasVaultMount = !workspace.isSsh() && mounts.any { it.resolveEffectiveInspection().isVaultOrMarkdown }
        if (!hasVaultMount) {
            targets += VaultArchiveTarget(
                id = "workspace:${workspace.id}",
                workspaceId = workspace.id,
                workspaceName = workspace.name,
                displayName = "${workspace.name}（工作区文件）",
                kind = StorageMountKind.DIRECTORY,
                mountPath = null,
                guestBaseDir = workspace.workspaceDir(),
                writableMount = true,
                markdownNoteCount = 0,
                isSshWorkspace = workspace.isSsh(),
            )
        }
    }

    return targets.sortedWith(
        compareBy<VaultArchiveTarget> { targetPriorityRank(it) }
            .thenByDescending { it.writableMount }
            .thenByDescending { it.markdownNoteCount }
            .thenBy { it.displayName }
    )
}

fun selectDefaultVaultTarget(targets: List<VaultArchiveTarget>): VaultArchiveTarget? =
    targets.firstOrNull()

private fun targetPriorityRank(target: VaultArchiveTarget): Int = when {
    target.kind == StorageMountKind.OBSIDIAN_VAULT -> 0
    target.kind == StorageMountKind.MARKDOWN_NOTES -> 1
    target.mountPath != null -> 2
    !target.isSshWorkspace -> 3
    else -> 4
}

/**
 * 规范化并校验笔记库内的归档相对子目录（默认 `Inbox`），严禁指向 `.obsidian` 或越界 `..`。
 */
fun sanitizeVaultRelativeFolder(folder: String): String {
    val trimmed = folder.replace('\\', '/').trim().trim('/')
    if (trimmed.isEmpty()) return "Inbox"
    requireNotObsidianProtectedPath(trimmed)
    val normalized = normalizeRelativeWorkspacePath(trimmed)
    if (normalized.isEmpty()) return "Inbox"
    requireNotObsidianProtectedPath(normalized)
    return normalized
}

/**
 * 生成干净可读的笔记文件名 slug（保留中英文与数字，过滤路径分隔符与特殊符号）。
 */
fun buildVaultSlug(titleOrText: String, maxLength: Int = 40): String {
    val firstLine = titleOrText
        .lineSequence()
        .map { it.trim() }
        .firstOrNull { it.isNotEmpty() && !URL_REGEX.matches(it) }
        ?: titleOrText.trim()

    val withoutUrls = URL_REGEX.replace(firstLine, " ").trim()
    val source = withoutUrls.ifEmpty { firstLine }
    val sb = StringBuilder()
    var lastWasHyphen = false
    for (ch in source) {
        when {
            Character.isLetterOrDigit(ch) -> {
                sb.append(if (ch in 'A'..'Z') ch.lowercaseChar() else ch)
                lastWasHyphen = false
            }
            ch == '-' || ch == '_' || ch.isWhitespace() || ch in "·•:：/\\|，,。；;（）()【】[]《》「」『』" -> {
                if (sb.isNotEmpty() && !lastWasHyphen) {
                    sb.append('-')
                    lastWasHyphen = true
                }
            }
        }
        if (sb.length >= maxLength) break
    }
    return sb.toString().trim('-').ifEmpty { "shared-note" }
}

fun buildVaultClipFileName(
    rawText: String,
    customTitle: String? = null,
    date: LocalDate = LocalDate.now(),
): String {
    val seed = customTitle?.trim()?.takeIf { it.isNotEmpty() } ?: extractClipTitle(rawText)
    val slug = buildVaultSlug(seed)
    return "${DISPLAY_DATE_FMT.format(date)}-$slug.md"
}

/**
 * 生成带 `title` / `source` / `created` / `tags` YAML frontmatter 的归档 Markdown 文本。
 */
fun buildVaultClipMarkdown(
    rawText: String,
    customTitle: String? = null,
    sharedFileNames: List<String> = emptyList(),
    now: ZonedDateTime = ZonedDateTime.now(),
): String {
    val normalizedBody = rawText.replace("\r\n", "\n").trim()
    val title = customTitle?.trim()?.takeIf { it.isNotEmpty() }
        ?: extractClipTitle(normalizedBody, sharedFileNames)
    val source = URL_REGEX.find(normalizedBody)?.value ?: "android-share"
    val createdIso = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(now.withNano(0))

    return buildString {
        appendLine("---")
        appendLine("title: \"${escapeYamlDoubleQuoted(title)}\"")
        appendLine("source: \"${escapeYamlDoubleQuoted(source)}\"")
        appendLine("created: \"${escapeYamlDoubleQuoted(createdIso)}\"")
        appendLine("tags:")
        appendLine("  - clipping")
        appendLine("---")
        appendLine()
        appendLine("# $title")
        if (normalizedBody.isNotEmpty()) {
            appendLine()
            appendLine(normalizedBody)
        }
        if (sharedFileNames.isNotEmpty()) {
            appendLine()
            appendLine("## 分享附件")
            for (fileName in sharedFileNames) {
                appendLine("- $fileName")
            }
        }
    }
}

/**
 * 将分享内容以 `Inbox/YYYY-MM-DD-<slug>.md` 格式一键原子写入目标笔记库（严禁触碰 `.obsidian/`，重名自动递增 `-2`）。
 */
suspend fun archiveSharedContentToVault(
    workspaceRepository: WorkspaceRepository,
    target: VaultArchiveTarget,
    rawText: String,
    folder: String = "Inbox",
    customTitle: String? = null,
    sharedFileNames: List<String> = emptyList(),
    now: ZonedDateTime = ZonedDateTime.now(),
): VaultArchiveResult {
    require(rawText.isNotBlank() || sharedFileNames.isNotEmpty()) {
        "没有可归档的分享文本或附件"
    }
    val cleanFolder = sanitizeVaultRelativeFolder(folder)
    val baseFileName = buildVaultClipFileName(
        rawText = rawText,
        customTitle = customTitle,
        date = now.toLocalDate(),
    )
    val stem = baseFileName.removeSuffix(".md")
    val markdown = buildVaultClipMarkdown(
        rawText = rawText,
        customTitle = customTitle,
        sharedFileNames = sharedFileNames,
        now = now,
    )

    val mountPath = target.mountPath
    if (mountPath != null) {
        val mountRoot = File(mountPath)
        if (!mountRoot.exists() || !mountRoot.isDirectory) {
            throw IOException("笔记库挂载目录不可访问，请检查存储权限或目录路径：$mountPath")
        }
        val relativePath = pickAvailableHostRelativePath(mountRoot, cleanFolder, stem)
        requireNotObsidianProtectedPath(relativePath)
        val hostTarget = File(mountRoot, relativePath)
        val guestPath = "${mountPath.trimEnd('/')}/$relativePath"
        val entry = writeMarkdownFileAtomically(
            targetFile = hostTarget,
            guestPath = guestPath,
            text = markdown,
            overwrite = false,
        )
        return VaultArchiveResult(
            workspaceId = target.workspaceId,
            targetDisplayName = target.displayName,
            savedDisplayPath = guestPath,
            guestPath = guestPath,
            relativePath = relativePath,
            bytesWritten = entry.sizeBytes,
        )
    }

    val existingNames = runCatching {
        workspaceRepository.listFiles(target.workspaceId, WorkspaceStorageArea.FILES, cleanFolder)
            .map { it.name }
            .toSet()
    }.getOrDefault(emptySet())

    val fileName = pickAvailableFileName(existingNames, stem)
    val relativePath = "$cleanFolder/$fileName"
    requireNotObsidianProtectedPath(relativePath)
    val guestPath = "${target.guestBaseDir.trimEnd('/')}/$relativePath"

    val entry = if (!target.isSshWorkspace) {
        writeLocalWorkspaceAreaMarkdownAtomically(
            workspaceRepository = workspaceRepository,
            workspaceId = target.workspaceId,
            relativePath = relativePath,
            guestPath = guestPath,
            text = markdown,
            overwrite = false,
        )
    } else {
        val layout = workspaceRepository.layout(target.workspaceId)
            ?: error("Workspace not found: ${target.workspaceId}")
        writeWorkspaceTextSafely(
            workspaceRepository = workspaceRepository,
            workspaceId = target.workspaceId,
            layout = layout,
            rawPath = guestPath,
            text = markdown,
            overwrite = false,
        )
    }

    return VaultArchiveResult(
        workspaceId = target.workspaceId,
        targetDisplayName = target.displayName,
        savedDisplayPath = guestPath,
        guestPath = guestPath,
        relativePath = relativePath,
        bytesWritten = entry.sizeBytes,
    )
}

/**
 * 构建进入笔记库绑定工作区进行 AI 提炼总结并归档的提示词。
 */
fun buildAiVaultArchivePrompt(
    target: VaultArchiveTarget,
    folder: String,
    suggestedFileName: String,
    rawText: String,
): String {
    val cleanFolder = runCatching { sanitizeVaultRelativeFolder(folder) }.getOrDefault("Inbox")
    val targetPath = "${target.guestBaseDir.trimEnd('/')}/$cleanFolder/$suggestedFileName"
    return buildString {
        appendLine("请将以下分享内容整理归档到当前工作区的笔记库中：")
        appendLine()
        appendLine("- 目标笔记库：${target.displayName}")
        appendLine("- 建议写入路径：`$targetPath`")
        appendLine("- 归档要求：先检索笔记库中是否已有相关主题笔记（可用 `workspace_search_notes`），提炼结构化摘要、关键要点与双链/标签，包含 `source` 与 `created` YAML frontmatter 后写入 Markdown 文件（切勿修改 `.obsidian/` 配置目录）。")
        if (rawText.isNotBlank()) {
            appendLine()
            appendLine("原始分享内容：")
            appendLine(rawText.trim())
        }
    }.trim()
}

private fun pickAvailableHostRelativePath(mountRoot: File, cleanFolder: String, stem: String): String {
    for (attempt in 1..999) {
        val suffix = if (attempt == 1) "" else "-$attempt"
        val candidateRel = "$cleanFolder/$stem$suffix.md"
        if (!File(mountRoot, candidateRel).exists()) {
            return candidateRel
        }
    }
    return "$cleanFolder/$stem-${Instant.now().toEpochMilli()}.md"
}

private fun pickAvailableFileName(existingNames: Set<String>, stem: String): String {
    for (attempt in 1..999) {
        val suffix = if (attempt == 1) "" else "-$attempt"
        val candidate = "$stem$suffix.md"
        if (candidate !in existingNames) {
            return candidate
        }
    }
    return "$stem-${Instant.now().toEpochMilli()}.md"
}

private fun escapeYamlDoubleQuoted(value: String): String =
    value
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", " ")
        .replace("\r", " ")
        .trim()

private fun extractClipTitle(rawText: String, sharedFileNames: List<String> = emptyList()): String {
    EXPLICIT_TITLE_REGEX.find(rawText)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let {
        return it.take(80)
    }
    val candidateLine = rawText
        .lineSequence()
        .map { line ->
            line.trim()
                .removePrefix("#")
                .removePrefix("#")
                .removePrefix("#")
                .removePrefix("-")
                .removePrefix("*")
                .trim()
        }
        .firstOrNull { line ->
            line.isNotEmpty() && !URL_REGEX.matches(line)
        }
    if (!candidateLine.isNullOrBlank()) {
        val cleaned = URL_REGEX.replace(candidateLine, "").trim().ifEmpty { candidateLine }
        return cleaned.take(80)
    }
    URL_REGEX.find(rawText)?.value?.let { url ->
        val host = url.removePrefix("https://").removePrefix("http://").substringBefore('/')
        if (host.isNotBlank()) return "网页摘录 - $host".take(80)
    }
    if (sharedFileNames.isNotEmpty()) {
        return "分享文件 - ${sharedFileNames.first()}".take(80)
    }
    return "分享摘录"
}

private fun extractDraftTitle(text: String): String {
    EXPLICIT_TITLE_REGEX.find(text)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let {
        return it.take(80)
    }
    val firstMeaningful = text
        .lineSequence()
        .map { line ->
            line.trim()
                .removePrefix("#")
                .removePrefix("#")
                .removePrefix("-")
                .removePrefix("*")
                .trim()
        }
        .firstOrNull { line ->
            line.isNotEmpty() &&
                !URL_REGEX.matches(line) &&
                !line.startsWith("地点:") &&
                !line.startsWith("地点：") &&
                !line.startsWith("位置:") &&
                !line.startsWith("位置：") &&
                !line.startsWith("时间:") &&
                !line.startsWith("时间：")
        }
    if (!firstMeaningful.isNullOrBlank()) {
        val stripped = URL_REGEX.replace(firstMeaningful, "").trim().ifEmpty { firstMeaningful }
        return stripped.take(80)
    }
    return "分享日程"
}

private fun extractDraftLocation(text: String): String? {
    EXPLICIT_LOCATION_REGEX.find(text)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let {
        return it.take(80)
    }
    for (match in AT_LOCATION_REGEX.findAll(text)) {
        val candidate = match.groupValues[1].trim().trimEnd('。', '，', ',', ';', '；')
        if (candidate.length >= 2 && !DOMAIN_LIKE_REGEX.matches(candidate) && !candidate.startsWith("http", ignoreCase = true)) {
            return candidate.take(80)
        }
    }
    return null
}

private fun extractLocalDate(text: String, today: LocalDate): LocalDate? {
    FULL_DATE_REGEX.find(text)?.let { match ->
        val year = match.groupValues[1].toIntOrNull()
        val month = (match.groupValues[2].ifEmpty { match.groupValues[4] }).toIntOrNull()
        val day = (match.groupValues[3].ifEmpty { match.groupValues[5] }).toIntOrNull()
        if (year != null && month != null && day != null) {
            runCatching { LocalDate.of(year, month, day) }.getOrNull()?.let { return it }
        }
    }

    MONTH_DAY_REGEX.find(text)?.let { match ->
        val month = match.groupValues[1].toIntOrNull()
        val day = match.groupValues[2].toIntOrNull()
        if (month != null && day != null) {
            resolveMonthDay(today, month, day)?.let { return it }
        }
    }

    // 去除 URL 后再尝试 M/D，防止匹配网址路径中的数字段
    val textWithoutUrls = URL_REGEX.replace(text, " ")
    SLASH_MONTH_DAY_REGEX.find(textWithoutUrls)?.let { match ->
        val month = match.groupValues[1].toIntOrNull()
        val day = match.groupValues[2].toIntOrNull()
        if (month != null && day != null && month in 1..12 && day in 1..31) {
            resolveMonthDay(today, month, day)?.let { return it }
        }
    }

    when {
        text.contains("大后天") -> return today.plusDays(3)
        text.contains("后天") -> return today.plusDays(2)
        text.contains("明天") || text.contains("明日") -> return today.plusDays(1)
        text.contains("今天") || text.contains("今日") || text.contains("今晚") -> return today
    }

    WEEKDAY_REGEX.find(text)?.let { match ->
        val prefix = match.groupValues[1]
        val dayChar = match.groupValues[2]
        val targetDow = parseChineseDayOfWeek(dayChar) ?: return@let
        val mondayOfThisWeek = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        return when (prefix) {
            "下下周" -> mondayOfThisWeek.plusWeeks(2).with(TemporalAdjusters.nextOrSame(targetDow))
            "下周" -> mondayOfThisWeek.plusWeeks(1).with(TemporalAdjusters.nextOrSame(targetDow))
            "本周", "这周" -> {
                val candidate = mondayOfThisWeek.with(TemporalAdjusters.nextOrSame(targetDow))
                if (candidate.isBefore(today)) candidate.plusWeeks(1) else candidate
            }
            else -> today.with(TemporalAdjusters.nextOrSame(targetDow))
        }
    }

    return null
}

private fun resolveMonthDay(today: LocalDate, month: Int, day: Int): LocalDate? {
    val thisYear = runCatching { LocalDate.of(today.year, month, day) }.getOrNull()
    if (thisYear != null) {
        return if (thisYear.isBefore(today.minusDays(1))) {
            runCatching { LocalDate.of(today.year + 1, month, day) }.getOrDefault(thisYear)
        } else {
            thisYear
        }
    }
    return runCatching { LocalDate.of(today.year + 1, month, day) }.getOrNull()
}

private fun parseChineseDayOfWeek(ch: String): DayOfWeek? = when (ch) {
    "一" -> DayOfWeek.MONDAY
    "二" -> DayOfWeek.TUESDAY
    "三" -> DayOfWeek.WEDNESDAY
    "四" -> DayOfWeek.THURSDAY
    "五" -> DayOfWeek.FRIDAY
    "六" -> DayOfWeek.SATURDAY
    "日", "天" -> DayOfWeek.SUNDAY
    else -> null
}

private fun extractLocalTimeRange(text: String): Pair<LocalTime, LocalTime?>? {
    val withoutUrls = URL_REGEX.replace(text, " ")

    COLON_TIME_RANGE_REGEX.find(withoutUrls)?.let { match ->
        val startPeriod = match.groupValues[1]
        val rawStartHour = match.groupValues[2].toIntOrNull() ?: return@let
        val startMinute = match.groupValues[3].toIntOrNull() ?: return@let
        val startHour = applyDayPeriod(rawStartHour, startPeriod)
        val startTime = runCatching { LocalTime.of(startHour, startMinute) }.getOrNull() ?: return@let

        val endHourStr = match.groupValues[5]
        if (endHourStr.isNotEmpty()) {
            val endPeriod = match.groupValues[4].ifEmpty { startPeriod }
            val rawEndHour = endHourStr.toIntOrNull()
            val endMinute = match.groupValues[6].toIntOrNull()
            if (rawEndHour != null && endMinute != null) {
                var endHour = applyDayPeriod(rawEndHour, endPeriod)
                if (match.groupValues[4].isEmpty() && endHour < startHour && rawEndHour in 1..11 && endHour + 12 <= 23) {
                    endHour += 12
                }
                val endTime = runCatching { LocalTime.of(endHour, endMinute) }.getOrNull()
                return startTime to endTime
            }
        }
        return startTime to null
    }

    SPOKEN_TIME_RANGE_REGEX.find(withoutUrls)?.let { match ->
        val startPeriod = match.groupValues[1]
        val rawStartHour = parseNumberOrChineseInt(match.groupValues[2]) ?: return@let
        if (rawStartHour !in 0..23) return@let
        val startMinute = parseSpokenMinute(
            half = match.groupValues[3],
            quarter = match.groupValues[4],
            minuteToken = match.groupValues[5],
        ) ?: return@let
        val startHour = applyDayPeriod(rawStartHour, startPeriod)
        val startTime = runCatching { LocalTime.of(startHour, startMinute) }.getOrNull() ?: return@let

        val endHourToken = match.groupValues[7]
        if (endHourToken.isNotEmpty()) {
            val endPeriod = match.groupValues[6].ifEmpty { startPeriod }
            val rawEndHour = parseNumberOrChineseInt(endHourToken)
            val endMinute = parseSpokenMinute(
                half = match.groupValues[8],
                quarter = match.groupValues[9],
                minuteToken = match.groupValues[10],
            )
            if (rawEndHour != null && rawEndHour in 0..23 && endMinute != null) {
                var endHour = applyDayPeriod(rawEndHour, endPeriod)
                if (match.groupValues[6].isEmpty() && endHour < startHour && rawEndHour in 1..11 && endHour + 12 <= 23) {
                    endHour += 12
                }
                val endTime = runCatching { LocalTime.of(endHour, endMinute) }.getOrNull()
                return startTime to endTime
            }
        }
        return startTime to null
    }

    return null
}

private fun parseSpokenMinute(half: String, quarter: String, minuteToken: String): Int? = when {
    half.isNotEmpty() -> 30
    quarter == "一刻" -> 15
    quarter == "三刻" -> 45
    minuteToken.isNotEmpty() -> parseNumberOrChineseInt(minuteToken)?.takeIf { it in 0..59 }
    else -> 0
}

private fun applyDayPeriod(hour: Int, period: String): Int = when (period) {
    "下午", "傍晚", "晚上", "今晚" -> if (hour in 1..11) hour + 12 else hour
    "中午" -> if (hour in 1..3) hour + 12 else hour
    "凌晨" -> if (hour == 12) 0 else hour
    else -> hour
}

private fun parseNumberOrChineseInt(token: String): Int? {
    val trimmed = token.trim()
    trimmed.toIntOrNull()?.let { return it }
    if (trimmed.isEmpty()) return null
    val digitMap = mapOf(
        '零' to 0, '〇' to 0,
        '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4,
        '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9,
    )
    if (trimmed == "十") return 10
    val tenIdx = trimmed.indexOf('十')
    if (tenIdx >= 0) {
        val tens = if (tenIdx == 0) 1 else digitMap[trimmed[0]] ?: return null
        val ones = if (tenIdx == trimmed.lastIndex) 0 else digitMap[trimmed[tenIdx + 1]] ?: return null
        return tens * 10 + ones
    }
    var acc = 0
    for (ch in trimmed) {
        val d = digitMap[ch] ?: return null
        acc = acc * 10 + d
    }
    return acc
}
