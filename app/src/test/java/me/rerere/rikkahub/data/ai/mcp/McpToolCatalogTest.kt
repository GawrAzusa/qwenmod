package me.rerere.rikkahub.data.ai.mcp

import kotlinx.serialization.encodeToString
import me.rerere.rikkahub.data.ai.tools.selector.McpToolRouting
import me.rerere.rikkahub.data.ai.tools.selector.RouterMissKind
import me.rerere.rikkahub.data.ai.tools.selector.ToolRouterMissClassifier
import me.rerere.rikkahub.data.ai.tools.selector.ToolRouterStats
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid

class McpToolCatalogTest {
    private val tempDirs = mutableListOf<File>()
    private val serverId = Uuid.parse("11111111-1111-1111-1111-111111111111")

    private fun newCatalog(): Pair<File, McpToolCatalog> {
        val dir = Files.createTempDirectory("mcp-tool-catalog-test").toFile()
        tempDirs += dir
        return dir to McpToolCatalog(dir)
    }

    @After
    fun cleanup() {
        tempDirs.forEach { it.deleteRecursively() }
    }

    private fun tool(name: String, enable: Boolean = true, approval: Boolean = false) = McpTool(
        name = name,
        description = "desc-$name",
        enable = enable,
        needsApproval = approval,
    )

    @Test
    fun `runtime discovery replaces family and persists only preferences`() {
        val (dir, catalog) = newCatalog()
        val active = catalog.replaceServerTools(
            serverId,
            listOf(tool("search_illust"), tool("get_illust_detail")),
        )
        assertEquals(listOf("search_illust", "get_illust_detail"), active.map { it.name })

        catalog.updatePreference(serverId, tool("search_illust", enable = false, approval = true))

        // 重新实例化模拟重启：声明不落盘，偏好保留；再次 tools/list 后发现新列表并套用偏好。
        val restarted = McpToolCatalog(dir)
        assertTrue(restarted.getTools(serverId).isEmpty())
        val rediscovered = restarted.replaceServerTools(
            serverId,
            listOf(tool("search_illust"), tool("get_illust_detail"), tool("download_illust")),
        )
        val search = rediscovered.single { it.name == "search_illust" }
        assertFalse(search.enable)
        assertTrue(search.needsApproval)
        assertTrue(rediscovered.single { it.name == "get_illust_detail" }.enable)
        assertTrue(rediscovered.single { it.name == "download_illust" }.enable)

        val persisted = File(dir, "tool_catalog.json").readText()
        assertTrue(persisted.contains("search_illust"))
        assertFalse(persisted.contains("desc-"))
        assertFalse(persisted.contains("inputSchema"))
    }

    @Test
    fun `rediscovery prunes stale preferences and stale known names`() {
        val (dir, catalog) = newCatalog()
        catalog.replaceServerTools(serverId, listOf(tool("old_tool"), tool("keep_tool")))
        catalog.updatePreference(serverId, tool("old_tool", enable = false, approval = true))

        // 重连后 old_tool 消失（改名/下架）：偏好与已知名一起清掉，不进入 unavailable_tool 诈尸。
        catalog.removeServer(serverId)
        val renamed = catalog.replaceServerTools(
            serverId,
            listOf(tool("new_tool"), tool("keep_tool")),
        )
        assertEquals(listOf("new_tool", "keep_tool"), catalog.getKnownToolNames(serverId))
        assertTrue(renamed.single { it.name == "new_tool" }.enable)
        assertFalse(File(dir, "tool_catalog.json").readText().contains("old_tool"))

        // 即使旧工具以后再次出现，也不会带回已经清掉的旧偏好。
        val reAdded = catalog.replaceServerTools(serverId, listOf(tool("old_tool"), tool("keep_tool")))
        assertTrue(reAdded.single { it.name == "old_tool" }.enable)
        assertFalse(reAdded.single { it.name == "old_tool" }.needsApproval)
    }

    @Test
    fun `disconnect removes whole family and recovery re-registers with preferences`() {
        val (_, catalog) = newCatalog()
        val discovered = listOf(tool("a"), tool("b"), tool("c"))
        catalog.replaceServerTools(serverId, discovered)
        catalog.updatePreference(serverId, tool("b", enable = false, approval = true))

        val removed = catalog.removeServer(serverId)
        assertEquals(setOf("a", "b", "c"), removed.toSet())
        assertTrue(catalog.getTools(serverId).isEmpty())
        assertFalse(serverId in catalog.activeTools.value)
        assertEquals(setOf("a", "b", "c"), catalog.getKnownToolNames(serverId).toSet())

        val recovered = catalog.replaceServerTools(serverId, discovered)
        assertEquals(setOf("a", "b", "c"), recovered.map { it.name }.toSet())
        assertFalse(recovered.single { it.name == "b" }.enable)
        assertTrue(recovered.single { it.name == "b" }.needsApproval)
        assertTrue(serverId in catalog.activeTools.value)
    }

    @Test
    fun `legacy settings tools migrate out of main config and preserve preferences`() {
        val (dir, catalog) = newCatalog()
        val legacyJson = """
            [
              {
                "type": "streamable_http",
                "id": "$serverId",
                "url": "https://example.com/mcp",
                "commonOptions": {
                  "enable": true,
                  "name": "pix",
                  "tools": [
                    { "name": "search_illust", "enable": false, "needsApproval": true },
                    { "name": "get_illust_detail", "enable": true, "needsApproval": false }
                  ]
                }
              }
            ]
        """.trimIndent()
        val decoded = JsonInstant.decodeFromString<List<McpServerConfig>>(legacyJson)
        assertEquals(2, decoded.single().commonOptions.tools.size)

        val migrated = McpLegacyConfigMigration.migrate(decoded, catalog)
        assertTrue(migrated.single().commonOptions.tools.isEmpty())
        assertTrue(catalog.isLegacyMigrated(serverId))

        // 模拟“偏好已导入、主配置没清成”后重跑：迁移仍返回清空后的配置，但不会重复导入或覆盖偏好。
        assertFalse(catalog.importLegacyTools(serverId, listOf(tool("search_illust", enable = true, approval = false))))
        val retried = McpLegacyConfigMigration.migrate(decoded, catalog)
        assertTrue(retried.single().commonOptions.tools.isEmpty())
        assertTrue(catalog.isLegacyMigrated(serverId))

        val encoded = JsonInstant.encodeToString(migrated)
        assertFalse(encoded.contains("\"tools\""))

        val active = catalog.replaceServerTools(
            serverId,
            listOf(tool("search_illust"), tool("get_illust_detail")),
        )
        assertFalse(active.single { it.name == "search_illust" }.enable)
        assertTrue(active.single { it.name == "search_illust" }.needsApproval)

        // 迁移后的偏好确实落在独立层
        val restarted = McpToolCatalog(dir)
        val again = restarted.replaceServerTools(serverId, listOf(tool("search_illust")))
        assertFalse(again.single().enable)
        assertTrue(again.single().needsApproval)
    }

    @Test
    fun `unreadable preferences file is set aside instead of overwritten`() {
        val (dir, _) = newCatalog()
        val damaged = """{"preferences": {"$serverId": {"delete_all": {"needsApproval": tr"""
        File(dir, "tool_catalog.json").writeText(damaged)

        val catalog = McpToolCatalog(dir)
        catalog.updatePreference(serverId, tool("search_illust", approval = true))

        val preserved = dir.listFiles().orEmpty().filter { it.name.startsWith("tool_catalog.json.corrupt-") }
        assertEquals(listOf(damaged), preserved.map { it.readText() })
        // 新的设置照常保存，不受损坏的旧文件影响
        val reloaded = McpToolCatalog(dir).replaceServerTools(serverId, listOf(tool("search_illust")))
        assertTrue(reloaded.single().needsApproval)
    }

    @Test
    fun `removed family names classify as unavailable tool instead of hallucinated`() {
        val (_, catalog) = newCatalog()
        catalog.replaceServerTools(serverId, listOf(tool("search_illust"), tool("download_illust")))
        catalog.removeServer(serverId)
        val known = catalog.getKnownToolNames(serverId)
            .map { McpToolRouting.fullToolName("pix", it) }
            .toSet()

        val classification = ToolRouterMissClassifier.classify(
            assistantText = "",
            toolCalls = listOf("mcp__pix__search_illust" to null),
            selectedNames = emptySet(),
            availableNames = emptySet(),
            unavailableNames = known,
        )
        assertTrue(RouterMissKind.UNAVAILABLE_TOOL in classification.kinds)
        assertFalse(RouterMissKind.HALLUCINATED_TOOL in classification.kinds)
        assertFalse(classification.counted)
    }

    @Test
    fun `mcp degraded and recovered events are counted and paired by router stats`() {
        val degraded = McpDegradedEvent(
            ts = 1L,
            appVersion = "3.6.3/223",
            serverId = serverId.toString(),
            serverName = "pix",
            reason = "transport_closed",
            removedCount = 2,
            removedTools = listOf("search_illust", "download_illust"),
        )
        val recoveredA = McpRecoveredEvent(
            ts = 1001L,
            appVersion = "3.6.3/223",
            serverId = serverId.toString(),
            serverName = "pix",
            degradedReason = "transport_closed",
            recoveredAfterMs = 1000L,
            registeredCount = 2,
        )
        val recoveredB = McpRecoveredEvent(
            ts = 5001L,
            appVersion = "3.6.3/223",
            serverId = serverId.toString(),
            serverName = "pix",
            degradedReason = "transport_closed",
            recoveredAfterMs = 3000L,
            registeredCount = 3,
        )
        assertTrue(degraded.toJsonLine().contains("\"app_version\":\"3.6.3/223\""))
        assertTrue(recoveredA.toJsonLine().contains("\"app_version\":\"3.6.3/223\""))
        val summary = ToolRouterStats.summarize(
            sequenceOf(degraded.toJsonLine(), recoveredA.toJsonLine(), recoveredB.toJsonLine()),
        )
        assertEquals(1, summary.mcpDegradedEvents)
        assertEquals(1, summary.mcpDegradedByReason["transport_closed"])
        assertEquals(2, summary.mcpRecoveredEvents)
        assertEquals(2000.0, summary.mcpRecoveryAvgMs, 0.01)
        assertEquals(3000L, summary.mcpRecoveryMaxMs)
        assertTrue(summary.format().contains("MCP 降级事件：1"))
        assertTrue(summary.format().contains("MCP 恢复事件：2"))
    }
}