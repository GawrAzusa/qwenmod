package me.rerere.rikkahub.data.ai.mcp

import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import okhttp3.Interceptor
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * 连接与同步归会话所有：调用方取消只停止等待，操作照常结束并写下真实状态；
 * 操作内的任何异常都按失败处理，且有总时限
 */
class McpSessionRegistryTest : McpTestBase() {
    private val config = server("demo")
    private val transports = FakeTransports()

    // 授权探测：一直不回应，直到请求被取消
    private val probeArrived = CountDownLatch(1)

    // 放行后探测得到受保护资源元数据，即判为需要授权
    private val probeRelease = CountDownLatch(1)

    // 令牌刷新：按到达顺序取应答方式，没有排上的一律回 500
    private val tokenReplies = ConcurrentLinkedQueue<TokenReply>()

    private val expiredToken = McpOAuthState(
        enabled = true,
        clientId = "client",
        tokenEndpoint = "http://auth.test/token",
        accessToken = "old",
        refreshToken = "refresh",
        expiresAt = 1L,
    )

    private fun FakeTransports.add(mode: FakeTransport.Mode) = add(mode, config)

    private suspend fun setUp(
        servers: List<McpServerConfig> = listOf(config),
        connectTimeout: Duration = 10.seconds,
        reconnectDelay: Duration = 50.milliseconds,
        authProbeTimeout: Duration = 300.milliseconds,
        tokenRefreshTimeout: Duration = 10.seconds,
    ) = setUp(
        servers = servers,
        transportFactory = transports,
        policy = McpConnectionPolicy(
            connectTimeout = connectTimeout,
            authProbeTimeout = authProbeTimeout,
            reconnectDelay = { reconnectDelay },
        ),
        tokenRefreshTimeout = tokenRefreshTimeout,
    )

    override fun oauthServer(chain: Interceptor.Chain): Response {
        if (chain.request().url.encodedPath != "/token") {
            probeArrived.countDown()
            waitUntilCanceled(chain, probeRelease)
            return jsonResponse(chain, code = 200, body = """{"authorization_servers":["http://auth.test"]}""")
        }
        when (val reply = tokenReplies.poll()) {
            is TokenReply.Hold -> {
                reply.arrived.countDown()
                waitUntilCanceled(chain, reply.release)
                reply.body?.let { return jsonResponse(chain, code = 200, body = it) }
            }

            TokenReply.Pass, null -> Unit
        }
        return jsonResponse(chain, code = 500, body = "{}")
    }

    private suspend fun status(): McpStatus = status(config.id)

    private suspend fun awaitStatus(predicate: (McpStatus) -> Boolean): McpStatus = awaitStatus(config.id, predicate)

    private suspend fun changeUrl(url: String) = store.update { settings ->
        settings.copy(mcpServers = settings.mcpServers.map { config.copy(url = url) })
    }

    @Test
    fun `connect finishes and becomes connected after the caller is cancelled`() = runBlocking {
        setUp()
        val transport = transports.add(FakeTransport.Mode.GATE)
        val caller = launch(Dispatchers.IO) { registry.addClient(config) }
        withTimeout(10_000) { transport.started.await() }

        caller.cancelAndJoin()
        transport.gate.complete(Unit)

        awaitStatus { it == McpStatus.Connected }
        assertNotNull(registry.getClient(config.id))
        assertFalse(transport.closed)
    }

    @Test
    fun `cancellation thrown inside the sdk while connecting is a failure`() = runBlocking {
        setUp()
        val transport = transports.add(FakeTransport.Mode.CANCEL)

        registry.addClient(config)

        assertTrue(status() is McpStatus.Error)
        assertTrue(transport.closed)
    }

    @Test
    fun `cancellation inside the sdk during sync fails that server and sync goes on`() = runBlocking {
        val other = server("other")
        setUp(servers = listOf(config, other))
        val broken = transports.add(FakeTransport.Mode.OK)
        registry.addClient(config)
        val healthy = transports.add(FakeTransport.Mode.OK, other)
        registry.addClient(other)
        broken.cancelToolsList = true

        registry.syncAll()

        assertTrue(status() is McpStatus.Error)
        assertEquals(McpStatus.Connected, status(other.id))
        assertEquals(2, healthy.toolsListCount.value)
    }

    @Test
    fun `connect that exceeds the time limit fails and releases the session`() = runBlocking {
        setUp(connectTimeout = 300.milliseconds)
        val hanging = transports.add(FakeTransport.Mode.HANG)

        registry.addClient(config)

        val status = status()
        assertTrue("$status", status is McpStatus.Error && status.message.startsWith("连接超时"))
        assertFalse("$status", status.toString().contains("AppScope"))
        assertTrue(hanging.closed)
        transports.add(FakeTransport.Mode.OK)
        registry.addClient(config)
        assertEquals(McpStatus.Connected, status())
    }

    @Test
    fun `tool call after a disconnect rebuilds once`() = runBlocking {
        setUp(reconnectDelay = 300.milliseconds)
        val first = transports.add(FakeTransport.Mode.OK)
        registry.addClient(config)

        first.drop()
        awaitStatus { it is McpStatus.Reconnecting }
        transports.add(FakeTransport.Mode.OK)
        registry.callTool(config.id, "echo", buildJsonObject { })
        delay(800)

        assertEquals(McpStatus.Connected, status())
        assertEquals(2, transports.issued.size)
    }

    @Test
    fun `add client queued behind a successful reconnect does not rebuild`() = runBlocking {
        setUp()
        val first = transports.add(FakeTransport.Mode.OK)
        registry.addClient(config)
        val second = transports.add(FakeTransport.Mode.GATE)

        first.drop()
        withTimeout(10_000) { second.started.await() }
        val queued = launch(Dispatchers.IO) { registry.addClient(config) }
        second.gate.complete(Unit)
        queued.join()

        assertEquals(McpStatus.Connected, status())
        assertEquals(2, transports.issued.size)
        assertFalse(second.closed)
    }

    @Test
    fun `caller cancelled while the connection refreshes its token does not leave the status stuck`() =
        runBlocking {
            val oauthConfig = config.copy(commonOptions = config.commonOptions.copy(oauth = expiredToken))
            setUp(servers = listOf(oauthConfig), reconnectDelay = 10.seconds)
            val first = transports.add(FakeTransport.Mode.OK)
            registry.addClient(oauthConfig)
            first.drop()
            awaitStatus { it is McpStatus.Reconnecting }

            // 第一次刷新是工具调用自己的，第二次是连接操作里的，让它停住
            val held = TokenReply.Hold()
            tokenReplies += TokenReply.Pass
            tokenReplies += held
            transports.add(FakeTransport.Mode.OK)
            val caller = launch(Dispatchers.IO) {
                registry.callTool(oauthConfig.id, "echo", buildJsonObject { })
            }
            assertTrue(held.arrived.await(10, TimeUnit.SECONDS))
            caller.cancelAndJoin()
            held.release.countDown()

            awaitStatus { it == McpStatus.Connected }
            assertEquals(2, transports.issued.size)
        }

    @Test
    fun `removing a session closes the connection in progress and leaves no status`() = runBlocking {
        setUp()
        val transport = transports.add(FakeTransport.Mode.GATE)
        val caller = launch(Dispatchers.IO) { registry.addClient(config) }
        withTimeout(10_000) { transport.started.await() }

        registry.reconcile(emptyList())
        transport.gate.complete(Unit)
        caller.join()

        assertTrue(transport.closed)
        assertFalse(statusStore.status.value.containsKey(config.id))
        assertNull(registry.getClient(config.id))
    }

    @Test
    fun `failed connect keeps the status written by cancelling authorization`() = runBlocking {
        setUp()
        transports.add(FakeTransport.Mode.FAIL)
        val caller = launch(Dispatchers.IO) { registry.addClient(config) }
        assertTrue(probeArrived.await(10, TimeUnit.SECONDS))

        coordinator.cancelAuthorization(config.id)
        caller.join()

        assertEquals(McpStatus.NeedsAuthorization, status())
    }

    @Test
    fun `connection closed before it is adopted is a failure`() = runBlocking {
        setUp()
        val transport = transports.add(FakeTransport.Mode.OK)
        transport.tools = listOf(Tool(name = "echo", inputSchema = ToolSchema()))
        // 工具列表已经拿到，正在写入工具目录时服务器断开
        val releaseTools = CompletableDeferred<Unit>()
        transport.toolsListGate = releaseTools
        val caller = launch(Dispatchers.IO) { registry.addClient(config) }
        withTimeout(10_000) { transport.toolsListCount.first { it == 1 } }

        transport.drop()
        releaseTools.complete(Unit)
        caller.join()

        val status = status()
        assertTrue("$status", status is McpStatus.Error)
        assertNull(registry.getClient(config.id))
    }

    @Test
    fun `disconnect after the connection is adopted reconnects`() = runBlocking {
        setUp()
        val first = transports.add(FakeTransport.Mode.OK)
        registry.addClient(config)
        transports.add(FakeTransport.Mode.OK)

        first.drop()

        awaitStatus { it is McpStatus.Reconnecting }
        awaitStatus { it == McpStatus.Connected }
        assertEquals(2, transports.issued.size)
    }

    @Test
    fun `token refreshed by a cancelled tool call is kept`() = runBlocking {
        val oauthConfig = config.copy(commonOptions = config.commonOptions.copy(oauth = expiredToken))
        setUp(servers = listOf(oauthConfig))
        transports.add(FakeTransport.Mode.OK)
        registry.addClient(oauthConfig)
        val held = TokenReply.Hold("""{"access_token":"new","refresh_token":"rotated"}""")
        tokenReplies += held

        val caller = launch(Dispatchers.IO) { registry.callTool(config.id, "echo", buildJsonObject { }) }
        assertTrue(held.arrived.await(10, TimeUnit.SECONDS))
        caller.cancelAndJoin()
        held.release.countDown()

        val saved = withTimeout(10_000) {
            store.settingsFlow.mapNotNull {
                it.mcpServers.single().commonOptions.oauth
            }.first { it.accessToken == "new" }
        }
        assertEquals("rotated", saved.refreshToken)
    }

    @Test
    fun `silent token endpoint does not block calls made after stopping the first one`() = runBlocking {
        val oauthConfig = config.copy(commonOptions = config.commonOptions.copy(oauth = expiredToken))
        setUp(servers = listOf(oauthConfig), tokenRefreshTimeout = 1.seconds)
        transports.add(FakeTransport.Mode.OK)
        registry.addClient(oauthConfig)
        // 一直不放行：只有第一次刷新不回应
        val silent = TokenReply.Hold()
        tokenReplies += silent
        val caller = launch(Dispatchers.IO) { registry.callTool(config.id, "echo", buildJsonObject { }) }
        assertTrue(silent.arrived.await(10, TimeUnit.SECONDS))
        caller.cancelAndJoin()

        tokenReplies += TokenReply.Hold("""{"access_token":"new"}""").apply { release.countDown() }
        transports.add(FakeTransport.Mode.OK)
        withTimeout(8_000) { registry.callTool(config.id, "echo", buildJsonObject { }) }

        assertEquals("new", store.settingsFlow.value.mcpServers.single().commonOptions.oauth?.accessToken)
        assertEquals(McpStatus.Connected, status())
    }

    @Test
    fun `refresh timeout counts as a failed refresh and not as cancellation`() = runBlocking {
        val oauthConfig = config.copy(commonOptions = config.commonOptions.copy(oauth = expiredToken))
        setUp(servers = listOf(oauthConfig), tokenRefreshTimeout = 300.milliseconds)
        tokenReplies += TokenReply.Hold()

        val log = captureLog { assertEquals(oauthConfig, coordinator.ensureFreshToken(oauthConfig)) }

        assertTrue(log, "Token refresh failed" in log)
    }

    @Test
    fun `malformed refresh response does not reach the log`() = runBlocking {
        val oauthConfig = config.copy(commonOptions = config.commonOptions.copy(oauth = expiredToken))
        setUp(servers = listOf(oauthConfig))
        tokenReplies +=
            TokenReply.Hold("""{"access_token":"SECRET-AT","expires_in":3599.5,"refresh_token":"SECRET-RT"}""")
                .apply { release.countDown() }

        val log = captureLog { coordinator.ensureFreshToken(oauthConfig) }

        assertTrue(log, "Token refresh failed" in log)
        assertFalse(log, "SECRET" in log)
    }

    @Test
    fun `failure of a replaced client does not change the status of the new connection`() = runBlocking {
        setUp(authProbeTimeout = 10.seconds)
        val first = transports.add(FakeTransport.Mode.OK)
        registry.addClient(config)
        transports.add(FakeTransport.Mode.OK)
        first.rejectToolCall = true
        val caller = launch(Dispatchers.IO) {
            runCatching { registry.callTool(config.id, "echo", buildJsonObject { }) }
        }
        assertTrue(probeArrived.await(10, TimeUnit.SECONDS))

        first.drop()
        awaitStatus { it is McpStatus.Reconnecting }
        awaitStatus { it == McpStatus.Connected }
        probeRelease.countDown()
        caller.join()

        assertEquals(McpStatus.Connected, status())
    }

    @Test
    fun `reconnect stops after the attempt limit`() = runBlocking {
        setUp(reconnectDelay = 10.milliseconds)
        val first = transports.add(FakeTransport.Mode.OK)
        registry.addClient(config)
        repeat(5) { transports.add(FakeTransport.Mode.FAIL) }

        first.drop()
        val final = awaitStatus { it is McpStatus.Error && it.message.contains("最大重连次数") }

        assertTrue(final is McpStatus.Error)
        delay(200)
        assertEquals(6, transports.issued.size)
        assertNull(registry.getClient(config.id))
    }

    @Test
    fun `cancellation inside the sdk during a tool call reaches the caller as an error`() = runBlocking {
        setUp()
        val transport = transports.add(FakeTransport.Mode.OK)
        registry.addClient(config)
        transport.cancelToolCall = true

        val error = runCatching { registry.callTool(config.id, "echo", buildJsonObject { }) }.exceptionOrNull()

        assertNotNull(error)
        assertFalse("$error", error is CancellationException)
    }

    @Test
    fun `servers that do not answer do not hold up syncing the others`() = runBlocking {
        val servers = List(3) { server("server$it") }
        setUp(servers = servers)
        val fakes = servers.map { transports.add(FakeTransport.Mode.OK, it) }
        servers.forEach { registry.addClient(it) }
        // 两台不回应：逐台同步时第二台根本等不到请求，与遍历顺序无关
        val release = CompletableDeferred<Unit>()
        fakes.take(2).forEach { it.toolsListGate = release }

        val caller = launch(Dispatchers.IO) { registry.syncAll() }

        withTimeout(10_000) { fakes.forEach { fake -> fake.toolsListCount.first { it == 2 } } }
        awaitStatus(servers[2].id) { it == McpStatus.Connected }
        assertEquals(McpStatus.Connecting, status(servers[0].id))
        assertEquals(McpStatus.Connecting, status(servers[1].id))

        caller.cancelAndJoin()
        release.complete(Unit)
        servers.forEach { server -> awaitStatus(server.id) { it == McpStatus.Connected } }
    }

    @Test
    fun `parameters changed while connecting end up connected with the new ones`() = runBlocking {
        setUp()
        val outdated = transports.add(FakeTransport.Mode.GATE)
        transports.add(FakeTransport.Mode.OK)
        val caller = launch(Dispatchers.IO) { registry.addClient(config) }
        withTimeout(10_000) { outdated.started.await() }

        // 没有接配置流，只能靠会话自己发现变化
        changeUrl("http://mcp.test/moved")
        outdated.gate.complete(Unit)
        caller.join()

        assertEquals(McpStatus.Connected, status())
        assertTrue(outdated.closed)
        assertEquals(listOf(config.url, "http://mcp.test/moved"), transports.issued.map { it.config.serverUrl })
    }

    /** 工具列表已拿到、正在写入工具目录前改地址，并等配置变更处理完；[act] 是触发同步的操作 */
    private suspend fun changeUrlWhileSavingTools(first: FakeTransport, act: suspend () -> Unit) {
        first.tools = listOf(Tool(name = "old", inputSchema = ToolSchema()))
        val targetListCall = first.toolsListCount.value + 1
        val releaseTools = CompletableDeferred<Unit>()
        first.toolsListGate = releaseTools
        val changer = appScope.launch(Dispatchers.IO) {
            withTimeout(10_000) { first.toolsListCount.first { it == targetListCall } }
            changeUrl("http://mcp.test/moved")
            registry.reconcile(store.settingsFlow.value.mcpServers)
            // 让配置变化触发的建连先排到会话锁上，再放行工具列表应答
            delay(200)
            releaseTools.complete(Unit)
        }

        act()
        changer.join()

        withTimeout(10_000) { while (transports.issued.size < 2) delay(10) }
        awaitStatus { it == McpStatus.Connected }
        assertEquals("http://mcp.test/moved", transports.issued.last().config.serverUrl)
        assertTrue(first.closed)
        delay(200)
        assertEquals(2, transports.issued.size)
    }

    @Test
    fun `parameters changed while saving the tools of a new connection take effect`() = runBlocking {
        setUp()
        val first = transports.add(FakeTransport.Mode.OK)
        transports.add(FakeTransport.Mode.OK)

        changeUrlWhileSavingTools(first) { registry.addClient(config) }
    }

    @Test
    fun `parameters changed while saving synced tools take effect`() = runBlocking {
        setUp()
        val first = transports.add(FakeTransport.Mode.OK)
        registry.addClient(config)
        transports.add(FakeTransport.Mode.OK)

        changeUrlWhileSavingTools(first) { registry.syncAll() }
    }

    @Test
    fun `tools of the old address are not stored for the new one`() = runBlocking {
        setUp()
        val first = transports.add(FakeTransport.Mode.OK)
        first.tools = listOf(Tool(name = "old", inputSchema = ToolSchema()))
        val release = CompletableDeferred<Unit>()
        first.toolsListGate = release
        transports.add(FakeTransport.Mode.FAIL)
        val caller = launch(Dispatchers.IO) { registry.addClient(config) }
        withTimeout(10_000) { first.toolsListCount.first { it == 1 } }

        changeUrl("http://mcp.test/moved")
        release.complete(Unit)
        caller.join()

        assertTrue(status() is McpStatus.Error)
        assertTrue(store.settingsFlow.value.mcpServers.single().commonOptions.tools.isEmpty())
    }

    @Test
    fun `needing authorization stops the pending reconnect`() = runBlocking {
        setUp(reconnectDelay = 500.milliseconds)
        val first = transports.add(FakeTransport.Mode.OK)
        registry.addClient(config)
        first.drop()
        awaitStatus { it is McpStatus.Reconnecting }
        probeRelease.countDown()
        transports.add(FakeTransport.Mode.FAIL)

        runCatching { registry.callTool(config.id, "echo", buildJsonObject { }) }
        assertEquals(McpStatus.NeedsAuthorization, status())
        delay(1_000)

        assertEquals(McpStatus.NeedsAuthorization, status())
        assertEquals(2, transports.issued.size)
    }

    @Test
    fun `refresh finishing after a new authorization does not replace its token`() = runBlocking {
        val oauthConfig = config.copy(commonOptions = config.commonOptions.copy(oauth = expiredToken))
        setUp(servers = listOf(oauthConfig))
        val held = TokenReply.Hold("""{"access_token":"refreshed"}""")
        tokenReplies += held
        val refreshing = async(Dispatchers.IO) { coordinator.ensureFreshToken(oauthConfig) }
        assertTrue(held.arrived.await(10, TimeUnit.SECONDS))

        val authorized = config.copy(
            commonOptions = config.commonOptions.copy(
                oauth = McpOAuthState(enabled = true, accessToken = "authorized")
            ),
        )
        store.update { it.copy(mcpServers = listOf(authorized)) }
        held.release.countDown()

        assertEquals("authorized", refreshing.await().commonOptions.oauth?.accessToken)
        assertEquals("authorized", store.settingsFlow.value.mcpServers.single().commonOptions.oauth?.accessToken)
    }

    @Test
    fun `sync notices changed parameters and reconnects`() = runBlocking {
        setUp()
        transports.add(FakeTransport.Mode.OK)
        registry.addClient(config)
        transports.add(FakeTransport.Mode.OK)

        changeUrl("http://mcp.test/moved")
        registry.syncAll()

        assertEquals(McpStatus.Connected, status())
        assertEquals("http://mcp.test/moved", transports.issued.last().config.serverUrl)
        assertEquals(2, transports.issued.size)
    }

    @Test
    fun `old connection is closed before the replacement is opened`() = runBlocking {
        setUp()
        transports.add(FakeTransport.Mode.OK)
        registry.addClient(config)
        transports.add(FakeTransport.Mode.OK)

        changeUrl("http://mcp.test/moved")
        registry.addClient(config)

        assertEquals(McpStatus.Connected, status())
        assertEquals(listOf(true, true), transports.issued.map { it.previousClosed })
    }
}

private sealed interface TokenReply {
    data object Pass : TokenReply
    class Hold(val body: String? = null) : TokenReply {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
    }
}
