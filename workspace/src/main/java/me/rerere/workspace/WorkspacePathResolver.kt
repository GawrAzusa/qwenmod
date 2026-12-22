package me.rerere.workspace

import java.io.File
import java.nio.file.Files

/** 将执行环境内的绝对路径解析成真实落点，解析失败（软链循环、非法路径等）返回 null */
fun interface WorkspacePathResolver {
    fun resolve(path: String): String?
}

/**
 * MOD r28 (F-RTOOLS-21): 按 PRoot 内的命名空间解析软链。
 *
 * 工作区写入工具最终是在 PRoot 里执行 `cat > path`，PRoot 会把绝对软链按 Rootfs 内的
 * 挂载表解析（例如 /workspace/link -> /upload 会落到要审批的 /upload）。
 * 宿主机上直接跟着软链走会被带到宿主机根路径，和 PRoot 内不是同一个地方，
 * 所以这里沿 guest 路径逐段检查宿主机上的软链节点，再把软链目标当作 guest 路径继续解析。
 */
internal class GuestSymlinkResolver(
    private val rootfsDir: File,
    private val workspaceFilesDir: File,
    bindMounts: List<WorkspaceBindMount>,
    private val isSymlink: (File) -> Boolean = { Files.isSymbolicLink(it.toPath()) },
    private val readLink: (File) -> String? = {
        runCatching { Files.readSymbolicLink(it.toPath()).toString() }.getOrNull()
    },
) : WorkspacePathResolver {

    private data class MountPoint(val target: String, val source: File)

    private val mounts: List<MountPoint> = buildList {
        add(MountPoint(WorkspaceManager.ROOTFS_WORKSPACE_DIR, workspaceFilesDir))
        bindMounts.forEach { mount ->
            add(MountPoint(mount.target.trimEnd('/').ifEmpty { "/" }, mount.source))
        }
        WorkspaceManager.KERNEL_FS_MOUNTS.forEach { path ->
            add(MountPoint(path, File(path)))
        }
    }.sortedByDescending { it.target.length }

    override fun resolve(path: String): String? {
        if (!path.startsWith("/") || path.contains('\u0000')) return null

        val resolved = ArrayList<String>()
        val pending = ArrayDeque<String>()
        path.split('/').forEach { if (it.isNotEmpty()) pending.addLast(it) }
        var hops = 0

        while (pending.isNotEmpty()) {
            val segment = pending.removeFirst()
            when (segment) {
                "", "." -> continue
                ".." -> {
                    if (resolved.isEmpty()) return null
                    resolved.removeAt(resolved.lastIndex)
                    continue
                }
            }

            val candidate = ArrayList<String>(resolved.size + 1).apply {
                addAll(resolved)
                add(segment)
            }
            val guestPath = candidate.toGuestPath()
            if (isMountPoint(guestPath)) {
                resolved.add(segment)
                continue
            }

            val hostFile = hostFile(candidate)
            if (!isSymlink(hostFile)) {
                resolved.add(segment)
                continue
            }

            if (++hops > MAX_SYMLINK_HOPS) return null
            val target = readLink(hostFile)?.takeIf { it.isNotEmpty() } ?: return null
            val targetParts = target.split('/').filter { it.isNotEmpty() }
            if (target.startsWith("/")) {
                resolved.clear()
            }
            for (i in targetParts.indices.reversed()) {
                pending.addFirst(targetParts[i])
            }
        }

        return if (resolved.isEmpty()) "/" else resolved.joinToString("/", prefix = "/")
    }

    private fun isMountPoint(guestPath: String): Boolean =
        guestPath == "/" || mounts.any { it.target == guestPath }

    private fun hostFile(segments: List<String>): File {
        val guestPath = segments.toGuestPath()
        mounts.firstOrNull { mount ->
            mount.target == "/" || guestPath == mount.target || guestPath.startsWith("${mount.target}/")
        }?.let { mount ->
            val relative = when {
                mount.target == "/" -> guestPath.trimStart('/')
                guestPath == mount.target -> ""
                else -> guestPath.removePrefix("${mount.target}/")
            }
            return if (relative.isEmpty()) mount.source else File(mount.source, relative)
        }
        val relative = guestPath.trimStart('/')
        return if (relative.isEmpty()) rootfsDir else File(rootfsDir, relative)
    }

    private fun List<String>.toGuestPath(): String =
        if (isEmpty()) "/" else joinToString("/", prefix = "/")

    private companion object {
        /** 与 Linux 的 MAXSYMLINKS 对齐，超过视为软链循环，按不可写处理 */
        const val MAX_SYMLINK_HOPS = 40
    }
}