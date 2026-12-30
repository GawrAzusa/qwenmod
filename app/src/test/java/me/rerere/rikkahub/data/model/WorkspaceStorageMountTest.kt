package me.rerere.rikkahub.data.model

import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

private const val ROOT = "/storage/emulated/0"

class WorkspaceStorageMountTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun normalizesSharedStorageAliases() {
        assertEquals("/storage/emulated/0", normalizeStorageMountPath("/sdcard", ROOT))
        assertEquals("/storage/emulated/0/Download", normalizeStorageMountPath(" /sdcard/Download/ ", ROOT))
        assertEquals(
            "/storage/emulated/0/Documents",
            normalizeStorageMountPath("/storage/self/primary/Documents", ROOT)
        )
        assertEquals("/storage/emulated/0/a", normalizeStorageMountPath("/storage/emulated/0/b/../a", ROOT))
        assertEquals("/storage/1234-ABCD/Music", normalizeStorageMountPath("/storage/1234-ABCD/Music", ROOT))
    }

    @Test
    fun aliasesFollowCurrentUser() {
        // 次要用户 / 工作资料的共享存储不在用户 0 下
        assertEquals(
            "/storage/emulated/10/Download",
            normalizeStorageMountPath("/sdcard/Download", "/storage/emulated/10")
        )
        assertEquals("/storage/emulated/10", normalizeStorageMountPath("/storage/self/primary", "/storage/emulated/10"))
    }

    @Test
    fun rejectsPathsOutsideStorage() {
        listOf(
            "",
            "storage/emulated/0",
            "/",
            "/storage",
            "/storage/emulated",
            "/data/data/me.rerere.rikkahub",
            "/storage/emulated/0/../../../data",
            "/sdcardx",
        ).forEach { path ->
            assertThrows(path, IllegalArgumentException::class.java) { normalizeStorageMountPath(path, ROOT) }
        }
    }

    @Test
    fun detectsObsidianVaultAndCountsMarkdownNotesExcludingProtectedDirs() {
        val vaultDir = tempFolder.newFolder("SecondBrain")
        File(vaultDir, ".obsidian").apply {
            mkdirs()
            File(this, "app.json").writeText("{}")
            File(this, "hidden.md").writeText("# should not be counted")
        }
        File(vaultDir, ".git").apply {
            mkdirs()
            File(this, "git-note.md").writeText("# ignored")
        }
        File(vaultDir, "node_modules/pkg").apply {
            mkdirs()
            File(this, "README.md").writeText("# ignored")
        }
        File(vaultDir, "Inbox").apply {
            mkdirs()
            File(this, "2026-12-30-idea.md").writeText("# Idea")
        }
        File(vaultDir, "Projects").apply {
            mkdirs()
            File(this, "minis.markdown").writeText("# Minis")
            File(this, "diagram.png").writeBytes(byteArrayOf(1, 2, 3))
        }

        val inspection = inspectStorageMountDirectory(vaultDir)
        assertEquals(StorageMountKind.OBSIDIAN_VAULT, inspection.kind)
        assertTrue(inspection.hasObsidianConfig)
        assertTrue(inspection.isObsidianVault)
        assertTrue(inspection.isVaultOrMarkdown)
        assertEquals(2, inspection.markdownNoteCount)
        assertEquals("SecondBrain", inspection.suggestedAlias)
    }

    @Test
    fun detectsMarkdownFolderAndPlainDirectory() {
        val mdDir = tempFolder.newFolder("ReadingNotes")
        File(mdDir, "paper.md").writeText("# Paper Summary")

        val mdInspection = inspectStorageMountDirectory(mdDir)
        assertEquals(StorageMountKind.MARKDOWN_NOTES, mdInspection.kind)
        assertFalse(mdInspection.hasObsidianConfig)
        assertTrue(mdInspection.isVaultOrMarkdown)
        assertEquals(1, mdInspection.markdownNoteCount)

        val plainDir = tempFolder.newFolder("Photos")
        File(plainDir, "cat.jpg").writeBytes(byteArrayOf(0xFF.toByte()))
        val plainInspection = inspectStorageMountDirectory(plainDir)
        assertEquals(StorageMountKind.DIRECTORY, plainInspection.kind)
        assertFalse(plainInspection.isVaultOrMarkdown)
        assertEquals(0, plainInspection.markdownNoteCount)
    }

    @Test
    fun suggestsAndSanitizesMountAliases() {
        assertEquals(
            "MyVault",
            suggestStorageMountAlias("/storage/emulated/0/Documents/MyVault", preferVaultFallback = true)
        )
        assertEquals(
            "vault",
            suggestStorageMountAlias("/storage/emulated/0/Documents", preferVaultFallback = true)
        )
        assertEquals(
            "Documents",
            suggestStorageMountAlias("/storage/emulated/0/Documents", preferVaultFallback = false)
        )
        assertEquals(
            "vault",
            suggestStorageMountAlias("/storage/emulated/0", preferVaultFallback = true)
        )
        assertEquals("work-notes", sanitizeStorageMountAlias("  ../work/notes/  "))
        assertEquals("", sanitizeStorageMountAlias(".."))
    }

    @Test
    fun decodesExternalStorageSafTreeDocumentIds() {
        assertEquals(
            "/storage/emulated/0/Obsidian/Vault",
            decodeExternalStorageTreeDocId(
                authority = EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY,
                treeDocumentId = "primary:Obsidian/Vault",
                sharedRoot = ROOT,
            )
        )
        assertEquals(
            "/storage/emulated/0/Documents/Knowledge",
            decodeExternalStorageTreeDocId(
                authority = EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY,
                treeDocumentId = "home:Knowledge",
                sharedRoot = ROOT,
            )
        )
        assertEquals(
            "/storage/9C33-6BBD/Notes",
            decodeExternalStorageTreeDocId(
                authority = EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY,
                treeDocumentId = "9C33-6BBD:Notes",
                sharedRoot = ROOT,
            )
        )
        assertNull(
            decodeExternalStorageTreeDocId(
                authority = "com.google.android.apps.docs.storage",
                treeDocumentId = "12345",
                sharedRoot = ROOT,
            )
        )
    }

    @Test
    fun legacySerializedJsonRemainsBackwardCompatible() {
        val vaultDir = tempFolder.newFolder("LegacyVault")
        File(vaultDir, ".obsidian").mkdirs()
        File(vaultDir, "index.md").writeText("# Home")

        val legacyJson = """[{"path":"${vaultDir.absolutePath.replace("\\", "\\\\")}","writable":true}]"""
        val decoded = JsonInstant.decodeFromString<List<WorkspaceStorageMount>>(legacyJson)
        assertEquals(1, decoded.size)
        val mount = decoded.single()
        assertEquals(StorageMountKind.DIRECTORY, mount.kind)
        assertEquals("LegacyVault", mount.displayAlias())

        val live = mount.resolveEffectiveInspection()
        assertEquals(StorageMountKind.OBSIDIAN_VAULT, live.kind)
        assertEquals(1, live.markdownNoteCount)
    }
}
