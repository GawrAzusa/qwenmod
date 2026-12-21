package me.rerere.workspace

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * MOD r25 (F-RTOOLS-20 / F-RTOOLS-22 / F-RTOOLS-23):
 * 删除必须不跟随软链。
 *
 * 原来的 `File.deleteRecursively()` 会跟随目录软链删到链接目标里去——工作区里一条
 * `ln -s /sdcard ~/sdcard` 就足以在"删除工作区 / 清理 /tmp / 重装 rootfs"时把共享存储
 * 里的真实文件递归删掉。这里改用 `Files.walkFileTree`（默认不 FOLLOW_LINKS）：
 * 软链被当作普通文件访问，只删链接本身；目录删除结果也会如实返回，不再静默忽略。
 */
object SafeDelete {
    /** 删除文件或目录树，不跟随软链，返回是否全部删除成功（目标本就不存在视为成功）。 */
    fun deleteTree(root: File): Boolean {
        val start = root.toPath()
        if (!Files.exists(start) && !Files.isSymbolicLink(start)) return true
        var ok = true
        try {
            Files.walkFileTree(start, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    // 软链在这里出现（isSymbolicLink = true），deleteIfExists 只删链接本身
                    if (!runCatching { Files.deleteIfExists(file) }.getOrDefault(false)) ok = false
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                    if (!runCatching { Files.deleteIfExists(file) }.getOrDefault(false)) ok = false
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) {
                        ok = false
                        return FileVisitResult.CONTINUE
                    }
                    if (!runCatching { Files.deleteIfExists(dir) }.getOrDefault(false)) ok = false
                    return FileVisitResult.CONTINUE
                }
            })
        } catch (t: Throwable) {
            return false
        }
        return ok && !Files.exists(start)
    }

    /** 删除单个文件或软链（不触碰链接目标），返回是否成功。 */
    fun deleteLinkOrFile(file: File): Boolean {
        if (Files.isSymbolicLink(file.toPath())) {
            return runCatching { Files.deleteIfExists(file.toPath()) }.getOrDefault(false)
        }
        return runCatching { file.delete() }.getOrDefault(false)
    }

    /**
     * 把 [path] 规范化后判断它是否仍在 [root] 之内（软链会被解析）。
     * 用于"只允许删除自己管辖目录内的东西"这类边界判断。
     */
    fun isInside(root: File, path: File): Boolean {
        val rootCanonical = runCatching { root.canonicalFile }.getOrNull() ?: return false
        val targetCanonical = runCatching { path.canonicalFile }.getOrNull() ?: return false
        if (rootCanonical == targetCanonical) return false
        return targetCanonical.path.startsWith(rootCanonical.path + File.separator)
    }
}
