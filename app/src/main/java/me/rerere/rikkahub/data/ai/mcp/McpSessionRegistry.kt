package me.rerere.rikkahub.data.ai.mcp

import android.os.SystemClock
import android.util.Log
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.util.StringValues
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.SseClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.shared.AbstractTransport
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import me.rerere.common.android.RedactedLog
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.tools.selector.ToolRouterLogger
import me.rerere.rikkahub.data.datastore.SettingsStore
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private const val TAG = "McpSessionRegistry"
private const val MAX_RECONNECT_ATTEMPTS = 5
private const val BASE_RECONNECT_DELAY_MS = 1000L
private const val MAX_RECONNECT_DELAY_MS = 30000L

// 对话触发的重连，同一服务器两次之间至少间隔这么久，避免连续几轮对话反复去连已经挂掉的服务器
private const val RECOVERY_COOLDOWN_MS = 10_000L

// 够正常网络下完成建连、握手和拉取工具列表，又不超过模型通常的首字延迟
private val RECOVERY_WAIT = 2.seconds

// 等超时之后这么久内不再为同一服务器等待，一直连不上的服务器不会拖慢每条消息，换了网络后又能及时用上工具
private const val RECOVERY_WAIT_RETRY_MS = 5 * 60_000L

/** 单个 MCP Server 的全部运行时状态。 */
private class McpSession(initialConfig: McpServerConfig) {
    @Volatile
    var config: McpServerConfig = initialConfig

    @Volatile
    var client: Client? = null

    @Volatile
    var connectedConfig: McpServerConfig? = null

    val lifecycleMutex = Mutex()
    @Volatile
    var reconnectJob: Job? = null
    var reconnectAttempt: Int = 0
    @Volatile
    var degraded: Boolean = false
    @Volatile
    var degradedAt: Long = 0L
    @Volatile
    var degradedReason: String? = null

    /** 对话触发的重连，持有 [lifecycleMutex] 时发起 */
    @Volatile
    var recoveryJob: Job? = null
    @Volatile
    var recoveryStartedAtMs: Long? = null

    /** 上次有对话等到超时仍没连上的时间，连上后清空；[RECOVERY_WAIT_RETRY_MS] 内后面的对话不再等待 */
    @Volatile
    var recoveryWaitTimedOutAtMs: Long? = null

    /** 降级后客户端可能还留着，但工具已经摘除，不能当作可用的连接 */
    val isConnected: Boolean get() = client != null && !degraded

    /** 会话被移除或连接参数变了：后台任务还在用旧参数连接，会一直占着锁；等待标记和冷却也是旧参数留下的 */
    fun abandonConnecting(currentJob: Job? = null) {
        listOf(recoveryJob, reconnectJob).forEach { if (it !== currentJob) it?.cancel() }
        recoveryStartedAtMs = null
        recoveryWaitTimedOutAtMs = null
    }
}

private sealed interface ConnectResult {
    data object Success : ConnectResult
    data object Stale : ConnectResult
    data object NeedsAuthorization : ConnectResult
    data object Failed : ConnectResult
}

internal class McpClientUnavailableException(message: String) : IllegalStateException(message)

internal class McpStatusStore {
    private val _status = MutableStateFlow<Map<Uuid, McpStatus>>(emptyMap())
    val status: StateFlow<Map<Uuid, McpStatus>> = _status.asStateFlow()

    fun get(configId: Uuid): Flow<McpStatus> =
        status.map { it[configId] ?: McpStatus.Idle }.distinctUntilChanged()

    fun update(configId: Uuid, status: McpStatus) {
        _status.update { current -> current + (configId to status) }
    }

    fun remove(configId: Uuid) {
        _status.update { current -> current - configId }
    }
}

/**
 * MCP 连接运行时注册表。
 *
 * 每个 serverId 对应一个 [McpSession]，该 Session 的连接、同步、关闭和重连通过同一把 Mutex 串行执行。
 * Client 只有在 connect 与首次工具同步都成功后才对外可见。
 */
internal class McpSessionRegistry(
    private val settingsStore: SettingsStore,
    private val appScope: AppScope,
    private val httpClient: HttpClient,
    private val oauthCoordinator: McpOAuthCoordinator,
    private val statusStore: McpStatusStore,
    private val toolCatalog: McpToolCatalog,
    private val routerLogger: ToolRouterLogger,
    private val elapsedRealtimeMs: () -> Long = SystemClock::elapsedRealtime,
    private val reconnectDelayMs: (attempt: Int) -> Long = ::calculateBackoffDelay,
) {
    private val sessions = ConcurrentHashMap<Uuid, McpSession>()

    fun isConnected(configId: Uuid): Boolean = sessions[configId]?.isConnected == true

    fun getStatus(configId: Uuid): Flow<McpStatus> = statusStore.get(configId)

    fun reconcile(configs: List<McpServerConfig>) {
        val activeConfigs = configs
            .filter { it.commonOptions.enable && it.commonOptions.name.isNotBlank() }
            .associateBy { it.id }

        (sessions.keys - activeConfigs.keys).forEach { configId ->
            val detached = sessions.remove(configId) ?: return@forEach
            detached.abandonConnecting()
            toolCatalog.removeServer(configId)
            oauthCoordinator.forget(configId)
            statusStore.remove(configId)
            appScope.launch { closeSession(detached) }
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

            val previousConfig = existing.config
            val mustReconnect = !hasSameConnectionParameters(previousConfig, newConfig)
            existing.config = newConfig
            // 后台任务自己刷新令牌也会走到这里，只换了令牌时不能取消它
            if (!hasSameConnectionParameters(previousConfig.withoutOAuth(), newConfig.withoutOAuth())) {
                existing.abandonConnecting()
            }
            if (mustReconnect) {
                appScope.launch { addClient(newConfig) }
            }
        }
    }

    suspend fun callTool(serverId: Uuid, toolName: String, args: JsonObject): CallToolResult {
        val session = sessions[serverId]
            ?: throw McpClientUnavailableException("No MCP session for server $serverId")
        val freshConfig = oauthCoordinator.ensureFreshToken(session.config)
        if (!hasSameConnectionParameters(session.connectedConfig, freshConfig)) {
            addClient(freshConfig)
        }

        val sdkClient = session.client
            ?: throw McpClientUnavailableException("MCP client $serverId is not connected")
        val config = session.connectedConfig ?: session.config
        Log.i(TAG, "Calling tool $toolName on $serverId (${config.commonOptions.name})")
        return try {
            sdkClient.callTool(
                request = CallToolRequest(
                    params = CallToolRequestParams(name = toolName, arguments = args),
                ),
                options = RequestOptions(timeout = 120.seconds),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (oauthCoordinator.needsAuthorization(config, e) && !isStale(session, config)) {
                statusStore.update(config.id, McpStatus.NeedsAuthorization)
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
        connectSession(
            session = session,
            requestedConfig = desiredConfig,
            cancelPendingReconnect = true,
            forceReconnect = false,
        )
    }

    suspend fun removeClient(config: McpServerConfig) {
        val session = sessions.remove(config.id)
        // 恢复任务发现服务器已停用时也会走到这里，取消自己会让后面的关闭和清理中断
        session?.abandonConnecting(currentJob = currentCoroutineContext().job)
        toolCatalog.removeServer(config.id)
        oauthCoordinator.forget(config.id)
        if (session != null) closeSession(session)
    }

    suspend fun syncAll() {
        sessions.values.toList().forEach { session -> syncSession(session) }
    }

    /**
     * 每轮对话盘点工具前调用：断开的服务器各在后台重连一次，最多等 [RECOVERY_WAIT] 让这一轮就能用上。
     * 自动重连还在退避的服务器除外：不提前重连也不等，留给自动重连按计划继续
     *
     * 连接归 appScope 所有，等待超时或调用方取消都不会打断它，连上后工具从下一轮起可用
     */
    suspend fun recoverDisconnected(serverIds: Collection<Uuid>) = coroutineScope {
        serverIds.mapNotNull { sessions[it] }.filterNot { it.isConnected }.forEach { session ->
            startRecovery(session)
            launch { awaitRecovery(session) }
        }
    }

    private fun startRecovery(session: McpSession) {
        // 锁被占用说明正在连接或同步，不重复发起
        if (!session.lifecycleMutex.tryLock()) return
        try {
            if (session.isConnected || session.reconnectJob?.isActive == true) return
            val status = statusStore.status.value[session.config.id]
            if (status == McpStatus.NeedsAuthorization || status == McpStatus.Authorizing) return
            val now = elapsedRealtimeMs()
            val startedAt = session.recoveryStartedAtMs
            if (startedAt != null && now - startedAt < RECOVERY_COOLDOWN_MS) return

            session.recoveryStartedAtMs = now
            session.recoveryJob = appScope.launch { addClient(session.config) }
        } finally {
            session.lifecycleMutex.unlock()
        }
    }

    private suspend fun awaitRecovery(session: McpSession) {
        val timedOutAt = session.recoveryWaitTimedOutAtMs
        if (timedOutAt != null && elapsedRealtimeMs() - timedOutAt < RECOVERY_WAIT_RETRY_MS) return
        val finished = withTimeoutOrNull(RECOVERY_WAIT) {
            session.recoveryJob?.join()
            // 首次连接等别处发起的连接在进行时一直持有会话锁，拿到锁就说明它结束了；退避期间没人持锁，不会等
            session.lifecycleMutex.withLock { }
        }
        if (finished == null && !session.isConnected) session.recoveryWaitTimedOutAtMs = elapsedRealtimeMs()
    }

    /**
     * 会话已被移除，或设置里的连接参数已经不同：用 [config] 的连接不能再写状态、配置和工具目录，由新会话或新配置的连接来写。
     * 令牌会在连接途中刷新，只换了令牌不算
     */
    private fun isStale(session: McpSession, config: McpServerConfig): Boolean {
        val latest = settingsStore.settingsFlow.value.mcpServers.find { it.id == config.id }
        return sessions[config.id] !== session ||
            !hasSameConnectionParameters(latest?.withoutOAuth(), config.withoutOAuth())
    }

    private suspend fun connectSession(
        session: McpSession,
        requestedConfig: McpServerConfig,
        cancelPendingReconnect: Boolean,
        forceReconnect: Boolean,
    ): ConnectResult = withContext(Dispatchers.IO) {
        session.lifecycleMutex.withLock {
            if (isStale(session, requestedConfig)) return@withLock ConnectResult.Stale

            if (cancelPendingReconnect) {
                session.reconnectJob?.cancel()
                session.reconnectJob = null
                session.reconnectAttempt = 0
            }

            val config = oauthCoordinator.ensureFreshToken(session.config)
            // 刷新令牌会吞掉取消，继续往下状态会停在 Connecting
            currentCoroutineContext().ensureActive()
            if (isStale(session, config)) return@withLock ConnectResult.Stale
            session.config = config
            if (!forceReconnect &&
                session.isConnected &&
                hasSameConnectionParameters(session.connectedConfig, config)
            ) {
                // 刷新途中改了地址又改回来时，过期的刷新不写状态，由这里补上
                statusStore.update(config.id, McpStatus.Connected)
                return@withLock ConnectResult.Success
            }

            statusStore.update(config.id, McpStatus.Connecting)
            val oldClient = session.client
            session.client = null
            session.connectedConfig = null
            oldClient?.let { closeClient(it, config.commonOptions.name) }

            val sdkClient = createSdkClient(config)
            val transport = createTransport(config)
            installTransportCallbacks(config, sdkClient, transport)

            try {
                sdkClient.connect(transport)
                if (!syncTools(session, sdkClient, config)) {
                    closeClient(sdkClient, config.commonOptions.name)
                    return@withLock ConnectResult.Stale
                }

                session.connectedConfig = config
                session.client = sdkClient
                session.reconnectAttempt = 0
                session.recoveryWaitTimedOutAtMs = null
                recoverSession(session, config, toolCatalog.getTools(config.id).size)
                statusStore.update(config.id, McpStatus.Connected)
                Log.i(TAG, "Connected MCP server ${config.id} (${config.commonOptions.name})")
                ConnectResult.Success
            } catch (e: CancellationException) {
                closeClient(sdkClient, config.commonOptions.name)
                throw e
            } catch (e: Exception) {
                closeClient(sdkClient, config.commonOptions.name)
RedactedLog.e(TAG, "Failed to connect MCP server ${config.id}", e)
                val needsAuthorization = oauthCoordinator.needsAuthorization(config, e)
                if (isStale(session, config)) return@withLock ConnectResult.Stale
                if (needsAuthorization) {
                    degradeSession(session, config, "needs_authorization")
                    statusStore.update(config.id, McpStatus.NeedsAuthorization)
                    ConnectResult.NeedsAuthorization
                } else {
                    degradeSession(session, config, "connect_failed")
                    statusStore.update(config.id, McpStatus.Error.from(e))
                    ConnectResult.Failed
                }
            }
        }
    }

    private suspend fun syncSession(session: McpSession) {
        val config = session.config
        if (!session.isConnected) {
            addClient(config)
            return
        }

        withContext(Dispatchers.IO) {
            session.lifecycleMutex.withLock {
                val sdkClient = session.client ?: return@withLock
                val connectedConfig = session.connectedConfig ?: return@withLock
                if (isStale(session, connectedConfig)) return@withLock
                statusStore.update(config.id, McpStatus.Connecting)
                try {
                    if (!syncTools(session, sdkClient, connectedConfig)) return@withLock
                    session.connectedConfig = connectedConfig
                    recoverSession(session, session.config, toolCatalog.getTools(config.id).size)
                    statusStore.update(config.id, McpStatus.Connected)
                } catch (e: CancellationException) {
                    // 取消只中断这次同步，连接还在；停在 Connecting 的话之后断线会被 requestReconnect 忽略
                    if (session.isConnected && !isStale(session, connectedConfig)) {
                        statusStore.update(config.id, McpStatus.Connected)
                    }
                    throw e
                } catch (e: Exception) {
                    if (isStale(session, connectedConfig)) return@withLock
                    degradeSession(session, session.config, "tool_sync_failed")
                    val needsAuthorization = oauthCoordinator.needsAuthorization(config, e)
                    if (isStale(session, connectedConfig)) return@withLock
                    if (needsAuthorization) {
                        statusStore.update(config.id, McpStatus.NeedsAuthorization)
                    } else {
                        statusStore.update(config.id, McpStatus.Error.from(e))
                    }
                }
            }
        }
    }

    /** R38.2 #5：tools/list 发现结果只写入独立声明层，不回写 Settings.mcpServers。结果已过期时不写，返回 false */
    private suspend fun syncTools(
        session: McpSession,
        sdkClient: Client,
        connectionConfig: McpServerConfig,
    ): Boolean {
        val serverTools = sdkClient.listTools().tools
        if (isStale(session, connectionConfig)) return false
        Log.i(TAG, "Synced ${serverTools.size} tools from ${connectionConfig.id}")
        val discovered = mergeTools(emptyList(), serverTools)
        toolCatalog.replaceServerTools(connectionConfig.id, discovered)
        return true
    }

    private fun installTransportCallbacks(
        config: McpServerConfig,
        sdkClient: Client,
        transport: AbstractTransport,
    ) {
        transport.onClose {
            Log.i(TAG, "Transport closed for ${config.id} (${config.commonOptions.name})")
            requestReconnect(config.id, sdkClient, reason = "transport_closed")
        }
        transport.onError { error ->
RedactedLog.e(TAG, "Transport error for ${config.id}: ${error.message}")
            if (!isSseStreamGiveUpError(error)) {
                requestReconnect(config.id, sdkClient, reason = "transport_error")
            }
        }
    }

    /** 单 server 降级：整族摘除并写一条 mcp_degraded；同一轮故障只记一次。 */
    private fun degradeSession(session: McpSession, config: McpServerConfig, reason: String) {
        val removed = toolCatalog.removeServer(config.id)
        if (!session.degraded) {
            val now = System.currentTimeMillis()
            session.degraded = true
            session.degradedAt = now
            session.degradedReason = reason
            routerLogger.logMcpDegraded(
                serverId = config.id,
                serverName = config.commonOptions.name,
                reason = reason,
                removedTools = removed,
            )
        }
    }

    /** 降级恢复下半联：仅对已降级过的 server 写 mcp_recovered，并带恢复耗时。 */
    private fun recoverSession(session: McpSession, config: McpServerConfig, registeredCount: Int) {
        if (!session.degraded) return
        val durationMs = (System.currentTimeMillis() - session.degradedAt).coerceAtLeast(0L)
        val reason = session.degradedReason ?: "unknown"
        session.degraded = false
        session.degradedAt = 0L
        session.degradedReason = null
        routerLogger.logMcpRecovered(
            serverId = config.id,
            serverName = config.commonOptions.name,
            degradedReason = reason,
            recoveredAfterMs = durationMs,
            registeredCount = registeredCount,
        )
    }

    /** 合并重复的 onError/onClose 通知，并保证每个 Session 最多只有一个重连任务。 */
    private fun requestReconnect(
        configId: Uuid,
        sourceClient: Client?,
        retryAfterFailure: Boolean = false,
        reason: String = "transport_closed",
    ) {
        appScope.launch {
            val session = sessions[configId] ?: return@launch
            session.lifecycleMutex.withLock {
                if (sessions[configId] !== session) return@withLock
                if (sourceClient != null && session.client !== sourceClient) return@withLock
                if (!retryAfterFailure && statusStore.status.value[configId] != McpStatus.Connected) {
                    return@withLock
                }
                if (session.reconnectJob?.isActive == true) return@withLock
                // 上次重试失败后、轮到这里之前，别处可能已经连上
                if (retryAfterFailure && session.isConnected) return@withLock

                // 连接已不可用：先把整族工具从候选池摘除，重连成功后再由 tools/list 整族恢复。
                degradeSession(session, session.config, reason)

                val attempt = session.reconnectAttempt + 1
                if (attempt > MAX_RECONNECT_ATTEMPTS) {
                    val failedClient = session.client
                    session.client = null
                    session.connectedConfig = null
                    statusStore.update(configId, McpStatus.Error("连接断开，已达最大重连次数"))
                    failedClient?.let { closeClient(it, session.config.commonOptions.name) }
                    return@withLock
                }

                session.reconnectAttempt = attempt
                statusStore.update(configId, McpStatus.Reconnecting(attempt, MAX_RECONNECT_ATTEMPTS))
                session.reconnectJob = appScope.launch {
                    reconnectAfterDelay(session, reconnectDelayMs(attempt))
                }
            }
        }
    }

    private suspend fun reconnectAfterDelay(session: McpSession, delayMs: Long) {
        val runningJob = currentCoroutineContext().job
        var retry = false
        try {
            delay(delayMs)
            val latestConfig = settingsStore.settingsFlow.value.mcpServers.find {
                it.id == session.config.id &&
                    it.commonOptions.enable &&
                    it.commonOptions.name.isNotBlank()
            } ?: return
            session.config = latestConfig
            retry = connectSession(
                session = session,
                requestedConfig = latestConfig,
                cancelPendingReconnect = false,
                forceReconnect = true,
            ) == ConnectResult.Failed
        } catch (e: CancellationException) {
            throw e
        } finally {
            withContext(NonCancellable) {
                session.lifecycleMutex.withLock {
                    if (session.reconnectJob === runningJob) session.reconnectJob = null
                }
            }
        }

        if (retry) requestReconnect(session.config.id, sourceClient = null, retryAfterFailure = true, reason = "reconnect_failed")
    }

    private suspend fun closeSession(session: McpSession) = withContext(Dispatchers.IO) {
        session.lifecycleMutex.withLock {
            session.reconnectJob?.cancel()
            session.reconnectJob = null
            session.reconnectAttempt = 0
            val sdkClient = session.client
            session.client = null
            session.connectedConfig = null
            sdkClient?.let { closeClient(it, session.config.commonOptions.name) }
            // 等进行中的连接结束后再清状态和工具，它可能刚好在移除时写入；已重新启用的归新会话管
            val configId = session.config.id
            if (sessions[configId] == null) {
                toolCatalog.removeServer(configId)
                statusStore.remove(configId)
            }
        }
    }

    private suspend fun closeClient(client: Client, serverName: String) {
        runCatching { client.close() }
            .onFailure { RedactedLog.w(TAG, "Failed to close MCP client $serverName", it) }
    }

    private fun createSdkClient(config: McpServerConfig): Client = Client(
        clientInfo = Implementation(name = config.commonOptions.name, version = "1.0")
    )

    private fun createTransport(config: McpServerConfig): AbstractTransport = when (config) {
        is McpServerConfig.SseTransportServer -> SseClientTransport(
            urlString = config.url,
            client = httpClient,
            requestBuilder = { appendResolvedHeaders(config) },
        )

        is McpServerConfig.StreamableHTTPServer -> StreamableHttpClientTransport(
            url = config.url,
            client = httpClient,
            requestBuilder = { appendResolvedHeaders(config) },
        )
    }

    private fun HttpRequestBuilder.appendResolvedHeaders(config: McpServerConfig) {
        headers.appendAll(StringValues.build {
            config.resolvedHeaders().forEach { (name, value) -> append(name, value) }
        })
    }

    private fun isSseStreamGiveUpError(error: Throwable): Boolean {
        val message = generateSequence(error) { it.cause }
            .mapNotNull { it.message }
            .joinToString(" ")
        return message.contains("Maximum reconnection attempts exceeded", ignoreCase = true)
    }
}

private fun calculateBackoffDelay(attempt: Int): Long {
    val exponentialDelay = BASE_RECONNECT_DELAY_MS * (1L shl (attempt - 1).coerceAtMost(10))
    return exponentialDelay.coerceAtMost(MAX_RECONNECT_DELAY_MS)
}

/** 只包含会影响实际连接的字段；工具开关和 Schema 变化不会触发重连。 */
internal data class McpConnectionKey(
    val transportType: String,
    val serverUrl: String,
    val clientName: String,
    val headers: List<Pair<String, String>>,
)

internal fun McpServerConfig.connectionKey(): McpConnectionKey = McpConnectionKey(
    transportType = when (this) {
        is McpServerConfig.SseTransportServer -> "sse"
        is McpServerConfig.StreamableHTTPServer -> "streamable_http"
    },
    serverUrl = serverUrl,
    clientName = commonOptions.name,
    headers = resolvedHeaders(),
)

private fun hasSameConnectionParameters(
    left: McpServerConfig?,
    right: McpServerConfig?,
): Boolean = left != null && right != null && left.connectionKey() == right.connectionKey()

private fun McpServerConfig.withoutOAuth() = clone(commonOptions = commonOptions.copy(oauth = null))

private fun McpServerConfig.resolvedHeaders(): List<Pair<String, String>> {
    // 设置页“添加请求头”后未填写会留下空名称，OkHttp 会直接抛出 "name is empty"
    val base = commonOptions.headers.filter { it.first.isNotBlank() }
    val token = commonOptions.oauth?.takeIf { it.enabled }?.accessToken
    val hasAuthorization = base.any { it.first.equals("Authorization", ignoreCase = true) }
    return if (!token.isNullOrBlank() && !hasAuthorization) {
        base + ("Authorization" to "Bearer $token")
    } else {
        base
    }
}

private fun mergeTools(storedTools: List<McpTool>, serverTools: List<Tool>): List<McpTool> {
    val toolsByName = storedTools.associateBy { it.name }
    return serverTools.map { serverTool ->
        toolsByName[serverTool.name]?.copy(
            description = serverTool.description,
            inputSchema = serverTool.inputSchema.toSchema(),
        ) ?: McpTool(
            name = serverTool.name,
            description = serverTool.description,
            enable = true,
            inputSchema = serverTool.inputSchema.toSchema(),
        )
    }
}
