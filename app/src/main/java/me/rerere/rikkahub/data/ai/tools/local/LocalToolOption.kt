package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
sealed class LocalToolOption {
    @Serializable
    @SerialName("javascript_engine")
    data object JavascriptEngine : LocalToolOption()

    @Serializable
    @SerialName("time_info")
    data object TimeInfo : LocalToolOption()

    @Serializable
    @SerialName("device_info")
    data object DeviceInfo : LocalToolOption()

    @Serializable
    @SerialName("clipboard")
    data object Clipboard : LocalToolOption()

    @Serializable
    @SerialName("tts")
    data object Tts : LocalToolOption()

    @Serializable
    @SerialName("ask_user")
    data object AskUser : LocalToolOption()

    @Serializable
    @SerialName("screen_time")
    data object ScreenTime : LocalToolOption()

    @Serializable
    @SerialName("calendar")
    data object Calendar : LocalToolOption()

    @Serializable
    @SerialName("chart_display")
    data object ChartDisplay : LocalToolOption()

    // MOD #25: AI 通用结构化卡片（默认关闭，仅用户手动开启）
    @Serializable
    @SerialName("show_card")
    data object ShowCard : LocalToolOption()

    @Serializable
    @SerialName("phone_use")
    data object PhoneUse : LocalToolOption()

    @Serializable
    @SerialName("system_settings")
    data object SystemSettings : LocalToolOption()

    @Serializable
    @SerialName("alarms")
    data object Alarms : LocalToolOption()

    @Serializable
    @SerialName("notifications")
    data object Notifications : LocalToolOption()

    @Serializable
    @SerialName("virtual_screen")
    data object VirtualScreen : LocalToolOption()

    @Serializable
    @SerialName("weather")
    data object Weather : LocalToolOption()

    // MOD r18.5: 基于 Shizuku 的 ADB shell（默认不在任何助手的 localTools 中，即默认关闭）
    @Serializable
    @SerialName("shizuku_shell")
    data object ShizukuShell : LocalToolOption()

    // MOD r20: 媒体控制（读取 MediaSession / 媒体按键）
    @Serializable
    @SerialName("media_control")
    data object MediaControl : LocalToolOption()

    // MOD r20: 文件与相册检索（MediaStore 图片/视频/文件）
    @Serializable
    @SerialName("file_search")
    data object FileSearch : LocalToolOption()

    // MOD #23: AI 自主唤醒未来自己（默认关闭，仅用户可开启）
    @Serializable
    @SerialName("self_wake")
    data object SelfWake : LocalToolOption()

    @Serializable
    @SerialName("image_generation")
    data object ImageGeneration : LocalToolOption()

    @Serializable
    @SerialName("web_browser")
    data object WebBrowser : LocalToolOption()

    @Serializable
    @SerialName("nutrition_health")
    data object NutritionHealth : LocalToolOption()
}
