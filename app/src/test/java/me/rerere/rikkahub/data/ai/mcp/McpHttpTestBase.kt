package me.rerere.rikkahub.data.ai.mcp

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.sse.SSE
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import org.junit.After
import java.util.concurrent.TimeUnit

/** 用真实的 HTTP 传输连接本地服务器 */
abstract class McpHttpTestBase : McpTestBase() {
    protected val httpClient = createHttpClient(readTimeoutSeconds = 60)

    protected fun createHttpClient(readTimeoutSeconds: Long) = HttpClient(OkHttp) {
        engine { preconfigured = OkHttpClient.Builder().readTimeout(readTimeoutSeconds, TimeUnit.SECONDS).build() }
        install(SSE)
    }
    private val servers = mutableListOf<ScriptedMcpServer>()

    @After
    fun closeConnections() {
        servers.forEach { it.close() }
        httpClient.close()
    }

    // 服务器公布了受保护资源元数据：任何触发授权探测的失败都会变成需要授权
    override fun oauthServer(chain: Interceptor.Chain): Response =
        jsonResponse(chain, code = 200, body = """{"authorization_servers":["http://auth.test"]}""")

    internal fun ScriptedMcpServer.track() = also { servers += it }

    internal fun McpServerConfig.withHeader(name: String, value: String) =
        clone(commonOptions = commonOptions.copy(headers = listOf(name to value)))

    // 手填了 Authorization 就不做授权探测，失败直接是 Error
    internal fun streamable(url: String) = McpServerConfig.StreamableHTTPServer(
        commonOptions = McpCommonOptions(name = "demo"),
        url = url,
    ).withHeader("Authorization", "Bearer manual")

    internal fun sse(url: String) = McpServerConfig.SseTransportServer(
        commonOptions = McpCommonOptions(name = "demo"),
        url = url,
    ).withHeader("Authorization", "Bearer manual")
}
