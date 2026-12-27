package me.rerere.rikkahub.data.sync

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkahub.data.ai.mcp.McpLegacyConfigMigration
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.ai.mcp.McpToolCatalog
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.AppDatabase_Impl
import me.rerere.rikkahub.data.db.SQLiteConfiguration
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** MCP 工具的启用和审批设置随设置一起备份、恢复；走完整的打包、暂存和重启安装流程 */
class McpPreferenceBackupTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val server = McpServerConfig.StreamableHTTPServer(
        commonOptions = McpCommonOptions(name = "files"),
        url = "https://mcp.test",
    )
    private val restricted = McpTool(name = "delete", enable = false, needsApproval = true)
    private val permissive = McpTool(name = "delete", enable = true, needsApproval = false)

    @After
    fun tearDown() = runBlocking { scope.coroutineContext.job.cancelAndJoin() }

    @Test
    fun `backup without files restores preferences over the ones on the device`() = runBlocking {
        val source = Device(server)
        source.catalog.updatePreference(server.id, restricted)
        val archive = source.backup()

        val target = Device(server)
        target.catalog.updatePreference(server.id, permissive)
        target.catalog.updatePreference(server.id, McpTool(name = "read", needsApproval = true))
        target.restore(archive)

        assertEquals(listOf(restricted, McpTool(name = "read")), target.connect("delete", "read"))
    }

    @Test
    fun `archive with preferences inside settings wins over a device that already migrated`() = runBlocking {
        val other = McpServerConfig.StreamableHTTPServer(commonOptions = McpCommonOptions(name = "other"))
        val archive = archiveOf(Settings(mcpServers = listOf(server.withTools(restricted), other)))

        val target = Device(server.withTools(permissive), other)
        target.restart()
        assertTrue(target.catalog.isLegacyMigrated(server.id))
        target.catalog.updatePreference(other.id, restricted)
        target.restore(archive)

        assertEquals(listOf(restricted), target.connect("delete"))
        assertEquals(emptyList<McpTool>(), target.store.awaitLoaded().mcpServers.flatMap { it.commonOptions.tools })
        // 备份里没有这个服务器的工具信息，本机的设置不能丢
        assertEquals(listOf(restricted), target.connect("delete", to = other))
    }

    @Test
    fun `backup taken before the settings were migrated still carries their preferences`() = runBlocking {
        val archive = Device(server.withTools(restricted)).backup()

        val target = Device(server.withTools(permissive))
        target.restart()
        target.restore(archive)

        assertEquals(listOf(restricted), target.connect("delete"))
    }

    @Test
    fun `archive carrying no preferences keeps the ones on the device`() = runBlocking {
        val target = Device(server)
        target.catalog.updatePreference(server.id, restricted)

        target.restore(archiveOf(Settings(mcpServers = listOf(server))))

        assertEquals(listOf(restricted), target.connect("delete"))
    }

    @Test
    fun `damaged preferences reject the restore and change nothing`() = runBlocking {
        val target = Device(server)
        target.catalog.updatePreference(server.id, restricted)
        val archive = archiveOf(Settings(mcpServers = emptyList()), preferences = """{"preferences": {""")

        val error = assertThrows(IllegalArgumentException::class.java) { runBlocking { target.restore(archive) } }

        assertEquals("Backup contains invalid MCP tool preferences", error.message)
        assertFalse(target.restart())
        assertEquals(listOf(server.id), target.store.awaitLoaded().mcpServers.map { it.id })
        assertEquals(listOf(restricted), target.connect("delete"))
    }

    @Test
    fun `failed settings write rolls preferences back and an interrupted one resumes`() = runBlocking {
        val source = Device(server)
        source.catalog.updatePreference(server.id, permissive)
        val archive = source.backup()
        val target = Device(server)
        target.catalog.updatePreference(server.id, restricted)

        target.stage(archive)
        assertThrows(RestoreFailedException::class.java) {
            runBlocking { target.restart(beforeSettingsWrite = { throw IOException("disk full") }) }
        }
        assertFalse(target.restart())
        assertEquals(listOf(restricted), target.connect("delete"))

        target.stage(archive)
        assertThrows(ProcessDeath::class.java) {
            runBlocking { target.restart(beforeSettingsWrite = { throw ProcessDeath() }) }
        }
        assertTrue(target.restart())
        assertEquals(listOf(permissive), target.connect("delete"))
    }

    private fun McpServerConfig.withTools(vararg tools: McpTool) =
        clone(commonOptions = commonOptions.copy(tools = tools.toList()))

    private fun archiveOf(settings: Settings, preferences: String? = null): File {
        val archive = temporary.newFile()
        ZipOutputStream(archive.outputStream()).use { zip ->
            val entries = mapOf(
                "settings.json" to JsonInstant.encodeToString(settings),
                "mcp/tool_catalog.json" to preferences,
            )
            entries.forEach { (name, content) ->
                if (content == null) return@forEach
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
        return archive
    }

    /** 一台设备：[restart] 按应用启动的顺序安装待恢复的数据、读取偏好、迁移旧配置 */
    private inner class Device(vararg servers: McpServerConfig) {
        private val context = DeviceContext(temporary.newFolder())
        private val catalogDirectory = File(context.filesDir, McpToolCatalog.DIRECTORY)
        val store = SettingsStore(InMemoryPreferences(), scope)
        var catalog = McpToolCatalog(catalogDirectory)
            private set

        init {
            runBlocking {
                store.awaitLoaded()
                store.update { it.copy(mcpServers = servers.toList()) }
            }
        }

        suspend fun backup(): File {
            val archive = File(temporary.root, "backup-${System.nanoTime()}.zip")
            manager().createBackup(archive, includeDatabase = false, includeFiles = false)
            return archive
        }

        suspend fun stage(archive: File) =
            manager().stageRestore(archive, includeDatabase = false, includeFiles = false)

        suspend fun restore(archive: File) {
            stage(archive)
            assertTrue(restart())
        }

        suspend fun restart(beforeSettingsWrite: () -> Unit = {}): Boolean {
            val restored = PendingRestore(
                root = File(context.noBackupFilesDir, "backup-restore"),
                databaseFile = context.getDatabasePath(SQLiteConfiguration.DATABASE_NAME),
                filesDir = context.filesDir,
            ).apply { settingsJson ->
                beforeSettingsWrite()
                val settings = JsonInstant.decodeFromString<Settings>(settingsJson)
                store.update { settings }
            }
            catalog = McpToolCatalog(catalogDirectory)
            store.update { it.copy(mcpServers = McpLegacyConfigMigration.migrate(it.mcpServers, catalog)) }
            return restored
        }

        /** 连接服务器后实际生效的工具设置 */
        fun connect(vararg toolNames: String, to: McpServerConfig = server): List<McpTool> =
            catalog.replaceServerTools(to.id, toolNames.map { McpTool(name = it) })

        private fun manager() = BackupManager(context, AppDatabase_Impl(), store, JsonInstant, catalog)
    }

    private class ProcessDeath : Error()

    private class DeviceContext(private val root: File) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir() = File(root, "files").apply { mkdirs() }
        override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        override fun getNoBackupFilesDir() = File(root, "no-backup").apply { mkdirs() }
        override fun getDatabasePath(name: String) = File(root, "databases/$name")
    }

    private class InMemoryPreferences : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            transform(state.value).also { state.value = it }
    }
}
