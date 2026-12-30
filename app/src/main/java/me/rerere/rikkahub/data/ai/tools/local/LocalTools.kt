package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.phoneuse.PhoneUseManager
import me.rerere.rikkahub.phoneuse.isFloatingChatWindowOn
import me.rerere.rikkahub.phoneuse.isPhoneUseCheckedInSystem
import me.rerere.rikkahub.vscreen.VirtualScreenManager
import me.rerere.tts.provider.TTSManager
import org.koin.java.KoinJavaComponent.getKoin
import kotlin.uuid.Uuid

class LocalTools(
    private val context: Context,
    private val eventBus: AppEventBus,
    private val ttsManager: TTSManager,
    private val settingsStore: SettingsStore,
    private val phoneUseManager: PhoneUseManager,
    private val filesManager: FilesManager,
    private val virtualScreenManager: VirtualScreenManager,
    private val preferredModelIdProvider: () -> String? = { null },
) {
    val javascriptTool by lazy { buildJavascriptTool() }

    val timeTool by lazy { buildTimeInfoTool() }

    val deviceInfoTool by lazy { buildDeviceInfoTool(context) }

    val clipboardTool by lazy { buildClipboardTool(context) }

    val ttsTool by lazy { buildTextToSpeechTool(eventBus, ttsManager, settingsStore) }

    val askUserTool by lazy { buildAskUserTool() }

    val screenTimeTool by lazy { buildScreenTimeTool(context, eventBus) }

    val calendarQueryTool by lazy { buildCalendarQueryTool(context) }

    // r11: calendar_create 需要知道所在会话（日历伴生提醒到点回原会话由 AI 发言），按轮创建，见 getTools

    val chartDisplayTool by lazy { buildChartDisplayTool() }

    // MOD #25: 通用结构化卡片
    val showCardTool by lazy { buildShowCardTool() }

    val systemSettingsTool by lazy { buildSystemSettingsTool(context) }

    val notificationTool by lazy { buildNotificationTool(context) }

    val weatherTool by lazy { buildWeatherTool(context) }

    // MOD r14: 通知栏点按读屏，不用悬浮球

    val phoneUseTool by lazy {
        buildPhoneUseTool(
            manager = phoneUseManager,
            isFloatingWindowOn = { isFloatingChatWindowOn(context, settingsStore.settingsFlow.value) },
            isCheckedInSystem = { isPhoneUseCheckedInSystem(context) },
            saveScreenshot = { bytes ->
                filesManager.createChatFilesByByteArrays(
                    byteArrays = listOf(bytes),
                    displayName = "screenshot.jpg",
                    mimeType = "image/jpeg",
                ).first().toString()
            },
        )
    }

    val virtualScreenTool by lazy {
        buildVirtualScreenTool(
            manager = virtualScreenManager,
            saveScreenshot = { bytes ->
                filesManager.createChatFilesByByteArrays(
                    byteArrays = listOf(bytes),
                    displayName = "vscreen.png",
                    mimeType = "image/png",
                ).first().toString()
            },
        )
    }

    // MOD r18.5: Shizuku ADB shell（默认关闭，只有助手本地工具里显式开启才会提供）
    // MOD r18.9: 改为 shell-uid UserService 执行（弃用会挂死的 Shizuku.newProcess 反射）
    val shizukuShellTool by lazy { buildShizukuShellTool(context) }

    // MOD r20: 媒体控制与文件/相册检索
    val mediaControlTool by lazy { buildMediaControlTool(context) }

    val fileSearchTool by lazy { buildFileSearchTool(context) }

    val webBrowserTool by lazy { buildBrowserAutomationTool(context) }

    val nutritionHealthTool by lazy { buildNutritionHealthTool(context) }

    val imageGenerationTool by lazy {
        buildImageGenerationTool(
            providers = { settingsStore.awaitLoaded().mediaGenerationProviders },
            preferredModelIdProvider = preferredModelIdProvider,
            manager = getKoin().get(),
            client = getKoin().get(),
            saveImage = { bytes, mimeType ->
                filesManager.createChatFilesByByteArrays(
                    byteArrays = listOf(bytes),
                    displayName = "generated",
                    mimeType = mimeType,
                ).single().toString()
            },
        )
    }

    fun getTools(
        options: List<LocalToolOption>,
        conversationId: Uuid? = null,
        assistantId: String? = null,
    ): List<Tool> {
        val tools = mutableListOf<Tool>()
        if (options.contains(LocalToolOption.JavascriptEngine)) {
            tools.add(javascriptTool)
        }
        if (options.contains(LocalToolOption.TimeInfo)) {
            tools.add(timeTool)
        }
        if (options.contains(LocalToolOption.DeviceInfo)) {
            tools.add(deviceInfoTool)
        }
        if (options.contains(LocalToolOption.Clipboard)) {
            tools.add(clipboardTool)
        }
        if (options.contains(LocalToolOption.Tts)) {
            tools.add(ttsTool)
        }
        if (options.contains(LocalToolOption.AskUser)) {
            tools.add(askUserTool)
        }
        if (options.contains(LocalToolOption.ScreenTime)) {
            tools.add(screenTimeTool)
        }
        if (options.contains(LocalToolOption.Calendar)) {
            tools.add(calendarQueryTool)
            tools.add(buildCalendarCreateTool(context, conversationId))
            // MOD r20: 日历增强——修改 / 删除事件
            tools.add(buildCalendarUpdateTool(context))
            tools.add(buildCalendarDeleteTool(context))
        }
        if (options.contains(LocalToolOption.ChartDisplay)) {
            tools.add(chartDisplayTool)
        }
        // MOD #25: 默认关闭；用户在助手中手动开启后才向模型提供 show_card
        if (options.contains(LocalToolOption.ShowCard)) {
            tools.add(showCardTool)
        }
        if (options.contains(LocalToolOption.SystemSettings)) {
            tools.add(systemSettingsTool)
        }
        // 系统时钟和应用内提醒共用一个开关；按轮绑定 AI 提醒的目标会话。
        if (LocalToolOption.Alarms in options) {
            tools.add(buildAlarmTool(context, conversationId))
        }
        // MOD #23: AI 自主唤醒未来自己（默认关闭，只在助手显式开启时提供）
        if (options.contains(LocalToolOption.SelfWake)) {
            tools.add(
                buildSelfWakeTool(
                    context = context,
                    conversationId = conversationId,
                    assistantId = assistantId,
                    assistantEnabled = {
                        assistantId != null && settingsStore.settingsFlow.value.assistants
                            .any { it.id.toString() == assistantId && LocalToolOption.SelfWake in it.localTools }
                    },
                )
            )
        }
        if (options.contains(LocalToolOption.Notifications)) {
            tools.add(notificationTool)
        }
        // MOD r20: 媒体控制与文件/相册检索
        if (options.contains(LocalToolOption.MediaControl)) {
            tools.add(mediaControlTool)
        }
        if (options.contains(LocalToolOption.FileSearch)) {
            tools.add(fileSearchTool)
        }
        if (options.contains(LocalToolOption.ImageGeneration)) {
            tools.add(imageGenerationTool)
        }
        if (options.contains(LocalToolOption.Weather)) {
            tools.add(weatherTool)
        }
        if (options.contains(LocalToolOption.WebBrowser)) {
            tools.add(webBrowserTool)
        }
        if (options.contains(LocalToolOption.NutritionHealth)) {
            tools.add(nutritionHealthTool)
        }
        if (options.contains(LocalToolOption.VirtualScreen)) {
            tools.add(virtualScreenTool)
        }
        if (options.contains(LocalToolOption.ShizukuShell)) {
            tools.add(shizukuShellTool)
        }
        // 不支持的渠道和系统版本上，之前在别处开过（比如导入的备份）也不提供
        if (options.contains(LocalToolOption.PhoneUse) && PhoneUseManager.isSupported) {
            tools.add(phoneUseTool)
        }
        // MOD r25 (F-RTOOLS-2)：这几项之前无论用户开关如何都无条件注册，
        // 结果是关掉「手机操作 / 语音」之后 AI 依然能读屏、录制技能、发语音气泡。
        if (PhoneUseManager.isSupported && options.contains(LocalToolOption.PhoneUse)) {
            tools.add(buildScreenPeekTool(context, conversationId))
            // MOD r15: 手机技能录制回放（演示一次，之后 AI 自己点；回放对不上交还模型）
            tools.add(buildSkillManagerTool(context, virtualScreenManager))
        }
        // MOD r18: 随时让 AI 发一条语音消息气泡（先生成文字、本轮结束后 TTS 合成并附 Audio part）
        if (options.contains(LocalToolOption.Tts)) {
            tools.add(buildVoiceMessageTool(conversationId, settingsStore))
        }
        return tools.map { it.withLocalExecutionPolicy() }
    }
}

// Calendar mutations are separate tools. Weather uses ConcurrentHashMap caches and a
// read-through coordinate cache persisted via thread-safe SharedPreferences.Editor.apply().
internal fun Tool.withLocalExecutionPolicy(): Tool = when (name) {
    "get_time_info", "get_device_info", "calendar_query", "search_files", "weather" -> copy(isReadOnlySafe = true)
    "shizuku_shell" -> copy(timeoutMillis = 90_000L) // Binding and command batch
    "generate_image" -> copy(timeoutMillis = 720_000L) // Generation plus download and save
    else -> this
}
