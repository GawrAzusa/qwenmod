package me.rerere.rikkahub.data.ai.mcp

import io.ktor.client.HttpClient
import io.ktor.client.plugins.api.Send
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.http.Url
import io.ktor.http.content.TextContent
import io.modelcontextprotocol.kotlin.sdk.client.SseClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.shared.AbstractTransport
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCNotification
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.Method
import kotlinx.coroutines.withTimeout
import me.rerere.common.http.CredentialRedactor
import me.rerere.common.http.checkHeaderValue
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val MCP_CANCEL_NOTIFICATION_TIMEOUT = 3.seconds
private val CANCELLED_METHOD = Method.Defined.NotificationsCancelled.value

internal fun interface McpTransportFactory {
    fun create(config: McpServerConfig): AbstractTransport
}

internal class HttpMcpTransportFactory(
    httpClient: HttpClient,
    cancelNotificationTimeout: Duration = MCP_CANCEL_NOTIFICATION_TIMEOUT,
) : McpTransportFactory {
    private val httpClient = httpClient.config {
        install(limitCancelNotification(cancelNotificationTimeout))
        install(redactFailures)
    }

    override fun create(config: McpServerConfig): AbstractTransport {
        // 地址和请求头都先在这里检查：等到 SDK 发请求时才失败，它会把带原文的异常写进自己的日志
        try {
            Url(config.serverUrl)
        } catch (_: Exception) {
            // Ktor 的信息带地址原文或其中一段，写错的地址认不准哪里是密钥，所以不沿用它，也不作为 cause
            throw IllegalArgumentException(
                "Invalid server URL. Check the http(s):// prefix, host and port, and percent-encode special characters"
            )
        }
        val resolvedHeaders = config.resolvedHeaders().onEach { (name, value) -> checkHeaderValue(name, value) }
        val appendHeaders: HttpRequestBuilder.() -> Unit = {
            resolvedHeaders.forEach { (name, value) -> headers.append(name, value) }
        }
        return when (config) {
            is McpServerConfig.SseTransportServer -> SseClientTransport(
                urlString = config.url,
                client = httpClient,
                requestBuilder = appendHeaders,
            )

            is McpServerConfig.StreamableHTTPServer -> StreamableHttpClientTransport(
                url = config.url,
                client = httpClient,
                requestBuilder = appendHeaders,
            )
        }
    }
}

/**
 * 请求被取消或超时后，SDK 会在 NonCancellable 里发 notifications/cancelled 并等到响应结束，
 * 服务器不回应时要等满 readTimeout，取消和各种时限都因此失效，所以单独给这条通知设时限。
 *
 * 放在 HTTP 层而不是包装传输：SDK 按具体传输类型决定握手方式、写协议版本和登记工具请求头，包一层会丢掉这些行为。
 * 超时抛出的是取消异常，SDK 会忽略它，不会当成传输错误引发重连
 */
private fun limitCancelNotification(timeout: Duration) = createClientPlugin("McpCancelNotificationLimit") {
    on(Send) { request ->
        if (isCancelNotification(request.body)) withTimeout(timeout) { proceed(request) } else proceed(request)
    }
}

/**
 * Ktor 的超时异常信息带完整地址，地址里可能有密钥。SDK 会把异常连同堆栈写进自己的日志，不经过 app 的脱敏，
 * 所以在交给 SDK 之前就换掉。原异常不作为 cause 保留，否则堆栈里仍有原文
 */
private val redactFailures = createClientPlugin("McpFailureRedaction") {
    on(Send) { request ->
        try {
            proceed(request)
        } catch (e: IOException) {
            // 地址里可能有未编码的空格或引号，在文本里认不全，所以按请求的完整地址替换
            val url = request.url.buildString()
            val redact = { text: String ->
                CredentialRedactor.redactText(text.replace(url, CredentialRedactor.redactUrl(url)))
            }
            val original = e.stackTraceToString()
            if (redact(original) == original) throw e
            throw IOException(redact(e.message.orEmpty())).apply { stackTrace = e.stackTrace }
        }
    }
}

private fun isCancelNotification(body: Any): Boolean {
    val text = (body as? TextContent)?.text ?: return false
    // 工具参数里也可能出现这个方法名，先粗筛再解析，普通请求不用多解析一遍
    if (CANCELLED_METHOD !in text) return false
    return (McpJson.decodeFromString<JSONRPCMessage>(text) as? JSONRPCNotification)?.method == CANCELLED_METHOD
}
