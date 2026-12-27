package me.rerere.workspace

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.TimeUnit

interface WorkspaceShellRunner {
    fun execute(context: WorkspaceShellContext): WorkspaceCommandResult

    /** 在后台启动命令并立即返回, [id] 用来命名日志文件; [WorkspaceShellContext.timeoutMillis] 不起作用 */
    fun startBackground(context: WorkspaceShellContext, id: String): WorkspaceBackgroundCommand =
        throw UnsupportedOperationException("Background commands are not supported by this shell")

    /** 交互式终端的启动参数, 不支持交互式终端时返回 null */
    fun terminalLaunch(context: WorkspaceTerminalContext): WorkspaceTerminalLaunch? = null
}

data class WorkspaceTerminalContext(
    val filesDir: File,
    val linuxDir: File,
    val tempDir: File,
    val bindMounts: List<WorkspaceBindMount> = emptyList(),
    val shellCompatibilityMode: Boolean = false,
)

/** 交给终端模拟器拉起的本地进程 */
data class WorkspaceTerminalLaunch(
    val executable: String,
    val cwd: String,
    val args: List<String>,
    val env: List<String>,
)

data class WorkspaceShellContext(
    val root: String,
    val command: String,
    val cwd: String,
    val filesDir: File,
    val linuxDir: File,
    val tempDir: File,
    val workingDir: File,
    val timeoutMillis: Long,
    val stdin: ByteArray? = null,
    val bindMounts: List<WorkspaceBindMount> = emptyList(),
    val shellCompatibilityMode: Boolean = false,
)

class HostShellRunner : WorkspaceShellRunner {
    private val shell: String by lazy { defaultShell() }
    private val isWindows: Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

    override fun execute(context: WorkspaceShellContext): WorkspaceCommandResult {
        // Java 在 Windows 上给 MSYS/Git Bash 的 -c 参数转义引号时会被二次解析，改用临时脚本文件传命令
        if (isWindows) {
            val script = Files.createTempFile("rikkahub-command-", ".sh")
            try {
                script.toFile().writeText(context.command)
                val process = ProcessBuilder(shell, script.toFile().absolutePath.replace('\\', '/'))
                    .directory(context.workingDir)
                    .redirectErrorStream(false)
                    .start()
                return process.readResult(context.timeoutMillis, context.stdin)
            } finally {
                runCatching { Files.deleteIfExists(script) }
            }
        }
        val process = ProcessBuilder(shell, "-c", context.command)
            .directory(context.workingDir)
            .redirectErrorStream(false)
            .start()
        return process.readResult(context.timeoutMillis, context.stdin)
    }

    private fun defaultShell(): String {
        if (File("/system/bin/sh").exists()) return "/system/bin/sh"
        if (File("/bin/sh").exists()) return "/bin/sh"
        if (!System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)) return "/bin/sh"
        return findWindowsShell() ?: "sh"
    }

    // Windows 本地测试/桌面环境没有 /bin/sh, 优先复用 PATH 里的 Git Bash
    private fun findWindowsShell(): String? {
        val pathEntries = System.getenv("PATH").orEmpty()
            .split(File.pathSeparatorChar)
            .map { it.trim().trim('"') }
            .filter { it.isNotEmpty() }
            // Git 安装目录的 cmd/bin 入口指向配套的 bin/sh.exe, 它负责初始化 MSYS 根目录和 PATH
        val fromGitEntry = pathEntries.asSequence()
            .mapNotNull { entry ->
                val dir = File(entry)
                if (dir.name.equals("cmd", ignoreCase = true) || dir.name.equals("bin", ignoreCase = true)) {
                    dir.parentFile?.let { File(it, "bin/sh.exe") }
                } else {
                    null
                }
            }
            .firstOrNull { it.isFile }
        if (fromGitEntry != null) return fromGitEntry.absolutePath
        val direct = pathEntries.asSequence()
            .filterNot { it.replace('\\', '/').endsWith("/usr/bin", ignoreCase = true) }
            .flatMap { dir -> sequenceOf("sh.exe", "bash.exe").map { File(dir, it) } }
            .firstOrNull { it.isFile }
        if (direct != null) return direct.absolutePath
        val fromGitCmd = pathEntries.asSequence()
            .mapNotNull { File(it).parentFile }
            .flatMap { gitRoot ->
                sequenceOf("bin/sh.exe", "usr/bin/sh.exe", "bin/bash.exe")
                    .map { relative -> File(gitRoot, relative) }
            }
            .firstOrNull { it.isFile }
        if (fromGitCmd != null) return fromGitCmd.absolutePath
        val common = listOf(
            System.getenv("ProgramFiles").orEmpty(),
            System.getenv("ProgramFiles(x86)").orEmpty(),
            System.getenv("LOCALAPPDATA").orEmpty(),
        ).filter { it.isNotBlank() }
            .flatMap { base ->
                listOf(
                    File(base, "Git/bin/sh.exe"),
                    File(base, "Git/usr/bin/sh.exe"),
                    File(base, "Programs/Git/bin/sh.exe"),
                    File(base, "Programs/Git/usr/bin/sh.exe"),
                )
            }
            .firstOrNull { it.isFile }
        return common?.absolutePath
    }
}

// 单个流保留的最大字符数, 防止命令疯狂输出导致 OOM 或撑爆 LLM 上下文
const val MAX_OUTPUT_CHARS = 128 * 1024

/** 等待命令结束并收集输出; 超时或线程被中断时用 [terminate] 结束进程 */
fun Process.readResult(
    timeoutMillis: Long,
    stdin: ByteArray? = null,
    terminate: Process.() -> Unit = { destroyForcibly() },
): WorkspaceCommandResult {
    val stdout = StreamCollector(inputStream)
    val stderr = StreamCollector(errorStream)
    val stdinWriter = stdin?.let { bytes -> StreamWriter(outputStream, bytes) }
    if (stdinWriter == null) {
        // 没有 stdin 输入时立即关闭管道, 让子进程读到 EOF;
        // 否则 cat/gh/kubectl 等按 isatty 判断的工具会把这根永不写入的管道当成待输入流而永久阻塞
        try {
            outputStream.close()
        } catch (_: IOException) {
            // 子进程已提前退出导致管道关闭, 忽略
        }
    }
    try {
        val finished = waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
        if (!finished) {
            terminate()
        }
        stdinWriter?.join(1_000)
        stdout.join(1_000)
        stderr.join(1_000)
        return WorkspaceCommandResult(
            exitCode = if (finished) exitValue() else -1,
            stdout = stdout.text(),
            stderr = stderr.text(),
            timedOut = !finished,
            truncated = stdout.truncated || stderr.truncated,
        )
    } catch (e: InterruptedException) {
        // 调用方线程被中断（如协程取消时的 runInterruptible），杀掉进程避免命令继续执行
        terminate()
        // 进程被杀后 stdout/stderr 会关闭, 这里 join 回收两个采集线程, 避免每次取消泄漏一对线程
        stdinWriter?.join(1_000)
        stdout.join(1_000)
        stderr.join(1_000)
        throw e
    }
}

internal class StreamWriter(
    private val stream: java.io.OutputStream,
    private val bytes: ByteArray,
) {
    private val thread = Thread {
        try {
            stream.use { output ->
                output.write(bytes)
                output.flush()
            }
        } catch (_: IOException) {
            // 子进程提前退出或被强杀时 stdin 可能关闭, 忽略即可, 退出状态会由进程本身返回
        }
    }.apply {
        isDaemon = true
        start()
    }

    fun join(millis: Long) = thread.join(millis)
}

internal class StreamCollector(
    stream: InputStream,
    private val maxChars: Int = MAX_OUTPUT_CHARS,
) {
    private val builder = StringBuilder()

    @Volatile
    var truncated = false
        private set

    private val thread = Thread {
        try {
            stream.bufferedReader().use { reader ->
                val buffer = CharArray(4096)
                while (true) {
                    val read = reader.read(buffer)
                    if (read < 0) break
                    // 超出上限后继续读到 EOF 并丢弃，否则管道写满会阻塞子进程导致其无法退出
                    synchronized(builder) {
                        val remaining = maxChars - builder.length
                        if (remaining > 0) {
                            builder.append(buffer, 0, minOf(read, remaining))
                        }
                        if (read > remaining) {
                            truncated = true
                        }
                    }
                }
            }
        } catch (_: IOException) {
            // 进程被强杀（超时/取消）时流会被关闭，阻塞中的 read 会抛 InterruptedIOException 等，
            // 保留已读取的内容即可；不能让异常逃逸，否则会触发线程默认异常处理导致应用崩溃
        }
    }.apply {
        // 设为 daemon: 即使 proot grandchild 残留 fd 导致 read() 永久阻塞, 也不会阻止 JVM 退出
        isDaemon = true
        start()
    }

    fun join(millis: Long) = thread.join(millis)

    fun text(): String = synchronized(builder) { builder.toString() }
}

/** POSIX shell 单引号转义 */
internal fun String.shellQuote(): String =
    "'" + replace("'", "'\"'\"'") + "'"
