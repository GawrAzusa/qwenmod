package me.rerere.rikkahub.ui.pages.share.handler

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import me.rerere.rikkahub.data.ai.tools.ObsidianProtectedPathException
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.dao.WorkspaceDAO
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.StorageMountKind
import me.rerere.rikkahub.data.model.WorkspaceStorageMount
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.ssh.SshConnectionPool
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlin.uuid.Uuid

private class ShareTestWorkspaceDao : WorkspaceDAO {
    private val store = MutableStateFlow<Map<String, WorkspaceEntity>>(emptyMap())

    override fun listFlow(): Flow<List<WorkspaceEntity>> =
        store.map { map -> map.values.sortedByDescending { it.updatedAt } }

    override suspend fun getById(id: String): WorkspaceEntity? = store.value[id]

    override suspend fun upsert(workspace: WorkspaceEntity) {
        store.value = store.value + (workspace.id to workspace)
    }

    override suspend fun getAll(): List<WorkspaceEntity> = store.value.values.toList()

    override suspend fun updateShellStatus(id: String, shellStatus: String, updatedAt: Long): Int = 0

    override suspend fun setShellCompatibilityMode(id: String, enabled: Boolean, updatedAt: Long): Int = 0

    override suspend fun deleteById(id: String): Int {
        store.value = store.value - id
        return 1
    }
}

private class ShareTestPreferencesDataStore : DataStore<Preferences> {
    private val state = MutableStateFlow(emptyPreferences())
    override val data: Flow<Preferences> = state
    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
        val next = transform(state.value)
        state.value = next
        return next
    }
}

class ShareIntentActionsTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    // 2026-12-30 是星期三
    private val shanghaiZone = ZoneId.of("Asia/Shanghai")
    private val fixedNow = ZonedDateTime.of(2026, 12, 30, 10, 0, 0, 0, shanghaiZone)

    private lateinit var storeScope: CoroutineScope
    private lateinit var sshPool: SshConnectionPool
    private lateinit var dao: ShareTestWorkspaceDao
    private lateinit var settingsStore: SettingsStore
    private lateinit var repository: WorkspaceRepository

    @Before
    fun setUp() {
        storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        sshPool = SshConnectionPool()
        dao = ShareTestWorkspaceDao()
        settingsStore = SettingsStore(ShareTestPreferencesDataStore(), storeScope) { _, _ -> }
        val manager = WorkspaceManager(baseDir = tempFolder.newFolder("workspaces"))
        repository = WorkspaceRepository(
            dao = dao,
            manager = manager,
            rootfsInstaller = RootfsInstaller(manager),
            settingsStore = settingsStore,
            sshPool = sshPool,
        )
    }

    @After
    fun tearDown() {
        sshPool.close()
        storeScope.cancel()
    }

    @Test
    fun extractsExplicitIsoDateTimeRangeLocationAndUrlForCalendar() {
        val shared = """
            主题：Minis 2.0 架构评审会
            时间：2027-01-15 14:30 - 16:00
            地点：A座 302 会议室
            议程详情：https://arc.moe/docs/minis-review
        """.trimIndent()

        val draft = extractCalendarDraft(shared, fixedNow)
        assertEquals("Minis 2.0 架构评审会", draft.title)
        assertEquals("A座 302 会议室", draft.location)
        assertEquals("https://arc.moe/docs/minis-review", draft.sourceUrl)
        assertTrue(draft.hasExplicitDate)
        assertTrue(draft.hasExplicitTime)
        assertFalse(draft.allDay)

        val expectedBegin = ZonedDateTime.of(2027, 1, 15, 14, 30, 0, 0, shanghaiZone).toInstant().toEpochMilli()
        val expectedEnd = ZonedDateTime.of(2027, 1, 15, 16, 0, 0, 0, shanghaiZone).toInstant().toEpochMilli()
        assertEquals(expectedBegin, draft.beginEpochMillis)
        assertEquals(expectedEnd, draft.endEpochMillis)

        val extras = buildCalendarInsertExtras(draft)
        assertEquals("content://com.android.calendar/events", extras.contentUriString)
        assertEquals("Minis 2.0 架构评审会", extras.title)
        assertEquals("A座 302 会议室", extras.location)
        assertEquals(expectedBegin, extras.beginEpochMillis)
        assertEquals(expectedEnd, extras.endEpochMillis)
        assertEquals(false, extras.allDay)
    }

    @Test
    fun extractsRelativeChineseSpokenTimeAndAtLocationIgnoringEmail() {
        val shared = "明天下午三点半 产品体验走查 @望京SOHO塔3 如有疑问请联系 pm@company.com"

        val draft = extractCalendarDraft(shared, fixedNow)
        assertTrue(draft.hasExplicitDateTime)
        assertEquals("望京SOHO塔3", draft.location)
        assertFalse(draft.allDay)

        val beginZdt = Instant.ofEpochMilli(draft.beginEpochMillis!!).atZone(shanghaiZone)
        val endZdt = Instant.ofEpochMilli(draft.endEpochMillis!!).atZone(shanghaiZone)
        assertEquals(LocalDate.of(2026, 12, 31), beginZdt.toLocalDate())
        assertEquals(15, beginZdt.hour)
        assertEquals(30, beginZdt.minute)
        assertEquals(16, endZdt.hour)
        assertEquals(30, endZdt.minute)
    }

    @Test
    fun extractsAllDayDateAndDoesNotFabricateTimestampsWhenNoDateOrTimeExists() {
        val allDayDraft = extractCalendarDraft("下周三 提交年度预算终稿", fixedNow)
        assertTrue(allDayDraft.hasExplicitDate)
        assertFalse(allDayDraft.hasExplicitTime)
        assertTrue(allDayDraft.allDay)
        // 2026-12-30 (周三) 的下周三是 2027-01-06 (12月有31天)
        val expectedUtcStart = LocalDate.of(2027, 1, 6).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        assertEquals(expectedUtcStart, allDayDraft.beginEpochMillis)

        val timeless = extractCalendarDraft(
            "一篇关于 Kotlin 协程结构化并发的深度好文 https://kotlinlang.org/docs/coroutines-guide.html",
            fixedNow,
        )
        assertFalse(timeless.hasExplicitDateTime)
        assertNull(timeless.beginEpochMillis)
        assertNull(timeless.endEpochMillis)
        val timelessExtras = buildCalendarInsertExtras(timeless)
        assertNull(timelessExtras.beginEpochMillis)
        assertNull(timelessExtras.endEpochMillis)

        val aiPrompt = buildAiCalendarPrompt(timeless, "协程文章")
        assertTrue(aiPrompt.contains("https://kotlinlang.org/docs/coroutines-guide.html"))
        assertTrue(aiPrompt.contains("日历日程"))
    }

    @Test
    fun discoversAndSelectsObsidianVaultTargetByPriority() {
        val vaultDir = tempFolder.newFolder("PrimaryVault").apply {
            File(this, ".obsidian").mkdirs()
            File(this, "a.md").writeText("# A")
            File(this, "b.md").writeText("# B")
        }
        val mdDir = tempFolder.newFolder("PlainMarkdown").apply {
            File(this, "note.md").writeText("# Note")
        }

        val plainWs = WorkspaceEntity(
            id = Uuid.random().toString(),
            name = "普通开发工作区",
            root = "ws-plain",
            createdAt = 100L,
            updatedAt = 300L,
        )
        val mdWs = WorkspaceEntity(
            id = Uuid.random().toString(),
            name = "阅读摘录库",
            root = "ws-md",
            createdAt = 100L,
            updatedAt = 200L,
            storageMounts = JsonInstant.encodeToString(
                listOf(
                    WorkspaceStorageMount(
                        path = mdDir.absolutePath,
                        writable = true,
                        alias = "reading",
                        kind = StorageMountKind.MARKDOWN_NOTES,
                    )
                )
            ),
        )
        val vaultWs = WorkspaceEntity(
            id = Uuid.random().toString(),
            name = "第二大脑",
            root = "ws-vault",
            createdAt = 100L,
            updatedAt = 100L,
            storageMounts = JsonInstant.encodeToString(
                listOf(
                    WorkspaceStorageMount(
                        path = vaultDir.absolutePath,
                        writable = true,
                        alias = "vault",
                        kind = StorageMountKind.OBSIDIAN_VAULT,
                    )
                )
            ),
        )

        val targets = discoverVaultArchiveTargets(listOf(plainWs, mdWs, vaultWs))
        assertEquals(3, targets.size)
        val selected = selectDefaultVaultTarget(targets)
        assertNotNull(selected)
        assertEquals(StorageMountKind.OBSIDIAN_VAULT, selected!!.kind)
        assertEquals(vaultWs.id, selected.workspaceId)
        assertEquals(2, selected.markdownNoteCount)
    }

    @Test
    fun archivesSharedContentToVaultAtomicallyWithFrontmatterCollisionSafetyAndObsidianGuard() = runTest {
        val vaultDir = tempFolder.newFolder("ArchiveVault").apply {
            File(this, ".obsidian").apply {
                mkdirs()
                File(this, "app.json").writeText("""{"strictLineBreaks":true}""")
            }
        }
        val wsId = Uuid.random().toString()
        val vaultWs = WorkspaceEntity(
            id = wsId,
            name = "Obsidian",
            root = wsId,
            createdAt = 1_000L,
            updatedAt = 1_000L,
            storageMounts = JsonInstant.encodeToString(
                listOf(
                    WorkspaceStorageMount(
                        path = vaultDir.absolutePath,
                        writable = true,
                        alias = "vault",
                        kind = StorageMountKind.OBSIDIAN_VAULT,
                    )
                )
            ),
        )
        dao.upsert(vaultWs)

        val target = selectDefaultVaultTarget(discoverVaultArchiveTargets(listOf(vaultWs)))!!
        val shareBody = "Obsidian 本地优先知识管理实践\nhttps://obsidian.md/blog/local-first/"

        val first = archiveSharedContentToVault(
            workspaceRepository = repository,
            target = target,
            rawText = shareBody,
            folder = "Inbox",
            sharedFileNames = listOf("architecture.png"),
            now = fixedNow,
        )
        assertEquals("Inbox/2026-12-30-obsidian-本地优先知识管理实践.md", first.relativePath)
        val firstFile = File(vaultDir, first.relativePath)
        assertTrue(firstFile.isFile)
        val content = firstFile.readText()
        assertTrue(content.startsWith("---\n"))
        assertTrue(content.contains("""source: "https://obsidian.md/blog/local-first/""""))
        assertTrue(content.contains("""created: "2026-12-30T10:00:00+08:00""""))
        assertTrue(content.contains("- architecture.png"))

        // 同日再次归档同标题内容时自动递增 -2.md，绝不静默覆盖上一篇笔记
        val second = archiveSharedContentToVault(
            workspaceRepository = repository,
            target = target,
            rawText = shareBody,
            folder = "Inbox",
            now = fixedNow,
        )
        assertEquals("Inbox/2026-12-30-obsidian-本地优先知识管理实践-2.md", second.relativePath)
        assertTrue(File(vaultDir, second.relativePath).isFile)

        // 严禁将归档目录指向 .obsidian 或其任何子路径/越界变体
        assertThrows(ObsidianProtectedPathException::class.java) {
            sanitizeVaultRelativeFolder(".obsidian")
        }
        assertThrows(ObsidianProtectedPathException::class.java) {
            kotlinx.coroutines.runBlocking {
                archiveSharedContentToVault(
                    workspaceRepository = repository,
                    target = target,
                    rawText = shareBody,
                    folder = "Inbox/../.obsidian/plugins",
                    now = fixedNow,
                )
            }
        }
        assertEquals("""{"strictLineBreaks":true}""", File(vaultDir, ".obsidian/app.json").readText())
    }

    @Test
    fun shareHandlerVmBindsSelectedAssistantToVaultWorkspaceWhenRequested() = runTest {
        val assistantA = Assistant(id = Uuid.random(), name = "默认助手")
        val assistantB = Assistant(id = Uuid.random(), name = "笔记助手")
        settingsStore.awaitLoaded()
        settingsStore.update { current ->
            current.copy(
                assistantId = assistantA.id,
                assistants = listOf(assistantA, assistantB),
            )
        }

        val targetWsUuid = Uuid.random()
        val vm = ShareHandlerVM(
            text = "明天上午10点 产品评审",
            settingsStore = settingsStore,
            workspaceRepository = repository,
        )
        assertTrue(vm.initialCalendarDraft.hasExplicitDateTime)

        vm.selectAssistantForVault(
            assistantId = assistantB.id,
            bindWorkspaceId = targetWsUuid.toString(),
        )

        val updated = settingsStore.awaitLoaded()
        assertEquals(assistantB.id, updated.assistantId)
        val boundAssistant = updated.assistants.first { it.id == assistantB.id }
        assertEquals(targetWsUuid, boundAssistant.workspaceId)
        assertNull(updated.assistants.first { it.id == assistantA.id }.workspaceId)
    }
}
