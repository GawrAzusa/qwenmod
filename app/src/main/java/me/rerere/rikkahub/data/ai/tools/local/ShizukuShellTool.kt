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
 * （`$(...)`、反引号、写文件的重定向、find -exec/-delete），就一律要用户确认。
 * MOD r25.2：按真机日志补齐模型常写的只读写法——引号内不再误切管道、
 * `sh -c "…"` 可以出现在任意一段、`awk`/`sed` 的只读子集、`cmd package list/path/dump …`、
 * 以及对 `/data/local/tmp` 下临时文件的读写重定向。原则不变：能确定无害才放行。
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
    "wm" to setOf("size", "density"),
    "content" to setOf("query"),
)

/** `cmd package …` 里只读的二级子命令（`cmd package list packages` 等）。 */
private val CMD_PACKAGE_READ_ONLY = setOf(
    "list", "path", "dump", "resolve-activity", "query-activities",
    "query-services", "query-receivers", "query-providers", "has-feature",
)

private val CMD_READ_ONLY_FIRST = setOf("list", "get", "-l")

private val SHELL_WRAPPERS = setOf("sh", "bash", "ash", "mksh", "su", "sudo", "env", "eval", "xargs", "busybox", "toybox")
private val SHELL_BINARIES = setOf("sh", "bash", "ash", "mksh")

/** 整个命令就是一条 `sh -c "…"` / `sh -c '…'`（模型常见写法）时，剥出内部命令继续判定。 */
private val SH_C_WRAPPER =
    Regex("""^\s*(?:/system/bin/|/bin/)?(?:sh|bash|ash|mksh)\s+-c\s+(["'])([\s\S]*)\1\s*$""")

/** 只往 /dev/null 丢或者描述符互转的重定向：不改动任何文件，可以从只读判定里剔除。 */
private val HARMLESS_REDIRECT = Regex("""\s*(?:[012&]?>>?\s*/dev/null|[012]?>&[012])""")

/** 临时文件只在 /data/local/tmp 下放行（shell uid 的公共草稿目录，动不了系统）。 */
private val SCRATCH_REDIRECT = Regex("""\s*(?:[012]?>>?|<)\s*(/data/local/tmp/[A-Za-z0-9._/-]+)""")
private val SCRATCH_PATH = Regex("""^/data/local/tmp/(?:[A-Za-z0-9._-]+/)*[A-Za-z0-9._-]+$""")

private val TOKEN_REGEX = Regex("""'[^']*'|"[^"]*"|\S+""")

/** 剔除无害重定向；只放行读写 /data/local/tmp 下临时文件的重定向，其余原样保留（后续会被 `>`/`<` 检查拦下）。 */
private fun cleanRedirects(input: String): String {
    var s = input.replace(HARMLESS_REDIRECT, " ")
    s = SCRATCH_REDIRECT.replace(s) { m ->
        val path = m.groupValues[1]
        val safe = SCRATCH_PATH.matches(path) && path.split('/').none { it == ".." || it == "." }
        if (safe) " " else m.value
    }
    return s
}

/** 引号外面是否出现指定字符（引号里的 `>`/`<` 只是数据，例如 `awk 'NR>1 …'`、`grep 'a>b'`）。 */
private fun hasUnquotedAny(input: String, chars: String): Boolean {
    var quote: Char? = null
    var i = 0
    while (i < input.length) {
        val c = input[i]
        if (quote != null) {
            if (c == '\\' && quote == '"') {
                i += 2
                continue
            }
            if (c == quote) quote = null
        } else if (c == '\'' || c == '"') {
            quote = c
        } else if (c == '\\') {
            i += 2
            continue
        } else if (chars.indexOf(c) >= 0) {
            return true
        }
        i++
    }
    return false
}

/** 按 `;` `&` `|` 换行 切段，但不切引号里面的（`grep -E "a|b"`、`sed 's|a|b|'` 保持一整段）。 */
private fun splitShellSegments(input: String): List<String> {
    val out = ArrayList<String>()
    val sb = StringBuilder()
    var quote: Char? = null
    var i = 0
    while (i < input.length) {
        val c = input[i]
        if (quote != null) {
            sb.append(c)
            if (c == '\\' && quote == '"' && i + 1 < input.length) {
                i++
                sb.append(input[i])
            } else if (c == quote) {
                quote = null
            }
        } else when {
            c == '\'' || c == '"' -> {
                quote = c
                sb.append(c)
            }
            c == '\\' && i + 1 < input.length -> {
                sb.append(c)
                i++
                sb.append(input[i])
            }
            c == ';' || c == '&' || c == '|' || c == '\n' -> {
                out.add(sb.toString())
                sb.setLength(0)
            }
            else -> sb.append(c)
        }
        i++
    }
    out.add(sb.toString())
    return out
}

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
    if (trimmed.contains("$(") || trimmed.contains('`') || trimmed.contains("<(") || trimmed.contains(">(")) return false
    val cleaned = cleanRedirects(trimmed)
    if (hasUnquotedAny(cleaned, "<>")) return false
    var sawAny = false
    for (raw in splitShellSegments(cleaned)) {
        val segment = raw.trim().removePrefix("!").trim()
        if (segment.isEmpty()) continue
        val tokens = TOKEN_REGEX.findAll(segment).map { it.value.trim('\'', '"') }.filter { it.isNotEmpty() }.toList()
        if (tokens.isEmpty()) continue
        sawAny = true
        if (!isReadOnlyTokens(tokens)) return false
    }
    return sawAny
}

private fun isReadOnlyTokens(tokens: List<String>): Boolean {
    if (tokens.isEmpty()) return false
    val base = tokens.first().substringAfterLast('/').lowercase()
    val args = tokens.drop(1)
    // `sh -c "pm list packages"` 出现在管道/多段里（前面可能已经剥掉重定向）：递归看内部
    if (base in SHELL_BINARIES) {
        return args.size == 2 && args[0] == "-c" && isReadOnlyShellCommand(args[1])
    }
    if (base in SHELL_WRAPPERS) return false
    // timeout 只决定最多跑多久，真正干活的还是后面那条命令
    if (base == "timeout") {
        var i = 0
        while (i < args.size && args[i].startsWith("-")) {
            i += if (args[i] == "-k" || args[i] == "-s" || args[i] == "--signal" || args[i] == "--kill-after") 2 else 1
        }
        if (i >= args.size) return false
        val rest = args.drop(i + 1)
        return rest.isNotEmpty() && isReadOnlyTokens(rest)
    }
    if (base == "awk" || base == "gawk" || base == "mawk") return isSafeAwkArgs(args)
    if (base == "sed") return isSafeSedArgs(args)
    if (base == "cmd") {
        val first = args.firstOrNull()?.lowercase()
        return when {
            first in CMD_READ_ONLY_FIRST -> true
            first == "package" -> args.getOrNull(1)?.lowercase() in CMD_PACKAGE_READ_ONLY
            else -> false
        }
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
 * awk：只放行不带 -f / --file（避免从文件加载任意程序）且程序里没有
 * 管道/输出重定向/system()/getline/@load 的纯计算写法。
 * 输出重定向只可能出现在 print/printf 语句里，所以按语句看：含 print 又含 `>` 就拒绝。
 */
private fun isSafeAwkArgs(args: List<String>): Boolean {
    var program: String? = null
    var i = 0
    while (i < args.size) {
        val a = args[i]
        when {
            a == "-F" || a == "-v" -> {
                if (i + 1 >= args.size) return false
                i += 2
            }
            a.startsWith("-F") && a.length > 2 -> i++
            a.startsWith("-v") && a.length > 2 -> i++
            a == "--" -> {
                i++
                if (program == null && i < args.size) {
                    program = args[i]
                    i++
                }
                break
            }
            a.startsWith("-") && a.length > 1 -> return false
            program == null -> {
                program = a
                i++
            }
            else -> i++ // 后面的都是输入文件，只读
        }
    }
    return program != null && isSafeAwkProgram(program)
}

private fun isSafeAwkProgram(program: String): Boolean {
    if (program.isBlank()) return false
    if ('|' in program) return false
    val lower = program.lowercase()
    if ("system" in lower || "getline" in lower || "@load" in lower || "@include" in lower) return false
    for (stmt in program.split(';', '\n', '{', '}')) {
        val s = stmt.trim()
        if (s.isEmpty()) continue
        val l = s.lowercase()
        if ('>' in s && ("print" in l || "printf" in l)) return false
    }
    return true
}

/** sed：只放行 -n/-E/-r/-s/-e，脚本只允许 s/y/p/d/q/=/l/n/N 这类不改文件的命令。 */
private fun isSafeSedArgs(args: List<String>): Boolean {
    var scriptGiven = false
    var i = 0
    while (i < args.size) {
        val a = args[i]
        when {
            a == "-e" || a == "--expression" -> {
                val s = args.getOrNull(i + 1) ?: return false
                if (!isSafeSedScript(s)) return false
                scriptGiven = true
                i += 2
            }
            a.startsWith("--expression=") -> {
                if (!isSafeSedScript(a.substringAfter("="))) return false
                scriptGiven = true
                i++
            }
            a.startsWith("-e") && a.length > 2 -> {
                if (!isSafeSedScript(a.substring(2))) return false
                scriptGiven = true
                i++
            }
            a == "--" -> i++
            a.startsWith("-") && a.length > 1 -> {
                // 组合短选项只允许 n/E/r/s（-i 原地改写、-f 载脚本、-z 等一律不放行）
                if (a.startsWith("--") || !a.substring(1).all { it == 'n' || it == 'E' || it == 'r' || it == 's' }) return false
                i++
            }
            !scriptGiven -> {
                if (!isSafeSedScript(a)) return false
                scriptGiven = true
                i++
            }
            else -> i++ // 输入文件，只读
        }
    }
    return scriptGiven
}

/** 跳过 sed 的地址前缀（行号 / `$` / `/regex/` / `\c regex c`），没有地址时返回原位置。 */
private fun skipSedAddress(s: String, start: Int): Int {
    val n = s.length
    if (start >= n) return start
    return when {
        s[start] == '$' -> start + 1
        s[start].isDigit() -> {
            var i = start
            while (i < n && s[i].isDigit()) i++
            i
        }
        s[start] == '/' -> skipSedDelimited(s, start + 1, '/')
        s[start] == '\\' && start + 1 < n && s[start + 1] != '\n' ->
            skipSedDelimited(s, start + 2, s[start + 1])
        else -> start
    }
}

/** 从 [start] 开始跳到未转义的 `delim` 之后；找不到返回 -1。 */
private fun skipSedDelimited(s: String, start: Int, delim: Char): Int {
    var i = start
    while (i < s.length) {
        val c = s[i]
        if (c == '\\') {
            i += 2
            continue
        }
        if (c == delim) return i + 1
        if (c == '\n') return -1
        i++
    }
    return -1
}

private fun isSafeSedScript(script: String): Boolean {
    if (script.isBlank()) return false
    val n = script.length
    var i = 0
    while (i < n) {
        while (i < n && (script[i].isWhitespace() || script[i] == ';' || script[i] == '{' || script[i] == '}')) i++
        if (i >= n) break
        if (script[i] == '#') {
            while (i < n && script[i] != '\n') i++
            continue
        }
        // 最多两个地址：1,10p / /foo/d / 2,/bar/p
        var addrCount = 0
        while (addrCount < 2) {
            val next = skipSedAddress(script, i)
            if (next == i) break
            i = next
            addrCount++
            if (i < n && script[i] == ',') {
                i++
                continue
            }
            break
        }
        if (i >= n) return false
        when (script[i]) {
            // s 替换 / y 字符映射：三段定界符包住的内容，s 后只允许 g/p/i/I/m/数字 这些标志（w/e 拒绝）
            's', 'y' -> {
                val op = script[i]
                val delim = script.getOrNull(i + 1) ?: return false
                if (delim == '\\' || delim == '\n' || delim.isLetterOrDigit() || delim == ' ') return false
                val afterPattern = skipSedDelimited(script, i + 2, delim)
                if (afterPattern < 0) return false
                val afterReplacement = skipSedDelimited(script, afterPattern, delim)
                if (afterReplacement < 0) return false
                i = afterReplacement
                if (op == 's') {
                    while (i < n && !script[i].isWhitespace() && script[i] != ';' && script[i] != '}' && script[i] != '\n') {
                        if (script[i] !in "gpiImM0123456789") return false
                        i++
                    }
                }
            }
            // 只动模式空间/输出到 stdout 的命令：不写文件、不执行命令
            'p', 'd', 'P', 'D', 'n', 'N', '=', 'q', 'Q', 'l', 'L' -> {
                i++
                while (i < n && (script[i].isDigit() || script[i] == ' ' || script[i] == '\t')) i++
            }
            // r/R/w/W/e/b/t/: 等一律不放行（会读/写文件、执行命令或跳转出可验证范围）
            else -> return false
        }
    }
    return true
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
            is executed directly by sh, so do NOT wrap it in another `sh -c`. Plain read-only pipelines (ls/cat/
            head/tail/wc/grep/sort/uniq/cut/tr/sed/awk/getprop/dumpsys/logcat/df/du/ps/id …), `sh -c "…"` wrappers
            and redirects to/from /data/local/tmp scratch files are auto-approved without asking the user.
            for-loops, $(...), and redirects to any other path will pop the confirmation card.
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