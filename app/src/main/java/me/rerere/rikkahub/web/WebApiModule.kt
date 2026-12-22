package me.rerere.rikkahub.web

import android.content.Context
import android.util.Log
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.AuthenticationFailedCause
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.dto.ErrorResponse
import me.rerere.rikkahub.web.dto.WebAuthTokenRequest
import me.rerere.rikkahub.web.dto.WebAuthTokenResponse
import me.rerere.rikkahub.web.routes.aiIconRoutes
import me.rerere.rikkahub.web.routes.assetsRoutes
import me.rerere.rikkahub.web.routes.conversationRoutes
import me.rerere.rikkahub.web.routes.eventsRoutes
import me.rerere.rikkahub.web.routes.filesRoutes
import me.rerere.rikkahub.web.routes.folderRoutes
import me.rerere.rikkahub.web.routes.settingsRoutes
import java.net.NetworkInterface
import java.security.MessageDigest

private const val WEB_JWT_ISSUER = "rikkahub-web"
private const val WEB_JWT_AUDIENCE = "rikkahub-web-client"
private const val WEB_JWT_SUBJECT = "web-access"
private const val WEB_JWT_TTL_MILLIS = 30L * 24 * 60 * 60 * 1000
private const val WEB_ACCESS_TOKEN_QUERY_KEY = "access_token"
private const val WEB_AUTH_PROVIDER = "auth-jwt"

/** MOD r25 (F-RWEB-5): /api/auth/token 的爆破防护参数 */
private const val AUTH_FAIL_WINDOW_MILLIS = 10L * 60 * 1000
private const val AUTH_FAIL_LIMIT = 10
private const val AUTH_LOCK_MILLIS = 5L * 60 * 1000
private const val AUTH_RATE_LIMIT_MAX_ENTRIES = 1024

private const val TAG = "WebApiModule"

/**
 * Configure Web API for the Ktor application.
 * This should be called from app module when starting the web server.
 */
fun Application.configureWebApi(
    context: Context,
    chatService: ChatService,
    conversationRepo: ConversationRepository,
    folderRepo: FolderRepository,
    settingsStore: SettingsStore,
    filesManager: FilesManager,
    mdnsHostname: () -> String?,
) {
    install(ContentNegotiation) {
        json(JsonInstant)
    }

    install(StatusPages) {
        status(HttpStatusCode.NotFound) { call, status ->
            call.respond(status, ErrorResponse("Not Found", status.value))
        }
        exception<ApiException> { call, cause ->
            call.respond(cause.status, ErrorResponse(cause.message, cause.status.value))
        }
        exception<Throwable> { call, cause ->
            call.respond(
                HttpStatusCode.InternalServerError,
                ErrorResponse(cause.message ?: "Internal server error", 500)
            )
        }
    }

    // MOD r25 (F-RWEB-1)：校验 Host 头，挡掉 DNS rebinding（域名解析到 127.0.0.1 后
    // 以"同源"身份直接读 API），只接受回环地址、本机网卡地址、localhost 与当前注册的 mDNS 主机名
    installWebHostGuard(mdnsHostname)

    val authRateLimiter = WebAuthRateLimiter()

    // MOD r25 (F-RWEB-2)：认证不再在启动时定型。老实现把 jwtEnabled 读进局部变量，
    // 运行中打开认证不生效（restart() 没有任何调用方）；现在每个请求都读当前设置，
    // 打开/关闭认证立即生效，且开启但没设密码时按失败关闭处理（403 而不是全公开）。
    install(Authentication) {
        provider(WEB_AUTH_PROVIDER) {
            authenticate { authContext ->
                val settings = settingsStore.settingsFlow.value
                val currentPassword = settings.webServerAccessPassword
                if (!settings.webServerJwtEnabled) {
                    authContext.principal(WEB_AUTH_PROVIDER, UserIdPrincipal(WEB_JWT_SUBJECT))
                    return@authenticate
                }
                val token = extractAccessToken(
                    authorizationHeader = authContext.call.request.headers[HttpHeaders.Authorization],
                    queryToken = authContext.call.request.queryParameters[WEB_ACCESS_TOKEN_QUERY_KEY]
                )
                if (token != null && currentPassword.isNotBlank() && verifyWebJwt(token, currentPassword)) {
                    authContext.principal(WEB_AUTH_PROVIDER, UserIdPrincipal(WEB_JWT_SUBJECT))
                    return@authenticate
                }
                val cause = if (token == null) {
                    AuthenticationFailedCause.NoCredentials
                } else {
                    AuthenticationFailedCause.InvalidCredentials
                }
                authContext.challenge(WEB_AUTH_PROVIDER, cause) { challenge, call ->
                    // MOD r25.4：SSE 请求带 Accept: text/event-stream，原来用 call.respond(ErrorResponse)
                    // 会被 ContentNegotiation 判成 406 空包（前端以为是普通错误继续重连）。这里直接写
                    // JSON 文本并显式给状态码，未认证的 SSE 也稳定返回 401/403 + JSON 体。
                    if (currentPassword.isBlank()) {
                        val message = "Access password is not configured"
                        call.respondText(
                            text = """{"error":"$message","code":${HttpStatusCode.Forbidden.value}}""",
                            contentType = ContentType.Application.Json,
                            status = HttpStatusCode.Forbidden
                        )
                    } else {
                        val message = "Unauthorized"
                        call.respondText(
                            text = """{"error":"$message","code":${HttpStatusCode.Unauthorized.value}}""",
                            contentType = ContentType.Application.Json,
                            status = HttpStatusCode.Unauthorized
                        )
                    }
                    challenge.complete()
                }
            }
        }
    }

    routing {
        route("/api") {
            post("/auth/token") {
                // MOD r25 (F-RWEB-5)：连续失败达到阈值后锁定一段时间，避免在线爆破
                // MOD: 按来源 IP 计数，单个主机输错不会把其他设备一起锁在外面；
                // 名额在读请求体之前占好，并发请求不能一起绕过锁定
                val clientAddress = call.request.local.remoteAddress
                val decision = authRateLimiter.tryBeginAttempt(clientAddress)
                if (decision is AuthAttemptDecision.Rejected) {
                    val message = if (decision.retryAfterMillis > 0) {
                        "Too many failed attempts, retry in ${decision.retryAfterMillis / 1000}s"
                    } else {
                        "Too many login attempts in progress"
                    }
                    call.respond(
                        HttpStatusCode.TooManyRequests,
                        ErrorResponse(message, HttpStatusCode.TooManyRequests.value)
                    )
                    return@post
                }

                var outcome = AuthAttemptOutcome.ABANDONED
                val accessPassword = try {
                    val settings = settingsStore.settingsFlow.value
                    if (!settings.webServerJwtEnabled) {
                        throw BadRequestException("JWT auth is disabled")
                    }

                    val password = settings.webServerAccessPassword
                    if (password.isBlank()) {
                        throw BadRequestException("Access password is not configured")
                    }

                    val request = call.receive<WebAuthTokenRequest>()
                    if (!secureEquals(request.password, password)) {
                        outcome = AuthAttemptOutcome.FAILED
                        throw UnauthorizedException("Invalid password")
                    }
                    outcome = AuthAttemptOutcome.SUCCEEDED
                    password
                } finally {
                    // 异常与取消也要归还名额，否则在途计数泄漏会把该地址永久锁住
                    authRateLimiter.finishAttempt(clientAddress, outcome)
                }

                val (token, expiresAt) = createWebJwt(accessPassword)
                call.respond(
                    HttpStatusCode.OK,
                    WebAuthTokenResponse(
                        token = token,
                        expiresAt = expiresAt
                    )
                )
            }

            aiIconRoutes(context)

            authenticate(WEB_AUTH_PROVIDER) {
                conversationRoutes(chatService, conversationRepo, folderRepo, settingsStore, filesManager)
                folderRoutes(chatService, folderRepo, settingsStore)
                eventsRoutes(chatService, conversationRepo, folderRepo, settingsStore)
                settingsRoutes(settingsStore)
                filesRoutes(filesManager, context)
                assetsRoutes(context)
            }
        }
    }
}

/**
 * MOD r25 (F-RWEB-1)：Host 头白名单。
 *
 * 浏览器跨域虽然能被 CORS 挡住，但 DNS rebinding 之后恶意页面与本服务"同源"，
 * CORS 完全不参与，因此必须校验 Host，允许 localhost / 127.0.0.1 / [::1]、
 * 本机网卡的地址（局域网访问习惯用法）以及设置页展示的 mDNS 主机名，其余一律 403
 */
private fun Application.installWebHostGuard(mdnsHostname: () -> String?) {
    val localAddresses = LocalAddressCache()
    install(createApplicationPlugin("WebHostGuard") {
        onCall { call ->
            val host = normalizeHostHeader(call.request.headers[HttpHeaders.Host])
            val allowed = host != null && (
                host in FIXED_ALLOWED_HOSTS ||
                    host in localAddresses.get() ||
                    host == mdnsHostname()?.let(::normalizeHostHeader)
                )
            if (!allowed) {
                call.respond(
                    HttpStatusCode.Forbidden,
                    ErrorResponse("Invalid Host header", HttpStatusCode.Forbidden.value)
                )
            }
        }
    })
}

private val FIXED_ALLOWED_HOSTS = setOf("localhost", "127.0.0.1", "::1", "0.0.0.0")
private const val LOCAL_ADDRESS_CACHE_MILLIS = 30_000L

/**
 * 把 Host 头规整为可比较的主机名：去掉端口、IPv6 方括号与 zone id、FQDN 末尾的点并转小写，
 * 空值或无法解析时返回 null
 */
internal fun normalizeHostHeader(hostHeader: String?): String? {
    var host = hostHeader?.trim()?.lowercase() ?: return null
    if (host.startsWith("[")) {
        val end = host.indexOf(']')
        if (end < 0) return null
        host = host.substring(1, end)
    } else if (host.count { it == ':' } == 1) {
        host = host.substringBefore(':')
    }
    host = host.substringBefore('%').trimEnd('.')
    return host.ifBlank { null }
}

private class LocalAddressCache {
    @Volatile
    private var cached: Set<String> = emptySet()

    @Volatile
    private var cachedAt: Long = 0L

    fun get(): Set<String> {
        val now = System.currentTimeMillis()
        if (now - cachedAt < LOCAL_ADDRESS_CACHE_MILLIS) return cached
        val addresses = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { nic -> nic.inetAddresses.toList() }
                .mapNotNull { addr -> addr.hostAddress?.substringBefore('%')?.lowercase() }
                .toSet()
        }.onFailure {
            Log.w(TAG, "Failed to enumerate network interfaces", it)
        }.getOrDefault(emptySet())
        cached = addresses
        cachedAt = now
        return addresses
    }
}

internal sealed interface AuthAttemptDecision {
    data object Admitted : AuthAttemptDecision

    /** retryAfterMillis 为 0 表示没有锁定，只是在途尝试已占满名额 */
    data class Rejected(val retryAfterMillis: Long) : AuthAttemptDecision
}

internal enum class AuthAttemptOutcome { SUCCEEDED, FAILED, ABANDONED }

/**
 * 按来源地址限制登录尝试：窗口内失败达到阈值后锁定该地址一段时间
 *
 * 每次尝试先用 [tryBeginAttempt] 占名额，结束时必须调用一次 [finishAttempt]
 * 已失败次数加在途次数达到阈值就拒绝，所以并发请求也只能试阈值那么多次
 * 条目数有上限，满了先清掉空闲且已过期的条目，仍满则淘汰最久未访问的条目，
 * 防止大量来源地址撑爆内存；所有方法在同一把锁内执行
 */
internal class WebAuthRateLimiter(
    private val failWindowMillis: Long = AUTH_FAIL_WINDOW_MILLIS,
    private val failLimit: Int = AUTH_FAIL_LIMIT,
    private val lockMillis: Long = AUTH_LOCK_MILLIS,
    private val maxEntries: Int = AUTH_RATE_LIMIT_MAX_ENTRIES,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Entry(var windowStart: Long, var failures: Int, var inFlight: Int, var lockedUntil: Long)

    // accessOrder = true：迭代顺序即最久未访问在前，供淘汰使用
    private val entries = LinkedHashMap<String, Entry>(16, 0.75f, true)

    @Synchronized
    fun tryBeginAttempt(address: String): AuthAttemptDecision {
        val now = clock()
        val entry = entries[address]
            ?: Entry(windowStart = now, failures = 0, inFlight = 0, lockedUntil = 0L).also { insert(address, it, now) }
        if (entry.lockedUntil > now) return AuthAttemptDecision.Rejected(entry.lockedUntil - now)
        if (now - entry.windowStart > failWindowMillis) {
            entry.windowStart = now
            entry.failures = 0
        }
        if (entry.failures + entry.inFlight >= failLimit) return AuthAttemptDecision.Rejected(0L)
        entry.inFlight++
        return AuthAttemptDecision.Admitted
    }

    @Synchronized
    fun finishAttempt(address: String, outcome: AuthAttemptOutcome) {
        // 条目可能已被淘汰或因成功被移除，此时无需记账
        val entry = entries[address] ?: return
        entry.inFlight = (entry.inFlight - 1).coerceAtLeast(0)
        when (outcome) {
            AuthAttemptOutcome.SUCCEEDED -> entries.remove(address)
            AuthAttemptOutcome.ABANDONED -> Unit
            AuthAttemptOutcome.FAILED -> recordFailure(entry, clock())
        }
    }

    @Synchronized
    fun trackedAddressCount(): Int = entries.size

    private fun recordFailure(entry: Entry, now: Long) {
        if (now - entry.windowStart > failWindowMillis) {
            entry.windowStart = now
            entry.failures = 0
        }
        entry.failures++
        if (entry.failures >= failLimit) {
            entry.lockedUntil = now + lockMillis
            entry.failures = 0
            entry.windowStart = now
        }
    }

    private fun insert(address: String, entry: Entry, now: Long) {
        if (entries.size >= maxEntries) {
            entries.values.removeAll {
                it.inFlight == 0 && it.lockedUntil <= now && now - it.windowStart > failWindowMillis
            }
        }
        if (entries.size >= maxEntries) {
            val eldest = entries.keys.iterator()
            eldest.next()
            eldest.remove()
        }
        entries[address] = entry
    }
}

private fun createWebJwt(secret: String): Pair<String, Long> {
    val now = System.currentTimeMillis()
    val expiresAt = now + WEB_JWT_TTL_MILLIS
    val token = WebJwt.sign(
        secret = secret,
        issuer = WEB_JWT_ISSUER,
        audience = WEB_JWT_AUDIENCE,
        subject = WEB_JWT_SUBJECT,
        issuedAtMillis = now,
        expiresAtMillis = expiresAt,
    )
    return token to expiresAt
}

private fun verifyWebJwt(token: String, secret: String): Boolean {
    return WebJwt.verify(
        token = token,
        secret = secret,
        issuer = WEB_JWT_ISSUER,
        audience = WEB_JWT_AUDIENCE,
        subject = WEB_JWT_SUBJECT,
    )
}

private fun extractBearerToken(authorizationHeader: String?): String? {
    if (authorizationHeader.isNullOrBlank()) return null
    val prefix = "Bearer "
    if (!authorizationHeader.startsWith(prefix, ignoreCase = true)) return null
    return authorizationHeader.substring(prefix.length).trim().takeIf { it.isNotEmpty() }
}

private fun extractAccessToken(authorizationHeader: String?, queryToken: String?): String? {
    return extractBearerToken(authorizationHeader)
        ?: queryToken?.trim()?.takeIf { it.isNotEmpty() }
}

private fun secureEquals(left: String, right: String): Boolean {
    return MessageDigest.isEqual(left.toByteArray(Charsets.UTF_8), right.toByteArray(Charsets.UTF_8))
}
