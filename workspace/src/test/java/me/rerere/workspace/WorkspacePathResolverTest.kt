package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WorkspacePathResolverTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private class Fixture(
        val base: File,
        val files: File,
        val links: MutableMap<File, String>,
        val resolver: GuestSymlinkResolver,
        val layout: WorkspaceLayout,
    ) {
        fun link(file: File, target: String) {
            links[file] = target
        }
    }

    private fun fixture(
        writableRoots: List<String> = listOf("/workspace", "/tmp", "/skills"),
        approvalRoots: List<String> = listOf("/upload"),
        mounts: (File) -> List<WorkspaceBindMount>,
    ): Fixture {
        val base = tempFolder.newFolder()
        val rootfs = File(base, "rootfs").apply { mkdirs() }
        val files = File(base, "files").apply { mkdirs() }
        val links = mutableMapOf<File, String>()
        val resolver = GuestSymlinkResolver(
            rootfsDir = rootfs,
            workspaceFilesDir = files,
            bindMounts = mounts(base),
            isSymlink = { links.containsKey(it) },
            readLink = { links[it] },
        )
        val layout = WorkspaceLayout(
            workspaceDir = "/workspace",
            writableRoots = writableRoots,
            approvalRoots = approvalRoots,
            pathResolver = resolver,
        )
        return Fixture(base, files, links, resolver, layout)
    }

    @Test
    fun symlinkInsideWorkspaceToApprovalMountRequiresApproval() {
        val fx = fixture { base ->
            listOf(
                WorkspaceBindMount(File(base, "skills").apply { mkdirs() }, "/skills", writable = true),
                WorkspaceBindMount(File(base, "upload").apply { mkdirs() }, "/upload"),
            )
        }
        val skills = File(fx.base, "skills")
        fx.link(File(fx.files, "link"), "/upload")
        fx.link(File(fx.files, "rel"), "../upload")
        fx.link(File(fx.files, "chain"), "/workspace/rel")
        fx.link(File(skills, "to-ws"), "/workspace/ok.txt")
        fx.link(File(skills, "evil"), "/upload/x")

        assertEquals("/upload/payload.txt", fx.resolver.resolve("/workspace/link/payload.txt"))
        assertEquals("/upload/payload.txt", fx.resolver.resolve("/workspace/rel/payload.txt"))
        assertEquals("/upload", fx.resolver.resolve("/workspace/chain"))

        assertFalse(fx.layout.isWritable("/workspace/link"))
        assertFalse(fx.layout.isWritable("/workspace/link/payload.txt"))
        assertFalse(fx.layout.isWritable("/workspace/rel/payload.txt"))
        assertFalse(fx.layout.isWritable("/workspace/chain"))

        assertTrue(fx.layout.isWritable("/workspace/ok.txt"))
        assertTrue(fx.layout.isWritable("/workspace/normal/../ok.txt"))
        assertTrue(fx.layout.isWritable("/skills/to-ws"))
        assertFalse(fx.layout.isWritable("/skills/evil"))
    }

    @Test
    fun symlinkIntoNestedApprovalMountRequiresApproval() {
        val fx = fixture(
            writableRoots = listOf("/workspace", "/tmp", "/storage/emulated/0"),
            approvalRoots = listOf("/storage/emulated/0/Documents"),
        ) { base ->
            listOf(
                WorkspaceBindMount(File(base, "shared").apply { mkdirs() }, "/storage/emulated/0", writable = true),
                WorkspaceBindMount(File(base, "documents").apply { mkdirs() }, "/storage/emulated/0/Documents"),
            )
        }
        val shared = File(fx.base, "shared")
        fx.link(File(shared, "doc-link"), "/storage/emulated/0/Documents")
        fx.link(File(shared, "rel-doc"), "Documents")

        assertEquals("/storage/emulated/0/Documents/a.txt", fx.resolver.resolve("/storage/emulated/0/doc-link/a.txt"))
        assertFalse(fx.layout.isWritable("/storage/emulated/0/doc-link/a.txt"))
        assertFalse(fx.layout.isWritable("/storage/emulated/0/rel-doc/a.txt"))
        assertTrue(fx.layout.isWritable("/storage/emulated/0/Download/a.txt"))
    }

    @Test
    fun lexicalApprovalPathStaysDeniedEvenIfSymlinkPointsIntoWorkspace() {
        val fx = fixture(
            writableRoots = listOf("/workspace", "/tmp"),
        ) { base ->
            listOf(WorkspaceBindMount(File(base, "upload").apply { mkdirs() }, "/upload"))
        }
        fx.link(File(fx.base, "upload/back"), "/workspace/ok.txt")

        assertEquals("/workspace/ok.txt", fx.resolver.resolve("/upload/back"))
        assertFalse(fx.layout.isWritable("/upload/back"))
    }

    @Test
    fun symlinkLoopAndEscapingRootFailClosed() {
        val fx = fixture { emptyList() }
        fx.link(File(fx.files, "a"), "b")
        fx.link(File(fx.files, "b"), "a")
        fx.link(File(fx.files, "escape"), "../../../upload")

        assertNull(fx.resolver.resolve("/workspace/a"))
        assertFalse(fx.layout.isWritable("/workspace/a"))
        assertNull(fx.resolver.resolve("/workspace/escape"))
        assertFalse(fx.layout.isWritable("/workspace/escape"))
    }

    @Test
    fun managerLayoutAttachesResolverOnlyWhenRootIsGiven() {
        val manager = WorkspaceManager(baseDir = tempFolder.newFolder("workspaces"))
        assertNull(manager.layout().pathResolver)
        assertTrue(manager.layout(root = "ws").pathResolver != null)
    }
}