package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.provider.Settings
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart

private val SETTING_KEYS = listOf(
    "brightness", "auto_brightness", "screen_off_timeout", "font_scale", "volume_music",
)

/**
 * 系统设置读写工具。除音量外都走 Settings.System，需要用户在系统设置里授予
 * "修改系统设置" 特殊权限；未授权时打开授权页并返回错误引导。
 */
internal fun buildSystemSettingsTool(context: Context): Tool = Tool(
    name = "system_settings",
    description = """
        Read or change system settings. Keys: brightness (0-255), auto_brightness (true/false),
        screen_off_timeout (milliseconds), font_scale (float, e.g. 1.0), volume_music (0 to max, max returned by get).
        action=get returns current values (optional keys array, default all); action=set changes one key with value.
        Changing anything except volume_music needs the user to grant "Modify system settings";
        when missing, the tool opens the grant page and returns an error explaining what to ask the user.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", buildJsonObject {
                    put("type", "string")
                    put("enum", kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("get"), JsonPrimitive("set"))))
                })
                put("key", buildJsonObject {
                    put("type", "string")
                    put("enum", kotlinx.serialization.json.JsonArray(SETTING_KEYS.map { JsonPrimitive(it) }))
                })
                put("value", buildJsonObject { put("type", "string") })
                put("keys", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                })
            },
            required = listOf("action")
        )
    },
    execute = { args ->
        val action = args.jsonObject["action"]?.jsonPrimitive?.contentOrNull ?: error("action is required")
        val result = when (action) {
            "get" -> {
                val keys = (args.jsonObject["keys"] as? kotlinx.serialization.json.JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    ?.filter { it in SETTING_KEYS }
                    ?.ifEmpty { null }
                    ?: SETTING_KEYS
                buildJsonObject { keys.forEach { put(it, readSetting(context, it)) } }
            }

            "set" -> {
                val key = args.jsonObject["key"]?.jsonPrimitive?.contentOrNull
                    ?: return@Tool errorResult("key is required for set")
                if (key !in SETTING_KEYS) return@Tool errorResult("unknown key: $key")
                val value = args.jsonObject["value"]?.jsonPrimitive?.contentOrNull
                    ?: return@Tool errorResult("value is required for set")
                writeSetting(context, key, value)
            }

            else -> errorJson("unknown action: $action")
        }
        listOf(UIMessagePart.Text(result.toString()))
    },
)

private fun readSetting(context: Context, key: String): JsonElement {
    val resolver = context.contentResolver
    return when (key) {
        "brightness" -> JsonPrimitive(
            runCatching { Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS) }.getOrNull()
        )

        "auto_brightness" -> JsonPrimitive(
            runCatching {
                Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE) ==
                    Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
            }.getOrNull()
        )

        "screen_off_timeout" -> JsonPrimitive(
            runCatching { Settings.System.getInt(resolver, Settings.System.SCREEN_OFF_TIMEOUT) }.getOrNull()
        )

        "font_scale" -> JsonPrimitive(
            runCatching { Settings.System.getFloat(resolver, Settings.System.FONT_SCALE) }.getOrNull()
        )

        "volume_music" -> {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            buildJsonObject {
                put("current", am?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: -1)
                put("max", am?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: -1)
            }
        }

        else -> JsonObject(emptyMap())
    }
}

private fun writeSetting(context: Context, key: String, value: String): JsonObject {
    if (key == "volume_music") {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return errorJson("audio service unavailable")
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val level = value.toIntOrNull() ?: return errorJson("volume_music value must be an integer")
        if (level !in 0..max) return errorJson("volume_music must be within 0..$max")
        am.setStreamVolume(AudioManager.STREAM_MUSIC, level, 0)
        return buildJsonObject {
            put("key", key)
            put("value", level)
        }
    }

    if (!Settings.System.canWrite(context)) {
        runCatching {
            context.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_WRITE_SETTINGS,
                    Uri.parse("package:${context.packageName}"),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
        return errorJson(
            "Permission denied: changing $key needs the special access \"Modify system settings\". " +
                "The grant page has been opened; ask the user to allow it for this app, then retry."
        )
    }

    val resolver = context.contentResolver
    val written: Any = when (key) {
        "brightness" -> {
            val v = value.toIntOrNull() ?: return errorJson("brightness value must be an integer 0-255")
            if (v !in 0..255) return errorJson("brightness must be within 0..255")
            Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, v)
            v
        }

        "auto_brightness" -> {
            val v = value.toBooleanStrictOrNull() ?: return errorJson("auto_brightness value must be true or false")
            Settings.System.putInt(
                resolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                if (v) Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC else Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL,
            )
            v
        }

        "screen_off_timeout" -> {
            val v = value.toIntOrNull() ?: return errorJson("screen_off_timeout value must be milliseconds integer")
            if (v < 5000) return errorJson("screen_off_timeout must be at least 5000 ms")
            Settings.System.putInt(resolver, Settings.System.SCREEN_OFF_TIMEOUT, v)
            v
        }

        "font_scale" -> {
            val v = value.toFloatOrNull() ?: return errorJson("font_scale value must be a float")
            if (v !in 0.5f..2.0f) return errorJson("font_scale must be within 0.5..2.0")
            Settings.System.putFloat(resolver, Settings.System.FONT_SCALE, v)
            v
        }

        else -> return errorJson("unknown key: $key")
    }
    return buildJsonObject {
        put("key", key)
        put("value", written.toString())
    }
}

private fun errorJson(message: String): JsonObject = buildJsonObject { put("error", message) }

private fun errorResult(message: String): List<UIMessagePart> =
    listOf(UIMessagePart.Text(errorJson(message).toString()))