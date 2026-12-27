package me.rerere.ai.util

import me.rerere.ai.BuildConfig
import me.rerere.common.android.RedactedLog

// 调试日志只看开头：以前单条 logcat 本来就会在约 4 KB 处截断，分段输出后不截会把几十 MB 的 base64 全刷出来
internal const val MAX_DEBUG_LOG_CHARS = 4_000

/**
 * 打印请求体，只在调试构建里执行。
 *
 * 请求体带着历史消息里所有图片的 base64，可能有几十 MB；[body] 在发布版里不会被调用，
 * 免得为了一行日志把整个请求再序列化一遍。
 */
internal inline fun logRequestBody(tag: String, name: String, body: () -> String) {
    if (BuildConfig.DEBUG) RedactedLog.i(tag, "$name: ${body().take(MAX_DEBUG_LOG_CHARS)}")
}

/**
 * 打印会带出对话内容的调试日志（流式事件、完整响应体等），只在调试构建里执行。
 *
 * 这些内容包含模型回复、推理过程和工具调用参数，发布版写进 logcat 既泄露隐私，
 * 又会按帧刷屏把环形缓冲区里别的日志挤掉 (#2415)。
 */
internal inline fun logResponseContent(tag: String, message: () -> String) {
    if (BuildConfig.DEBUG) RedactedLog.d(tag, message().take(MAX_DEBUG_LOG_CHARS))
}
