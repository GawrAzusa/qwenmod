package me.rerere.rikkahub.data.ai.tools

import android.content.Context
import android.content.ContextWrapper
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.combineSharedSubjectAndText
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.local.LocalTools
import me.rerere.rikkahub.data.ai.tools.local.NUTRITION_HEALTH_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.local.WEB_BROWSER_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.selector.BuiltInToolRouting
import me.rerere.rikkahub.data.ai.tools.selector.ToolInjectionMode
import me.rerere.rikkahub.data.ai.tools.selector.ToolManifestBuilder
import me.rerere.rikkahub.data.ai.tools.selector.ToolSelectionEngine
import me.rerere.rikkahub.data.ai.tools.selector.ToolSelectionInput
import me.rerere.rikkahub.data.ai.tools.selector.ToolSelectionSource
import me.rerere.rikkahub.data.ai.transformers.buildSshWorkspacePrompt
import me.rerere.rikkahub.data.ai.transformers.buildWorkspacePrompt
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationConfig
import me.rerere.rikkahub.data.skills.SkillMetadata
import me.rerere.rikkahub.service.syncFloatingWakeConversation
import me.rerere.workspace.WorkspaceLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.uuid.Uuid

class MinisWave2IntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `localToolOption JSON round-trip and LocalTools wiring for web_browser and nutrition_health`() {
        val options = listOf<LocalToolOption>(
            LocalToolOption.WebBrowser,
            LocalToolOption.NutritionHealth,
        )
        val encoded = Json.encodeToString(options)
        assertEquals("[{\"type\":\"web_browser\"},{\"type\":\"nutrition_health\"}]", encoded)
        val decoded = Json.decodeFromString<List<LocalToolOption>>(encoded)
        assertEquals(options, decoded)

        val assistant = Assistant(
            name = "Minis Assistant",
            localTools = listOf(
                LocalToolOption.TimeInfo,
                LocalToolOption.WebBrowser,
                LocalToolOption.NutritionHealth,
            ),
        )
        val restoredAssistant = Json.decodeFromString<Assistant>(Json.encodeToString(assistant))
        assertTrue(LocalToolOption.WebBrowser in restoredAssistant.localTools)
        assertTrue(LocalToolOption.NutritionHealth in restoredAssistant.localTools)

        val filesRoot = tempFolder.newFolder("app-files")
        val testContext = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesRoot
        }
        val localTools = LocalTools(
            context = testContext,
            eventBus = allocateStub(),
            ttsManager = allocateStub(),
            settingsStore = allocateStub(),
            phoneUseManager = allocateStub(),
            filesManager = allocateStub(),
            virtualScreenManager = allocateStub(),
        )

        val registeredNames = localTools.getTools(options).map { it.name }
        assertEquals(listOf(WEB_BROWSER_TOOL_NAME, NUTRITION_HEALTH_TOOL_NAME), registeredNames)
        assertTrue(localTools.getTools(emptyList()).isEmpty())
    }

    @Test
    fun `BuiltInToolRouting and ToolManifest route and expose web_browser nutrition_health and workspace_search_notes`() {
        val webSpec = BuiltInToolRouting.specByName[WEB_BROWSER_TOOL_NAME]
        val nutritionSpec = BuiltInToolRouting.specByName[NUTRITION_HEALTH_TOOL_NAME]
        val notesSpec = BuiltInToolRouting.specByName["workspace_search_notes"]

        requireNotNull(webSpec)
        requireNotNull(nutritionSpec)
        requireNotNull(notesSpec)
        assertEquals("web", webSpec.domain)
        assertFalse(webSpec.core)
        assertEquals("health", nutritionSpec.domain)
        assertFalse(nutritionSpec.core)
        assertEquals("workspace", notesSpec.domain)
        assertTrue(notesSpec.core)
        assertTrue("workspace_search_notes" in BuiltInToolRouting.CORE_TOOL_NAMES)

        val browserSelection = ToolSelectionEngine.select(
            ToolSelectionInput(
                userMessageId = "m-browser",
                userText = "用内置浏览器打开这个网站并填写表单",
                availableSpecs = BuiltInToolRouting.specs,
                usedToolNames = emptySet(),
            )
        )
        assertTrue(WEB_BROWSER_TOOL_NAME in browserSelection.selectedNames)
        assertTrue("workspace_search_notes" in browserSelection.selectedBySource[ToolSelectionSource.CORE].orEmpty())

        val browserSelectionEn = ToolSelectionEngine.select(
            ToolSelectionInput(
                userMessageId = "m-browser-en",
                userText = "Please open in browser and fill web form",
                availableSpecs = BuiltInToolRouting.specs,
                usedToolNames = emptySet(),
            )
        )
        assertTrue(WEB_BROWSER_TOOL_NAME in browserSelectionEn.selectedNames)

        val nutritionSelection = ToolSelectionEngine.select(
            ToolSelectionInput(
                userMessageId = "m-nutrition",
                userText = "帮我记录这顿饭的卡路里和蛋白质摄入",
                availableSpecs = BuiltInToolRouting.specs,
                usedToolNames = emptySet(),
            )
        )
        assertTrue(NUTRITION_HEALTH_TOOL_NAME in nutritionSelection.selectedNames)

        val nutritionSelectionEn = ToolSelectionEngine.select(
            ToolSelectionInput(
                userMessageId = "m-nutrition-en",
                userText = "Log meal calories into nutrition summary",
                availableSpecs = BuiltInToolRouting.specs,
                usedToolNames = emptySet(),
            )
        )
        assertTrue(NUTRITION_HEALTH_TOOL_NAME in nutritionSelectionEn.selectedNames)

        val manifest = ToolManifestBuilder.build(
            mode = ToolInjectionMode.ROUTER,
            availableSpecs = BuiltInToolRouting.specs,
            selectedNames = BuiltInToolRouting.CORE_TOOL_NAMES,
        )
        assertTrue(manifest.injected)
        val webGroup = manifest.groups.first { it.key == "domain:web" }
        val healthGroup = manifest.groups.first { it.key == "domain:health" }
        assertTrue(WEB_BROWSER_TOOL_NAME in webGroup.tools)
        assertTrue(NUTRITION_HEALTH_TOOL_NAME in healthGroup.tools)
        assertFalse(manifest.groups.any { "workspace_search_notes" in it.tools })
    }

    @Test
    fun `LocalSkillWorkspaceBridge and createSkillTools stage bundled scripts and references into workspace dot skills`() = runTest {
        val skillSourceDir = tempFolder.newFolder("skill-source", "obsidian-helper")
        File(skillSourceDir, "SKILL.md").writeText(
            """
            ---
            name: obsidian-helper
            description: Search and summarize vault notes
            ---
            Follow references/guide.md and run scripts/build_index.sh inside the workspace.
            """.trimIndent()
        )
        val refsDir = File(skillSourceDir, "references").apply { mkdirs() }
        File(refsDir, "guide.md").writeText("# Vault Guide\nRead-only vault search rules.")
        val scriptsDir = File(skillSourceDir, "scripts").apply { mkdirs() }
        File(scriptsDir, "build_index.sh").writeText("#!/usr/bin/env sh\necho indexed\n")

        val workspaceHostFilesDir = tempFolder.newFolder("workspace-host-files")
        val bridge = LocalSkillWorkspaceBridge(
            workspaceVisibleSkillsRoot = "/workspace/.skills",
            workspaceHostRootProvider = { workspaceHostFilesDir },
        )
        val metadata = SkillMetadata(
            name = "obsidian-helper",
            description = "Search and summarize vault notes",
            skillDir = skillSourceDir,
            bundledFiles = listOf("references/guide.md", "scripts/build_index.sh"),
        )
        val tools = createSkillTools(
            enabledSkills = setOf("obsidian-helper"),
            allSkills = listOf(metadata),
            skillWorkspaceBridge = bridge,
        )
        assertEquals(1, tools.size)
        val useSkill = tools.single()
        assertEquals("use_skill", useSkill.name)

        val rootResult = useSkill.execute(
            buildJsonObject {
                put("name", "obsidian-helper")
            }
        )
        val rootText = (rootResult.single() as UIMessagePart.Text).text
        assertTrue(rootText.contains("Follow references/guide.md and run scripts/build_index.sh"))
        assertTrue(rootText.contains("<workspace_dir>/workspace/.skills/obsidian-helper</workspace_dir>"))
        assertTrue(rootText.contains("<file category=\"references\">references/guide.md</file>"))
        assertTrue(rootText.contains("<file category=\"scripts\">scripts/build_index.sh</file>"))

        val stagedRoot = File(workspaceHostFilesDir, ".skills/obsidian-helper")
        assertTrue(File(stagedRoot, "SKILL.md").isFile)
        assertEquals(
            "# Vault Guide\nRead-only vault search rules.",
            File(stagedRoot, "references/guide.md").readText(),
        )
        val stagedScript = File(stagedRoot, "scripts/build_index.sh")
        assertTrue(stagedScript.isFile)
        assertTrue(stagedScript.canExecute())

        val refResult = useSkill.execute(
            buildJsonObject {
                put("name", "obsidian-helper")
                put("path", "references/guide.md")
            }
        )
        val refText = (refResult.single() as UIMessagePart.Text).text
        assertEquals("# Vault Guide\nRead-only vault search rules.", refText)
    }

    @Test
    fun `RouteActivity shared subject combination floating wake sync and workspace prompt guidance`() {
        assertEquals(
            "Release Notes\nhttps://example.com/release",
            combineSharedSubjectAndText(
                subject = "  Release Notes  ",
                text = "https://example.com/release",
            ),
        )
        assertEquals(
            "Release Notes - full body text",
            combineSharedSubjectAndText(
                subject = "Release Notes",
                text = "Release Notes - full body text",
            ),
        )
        assertEquals(
            "https://example.com/only-url",
            combineSharedSubjectAndText(subject = "   ", text = "https://example.com/only-url"),
        )
        assertEquals(
            "Only Subject",
            combineSharedSubjectAndText(subject = "Only Subject", text = null, htmlText = ""),
        )
        assertEquals(
            "Digest\n<p>HTML fallback</p>",
            combineSharedSubjectAndText(subject = "Digest", text = "", htmlText = "<p>HTML fallback</p>"),
        )

        val assistantId = Uuid.random()
        val oldWorkspaceId = Uuid.random()
        val newWorkspaceId = Uuid.random()
        val storedAssistant = Assistant(
            id = assistantId,
            workspaceId = newWorkspaceId,
            enabledSkills = setOf("obsidian-helper", "daily-brief"),
        )
        val pinnedConv = Conversation(
            assistantId = assistantId,
            title = "小窗助手",
            messageNodes = emptyList(),
            config = ConversationConfig(
                workspaceId = oldWorkspaceId,
                enabledSkills = emptySet(),
            ),
            workspaceCwd = "/workspace/old-subdir",
        )
        val synced = pinnedConv.syncFloatingWakeConversation(
            title = "默认唤醒标题",
            storedAssistant = storedAssistant,
        )
        assertEquals("小窗助手", synced.title)
        assertEquals(newWorkspaceId, synced.config?.workspaceId)
        assertEquals(setOf("obsidian-helper", "daily-brief"), synced.config?.enabledSkills)
        assertNull(synced.workspaceCwd)

        val wsEntity = WorkspaceEntity(
            id = newWorkspaceId.toString(),
            name = "VaultWS",
            root = "vault_ws",
            createdAt = 1L,
            updatedAt = 1L,
        )
        val localPrompt = buildWorkspacePrompt(wsEntity, shell = "/bin/bash", distro = "Alpine")
        assertTrue(localPrompt.contains("workspace_search_notes"))
        assertTrue(localPrompt.contains(".obsidian/"))

        val sshPrompt = buildSshWorkspacePrompt(
            workspace = wsEntity.copy(type = "SSH"),
            layout = WorkspaceLayout(
                workspaceDir = "/home/user/ws",
                writableRoots = listOf("/home/user/ws"),
                approvalRoots = emptyList(),
            ),
            shell = "/bin/bash",
            distro = "Debian",
            cwd = null,
        )
        assertTrue(sshPrompt.contains("workspace_search_notes"))
        assertTrue(sshPrompt.contains(".obsidian/"))
    }
}

@Suppress("UNCHECKED_CAST")
private inline fun <reified T> allocateStub(): T {
    val unsafe = Class.forName("sun.misc.Unsafe")
    val instance = unsafe.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
    return unsafe.getMethod("allocateInstance", Class::class.java).invoke(instance, T::class.java) as T
}
