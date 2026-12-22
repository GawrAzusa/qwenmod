package me.rerere.rikkahub.data.ai.mcp

import android.content.Context
import android.content.ContextWrapper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.oauth.OAuthHttpClient
import me.rerere.oauth.OAuthLoopbackCallbackServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds

/**
 * 授权流程停在任一阶段时取消，状态都停在需要授权，迟到的结果不能改写它，之后可以重新授权；
 * 授权成功后由授权流程发起连接，状态不会停在授权中
 */
class McpAuthorizationTest : McpTestBase() {
    private enum class Stage { PROBE, RESOURCE_METADATA, SERVER_METADATA, REGISTRATION, CALLBACK, TOKEN }

    private val callbackPort = ServerSocket(0).use { it.localPort }
    private val config = server("demo")
    private val authorizedConfig = config.copy(
        commonOptions = config.commonOptions.copy(oauth = McpOAuthState(enabled = true, accessToken = "granted")),
    )
    private val transports = FakeTransports()
    private val context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    @Volatile
    private var heldStage: Stage? = null

    // 停住的阶段在取消后才失败，模拟迟到的结果
    @Volatile
    private var lateFailure: CountDownLatch? = null

    private lateinit var stageReached: CountDownLatch

    @Volatile
    private var tokenResponse = """{"access_token":"granted"}"""

    private fun hold(stage: Stage, failLate: Boolean = false) {
        heldStage = stage
        lateFailure = if (failLate) CountDownLatch(1) else null
        stageReached = CountDownLatch(1)
    }

    override fun oauthServer(chain: Interceptor.Chain): Response {
        val path = chain.request().url.encodedPath
        val (stage, body) = when {
            path == "/demo" -> Stage.PROBE to ""
            path.startsWith("/.well-known/oauth-protected-resource") ->
                Stage.RESOURCE_METADATA to """{"authorization_servers":["http://auth.test"]}"""

            path == "/.well-known/oauth-authorization-server" -> Stage.SERVER_METADATA to
                """{"authorization_endpoint":"http://auth.test/authorize","token_endpoint":"http://auth.test/token",
                "registration_endpoint":"http://auth.test/register"}"""

            path == "/register" -> Stage.REGISTRATION to """{"client_id":"client"}"""
            path == "/token" -> Stage.TOKEN to tokenResponse
            else -> error("unexpected request $path")
        }
        val response = jsonResponse(chain, code = 200, body = body)
        if (stage != heldStage) return response
        val late = lateFailure
        if (late == null) {
            stageReached.countDown()
            waitUntilCanceled(chain, CountDownLatch(1))
        }
        // 响应头已到、响应体卡住，且不理会取消
        return response.newBuilder().body(StalledSource(stageReached, late!!).buffer().asResponseBody()).build()
    }

    private class StalledSource(private val reached: CountDownLatch, private val release: CountDownLatch) : Source {
        override fun read(sink: Buffer, byteCount: Long): Long {
            reached.countDown()
            release.await()
            throw IOException("connection reset")
        }

        override fun timeout(): Timeout = Timeout.NONE
        override fun close() = Unit
    }

    private fun launchBrowser(url: String) {
        if (heldStage == Stage.CALLBACK) {
            stageReached.countDown()
            return
        }
        val state = url.toHttpUrl().queryParameter("state")
        thread(isDaemon = true) {
            val callback = "http://127.0.0.1:$callbackPort$MCP_OAUTH_CALLBACK_PATH?code=code&state=$state"
            OkHttpClient().newCall(Request.Builder().url(callback).build()).execute().close()
        }
    }

    private suspend fun setUpCoordinator(server: McpServerConfig = config) {
        val callbackServer = OAuthLoopbackCallbackServer(callbackPort, MCP_OAUTH_CALLBACK_PATH)
        coordinator = McpOAuthCoordinator(
            settingsStore = createStore(listOf(server)),
            appScope = appScope,
            oauthClient = OAuthHttpClient(oauthHttp),
            discoveryClient = McpOAuthDiscoveryClient(oauthHttp),
            // 不启动前台服务，其余与正式流程一致
            openCallbackSession = { _, state -> callbackServer.openSession(state) },
            authorizationLauncher = { _, url -> launchBrowser(url) },
            statusStore = statusStore,
            onAuthorized = { registry.connectAfterAuthorization(it) },
            expectedRedirectUri = "http://localhost:$callbackPort$MCP_OAUTH_CALLBACK_PATH",
        )
        registry = McpSessionRegistry(
            settingsStore = store,
            appScope = appScope,
            transportFactory = transports,
            oauthCoordinator = coordinator,
            statusStore = statusStore,
            policy = McpConnectionPolicy(reconnectDelay = { 50.milliseconds }),
        )
    }

    private suspend fun awaitAuthorizationEnd() =
        withTimeout(10_000) { appScope.coroutineContext.job.children.toList().joinAll() }

    private suspend fun accessToken(): String? =
        store.settingsFlow.value.mcpServers.single().commonOptions.oauth?.accessToken

    private suspend fun startAndCancelAt(stage: Stage, failLate: Boolean = false) {
        hold(stage, failLate)
        coordinator.startAuthorization(config, context)
        assertTrue("$stage not reached", stageReached.await(10, TimeUnit.SECONDS))
        assertEquals("$stage", McpStatus.Authorizing, status(config.id))

        coordinator.cancelAuthorization(config.id)
        assertEquals("$stage", McpStatus.NeedsAuthorization, status(config.id))
        lateFailure?.countDown()

        awaitAuthorizationEnd()
        assertEquals("$stage", McpStatus.NeedsAuthorization, status(config.id))
        assertEquals("$stage", null, accessToken())
    }

    @Test
    fun `cancelling at any stage keeps needs authorization and a new attempt succeeds`() = runBlocking {
        setUpCoordinator()
        Stage.entries.forEach { startAndCancelAt(it) }

        heldStage = null
        transports.add(FakeTransport.Mode.OK, config)
        coordinator.startAuthorization(config, context)
        awaitAuthorizationEnd()

        assertEquals("granted", accessToken())
        assertEquals(McpStatus.Connected, status(config.id))
    }

    @Test
    fun `failure arriving after the cancellation does not become an error`() = runBlocking {
        setUpCoordinator()
        listOf(Stage.RESOURCE_METADATA, Stage.SERVER_METADATA, Stage.REGISTRATION, Stage.TOKEN)
            .forEach { startAndCancelAt(it, failLate = true) }
    }

    @Test
    fun `authorizing again with the same token reconnects`() = runBlocking {
        setUpCoordinator(authorizedConfig)
        transports.add(FakeTransport.Mode.FAIL, config)
        registry.addClient(authorizedConfig)
        assertEquals(McpStatus.NeedsAuthorization, status(config.id))

        transports.add(FakeTransport.Mode.OK, config)
        coordinator.startAuthorization(authorizedConfig, context)
        awaitAuthorizationEnd()

        assertEquals(McpStatus.Connected, status(config.id))
        assertEquals(2, transports.issued.size)
    }

    @Test
    fun `authorizing while still connected leaves the authorizing status`() = runBlocking {
        setUpCoordinator(authorizedConfig)
        transports.add(FakeTransport.Mode.OK, config)
        registry.addClient(authorizedConfig)

        transports.add(FakeTransport.Mode.OK, config)
        coordinator.startAuthorization(authorizedConfig, context)
        awaitAuthorizationEnd()

        assertEquals(McpStatus.Connected, status(config.id))
    }

    @Test
    fun `failing to connect after authorization is reported`() = runBlocking {
        val manual = config.copy(
            commonOptions = config.commonOptions.copy(headers = listOf("Authorization" to "Bearer manual")),
        )
        setUpCoordinator(manual)
        transports.add(FakeTransport.Mode.FAIL, config)
        coordinator.startAuthorization(manual, context)
        awaitAuthorizationEnd()

        val status = status(config.id)
        assertTrue("$status", status is McpStatus.Error)
    }

    @Test
    fun `malformed token response shows no token in the status or the log`() = runBlocking {
        setUpCoordinator()
        tokenResponse = """{"access_token":"SECRET-AT","refresh_token":"SECRET-RT","scope":["a","b"]}"""

        val log = captureLog {
            coordinator.startAuthorization(config, context)
            awaitAuthorizationEnd()
        }

        val status = status(config.id)
        assertTrue("$status", status is McpStatus.Error)
        assertFalse("$status", "SECRET" in status.toString())
        assertTrue(log, "OAuth authorization failed" in log)
        assertFalse(log, "SECRET" in log)
    }

    @Test
    fun `connections attempted meanwhile do not replace the authorizing status`() = runBlocking {
        setUpCoordinator()
        val first = transports.add(FakeTransport.Mode.OK, config)
        registry.addClient(config)
        hold(Stage.CALLBACK)
        coordinator.startAuthorization(config, context)
        assertTrue(stageReached.await(10, TimeUnit.SECONDS))
        val seen = CopyOnWriteArrayList<McpStatus>()
        val observer = launch(Dispatchers.Unconfined) { statusStore.get(config.id).collect { seen += it } }

        // 授权期间断线，自动重连、用户刷新都失败
        repeat(2) { transports.add(FakeTransport.Mode.FAIL, config) }
        first.drop()
        withTimeout(10_000) { while (transports.issued.size < 2) delay(10) }
        registry.syncAll()

        assertEquals(3, transports.issued.size)
        assertEquals(listOf<McpStatus>(McpStatus.Authorizing), seen.toList())
        observer.cancel()
        coordinator.cancelAuthorization(config.id)
        assertEquals(McpStatus.NeedsAuthorization, status(config.id))
    }

    @Test
    fun `authorization failure does not replace a connection made meanwhile`() = runBlocking {
        setUpCoordinator()
        hold(Stage.TOKEN, failLate = true)
        coordinator.startAuthorization(config, context)
        assertTrue(stageReached.await(10, TimeUnit.SECONDS))
        transports.add(FakeTransport.Mode.OK, config)
        registry.addClient(config)
        assertEquals(McpStatus.Connected, status(config.id))

        lateFailure!!.countDown()
        awaitAuthorizationEnd()

        assertEquals(McpStatus.Connected, status(config.id))
    }

    @Test
    fun `new token observed through settings does not connect twice`() = runBlocking {
        setUpCoordinator()
        transports.add(FakeTransport.Mode.FAIL, config)
        val observer = launch(Dispatchers.Default) {
            store.settingsFlow.map { it.mcpServers }.distinctUntilChanged().collect(registry::reconcile)
        }
        awaitStatus(config.id) { it == McpStatus.NeedsAuthorization }

        transports.add(FakeTransport.Mode.OK, config)
        coordinator.startAuthorization(config, context)
        awaitStatus(config.id) { it == McpStatus.Connected }
        awaitAuthorizationEnd()

        assertEquals(McpStatus.Connected, status(config.id))
        assertEquals(2, transports.issued.size)
        observer.cancel()
    }
}
