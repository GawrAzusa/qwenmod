package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShizukuShellReadOnlyTest {
    private fun assertReadOnly(vararg commands: String) = commands.forEach {
        assertTrue("expected read-only: $it", isReadOnlyShellCommand(it))
    }

    private fun assertNeedsApproval(vararg commands: String) = commands.forEach {
        assertFalse("expected approval: $it", isReadOnlyShellCommand(it))
    }

    @Test
    fun `wm size and density are read-only only without a value`() {
        assertReadOnly("wm size", "wm density")
        assertNeedsApproval(
            "wm size 100x100",
            "wm density 50",
            "wm size reset",
            "wm density reset",
            "wm overscan 0,0,0,0"
        )
    }

    @Test
    fun `dumpsys commands that change state need approval`() {
        assertReadOnly("dumpsys", "dumpsys -l", "dumpsys battery", "dumpsys deviceidle", "dumpsys meminfo com.example")
        assertReadOnly("dumpsys package com.example", "dumpsys activity", "dumpsys window")
        assertNeedsApproval(
            "dumpsys battery set level 1",
            "dumpsys battery unplug",
            "dumpsys battery reset",
            "dumpsys deviceidle force-idle",
            "dumpsys deviceidle unforce",
            "dumpsys batterystats --reset",
            "dumpsys -t 5 battery",
            "dumpsys activity service com.example/.Service reset",
            "dumpsys window windows",
        )
    }

    @Test
    fun `find actions that write files or run commands need approval`() {
        assertReadOnly("find /sdcard -name photo.png", "find . -type f -print")
        assertNeedsApproval(
            "find . -fls /sdcard/out.txt",
            "find . -ok rm {} ;",
            "find . -okdir rm {} +",
            "find . -fprint /sdcard/out.txt",
            "find . -delete",
            "find . -execdir rm {} +",
        )
    }

    @Test
    fun `only known read-only logcat options are approval free`() {
        assertReadOnly(
            "logcat -d",
            "logcat -d -v threadtime -s MyTag:I",
            "logcat -b crash -d",
            "logcat -t 100",
            "logcat -dvthreadtime",
            "logcat -g",
        )
        assertNeedsApproval(
            "logcat -c",
            "logcat -dc",
            "logcat --clear",
            "logcat --cl",
            "logcat -f /sdcard/log.txt",
            "logcat --fi=/sdcard/log.txt",
            "logcat --buffer-s=16M",
            "logcat -G 16M",
            "logcat --pru=1000",
        )
    }

    @Test
    fun `quotes, escapes and expansions need approval`() {
        assertNeedsApproval(
            "find /sdcard -de'l'ete",
            "find /sdcard \\-delete",
            "find /sdcard \"-\"delete",
            "find . -e\\xec rm {} ;",
            "logcat \\-c",
            "ls *.png",
            "cat ~root/secret",
            "cat ~/../secret",
            "grep '`' file",
            "echo \$HOME",
            "ls /sdcard/{a,b}",
        )
    }

    @Test
    fun `commands with a path are trusted only from system bin directories`() {
        assertReadOnly("/system/bin/ls /sdcard", "/system/xbin/cat /proc/version")
        assertNeedsApproval(
            "/data/local/tmp/ls",
            "./cat /proc/version",
            "/sdcard/ls",
            "/system/bin/../../data/local/tmp/ls",
            "/system/bin/",
        )
    }

    @Test
    fun `date only reads the time`() {
        assertReadOnly("date", "date +%s", "date -u +%Y-%m-%d")
        assertNeedsApproval("date 010112002025", "date -s 2025-01-01", "date -D %s 0")
    }

    @Test
    fun `existing read-only queries stay approval free`() {
        assertReadOnly(
            "ls -la /sdcard",
            "settings get global adb_enabled",
            "pm list packages",
            "getprop ro.build.version.sdk"
        )
        assertNeedsApproval(
            "settings put global adb_enabled 0",
            "pm uninstall com.example",
            "sh -c ls",
            "ls > /sdcard/a"
        )
    }

    @Test
    fun `r34 compound pipes quotes and harmless redirects are read-only`() {
        assertReadOnly(
            "cat /proc/1/status; grep Name /proc/1/status; ps -A",
            "ps -A | grep com.tencent.mm",
            "dumpsys package com.tencent.mm | grep -E \"versionName|versionCode\"",
            "cat \"/proc/1/cmdline\" | tr '\\0' ' '",
            "ls -la /sdcard 2>/dev/null",
            "cat /proc/version >/dev/null 2>&1",
            "cat /proc/version && uptime",
            "grep \"foo\" /sdcard/a.txt",
            "grep \"print >\" /sdcard/a.txt",
            "grep \"system\" /sdcard/a.txt",
            "ps | grep foo | sort -rn | uniq -c",
            "cmd package list packages",
            "cmd package path com.example",
            "cmd -l",
            "sort -rn file",
            "uniq -c",
            "uniq file",
            "diff file1 file2",
            "readlink /system/bin/ls",
            "cat ~/notes.txt",
            "ls ~/Download",
            "am get-current-user",
            "am get-config",
            "am get-standby-bucket com.example",
            "am get-uid-state 1000",
            "am get-runtime-permissions com.example",
            "am stack list",
            "am task list",
            "service list",
        )
    }

    @Test
    fun `r34 mixed or unsafe compound commands still require approval`() {
        assertNeedsApproval(
            "cat a; rm b",
            "cat a | sh",
            "ps | grep foo > /sdcard/out",
            "cat a 2>/sdcard/err",
            "cat a >>/dev/null",
            "cat a >/dev/null2",
            "cat a 2>&2",
            "cat a &",
            "cat \$(echo /etc/passwd)",
            "cat `id`",
            "echo \$HOME",
            "cat \"a\$HOME\"",
            "cat \"/tmp/a\\ b\"",
            "cat a; (id)",
            "echo hi # comment",
            "ps || rm /sdcard/a",
            "ps || true",
            "ls && touch /sdcard/x",
            "cat <(ps)",
            "cat >(ls)",
            "echo hi &>/dev/null",
            "ls | tee /sdcard/out",
            "ps | grep foo | tee out",
            "pm clear com.example",
            "pm install app.apk",
            "pm uninstall com.example",
            "am start -n com.example/.MainActivity",
            "am force-stop com.example",
            "am stack move-task 1 2",
            "input tap 100 200",
            "input text hello",
            "input keyevent 3",
            "service call activity 1",
            "service check activity",
            "cmd package install app.apk",
            "cmd activity start",
            "sed -n -e 'p' file",
            "sed -n '1,20p' /proc/version",
            "awk '{print \$1}' file",
            "awk -F: '{print \$1}' file",
        )
    }

    @Test
    fun `r40 awk and sed always require approval`() {
        assertNeedsApproval(
            "awk '{print \$1}' file",
            "awk -F: '{print \$1}' file",
            "awk -F : '{print \$1}' file",
            "awk -v n=1 '\$1 == n {print \$2}' file",
            "awk '\$1 == \"x\" {print \$2}' file",
            "awk '\$1 == \"system\" {print \$2}' file",
            "awk '\$1 == \"print > out\" {print \$2}' file",
            "awk '\$1 == \"systemd\" {print \$2}' file",
            "awk '{system(\"id\")}'",
            "awk 'BEGIN{print \"x\" > \"/sdcard/a\"}'",
            "awk 'BEGIN{\"id\" | getline x; print x}'",
            "awk -f script.awk file",
            "awk -i inplace '{print}' file",
            "awk 'BEGIN{close(\"x\")}'",
            "awk '\$1 > 5 {print}' file",
            "sed -n '1,20p' /proc/version",
            "sed -n '/foo/p' file",
            "sed -n '/www/p' file",
            "sed -n '/a/,/b/p' file",
            "sed -n '2,5!d' file",
            "sed -n 's/foo/bar/gp' file",
            "sed -n 'y/abc/xyz/' file",
            "sed -n '2p;4p' file",
            "sed -E -n 's/(a|b)/x/p' file",
            "sed -i 's/a/b/' file",
            "sed -n 'w /sdcard/out' file",
            "sed -n '1p;w /sdcard/out' file",
            "sed -n 's/a/b/e' file",
            "sed -n 's/a/b/w out' file",
            "sed -n 'r /etc/passwd' file",
            "sed -n '/foo/e id' file",
            "sed -n '1,2W out' file",
            "sed -n 'q1' file; sed -n 'e id' file",
            "sed -f script.sed file",
        )
        assertEquals(ShizukuPolicyReason.UNKNOWN_COMMAND, assessShizukuShellCommand("awk '{print \$1}' file").reason)
        assertEquals(ShizukuPolicyReason.UNKNOWN_COMMAND, assessShizukuShellCommand("sed -n '1,20p' /proc/version").reason)
    }

    @Test
    fun `r34 new filters reject output and write options`() {
        assertReadOnly(
            "sort file",
            "uniq -f 1 file",
            "uniq -f1 file",
            "cut -d: -f1 /etc/passwd",
            "tr a-z A-Z",
            "comm a b",
            "diff -u a b",
            "md5sum /sdcard/a",
            "strings /system/bin/ls",
            "basename /sdcard/a.txt",
        )
        assertNeedsApproval(
            "sort -o out file",
            "sort -ro out file",
            "sort --output=out file",
            "sort -T /tmp file",
            "sort --compress-program=sh file",
            "uniq file1 file2",
            "uniq -f 1 file1 file2",
            "diff -o out a b",
            "diff --output=out a b",
        )
    }

    @Test
    fun `r40 sed and awk no longer have an auto-approved subset`() {
        assertNeedsApproval(
            "sed -n '1,20p' /proc/version",
            "sed -n 's/foo/bar/gp' file",
            "awk '{print \$1}' file",
            "awk -F: '{print \$1}' file",
        )
        assertEquals(ShizukuPolicyReason.UNKNOWN_COMMAND, assessShizukuShellCommand("sed -n '1,20p' /proc/version").reason)
        assertEquals(ShizukuPolicyReason.UNKNOWN_COMMAND, assessShizukuShellCommand("awk '{print \$1}' file").reason)
    }

    @Test
    fun `r34 batch request parses command or commands exclusively`() {
        val single = parseShizukuShellRequest(Json.parseToJsonElement("""{"command":"ps -A"}"""))
        assertFalse(single.isBatch)
        assertEquals(listOf("ps -A"), single.commands)
        assertNull(single.error)

        val batch = parseShizukuShellRequest(
            Json.parseToJsonElement("""{"commands":["ps -A","ls /sdcard"],"timeout_ms":5000}""")
        )
        assertTrue(batch.isBatch)
        assertEquals(listOf("ps -A", "ls /sdcard"), batch.commands)
        assertNull(batch.error)

        assertNotNull(parseShizukuShellRequest(Json.parseToJsonElement("""{"command":"ls","commands":["ls"]}""")).error)
        assertNotNull(parseShizukuShellRequest(Json.parseToJsonElement("""{}""")).error)
        assertNotNull(parseShizukuShellRequest(Json.parseToJsonElement("""{"commands":[]}""")).error)
        assertNotNull(parseShizukuShellRequest(Json.parseToJsonElement("""{"commands":["ls",1]}""")).error)
        assertNotNull(parseShizukuShellRequest(Json.parseToJsonElement("""{"commands":["ls",""]}""")).error)
        assertNotNull(parseShizukuShellRequest(Json.parseToJsonElement("""{"commands":["ls","ls","ls","ls","ls","ls","ls","ls","ls"]}""")).error)
    }

    @Test
    fun `r34 batch approval is all-or-nothing and never bypasses the wipe guard`() {
        val allReadOnly = parseShizukuShellRequest(
            Json.parseToJsonElement("""{"commands":["ps -A | grep foo","dumpsys package x | grep version","cat /proc/version"]}""")
        )
        assertFalse(needsShizukuShellApproval(allReadOnly))

        val mixed = parseShizukuShellRequest(
            Json.parseToJsonElement("""{"commands":["ps -A","settings put global adb_enabled 0"]}""")
        )
        assertTrue(needsShizukuShellApproval(mixed))

        val wipe = parseShizukuShellRequest(
            Json.parseToJsonElement("""{"commands":["ls","mkfs.ext4 /dev/block/by-name/userdata"]}""")
        )
        assertTrue(isNeverAllowedShellCommand(wipe.commands[1]))
        assertFalse(needsShizukuShellApproval(wipe))

        assertTrue(needsShizukuShellApproval(parseShizukuShellRequest(Json.parseToJsonElement("""{}"""))))
    }

    @Test
    fun `r34_1 double quoted trailing dollar is literal while posix expansions are rejected`() {
        assertReadOnly(
            "echo \"a\$\"",
            "echo \"unix\$\"",
            "echo \"\$\"",
            "echo \"a\$-\"",
            "echo '\$HOME'",
            "echo 'unix\$'",
        )
        assertNeedsApproval(
            "echo \"\$?\"",
            "echo \"\$@\"",
            "echo \"\$#\"",
            "echo \"\$\$\"",
            "echo \"\$0\"",
            "echo \"\$HOME\"",
            "echo \"\$(id)\"",
            "cat \"a\$HOME\"",
            "cat \"a\${HOME}\"",
        )
        assertEquals(ShizukuPolicyReason.READONLY, assessShizukuShellCommand("echo \"unix\$\"").reason)
        assertEquals(ShizukuPolicyReason.AMBIGUOUS_LEXICAL, assessShizukuShellCommand("echo \"\$@\"").reason)
    }

    @Test
    fun `r34_1 file is read only except compile write mode`() {
        assertReadOnly(
            "file /system/bin/ls",
            "file -b /sdcard/a.txt",
            "file --mime-type /sdcard/a",
            "/system/bin/file /system/bin/ls",
        )
        assertNeedsApproval(
            "file -C -m /sdcard/magic",
            "file --compile /sdcard/magic",
        )
        assertEquals(
            ShizukuPolicyReason.WRITE_FLAG_ON_READONLY_TOOL,
            assessShizukuShellCommand("file -C -m /sdcard/magic").reason,
        )
    }

    @Test
    fun `r34_1 policy reasons are enum codes with stable fail closed priority`() {
        fun reasonOf(command: String) = assessShizukuShellCommand(command).reason
        assertEquals(ShizukuPolicyReason.READONLY, reasonOf("ls /sdcard"))
        assertEquals(ShizukuPolicyReason.EMPTY_COMMAND, reasonOf("   "))
        assertEquals(ShizukuPolicyReason.COMMAND_TOO_LONG, reasonOf("echo " + "a".repeat(8001)))
        assertEquals(ShizukuPolicyReason.TOO_MANY_SEGMENTS, reasonOf((1..65).joinToString(";") { "ls" }))
        assertEquals(ShizukuPolicyReason.AMBIGUOUS_LEXICAL, reasonOf("echo \"\$HOME\""))
        assertEquals(ShizukuPolicyReason.REDIRECT_NOT_ALLOWED, reasonOf("ls > /sdcard/a"))
        assertEquals(ShizukuPolicyReason.WRAPPER_NOT_ALLOWED, reasonOf("sh -c ls"))
        assertEquals(ShizukuPolicyReason.COMMAND_PATH_NOT_ALLOWED, reasonOf("/data/local/tmp/ls"))
        assertEquals(ShizukuPolicyReason.UNKNOWN_COMMAND, reasonOf("rm /sdcard/a"))
        assertEquals(ShizukuPolicyReason.WRITE_FLAG_ON_READONLY_TOOL, reasonOf("sort -o out file"))
        assertEquals(ShizukuPolicyReason.WRITE_FLAG_ON_READONLY_TOOL, reasonOf("uniq a b"))
        assertEquals(ShizukuPolicyReason.UNKNOWN_COMMAND, reasonOf("sed -i 's/a/b/' file"))
        assertEquals(ShizukuPolicyReason.WRITE_OPERATION, reasonOf("pm clear com.example"))
        assertEquals(ShizukuPolicyReason.WRITE_OPERATION, reasonOf("settings put global adb_enabled 0"))
        assertEquals(ShizukuPolicyReason.COMMAND_NOT_PROVEN_READONLY, reasonOf("service check activity"))
        assertEquals(ShizukuPolicyReason.NEVER_ALLOWED, reasonOf("mkfs.ext4 /dev/block/by-name/userdata"))
        assertEquals("write_flag_on_readonly_tool", reasonOf("sort -o out file").code)

        // 命中多条规则时按 fail-closed 优先级稳定取最严重项，与分段顺序无关
        assertEquals(ShizukuPolicyReason.WRITE_FLAG_ON_READONLY_TOOL, reasonOf("rm x; sort -o out file"))
        assertEquals(ShizukuPolicyReason.WRITE_FLAG_ON_READONLY_TOOL, reasonOf("sort -o out file; rm x"))
        assertEquals(ShizukuPolicyReason.AMBIGUOUS_LEXICAL, reasonOf("rm x; echo \"\$HOME\""))
        assertEquals(ShizukuPolicyReason.AMBIGUOUS_LEXICAL, reasonOf("echo \"\$HOME\"; sort -o out file"))
        val sample = "rm x; sort -o out file; cat \"\$HOME\""
        assertEquals(reasonOf(sample), reasonOf(sample))

        // 确认卡标签与返回值共用同一个 verdict 源
        assertEquals(ShizukuShellDecision.READONLY, shizukuShellDecision("ls"))
        assertEquals(ShizukuShellDecision.NEEDS_CONFIRMATION, shizukuShellDecision("sort -o out file"))
        assertEquals(ShizukuShellDecision.NEEDS_CONFIRMATION, shizukuShellDecision("rm x"))
        assertEquals(ShizukuShellDecision.BLOCKED, shizukuShellDecision("mkfs.ext4 /dev/block/x"))
    }

    @Test
    fun `r34_1 batch limit is locked at eight and batch reason aggregates deterministically`() {
        val eight = (1..8).joinToString(",") { "\"ls\"" }
        val nine = (1..9).joinToString(",") { "\"ls\"" }
        assertNull(parseShizukuShellRequest(Json.parseToJsonElement("""{"commands":[$eight]}""")).error)
        assertNotNull(parseShizukuShellRequest(Json.parseToJsonElement("""{"commands":[$nine]}""")).error)

        val allReadOnly = assessShizukuShellBatch(listOf("ls", "ps -A"))
        assertTrue(allReadOnly.readOnly)
        assertEquals(ShizukuPolicyReason.READONLY, allReadOnly.reason)
        val mixed = assessShizukuShellBatch(listOf("rm x", "sort -o out file"))
        assertFalse(mixed.readOnly)
        assertEquals(ShizukuPolicyReason.WRITE_FLAG_ON_READONLY_TOOL, mixed.reason)
    }
}
