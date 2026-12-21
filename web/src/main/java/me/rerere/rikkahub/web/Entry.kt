package me.rerere.rikkahub.web

import io.ktor.http.HttpHeaders
import io.ktor.server.application.Application
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.http.content.singlePageApplication
import io.ktor.server.http.content.staticResources
import io.ktor.server.plugins.compression.Compression
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.plugins.defaultheaders.DefaultHeaders
import io.ktor.server.response.header
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE

/**
 * MOD r25 (F-RWEB-20 / F-RWEB-21)：Web UI 的安全响应头。
 * - frame-ancestors/object-src：禁止被嵌套与插件注入，降低同源脚本执行后的横向面；
 * - script-src 'self'：只跑打包进 APK 的脚本（Vite 产物无内联脚本也不需要 eval）；
 * - connect-src 'self'：SSE / fetch 只能打自己的 API。
 */
private const val WEB_CSP =
    "default-src 'self'; " +
        // esm.sh 是 Mermaid 预览 iframe 的唯一外部依赖（沙箱内不透明来源，无同源权限）
        // MOD r25.4：React Router SPA 的 index.html 自带 3 段内联引导脚本（__reactRouterContext /
        // 模块 import），r25 的 script-src 'self' 把它们全拦了，页面一直停在 HydrateFallback 三个点。
        // 必须放行 'unsafe-inline'；其余仍只允许自身与 esm.sh。
        "script-src 'self' 'unsafe-inline' https://esm.sh; " +
        "style-src 'self' 'unsafe-inline'; " +
        "img-src 'self' data: blob: https:; " +
        "media-src 'self' blob: data:; " +
        "font-src 'self' data:; " +
        "connect-src 'self' https://esm.sh; " +
        "frame-src 'self'; " +
        "frame-ancestors 'none'; " +
        "object-src 'none'; " +
        "base-uri 'none'; " +
        "form-action 'self'"

fun startWebServer(
    port: Int = 8080,
    host: String = "0.0.0.0",
    module: suspend Application.() -> Unit
): EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration> {
    return embeddedServer(CIO, port = port, host = host, module = {
        install(Compression)
        install(CORS) {
            allowHeader(HttpHeaders.ContentType)
            allowHeader(HttpHeaders.Authorization)
            allowNonSimpleContentTypes = true
            // MOD r25 (F-RWEB-1)：原来 anyHost() 让任意网页都能跨域读写 API
            // （/api/events 会下发整份设置，含 API Key / WebDAV / S3 凭据）。
            // Web UI 由同一端口提供，本身同源、不需要 CORS；这里只额外放行本机回环，
            // 其余来源一律不返回 CORS 头，浏览器读不到响应，预检写请求也发不出去。
            allowHost("127.0.0.1:$port", schemes = listOf("http"))
            allowHost("localhost:$port", schemes = listOf("http"))
            allowHost("[::1]:$port", schemes = listOf("http"))
            anyMethod()
        }
        install(SSE)
        install(DefaultHeaders)
        // MOD r25：用 ApplicationPlugin 挂安全头（intercept 在 embeddedServer 的 module 里
        // 拿不到 call，改用 onCall 钩子）
        install(createApplicationPlugin("SecurityHeaders") {
            onCall { call ->
                call.response.header("Content-Security-Policy", WEB_CSP)
                call.response.header("X-Frame-Options", "DENY")
                call.response.header("X-Content-Type-Options", "nosniff")
                call.response.header("Referrer-Policy", "no-referrer")
            }
        })
        routing {
            staticResources("/", "static") {
                default("index.html")
                enableAutoHeadResponse()
                singlePageApplication()
            }
        }
        module()
    })
}
