package me.rerere.rikkahub.data.ai.mcp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private const val CANCELLED = "notifications/cancelled"

// 远小于读超时：任何一处退回去等读超时，都会先撞上它
private const val PROMPT_MILLIS = 10_000L

/** 用真实的传输连接本地 socket 服务器：服务器收下请求却不回应时，各操作仍按自己的时限结束 */
class McpUnresponsiveServerTest : McpHttpTestBase() {
    private suspend fun setUp(config: McpServerConfig, connectTimeout: Duration = 20.seconds) = setUp(
        servers = listOf(config),
        transportFactory = HttpMcpTransportFactory(httpClient, cancelNotificationTimeout = 1.seconds),
        policy = McpConnectionPolicy(connectTimeout = connectTimeout, authProbeTimeout = 2.seconds),
    )

    private suspend fun assertConnectFailsInTime(config: McpServerConfig) {
        setUp(config, connectTimeout = 2.seconds)

        withTimeout(PROMPT_MILLIS) {
            registry.addClient(config)
            val status = status(config.id)
            assertTrue("$status", status is McpStatus.Error && status.message.startsWith("连接超时"))
            // 锁已释放，后续操作能继续
            registry.removeClient(config)
        }
    }

    @Test
    fun `connecting to a silent streamable http server fails in time`() = runBlocking {
        val server = ScriptedMcpServer { true }.track()
        assertConnectFailsInTime(streamable(server.url))
        // 确实走到了取消通知：它也没有得到回应
        assertEquals(listOf("server/discover", CANCELLED), server.received.toList())
    }

    @Test
    fun `connecting to a silent sse server fails in time`() = runBlocking {
        val server = ScriptedMcpServer(sse = true) { true }.track()
        assertConnectFailsInTime(sse(server.url))
    }

    private suspend fun assertCancelledCallReturnsPromptly(config: McpServerConfig, server: ScriptedMcpServer) {
        setUp(config)
        registry.addClient(config)
        assertEquals(McpStatus.Connected, status(config.id))

        val call = CompletableDeferred<Unit>()
        withTimeout(PROMPT_MILLIS) {
            val caller = appScope.launch(Dispatchers.IO) {
                call.complete(Unit)
                registry.callTool(config.id, "slow", buildJsonObject { })
            }
            call.await()
            while ("tools/call" !in server.received) delay(10)
            caller.cancelAndJoin()
        }

        assertTrue(CANCELLED in server.received)
        // 通知没送达不算断线，连接继续可用
        delay(200)
        assertEquals(McpStatus.Connected, status(config.id))
        withTimeout(PROMPT_MILLIS) { registry.syncAll() }
        assertEquals(1, server.received.count { it == "initialize" })
        withTimeout(PROMPT_MILLIS) { registry.removeClient(config) }
    }

    @Test
    fun `cancelled tool call returns promptly over streamable http`() = runBlocking {
        // GET 也不回应：关闭客户端时要能放弃还没建立的事件流
        val server = ScriptedMcpServer { it in setOf("tools/call", CANCELLED, "GET") }.track()
        assertCancelledCallReturnsPromptly(streamable(server.url), server)
    }

    @Test
    fun `cancelled tool call returns promptly over sse`() = runBlocking {
        val server = ScriptedMcpServer(sse = true) { it in setOf("tools/call", CANCELLED) }.track()
        assertCancelledCallReturnsPromptly(sse(server.url), server)
    }

    @Test
    fun `the limit applies only to the cancel notification`() = runBlocking {
        // 应答比通知时限慢，参数里还带着同名字段
        val server = ScriptedMcpServer(replyDelayMillis = { if (it == "tools/call") 2_000 else 0 }) { false }.track()
        val config = streamable(server.url)
        setUp(config)

        val result = registry.callTool(
            config.id.also { registry.addClient(config) },
            "slow",
            buildJsonObject { putJsonObject("nested") { put("method", CANCELLED) } },
        )

        assertTrue(result.content.isEmpty())
        assertFalse(CANCELLED in server.received)
    }

    @Test
    fun `illegal header value is reported as an error without the value`() = runBlocking {
        val server = ScriptedMcpServer { false }.track()
        val stderr = System.err
        val log = ByteArrayOutputStream()
        System.setErr(PrintStream(log, true, "UTF-8"))
        try {
            listOf("X-Api-Key" to "sk-secret密钥", "Authorization" to "Bearer sk-secret\nmore").forEach { (name, value) ->
                listOf(streamable(server.url), sse(server.url)).forEach { base ->
                    val config = base.withHeader(name, value)
                    setUp(config)

                    registry.addClient(config)

                    val status = status(config.id)
                    assertTrue("$status", status is McpStatus.Error && status.message.contains(name))
                    assertFalse(status.toString().contains("sk-secret"))
                }
            }
        } finally {
            System.setErr(stderr)
        }

        val logged = log.toString("UTF-8")
        assertTrue(logged, logged.contains("X-Api-Key"))
        assertFalse(logged.contains("sk-secret"))
        assertTrue(server.received.isEmpty())
    }

    @Test
    fun `key in the address does not reach the log when the server times out`() = runBlocking {
        val impatientClient = createHttpClient(readTimeoutSeconds = 1)
        // 不发响应头，或发了响应头之后不发正文
        val emptyStream = RawReply("200 OK", contentType = "text/event-stream", contentLength = null)
        val missingBody = RawReply("200 OK", contentLength = 100)
        val key = "?api_key=sk-secret"
        val configs = listOf(
            streamable(ScriptedMcpServer { true }.track().url + key),
            streamable(ScriptedMcpServer(replies = mapOf("initialize" to emptyStream)) { false }.track().url + key),
            streamable(ScriptedMcpServer(replies = mapOf("initialize" to missingBody)) { false }.track().url + key),
            // 密钥前面有未编码的空格和引号
            streamable(ScriptedMcpServer { true }.track().url + "?user=a b&q='c'&api_key=sk-secret"),
            sse(ScriptedMcpServer(sse = true) { true }.track().url + "?user=a b&api_key=sk-secret"),
            sse(ScriptedMcpServer(sse = true) { true }.track().url + key),
            sse(ScriptedMcpServer(sse = true) { it == "initialize" }.track().url + key),
            sse(ScriptedMcpServer(sse = true, replies = mapOf("GET" to emptyStream)) { false }.track().url + key),
        )
        setUp(
            servers = configs,
            transportFactory = HttpMcpTransportFactory(impatientClient, cancelNotificationTimeout = 1.seconds),
            policy = McpConnectionPolicy(connectTimeout = 20.seconds, authProbeTimeout = 1.seconds),
        )

        configs.forEach { config ->
            val log = captureLog { registry.addClient(config) }

            val status = status(config.id)
            assertTrue("$status", status is McpStatus.Error)
            assertFalse(log, "sk-secret" in log)
            assertFalse("$status", "sk-secret" in "$status")
            // 换掉的只是地址里的密钥，超时原因仍能从日志看出来。
            // 最后一种除外：SDK 等 endpoint 时断流只报取消，原因是否进日志不确定
            if (config != configs.last()) assertTrue(log, "timeout" in log)
        }
        impatientClient.close()
    }

    @Test
    fun `key in a malformed address does not reach the log`() = runBlocking {
        val urls = listOf(
            "http://127.0.0.1:port/mcp?api_key=sk-secret",
            "http://127.0.0.1:1 /mcp?api_key=sk-secret",
            "127.0.0.1:1/mcp?api_key=sk-secret",
            "http://127.0.0.1:1/mcp?api_key=sk-secret%",
            "http://user:sk-secret%zz@127.0.0.1:1/mcp",
        )
        urls.flatMap { listOf(streamable(it), sse(it)) }.forEach { config ->
            setUp(config)

            val log = captureLog { registry.addClient(config) }

            val status = status(config.id)
            assertTrue("$status", status is McpStatus.Error && "Invalid server URL" in status.message)
            assertFalse("$status", "sk-secret" in "$status")
            assertFalse(log, "sk-secret" in log)
        }
    }
}
