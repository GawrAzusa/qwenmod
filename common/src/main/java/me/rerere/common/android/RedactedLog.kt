package me.rerere.common.android

import android.util.Log
import me.rerere.common.http.CredentialRedactor

// logcat 单条日志的上限约 4068 字节（含优先级、tag 与结尾的 NUL），按 UTF-8 字节留出 tag 的余量
private const val MAX_LINE_BYTES = 3000

/**
 * 写 logcat 的统一入口：消息与异常堆栈里的 URL 先脱敏，再按行分段输出
 *
 * 网络异常的 message 常带完整请求地址（ktor 超时、OAuth 回调、用户配置的 WebDAV/MCP 地址），
 * Log.x(tag, msg, throwable) 与 printStackTrace() 会把它原样写进 logcat，所以这类输出都走这里。
 * 堆栈分行输出与 Log.x(tag, msg, throwable) 的行为一致，单条超长时尾部的 Caused by 不会被截掉
 */
object RedactedLog {
    fun e(tag: String, message: String, error: Throwable? = null) = write(Log.ERROR, tag, message, error)

    fun w(tag: String, message: String, error: Throwable? = null) = write(Log.WARN, tag, message, error)

    fun i(tag: String, message: String, error: Throwable? = null) = write(Log.INFO, tag, message, error)

    fun d(tag: String, message: String, error: Throwable? = null) = write(Log.DEBUG, tag, message, error)

    fun v(tag: String, message: String, error: Throwable? = null) = write(Log.VERBOSE, tag, message, error)

    private fun write(priority: Int, tag: String, message: String, error: Throwable?) {
        redactedLogLines(message, error).forEach { Log.println(priority, tag, it) }
    }
}

/** [RedactedLog] 实际输出的各行：脱敏后按换行拆开，超长的行再切成 UTF-8 不超过 [maxLineBytes] 字节的段 */
fun redactedLogLines(
    message: String,
    error: Throwable?,
    maxLineBytes: Int = MAX_LINE_BYTES,
): List<String> {
    val text = buildString {
        append(message)
        if (error != null) append('\n').append(error.stackTraceToString())
    }
    return CredentialRedactor.redactText(text)
        .lineSequence()
        .filter { it.isNotEmpty() }
        .flatMap { it.chunkedByUtf8Bytes(maxLineBytes) }
        .toList()
}

// 按码点累计字节数，代理对整体放进同一段
private fun String.chunkedByUtf8Bytes(maxBytes: Int): List<String> {
    val chunks = mutableListOf<String>()
    var start = 0
    var bytes = 0
    var index = 0
    while (index < length) {
        val codePoint = codePointAt(index)
        val size = when {
            codePoint < 0x80 -> 1
            codePoint < 0x800 -> 2
            codePoint < 0x10000 -> 3
            else -> 4
        }
        if (bytes + size > maxBytes && index > start) {
            chunks += substring(start, index)
            start = index
            bytes = 0
        }
        bytes += size
        index += Character.charCount(codePoint)
    }
    if (start < length) chunks += substring(start)
    return chunks
}
