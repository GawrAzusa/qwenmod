package me.rerere.ai.provider.providers

import kotlinx.serialization.json.Json
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.parseErrorDetail
import okhttp3.Response

/**
 * 把 SSE 的 onFailure 转成必定非空的异常，避免以下情况被当成“正常结束”得到空回复 (F-RAI-1)：
 * - HTTP 错误但响应体为空（OkHttp 传 t=null, response=非空）；
 * - HTTP 错误响应体不是 JSON（HTML 网关页、纯文本等）；
 * - t 与 response 都为 null。
 *
 * 有 JSON 错误体时仍优先解析 provider 的 error.message；否则回退到带状态码的文本异常；
 * 最后才保留原始网络异常。
 */
internal fun parseStreamFailure(t: Throwable?, response: Response?): Throwable {
    val bodyRaw = runCatching { response?.body?.string() }.getOrNull()
    if (!bodyRaw.isNullOrBlank()) {
        val parsed = runCatching {
            Json.parseToJsonElement(bodyRaw).parseErrorDetail()
        }.getOrNull()
        if (parsed != null) return parsed
        val snippet = bodyRaw.trim().replace(Regex("\\s+"), " ").take(500)
        return HttpException(
            if (response != null) "HTTP ${response.code}: $snippet" else snippet
        )
    }
    if (t != null) return t
    return HttpException(
        if (response != null) {
            "HTTP ${response.code}: empty error response body"
        } else {
            "Stream failed without an exception or response"
        }
    )
}