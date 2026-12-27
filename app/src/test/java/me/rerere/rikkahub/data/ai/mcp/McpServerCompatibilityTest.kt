package me.rerere.rikkahub.data.ai.mcp

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.mcpStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

// SDK 断流后 1 秒重开 GET，观察时间要盖过它；误当成断线时 50 毫秒就会重连
private const val OBSERVE_MILLIS = 2_500L

/** 服务器各种合规与不合规的应答都要有稳定结果：连上且只握手一次，或明确报错 */
class McpServerCompatibilityTest : McpHttpTestBase() {
    private suspend fun setUp(configs: List<McpServerConfig>) = setUp(
        servers = configs,
        transportFactory = HttpMcpTransportFactory(httpClient, cancelNotificationTimeout = 1.seconds),
        policy = McpConnectionPolicy(
            connectTimeout = 20.seconds,
            authProbeTimeout = 1.seconds,
            reconnectDelay = { 50.milliseconds },
        ),
    )

    /** 每种应答各起一台服务器，同时连接并观察 */
    private suspend fun assertStable(method: String, replies: List<RawReply>, isExpected: (McpStatus) -> Boolean) {
        val servers = replies.map { ScriptedMcpServer(replies = mapOf(method to it)) { false }.track() }
        val configs = servers.map { streamable(it.url) }
        setUp(configs)

        configs.map { appScope.launch { registry.addClient(it) } }.joinAll()
        delay(OBSERVE_MILLIS)

        servers.forEachIndexed { index, server ->
            val case = "$method -> ${replies[index].status} ${replies[index].body}"
            val status = status(configs[index].id)
            assertTrue("$case: $status", isExpected(status))
            assertEquals(case, 1, server.received.count { it == "initialize" })
        }
    }

    @Test
    fun `any rejection of the protocol probe falls back to one handshake`() = runBlocking {
        val statuses = listOf("400 Bad Request", "404 Not Found", "405 Method Not Allowed", "500 Internal Server Error")
        val bodies = listOf(
            "",
            "not json",
            """{"jsonrpc":"2.0","error":{"code":-32000,"message":"Bad Request: Server not initialized"},"id":null}""",
        )
        assertStable(
            "server/discover",
            statuses.flatMap { status -> bodies.map { RawReply(status, it) } } + listOf(
                RawReply("200 OK", "not json"),
                RawReply("200 OK", "<html></html>", contentType = "text/html"),
                RawReply("200 OK", contentType = null),
            ),
        ) { it == McpStatus.Connected }
    }

    @Test
    fun `notifications may be answered with any success status`() = runBlocking {
        assertStable(
            "notifications/initialized",
            listOf(
                RawReply("200 OK"),
                RawReply("200 OK", contentType = null),
                RawReply("202 Accepted", contentType = null),
                RawReply("204 No Content", contentType = null, contentLength = null),
            ),
        ) { it == McpStatus.Connected }
    }

    @Test
    fun `rejected initialized notification is a clear error`() = runBlocking {
        assertStable("notifications/initialized", listOf(RawReply("400 Bad Request", "nope"))) {
            it is McpStatus.Error && "nope" in it.message
        }
    }

    @Test
    fun `missing or short lived event stream does not disturb the connection`() = runBlocking {
        fun eventStream(body: String, contentLength: Int?) =
            RawReply("200 OK", body, contentType = "text/event-stream", contentLength = contentLength, thenClose = true)
        assertStable(
            "GET",
            listOf(
                RawReply("405 Method Not Allowed"),
                RawReply("404 Not Found"),
                RawReply("500 Internal Server Error"),
                eventStream("", contentLength = null),
                // 声明的长度没发完就断开
                eventStream(": hi\n\n", contentLength = 100),
                eventStream("data: not json\n\n", contentLength = null),
            ),
        ) { it == McpStatus.Connected }
    }

    @Test
    fun `sse connection dropped by the server is rebuilt once`() = runBlocking {
        val server = ScriptedMcpServer(sse = true) { false }.track()
        val config = sse(server.url)
        setUp(listOf(config))
        registry.addClient(config)
        assertEquals(McpStatus.Connected, status(config.id))

        server.dropConnections()

        awaitStatus(config.id) { it is McpStatus.Reconnecting }
        awaitStatus(config.id) { it == McpStatus.Connected }
        delay(500)
        assertEquals(McpStatus.Connected, status(config.id))
        assertEquals(2, server.received.count { it == "initialize" })
    }

    @Test
    fun `sse connection dropped during the handshake is a clear error`() = runBlocking {
        // 收下 tools/list 但不在事件流里给结果
        val server = ScriptedMcpServer(sse = true, replies = mapOf("tools/list" to RawReply("202 Accepted"))) { false }
            .track()
        val config = sse(server.url)
        setUp(listOf(config))

        val connecting = appScope.launch { registry.addClient(config) }
        withTimeout(10_000) { while ("tools/list" !in server.received) delay(10) }
        server.dropConnections()

        withTimeout(10_000) { connecting.join() }
        delay(500)
        val status = status(config.id)
        assertTrue("$status", status is McpStatus.Error)
        assertEquals(1, server.received.count { it == "initialize" })
    }

    @Test
    fun `lost session is rebuilt after a tool call is rejected`() = runBlocking {
        val server = ScriptedMcpServer(
            replies = mapOf("tools/call" to RawReply("404 Not Found", "Session not found")),
        ) { false }.track()
        val config = streamable(server.url)
        setUp(listOf(config))
        registry.addClient(config)

        val result = runCatching { registry.callTool(config.id, "echo", buildJsonObject { }) }

        assertTrue("$result", result.isFailure)
        awaitStatus(config.id) { it is McpStatus.Reconnecting }
        awaitStatus(config.id) { it == McpStatus.Connected }
        assertEquals(2, server.received.count { it == "initialize" })
    }

    @Test
    fun `stateful server built with the official sdk stays connected`() = runBlocking {
        val sessions = AtomicInteger()
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            mcpStreamableHttp {
                sessions.incrementAndGet()
                Server(
                    Implementation(name = "official", version = "1"),
                    ServerOptions(ServerCapabilities(tools = ServerCapabilities.Tools())),
                ).apply {
                    addTool(name = "echo", description = "echo") { CallToolResult(listOf(TextContent("pong"))) }
                }
            }
        }
        server.startSuspend(wait = false)
        try {
            val config = streamable("http://127.0.0.1:${server.engine.resolvedConnectors().single().port}/mcp")
            setUp(listOf(config))
            registry.addClient(config)
            val created = sessions.get()

            delay(OBSERVE_MILLIS)

            assertEquals(McpStatus.Connected, status(config.id))
            assertEquals(created, sessions.get())
            val result = registry.callTool(config.id, "echo", buildJsonObject { })
            assertEquals("pong", (result.content.single() as TextContent).text)
        } finally {
            server.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 1_000)
        }
    }
}
