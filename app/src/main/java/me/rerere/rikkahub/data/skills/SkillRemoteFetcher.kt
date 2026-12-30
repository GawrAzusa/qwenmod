package me.rerere.rikkahub.data.skills

import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

fun interface SkillHostResolver {
    @Throws(UnknownHostException::class)
    fun lookup(hostname: String): List<InetAddress>

    companion object {
        val SYSTEM = SkillHostResolver { hostname ->
            InetAddress.getAllByName(hostname).toList()
        }
    }
}

internal object SsrfGuard {
    private val ipv4LiteralRegex = Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$")

    fun validateHttpsUrl(rawUrl: String): HttpUrl {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            throw SkillPackageSecurityException("URL 不能为空")
        }
        if (trimmed.any { it.isISOControl() || it == '\\' }) {
            throw SkillPackageSecurityException("URL 包含非法字符")
        }
        if (!trimmed.startsWith("https://", ignoreCase = true)) {
            throw SkillPackageSecurityException("远程技能导入仅允许 https:// 协议")
        }
        val url = trimmed.toHttpUrlOrNull()
            ?: throw SkillPackageFormatException("无效的 URL 格式: $trimmed")
        if (!url.scheme.equals("https", ignoreCase = true)) {
            throw SkillPackageSecurityException("远程技能导入仅允许 https:// 协议")
        }
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw SkillPackageSecurityException("不允许在 URL 中携带凭据信息")
        }

        val host = url.host.lowercase().removeSurrounding("[", "]")
        if (host.isBlank()) {
            throw SkillPackageSecurityException("URL 缺少有效主机名")
        }
        if (
            host == "localhost" ||
            host.endsWith(".localhost") ||
            host.endsWith(".local") ||
            host.endsWith(".internal")
        ) {
            throw SkillPackageSecurityException("禁止访问本地或内网主机名: $host")
        }
        if (':' in host || ipv4LiteralRegex.matches(host)) {
            val literalAddr = runCatching { InetAddress.getByName(host) }.getOrElse {
                throw SkillPackageSecurityException("无效的 IP 字面量地址: $host")
            }
            validatePublicAddress(literalAddr, host)
        } else if ('.' !in host) {
            throw SkillPackageSecurityException("禁止访问无公网域名的内网主机: $host")
        }
        return url
    }

    fun validatePublicAddress(address: InetAddress, label: String = address.hostAddress.orEmpty()) {
        if (
            address.isAnyLocalAddress ||
            address.isLoopbackAddress ||
            address.isLinkLocalAddress ||
            address.isSiteLocalAddress ||
            address.isMulticastAddress
        ) {
            throw SkillPackageSecurityException("SSRF 防护拦截：禁止连接非公网地址 ($label)")
        }

        val bytes = address.address
        when (bytes.size) {
            4 -> validateIpv4Bytes(bytes, 0, label)
            16 -> validateIpv6Bytes(bytes, label)
            else -> throw SkillPackageSecurityException("不支持的 IP 地址长度 ($label)")
        }
    }

    private fun validateIpv4Bytes(bytes: ByteArray, offset: Int, label: String) {
        val b0 = bytes[offset].toInt() and 0xFF
        val b1 = bytes[offset + 1].toInt() and 0xFF
        val b2 = bytes[offset + 2].toInt() and 0xFF

        val blocked = when {
            b0 == 0 -> true // 0.0.0.0/8
            b0 == 10 -> true // 10.0.0.0/8 RFC1918
            b0 == 100 && (b1 and 0xC0) == 64 -> true // 100.64.0.0/10 CGNAT
            b0 == 127 -> true // 127.0.0.0/8 loopback
            b0 == 169 && b1 == 254 -> true // 169.254.0.0/16 link-local & cloud metadata
            b0 == 172 && (b1 and 0xF0) == 16 -> true // 172.16.0.0/12 RFC1918
            b0 == 192 && b1 == 0 && b2 == 0 -> true // 192.0.0.0/24
            b0 == 192 && b1 == 0 && b2 == 2 -> true // 192.0.2.0/24 TEST-NET-1
            b0 == 192 && b1 == 168 -> true // 192.168.0.0/16 RFC1918
            b0 == 198 && (b1 and 0xFE) == 18 -> true // 198.18.0.0/15 benchmark
            b0 == 198 && b1 == 51 && b2 == 100 -> true // 198.51.100.0/24 TEST-NET-2
            b0 == 203 && b1 == 0 && b2 == 113 -> true // 203.0.113.0/24 TEST-NET-3
            b0 >= 224 -> true // 224.0.0.0/4 multicast & 240.0.0.0/4 reserved/broadcast
            else -> false
        }
        if (blocked) {
            throw SkillPackageSecurityException("SSRF 防护拦截：禁止连接私网或保留 IPv4 地址 ($label)")
        }
    }

    private fun validateIpv6Bytes(bytes: ByteArray, label: String) {
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF

        val allFirst12Zero = (0 until 12).all { bytes[it].toInt() == 0 }
        if (allFirst12Zero) {
            val allLast4Zero = (12 until 16).all { bytes[it].toInt() == 0 }
            val isLoopback = bytes[12].toInt() == 0 &&
                bytes[13].toInt() == 0 &&
                bytes[14].toInt() == 0 &&
                bytes[15].toInt() == 1
            if (allLast4Zero || isLoopback) {
                throw SkillPackageSecurityException("SSRF 防护拦截：禁止连接本地 IPv6 地址 ($label)")
            }
            validateIpv4Bytes(bytes, 12, label)
            return
        }

        val isIpv4Mapped = (0 until 10).all { bytes[it].toInt() == 0 } &&
            (bytes[10].toInt() and 0xFF) == 0xFF &&
            (bytes[11].toInt() and 0xFF) == 0xFF
        if (isIpv4Mapped) {
            validateIpv4Bytes(bytes, 12, label)
            return
        }

        val isIpv4Translated = (0 until 8).all { bytes[it].toInt() == 0 } &&
            (bytes[8].toInt() and 0xFF) == 0xFF &&
            (bytes[9].toInt() and 0xFF) == 0xFF &&
            bytes[10].toInt() == 0 &&
            bytes[11].toInt() == 0
        if (isIpv4Translated) {
            validateIpv4Bytes(bytes, 12, label)
            return
        }

        val isNat64 = b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B &&
            (4 until 12).all { bytes[it].toInt() == 0 }
        if (isNat64) {
            validateIpv4Bytes(bytes, 12, label)
            return
        }

        if (b0 == 0x20 && b1 == 0x02) {
            validateIpv4Bytes(bytes, 2, label)
            return
        }

        val blockedV6 = when {
            (b0 and 0xFE) == 0xFC -> true // fc00::/7 ULA
            b0 == 0xFE && (b1 and 0xC0) == 0x80 -> true // fe80::/10 link-local
            b0 == 0xFE && (b1 and 0xC0) == 0xC0 -> true // fec0::/10 site-local
            b0 == 0xFF -> true // ff00::/8 multicast
            b0 == 0x20 && b1 == 0x01 && b2 == 0x0D && b3 == 0xB8 -> true // 2001:db8::/32
            else -> false
        }
        if (blockedV6) {
            throw SkillPackageSecurityException("SSRF 防护拦截：禁止连接私网或保留 IPv6 地址 ($label)")
        }
    }
}

sealed class GitHubSkillTarget {
    data class RepoTree(
        val canonicalUrl: String,
        val owner: String,
        val repo: String,
        /** Ordered `(ref, subPath)` candidates to support refs containing slashes. */
        val refSubPathCandidates: List<Pair<String, String>>,
    ) : GitHubSkillTarget()

    data class DirectArchive(
        val archiveUrl: String,
        val owner: String? = null,
        val repo: String? = null,
        val ref: String? = null,
        val subPath: String = "",
        val stripArchiveRoot: Boolean = false,
    ) : GitHubSkillTarget()
}

object GitHubSkillUrlParser {
    private val safeSegmentRegex = Regex("^[A-Za-z0-9._-]+$")

    fun parse(rawUrl: String): GitHubSkillTarget {
        val url = SsrfGuard.validateHttpsUrl(rawUrl)
        val host = url.host.lowercase()
        val segments = url.pathSegments.filter { it.isNotEmpty() }

        return when (host) {
            "github.com", "www.github.com" -> parseGitHubWebUrl(url, segments)
            "codeload.github.com" -> parseCodeloadUrl(url, segments)
            "api.github.com" -> parseGitHubApiZipUrl(url, segments)
            else -> {
                if (segments.lastOrNull()?.endsWith(".zip", ignoreCase = true) == true) {
                    GitHubSkillTarget.DirectArchive(archiveUrl = url.toString())
                } else {
                    throw SkillPackageFormatException(
                        "不支持的技能包 URL：请输入 GitHub 仓库/子目录链接或 HTTPS .zip 归档链接"
                    )
                }
            }
        }
    }

    private fun parseGitHubWebUrl(url: HttpUrl, segments: List<String>): GitHubSkillTarget {
        if (segments.size < 2) {
            throw SkillPackageFormatException("GitHub URL 必须至少包含 owner 与 repo，例如 https://github.com/owner/repo")
        }
        val owner = validateOwnerOrRepo(segments[0], "owner")
        val rawRepo = segments[1].removeSuffix(".git")
        val repo = validateOwnerOrRepo(rawRepo, "repo")

        if (segments.size == 2) {
            return GitHubSkillTarget.RepoTree(
                canonicalUrl = "https://github.com/$owner/$repo",
                owner = owner,
                repo = repo,
                refSubPathCandidates = listOf("HEAD" to ""),
            )
        }

        return when (val action = segments[2]) {
            "tree", "blob" -> {
                val rest = segments.drop(3)
                if (rest.isEmpty()) {
                    GitHubSkillTarget.RepoTree(
                        canonicalUrl = "https://github.com/$owner/$repo",
                        owner = owner,
                        repo = repo,
                        refSubPathCandidates = listOf("HEAD" to ""),
                    )
                } else {
                    val trimmedRest = if (
                        action == "blob" &&
                        rest.size >= 2 &&
                        rest.last().equals("SKILL.md", ignoreCase = true)
                    ) {
                        rest.dropLast(1)
                    } else {
                        rest
                    }
                    validateSubPathSegments(trimmedRest)
                    val candidates = buildRefSubPathCandidates(trimmedRest)
                    GitHubSkillTarget.RepoTree(
                        canonicalUrl = url.toString().trimEnd('/'),
                        owner = owner,
                        repo = repo,
                        refSubPathCandidates = candidates,
                    )
                }
            }

            "archive" -> {
                val archiveTail = segments.drop(3).joinToString("/")
                if (archiveTail.isBlank()) {
                    throw SkillPackageFormatException("无效的 GitHub archive 链接: $url")
                }
                val ref = archiveTail
                    .removePrefix("refs/heads/")
                    .removePrefix("refs/tags/")
                    .removeSuffix(".zip")
                    .ifBlank { "HEAD" }
                GitHubSkillTarget.DirectArchive(
                    archiveUrl = url.toString(),
                    owner = owner,
                    repo = repo,
                    ref = ref,
                    stripArchiveRoot = true,
                )
            }

            else -> {
                if (segments.last().endsWith(".zip", ignoreCase = true)) {
                    GitHubSkillTarget.DirectArchive(
                        archiveUrl = url.toString(),
                        owner = owner,
                        repo = repo,
                        stripArchiveRoot = false,
                    )
                } else {
                    throw SkillPackageFormatException(
                        "不支持的 GitHub 路径类型 '/$action'，请使用仓库主页、/tree/<分支>/<目录> 或 .zip 归档链接"
                    )
                }
            }
        }
    }

    private fun parseCodeloadUrl(url: HttpUrl, segments: List<String>): GitHubSkillTarget {
        if (segments.size < 4 || (segments[2] != "zip" && segments[2] != "legacy.zip")) {
            throw SkillPackageFormatException("不支持的 codeload.github.com 链接: $url")
        }
        val owner = validateOwnerOrRepo(segments[0], "owner")
        val repo = validateOwnerOrRepo(segments[1].removeSuffix(".git"), "repo")
        val ref = segments.drop(3).joinToString("/")
            .removePrefix("refs/heads/")
            .removePrefix("refs/tags/")
            .ifBlank { "HEAD" }
        return GitHubSkillTarget.DirectArchive(
            archiveUrl = url.toString(),
            owner = owner,
            repo = repo,
            ref = ref,
            stripArchiveRoot = true,
        )
    }

    private fun parseGitHubApiZipUrl(url: HttpUrl, segments: List<String>): GitHubSkillTarget {
        if (segments.size < 4 || segments[0] != "repos" || segments[3] != "zipball") {
            throw SkillPackageFormatException("不支持的 api.github.com 链接: $url")
        }
        val owner = validateOwnerOrRepo(segments[1], "owner")
        val repo = validateOwnerOrRepo(segments[2].removeSuffix(".git"), "repo")
        val ref = segments.drop(4).joinToString("/").ifBlank { "HEAD" }
        return GitHubSkillTarget.DirectArchive(
            archiveUrl = url.toString(),
            owner = owner,
            repo = repo,
            ref = ref,
            stripArchiveRoot = true,
        )
    }

    private fun validateOwnerOrRepo(value: String, field: String): String {
        if (value.isBlank() || value == "." || value == ".." || !safeSegmentRegex.matches(value)) {
            throw SkillPackageFormatException("无效的 GitHub $field: '$value'")
        }
        return value
    }

    private fun validateSubPathSegments(segments: List<String>) {
        if (segments.any { it == "." || it == ".." || it.contains('\u0000') || it.contains('\\') }) {
            throw SkillPackageSecurityException("GitHub 子目录路径包含非法路径段")
        }
    }

    private fun buildRefSubPathCandidates(segments: List<String>): List<Pair<String, String>> {
        if (segments.size == 1) {
            return listOf(segments[0] to "")
        }
        val maxRefSegments = segments.size.coerceAtMost(3)
        return (1..maxRefSegments).map { refLen ->
            val ref = segments.take(refLen).joinToString("/")
            val subPath = segments.drop(refLen).joinToString("/")
            ref to subPath
        }
    }
}

class SkillRemoteFetcher(
    private val hostResolver: SkillHostResolver = SkillHostResolver.SYSTEM,
    baseClient: OkHttpClient? = null,
) {
    companion object {
        const val MAX_REDIRECTS = 5
        const val MAX_ARCHIVE_DOWNLOAD_BYTES: Long = 24L * 1024L * 1024L
        private const val USER_AGENT = "RikkaHub-SkillImporter/1.0"
    }

    private val ssrfSafeDns = Dns { hostname ->
        val resolved = hostResolver.lookup(hostname)
        if (resolved.isEmpty()) {
            throw UnknownHostException("无法解析主机名: $hostname")
        }
        resolved.forEach { addr ->
            SsrfGuard.validatePublicAddress(addr, "$hostname -> ${addr.hostAddress}")
        }
        resolved
    }

    private val client: OkHttpClient = (baseClient?.newBuilder() ?: OkHttpClient.Builder())
        .proxy(Proxy.NO_PROXY)
        .dns(ssrfSafeDns)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .build()

    fun downloadBytes(
        rawUrl: String,
        maxBytes: Long = MAX_ARCHIVE_DOWNLOAD_BYTES,
        acceptHeader: String = "application/octet-stream, application/zip, */*",
    ): ByteArray {
        var currentUrl = SsrfGuard.validateHttpsUrl(rawUrl)
        var redirectCount = 0

        while (true) {
            val request = Request.Builder()
                .url(currentUrl)
                .header("User-Agent", USER_AGENT)
                .header("Accept", acceptHeader)
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                val code = response.code
                if (code in listOf(301, 302, 303, 307, 308)) {
                    if (redirectCount >= MAX_REDIRECTS) {
                        throw SkillPackageSecurityException("远程下载重定向次数超过上限 ($MAX_REDIRECTS)")
                    }
                    val location = response.header("Location")?.trim()?.takeIf { it.isNotEmpty() }
                        ?: throw IOException("HTTP $code 响应缺少 Location 头")
                    val resolvedTarget = currentUrl.resolve(location)
                        ?: throw SkillPackageFormatException("无法解析重定向目标地址: $location")
                    currentUrl = SsrfGuard.validateHttpsUrl(resolvedTarget.toString())
                    redirectCount++
                    return@use
                }

                if ((code == 403 || code == 429) && response.header("X-RateLimit-Remaining") == "0") {
                    throw IOException("GitHub API 访问频率受限，请稍后重试或直接导入仓库 ZIP 包")
                }
                if (code == 404) {
                    throw SkillRemoteNotFoundException("未找到远程技能包资源 (HTTP 404): $currentUrl")
                }
                if (code !in 200..299) {
                    throw IOException("远程技能包下载失败 (HTTP $code)")
                }

                val body = response.body ?: throw IOException("远程响应体为空")
                val declaredLen = body.contentLength()
                if (declaredLen > maxBytes) {
                    throw SkillPackageQuotaException(
                        "远程技能包大小 (${declaredLen} B) 超过安全上限 (${maxBytes} B)"
                    )
                }

                return body.byteStream().use { input ->
                    val out = ByteArrayOutputStream(
                        if (declaredLen in 1..maxBytes) declaredLen.toInt() else 32 * 1024
                    )
                    val buffer = ByteArray(8 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > maxBytes) {
                            throw SkillPackageQuotaException(
                                "远程技能包下载流超过安全上限 (${maxBytes} B)"
                            )
                        }
                        out.write(buffer, 0, read)
                    }
                    out.toByteArray()
                }
            }
        }
    }
}

class SkillRemoteNotFoundException(message: String) : IOException(message)
