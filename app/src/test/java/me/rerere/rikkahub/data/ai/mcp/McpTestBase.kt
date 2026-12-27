package me.rerere.rikkahub.data.ai.mcp

import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import io.modelcontextprotocol.kotlin.sdk.shared.AbstractTransport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.InitializeResult
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCError
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCRequest
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCResponse
import io.modelcontextprotocol.kotlin.sdk.types.LATEST_PROTOCOL_VERSION
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsResult
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import me.rerere.oauth.OAuthHttpClient
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.SettingsStore
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Rule
import org.junit.rules.Timeout
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PrintStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/** 真实的注册表、OAuth 协调器和设置存储；OAuth 的 HTTP 请求由 [oauthServer] 应答 */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class McpTestBase {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    // AppScope 跑在 Main 上，JVM 测试里换成单线程
    private val mainExecutor = Executors.newSingleThreadExecutor()

    init {
        Dispatchers.setMain(mainExecutor.asCoroutineDispatcher())
    }

    private val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    protected val appScope = AppScope()
    protected val oauthHttp: OkHttpClient =
        OkHttpClient.Builder().addInterceptor(Interceptor { oauthServer(it) }).build()

    // 设置写盘时执行，用来卡在同步完工具、还没采用连接的那一刻
    @Volatile
    protected var onSettingsWritten: () -> Unit = {}
    internal val statusStore = McpStatusStore()
    internal lateinit var store: SettingsStore
    internal lateinit var coordinator: McpOAuthCoordinator
    internal lateinit var registry: McpSessionRegistry

    protected abstract fun oauthServer(chain: Interceptor.Chain): Response

    @After
    fun stopScopes() = runBlocking {
        appScope.coroutineContext.job.cancelAndJoin()
        storeScope.coroutineContext.job.cancelAndJoin()
        Dispatchers.resetMain()
        mainExecutor.shutdownNow()
        Unit
    }

    internal suspend fun createStore(servers: List<McpServerConfig>): SettingsStore =
        SettingsStore(InMemoryPreferences { onSettingsWritten() }, storeScope).also { created ->
            created.awaitLoaded()
            created.update { it.copy(mcpServers = servers) }
            store = created
        }

    internal suspend fun setUp(
        servers: List<McpServerConfig>,
        transportFactory: McpTransportFactory,
        policy: McpConnectionPolicy,
        tokenRefreshTimeout: Duration = 10.seconds,
    ) {
        val store = createStore(servers)
        coordinator = McpOAuthCoordinator(
            settingsStore = store,
            appScope = appScope,
            oauthClient = OAuthHttpClient(oauthHttp),
            discoveryClient = McpOAuthDiscoveryClient(oauthHttp),
            openCallbackSession = { _, _ -> error("not used") },
            authorizationLauncher = { _, _ -> error("not used") },
            statusStore = statusStore,
            onAuthorized = { registry.connectAfterAuthorization(it) },
            tokenRefreshTimeout = tokenRefreshTimeout,
        )
        registry = McpSessionRegistry(
            settingsStore = store,
            appScope = appScope,
            transportFactory = transportFactory,
            oauthCoordinator = coordinator,
            statusStore = statusStore,
            policy = policy,
        )
    }

    protected fun server(name: String) = McpServerConfig.StreamableHTTPServer(
        commonOptions = McpCommonOptions(name = name),
        url = "http://mcp.test/$name",
    )

    protected suspend fun status(id: Uuid): McpStatus = statusStore.get(id).first()

    protected suspend fun awaitStatus(id: Uuid, predicate: (McpStatus) -> Boolean): McpStatus =
        withTimeout(10_000) { statusStore.get(id).first(predicate) }

    /** 执行期间写进 logcat 的内容，不含设备默认不输出的 DEBUG 及以下 */
    protected suspend fun captureLog(block: suspend () -> Unit): String {
        val stderr = System.err
        val captured = ByteArrayOutputStream()
        System.setErr(PrintStream(captured, true, "UTF-8"))
        try {
            block()
        } finally {
            System.setErr(stderr)
        }
        // 每条日志以“级别/标签”开头，后面不带的行是它的堆栈
        var visible = false
        return captured.toString("UTF-8").lines().filter { line ->
            Regex("^([2-7])/").find(line)?.let { visible = it.groupValues[1].toInt() >= Log.INFO }
            // 未捕获的异常不带级别，设备上也会输出
            if (line.startsWith("Exception in thread")) visible = true
            visible
        }.joinToString("\n")
    }

    protected fun waitUntilCanceled(chain: Interceptor.Chain, release: CountDownLatch) {
        while (!release.await(10, TimeUnit.MILLISECONDS)) {
            if (chain.call().isCanceled()) throw IOException("Canceled")
        }
    }

    protected fun jsonResponse(chain: Interceptor.Chain, code: Int, body: String): Response = Response.Builder()
        .request(chain.request())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("")
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()
}

/** 按服务器排队取出预先准备的传输，并记下每次创建时的情况 */
internal class FakeTransports : McpTransportFactory {
    class Issued(val config: McpServerConfig, val transport: FakeTransport, val previousClosed: Boolean)

    private val pending = ConcurrentLinkedQueue<Pair<Uuid, FakeTransport>>()
    val issued = CopyOnWriteArrayList<Issued>()

    fun add(mode: FakeTransport.Mode, server: McpServerConfig): FakeTransport =
        FakeTransport(mode).also { pending += server.id to it }

    override fun create(config: McpServerConfig): AbstractTransport {
        val next = pending.firstOrNull { it.first == config.id } ?: error("unexpected transport for ${config.id}")
        pending.remove(next)
        val previousClosed = issued.filter { it.config.id == config.id }.all { it.transport.closed }
        issued += Issued(config, next.second, previousClosed)
        return next.second
    }
}

/** 按模式在 start 时挂起、等放行、失败、抛取消或正常应答 initialize、tools/list 与 tools/call */
internal class FakeTransport(private val mode: Mode) : AbstractTransport() {
    enum class Mode { HANG, GATE, FAIL, CANCEL, OK }

    val started = CompletableDeferred<Unit>()
    val gate = CompletableDeferred<Unit>()
    val toolsListCount = MutableStateFlow(0)

    @Volatile
    var tools: List<Tool> = emptyList()

    // 设置后 tools/list 等放行才应答
    @Volatile
    var toolsListGate: CompletableDeferred<Unit>? = null

    // 模拟 SDK 内部断开时抛出的取消
    @Volatile
    var cancelToolsList = false

    @Volatile
    var cancelToolCall = false

    @Volatile
    var rejectToolCall = false

    @Volatile
    var closed = false
        private set

    private val replyScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override suspend fun start() {
        started.complete(Unit)
        when (mode) {
            Mode.HANG -> awaitCancellation()
            Mode.GATE -> gate.await()
            Mode.FAIL -> throw IOException("connection refused")
            Mode.CANCEL -> throw CancellationException("endpoint cancelled")
            Mode.OK -> Unit
        }
    }

    override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) {
        val request = message as? JSONRPCRequest ?: return
        var replyGate: CompletableDeferred<Unit>? = null
        val reply = when (request.method) {
            "initialize" -> JSONRPCResponse(
                request.id,
                InitializeResult(
                    protocolVersion = LATEST_PROTOCOL_VERSION,
                    capabilities = ServerCapabilities(tools = ServerCapabilities.Tools()),
                    serverInfo = Implementation(name = "fake", version = "1"),
                ),
            )

            "tools/list" -> {
                if (cancelToolsList) throw CancellationException("stream closed")
                replyGate = toolsListGate
                toolsListCount.update { it + 1 }
                JSONRPCResponse(request.id, ListToolsResult(tools = tools, nextCursor = null))
            }

            "tools/call" -> {
                if (cancelToolCall) throw CancellationException("stream closed")
                if (rejectToolCall) {
                    JSONRPCError(request.id, RPCError(code = -32603, message = "tool failed"))
                } else {
                    JSONRPCResponse(request.id, CallToolResult(content = emptyList()))
                }
            }

            // 其余请求（如新版握手的 server/discover）按不支持回复，客户端会退回 initialize
            else -> JSONRPCError(request.id, RPCError(code = -32601, message = "Method not found"))
        }
        // 应答要在 send 返回之后送达，和真实传输一致
        replyScope.launch {
            replyGate?.await()
            _onMessage.invoke(reply)
        }
    }

    override suspend fun close() {
        if (closed) return
        closed = true
        replyScope.coroutineContext.job.cancel()
        invokeOnCloseCallback()
    }

    /** 模拟服务器断开 */
    fun drop() = invokeOnCloseCallback()
}

private class InMemoryPreferences(private val onWrite: () -> Unit) : DataStore<Preferences> {
    private val state = MutableStateFlow(emptyPreferences())
    override val data: Flow<Preferences> = state

    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
        transform(state.value).also {
            state.value = it
            onWrite()
        }
}
