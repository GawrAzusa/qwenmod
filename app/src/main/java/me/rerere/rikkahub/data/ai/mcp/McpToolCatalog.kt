package me.rerere.rikkahub.data.ai.mcp

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.JsonInstantPretty
import java.io.File
import kotlin.uuid.Uuid

private const val TAG = "McpToolCatalog"

/**
 * R38.2 #5：MCP 工具声明与用户偏好的独立存储层。
 *
 * - 工具声明不再写进主配置（Settings.mcpServers）：连接成功后由运行时 tools/list 原子替换。
 * - 这里只持久化每个 server/tool 的启用与审批偏好，声明本身不落盘，避免旧工具在断连后残留。
 * - 单 server 断连时整族从 active 池摘除；lastKnownNames 仅保留给 unavailable_tool 分类使用。
 */
@Serializable
data class McpToolPreference(
    val enable: Boolean = true,
    val needsApproval: Boolean = false,
)

@Serializable
data class McpToolCatalogFile(
    val version: Int = 1,
    val preferences: Map<String, Map<String, McpToolPreference>> = emptyMap(),
    @SerialName("legacy_migrated_servers")
    val legacyMigratedServers: Set<String> = emptySet(),
)

@Serializable
data class McpDegradedEvent(
    val ts: Long,
    @SerialName("type") val type: String = "mcp_degraded",
    @SerialName("app_version") val appVersion: String = "",
    @SerialName("server_id") val serverId: String,
    @SerialName("server_name") val serverName: String,
    val reason: String,
    @SerialName("removed_count") val removedCount: Int,
    @SerialName("removed_tools") val removedTools: List<String>,
) {
    fun toJsonLine(): String = JsonInstant.encodeToString(this)
}

@Serializable
data class McpRecoveredEvent(
    val ts: Long,
    @SerialName("type") val type: String = "mcp_recovered",
    @SerialName("app_version") val appVersion: String = "",
    @SerialName("server_id") val serverId: String,
    @SerialName("server_name") val serverName: String,
    @SerialName("degraded_reason") val degradedReason: String,
    @SerialName("recovered_after_ms") val recoveredAfterMs: Long,
    @SerialName("registered_count") val registeredCount: Int,
) {
    fun toJsonLine(): String = JsonInstant.encodeToString(this)
}

class McpToolCatalog(
    private val directory: File,
) {
    private val file = File(directory, FILE_NAME)
    private val lock = Any()

    private val _activeTools = MutableStateFlow<Map<Uuid, List<McpTool>>>(emptyMap())
    val activeTools: StateFlow<Map<Uuid, List<McpTool>>> = _activeTools.asStateFlow()

    private val preferences = mutableMapOf<String, MutableMap<String, McpToolPreference>>()
    private val legacyMigratedServers = mutableSetOf<String>()
    private val lastKnownNames = mutableMapOf<Uuid, List<String>>()

    init {
        loadLocked()
    }

    fun getTools(serverId: Uuid): List<McpTool> = synchronized(lock) {
        _activeTools.value[serverId].orEmpty()
    }

    fun getEnabledTools(serverId: Uuid): List<McpTool> = getTools(serverId).filter { it.enable }

    /**
     * 运行时 tools/list 发现结果整族替换该 server 的活跃声明。
     * 已保存的 enable/needsApproval 偏好按工具名套用；服务端不再返回的工具自然消失。
     */
    fun replaceServerTools(serverId: Uuid, discoveredTools: List<McpTool>): List<McpTool> =
        synchronized(lock) {
            val serverKey = serverId.toString()
            val existingPrefs = preferences[serverKey].orEmpty()
            val discoveredNames = discoveredTools.map { it.name }.toSet()
            val livePrefs = existingPrefs.filterKeys { it in discoveredNames }
            if (livePrefs.keys != existingPrefs.keys) {
                if (livePrefs.isEmpty()) {
                    preferences.remove(serverKey)
                } else {
                    preferences[serverKey] = livePrefs.toMutableMap()
                }
                persistLocked()
            }
            val resolved = discoveredTools.map { tool ->
                val pref = livePrefs[tool.name]
                tool.copy(
                    enable = pref?.enable ?: tool.enable,
                    needsApproval = pref?.needsApproval ?: tool.needsApproval,
                )
            }
            _activeTools.value = _activeTools.value + (serverId to resolved)
            // 工具改名/下架后旧名不留在诊断集合里，避免断连时旧名在 unavailable_tool 诈尸。
            lastKnownNames[serverId] = discoveredTools.map { it.name }
            resolved
        }

    /** 单 server 故障/移除时整族摘除，返回被摘除的工具名。 */
    fun removeServer(serverId: Uuid): List<String> = synchronized(lock) {
        val active = _activeTools.value[serverId].orEmpty()
        val removed = active.map { it.name }.ifEmpty { lastKnownNames[serverId].orEmpty() }
        if (serverId in _activeTools.value) {
            _activeTools.value = _activeTools.value - serverId
        }
        removed
    }

    /** 断连后仍保留的已知工具名，仅用于 unavailable_tool 分类，不进入候选池。 */
    fun getKnownToolNames(serverId: Uuid): List<String> = synchronized(lock) {
        _activeTools.value[serverId]?.map { it.name } ?: lastKnownNames[serverId].orEmpty()
    }

    fun updatePreference(serverId: Uuid, tool: McpTool) = synchronized(lock) {
        val serverKey = serverId.toString()
        preferences.getOrPut(serverKey) { mutableMapOf() }[tool.name] =
            McpToolPreference(enable = tool.enable, needsApproval = tool.needsApproval)
        persistLocked()
        val current = _activeTools.value[serverId] ?: return@synchronized
        _activeTools.value = _activeTools.value + (
            serverId to current.map { active ->
                if (active.name == tool.name) {
                    active.copy(enable = tool.enable, needsApproval = tool.needsApproval)
                } else {
                    active
                }
            }
        )
    }

    /** 旧配置迁移：把主配置里遗留的 tools 偏好导入独立层，不覆盖已有偏好。 */
    fun importLegacyTools(serverId: Uuid, legacyTools: List<McpTool>): Boolean = synchronized(lock) {
        if (legacyTools.isEmpty()) return@synchronized false
        val serverKey = serverId.toString()
        // 幂等标记：偏好已导入但主配置尚未来得及清空时，重跑不会再次导入或覆盖用户新偏好。
        if (serverKey in legacyMigratedServers) return@synchronized false
        val serverPrefs = preferences.getOrPut(serverKey) { mutableMapOf() }
        legacyTools.forEach { tool ->
            if (tool.name.isNotBlank() && tool.name !in serverPrefs) {
                serverPrefs[tool.name] = McpToolPreference(
                    enable = tool.enable,
                    needsApproval = tool.needsApproval,
                )
            }
        }
        legacyMigratedServers += serverKey
        persistLocked()
        true
    }

    /** 当前全部偏好，用于备份 */
    fun snapshot(): McpToolCatalogFile = synchronized(lock) {
        McpToolCatalogFile(
            preferences = preferences.mapValues { (_, tools) -> tools.toMap() },
            legacyMigratedServers = legacyMigratedServers.toSet(),
        )
    }

    fun isLegacyMigrated(serverId: Uuid): Boolean = synchronized(lock) {
        serverId.toString() in legacyMigratedServers
    }

    fun clearPreferences(serverId: Uuid) = synchronized(lock) {
        var changed = preferences.remove(serverId.toString()) != null
        changed = legacyMigratedServers.remove(serverId.toString()) || changed
        if (changed) persistLocked()
        lastKnownNames.remove(serverId)
    }

    private fun loadLocked() {
        if (!file.isFile) return
        val loaded = try {
            JsonInstant.decodeFromString<McpToolCatalogFile>(file.readText())
        } catch (e: Exception) {
            // 只能从默认值开始；原文件要挪开，否则下一次保存就把它覆盖了
            val preserved = File(directory, "$FILE_NAME.corrupt-${System.currentTimeMillis()}")
            val outcome = if (file.renameTo(preserved)) "kept as ${preserved.name}" else "could not be set aside"
            Log.e(TAG, "MCP tool preferences are unreadable and fall back to defaults, original $outcome", e)
            return
        }
        loaded.preferences.forEach { (serverId, tools) ->
            preferences[serverId] = tools.toMutableMap()
        }
        legacyMigratedServers += loaded.legacyMigratedServers
    }

    private fun persistLocked() {
        try {
            directory.mkdirs()
            val text = JsonInstantPretty.encodeToString(snapshot())
            val tmp = File(directory, "$FILE_NAME.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(file)) {
                file.writeText(text)
                tmp.delete()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save MCP tool preferences, changes are lost after restart", e)
        }
    }

    companion object {
        /** 所在目录，位于应用的 files 目录下 */
        const val DIRECTORY = "mcp"
        const val FILE_NAME = "tool_catalog.json"
    }
}

/**
 * 恢复备份后应使用的工具偏好；返回 null 表示备份里没有任何偏好，保留本机现有的
 *
 * 偏好移到独立文件之前的备份把它写在 [servers] 的 tools 里。本机可能已有同一服务器的偏好或迁移标记，
 * 留给启动时的 [McpLegacyConfigMigration] 会跳过备份里的值，所以在这里直接以备份为准
 */
internal fun resolveRestoredPreferences(
    archived: McpToolCatalogFile?,
    local: McpToolCatalogFile,
    servers: List<McpServerConfig>,
): McpToolCatalogFile? {
    if (archived != null) return archived
    val embedded = servers.filter { it.commonOptions.tools.isNotEmpty() }.associate { server ->
        server.id.toString() to server.commonOptions.tools.associate { tool ->
            tool.name to McpToolPreference(enable = tool.enable, needsApproval = tool.needsApproval)
        }
    }
    if (embedded.isEmpty()) return null
    return local.copy(
        preferences = local.preferences + embedded,
        legacyMigratedServers = local.legacyMigratedServers + embedded.keys,
    )
}

/** 旧版 Settings.mcpServers[].commonOptions.tools 迁移到独立声明层，并从主配置中清空。 */
object McpLegacyConfigMigration {
    fun migrate(config: McpServerConfig, catalog: McpToolCatalog): McpServerConfig {
        val legacyTools = config.commonOptions.tools
        if (legacyTools.isEmpty()) return config
        catalog.importLegacyTools(config.id, legacyTools)
        return config.clone(commonOptions = config.commonOptions.copy(tools = emptyList()))
    }

    fun migrate(configs: List<McpServerConfig>, catalog: McpToolCatalog): List<McpServerConfig> {
        var changed = false
        val migrated = configs.map { config ->
            val next = migrate(config, catalog)
            if (next !== config) changed = true
            next
        }
        return if (changed) migrated else configs
    }
}