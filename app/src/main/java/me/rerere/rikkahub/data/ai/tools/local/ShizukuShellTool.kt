package me.rerere.rikkahub.data.ai.tools.local

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.service.IShizukuShell
import me.rerere.rikkahub.service.ShizukuShellUserService
import rikka.shizuku.Shizuku

/**
 * MOD r18.5: Shizuku-backed ADB shell tool (shell uid). Off by default in every assistant's local
 * tools, has a hard timeout, bounded output, and requires confirm=true for destructive commands.
 *
 * MOD r18.9: no longer uses Shizuku.newProcess() reflection (all commands hung with zero output
 * and timed_out=true on Shizuku 13.5 / Android 14). Executes inside a shell-uid Shizuku
 * UserService (same bindUserService transport as VirtualScreenUserService), returns diagnostic
 * fields (pid / service_uid / service_pid / elapsed_ms) and has both inner and outer timeouts.
 */
private const val SHIZUKU_SHELL_REQUEST_CODE = 1002
private const val SHELL_DEFAULT_TIMEOUT_MS = 10_000L
private const val SHELL_MAX_TIMEOUT_MS = 30_000L
private const val SHELL_MAX_OUTPUT_CHARS = 12_000
private const val SHELL_BIND_TIMEOUT_MS = 8_000L
private const val SHELL_CALL_GRACE_MS = 5_000L
private const val TAG = "ShizukuShell"

/**
 * 永久拒绝：即使会话里点了确认也不执行（变砖/抹盘类不可逆操作）。
 * 其余「有副作用但可逆」的命令不在这里拦，交给用户点确认。
 */
private val neverAllowedPatterns = listOf(
    Regex("""\bmkfs(\.|\s)""", RegexOption.IGNORE_CASE),
    Regex("""\bdd\b[^;&|]*\bof=/dev/(block|sd)""", RegexOption.IGNORE_CASE),
    Regex("""\bwipe\s+(data|userdata)\b""", RegexOption.IGNORE_CASE),
    Regex("""\bflash\b.*\b(partition|boot|recovery)\b""", RegexOption.IGNORE_CASE),
)

/**
 * MOD r25 (P0-C)：只有这些「看一眼」的命令不需要用户点确认。
 * 判定是白名单式的：只要有一段命令不在白名单里，或者出现了任何能把语义藏起来的东西
 * （`sh -c` 里套别的、`$(...)`、反引号、写文件的重定向、find -exec/-delete），就一律要用户确认。
 */
private val READ_ONLY_SHELL_COMMANDS = setOf(
    "ls", "ll", "cat", "head", "tail", "wc", "stat", "du", "df", "grep",
    "ps", "top", "uptime", "id", "whoami", "getprop", "dumpsys",
    "uname", "echo", "pwd", "which", "printenv", "logcat", "date",
    "sort", "uniq", "cut", "tr", "nl", "tac", "rev", "strings",
    "readlink", "realpath", "basename", "dirname", "fold", "expand", "column",
    "md5sum", "sha1sum", "sha256sum", "pidof", "pgrep", "nproc", "vmstat",
    "free", "file", "true",
)

/** 有副作用的命令里，只认这些纯查询子命令。 */
private val READ_ONLY_SUBCOMMANDS = mapOf(
    "settings" to setOf("get", "list"),
    "pm" to setOf("list", "path", "dump"),
    "cmd" to setOf("list", "get", "-l"),
    "wm" to setOf("size", "density"),
    "content" to setOf("query"),
)

private val SHELL_WRAPPERS = setOf("sh", "bash", "ash", "mksh", "su", "sudo", "env", "eval", "xargs", "busybox", "toybox")

/** 整个命令就是一条 `sh -c "…"` / `sh -c '…'`（模型常见写法）时，剥出内部命令继续判定。 */
private val SH_C_WRAPPER =
    Regex("""^\s*(?:/system/bin/|/bin/)?(?:sh|bash|ash|mksh)\s+-c\s+(["'])([\s\S]*)\1\s*$""")

/** 只往 /dev/null 丢或者描述符互转的重定向：不改动任何文件，可以从只读判定里剔除。 */
private val HARMLESS_REDIRECT = Regex("""\s*(?:[012&]?>>?\s*/dev/null|[012]?>&[012])""")

private val TOKEN_REGEX = Regex("""'[^']*'|"[^"]*"|\S+""")

/**
 * 只读判定。返回 true 表示「不需要用户确认」，返回 false 表示「必须由用户点确认」。
 * 这里不做「危险」判断，做的是「能确定无害」判断——判不出来就交给用户，而不是交给模型。
 */
private fun isReadOnlyShellCommand(command: String): Boolean {
    val trimmed = command.trim()
    if (trimmed.isEmpty()) return false
    // `sh -c 'pm list packages'` 这种整体包一层：剥掉壳再看里面到底是什么
    SH_C_WRAPPER.matchEntire(trimmed)?.let { match ->
        return isReadOnlyShellCommand(match.groupValues[2])
    }
    // 能把真实语义藏起来的东西，一律不算只读
    if (trimmed.contains("$(") || trimmed.contains('`') || trimmed.contains("<(")) return false
    val cleaned = trimmed.replace(HARMLESS_REDIRECT, " ")
    if (cleaned.contains('>') || cleaned.contains('<')) return false
    val segments = cleaned.split(';', '\n', '&', '|')
    if (segments.isEmpty()) return false
    for (raw in segments) {
        val segment = raw.trim().removePrefix("!").trim()
        if (segment.isEmpty()) continue
        val tokens = TOKEN_REGEX.findAll(segment).map { it.value.trim('\'', '"') }.filter { it.isNotEmpty() }.toList()
        if (tokens.isEmpty()) continue
        if (!isReadOnlyTokens(tokens)) return false
    }
    return true
}

private fun isReadOnlyTokens(tokens: List<String>): Boolean {
    if (tokens.isEmpty()) return false
    val base = tokens.first().substringAfterLast('/').lowercase()
    val args = tokens.drop(1)
    if (base in SHELL_WRAPPERS) return false
    // timeout 只决定最多跑多久，真正干活的还是后面那条命令
    if (base == "timeout") {
        val rest = args.dropWhile { it.startsWith("-") }.drop(1)
        return rest.isNotEmpty() && isReadOnlyTokens(rest)
    }
    val readOnlySub = READ_ONLY_SUBCOMMANDS[base]
    if (readOnlySub != null) return args.firstOrNull()?.lowercase() in readOnlySub
    // find：只读遍历可以，但 -delete / -exec / -ok / -fprint 会写盘或执行命令
    if (base == "find") {
        return args.none {
            it.startsWith("-delete") || it.startsWith("-exec") || it.startsWith("-ok") || it.startsWith("-fprint")
        }
    }
    if (base !in READ_ONLY_SHELL_COMMANDS) return false
    // 白名单里个别命令带了能写东西的参数，单独挡掉
    return when (base) {
        // date -s "…" / date MMDDhhmm 会改系统时间
        "date" -> args.none { it == "-s" || it.startsWith("--set") || it.firstOrNull()?.isDigit() == true }
        // sort -o 写文件
        "sort" -> args.none { it.startsWith("-o") || it.startsWith("--output") || (it.startsWith("-") && !it.startsWith("--") && it.contains('o')) }
        // uniq IN OUT 第二个位置参数是输出文件
        "uniq" -> args.count { !it.startsWith("-") } <= 1
        // logcat -c 清缓冲区 / -G 改缓冲区大小 / -f 写文件
        "logcat" -> args.none { it == "-c" || it.startsWith("-G") || it.startsWith("-f") }
        else -> true
    }
}

/**
 * Keeps one Shizuku UserService connection alive for the shell tool so repeated calls don't
 * respawn the shell-uid process each time. Mirrors VirtualScreenManager's binding pattern.
 */
private class ShizukuShellServiceHolder(context: Context) {
    private val appContext = context.applicationContext
    private val userServiceArgs: Shizuku.UserServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(appContext, ShizukuShellUserService::class.java))
            .daemon(false)
            .processNameSuffix("shell")
            // bump the low digits per mod build so Shizuku never reuses a stale service process/dex
            .version(BuildConfig.VERSION_CODE.toInt() * 1000 + 21)
    }
    @Volatile
    private var service: IShizukuShell? = null
    private val lock = Any()

    suspend fun acquire(): IShizukuShell {
        service?.let { return it }
        var bindError: String? = null
        val bound = withTimeoutOrNull(SHELL_BIND_TIMEOUT_MS) {
            suspendCancellableCoroutine<IShizukuShell?> { cont ->
                synchronized(lock) {
                    service?.let {
                        if (cont.isActive) cont.resumeWith(Result.success(it))
                        return@synchronized
                    }
                    val conn = object : ServiceConnection {
                        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                            val svc = runCatching { IShizukuShell.Stub.asInterface(binder) }.getOrNull()
                            if (svc != null) {
                                service = svc
                                if (cont.isActive) cont.resumeWith(Result.success(svc))
                            } else if (cont.isActive) {
                                bindError = "service binder is null"
                                cont.resumeWith(Result.success(null))
                            }
                        }

                        override fun onServiceDisconnected(name: ComponentName?) {
                            service = null
                        }
                    }
                    runCatching { Shizuku.bindUserService(userServiceArgs, conn) }
                        .onFailure {
                            bindError = "${it.javaClass.simpleName}: ${it.message}"
                            runCatching { Shizuku.unbindUserService(userServiceArgs, conn, true) }
                            if (cont.isActive) cont.resumeWith(Result.success(null))
                        }
                    cont.invokeOnCancellation {
                        if (service == null) {
                            runCatching { Shizuku.unbindUserService(userServiceArgs, conn, false) }
                        }
                    }
                }
            }
        }
        return bound ?: throw IllegalStateException(
            "Failed to bind Shizuku shell service ${bindError?.let { "($it)" } ?: "(timeout ${SHELL_BIND_TIMEOUT_MS}ms)"}"
        )
    }

    fun invalidate(target: IShizukuShell) {
        if (service === target) service = null
    }
}

internal fun buildShizukuShellTool(context: Context): Tool {
    val holder = ShizukuShellServiceHolder(context)
    return Tool(
        name = "shizuku_shell",
        description = """
            Run a shell command as the Shizuku shell user (uid 2000, same privilege as adb shell); the command
            is executed directly by sh, so do NOT wrap it in another `sh -c`.
            Requires Shizuku service running and permission granted; if not granted the first call requests
            Shizuku permission and asks the user to allow it, then retry.
            IMPORTANT: every command that is not a plain read-only query triggers an in-app confirmation card
            that only the human user can tap; you cannot approve it yourself and there is no parameter to bypass
            it. If the user denies, the command does not run — do not retry the same command a different way,
            explain what you wanted to do instead. mkfs / dd to /dev/block / wipe data / flashing partitions are
            refused unconditionally. Timeout defaults to 10s (max 30s); stdout/stderr are capped at about 12k
            characters each and longer output sets truncated=true. Do not use this for interactive or
            long-running commands; there is no stdin.
        """.trimIndent().replace("\n", " "),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("command", buildJsonObject { put("type", "string") })
                    put("timeout_ms", buildJsonObject { put("type", "integer") })
                },
                required = listOf("command")
            )
        },
        // MOD r25 (P0-C)：审批权交还用户。老实现把 confirm 做成工具参数、由模型自己填，
        // 等于模型自批自核（设置页写的「高危命令需确认」是假承诺）。
        // 现在由宿主 UI 出确认卡，模型没有任何参数能绕过；判不出来的一律要确认。
        needsApproval = { args ->
            val command = runCatching {
                args.jsonObject["command"]?.jsonPrimitive?.contentOrNull.orEmpty()
            }.getOrDefault("")
            val readOnly = isReadOnlyShellCommand(command)
            // 记一笔方便排查「为什么这条只读命令也弹了确认」（logcat -s ShizukuShell）
            Log.d(TAG, "needsApproval readOnly=$readOnly command=${command.take(200)}")
            !readOnly
        },
        execute = { args ->
            val json = args.jsonObject
            fun text(value: String) = listOf(UIMessagePart.Text(value))
            fun err(message: String, timedOut: Boolean = false) = text(
                buildJsonObject {
                    put("error", message)
                    put("exit_code", -1)
                    put("timed_out", timedOut)
                    put("stdout", "")
                    put("stderr", "")
                    put("truncated", false)
                    put("mechanism", "shizuku_user_service")
                }.toString()
            )

            val command = json["command"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (command.isEmpty()) return@Tool err("command is required")
            // MOD r25 (P0-C)：老的 confirm 参数已删除（模型自批自核）。这里只挡绝对不可逆的操作。
            if (neverAllowedPatterns.any { it.containsMatchIn(command) }) {
                return@Tool err(
                    "Refused: this command can wipe the device (mkfs / dd to block device / wipe data / flash partition) and is never executed by this tool."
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
                val startedAt = SystemClock.elapsedRealtime()
                val service = try {
                    holder.acquire()
                } catch (t: Throwable) {
                    Log.w(TAG, "bind shell service failed", t)
                    return@withContext err("Failed to start Shizuku shell service: ${t.message ?: t.javaClass.simpleName}")
                }
                val raw = try {
                    // 外层兜底：服务端内部有 timeoutMs 硬超时 + 进程强杀，这里只防 binder 调用本身失控
                    withTimeoutOrNull(timeoutMs + SHELL_CALL_GRACE_MS) {
                        service.execShell(command, timeoutMs.toInt(), SHELL_MAX_OUTPUT_CHARS)
                    }
                } catch (t: Throwable) {
                    holder.invalidate(service)
                    Log.w(TAG, "execShell binder call failed", t)
                    return@withContext err("Shizuku shell service call failed: ${t.javaClass.simpleName}: ${t.message.orEmpty()}")
                }
                if (raw == null) {
                    Log.w(TAG, "execShell returned no result within outer timeout")
                    return@withContext err(
                        "Shizuku shell service did not respond within ${timeoutMs + SHELL_CALL_GRACE_MS}ms",
                        timedOut = true,
                    )
                }
                val clientElapsed = SystemClock.elapsedRealtime() - startedAt
                val merged = runCatching {
                    val obj = Json.parseToJsonElement(raw).jsonObject
                    buildJsonObject {
                        obj.forEach { (key, value) -> put(key, value) }
                        put("mechanism", "shizuku_user_service")
                        put("client_elapsed_ms", clientElapsed)
                    }.toString()
                }.getOrElse { raw }
                Log.i(TAG, "done client_elapsed=${clientElapsed}ms $raw")
                text(merged)
            }
        }
    )
}