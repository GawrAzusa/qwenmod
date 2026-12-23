package me.rerere.rikkahub.data.ai.tools.local

/**
 * MOD r34.1: 策略判读原因使用枚举，卡面标签与工具返回值共用同一个 verdict 源，
 * 避免 UI 与判读逻辑各写一份映射。priority 越大越优先，保证同一命令多次判定结果稳定。
 */
internal enum class ShizukuPolicyReason(val code: String, val priority: Int) {
    READONLY("readonly", 0),
    COMMAND_NOT_PROVEN_READONLY("command_not_proven_readonly", 50),
    UNKNOWN_COMMAND("unknown_command", 60),
    WRITE_FLAG_ON_READONLY_TOOL("write_flag_on_readonly_tool", 70),
    SCRIPT_NOT_PROVEN_READONLY("script_not_proven_readonly", 72),
    WRITE_OPERATION("write_operation", 75),
    COMMAND_PATH_NOT_ALLOWED("command_path_not_allowed", 78),
    WRAPPER_NOT_ALLOWED("wrapper_not_allowed", 80),
    REDIRECT_NOT_ALLOWED("redirect_not_allowed", 82),
    TOO_MANY_SEGMENTS("too_many_segments", 84),
    COMMAND_TOO_LONG("command_too_long", 86),
    EMPTY_COMMAND("empty_command", 88),
    AMBIGUOUS_LEXICAL("ambiguous_lexical", 90),
    NEVER_ALLOWED("never_allowed", 95),
    INVALID_REQUEST("invalid_request", 100),
}

/** 确认卡标签也由 verdict 派生，禁止在 UI 层重新判读。 */
internal enum class ShizukuShellDecision { READONLY, NEEDS_CONFIRMATION, BLOCKED }

internal data class ShellSegmentVerdict(
    val command: String,
    val readOnly: Boolean,
    val reason: ShizukuPolicyReason,
)

internal data class ShellCommandVerdict(
    val readOnly: Boolean,
    val reason: ShizukuPolicyReason,
    val segments: List<ShellSegmentVerdict> = emptyList(),
)

private const val SHELL_COMMAND_MAX_CHARS = 8_000
private const val SHELL_MAX_SEGMENTS = 64

private class ShellSyntaxException(
    val reason: ShizukuPolicyReason,
    val detail: String = "",
) : Exception(detail)

private val READ_ONLY_SHELL_COMMANDS = setOf(
    "ls", "ll", "cat", "head", "tail", "wc", "stat", "du", "df", "grep",
    "ps", "top", "uptime", "id", "whoami", "getprop", "file",
    "uname", "echo", "pwd", "which", "printenv", "printf",
    "cut", "tr", "comm", "diff", "strings",
    "md5sum", "sha256sum", "readlink", "realpath", "dirname", "basename",
)

private val SHELL_WRAPPERS =
    setOf("sh", "bash", "ash", "mksh", "su", "sudo", "env", "eval", "xargs", "busybox", "toybox", "timeout")

private val READ_ONLY_PM_SUBCOMMANDS = setOf("list", "path", "dump")
private val READ_ONLY_SETTINGS_SUBCOMMANDS = setOf("get", "list")
private val READ_ONLY_CMD_PACKAGE_SUBCOMMANDS = setOf("list", "path", "dump")

private val WRITE_PM_SUBCOMMANDS = setOf(
    "clear", "install", "install-create", "install-write", "install-commit", "install-abandon",
    "uninstall", "enable", "disable", "grant", "revoke", "reset-permissions", "compile",
    "force-dex-opt", "bg-dexopt-job", "delete-package", "move-package", "hide", "unhide",
    "suspend", "unsuspend", "set-install-location", "set-permission-enforced", "trim-caches",
)

private val WRITE_SETTINGS_SUBCOMMANDS = setOf("put", "delete", "reset")

private val WRITE_CMD_PACKAGE_SUBCOMMANDS = setOf(
    "install", "install-create", "install-write", "install-commit", "install-abandon",
    "uninstall", "clear", "compile", "force-dex-opt", "bg-dexopt-job", "delete-package",
)

private val READ_ONLY_AM_SIMPLE_SUBCOMMANDS = setOf(
    "get-current-user",
    "get-config",
    "get-standby-bucket",
    "get-uid-state",
    "get-runtime-permissions",
)

private val READ_ONLY_AM_LIST_COMMANDS = setOf("stack", "task")

private val WRITE_AM_SUBCOMMANDS = setOf(
    "start", "startservice", "start-activity", "stopservice", "force-stop", "kill", "kill-all",
    "broadcast", "set-debug-app", "clear-debug-app", "monitor", "screen-compat", "restart",
    "idle-maintenance", "hang", "unhandled-back", "track-associations", "untrack-associations",
    "set-inactive", "set-standby-bucket", "set-stop-user", "set-user-feature-flag",
)

private val KNOWN_SHELL_COMMANDS = READ_ONLY_SHELL_COMMANDS + setOf(
    "sort", "uniq", "wm", "dumpsys", "find", "logcat", "date",
    "pm", "settings", "cmd", "awk", "sed", "am", "service",
)

private val WM_QUERY_SUBCOMMANDS = setOf("size", "density")

private val DUMPSYS_FILTER_ONLY_SERVICES = setOf("meminfo", "cpuinfo", "package")

private val FIND_SIDE_EFFECT_ACTIONS = listOf("-delete", "-exec", "-ok", "-fprint", "-fls")

private const val LOGCAT_READ_ONLY_FLAGS = "dsDLBSg"
private const val LOGCAT_READ_ONLY_OPTIONS_WITH_VALUE = "vtTbem"

// long options we understand on sort; long-option abbreviations are intentionally not accepted
private val SORT_READ_ONLY_LONG_OPTIONS = setOf(
    "--ignore-leading-blanks",
    "--dictionary-order",
    "--ignore-case",
    "--general-numeric-sort",
    "--ignore-nonprinting",
    "--month-sort",
    "--numeric-sort",
    "--human-numeric-sort",
    "--random-sort",
    "--reverse",
    "--version-sort",
    "--stable",
    "--unique",
    "--zero-terminated",
    "--check",
    "--merge",
    "--debug",
)

private val SORT_READ_ONLY_LONG_OPTIONS_WITH_VALUE = listOf(
    "--sort=",
    "--field-separator=",
    "--key=",
    "--buffer-size=",
    "--batch-size=",
    "--parallel=",
)

private val SYSTEM_BIN_DIRS = listOf("/system/bin/", "/system/xbin/")

/**
 * 统一入口：永久禁止项优先于词法判读，保证卡面和执行阶段看到完全相同的判定。
 */
internal fun assessShizukuShellCommand(command: String): ShellCommandVerdict {
    if (isNeverAllowedShellCommand(command)) {
        return ShellCommandVerdict(false, ShizukuPolicyReason.NEVER_ALLOWED)
    }
    return assessShellCommand(command)
}

internal fun shizukuShellDecision(command: String): ShizukuShellDecision =
    when (assessShizukuShellCommand(command).reason) {
        ShizukuPolicyReason.READONLY -> ShizukuShellDecision.READONLY
        ShizukuPolicyReason.NEVER_ALLOWED -> ShizukuShellDecision.BLOCKED
        else -> ShizukuShellDecision.NEEDS_CONFIRMATION
    }

internal fun isReadOnlyShellCommand(command: String): Boolean =
    assessShizukuShellCommand(command).readOnly

internal fun assessShellCommand(command: String): ShellCommandVerdict {
    if (command.isBlank()) return ShellCommandVerdict(false, ShizukuPolicyReason.EMPTY_COMMAND)
    if (command.length > SHELL_COMMAND_MAX_CHARS) {
        return ShellCommandVerdict(false, ShizukuPolicyReason.COMMAND_TOO_LONG)
    }
    // 反引号命令替换一律拒绝（即使出现在单引号里也按保守口径处理，避免歧义）
    if (command.contains('`')) {
        return ShellCommandVerdict(false, ShizukuPolicyReason.AMBIGUOUS_LEXICAL)
    }
    val segments = try {
        tokenizeShell(command)
    } catch (e: ShellSyntaxException) {
        return ShellCommandVerdict(false, e.reason)
    }
    if (segments.isEmpty()) return ShellCommandVerdict(false, ShizukuPolicyReason.EMPTY_COMMAND)
    if (segments.size > SHELL_MAX_SEGMENTS) {
        return ShellCommandVerdict(false, ShizukuPolicyReason.TOO_MANY_SEGMENTS)
    }
    val verdicts = segments.map { words ->
        val reason = assessSegment(words)
        ShellSegmentVerdict(words.joinToString(" "), reason == ShizukuPolicyReason.READONLY, reason)
    }
    val failed = verdicts.filter { !it.readOnly }
    if (failed.isEmpty()) {
        return ShellCommandVerdict(true, ShizukuPolicyReason.READONLY, verdicts)
    }
    // 多段命中多个规则时只报最高优先级（fail-closed 稳定排序），并列按枚举 ordinal。
    val worst = failed.maxWith(
        compareBy<ShellSegmentVerdict> { it.reason.priority }.thenBy { it.reason.ordinal }
    )
    return ShellCommandVerdict(false, worst.reason, verdicts)
}

private fun tokenizeShell(command: String): List<List<String>> {
    val segments = mutableListOf<List<String>>()
    var current = mutableListOf<String>()
    val word = StringBuilder()
    var wordStarted = false

    fun flushWord() {
        if (wordStarted) {
            val text = word.toString()
            if (text.startsWith("~/") && text.split('/').any { it == ".." }) {
                throw ShellSyntaxException(ShizukuPolicyReason.AMBIGUOUS_LEXICAL, "tilde_path_escape")
            }
            current.add(text)
            word.setLength(0)
            wordStarted = false
        }
    }

    fun endSegment() {
        flushWord()
        if (current.isNotEmpty()) {
            segments.add(current)
            current = mutableListOf()
        }
    }

    var i = 0
    while (i < command.length) {
        val c = command[i]
        when {
            c == '\r' || (c.code < 0x20 && c != '\n' && c != '\t') ->
                throw ShellSyntaxException(ShizukuPolicyReason.AMBIGUOUS_LEXICAL, "control_char")
            c == '\n' -> {
                endSegment()
                i++
            }
            c == ' ' || c == '\t' -> {
                flushWord()
                i++
            }
            c == '\'' -> {
                wordStarted = true
                i++
                var closed = false
                while (i < command.length) {
                    val q = command[i]
                    if (q == '\'') {
                        closed = true
                        i++
                        break
                    }
                    if (q == '\n' || q == '\r') {
                        throw ShellSyntaxException(ShizukuPolicyReason.AMBIGUOUS_LEXICAL, "newline_in_quotes")
                    }
                    if (q == '`') {
                        throw ShellSyntaxException(ShizukuPolicyReason.AMBIGUOUS_LEXICAL, "command_substitution")
                    }
                    // 单引号内 $ 一律字面量
                    word.append(q)
                    i++
                }
                if (!closed) throw ShellSyntaxException(ShizukuPolicyReason.AMBIGUOUS_LEXICAL, "unclosed_quote")
            }
            c == '"' -> {
                wordStarted = true
                i++
                var closed = false
                while (i < command.length) {
                    val q = command[i]
                    if (q == '"') {
                        closed = true
                        i++
                        break
                    }
                    if (q == '\n' || q == '\r') {
                        throw ShellSyntaxException(ShizukuPolicyReason.AMBIGUOUS_LEXICAL, "newline_in_quotes")
                    }
                    if (q == '`') {
                        throw ShellSyntaxException(ShizukuPolicyReason.AMBIGUOUS_LEXICAL, "command_substitution")
                    }
                    if (q == '\\') {
                        throw ShellSyntaxException(ShizukuPolicyReason.AMBIGUOUS_LEXICAL, "backslash_escape")
                    }
                    if (q == '$') {
                        // POSIX 双引号：$ 后接 [A-Za-z_{]、[?*@#0-9] 或 ( 才展开；闭引号前/其他字符是字面量。
                        val next = command.getOrNull(i + 1)
                        val expands = next != null && (
                            next == '(' || next == '{' || next == '_' || next.isLetter() ||
                                next in "$?*@#0123456789"
                            )
                        if (expands) {
                            throw ShellSyntaxException(ShizukuPolicyReason.AMBIGUOUS_LEXICAL, "quote_expansion")
                        }
                        word.append('$')
                        i++
                        continue
                    }
                    word.append(q)
                    i++
                }
                if (!closed) throw ShellSyntaxException(ShizukuPolicyReason.AMBIGUOUS_LEXICAL, "unclosed_quote")
            }
            c == '\\' -> throw ShellSyntaxException(ShizukuPolicyReason.AMBIGUOUS_LEXICAL, "backslash_escape")
            c == '$' || c == '`' ->
                throw ShellSyntaxException(ShizukuPolicyReason.AMBIGUOUS_LEXICAL, "command_substitution")
            c == '~' -> {
                // 只放行字面量 ~/ 开头的家目录子路径；~root、a~b、单独 ~ 都要人工确认
                if (!wordStarted && i + 1 < command.length && command[i + 1] == '/') {
                    wordStarted = true
                    word.append(c)
                    i++
                } else {
                    throw ShellSyntaxException(ShizukuPolicyReason.AMBIGUOUS_LEXICAL, "tilde_path")
                }
            }
            c == '*' || c == '?' || c == '[' || c == ']' || c == '{' || c == '}' ||
                c == '(' || c == ')' ->
                throw ShellSyntaxException(ShizukuPolicyReason.AMBIGUOUS_LEXICAL, "shell_expansion")
            c == '#' -> throw ShellSyntaxException(ShizukuPolicyReason.AMBIGUOUS_LEXICAL, "comment")
            c == ';' -> {
                endSegment()
                i++
            }
            c == '&' -> {
                if (i + 1 < command.length && command[i + 1] == '&') {
                    endSegment()
                    i += 2
                } else {
                    throw ShellSyntaxException(ShizukuPolicyReason.AMBIGUOUS_LEXICAL, "background_operator")
                }
            }
            c == '|' -> {
                if (i + 1 < command.length && command[i + 1] == '|') {
                    endSegment()
                    i += 2
                } else if (i + 1 < command.length && command[i + 1] == '&') {
                    throw ShellSyntaxException(ShizukuPolicyReason.AMBIGUOUS_LEXICAL, "pipe_stderr")
                } else {
                    endSegment()
                    i++
                }
            }
            c == '>' || c == '<' -> {
                var fdPrefix = ""
                if (wordStarted && word.all { it.isDigit() }) {
                    fdPrefix = word.toString()
                    word.setLength(0)
                    wordStarted = false
                } else {
                    flushWord()
                }
                i = parseRedirection(command, i, fdPrefix)
            }
            else -> {
                wordStarted = true
                word.append(c)
                i++
            }
        }
    }
    endSegment()
    return segments
}

private fun parseRedirection(command: String, start: Int, fdPrefix: String): Int {
    val op = command[start]
    var i = start + 1
    if (op == '<') {
        if (i < command.length && (command[i] == '<' || command[i] == '>' || command[i] == '&')) {
            throw ShellSyntaxException(ShizukuPolicyReason.REDIRECT_NOT_ALLOWED, "redirect")
        }
        if (fdPrefix.isNotEmpty()) {
            throw ShellSyntaxException(ShizukuPolicyReason.REDIRECT_NOT_ALLOWED, "redirect_fd")
        }
        val (_, next) = readRedirectTarget(command, i)
        return next
    }
    // op == '>'
    if (i < command.length && command[i] == '>') {
        throw ShellSyntaxException(ShizukuPolicyReason.REDIRECT_NOT_ALLOWED, "append_redirect")
    }
    if (i < command.length && command[i] == '&') {
        if (fdPrefix != "2") {
            throw ShellSyntaxException(ShizukuPolicyReason.REDIRECT_NOT_ALLOWED, "redirect_fd")
        }
        i++
        val digitsStart = i
        while (i < command.length && command[i].isDigit()) i++
        if (command.substring(digitsStart, i) != "1") {
            throw ShellSyntaxException(ShizukuPolicyReason.REDIRECT_NOT_ALLOWED, "redirect_fd")
        }
        if (i < command.length && command[i] !in " \t\n;|&<>") {
            throw ShellSyntaxException(ShizukuPolicyReason.REDIRECT_NOT_ALLOWED, "redirect_fd")
        }
        return i
    }
    if (fdPrefix !in setOf("", "1", "2")) {
        throw ShellSyntaxException(ShizukuPolicyReason.REDIRECT_NOT_ALLOWED, "redirect_fd")
    }
    val (_, next) = readRedirectTarget(command, i)
    return next
}

private fun readRedirectTarget(command: String, from: Int): Pair<String, Int> {
    var i = from
    while (i < command.length && (command[i] == ' ' || command[i] == '\t')) i++
    if (i >= command.length) {
        throw ShellSyntaxException(ShizukuPolicyReason.REDIRECT_NOT_ALLOWED, "redirect_missing_target")
    }
    val start = i
    while (i < command.length) {
        val c = command[i]
        if (c in " \t\n;|&<>'\"\\`$*?[]{}~()#") break
        i++
    }
    if (i == start) throw ShellSyntaxException(ShizukuPolicyReason.REDIRECT_NOT_ALLOWED, "redirect")
    val target = command.substring(start, i)
    if (target != "/dev/null") {
        throw ShellSyntaxException(ShizukuPolicyReason.REDIRECT_NOT_ALLOWED, "redirect_target")
    }
    return target to i
}

private fun commandName(head: String): String? {
    if ('/' !in head) return head.lowercase()
    val dir = SYSTEM_BIN_DIRS.find { head.startsWith(it) } ?: return null
    val name = head.removePrefix(dir)
    return name.takeIf { it.isNotEmpty() && '/' !in it }?.lowercase()
}

private fun assessSegment(words: List<String>): ShizukuPolicyReason {
    if (words.isEmpty()) return ShizukuPolicyReason.EMPTY_COMMAND
    val base = commandName(words[0]) ?: return ShizukuPolicyReason.COMMAND_PATH_NOT_ALLOWED
    if (base in SHELL_WRAPPERS) return ShizukuPolicyReason.WRAPPER_NOT_ALLOWED
    if (base !in KNOWN_SHELL_COMMANDS) return ShizukuPolicyReason.UNKNOWN_COMMAND
    val args = words.drop(1)
    return when (base) {
        in READ_ONLY_SHELL_COMMANDS ->
            if (isSafeSimpleCommand(base, args)) ShizukuPolicyReason.READONLY
            else ShizukuPolicyReason.WRITE_FLAG_ON_READONLY_TOOL
        "sort" ->
            if (isReadOnlySort(args)) ShizukuPolicyReason.READONLY
            else ShizukuPolicyReason.WRITE_FLAG_ON_READONLY_TOOL
        "uniq" ->
            if (isReadOnlyUniq(args)) ShizukuPolicyReason.READONLY
            else ShizukuPolicyReason.WRITE_FLAG_ON_READONLY_TOOL
        "wm" ->
            if (args.size == 1 && args[0].lowercase() in WM_QUERY_SUBCOMMANDS) ShizukuPolicyReason.READONLY
            else ShizukuPolicyReason.WRITE_FLAG_ON_READONLY_TOOL
        "dumpsys" ->
            if (isReadOnlyDumpsys(args)) ShizukuPolicyReason.READONLY
            else ShizukuPolicyReason.WRITE_FLAG_ON_READONLY_TOOL
        "find" ->
            if (args.none { arg -> FIND_SIDE_EFFECT_ACTIONS.any { arg.startsWith(it) } }) ShizukuPolicyReason.READONLY
            else ShizukuPolicyReason.WRITE_FLAG_ON_READONLY_TOOL
        "logcat" ->
            if (isReadOnlyLogcat(args)) ShizukuPolicyReason.READONLY
            else ShizukuPolicyReason.WRITE_FLAG_ON_READONLY_TOOL
        "date" ->
            if (args.all { it == "-u" || it.startsWith("+") }) ShizukuPolicyReason.READONLY
            else ShizukuPolicyReason.WRITE_FLAG_ON_READONLY_TOOL
        "pm" -> pmReason(args)
        "settings" -> settingsReason(args)
        "cmd" -> cmdReason(args)
        "am" -> amReason(args)
        "service" -> serviceReason(args)
        "awk" ->
            if (isReadOnlyAwk(args)) ShizukuPolicyReason.READONLY
            else ShizukuPolicyReason.SCRIPT_NOT_PROVEN_READONLY
        "sed" ->
            if (isReadOnlySed(args)) ShizukuPolicyReason.READONLY
            else ShizukuPolicyReason.SCRIPT_NOT_PROVEN_READONLY
        else -> ShizukuPolicyReason.UNKNOWN_COMMAND
    }
}

private fun pmReason(args: List<String>): ShizukuPolicyReason {
    val sub = args.firstOrNull()?.lowercase()
    return when (sub) {
        in READ_ONLY_PM_SUBCOMMANDS -> ShizukuPolicyReason.READONLY
        in WRITE_PM_SUBCOMMANDS -> ShizukuPolicyReason.WRITE_OPERATION
        else -> ShizukuPolicyReason.COMMAND_NOT_PROVEN_READONLY
    }
}

private fun settingsReason(args: List<String>): ShizukuPolicyReason {
    val sub = args.firstOrNull()?.lowercase()
    return when (sub) {
        in READ_ONLY_SETTINGS_SUBCOMMANDS -> ShizukuPolicyReason.READONLY
        in WRITE_SETTINGS_SUBCOMMANDS -> ShizukuPolicyReason.WRITE_OPERATION
        else -> ShizukuPolicyReason.COMMAND_NOT_PROVEN_READONLY
    }
}

private fun cmdReason(args: List<String>): ShizukuPolicyReason {
    if (args.size == 1 && args[0].lowercase() == "-l") return ShizukuPolicyReason.READONLY
    val first = args.getOrNull(0)?.lowercase()
    val second = args.getOrNull(1)?.lowercase()
    if (first == "package") {
        return when (second) {
            in READ_ONLY_CMD_PACKAGE_SUBCOMMANDS -> ShizukuPolicyReason.READONLY
            in WRITE_CMD_PACKAGE_SUBCOMMANDS -> ShizukuPolicyReason.WRITE_OPERATION
            else -> ShizukuPolicyReason.COMMAND_NOT_PROVEN_READONLY
        }
    }
    return ShizukuPolicyReason.COMMAND_NOT_PROVEN_READONLY
}

private fun amReason(args: List<String>): ShizukuPolicyReason {
    val first = args.firstOrNull()?.lowercase() ?: return ShizukuPolicyReason.COMMAND_NOT_PROVEN_READONLY
    if (first in READ_ONLY_AM_SIMPLE_SUBCOMMANDS) return ShizukuPolicyReason.READONLY
    if (first in READ_ONLY_AM_LIST_COMMANDS) {
        return if (args.getOrNull(1)?.lowercase() == "list") ShizukuPolicyReason.READONLY
        else ShizukuPolicyReason.WRITE_OPERATION
    }
    if (first in WRITE_AM_SUBCOMMANDS) return ShizukuPolicyReason.WRITE_OPERATION
    return ShizukuPolicyReason.COMMAND_NOT_PROVEN_READONLY
}

private fun serviceReason(args: List<String>): ShizukuPolicyReason {
    val first = args.firstOrNull()?.lowercase()
    return when (first) {
        "list" -> if (args.size == 1) ShizukuPolicyReason.READONLY else ShizukuPolicyReason.COMMAND_NOT_PROVEN_READONLY
        "call" -> ShizukuPolicyReason.WRITE_OPERATION
        else -> ShizukuPolicyReason.COMMAND_NOT_PROVEN_READONLY
    }
}

private fun isSafeSimpleCommand(base: String, args: List<String>): Boolean {
    return when (base) {
        "diff" -> args.none { it.startsWith("--output") || it == "-o" }
        // file -C/--compile 会写出 magic.mgc（虽然是本机编译，不是纯读），因此要求确认
        "file" -> args.none { it == "-C" || it == "--compile" || it.startsWith("--compile=") }
        else -> true
    }
}

private fun isReadOnlySort(args: List<String>): Boolean {
    for (arg in args) {
        if (arg == "--") continue
        if (arg.startsWith("--")) {
            if (arg in SORT_READ_ONLY_LONG_OPTIONS) continue
            if (SORT_READ_ONLY_LONG_OPTIONS_WITH_VALUE.any { arg.startsWith(it) }) continue
            return false
        }
        if (arg.startsWith("-") && arg.length > 1) {
            // -o writes output, -T selects a temp directory / --compress-program executes helpers
            if (arg.drop(1).any { it == 'o' || it == 'T' }) return false
        }
    }
    return true
}

private fun isReadOnlyUniq(args: List<String>): Boolean {
    val positional = mutableListOf<String>()
    var i = 0
    var optionsEnded = false
    while (i < args.size) {
        val arg = args[i]
        if (!optionsEnded && arg == "--") {
            optionsEnded = true
            i++
            continue
        }
        if (!optionsEnded && arg.startsWith("--")) {
            val ok = when {
                arg in setOf(
                    "--count", "--repeated", "--all-repeated", "--ignore-case",
                    "--unique", "--zero-terminated", "--group"
                ) -> true
                arg.startsWith("--all-repeated=") || arg.startsWith("--group=") -> true
                arg.startsWith("--skip-fields=") || arg.startsWith("--skip-chars=") ||
                    arg.startsWith("--check-chars=") -> true
                else -> false
            }
            if (!ok) return false
            i++
            continue
        }
        if (!optionsEnded && arg.startsWith("-") && arg.length > 1) {
            var j = 1
            while (j < arg.length) {
                when (arg[j]) {
                    'c', 'd', 'D', 'i', 'u', 'z' -> j++
                    'f', 's', 'w' -> {
                        if (j == arg.length - 1) {
                            if (i + 1 >= args.size) return false
                            i++
                        }
                        break
                    }
                    else -> return false
                }
            }
            i++
            continue
        }
        positional.add(arg)
        i++
    }
    // uniq INPUT OUTPUT: a second positional argument is an output file
    return positional.size <= 1
}

private fun isReadOnlyDumpsys(args: List<String>): Boolean {
    if (args.isEmpty() || args == listOf("-l")) return true
    val service = args.first()
    if (service.startsWith("-")) return false
    return args.size == 1 || service.lowercase() in DUMPSYS_FILTER_ONLY_SERVICES
}

private fun isReadOnlyLogcat(args: List<String>): Boolean {
    var i = 0
    while (i < args.size) {
        val arg = args[i++]
        if (!arg.startsWith("-")) continue
        if (arg == "-" || arg.startsWith("--")) return false
        var c = 1
        while (c < arg.length) {
            val option = arg[c++]
            when (option) {
                in LOGCAT_READ_ONLY_FLAGS -> Unit
                in LOGCAT_READ_ONLY_OPTIONS_WITH_VALUE -> {
                    if (c == arg.length) i++
                    break
                }
                else -> return false
            }
        }
    }
    return true
}

private fun isReadOnlyAwk(args: List<String>): Boolean {
    if (args.isEmpty()) return false
    var i = 0
    var program: String? = null
    while (i < args.size) {
        val arg = args[i]
        if (program == null) {
            when {
                arg == "--" -> {
                    if (i + 1 >= args.size) return false
                    program = args[i + 1]
                    i += 2
                }
                arg == "-F" || arg == "-v" -> {
                    if (i + 1 >= args.size) return false
                    if (arg == "-v" && !isSafeAwkAssignment(args[i + 1])) return false
                    i += 2
                }
                arg.startsWith("-F") || arg.startsWith("-v") -> {
                    if (arg.length <= 2) return false
                    if (arg.startsWith("-v") && !isSafeAwkAssignment(arg.substring(2))) return false
                    i++
                }
                arg.startsWith("-") -> return false
                else -> {
                    program = arg
                    i++
                }
            }
        } else {
            if (arg.startsWith("-")) return false
            i++
        }
    }
    val p = program ?: return false
    if (p.isEmpty()) return false
    val code = sanitizeAwkCode(p) ?: return false
    if (code.any { it == '>' || it == '|' || it == '`' || it == '\n' || it == '\r' }) return false
    if (code.contains("@")) return false
    if (Regex("""(?i)\b(system|getline|close|popen|fflush)\b""").containsMatchIn(code)) return false
    return true
}

/**
 * Awk 脚本里的双引号字符串是纯文本（如 $1=="system" 或 "print >"），不参与命令执行和重定向；
 * 只移除字符串字面量后再检查 system/getline/重定向/管道等危险结构。
 */
private fun sanitizeAwkCode(program: String): String? {
    val sb = StringBuilder(program.length)
    var i = 0
    while (i < program.length) {
        val c = program[i]
        if (c == '"') {
            i++
            var closed = false
            while (i < program.length) {
                val q = program[i]
                if (q == '\\') {
                    if (i + 1 >= program.length) return null
                    i += 2
                    continue
                }
                if (q == '"') {
                    closed = true
                    i++
                    break
                }
                i++
            }
            if (!closed) return null
            sb.append("\"\"")
        } else {
            sb.append(c)
            i++
        }
    }
    return sb.toString()
}

private fun isSafeAwkAssignment(value: String): Boolean {
    val eq = value.indexOf('=')
    if (eq <= 0) return false
    return value.none { it == '>' || it == '|' || it == '`' || it == '\n' || it == '\r' }
}

private fun isReadOnlySed(args: List<String>): Boolean {
    val scripts = mutableListOf<String>()
    var i = 0
    var scriptFromOption = false
    while (i < args.size) {
        val arg = args[i]
        when {
            arg == "--" -> {
                i++
                break
            }
            arg in setOf("-n", "--quiet", "--silent", "-E", "-r") -> i++
            arg.startsWith("-") && !arg.startsWith("--") && arg.length > 2 &&
                arg.drop(1).all { it in "nEr" } -> i++
            arg == "-e" || arg == "--expression" -> {
                if (i + 1 >= args.size) return false
                scripts.add(args[i + 1])
                scriptFromOption = true
                i += 2
            }
            arg.startsWith("--expression=") -> {
                scripts.add(arg.substringAfter("="))
                scriptFromOption = true
                i++
            }
            arg.startsWith("-e") && arg.length > 2 -> {
                scripts.add(arg.substring(2))
                scriptFromOption = true
                i++
            }
            arg.startsWith("-") -> return false
            else -> break
        }
    }
    if (!scriptFromOption) {
        if (i >= args.size) return false
        scripts.add(args[i])
        i++
    }
    if (scripts.isEmpty() || scripts.any { it.isEmpty() }) return false
    for (k in i until args.size) {
        val arg = args[k]
        if (arg.startsWith("-") && arg != "-") return false
    }
    return scripts.all(::isSafeSedScript)
}

/**
 * Conservative sed script checker: only simple addresses and the read-only p/d/=/q/Q/n/s/y
 * commands are accepted. Write/execute commands (w/W/e/r/R) and s///e/w flags are rejected.
 */
private fun isSafeSedScript(script: String): Boolean {
    val n = script.length
    var i = 0

    fun skipSeparators() {
        while (i < n && (script[i] == ' ' || script[i] == '\t' || script[i] == ';')) i++
    }

    fun skipSpaces() {
        while (i < n && (script[i] == ' ' || script[i] == '\t')) i++
    }

    fun parseRegexAddress(): Boolean {
        if (i >= n || script[i] != '/') return false
        i++
        var closed = false
        while (i < n) {
            val c = script[i]
            if (c == '\\') {
                if (i + 1 >= n) return false
                i += 2
                continue
            }
            if (c == '\n' || c == '\r') return false
            if (c == '/') {
                i++
                closed = true
                break
            }
            i++
        }
        if (!closed) return false
        while (i < n && (script[i] == 'I' || script[i] == 'M')) i++
        return true
    }

    fun parseAddress(): Boolean {
        if (i >= n) return false
        val c = script[i]
        when {
            c.isDigit() -> {
                while (i < n && script[i].isDigit()) i++
                if (i < n && script[i] == '~') {
                    i++
                    if (i >= n || !script[i].isDigit()) return false
                    while (i < n && script[i].isDigit()) i++
                }
                return true
            }
            c == '$' -> {
                i++
                return true
            }
            c == '/' -> return parseRegexAddress()
            else -> return false
        }
    }

    // Reads <delimiter><left><delimiter><right><delimiter> (s/// and y/// share this shape).
    fun parseDelimitedPair(): Boolean {
        if (i >= n) return false
        val delim = script[i]
        if (delim == '\\' || delim == '\n' || delim == '\r') return false
        i++
        var delimiters = 0
        while (i < n && delimiters < 2) {
            val c = script[i]
            if (c == '\\') {
                if (i + 1 >= n) return false
                i += 2
                continue
            }
            if (c == delim) {
                delimiters++
            }
            i++
        }
        return delimiters == 2
    }

    while (true) {
        skipSeparators()
        if (i >= n) return true
        if (parseAddress()) {
            skipSpaces()
            if (i < n && script[i] == ',') {
                i++
                skipSpaces()
                if (!parseAddress()) return false
            }
        }
        skipSpaces()
        if (i < n && script[i] == '!') {
            i++
            skipSpaces()
        }
        if (i >= n) return false
        val cmd = script[i++]
        when (cmd) {
            'p', 'd', '=', 'n' -> Unit
            'q', 'Q' -> while (i < n && script[i].isDigit()) i++
            's' -> {
                if (!parseDelimitedPair()) return false
                while (i < n) {
                    val flag = script[i]
                    when {
                        flag in "gpiImM0123456789" -> i++
                        flag == ';' || flag == ' ' || flag == '\t' -> break
                        else -> return false
                    }
                }
            }
            'y' -> {
                if (!parseDelimitedPair()) return false
            }
            else -> return false
        }
        if (i < n && script[i] != ';' && script[i] != ' ' && script[i] != '\t') return false
    }
}