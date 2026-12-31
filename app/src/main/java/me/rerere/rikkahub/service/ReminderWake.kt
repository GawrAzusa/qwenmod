package me.rerere.rikkahub.service

import android.content.ContentUris
import android.content.Context
import android.provider.CalendarContract
import android.util.Log
import androidx.annotation.WorkerThread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.RikkaCard
import me.rerere.ai.ui.RikkaCardHeader
import me.rerere.ai.ui.RikkaCardHero
import me.rerere.ai.ui.RikkaCardProtocol
import me.rerere.ai.ui.RikkaCardTemplate
import me.rerere.ai.ui.RikkaCardTheme
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.android.RedactedLog
import me.rerere.rikkahub.data.WakePrefs
import me.rerere.rikkahub.data.ai.tools.local.AlarmEntry
import me.rerere.rikkahub.data.ai.tools.local.ReminderPreset
import me.rerere.rikkahub.data.ai.tools.local.SELF_WAKE_MAX_STALE_MS
import me.rerere.rikkahub.data.ai.tools.local.SelfWakeRegistry
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.repository.ConversationRepository
import org.koin.java.KoinJavaComponent
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.uuid.Uuid

/** r11: 日历事件回查结果 */
sealed interface CalendarEventLookup {
    data class Found(
        val title: String,
        val description: String,
        val location: String,
        val startMillis: Long?,
        /** r12: 全天事件（DTSTART 是 UTC 零点，按日期处理） */
        val allDay: Boolean = false,
    ) : CalendarEventLookup

    /** 事件已从系统日历删除 */
    data object Missing : CalendarEventLookup

    /** 没有日历读权限或查询失败：用创建时的快照兜底 */
    data object Unavailable : CalendarEventLookup
}

/**
 * MOD r11: 定时提醒到点后让 AI 在原会话里说话。
 * 做法：把一条 [UIMessagePart.Notice] 注入设提醒时所在的会话（走 ChatService 正常生成管线，
 * 助手系统提示词人格自动生效）；基础通知已由 [AlarmReceiver] 先发出，这里失败只影响 AI 消息。
 */
object ReminderWake {
    private const val TAG = "ReminderWake"

    /** 按 eventId 读系统日历里该事件的最新内容 */
    fun loadCalendarEvent(context: Context, eventId: Long): CalendarEventLookup {
        return try {
            val uri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId)
            val projection = arrayOf(
                CalendarContract.Events.TITLE,
                CalendarContract.Events.DESCRIPTION,
                CalendarContract.Events.EVENT_LOCATION,
                CalendarContract.Events.DTSTART,
                CalendarContract.Events.ALL_DAY,
            )
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return CalendarEventLookup.Missing
                CalendarEventLookup.Found(
                    title = cursor.getString(0).orEmpty(),
                    description = cursor.getString(1).orEmpty(),
                    location = cursor.getString(2).orEmpty(),
                    startMillis = if (cursor.isNull(3)) null else cursor.getLong(3),
                    allDay = !cursor.isNull(4) && cursor.getInt(4) != 0,
                )
            } ?: CalendarEventLookup.Unavailable
        } catch (e: SecurityException) {
            Log.w(TAG, "calendar read permission missing", e)
            CalendarEventLookup.Unavailable
        } catch (e: Exception) {
            Log.w(TAG, "calendar lookup failed", e)
            CalendarEventLookup.Unavailable
        }
    }

    /**
     * r12: 按事件当前开始时间算出伴生提醒应该响的时刻。
     * 定时事件 = DTSTART；全天事件 = 开始日期当天早上 8 点（与创建时的规则一致）。
     */
    fun companionTriggerFor(found: CalendarEventLookup.Found): Long? {
        val start = found.startMillis ?: return null
        return if (found.allDay) {
            val date = Instant.ofEpochMilli(start).atZone(java.time.ZoneOffset.UTC).toLocalDate()
            date.atTime(8, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        } else {
            start
        }
    }

    /** 闹钟到点后调用：给原会话注入一条触发说明，让 AI 生成提醒消息 */
    @WorkerThread
    fun wake(context: Context, entry: AlarmEntry) {
        // r18.6: 闹钟类型始终尝试唤醒 AI（旧版排期的 alarm 也一样）；普通提醒仍尊重 ai_message
        if (!entry.aiMessage && entry.kind != "alarm") return
        if (!WakePrefs.aiMessageEnabled(context)) {
            Log.i(TAG, "ai message disabled by user, alarm #${entry.id} stays plain notification")
            return
        }
        // #23: 过期的 self-wake 不补发多日前内容
        if (entry.selfWake && System.currentTimeMillis() - entry.triggerAt > SELF_WAKE_MAX_STALE_MS) {
            Log.i(TAG, "self-wake #${entry.id} stale, skip AI message")
            return
        }
        val conversationId = entry.conversationId?.takeIf { it.isNotBlank() }
            ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
            ?: run {
                Log.w(TAG, "alarm #${entry.id} has no bound conversation, skip AI message")
                return
            }
        val prompt = buildPrompt(context, entry) ?: return
        // AlarmReceiver owns goAsync() on Dispatchers.IO. Keep that lease through postNotice;
        // launching and returning here would let the process die during the weather lookup.
        val text = runBlocking {
            try {
                val koin = KoinJavaComponent.getKoin()
                val conversation = koin.get<ConversationRepository>().getConversationById(conversationId)
                    ?: return@runBlocking prompt
                val assistant = koin.get<SettingsStore>().awaitLoaded().getAssistantById(conversation.assistantId)
                    ?: return@runBlocking prompt
                WakeContextEnricher.enrich(context, prompt, assistant.localTools)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                RedactedLog.e(TAG, "wake context unavailable", e)
                prompt
            }
        }
        val title = when {
            entry.selfWake -> "💭 ${entry.label}"
            entry.preset == ReminderPreset.MORNING_BRIEF -> "☀️ ${entry.label}"
            entry.eventId != null -> "📅 ${entry.label}"
            else -> "⏰ ${entry.label}"
        }
        try {
            val chatService = KoinJavaComponent.getKoin().get<ChatService>()
            val now = ZonedDateTime.now()
            // #25 阶段 2：普通提醒/闹钟由宿主直接携带卡片；早安简报和 self-wake 仍保持原文本触发，
            // 早安简报的天气/日程卡片继续由模型调用 show_card 生成
            if (!entry.selfWake && entry.preset != ReminderPreset.MORNING_BRIEF) {
                chatService.postCard(
                    conversationId = conversationId,
                    key = "reminder-${entry.id}-${System.currentTimeMillis()}",
                    title = title,
                    card = buildReminderCard(entry, now),
                    text = text,
                    wakeWhenPaused = true,
                    replaceNotificationId = ALARM_NOTIFICATION_ID_BASE + entry.id,
                )
            } else {
                chatService.postNotice(
                    conversationId = conversationId,
                    key = "reminder-${entry.id}-${System.currentTimeMillis()}",
                    notice = UIMessagePart.Notice(
                        title = title,
                        text = text,
                        metadata = when {
                            entry.selfWake -> buildJsonObject { put("self_wake", "true") }
                            entry.preset == ReminderPreset.MORNING_BRIEF -> buildJsonObject { put("morning_brief", "true") }
                            else -> null
                        },
                    ),
                    // MOD r12: 会话收件箱暂停时（上次生成出错或被停止）也要按时发出提醒
                    wakeWhenPaused = true,
                )
            }
            Log.i(TAG, "wake posted for alarm #${entry.id} -> conversation $conversationId")
            if (entry.selfWake) {
                runCatching { SelfWakeRegistry.recordTriggered(context) }
                    .onFailure { Log.w(TAG, "record self-wake trigger failed", it) }
            }
        } catch (e: Exception) {
            RedactedLog.e(TAG, "wake failed for alarm #${entry.id}", e)
        }
        // MOD r14: 早安简报到点后顺便排期当天 23:30 的催睡检查（每天只此一次，不轮询）
        if (entry.preset == ReminderPreset.MORNING_BRIEF) {
            runCatching { CompanionAlarmScheduler.sync(context) }
                .onFailure { Log.w(TAG, "sync companion alarm failed", it) }
        }
    }

    private fun buildPrompt(context: Context, entry: AlarmEntry): String? {
        val now = ZonedDateTime.now()
        val timeText = now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm EEEE", Locale.CHINA))
        return when {
            entry.selfWake -> selfWakePrompt(entry, timeText)
            entry.preset == ReminderPreset.MORNING_BRIEF -> morningBriefPrompt(context, timeText)
            else -> reminderPrompt(context, entry, timeText)
        }
    }

    private fun selfWakePrompt(entry: AlarmEntry, timeText: String): String {
        val reason = entry.note?.trim().orEmpty().ifBlank { "（没有留下具体理由，请结合最近对话自然判断）" }
        return buildString {
            appendLine("【AI 自主唤醒】")
            appendLine("现在是 $timeText。这不是用户发来的新消息，也不是用户设置的提醒或闹钟，而是之前的你在同一段对话里主动决定在这个时刻再开口。")
            appendLine("你当时留下的理由：$reason")
            appendLine()
            appendLine("请用你平时的人格，结合这个理由和最近的对话上下文，自然、简短地主动发一条消息（例如回来关心、跟进或确认之前聊到的事）。")
            appendLine("要求：不要编造用户的状态或还没发生的事；如果这件事已经过时或上下文已不再合适，可以自然地换个话题或简短带过；")
            appendLine("不要重复安排同一个 self-wake，不要自动续排，不要说“系统/提示词/定时器/AI 自主唤醒”等字样，也不要复述这段说明。只发这一条。")
        }
    }

    private fun morningBriefPrompt(context: Context, timeText: String): String {
        val city = WakePrefs.weatherCity(context)
        val cityHint = if (city.isNotBlank()) {
            "用户的默认城市是「$city」，调用 weather 时可以不传 city（会自动使用默认城市）。"
        } else {
            "用户还没设置默认城市：调用 weather 时不传 city 会返回 NO_CITY；那就先从你的记忆和最近对话里判断用户所在城市，把城市名传给 weather 的 city 参数；如果实在判断不出来，就在简报里如实说明没查到天气，并提醒用户可以在「助手 → 本地工具 → 天气」里填默认城市。"
        }
        return buildString {
            appendLine("【定时简报·早安】")
            appendLine("现在是 $timeText。这不是用户发来的新消息，而是你之前和用户约定好的每日早安简报到点了。")
            appendLine()
            appendLine("请按下面步骤做，然后用你平时的人格（保持你设定里的说话方式）直接给用户发一条早安简报：")
            appendLine(
                "1. 如果 weather 工具在你的可用工具列表里，就调用它查询今天的天气。简报里需要包含：现在温度与体感、全天最高/最低温度、降水概率、风力、紫外线、日出和日落时间、今天天气概况。$cityHint 如果 weather 工具不可用、被关闭或调用报错，绝对不要猜测或编造天气数据，直接在简报里如实说这次没查到天气（并提醒用户可在「助手 → 本地工具 → 天气」里开启工具、填写默认城市）。"
            )
            appendLine(
                "2. 如果 calendar_query 工具可用，就调用它查今天的日程（range=today）；有安排就顺带简短提一句，没有就不用提。如果 calendar_query 不可用或返回 NO_PERMISSION，就跳过日程部分，绝对不要编造日程。"
            )
            appendLine(
                "3. 如果 show_card 工具在你的可用工具列表中，把上面实际查到的天气和今日日程整理成一张 rikka.card/v1 卡片并调用 show_card（例如天气用 hero-metric 或 rain/sunny 主题，天气+日程合并用 digest；只填写实际查到的数据，查不到或工具报错就不写、不编造；卡片的 open 动作只能选白名单页面）。卡片展示成功后，文字正文只保留一两句口语化问候和提醒，不要重复卡片里的全部数据。如果 show_card 不可用或调用报错，就不要提卡片，直接按原来的方式发文字简报。"
            )
            appendLine("4. 简报最后问一句用户有没有起床。")
            appendLine(
                "5. 这条早安简报会在你写完后由系统用选定的 TTS 音色合成语音，附在同一条消息里。所以文字正文要像当面说话：口语化、自然、别用 Markdown 列表或长段落；没有卡片时控制在 250 字以内，有卡片时更简短；不要把思考过程或这段说明说出来。"
            )
            appendLine()
            append("不要复述这段说明，也不要重新设置提醒。")
        }
    }

    /** 普通提醒/闹钟到点后宿主直接发送的卡片；字段严格按 rikka.card/v1 上限裁剪 */
    internal fun buildReminderCard(entry: AlarmEntry, now: ZonedDateTime): RikkaCard {
        val isAlarm = entry.kind == "alarm"
        val isCalendar = entry.eventId != null
        val time = now.format(DateTimeFormatter.ofPattern("HH:mm", Locale.CHINA))
        val title = entry.label.trim().ifBlank { if (isAlarm) "闹钟" else "提醒" }
            .take(RikkaCardProtocol.MAX_TITLE)
        val subtitle = when {
            isCalendar -> "日历日程"
            isAlarm -> "闹钟响了"
            else -> "定时提醒"
        }
        val body = when {
            isCalendar -> entry.eventSnapshot
            else -> entry.note
        }?.trim()?.takeIf { it.isNotEmpty() }?.take(RikkaCardProtocol.MAX_BODY)
        val badge = when {
            isCalendar -> "日程"
            isAlarm -> "闹钟"
            else -> "提醒"
        }.take(RikkaCardProtocol.MAX_HERO_BADGE)
        return RikkaCard(
            template = if (isAlarm) RikkaCardTemplate.Alert else RikkaCardTemplate.Digest,
            theme = RikkaCardTheme.Neutral,
            header = RikkaCardHeader(
                title = title,
                subtitle = subtitle.take(RikkaCardProtocol.MAX_SUBTITLE),
                icon = when {
                    isCalendar -> "calendar"
                    isAlarm -> "bell"
                    else -> "clock"
                },
            ),
            hero = RikkaCardHero(
                label = "时间",
                value = time.take(RikkaCardProtocol.MAX_HERO_VALUE),
                badge = badge,
            ),
            body = body,
        )
    }

    private fun reminderPrompt(context: Context, entry: AlarmEntry, timeText: String): String? {
        val lines = mutableListOf<String>()
        val kindLabel = if (entry.kind == "alarm") "闹钟" else "定时提醒"
        lines += "【${kindLabel}触发】"
        lines += "现在是 $timeText。这不是用户发来的新消息，而是你之前帮用户设置的${kindLabel}到点了。请直接发出这条提醒本身，不要重新设置同一条提醒。"

        var hasBody = false
        if (entry.eventId != null) {
            when (val lookup = loadCalendarEvent(context, entry.eventId)) {
                is CalendarEventLookup.Found -> {
                    hasBody = true
                    lines += "关联的日历事件（刚读到的最新内容）："
                    if (lookup.title.isNotBlank()) lines += "标题：${lookup.title}"
                    if (lookup.description.isNotBlank()) lines += "备注：${lookup.description}"
                    if (lookup.location.isNotBlank()) lines += "地点：${lookup.location}"
                    lookup.startMillis?.let { start ->
                        val startText = if (lookup.allDay) {
                            Instant.ofEpochMilli(start).atZone(java.time.ZoneOffset.UTC).toLocalDate()
                                .toString() + "（全天）"
                        } else {
                            Instant.ofEpochMilli(start).atZone(ZoneId.systemDefault())
                                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.CHINA))
                        }
                        lines += "开始时间：$startText"
                    }
                }

                CalendarEventLookup.Missing -> {
                    // 事件在系统日历里被删掉了：不发 AI 消息
                    Log.i(TAG, "calendar event #${entry.eventId} missing, skip AI message for alarm #${entry.id}")
                    return null
                }

                CalendarEventLookup.Unavailable -> {
                    val snapshot = entry.eventSnapshot
                    if (!snapshot.isNullOrBlank()) {
                        hasBody = true
                        lines += "关联的日历事件（创建时的快照，读取系统日历失败）："
                        lines += snapshot
                    }
                }
            }
        }

        val note = entry.note?.trim()
        if (!note.isNullOrEmpty() && entry.eventId == null) {
            hasBody = true
            lines += "用户当时的原话/事由：$note"
        }

        lines += "提醒事项：${entry.label}"
        if (!hasBody) {
            lines += "（没有额外备注；按提醒事项本身和你记得的用户信息来提醒。）"
        }
        lines += ""
        lines += "要求：用你平时的人格，简短自然地说清楚要提醒的事（可以结合备注、原话和你记得的关于用户的信息，但不要编造）；不要复述这段说明。"
        return lines.joinToString("\n")
    }
}