package me.rerere.common.http

import okhttp3.Response
import okhttp3.logging.HttpLoggingInterceptor
import java.net.URLDecoder

/**
 * 写日志前把请求头、URL 查询参数和 userinfo 里的凭证替换成 [CredentialRedactor.REDACTED]
 *
 * 按名字判断而不是列举固定的头：用户自定义头和各家接口的鉴权参数名五花八门，宁可多遮也不漏
 */
object CredentialRedactor {
    const val REDACTED = "██"

    private val sensitiveNameParts = listOf(
        "key",
        "token",
        "secret",
        "auth",
        "pass",
        "pwd",
        "cookie",
        "signature",
        "credential",
    )

    // HttpLoggingInterceptor 每个头单独输出一行 "name: value"，name 只能是 RFC 9110 的 token 字符
    private val headerLine = Regex("""^([!#$%&'*+.^_`|~0-9A-Za-z-]+): (.*)$""")
    private val urlInText = Regex("""\b(?:https?|wss?)://[^\s"'<>]+""", RegexOption.IGNORE_CASE)
    private val userInfo = Regex("""^([a-zA-Z][a-zA-Z0-9+.-]*://)[^/?#]*@""")

    // OkHttp 拒绝非法头值时的信息："Unexpected char 0xff0c at 14 in x-api-key value: <整段值>"，
    // 值本身可能带换行，一直遮到堆栈的下一行（at / Caused by / Suppressed / ...）或文本末尾
    private val invalidHeaderValue = Regex(
        """(Unexpected char 0x\p{XDigit}+ at \d+ in \S+ (?:header )?value: ).*?(?=\n\s*at |\n\s*Caused by: |\n\s*Suppressed: |\n\s*\.\.\. \d+ more|\z)""",
        RegexOption.DOT_MATCHES_ALL,
    )

    fun isSensitiveName(name: String): Boolean {
        // 参数名可能被百分号编码（api%5Fkey、%6Bey）
        val decoded = runCatching { URLDecoder.decode(name, "UTF-8") }.getOrDefault(name)
        val lower = decoded.lowercase()
        return lower == "sig" || sensitiveNameParts.any { it in lower }
    }

    fun redactUrl(url: String): String {
        // userinfo 里的密码可能带未编码的 @，按最后一个 @ 截断
        val withoutUserInfo = userInfo.replace(url) { "${it.groupValues[1]}$REDACTED@" }
        val queryStart = withoutUserInfo.indexOf('?')
        val fragmentStart = withoutUserInfo.indexOf('#').takeIf { it >= 0 && (queryStart < 0 || it > queryStart) }
        val pathEnd = queryStart.takeIf { it >= 0 } ?: fragmentStart ?: return withoutUserInfo
        val query = if (queryStart >= 0) {
            withoutUserInfo.substring(queryStart + 1, fragmentStart ?: withoutUserInfo.length)
        } else {
            null
        }
        // OAuth implicit 流程会把 access_token 放在 # 之后，按同样的 name=value 规则处理
        val fragment = fragmentStart?.let { withoutUserInfo.substring(it + 1) }
        return buildString {
            append(withoutUserInfo, 0, pathEnd)
            if (query != null) append('?').append(redactParameters(query))
            if (fragment != null) append('#').append(redactParameters(fragment))
        }
    }

    /** 任意文本（异常 message、堆栈、头的值）里出现的 URL 逐个脱敏，OkHttp 报出的非法头值整段遮掉 */
    fun redactText(text: String): String {
        val withoutHeaderValues = invalidHeaderValue.replace(text) { "${it.groupValues[1]}$REDACTED" }
        return urlInText.replace(withoutHeaderValues) { redactUrl(it.value) }
    }

    /** 凭证头整个值遮掉，其余头的值里出现的 URL（Location、Referer 等）逐个脱敏 */
    fun redactHeaderValue(name: String, value: String): String =
        if (isSensitiveName(name)) REDACTED else redactText(value)

    /** 处理 HttpLoggingInterceptor 的一行输出：头部行按 [redactHeaderValue]，其余按 [redactText] */
    fun redactLogLine(line: String): String {
        val header = headerLine.matchEntire(line) ?: return redactText(line)
        val name = header.groupValues[1]
        return "$name: ${redactHeaderValue(name, header.groupValues[2])}"
    }

    // 分号也是常见的参数分隔符
    private fun redactParameters(parameters: String): String =
        parameters.split('&').joinToString("&") { group ->
            group.split(';').joinToString(";") { pair ->
                val nameEnd = pair.indexOf('=')
                if (nameEnd > 0 && isSensitiveName(pair.substring(0, nameEnd))) {
                    pair.substring(0, nameEnd + 1) + REDACTED
                } else {
                    pair
                }
            }
        }
}

/** 给 [HttpLoggingInterceptor] 用的 Logger，输出前逐行脱敏 */
class CredentialRedactingLogger(
    private val delegate: HttpLoggingInterceptor.Logger = HttpLoggingInterceptor.Logger.DEFAULT,
) : HttpLoggingInterceptor.Logger {
    override fun log(message: String) {
        delegate.log(CredentialRedactor.redactLogLine(message))
    }
}

/** 代替 [Response.toString] 写日志，后者带着原始 URL（Gemini 等会把 key 放在查询参数里） */
fun Response.toRedactedLogString(): String {
    val url = CredentialRedactor.redactUrl(request.url.toString())
    return "Response{protocol=$protocol, code=$code, message=$message, url=$url}"
}

/**
 * 异常连同 cause 链的堆栈文本，其中的 URL 已脱敏
 *
 * 写 logcat 用 RedactedLog；这里给需要保存整段文本的地方，例如崩溃记录
 */
fun Throwable.toRedactedStackTrace(): String = CredentialRedactor.redactText(stackTraceToString())
