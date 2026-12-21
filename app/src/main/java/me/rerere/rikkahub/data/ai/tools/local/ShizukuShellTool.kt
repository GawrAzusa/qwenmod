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

private val dangerousCommandPatterns = listOf(
    Regex("""(^|[;&|]\s*)(reboot|shutdown|poweroff)\b""", RegexOption.IGNORE_CASE),
    Regex("""\brm\s+(-[a-zA-Z]*[rf][a-zA-Z]*\s+)+(/|/\*|/data|/system|/sdcard)(/|\s|$)""", RegexOption.IGNORE_CASE),
    Regex("""\bmkfs(\.|\s)""", RegexOption.IGNORE_CASE),
    Regex("""\bdd\b[^;&|]*\bof=/dev/""", RegexOption.IGNORE_CASE),
    Regex("""\bpm\s+(uninstall|clear)\b""", RegexOption.IGNORE_CASE),
    Regex("""\bsettings\s+put\s+global\b""", RegexOption.IGNORE_CASE),
    Regex("""\bwipe\s+(data|userdata)\b""", RegexOption.IGNORE_CASE),
)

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