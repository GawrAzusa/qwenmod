package me.rerere.rikkahub.data.datastore.migration

import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.Preferences
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.utils.JsonInstant

/**
 * 把显示选项的旧默认值（关闭）一次性迁移为开启：
 * 聊天页动态渐变背景、使用助手头像、聊天列表模型图标、显示用户头像、
 * 显示助手消息气泡、按段落拆分气泡、显示模型名称。
 * 后续用户手动关闭仍会正常保存，不会被再次覆盖。
 */
class PreferenceStoreV6Migration : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean {
        val version = currentData[SettingsStore.VERSION]
        return version == null || version < 6
    }

    override suspend fun migrate(currentData: Preferences): Preferences {
        val prefs = currentData.toMutablePreferences()

        prefs[SettingsStore.DISPLAY_SETTING]?.let { json ->
            prefs[SettingsStore.DISPLAY_SETTING] = migrateDisplaySettingDefaults(json)
        }
        prefs[SettingsStore.ASSISTANTS]?.let { json ->
            prefs[SettingsStore.ASSISTANTS] = migrateAssistantDisplayDefaults(json)
        }

        prefs[SettingsStore.VERSION] = 6
        return prefs.toPreferences()
    }

    override suspend fun cleanUp() {}
}

internal fun migrateDisplaySettingDefaults(displaySettingJson: String): String {
    return runCatching {
        val obj = JsonInstant.parseToJsonElement(displaySettingJson) as? JsonObject
            ?: return@runCatching displaySettingJson
        JsonInstant.encodeToString(
            JsonObject(
                obj.toMutableMap().apply {
                    put("showUserAvatar", JsonPrimitive(true))
                    put("showAssistantBubble", JsonPrimitive(true))
                    put("splitAssistantBubbleByParagraph", JsonPrimitive(true))
                    put("showModelIcon", JsonPrimitive(true))
                    put("showModelName", JsonPrimitive(true))
                }
            )
        )
    }.getOrDefault(displaySettingJson)
}

internal fun migrateAssistantDisplayDefaults(assistantsJson: String): String {
    return runCatching {
        val root = JsonInstant.parseToJsonElement(assistantsJson) as? JsonArray
            ?: return@runCatching assistantsJson
        val migrated = JsonArray(
            root.map { assistant ->
                val obj = assistant as? JsonObject ?: return@map assistant
                JsonObject(
                    obj.toMutableMap().apply {
                        put("useAssistantAvatar", JsonPrimitive(true))
                        put("useGradientBackground", JsonPrimitive(true))
                    }
                )
            }
        )
        JsonInstant.encodeToString(migrated)
    }.getOrDefault(assistantsJson)
}