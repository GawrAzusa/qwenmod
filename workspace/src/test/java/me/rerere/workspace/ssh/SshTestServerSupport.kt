package me.rerere.workspace.ssh

import me.rerere.workspace.isWindowsHost
import me.rerere.workspace.shellVisiblePath
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.CommandFactory
import org.apache.sshd.server.shell.ProcessShellFactory
import java.io.File
import java.nio.file.Files

internal const val TEST_REMOTE_DIR = "/remote"

/**
 * 测试用 SSH 服务器把虚拟路径 /remote 映射到临时目录，并把命令交给本机 POSIX shell
 * （Windows 上为 Git Bash）执行；其他平台与生产逻辑保持一致。
 */
internal fun sshTestCommandFactory(
    shell: String,
    home: File,
    actualRemoteDir: File,
    virtualRemoteDir: String = TEST_REMOTE_DIR,
): CommandFactory = CommandFactory { channel, command ->
    val translated = command.replace(virtualRemoteDir, shellVisiblePath(actualRemoteDir))
    val homePath = shellVisiblePath(home)
    val remoteShell = if (isWindowsHost) "/bin/bash" else "/bin/sh"
    val prepared = "export HOME=${quote(homePath)} SHELL=${quote(remoteShell)}; $translated"
    val scriptDir = actualRemoteDir.parentFile ?: actualRemoteDir
    object : ProcessShellFactory(prepared, listOf("-c", prepared)) {
        override fun resolveEffectiveCommand(
            session: ChannelSession,
            command: String,
            elements: List<String>,
        ): List<String> = if (isWindowsHost) {
            // Windows 上把复杂命令写进脚本文件，避免 Java 为 MSYS shell 转义 -c 参数时破坏引号
            val script = Files.createTempFile(scriptDir.toPath(), "ssh-command-", ".sh")
            script.toFile().writeText(command)
            listOf(shell, script.toFile().absolutePath.replace('\\', '/'))
        } else {
            listOf(shell, "-c", command)
        }
    }.createShell(channel)
}

private fun quote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"