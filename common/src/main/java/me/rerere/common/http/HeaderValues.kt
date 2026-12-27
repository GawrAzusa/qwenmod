package me.rerere.common.http

import okhttp3.Headers
import okhttp3.Request

/**
 * 按 OkHttp 的规则检查请求头的值，不合法时抛出只含头名和位置的错误
 *
 * OkHttp 遇到非法字符时，除 Authorization、Cookie 等少数头外会把整段值写进异常信息，
 * x-api-key 这类凭证头和用户自定义头会因此把 key 带进日志、工具错误和界面。
 * 用 OkHttp 发出的凭证头和自定义头经这里写入，让带值的异常根本不产生。
 * Authorization 由 OkHttp 自己隐藏，不经过这里。
 * MCP 走 Ktor，Ktor 的异常同样带值且不区分头名，由 MCP 在写入 Ktor 请求前调用 [checkHeaderValue]，含 Authorization
 */
fun checkHeaderValue(name: String, value: String) {
    val index = value.indexOfFirst { it != '\t' && it !in '\u0020'..'\u007e' }
    require(index < 0) {
        "Header $name contains an unsupported character at position ${index + 1}: only visible ASCII is allowed, " +
            "check it for full-width punctuation, non-English characters or line breaks"
    }
}

fun Request.Builder.addCheckedHeader(name: String, value: String): Request.Builder {
    checkHeaderValue(name, value)
    return addHeader(name, value)
}

fun Request.Builder.setCheckedHeader(name: String, value: String): Request.Builder {
    checkHeaderValue(name, value)
    return header(name, value)
}

fun Headers.Builder.addChecked(name: String, value: String): Headers.Builder {
    checkHeaderValue(name, value)
    return add(name, value)
}

fun Map<String, String>.toCheckedHeaders(): Headers =
    Headers.Builder().apply { forEach { (name, value) -> addChecked(name, value) } }.build()
