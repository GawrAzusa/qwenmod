package me.rerere.rikkahub.data.ai.mcp

import android.util.Log
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.shared.AbstractTransport
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import me.rerere.common.android.RedactedLog
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.SettingsStore
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private const val TAG = "McpSessionRegistry"
private const val MAX_RECONNECT_ATTEMPTS = 5
private const val BASE_RECONNECT_DELAY_MS = 1000L
private const val MAX_RECONNECT_DELAY_MS = 30000L

/**
 * 一次建连的总时限，只用来兜 SDK 不设时限的步骤：SSE 等 endpoint 事件、发送 initialized 通知。
 * 取值要留够自己有时限的各步（令牌刷新、探测新版协议、initialize、tools/list），并给前面两步剩出几分钟，照顾冷启动慢的服务器
 */
private val MCP_CONNECT_TIMEOUT = 5.minutes
private val MCP_AUTH_PROBE_TIMEOUT = 15.seconds

/** 单个 MCP Server 的全部运行时状态。 */
private class McpSession(initialConfig: McpServerConfig) {
    /** 最近一次从设置得到的配置，用来判断设置有没有变；建连和同步以 latestConfig 为准，不写这里 */
    @Volatile
    var config: McpServerConfig = initialConfig

    @Volatile
    var client: Client? = null

    @Volatile
    var connectedConfig: McpServerConfig? = null

    val lifecycleMutex = Mutex()
    var reconnectJob: Job? = null
    var reconnectAttempt: Int = 0
}

private sealed interface ConnectResult {
    data object Success : ConnectResult

    /** 会话已被移除 */
    data object Removed : ConnectResult

    /** 连上了，但连接参数在建连期间变了 */
    data object Outdated : ConnectResult
    data object NeedsAuthorization : ConnectResult
    data object Failed : ConnectResult
}

internal class McpClientUnavailableException(message: String) : IllegalStateException(message)

/** 建连和授权探测的时限，以及断线重连的等待时间 */
internal data class McpConnectionPolicy(
    val connectTimeout: Duration = MCP_CONNECT_TIMEOUT,
    val authProbeTimeout: Duration = MCP_AUTH_PROBE_TIMEOUT,
    val reconnectDelay: (attempt: Int) -> Duration = ::reconnectBackoff,
)

/**
 * MCP 连接运行时注册表。
 *
 * 每个 serverId 对应一个 [McpSession]。连接与同步归会话所有：整段操作在 appScope 里持会话锁执行，
 * 调用方只等待结果，调用方取消只停止等待，操作照常结束并写下真实状态。
 * 连接是否可用只看 connectedConfig 是否为空。
 */
internal class McpSessionRegistry(
    private val settingsStore: SettingsStore,
    private val appScope: AppScope,
    private val transportFactory: McpTransportFactory,
    private val oauthCoordinator: McpOAuthCoordinator,
    private val statusStore: McpStatusStore,
    private val policy: McpConnectionPolicy = McpConnectionPolicy(),
) {
    private val sessions = ConcurrentHashMap<Uuid, McpSession>()

    fun getClient(configId: Uuid): Client? = sessions[configId]?.client

    fun getStatus(configId: Uuid): Flow<McpStatus> = statusStore.get(configId)

    fun reconcile(configs: List<McpServerConfig>) {
        val activeConfigs = configs
            .filter { it.commonOptions.enable && it.commonOptions.name.isNotBlank() }
            .associateBy { it.id }

        (sessions.keys - activeConfigs.keys).forEach { configId ->
            detach(configId)?.let { appScope.launch { closeSession(it) } }
        }

        activeConfigs.values.forEach { newConfig ->
            val existing = sessions[newConfig.id]
            if (existing == null) {
                val session = McpSession(newConfig)
                if (sessions.putIfAbsent(newConfig.id, session) == null) {
                    appScope.launch { addClient(newConfig) }
                }
                return@forEach
            }

            val mustReconnect = !hasSameConnectionParameters(existing.config, newConfig)
            existing.config = newConfig
            if (mustReconnect) {
                appScope.launch { addClient(newConfig) }
            }
        }
    }

    suspend fun callTool(serverId: Uuid, toolName: String, args: JsonObject): CallToolResult {
        val session = sessions[serverId]
            ?: throw McpClientUnavailableException("No MCP session for server $serverId")
        // 刷新会让旧的 refresh token 失效，不能因调用方取消而丢掉刚换来的令牌
        val freshConfig = runDetached { oauthCoordinator.ensureFreshToken(session.config) }
        if (!hasSameConnectionParameters(session.connectedConfig, freshConfig)) {
            addClient(freshConfig)
        }

        val config = session.connectedConfig
            ?: throw McpClientUnavailableException("MCP client $serverId is not connected")
        val sdkClient = session.client
            ?: throw McpClientUnavailableException("MCP client $serverId is not connected")
        Log.i(TAG, "Calling tool $toolName on $serverId (${config.commonOptions.name})")
        return try {
            sdkClient.callTool(
                request = CallToolRequest(
                    params = CallToolRequestParams(name = toolName, arguments = args),
                ),
                options = RequestOptions(timeout = 120.seconds),
            )
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            // 调用方仍在运行时的取消来自 SDK 内部断开，转成普通错误交给模型，生成不能就此静默结束
            if (e is CancellationException) {
                throw IOException("MCP connection closed while calling $toolName", e)
            }
            if (probeAuthorization(config, e)) {
                // 探测期间可能已经重连成功，旧客户端的失败不能盖掉新连接的状态
                statusStore.updateIf(serverId, McpStatus.NeedsAuthorization) {
                    it != McpStatus.Authorizing && isRegistered(session) && session.client === sdkClient
                }
            }
            throw e
        }
    }

    suspend fun addClient(configInput: McpServerConfig) {
        // SettingsStore 是配置真源。旧任务排队后可能晚于新配置执行，不能再写回旧快照。
        val desiredConfig = settingsStore.settingsFlow.value.mcpServers.find { it.id == configInput.id }
        if (desiredConfig == null) {
            removeClient(configInput)
            return
        }
        if (!desiredConfig.commonOptions.enable || desiredConfig.commonOptions.name.isBlank()) {
            removeClient(desiredConfig)
            return
        }

        val session = sessions.computeIfAbsent(desiredConfig.id) { McpSession(desiredConfig) }
        session.config = desiredConfig
        connect(session)
    }

    /**
     * 授权成功后重新建连。令牌可能与原来相同，此时参数没变，不会由配置变化触发，状态也没有别处来收尾；
     * 配置变化触发的连接若已先完成，则沿用它
     */
    suspend fun connectAfterAuthorization(config: McpServerConfig) {
        // 授权到此结束，之后的状态由建连写
        statusStore.updateIf(config.id, McpStatus.Connecting) { it == McpStatus.Authorizing }
        val session = sessions[config.id] ?: return addClient(config)
        runDetached {
            session.lifecycleMutex.withLock {
                if (!statusStore.isConnected(config.id)) session.connectedConfig = null
                connectLocked(session)
            }
        }
    }

    suspend fun removeClient(config: McpServerConfig) {
        val session = detach(config.id)
        // 关闭要等进行中的操作结束，同样不随调用方取消
        session?.let { runDetached { closeSession(it) } }
    }

    suspend fun syncAll() {
        coroutineScope {
            sessions.values.toList().forEach { session ->
                launch { runDetached { session.lifecycleMutex.withLock { syncLocked(session) } } }
            }
        }
    }

    /**
     * 先移出注册表并清掉状态，再由调用方排队 closeSession。进行中的操作持有会话锁，写状态都要求会话仍在表里，
     * 结束时发现已被移除就关闭刚建的客户端；closeSession 随后拿到锁，关闭会话里留下的旧客户端
     */
    private fun detach(configId: Uuid): McpSession? {
        val session = sessions.remove(configId)
        oauthCoordinator.forget(configId)
        statusStore.remove(configId)
        return session
    }

    private suspend fun <T> runDetached(block: suspend () -> T): T =
        appScope.async(Dispatchers.IO) { block() }.await()

    private suspend fun connect(session: McpSession): ConnectResult = runDetached {
        session.lifecycleMutex.withLock { connectLocked(session) }
    }

    private suspend fun connectLocked(session: McpSession): ConnectResult {
        if (!isRegistered(session)) return ConnectResult.Removed
        if (hasSameConnectionParameters(session.connectedConfig, latestConfig(session))) return ConnectResult.Success

        writeProgress(session, McpStatus.Connecting)
        // 先关旧连接再建新的，有的 SSE 服务器只允许一条连接
        dropClient(session)
        // 每次重来都对应一次外部的参数变化：attemptConnect 用的是刷新令牌之后的配置，自己刷新不算变化
        while (true) {
            val result = attemptConnect(session)
            if (result != ConnectResult.Outdated) return result
        }
    }

    private suspend fun attemptConnect(session: McpSession): ConnectResult {
        var transport: AbstractTransport? = null
        val closed = AtomicBoolean(false)
        return try {
            val (sdkClient, config) = withTimeoutOrNull(policy.connectTimeout) {
                val config = oauthCoordinator.ensureFreshToken(latestConfig(session))
                val sdkClient = createSdkClient(config)
                val newTransport = transportFactory.create(config).also { transport = it }
                installTransportCallbacks(config, sdkClient, newTransport, closed)
                sdkClient.connect(newTransport)
                syncTools(sdkClient, config)
                sdkClient to config
            } ?: throw IOException("连接超时：服务器在 ${policy.connectTimeout.inWholeSeconds} 秒内没有完成连接")

            val latestConfig = latestConfig(session)
            if (!isRegistered(session) || !hasSameConnectionParameters(config, latestConfig)) {
                closeClient(sdkClient, config.commonOptions.name)
                return if (isRegistered(session)) ConnectResult.Outdated else ConnectResult.Removed
            }
            // callTool 不持锁，先读 connectedConfig 再读 client，这里按相反顺序写
            session.client = sdkClient
            // 采用之后的断线由回调安排重连，采用之前的要在这里发现；先写 client 再检查，与回调的顺序相反，不会两边都漏
            if (closed.get()) throw IOException("连接在建立完成前已断开")
            session.connectedConfig = latestConfig
            stopReconnect(session)
            writeStatus(session, McpStatus.Connected)
            Log.i(TAG, "Connected MCP server ${config.id} (${config.commonOptions.name})")
            ConnectResult.Success
        } catch (e: Exception) {
            // 操作不随调用方取消，这里的任何异常（含 SDK 内部的取消和超时）都是连接失败
            session.client = null
            // 传输 start 完成前客户端还没持有它，关闭客户端关不到，所以直接关传输
            transport?.let { closeTransport(it, session.config.commonOptions.name) }
            currentCoroutineContext().ensureActive()
            RedactedLog.e(TAG, "Failed to connect MCP server ${session.config.id}", e)
            // 传输都没建出来（如请求头不合法）说明没联系过服务器，与授权无关
            if (transport != null && probeAuthorization(latestConfig(session), e)) {
                // 重试解决不了授权，留着计时会打断用户随后的授权
                stopReconnect(session)
                settleConnecting(session, McpStatus.NeedsAuthorization)
                ConnectResult.NeedsAuthorization
            } else {
                settleConnecting(session, McpStatus.Error.from(e))
                ConnectResult.Failed
            }
        }
    }

    /** 重新拉取工具列表；连接不可用，或同步后发现连接参数变了时改为重新建连。时限由 SDK 的请求超时保证 */
    private suspend fun syncLocked(session: McpSession) {
        if (!isRegistered(session)) return
        val sdkClient = session.client
        val connectedConfig = session.connectedConfig
        if (sdkClient == null || connectedConfig == null) {
            connectLocked(session)
            return
        }

        writeProgress(session, McpStatus.Connecting)
        try {
            syncTools(sdkClient, connectedConfig)
            val latestConfig = latestConfig(session)
            if (hasSameConnectionParameters(connectedConfig, latestConfig)) {
                session.connectedConfig = latestConfig
                settleConnecting(session, McpStatus.Connected)
            } else {
                connectLocked(session)
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            RedactedLog.e(TAG, "Failed to sync MCP server ${session.config.id}", e)
            val needsAuthorization = probeAuthorization(connectedConfig, e)
            settleConnecting(
                session,
                if (needsAuthorization) McpStatus.NeedsAuthorization else McpStatus.Error.from(e),
            )
        }
    }

    private suspend fun probeAuthorization(config: McpServerConfig, error: Throwable): Boolean =
        withTimeoutOrNull(policy.authProbeTimeout) { oauthCoordinator.needsAuthorization(config, error) } == true

    private fun isRegistered(session: McpSession): Boolean = sessions[session.config.id] === session

    /** 设置里当前的配置，是建连和同步的依据；已从设置删除时退回会话最后见到的，会话随后会被移除 */
    private fun latestConfig(session: McpSession): McpServerConfig =
        settingsStore.settingsFlow.value.mcpServers.find { it.id == session.config.id } ?: session.config

    private fun writeStatus(session: McpSession, status: McpStatus) {
        statusStore.updateIf(session.config.id, status) { isRegistered(session) }
    }

    /** 写连上之前的状态。授权进行中不改写：Authorizing 只由授权流程结束，或因连接成功而结束 */
    private fun writeProgress(session: McpSession, status: McpStatus) {
        statusStore.updateIf(session.config.id, status) { current ->
            current != McpStatus.Authorizing && isRegistered(session)
        }
    }

    /** 结束本次写下的 Connecting；期间授权流程写入的状态（如取消授权）保持不动 */
    private fun settleConnecting(session: McpSession, status: McpStatus) {
        statusStore.updateIf(session.config.id, status) { current ->
            current == McpStatus.Connecting && isRegistered(session)
        }
    }

    /** 拉取工具列表写入设置。连接参数已变时不写，这些工具属于旧地址 */
    private suspend fun syncTools(sdkClient: Client, connectionConfig: McpServerConfig) {
        val serverTools = sdkClient.listTools().tools
        Log.i(TAG, "Synced ${serverTools.size} tools from ${connectionConfig.id}")
        settingsStore.update { old ->
            old.copy(
                mcpServers = old.mcpServers.map { storedConfig ->
                    if (storedConfig.id != connectionConfig.id ||
                        !hasSameConnectionParameters(storedConfig, connectionConfig)
                    ) {
                        return@map storedConfig
                    }
                    val tools = mergeTools(storedConfig.commonOptions.tools, serverTools)
                    storedConfig.clone(commonOptions = storedConfig.commonOptions.copy(tools = tools))
                }
            )
        }
    }

    private fun installTransportCallbacks(
        config: McpServerConfig,
        sdkClient: Client,
        transport: AbstractTransport,
        closed: AtomicBoolean,
    ) {
        transport.onClose {
            closed.set(true)
            Log.i(TAG, "Transport closed for ${config.id} (${config.commonOptions.name})")
            requestReconnect(config.id, sdkClient)
        }
        transport.onError { error ->
            RedactedLog.e(TAG, "Transport error for ${config.id}: ${error.message}")
            if (isConnectionLoss(error)) requestReconnect(config.id, sdkClient)
        }
    }

    /**
     * 断线时把连接标为不可用并安排重连。只管已被会话采用的客户端，且在回调发生时就判断：
     * 建连期间的错误（如服务器拒绝新版协议探测）由建连操作自己决定成败，等拿到锁再看就会误当成连上之后的断线。
     * 重复的 onError/onClose 通知只处理第一次；
     * 客户端留到下次建连开始时再关，在那之前进行中的调用仍可能收到结果
     */
    private fun requestReconnect(configId: Uuid, sourceClient: Client) {
        if (sessions[configId]?.client !== sourceClient) return
        appScope.launch {
            val session = sessions[configId] ?: return@launch
            session.lifecycleMutex.withLock {
                if (sessions[configId] !== session || session.client !== sourceClient) return@withLock
                if (session.connectedConfig == null) return@withLock
                session.connectedConfig = null
                scheduleReconnect(session)
            }
        }
    }

    // 持会话锁调用。重连任务只负责计时：到点后发起连接操作并等待结果，取消任务只会取消等待
    private suspend fun scheduleReconnect(session: McpSession) {
        val attempt = session.reconnectAttempt + 1
        if (attempt > MAX_RECONNECT_ATTEMPTS) {
            dropClient(session)
            stopReconnect(session)
            writeProgress(session, McpStatus.Error.from("连接断开，已达最大重连次数"))
            return
        }

        session.reconnectAttempt = attempt
        writeProgress(session, McpStatus.Reconnecting(attempt, MAX_RECONNECT_ATTEMPTS))
        session.reconnectJob?.cancel()
        session.reconnectJob = appScope.launch {
            delay(policy.reconnectDelay(attempt))
            if (connect(session) != ConnectResult.Failed) return@launch
            val timer = currentCoroutineContext().job
            session.lifecycleMutex.withLock {
                if (session.reconnectJob === timer && session.connectedConfig == null) scheduleReconnect(session)
            }
        }
    }

    // 持会话锁调用
    private fun stopReconnect(session: McpSession) {
        session.reconnectJob?.cancel()
        session.reconnectJob = null
        session.reconnectAttempt = 0
    }

    private suspend fun closeSession(session: McpSession) = withContext(Dispatchers.IO) {
        session.lifecycleMutex.withLock {
            stopReconnect(session)
            dropClient(session)
        }
    }

    // 持会话锁调用
    private suspend fun dropClient(session: McpSession) {
        val sdkClient = session.client
        session.connectedConfig = null
        session.client = null
        sdkClient?.let { closeClient(it, session.config.commonOptions.name) }
    }

    // 关闭常在失败或移除路径上执行，不能被取消打断
    private suspend fun closeClient(client: Client, serverName: String) = withContext(NonCancellable) {
        runCatching { client.close() }
            .onFailure { RedactedLog.w(TAG, "Failed to close MCP client $serverName", it) }
    }

    private suspend fun closeTransport(transport: AbstractTransport, serverName: String) =
        withContext(NonCancellable) {
            runCatching { transport.close() }
                .onFailure { RedactedLog.w(TAG, "Failed to close MCP transport $serverName", it) }
        }

    private fun createSdkClient(config: McpServerConfig): Client = Client(
        clientInfo = Implementation(name = config.commonOptions.name, version = "1.0")
    )

    // 解不出的消息（IllegalArgumentException，含它的子类 SerializationException）只影响它自己，连接仍在；
    // 独立的 GET 事件流放弃重试时，请求仍可走 POST
    private fun isConnectionLoss(error: Throwable): Boolean =
        error !is IllegalArgumentException && !isSseStreamGiveUpError(error)

    private fun isSseStreamGiveUpError(error: Throwable): Boolean {
        val message = generateSequence(error) { it.cause }
            .mapNotNull { it.message }
            .joinToString(" ")
        return message.contains("Maximum reconnection attempts exceeded", ignoreCase = true)
    }
}

private fun reconnectBackoff(attempt: Int): Duration {
    val exponentialDelay = BASE_RECONNECT_DELAY_MS * (1L shl (attempt - 1).coerceAtMost(10))
    return exponentialDelay.coerceAtMost(MAX_RECONNECT_DELAY_MS).milliseconds
}
