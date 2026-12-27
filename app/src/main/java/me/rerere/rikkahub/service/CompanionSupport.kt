package me.rerere.rikkahub.service

import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.ui.ImageGenSize
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.android.RedactedLog
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getSelectedTTSProvider
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.tts.model.AudioFormat
import me.rerere.tts.model.TTSRequest
import me.rerere.tts.provider.TTSManager
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import kotlin.uuid.Uuid

private const val TAG = "CompanionSupport"

/** MOD r14: “千问大小姐的日常”的本地状态（只存最近日期，不存内容） */
internal object CompanionPrefs {
    private const val PREFS = "companion_prefs"
    private const val KEY_LAST_PHOTO_DATE = "last_photo_date"
    private const val KEY_LAST_NUDGE_DATE = "last_nudge_date"
    private const val KEY_DAILY_CONVERSATION_ID = "daily_conversation_id"
    private const val KEY_WATCH_CONVERSATION_PREFIX = "watch_conversation_"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun lastPhotoDate(context: Context): String? =
        prefs(context).getString(KEY_LAST_PHOTO_DATE, null)

    fun markPhotoSent(context: Context, date: String) {
        prefs(context).edit().putString(KEY_LAST_PHOTO_DATE, date).apply()
    }

    fun lastNudgeDate(context: Context): String? =
        prefs(context).getString(KEY_LAST_NUDGE_DATE, null)

    fun markNudgeSent(context: Context, date: String) {
        prefs(context).edit().putString(KEY_LAST_NUDGE_DATE, date).apply()
    }

    /** 没有早安简报时，23:30 催睡发到这个固定的「日常」会话里（首次用到时生成，后续复用） */
    fun dailyConversationId(context: Context): Uuid {
        val prefs = prefs(context)
        val raw = prefs.getString(KEY_DAILY_CONVERSATION_ID, null)
        val parsed = raw?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        if (parsed != null) return parsed
        val created = Uuid.random()
        prefs.edit().putString(KEY_DAILY_CONVERSATION_ID, created.toString()).apply()
        return created
    }

    /** MOD r17: 每个助手固定一个「AI 陪看」会话，陪看结束总结写入这里，下次也能翻到前情 */
    fun companionConversationId(context: Context, assistantId: Uuid): Uuid {
        val prefs = prefs(context)
        val key = KEY_WATCH_CONVERSATION_PREFIX + assistantId
        val raw = prefs.getString(key, null)
        val parsed = raw?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        if (parsed != null) return parsed
        val created = Uuid.random()
        prefs.edit().putString(key, created.toString()).apply()
        return created
    }
}

/**
 * MOD r14: 早安简报完成后附带：
 * 1) 把 AI 的文字用当前 TTS 音色合成语音，作为 Audio part 塞进同一条助手消息；
 * 2) 偶尔（约 22%、间隔至少 2 天）生成一张日常照片，作为下一条助手消息发在图里。
 */
internal object CompanionContent {
    private const val MAX_VOICE_CHARS = 500

    // MOD r18: 随聊语音消息气泡，像早安语音那样短一点：目标 60～90 字，硬上限 100 字
    private const val MAX_VOICE_BUBBLE_CHARS = 100
    private const val MIN_SENTENCE_CUT_CHARS = 30
    private const val PHOTO_CHANCE = 0.22f
    private const val MIN_PHOTO_GAP_DAYS = 2L

    suspend fun attachMorningVoice(
        ttsManager: TTSManager,
        settings: Settings,
        filesManager: FilesManager,
        session: ConversationSession,
        replyNodeId: Uuid,
    ): Boolean {
        val message = session.state.value.messageNodes
            .firstOrNull { it.id == replyNodeId }?.currentMessage ?: return false
        val text = message.parts.filterIsInstance<UIMessagePart.Text>()
            .joinToString("\n") { it.text }.trim()
            .take(MAX_VOICE_CHARS)
        if (text.isBlank()) return false
        val uri = synthesizeVoiceFile(
            ttsManager = ttsManager,
            settings = settings,
            filesManager = filesManager,
            text = text,
            filePrefix = "morning_voice",
            timeoutMs = 45_000,
        ) ?: return false

        val audio = UIMessagePart.Audio(url = uri)
        session.update { conversation ->
            val latestMessage = conversation.messageNodes
                .firstOrNull { it.id == replyNodeId }?.currentMessage ?: message
            conversation.upsertMessage(
                replyNodeId,
                latestMessage.copy(parts = latestMessage.parts + audio),
            )
        }
        Log.i(TAG, "morning voice attached")
        return true
    }

    /**
     * MOD r18: 把当前助手消息的文字用 TTS 合成语音，作为 Audio part 附在同一条回复里（可播放语音气泡）。
     * 文本按“早安语音那样再短一点”处理：60～90 字目标、硬上限 100 字，超长优先按句末标点截断。
     */
    suspend fun attachVoiceBubble(
        ttsManager: TTSManager,
        settings: Settings,
        filesManager: FilesManager,
        session: ConversationSession,
        replyNodeId: Uuid,
    ): Boolean {
        val message = session.state.value.messageNodes
            .firstOrNull { it.id == replyNodeId }?.currentMessage ?: return false
        if (message.parts.any { it is UIMessagePart.Audio }) return true
        val rawText = message.parts.filterIsInstance<UIMessagePart.Text>()
            .joinToString("\n") { it.text }
        val text = prepareVoiceBubbleText(rawText)
        if (text.isBlank()) {
            Log.w(TAG, "voice bubble skipped: empty reply text")
            return false
        }
        val uri = synthesizeVoiceFile(
            ttsManager = ttsManager,
            settings = settings,
            filesManager = filesManager,
            text = text,
            filePrefix = "voice_message",
            timeoutMs = 30_000,
        ) ?: return false

        val audio = UIMessagePart.Audio(url = uri)
        var attached = false
        session.update { conversation ->
            val latestMessage = conversation.messageNodes
                .firstOrNull { it.id == replyNodeId }?.currentMessage
                ?: return@update conversation
            if (latestMessage.parts.any { it is UIMessagePart.Audio }) {
                conversation
            } else {
                // MOD r18.3: 展示文字与语音保持一致，统一为清洗/截断后的口语文本，避免模型超字时“文字很长、语音截断”
                val parts = buildList {
                    var textInserted = false
                    latestMessage.parts.forEach { part ->
                        if (part is UIMessagePart.Text) {
                            if (!textInserted) {
                                add(UIMessagePart.Text(text))
                                textInserted = true
                            }
                        } else {
                            add(part)
                        }
                    }
                    if (!textInserted) add(UIMessagePart.Text(text))
                    add(audio)
                }
                attached = true
                conversation.upsertMessage(
                    replyNodeId,
                    latestMessage.copy(parts = parts),
                )
            }
        }
        if (attached) {
            Log.i(TAG, "voice bubble attached: ${text.length} chars")
        } else {
            Log.w(TAG, "voice bubble skipped: reply message not found")
        }
        return attached
    }

    internal fun prepareVoiceBubbleText(raw: String): String {
        var text = raw.trim()
        if (text.isEmpty()) return ""
        text = text
            .replace(Regex("```[\\s\\S]*?```"), " ")
            .replace(Regex("!\\[[^\\]]*\\]\\([^)]*\\)"), " ")
            .replace(Regex("\\[([^\\]]+)\\]\\([^)]*\\)"), "$1")
            .replace(Regex("https?://\\S+"), " ")
            .lines()
            .map { line -> line.trim().trimStart('-', '*', '•', '#', '>').trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" ")
            .replace(Regex("[*_`#>]+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (text.length <= MAX_VOICE_BUBBLE_CHARS) return text
        val safeEnd = if (Character.isHighSurrogate(text[MAX_VOICE_BUBBLE_CHARS - 1])) {
            MAX_VOICE_BUBBLE_CHARS - 1
        } else {
            MAX_VOICE_BUBBLE_CHARS
        }
        val slice = text.substring(0, safeEnd).trim()
        val cut = slice.indexOfLast { it in "。！？!?；;." }
        if (cut >= MIN_SENTENCE_CUT_CHARS) {
            return slice.substring(0, cut + 1).trim()
        }
        return slice.trimEnd('，', ',', '、', '：', ':')
    }

    private suspend fun synthesizeVoiceFile(
        ttsManager: TTSManager,
        settings: Settings,
        filesManager: FilesManager,
        text: String,
        filePrefix: String,
        timeoutMs: Long,
    ): String? {
        val provider = settings.getSelectedTTSProvider() ?: return null
        val response = try {
            withTimeout(timeoutMs) {
                withContext(Dispatchers.IO) {
                    val chunks = ttsManager.generateSpeech(provider, TTSRequest(text)).toList()
                    val format = chunks.firstOrNull()?.format ?: AudioFormat.MP3
                    val sampleRate = chunks.firstNotNullOfOrNull { it.sampleRate } ?: 24000
                    val out = ByteArrayOutputStream()
                    chunks.forEach { out.write(it.data) }
                    val raw = out.toByteArray()
                    Triple(
                        if (format == AudioFormat.PCM) pcmToWav(raw, sampleRate) else raw,
                        format,
                        sampleRate,
                    )
                }
            }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            Log.w(TAG, "$filePrefix synthesis timed out")
            null
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            RedactedLog.w(TAG, "$filePrefix synthesis failed", e)
            null
        } ?: return null

        val (bytes, format, _) = response
        if (bytes.isEmpty()) return null
        val (ext, mime) = when (format) {
            AudioFormat.PCM, AudioFormat.WAV -> "wav" to "audio/wav"
            AudioFormat.OGG -> "ogg" to "audio/ogg"
            AudioFormat.AAC -> "aac" to "audio/aac"
            AudioFormat.OPUS -> "opus" to "audio/opus"
            AudioFormat.MP3 -> "mp3" to "audio/mpeg"
        }
        return runCatching {
            filesManager.createChatFilesByByteArrays(
                byteArrays = listOf(bytes),
                displayName = "$filePrefix.$ext",
                mimeType = mime,
            ).firstOrNull()?.toString()
        }.onFailure { Log.w(TAG, "save $filePrefix failed", it) }.getOrNull()
    }

    suspend fun maybeAppendDailyPhoto(
        context: Context,
        providerManager: ProviderManager,
        settings: Settings,
        filesManager: FilesManager,
        session: ConversationSession,
    ): Boolean {
        val today = LocalDate.now()
        if (CompanionPrefs.lastPhotoDate(context) == today.toString()) return false
        val last = runCatching { CompanionPrefs.lastPhotoDate(context)?.let(LocalDate::parse) }.getOrNull()
        if (last != null && ChronoUnit.DAYS.between(last, today) < MIN_PHOTO_GAP_DAYS) return false
        if (kotlin.random.Random.nextFloat() > PHOTO_CHANCE) return false

        val model = settings.findModelById(settings.imageGenerationModelId) ?: return false
        val provider = model.findProvider(settings.providers) ?: return false
        val scene = listOf("selfie", "sky", "coffee").random()
        val prompt = when (scene) {
            "selfie" -> "二次元插画风格，像手机自拍的日常生活照：一位蓝发少女对着镜头轻轻挥手，柔和自然光，生活感，简洁背景，真实手机摄影质感，不要文字水印"
            "sky" -> "从窗边拍到的今日天空，晴朗云层和柔和阳光，生活随手拍，真实摄影质感，不要文字水印"
            else -> "桌边一杯刚做好的咖啡和晨光，生活随手拍，温暖安静，真实摄影质感，不要文字水印"
        }
        val caption = when (scene) {
            "selfie" -> "拍张照给你看看，今天的我也精神满满。早安。"
            "sky" -> "今天的天色不错，分你一半。早安。"
            else -> "咖啡先替你喝一口，快起来啦。"
        }

        val item = try {
            withTimeout(90_000) {
                val params = ImageGenerationParams(
                    model = model,
                    prompt = prompt,
                    numOfImages = 1,
                    size = ImageGenSize.AUTO.value,
                    customHeaders = model.customHeaders,
                    customBody = model.customBodies,
                )
                providerManager.getProviderByType(provider)
                    .generateImage(provider, params)
                    .toList()
                    .firstOrNull { !it.partial && it.data.isNotBlank() }
            }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            Log.w(TAG, "daily photo generation timed out")
            null
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            RedactedLog.w(TAG, "daily photo generation failed", e)
            null
        } ?: return false

        val raw = if (item.data.startsWith("data:image")) item.data.substringAfter("base64,") else item.data
        val bytes = runCatching { Base64.decode(raw, Base64.DEFAULT) }.getOrNull() ?: return false
        if (bytes.isEmpty()) return false
        val mime = item.mimeType.ifBlank { "image/png" }
        val uri = runCatching {
            filesManager.createChatFilesByByteArrays(
                byteArrays = listOf(bytes),
                displayName = if (mime.contains("jpeg")) "daily_moment.jpg" else "daily_moment.png",
                mimeType = mime,
            ).firstOrNull()
        }.onFailure { Log.w(TAG, "save daily photo failed", it) }.getOrNull() ?: return false

        val photoMessage = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Image(url = uri.toString()),
                UIMessagePart.Text(caption),
            ),
        )
        session.update { conversation ->
            conversation.copy(messageNodes = conversation.messageNodes + photoMessage.toMessageNode())
        }
        CompanionPrefs.markPhotoSent(context, today.toString())
        Log.i(TAG, "daily photo appended ($scene)")
        return true
    }

    private fun pcmToWav(pcm: ByteArray, sampleRate: Int, channels: Int = 1, bitsPerSample: Int = 16): ByteArray {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val out = ByteArrayOutputStream()
        fun intBytes(v: Int) = byteArrayOf(
            (v and 0xFF).toByte(),
            ((v shr 8) and 0xFF).toByte(),
            ((v shr 16) and 0xFF).toByte(),
            ((v shr 24) and 0xFF).toByte(),
        )
        fun shortBytes(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())
        out.write("RIFF".toByteArray())
        out.write(intBytes(36 + pcm.size))
        out.write("WAVE".toByteArray())
        out.write("fmt ".toByteArray())
        out.write(intBytes(16))
        out.write(shortBytes(1))
        out.write(shortBytes(channels))
        out.write(intBytes(sampleRate))
        out.write(intBytes(byteRate))
        out.write(shortBytes(channels * bitsPerSample / 8))
        out.write(shortBytes(bitsPerSample))
        out.write("data".toByteArray())
        out.write(intBytes(pcm.size))
        out.write(pcm)
        return out.toByteArray()
    }
}

/**
 * MOD r14: 23:30 催睡。不是轮询：每天只排一次精确闹钟，到点判断一次屏幕是否亮着；
 * 屏幕灭了就静默跳过，亮着才给绑定会话发提醒，发完再排下一天。
 */
internal object CompanionAlarmScheduler {
    private const val REQUEST_CODE = 0x534C
    private const val ACTION_SLEEP_NUDGE = "me.rerere.rikkahub.action.COMPANION_SLEEP_NUDGE"
    private const val EXTRA_CONVERSATION_ID = "conversation_id"
    private const val HOUR = 23
    private const val MINUTE = 30

    fun sync(context: Context) {
        // 绑定了早安简报就发到早安会话；没设早安简报也会在固定日常会话里催睡，不强制依赖早安简报
        val entry = me.rerere.rikkahub.data.ai.tools.local.AlarmRegistry.load(context)
            .firstOrNull {
                it.preset == me.rerere.rikkahub.data.ai.tools.local.ReminderPreset.MORNING_BRIEF &&
                    !it.conversationId.isNullOrBlank()
            }
        val target = entry?.conversationId ?: CompanionPrefs.dailyConversationId(context).toString()
        scheduleNext(context, target)
    }

    fun scheduleNext(context: Context, conversationId: String) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val triggerAt = nextTriggerAt(System.currentTimeMillis())
        val pending = pendingIntent(context, conversationId)
        val canExact = Build.VERSION.SDK_INT < 31 || alarmManager.canScheduleExactAlarms()
        runCatching {
            if (canExact) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
            }
        }.onFailure { Log.w(TAG, "schedule sleep nudge failed", it) }
    }

    fun cancel(context: Context) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val intent = Intent(context, CompanionAlarmReceiver::class.java).setAction(ACTION_SLEEP_NUDGE)
        val pending = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        )
        if (pending != null) {
            runCatching { alarmManager?.cancel(pending) }
            runCatching { pending.cancel() }
        }
    }

    private fun pendingIntent(context: Context, conversationId: String): PendingIntent {
        val intent = Intent(context, CompanionAlarmReceiver::class.java).apply {
            action = ACTION_SLEEP_NUDGE
            putExtra(EXTRA_CONVERSATION_ID, conversationId)
        }
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun nextTriggerAt(now: Long): Long {
        val zone = ZoneId.systemDefault()
        var target = ZonedDateTime.now(zone).toLocalDate().atTime(HOUR, MINUTE).atZone(zone)
        if (target.toInstant().toEpochMilli() <= now) {
            target = target.plusDays(1)
        }
        return target.toInstant().toEpochMilli()
    }

    fun conversationId(intent: Intent): String? =
        intent.getStringExtra(EXTRA_CONVERSATION_ID)?.takeIf { it.isNotBlank() }
}

/** 23:30 到点：屏幕亮着且未锁屏才发催睡，发完无论如何都排下一天 */
class CompanionAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val conversationId = CompanionAlarmScheduler.conversationId(intent) ?: return
        val pending = goAsync()
        val appContext = context.applicationContext
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            var shouldReschedule = true
            try {
                val today = LocalDate.now().toString()
                val dailyId = CompanionPrefs.dailyConversationId(appContext).toString()
                // 只有确实没有任何催睡目标（既不是日常会话、早安简报也没了）时才停止
                val hasMorningBrief =
                    conversationId == dailyId ||
                        me.rerere.rikkahub.data.ai.tools.local.AlarmRegistry.load(appContext).any {
                            it.preset == me.rerere.rikkahub.data.ai.tools.local.ReminderPreset.MORNING_BRIEF &&
                                it.conversationId == conversationId
                        }
                if (!hasMorningBrief) {
                    // 早安简报被取消/换了会话：改发到固定日常会话，不再停掉整个催睡
                    shouldReschedule = false
                    CompanionAlarmScheduler.scheduleNext(appContext, dailyId)
                    Log.i(TAG, "sleep nudge retargeted to daily conversation")
                    return@launch
                }
                val power = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                val keyguard = appContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                val interactive = power?.isInteractive == true
                val locked = keyguard?.isKeyguardLocked == true
                if (interactive && !locked && CompanionPrefs.lastNudgeDate(appContext) != today) {
                    val battery = appContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
                    val charging = battery?.isCharging == true
                    val chatService = org.koin.java.KoinJavaComponent.getKoin().get<ChatService>()
                    val targetId = Uuid.parse(conversationId)
                    // 目标可能是首次使用的固定日常会话：先在内存里建好，通知才能发进去；后台入口不切换当前助手
                    chatService.ensureConversationLoaded(targetId)
                    chatService.postNotice(
                        conversationId = targetId,
                        key = "companion-sleep-$today",
                        notice = UIMessagePart.Notice(
                            title = "🌙 催睡",
                            text = "现在是 23:30。系统刚检测到用户手机屏幕还亮着" +
                                (if (charging) "，而且正在充电" else "") +
                                "，说明用户还没睡。请用你平时的人格，简短自然、带一点关心和督促地催用户去睡觉" +
                                "（1～3 句即可，不要说教，也不要复述这段说明）。",
                            metadata = buildJsonObject {
                                put("companion_sleep_nudge", "true")
                            },
                        ),
                        wakeWhenPaused = true,
                    )
                    CompanionPrefs.markNudgeSent(appContext, today)
                    Log.i(TAG, "sleep nudge posted to $conversationId")
                } else {
                    Log.i(TAG, "sleep nudge skipped (interactive=$interactive locked=$locked)")
                }
            } catch (e: Exception) {
                Log.w(TAG, "sleep nudge failed", e)
            } finally {
                if (shouldReschedule) {
                    runCatching { CompanionAlarmScheduler.scheduleNext(appContext, conversationId) }
                }
                pending.finish()
            }
        }
    }
}
