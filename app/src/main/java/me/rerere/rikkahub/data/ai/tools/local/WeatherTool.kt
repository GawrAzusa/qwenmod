package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.WakePrefs
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.round

// MOD r11: 天气本地工具，数据源 Open-Meteo（免费、免 key，国内直连实测可通）。
private const val GEOCODING_URL = "https://geocoding-api.open-meteo.com/v1/search"
private const val FORECAST_URL = "https://api.open-meteo.com/v1/forecast"

private const val FORECAST_CACHE_TTL_MS = 10 * 60 * 1000L
private val geoCache = ConcurrentHashMap<String, WakePrefs.WeatherCoords>()
// r13: 同一地点+天数 10 分钟内复用天气结果，避免 AI 连续多次调用时重复请求/长时间等待
private val forecastCache = ConcurrentHashMap<String, Pair<Long, JsonObject>>()

internal fun buildWeatherTool(context: Context): Tool = Tool(
    name = "weather",
    description = """
        Query real-time weather and daily forecast (Open-Meteo) for a city.
        Returns current temperature / feels-like / humidity / weather / wind; today's summary
        (weather, max/min temperature, precipitation probability and amount, max wind, UV index,
        sunrise, sunset, day length); a 3-hourly overview of today; and the following days when days > 1.
        city: Chinese or English city name, e.g. "郑州". Omit it to use the default city saved in the assistant local tools settings.
        If it returns error NO_CITY, pass the city explicitly; if WEATHER_UNAVAILABLE, tell the user the weather could not be fetched.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("city", buildJsonObject {
                    put("type", "string")
                    put("description", "City name (Chinese or English). Omit to use the saved default city.")
                })
                put("days", buildJsonObject {
                    put("type", "integer")
                    put("description", "Forecast days, 1-7. Default 1.")
                })
            }
        )
    },
    execute = { args ->
        val params = args.jsonObject
        val cityArg = params["city"]?.jsonPrimitive?.contentOrNull?.trim()?.ifBlank { null }
        val days = (params["days"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 1).coerceIn(1, 7)
        listOf(UIMessagePart.Text(fetchWeather(context, cityArg, days).toString()))
    }
)

private sealed interface GeoResult {
    data class Ok(val coords: WakePrefs.WeatherCoords) : GeoResult
    data class Err(val code: String, val message: String) : GeoResult
}

private fun fetchWeather(context: Context, cityArg: String?, days: Int): JsonObject {
    val coords = when (val result = resolveCoords(context, cityArg)) {
        is GeoResult.Ok -> result.coords
        is GeoResult.Err -> return buildJsonObject {
            put("error", result.code)
            put("message", result.message)
        }
    }
    val cacheKey = "${coords.latitude},${coords.longitude},$days"
    val now = System.currentTimeMillis()
    forecastCache[cacheKey]?.let { (cachedAt, value) ->
        if (now - cachedAt in 0 until FORECAST_CACHE_TTL_MS) return value
    }
    val url = buildString {
        append(FORECAST_URL)
        append("?latitude=").append(String.format(java.util.Locale.US, "%.4f", coords.latitude))
        append("&longitude=").append(String.format(java.util.Locale.US, "%.4f", coords.longitude))
        append("&timezone=auto")
        append("&forecast_days=").append(days)
        append("&current=temperature_2m,relative_humidity_2m,apparent_temperature,is_day,precipitation,weather_code,wind_speed_10m,wind_direction_10m")
        append("&daily=weather_code,temperature_2m_max,temperature_2m_min,apparent_temperature_max,apparent_temperature_min,")
        append("precipitation_probability_max,precipitation_sum,wind_speed_10m_max,uv_index_max,sunrise,sunset,daylight_duration")
        append("&hourly=temperature_2m,precipitation_probability,weather_code,wind_speed_10m")
    }
    val body = httpGet(url)
        ?: return buildJsonObject {
            put("error", "WEATHER_UNAVAILABLE")
            put("message", "无法连接 Open-Meteo 天气服务（网络不可用或请求超时），请如实告诉用户这次没查到天气。")
        }
    val root = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
        ?: return buildJsonObject {
            put("error", "WEATHER_UNAVAILABLE")
            put("message", "天气服务返回了无法解析的内容。")
        }
    val parsed = parseForecast(coords, root, days)
    if (forecastCache.size > 32) forecastCache.clear()
    forecastCache[cacheKey] = now to parsed
    return parsed
}

private fun resolveCoords(context: Context, cityArg: String?): GeoResult {
    val defaultCity = WakePrefs.weatherCity(context)
    if (cityArg == null) {
        if (defaultCity.isBlank()) {
            return GeoResult.Err(
                "NO_CITY",
                "没有设置默认城市：请带 city 参数重试；或提醒用户在「助手 → 本地工具 → 天气」里填写默认城市。"
            )
        }
        val cached = WakePrefs.weatherCoords(context)
        if (cached != null) return GeoResult.Ok(cached)
        val resolved = geocode(defaultCity) ?: return GeoResult.Err(
            "WEATHER_UNAVAILABLE",
            "无法解析默认城市「$defaultCity」的位置（网络不可用或城市名有误）。"
        )
        WakePrefs.saveWeatherCoords(context, resolved)
        return GeoResult.Ok(resolved)
    }
    if (cityArg == defaultCity) {
        WakePrefs.weatherCoords(context)?.let { return GeoResult.Ok(it) }
    }
    geoCache[cityArg.lowercase()]?.let { return GeoResult.Ok(it) }
    val resolved = geocode(cityArg) ?: return GeoResult.Err(
        "WEATHER_UNAVAILABLE",
        "找不到城市「$cityArg」或网络不可用，请检查城市名或稍后重试。"
    )
    geoCache[cityArg.lowercase()] = resolved
    if (cityArg == defaultCity) WakePrefs.saveWeatherCoords(context, resolved)
    return GeoResult.Ok(resolved)
}

private fun geocode(city: String): WakePrefs.WeatherCoords? {
    val encoded = URLEncoder.encode(city, "UTF-8")
    val url = "$GEOCODING_URL?name=$encoded&count=1&language=zh&format=json"
    val body = httpGet(url) ?: return null
    val root = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
    val first = root["results"]?.jsonArray?.firstOrNull()?.jsonObject ?: return null
    val lat = first.str("latitude")?.toDoubleOrNull() ?: return null
    val lon = first.str("longitude")?.toDoubleOrNull() ?: return null
    val name = first.str("name") ?: city
    val admin = first.str("admin1")
    val displayName = if (!admin.isNullOrBlank() && admin != name) "$name·$admin" else name
    return WakePrefs.WeatherCoords(latitude = lat, longitude = lon, displayName = displayName)
}

private fun parseForecast(coords: WakePrefs.WeatherCoords, root: JsonObject, days: Int): JsonObject {
    val current = root["current"]?.jsonObject
    val daily = root["daily"]?.jsonObject
    val hourly = root["hourly"]?.jsonObject

    return buildJsonObject {
        put("city", coords.displayName)
        put("source", "Open-Meteo")
        if (current != null) {
            put("current", buildJsonObject {
                current.str("time")?.let { put("time", it.replace('T', ' ')) }
                put("weather", weatherCodeText(current.str("weather_code")?.toIntOrNull()))
                current.num("temperature_2m")?.let { put("temperature_c", round1(it)) }
                current.num("apparent_temperature")?.let { put("feels_like_c", round1(it)) }
                current.num("relative_humidity_2m")?.let { put("humidity_percent", round1(it)) }
                current.num("precipitation")?.let { put("precipitation_mm", round1(it)) }
                current.num("wind_speed_10m")?.let { put("wind_kmh", round1(it)) }
                current.num("wind_direction_10m")?.let { put("wind_direction", windDirectionText(it.toInt())) }
            })
        }
        if (daily != null) {
            val count = minOf(days, daily["time"]?.jsonArray?.size ?: 0)
            put("daily", buildJsonArray {
                for (i in 0 until count) {
                    add(buildJsonObject {
                        put("date", daily.arrStr("time", i) ?: "")
                        put("weather", weatherCodeText(daily.arrStr("weather_code", i)?.toIntOrNull()))
                        daily.arrStr("temperature_2m_max", i)?.toDoubleOrNull()?.let { put("temp_max_c", round1(it)) }
                        daily.arrStr("temperature_2m_min", i)?.toDoubleOrNull()?.let { put("temp_min_c", round1(it)) }
                        daily.arrStr("apparent_temperature_max", i)?.toDoubleOrNull()?.let { put("feels_max_c", round1(it)) }
                        daily.arrStr("apparent_temperature_min", i)?.toDoubleOrNull()?.let { put("feels_min_c", round1(it)) }
                        daily.arrStr("precipitation_probability_max", i)?.toDoubleOrNull()?.let { put("precip_probability_percent", round1(it)) }
                        daily.arrStr("precipitation_sum", i)?.toDoubleOrNull()?.let { put("precip_mm", round1(it)) }
                        daily.arrStr("wind_speed_10m_max", i)?.toDoubleOrNull()?.let { put("wind_max_kmh", round1(it)) }
                        daily.arrStr("uv_index_max", i)?.toDoubleOrNull()?.let { put("uv_index_max", round1(it)) }
                        daily.arrStr("sunrise", i)?.let { put("sunrise", it.substringAfter('T', it)) }
                        daily.arrStr("sunset", i)?.let { put("sunset", it.substringAfter('T', it)) }
                        daily.arrStr("daylight_duration", i)?.toDoubleOrNull()?.let {
                            val totalMin = (it / 60.0).toInt()
                            put("daylight", "${totalMin / 60}小时${totalMin % 60}分")
                        }
                    })
                }
            })
            // 今天的 3 小时概览
            if (hourly != null) {
                val timeCount = hourly["time"]?.jsonArray?.size ?: 0
                put("hourly_today", buildJsonArray {
                    var i = 0
                    while (i < minOf(timeCount, 24)) {
                        add(buildJsonObject {
                            put("time", hourly.arrStr("time", i)?.substringAfter('T', "") ?: "")
                            hourly.arrStr("temperature_2m", i)?.toDoubleOrNull()?.let { put("temperature_c", round1(it)) }
                            hourly.arrStr("precipitation_probability", i)?.toDoubleOrNull()?.let { put("precip_probability_percent", round1(it)) }
                            put("weather", weatherCodeText(hourly.arrStr("weather_code", i)?.toIntOrNull()))
                            hourly.arrStr("wind_speed_10m", i)?.toDoubleOrNull()?.let { put("wind_kmh", round1(it)) }
                        })
                        i += 3
                    }
                })
            }
        }
    }
}

// ---- JSON 小工具 ----

private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

private fun JsonObject.num(key: String): Double? = str(key)?.toDoubleOrNull()

private fun JsonObject.arrStr(key: String, index: Int): String? =
    (this[key] as? JsonArray)?.getOrNull(index)?.let { element ->
        when (element) {
            is JsonPrimitive -> element.contentOrNull
            else -> null
        }
    }

private fun round1(value: Double): Double = round(value * 10) / 10.0

// ---- 网络 ----

private fun httpGet(url: String): String? {
    // r13: 只有第一次很快失败（如连接被重置）才重试一次；已经等过超时的不再叠加第二轮，避免一次工具调用等 20 秒
    val startedAt = System.currentTimeMillis()
    httpGetOnce(url, connectTimeoutMs = 4000, readTimeoutMs = 5000)?.let { return it }
    if (System.currentTimeMillis() - startedAt > 2500) return null
    runCatching { Thread.sleep(150) }
    return httpGetOnce(url, connectTimeoutMs = 4000, readTimeoutMs = 5000)
}

private fun httpGetOnce(url: String, connectTimeoutMs: Int, readTimeoutMs: Int): String? {
    var connection: HttpURLConnection? = null
    return try {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "QianwenDaxiajie-Android")
        }
        connection = conn
        if (conn.responseCode !in 200..299) {
            null
        } else {
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        }
    } catch (e: Exception) {
        null
    } finally {
        runCatching { connection?.disconnect() }
    }
}

// ---- WMO 天气代码 → 中文 ----

private fun weatherCodeText(code: Int?): String = when (code) {
    0 -> "晴"
    1 -> "大致晴朗"
    2 -> "局部多云"
    3 -> "阴"
    45, 48 -> "雾"
    51 -> "小毛毛雨"
    53 -> "毛毛雨"
    55 -> "大毛毛雨"
    56, 57 -> "冻毛毛雨"
    61 -> "小雨"
    63 -> "中雨"
    65 -> "大雨"
    66, 67 -> "冻雨"
    71 -> "小雪"
    73 -> "中雪"
    75 -> "大雪"
    77 -> "雪粒"
    80 -> "小阵雨"
    81 -> "阵雨"
    82 -> "强阵雨"
    85 -> "阵雪"
    86 -> "强阵雪"
    95 -> "雷阵雨"
    96 -> "雷阵雨伴小冰雹"
    99 -> "雷阵雨伴大冰雹"
    else -> "未知"
}

private fun windDirectionText(degrees: Int): String {
    val dirs = listOf("北风", "东北风", "东风", "东南风", "南风", "西南风", "西风", "西北风")
    val index = (((degrees % 360) + 360) % 360 + 22) / 45 % 8
    return dirs[index]
}