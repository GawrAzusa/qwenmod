package me.rerere.rikkahub.data

import android.content.Context
import android.content.SharedPreferences

/**
 * MOD r11: 定时提醒「到点让 AI 发消息」与天气工具的本地设置。
 * 全部存 SharedPreferences，跨进程/重启保留；不随助手切换。
 */
object WakePrefs {
    private const val PREFS = "wake_prefs"
    private const val KEY_AI_MESSAGE_ENABLED = "ai_message_enabled"
    private const val KEY_WEATHER_CITY = "weather_city"
    private const val KEY_WEATHER_LAT = "weather_lat"
    private const val KEY_WEATHER_LON = "weather_lon"
    private const val KEY_WEATHER_RESOLVED_NAME = "weather_resolved_name"
    private const val KEY_MORNING_BRIEFING_ENABLED = "morning_briefing_enabled"
    private const val KEY_MORNING_BRIEFING_FEEDS = "morning_briefing_feeds"

    const val MAX_MORNING_BRIEFING_FEEDS = 5

    data class WeatherCoords(
        val latitude: Double,
        val longitude: Double,
        val displayName: String,
    )

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 用户独占总闸：关闭后到点只发普通通知，AI 不发言（AI 无法改这个值） */
    fun aiMessageEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AI_MESSAGE_ENABLED, true)

    fun setAiMessageEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AI_MESSAGE_ENABLED, enabled).apply()
    }

    /** 默认城市（天气工具不传 city 时使用） */
    fun weatherCity(context: Context): String =
        prefs(context).getString(KEY_WEATHER_CITY, "")?.trim().orEmpty()

    fun setWeatherCity(context: Context, city: String) {
        val trimmed = city.trim()
        val old = weatherCity(context)
        val editor = prefs(context).edit().putString(KEY_WEATHER_CITY, trimmed)
        if (trimmed != old) {
            // 城市改了，旧坐标缓存作废
            editor.remove(KEY_WEATHER_LAT)
            editor.remove(KEY_WEATHER_LON)
            editor.remove(KEY_WEATHER_RESOLVED_NAME)
        }
        editor.apply()
    }

    /** 默认城市解析后的坐标缓存；城市为空或还没解析过时返回 null */
    fun weatherCoords(context: Context): WeatherCoords? {
        val p = prefs(context)
        val lat = p.getString(KEY_WEATHER_LAT, null)?.toDoubleOrNull() ?: return null
        val lon = p.getString(KEY_WEATHER_LON, null)?.toDoubleOrNull() ?: return null
        val name = p.getString(KEY_WEATHER_RESOLVED_NAME, null) ?: weatherCity(context)
        return WeatherCoords(lat, lon, name)
    }

    fun saveWeatherCoords(context: Context, coords: WeatherCoords) {
        prefs(context).edit()
            .putString(KEY_WEATHER_LAT, coords.latitude.toString())
            .putString(KEY_WEATHER_LON, coords.longitude.toString())
            .putString(KEY_WEATHER_RESOLVED_NAME, coords.displayName)
            .apply()
    }

    fun clearWeatherCoords(context: Context) {
        prefs(context).edit()
            .remove(KEY_WEATHER_LAT)
            .remove(KEY_WEATHER_LON)
            .remove(KEY_WEATHER_RESOLVED_NAME)
            .apply()
    }

    /** 唤醒晨报 RSS/Atom 摘要开关：默认严格关闭（false），开启且配置了订阅源才会联网拉取。 */
    fun morningBriefingEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_MORNING_BRIEFING_ENABLED, false)

    fun setMorningBriefingEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_MORNING_BRIEFING_ENABLED, enabled).apply()
    }

    /** 已配置的晨报 RSS/Atom 订阅源 URL 列表（去空白、去重、最多 5 个）。 */
    fun morningBriefingFeedUrls(context: Context): List<String> =
        normalizeFeedUrls(prefs(context).getString(KEY_MORNING_BRIEFING_FEEDS, null)?.lines().orEmpty())

    fun setMorningBriefingFeedUrls(context: Context, urls: List<String>) {
        prefs(context).edit()
            .putString(KEY_MORNING_BRIEFING_FEEDS, normalizeFeedUrls(urls).joinToString("\n"))
            .apply()
    }

    fun setMorningBriefingFeedsRaw(context: Context, raw: String) {
        setMorningBriefingFeedUrls(context, raw.lines())
    }

    internal fun normalizeFeedUrls(urls: Iterable<String>): List<String> =
        urls.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_MORNING_BRIEFING_FEEDS)
            .toList()
}
