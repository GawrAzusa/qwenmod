package me.rerere.rikkahub.data.ai.tools.local

/**
 * MOD r34 (VF-3): static, fail-closed read-only classification for shizuku_shell.
 *
 * The goal is not merely "looks harmless" but "every segment is provably read-only under
 * /system/bin/sh -c". Anything this parser does not understand falls back to human approval.
 * The execution path is never altered by this parser; it only decides whether the host may
 * skip the approval card.
 */
internal data class ShellSegmentVerdict(
    val command: String,
    val readOnly: Boolean,
    val reason: String,
)

internal data class ShellCommandVerdict(
    val readOnly: Boolean,
    val reason: String,
    val segments: List<ShellSegmentVerdict> = emptyList(),
)

private const val SHELL_COMMAND_MAX_CHARS = 8_000
private const val SHELL_MAX_SEGMENTS = 64

private class ShellSyntaxException(val reason: String) : Exception(reason)

private val READ_ONLY_SHELL_COMMANDS = setOf(
    "ls", "ll", "cat", "head", "tail", "wc", "stat", "du", "df", "grep",
    "ps", "top", "uptime", "id", "whoami", "getprop",
    "uname", "echo", "pwd", "which", "printenv", "printf",
    "cut", "tr", "comm", "diff", "strings",
    "md5sum", "sha256sum", "readlink", "realpath", "dirname", "basename",
)

private val SHELL_WRAPPERS =
    setOf("sh", "bash", "ash", "mksh", "su", "sudo", "env", "eval", "xargs", "busybox", "toybox", "timeout")

private val READ_ONLY_PM_SUBCOMMANDS = setOf("list", "path", "dump")
private val READ_ONLY_SETTINGS_SUBCOMMANDS = setOf("get", "list")
private val READ_ONLY_CMD_PACKAGE_SUBCOMMANDS = setOf("list", "path", "dump")

private val READ_ONLY_AM_SIMPLE_SUBCOMMANDS = setOf(
    "get-current-user",
    "get-config",
    "get-standby-bucket",
    "get-uid-state",
    "get-runtime-permissions",
)

private val READ_ONLY_AM_LIST_COMMANDS = setOf("stack", "task")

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

internal fun isReadOnlyShellCommand(command: String): Boolean =
    assessShellCommand(command).readOnly

internal fun assessShellCommand(command: String): ShellCommandVerdict {
    if (command.isBlank()) return ShellCommandVerdict(false, "blank_command")
    if (command.length > SHELL_COMMAND_MAX_CHARS) return ShellCommandVerdict(false, "command_too_long")
    // 反引号命令替换一律拒绝（即使出现在单引号里也按保守口径处理，避免歧义）
    if (command.contains('`')) return ShellCommandVerdict(false, "command_substitution_not_allowed")
    val segments = try {
        tokenizeShell(command)
    } catch (e: ShellSyntaxException) {
        return ShellCommandVerdict(false, e.reason)
    }
    if (segments.isEmpty()) return ShellCommandVerdict(false, "empty_command")
    if (segments.size > SHELL_MAX_SEGMENTS) return ShellCommandVerdict(false, "too_many_segments")
    val verdicts = segments.map { words ->
        val (ok, reason) = assessSegment(words)
        ShellSegmentVerdict(words.joinToString(" "), ok, reason)
    }
    val firstBad = verdicts.firstOrNull { !it.readOnly }
    return if (firstBad == null) {
        ShellCommandVerdict(true, "readonly", verdicts)
    } else {
        ShellCommandVerdict(false, firstBad.reason, verdicts)
    }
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
                throw ShellSyntaxException("tilde_path_escape_not_allowed")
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
            c == '\r' || (c.code < 0x20 && c != '\n' && c != '\t') -> throw ShellSyntaxException("control_char_not_allowed")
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
                    if (q == '\n' || q == '\r') throw ShellSyntaxException("newline_in_quotes_not_allowed")
                    if (q == '`') throw ShellSyntaxException("command_substitution_not_allowed")
                    word.append(q)
                    i++
                }
                if (!closed) throw ShellSyntaxException("unclosed_quote")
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
                    if (q == '\n' || q == '\r') throw ShellSyntaxException("newline_in_quotes_not_allowed")
                    if (q == '$' || q == '`' || q == '\\') throw ShellSyntaxException("quote_expansion_not_allowed")
                    word.append(q)
                    i++
                }
                if (!closed) throw ShellSyntaxException("unclosed_quote")
            }
            c == '\\' -> throw ShellSyntaxException("backslash_escape_not_allowed")
            c == '$' || c == '`' -> throw ShellSyntaxException("command_substitution_not_allowed")
            c == '~' -> {
                // 只放行字面量 ~/ 开头的家目录子路径；~root、a~b、单独 ~ 都要人工确认
                if (!wordStarted && i + 1 < command.length && command[i + 1] == '/') {
                    wordStarted = true
                    word.append(c)
                    i++
                } else {
                    throw ShellSyntaxException("tilde_path_not_allowed")
                }
            }
            c == '*' || c == '?' || c == '[' || c == ']' || c == '{' || c == '}' ||
                c == '(' || c == ')' -> throw ShellSyntaxException("shell_expansion_not_allowed")
            c == '#' -> throw ShellSyntaxException("comment_not_allowed")
            c == ';' -> {
                endSegment()
                i++
            }
            c == '&' -> {
                if (i + 1 < command.length && command[i + 1] == '&') {
                    endSegment()
                    i += 2
                } else {
                    throw ShellSyntaxException("background_operator_not_allowed")
                }
            }
            c == '|' -> {
                if (i + 1 < command.length && command[i + 1] == '|') {
                    endSegment()
                    i += 2
                } else if (i + 1 < command.length && command[i + 1] == '&') {
                    throw ShellSyntaxException("pipe_stderr_not_allowed")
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
            throw ShellSyntaxException("redirect_not_allowed")
        }
        if (fdPrefix.isNotEmpty()) throw ShellSyntaxException("redirect_not_allowed")
        val (_, next) = readRedirectTarget(command, i)
        return next
    }
    // op == '>'
    if (i < command.length && command[i] == '>') throw ShellSyntaxException("append_redirect_not_allowed")
    if (i < command.length && command[i] == '&') {
        if (fdPrefix != "2") throw ShellSyntaxException("redirect_not_allowed")
        i++
        val digitsStart = i
        while (i < command.length && command[i].isDigit()) i++
        if (command.substring(digitsStart, i) != "1") throw ShellSyntaxException("redirect_not_allowed")
        if (i < command.length && command[i] !in " \t\n;|&<>") throw ShellSyntaxException("redirect_not_allowed")
        return i
    }
    if (fdPrefix !in setOf("", "1", "2")) throw ShellSyntaxException("redirect_not_allowed")
    val (_, next) = readRedirectTarget(command, i)
    return next
}

private fun readRedirectTarget(command: String, from: Int): Pair<String, Int> {
    var i = from
    while (i < command.length && (command[i] == ' ' || command[i] == '\t')) i++
    if (i >= command.length) throw ShellSyntaxException("redirect_missing_target")
    val start = i
    while (i < command.length) {
        val c = command[i]
        if (c in " \t\n;|&<>'\"\\`$*?[]{}~()#") break
        i++
    }
    if (i == start) throw ShellSyntaxException("redirect_not_allowed")
    val target = command.substring(start, i)
    if (target != "/dev/null") throw ShellSyntaxException("redirect_not_allowed")
    return target to i
}

private fun commandName(head: String): String? {
    if ('/' !in head) return head.lowercase()
    val dir = SYSTEM_BIN_DIRS.find { head.startsWith(it) } ?: return null
    val name = head.removePrefix(dir)
    return name.takeIf { it.isNotEmpty() && '/' !in it }?.lowercase()
}

private fun assessSegment(words: List<String>): Pair<Boolean, String> {
    if (words.isEmpty()) return false to "empty_command"
    val base = commandName(words[0]) ?: return false to "command_path_not_allowed"
    if (base in SHELL_WRAPPERS) return false to "wrapper_not_allowed"
    if (base !in KNOWN_SHELL_COMMANDS) return false to "unknown_command:$base"
    val args = words.drop(1)
    val allowed = when (base) {
        in READ_ONLY_SHELL_COMMANDS -> isSafeSimpleCommand(base, args)
        "sort" -> isReadOnlySort(args)
        "uniq" -> isReadOnlyUniq(args)
        "wm" -> args.size == 1 && args[0].lowercase() in WM_QUERY_SUBCOMMANDS
        "dumpsys" -> isReadOnlyDumpsys(args)
        "find" -> args.none { arg -> FIND_SIDE_EFFECT_ACTIONS.any { arg.startsWith(it) } }
        "logcat" -> isReadOnlyLogcat(args)
        "date" -> args.all { it == "-u" || it.startsWith("+") }
        "pm" -> args.firstOrNull()?.lowercase() in READ_ONLY_PM_SUBCOMMANDS
        "settings" -> args.firstOrNull()?.lowercase() in READ_ONLY_SETTINGS_SUBCOMMANDS
        "cmd" -> isReadOnlyCmd(args)
        "am" -> isReadOnlyAm(args)
        "service" -> args.size == 1 && args[0].lowercase() == "list"
        "awk" -> isReadOnlyAwk(args)
        "sed" -> isReadOnlySed(args)
        else -> false
    }
    return if (allowed) true to "readonly" else false to "command_not_proven_readonly:$base"
}

private fun isSafeSimpleCommand(base: String, args: List<String>): Boolean {
    return when (base) {
        "diff" -> args.none { it.startsWith("--output") || it == "-o" }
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

private fun isReadOnlyCmd(args: List<String>): Boolean {
    if (args.size == 1 && args[0].lowercase() == "-l") return true
    if (args.size >= 2 && args[0].lowercase() == "package" &&
        args[1].lowercase() in READ_ONLY_CMD_PACKAGE_SUBCOMMANDS
    ) return true
    return false
}

private fun isReadOnlyAm(args: List<String>): Boolean {
    val first = args.firstOrNull()?.lowercase() ?: return false
    if (first in READ_ONLY_AM_SIMPLE_SUBCOMMANDS) return true
    if (first in READ_ONLY_AM_LIST_COMMANDS && args.getOrNull(1)?.lowercase() == "list") return true
    return false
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