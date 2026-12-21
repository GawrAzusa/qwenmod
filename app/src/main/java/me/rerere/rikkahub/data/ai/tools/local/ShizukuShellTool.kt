package me.rerere.rikkahub.data.ai.tools.local

import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import rikka.shizuku.Shizuku
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * MOD r18.5: Shizuku-backed ADB shell tool (shell uid). Off by default in every assistant's local
 * tools, has a hard timeout, bounded output, and requires confirm=true for destructive commands.
 */
private const val SHIZUKU_SHELL_REQUEST_CODE = 1002
private const val SHELL_DEFAULT_TIMEOUT_MS = 10_000L
private const val SHELL_MAX_TIMEOUT_MS = 30_000L
private const val SHELL_MAX_OUTPUT_CHARS = 12_000

private val newProcessMethod by lazy {
    // Shizuku.newProcess is private in api 13.x; reflect it like VirtualScreenManager.collectLogcat
    Shizuku::class.java.getDeclaredMethod(
        "newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java
    ).apply { isAccessible = true }
}

private val dangerousCommandPatterns = listOf(
    Regex("""(^|[;&|]\s*)(reboot|shutdown|poweroff)\b""", RegexOption.IGNORE_CASE),
    Regex("""\brm\s+(-[a-zA-Z]*[rf][a-zA-Z]*\s+)+(/|/\*|/data|/system|/sdcard)(/|\s|$)""", RegexOption.IGNORE_CASE),
    Regex("""\bmkfs(\.|\s)""", RegexOption.IGNORE_CASE),
    Regex("""\bdd\b[^;&|]*\bof=/dev/""", RegexOption.IGNORE_CASE),
    Regex("""\bpm\s+(uninstall|clear)\b""", RegexOption.IGNORE_CASE),
    Regex("""\bsettings\s+put\s+global\b""", RegexOption.IGNORE_CASE),
    Regex("""\bwipe\s+(data|userdata)\b""", RegexOption.IGNORE_CASE),
)

internal fun buildShizukuShellTool(): Tool = Tool(
    name = "shizuku_shell",
    description = """
        Run an ADB shell command (sh -c) as the Shizuku shell user (uid 2000, same privilege as adb shell).
        Requires Shizuku service running and permission granted; if not granted the first call requests
        Shizuku permission and asks the user to allow it, then retry. Prefer read-only inspection commands
        first; explain before changing system state. Destructive commands (reboot, pm uninstall/clear,
        settings put global, rm -rf on system/data paths, dd/mkfs) are refused unless confirm=true and
        the user has explicitly agreed. Timeout defaults to 10s (max 30s); stdout/stderr are capped at
        about 12k characters each and longer output sets truncated=true. Do not use this for interactive
        or long-running commands; there is no stdin.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("command", buildJsonObject { put("type", "string") })
                put("timeout_ms", buildJsonObject { put("type", "integer") })
                put("confirm", buildJsonObject { put("type", "boolean") })
            },
            required = listOf("command")
        )
    },
    execute = { args ->
        val json = args.jsonObject
        fun text(value: String) = listOf(UIMessagePart.Text(value))
        fun err(message: String) = text(
            buildJsonObject { put("error", message) }.toString()
        )

        val command = json["command"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (command.isEmpty()) return@Tool err("command is required")
        val confirm = json["confirm"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() == true
        if (!confirm && dangerousCommandPatterns.any { it.containsMatchIn(command) }) {
            return@Tool err(
                "High-risk command blocked: confirm with the user first and pass confirm=true if the user explicitly agreed."
            )
        }
        val timeoutMs = (json["timeout_ms"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
            ?: SHELL_DEFAULT_TIMEOUT_MS).coerceIn(1_000L, SHELL_MAX_TIMEOUT_MS)

        // Shizuku binder / permission preflight
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!binderAlive) {
            return@Tool err("Shizuku service is not running. Ask the user to open Shizuku and activate it, then retry.")
        }
        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!granted) {
            try {
                withContext(Dispatchers.Main.immediate) {
                    Shizuku.requestPermission(SHIZUKU_SHELL_REQUEST_CODE)
                }
            } catch (error: Throwable) {
                return@Tool err("Shizuku permission not granted and request failed: ${error.message}")
            }
            return@Tool err(
                "Shizuku permission not granted. A permission dialog was requested; ask the user to allow Shizuku access, then retry this tool."
            )
        }

        withContext(Dispatchers.IO) {
            val process = try {
                newProcessMethod.invoke(null, arrayOf("sh", "-c", command), null, null) as Process
            } catch (t: Throwable) {
                return@withContext err("Failed to start shell process: ${t.message ?: t.javaClass.simpleName}")
            }

            val out = StringBuilder()
            val errBuf = StringBuilder()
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
                                val room = SHELL_MAX_OUTPUT_CHARS - sb.length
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
            val errThread = drain(process.errorStream, errBuf, errTruncated)

            var timedOut = false
            val finished = runCatching { process.waitFor(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
            if (!finished) {
                timedOut = true
                runCatching { process.destroy() }
                val terminated = runCatching { process.waitFor(500, TimeUnit.MILLISECONDS) }.getOrDefault(false)
                if (!terminated) {
                    runCatching { process.destroyForcibly() }
                    runCatching { process.waitFor(500, TimeUnit.MILLISECONDS) }
                }
            }
            runCatching { outThread.join(700) }
            runCatching { errThread.join(700) }
            val exitCode = if (timedOut) -1 else runCatching { process.exitValue() }.getOrDefault(-1)
            val payload = buildJsonObject {
                put("exit_code", exitCode)
                put("timed_out", timedOut)
                put("stdout", synchronized(out) { out.toString() })
                put("stderr", synchronized(errBuf) { errBuf.toString() })
                put("truncated", outTruncated.get() || errTruncated.get())
                put("timeout_ms", timeoutMs)
            }
            text(payload.toString())
        }
    }
)