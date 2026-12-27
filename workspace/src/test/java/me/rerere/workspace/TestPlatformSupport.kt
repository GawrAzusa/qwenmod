package me.rerere.workspace

import java.io.File
import java.nio.file.Files

internal val isWindowsHost: Boolean =
    System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

/** Windows 普通账户没有创建符号链接的特权，相关断言按能力降级 */
internal fun supportsSymbolicLinks(): Boolean {
    val dir = Files.createTempDirectory("rikkahub-symlink-check").toFile()
    return try {
        Files.createSymbolicLink(
            File(dir, "link").toPath(),
            File(dir, "target").toPath(),
        )
        true
    } catch (_: Throwable) {
        false
    } finally {
        dir.deleteRecursively()
    }
}

/** 供本地 Workspace/SSH 单测在 Windows 上找 Git Bash，POSIX 系统沿用 /bin/sh */
internal fun findTestShell(): String? {
    if (File("/bin/sh").exists()) return "/bin/sh"
    if (!isWindowsHost) return null
    val pathEntries = System.getenv("PATH").orEmpty()
        .split(File.pathSeparatorChar)
        .map { it.trim().trim('"') }
        .filter { it.isNotEmpty() }
    pathEntries.asSequence()
        .mapNotNull { entry ->
            val dir = File(entry)
            if (dir.name.equals("cmd", ignoreCase = true) || dir.name.equals("bin", ignoreCase = true)) {
                dir.parentFile?.let { File(it, "bin/sh.exe") }
            } else {
                null
            }
        }
        .firstOrNull { it.isFile }
        ?.let { return it.absolutePath }
    pathEntries.asSequence()
        .filterNot { it.replace('\\', '/').endsWith("/usr/bin", ignoreCase = true) }
        .flatMap { dir -> sequenceOf("sh.exe", "bash.exe").map { File(dir, it) } }
        .firstOrNull { it.isFile }
        ?.let { return it.absolutePath }
    pathEntries.asSequence()
        .mapNotNull { File(it).parentFile }
        .flatMap { root ->
            sequenceOf("bin/sh.exe", "usr/bin/sh.exe", "bin/bash.exe").map { File(root, it) }
        }
        .firstOrNull { it.isFile }
        ?.let { return it.absolutePath }
    val common = listOf(
        System.getenv("ProgramFiles").orEmpty(),
        System.getenv("ProgramFiles(x86)").orEmpty(),
        System.getenv("LOCALAPPDATA").orEmpty(),
    ).filter { it.isNotBlank() }
    return common.asSequence()
        .flatMap { base ->
            sequenceOf(
                File(base, "Git/bin/sh.exe"),
                File(base, "Git/usr/bin/sh.exe"),
                File(base, "Programs/Git/bin/sh.exe"),
                File(base, "Programs/Git/usr/bin/sh.exe"),
            )
        }
        .firstOrNull { it.isFile }
        ?.absolutePath
}

/** Git Bash 可见的绝对路径（/c/...），POSIX 上就是普通绝对路径 */
internal fun shellVisiblePath(file: File): String {
    val absolute = file.absoluteFile.normalize().path.replace('\\', '/')
    if (!isWindowsHost) return absolute
    return if (absolute.length >= 2 && absolute[1] == ':') {
        "/${absolute[0].lowercaseChar()}/${absolute.substring(3)}"
    } else {
        absolute
    }
}