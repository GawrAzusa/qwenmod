package me.rerere.rikkahub.web

import android.content.Context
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
import java.net.InetAddress
import java.net.NetworkInterface
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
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
    filesManager: FilesManager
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
    // 以"同源"身份直接读 API）。只接受回环地址、本机网卡地址与 localhost。
    installWebHostGuard()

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
                val lockRemaining = WebAuthRateLimiter.lockRemainingMillis()
                if (lockRemaining > 0) {
                    call.respond(
                        HttpStatusCode.TooManyRequests,
                        ErrorResponse(
                            "Too many failed attempts, retry in ${lockRemaining / 1000}s",
                            HttpStatusCode.TooManyRequests.value
                        )
                    )
                    return@post
                }

                val settings = settingsStore.settingsFlow.value
                if (!settings.webServerJwtEnabled) {
                    throw BadRequestException("JWT auth is disabled")
                }

                val accessPassword = settings.webServerAccessPassword
                if (accessPassword.isBlank()) {
                    throw BadRequestException("Access password is not configured")
                }

                val request = call.receive<WebAuthTokenRequest>()
                if (!secureEquals(request.password, accessPassword)) {
                    WebAuthRateLimiter.recordFailure()
                    throw UnauthorizedException("Invalid password")
                }
                WebAuthRateLimiter.recordSuccess()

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
 * CORS 完全不参与，因此必须校验 Host。允许：localhost / 127.0.0.1 / [::1]
 * 以及本机网卡的地址（局域网访问习惯用法），其余一律 403。
 */
private fun Application.installWebHostGuard() {
    install(createApplicationPlugin("WebHostGuard") {
        onCall { call ->
            val hostHeader = call.request.headers[HttpHeaders.Host]
            if (!WebHostAllowList.isAllowed(hostHeader)) {
                call.respond(
                    HttpStatusCode.Forbidden,
                    ErrorResponse("Invalid Host header", HttpStatusCode.Forbidden.value)
                )
            }
        }
    })
}

private object WebHostAllowList {
    private val fixedHosts = setOf("localhost", "127.0.0.1", "::1", "0.0.0.0")

    // MOD r25.3 (W1)：设置页展示的 mDNS 地址是 http://rikkahub.local:<port>（NsdServiceRegistrar
    // 注册名 rikkahub，冲突时改叫 rikkahub-<n>），r25 的白名单只认 IP 和 localhost，导致该地址 403。
    private val mdnsHostPattern = Regex("^rikkahub(-\\d+)?\\.local$")

    @Volatile
    private var cachedLocalAddresses: Set<String> = emptySet()

    @Volatile
    private var cachedAt: Long = 0L

    fun isAllowed(hostHeader: String?): Boolean {
        if (hostHeader.isNullOrBlank()) return false
        val host = normalizeHost(hostHeader)
        if (host.isBlank()) return false
        if (host in fixedHosts) return true
        if (mdnsHostPattern.matches(host)) return true
        return host in localAddresses()
    }

    /** 去掉端口与 IPv6 方括号，返回小写主机名；IPv6 统一成 InetAddress 的规范写法 */
    private fun normalizeHost(hostHeader: String): String {
        var host = hostHeader.trim().lowercase()
        if (host.startsWith("[")) {
            val end = host.indexOf(']')
            if (end > 0) host = host.substring(1, end)
        } else if (host.count { it == ':' } == 1) {
            host = host.substringBefore(':')
        }
        return canonicalizeIpv6(host)
    }

    // MOD r25.3 (W5)：Host 头里的 IPv6 是压缩写法（[fe80::1]），网卡取到的 hostAddress 可能是
    // 展开写法，字面比较会误 403。两边都过一遍 InetAddress.hostAddress，统一成同一种文本形式。
    private fun canonicalizeIpv6(host: String): String {
        if (!host.contains(':')) return host
        val bare = host.substringBefore('%')
        return runCatching {
            InetAddress.getByName(bare).hostAddress?.substringBefore('%')?.lowercase() ?: bare
        }.getOrDefault(bare)
    }

    private fun localAddresses(): Set<String> {
        val now = System.currentTimeMillis()
        if (now - cachedAt < 30_000L) return cachedLocalAddresses
        val addresses = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { nic -> nic.inetAddresses.toList() }
                .mapNotNull { addr ->
                    val raw = addr.hostAddress?.substringBefore('%')?.lowercase() ?: return@mapNotNull null
                    canonicalizeIpv6(raw)
                }
                .toSet()
        }.getOrDefault(emptySet())
        cachedLocalAddresses = addresses
        cachedAt = now
        return addresses
    }
}

/** MOD r25 (F-RWEB-5)：登录失败窗口计数，超过阈值锁定一段时间 */
private object WebAuthRateLimiter {
    private val failures = AtomicInteger(0)

    @Volatile
    private var windowStart: Long = 0L

    @Volatile
    private var lockedUntil: Long = 0L

    fun lockRemainingMillis(): Long {
        val remaining = lockedUntil - System.currentTimeMillis()
        return if (remaining > 0) remaining else 0L
    }

    fun recordFailure() {
        val now = System.currentTimeMillis()
        if (now - windowStart > AUTH_FAIL_WINDOW_MILLIS) {
            windowStart = now
            failures.set(0)
        }
        if (failures.incrementAndGet() >= AUTH_FAIL_LIMIT) {
            lockedUntil = now + AUTH_LOCK_MILLIS
            failures.set(0)
            windowStart = now
        }
    }

    fun recordSuccess() {
        failures.set(0)
        windowStart = System.currentTimeMillis()
        lockedUntil = 0L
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
