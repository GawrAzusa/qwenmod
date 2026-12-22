package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertFalse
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
            "cat ~/secret",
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
}
