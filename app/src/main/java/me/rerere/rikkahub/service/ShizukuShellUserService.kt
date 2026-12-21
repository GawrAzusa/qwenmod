package me.rerere.rikkahub.service

import android.content.Context
import android.os.Process
import android.os.SystemClock
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

/**
 * MOD r18.9: runs inside a Shizuku UserService process (shell uid, uid 2000 on non-root Shizuku).
 * Same transport as VirtualScreenUserService (which works on the target device), so the
 * shizuku_shell tool no longer depends on Shizuku's private newProcess() reflection path.
 *
 * All command execution, stream draining, timeout and kill logic happens inside this process:
 * closing stdin immediately (commands that read stdin get EOF instead of hanging), draining
 * stdout/stderr on dedicated daemon threads, and bounded waitFor + destroy/destroyForcibly.
 */
@androidx.annotation.Keep
class ShizukuShellUserService @androidx.annotation.Keep constructor(
    @Suppress("UNUSED_PARAMETER") ignored: Context?,
) : IShizukuShell.Stub() {

    @androidx.annotation.Keep
    constructor() : this(null)

    override fun execShell(command: String, timeoutMs: Int, maxOutputChars: Int): String {
        val startedAt = SystemClock.elapsedRealtime()
        val timeout = timeoutMs.coerceIn(200, 60_000)
        val cap = maxOutputChars.coerceIn(256, 32_000)
        val result = JSONObject()
        result.put("service_uid", Process.myUid())
        result.put("service_pid", Process.myPid())
        result.put("timeout_ms", timeout)
        try {
            val process = ProcessBuilder("/system/bin/sh", "-c", command).start()
            result.put("pid", runCatching { process.pid() }.getOrDefault(-1L))
            // 关闭 stdin：避免读 stdin 的命令一直等待输入，也让 shell 立刻拿到 EOF
            runCatching { process.outputStream.close() }

            val out = StringBuilder()
            val err = StringBuilder()
            val outTruncated = AtomicBoolean(false)
            val errTruncated = AtomicBoolean(false)

            fun drain(stream: InputStream, sb: StringBuilder, truncated: AtomicBoolean) = Thread {
                runCatching {
                    stream.bufferedReader(Charsets.UTF_8).use { reader ->
                        val buf = CharArray(2048)
                        while (true) {
                            val n = reader.read(buf)
                            if (n < 0) break
                            synchronized(sb) {
                                val room = cap - sb.length
                                if (room > 0) {
                                    sb.append(buf, 0, minOf(n, room))
                                    if (n > room) truncated.set(true)
                                } else if (n > 0) {
                                    truncated.set(true)
                                }
                            }
                        }
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }

            val outThread = drain(process.inputStream, out, outTruncated)
            val errThread = drain(process.errorStream, err, errTruncated)

            val finished = runCatching {
                process.waitFor(timeout.toLong(), TimeUnit.MILLISECONDS)
            }.getOrDefault(false)
            var timedOut = false
            if (!finished) {
                timedOut = true
                runCatching { process.destroy() }
                val terminated = runCatching {
                    process.waitFor(400, TimeUnit.MILLISECONDS)
                }.getOrDefault(false)
                if (!terminated) {
                    runCatching { process.destroyForcibly() }
                    runCatching { process.waitFor(600, TimeUnit.MILLISECONDS) }
                }
                // 主动关流，唤醒可能还阻塞在 read() 上的排空线程
                runCatching { process.inputStream.close() }
                runCatching { process.errorStream.close() }
            }
            runCatching { outThread.join(700) }
            runCatching { errThread.join(700) }

            val exitCode = if (timedOut) -1 else runCatching { process.exitValue() }.getOrDefault(-1)
            result.put("exit_code", exitCode)
            result.put("timed_out", timedOut)
            result.put("stdout", synchronized(out) { out.toString() })
            result.put("stderr", synchronized(err) { err.toString() })
            result.put("truncated", outTruncated.get() || errTruncated.get())
            if (timedOut) {
                result.put("message", "Command timed out after ${timeout}ms and was terminated")
            }
        } catch (t: Throwable) {
            result.put("exit_code", -1)
            result.put("timed_out", false)
            result.put("stdout", "")
            result.put("stderr", "")
            result.put("truncated", false)
            result.put("error", "${t.javaClass.simpleName}: ${t.message.orEmpty()}")
        }
        result.put("elapsed_ms", SystemClock.elapsedRealtime() - startedAt)
        return result.toString()
    }
}