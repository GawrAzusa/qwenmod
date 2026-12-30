package me.rerere.rikkahub.browser

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Injectable DNS resolver used by [BrowserUrlPolicy].
 *
 * The default [SYSTEM] resolver executes OS DNS resolution on a daemon worker thread with a
 * bounded 3-second timeout so synchronous WebView callbacks (such as `shouldOverrideUrlLoading`
 * on the Android main thread) never trigger `NetworkOnMainThreadException` or stall UI rendering.
 */
fun interface BrowserDnsResolver {
    @Throws(UnknownHostException::class)
    fun lookup(hostname: String): List<InetAddress>

    companion object {
        private const val SYSTEM_DNS_TIMEOUT_SECONDS = 3L

        private val dnsExecutor by lazy {
            Executors.newCachedThreadPool { runnable ->
                Thread(runnable, "rikkahub-browser-dns").apply {
                    isDaemon = true
                }
            }
        }

        val SYSTEM: BrowserDnsResolver = BrowserDnsResolver { hostname ->
            val future = dnsExecutor.submit<List<InetAddress>> {
                InetAddress.getAllByName(hostname).toList()
            }
            try {
                future.get(SYSTEM_DNS_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } catch (e: ExecutionException) {
                val cause = e.cause
                if (cause is UnknownHostException) throw cause
                throw UnknownHostException("DNS lookup failed for $hostname: ${cause?.message ?: e.message}")
            } catch (_: TimeoutException) {
                future.cancel(true)
                throw UnknownHostException("DNS lookup timed out for $hostname")
            } catch (e: InterruptedException) {
                future.cancel(true)
                Thread.currentThread().interrupt()
                throw UnknownHostException("DNS lookup interrupted for $hostname")
            }
        }
    }
}

sealed class BrowserUrlCheckResult {
    enum class ReasonCode {
        EMPTY_OR_MALFORMED,
        DISALLOWED_SCHEME,
        CREDENTIALS_DISALLOWED,
        DISALLOWED_HOST,
        NON_CANONICAL_IP_LITERAL,
        DNS_RESOLUTION_FAILED,
        DISALLOWED_IP_ADDRESS,
    }

    data class Allowed(
        val normalizedUrl: String,
        val host: String,
        val resolvedAddresses: List<InetAddress>,
    ) : BrowserUrlCheckResult()

    data class Blocked(
        val reason: String,
        val code: ReasonCode,
    ) : BrowserUrlCheckResult()
}

/**
 * Strict SSRF & scheme policy for the background offscreen automated browser (`web_browser`).
 *
 * Allows ONLY public `http://` and `https://` destinations. Blocks:
 * - Non-HTTP(S) schemes (`file://`, `javascript:`, `content://`, `intent://`, `data:`, `blob:`, `about:`, etc.)
 * - Embedded URL credentials (`user:pass@host`) and backslash authority confusion
 * - Localhost names (`localhost`, `*.localhost`, `*.local`, `ip6-localhost`, `ip6-loopback`) and IPv6 zone IDs (`%`)
 * - Non-canonical IPv4 encodings (octal `0177.0.0.1`, hex `0x7f000001`, decimal `2130706433`, shorthand `127.1`)
 * - Loopback (`127.0.0.0/8`, `::1`), unspecified (`0.0.0.0/8`, `::`), link-local (`169.254.0.0/16`, `fe80::/10`),
 *   RFC1918 private networks (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`), CGNAT (`100.64.0.0/10`),
 *   IPv6 unique-local (`fc00::/7`), site-local (`fec0::/10`), multicast/reserved/broadcast (`224.0.0.0/4`,
 *   `240.0.0.0/4`, `ff00::/8`), and private IPv4 embedded in IPv6 transition prefixes (`::ffff:0:0/96`,
 *   `::/96`, `64:ff9b::/96`, `2002::/16`, `2001:0000::/32`).
 */
class BrowserUrlPolicy(
    private val dnsResolver: BrowserDnsResolver = BrowserDnsResolver.SYSTEM,
) {
    /**
     * Normalizes user/model navigation input when a bare public domain like `example.com/docs`
     * is supplied without a scheme, then runs full [validate] checks.
     *
     * Inputs that already carry any scheme (`javascript:`, `file:`, `data:`, `blob:`, `http:`, etc.)
     * or start with `/` or `\` are never auto-prefixed.
     */
    fun validateNavigationInput(rawInput: String?): BrowserUrlCheckResult {
        val trimmed = rawInput?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            return BrowserUrlCheckResult.Blocked(
                reason = "URL must not be empty",
                code = BrowserUrlCheckResult.ReasonCode.EMPTY_OR_MALFORMED,
            )
        }
        val candidate = if (shouldPrependHttps(trimmed)) {
            "https://$trimmed"
        } else {
            trimmed
        }
        return validate(candidate)
    }

    /**
     * Validates an explicit URL string against scheme, host syntax, DNS, and public IP rules.
     */
    fun validate(rawUrl: String?): BrowserUrlCheckResult {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.length > MAX_URL_LENGTH) {
            return BrowserUrlCheckResult.Blocked(
                reason = "URL is empty or exceeds maximum length",
                code = BrowserUrlCheckResult.ReasonCode.EMPTY_OR_MALFORMED,
            )
        }
        if (trimmed.any { it.code <= 0x1F || it.code == 0x7F || it.isWhitespace() }) {
            return BrowserUrlCheckResult.Blocked(
                reason = "URL contains illegal whitespace or control characters",
                code = BrowserUrlCheckResult.ReasonCode.EMPTY_OR_MALFORMED,
            )
        }

        val schemeMatch = SCHEME_PREFIX_REGEX.find(trimmed)
            ?: return BrowserUrlCheckResult.Blocked(
                reason = "URL must explicitly use http:// or https:// scheme",
                code = BrowserUrlCheckResult.ReasonCode.DISALLOWED_SCHEME,
            )
        val scheme = schemeMatch.groupValues[1].lowercase()
        if (scheme != "http" && scheme != "https") {
            return BrowserUrlCheckResult.Blocked(
                reason = "Disallowed URL scheme '$scheme:'; only public http:// and https:// URLs are permitted",
                code = BrowserUrlCheckResult.ReasonCode.DISALLOWED_SCHEME,
            )
        }
        if (!trimmed.regionMatches(scheme.length, "://", 0, 3)) {
            return BrowserUrlCheckResult.Blocked(
                reason = "Malformed $scheme URL: missing '://'",
                code = BrowserUrlCheckResult.ReasonCode.EMPTY_OR_MALFORMED,
            )
        }

        val afterScheme = trimmed.substring(scheme.length + 3)
        val authorityEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#')).let {
            if (it == -1) afterScheme.length else it
        }
        val rawAuthority = afterScheme.substring(0, authorityEnd)
        if (rawAuthority.isEmpty() || '\\' in rawAuthority) {
            return BrowserUrlCheckResult.Blocked(
                reason = "Malformed URL authority",
                code = BrowserUrlCheckResult.ReasonCode.EMPTY_OR_MALFORMED,
            )
        }
        if ('@' in rawAuthority) {
            return BrowserUrlCheckResult.Blocked(
                reason = "Embedded credentials in URL authority are disallowed",
                code = BrowserUrlCheckResult.ReasonCode.CREDENTIALS_DISALLOWED,
            )
        }
        if ('%' in rawAuthority) {
            return BrowserUrlCheckResult.Blocked(
                reason = "Percent-encoded characters or IPv6 zone identifiers in host authority are disallowed",
                code = BrowserUrlCheckResult.ReasonCode.DISALLOWED_HOST,
            )
        }

        val rawHost = extractHostFromAuthority(rawAuthority)
            ?: return BrowserUrlCheckResult.Blocked(
                reason = "Malformed host in URL authority",
                code = BrowserUrlCheckResult.ReasonCode.EMPTY_OR_MALFORMED,
            )

        // Reject non-canonical IPv4 literals (octal 0177.0.0.1, hex 0x7f.0.0.1, single-int 2130706433, shorthand 127.1)
        // BEFORE WHATWG/OkHttp normalization to eliminate parser-differential SSRF bypasses.
        if (!rawHost.startsWith("[") && looksLikeNumericOrHexIpv4Attempt(rawHost) && !isCanonicalIpv4Literal(rawHost)) {
            return BrowserUrlCheckResult.Blocked(
                reason = "Non-canonical numeric/hex/octal IPv4 literal '$rawHost' is disallowed",
                code = BrowserUrlCheckResult.ReasonCode.NON_CANONICAL_IP_LITERAL,
            )
        }

        val parsed = trimmed.toHttpUrlOrNull()
            ?: return BrowserUrlCheckResult.Blocked(
                reason = "Malformed HTTP(S) URL",
                code = BrowserUrlCheckResult.ReasonCode.EMPTY_OR_MALFORMED,
            )
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
            return BrowserUrlCheckResult.Blocked(
                reason = "Embedded credentials in URL are disallowed",
                code = BrowserUrlCheckResult.ReasonCode.CREDENTIALS_DISALLOWED,
            )
        }

        // Also cross-check with java.net.URI when strict ASCII URI to prevent authority discrepancies.
        runCatching { URI(parsed.toString()) }.getOrNull()?.let { uri ->
            if (uri.rawUserInfo != null) {
                return BrowserUrlCheckResult.Blocked(
                    reason = "Embedded URI userInfo is disallowed",
                    code = BrowserUrlCheckResult.ReasonCode.CREDENTIALS_DISALLOWED,
                )
            }
        }

        val canonicalHost = parsed.host.trimEnd('.').lowercase()
        if (canonicalHost.isEmpty() || isBlockedHostname(canonicalHost)) {
            return BrowserUrlCheckResult.Blocked(
                reason = "Access to local/internal host '$canonicalHost' is blocked",
                code = BrowserUrlCheckResult.ReasonCode.DISALLOWED_HOST,
            )
        }

        val isIpv6Literal = ':' in canonicalHost
        val isIpv4Literal = !isIpv6Literal && isCanonicalIpv4Literal(canonicalHost)
        if (!isIpv6Literal && !isIpv4Literal && '.' !in canonicalHost) {
            return BrowserUrlCheckResult.Blocked(
                reason = "Unqualified single-label hostname '$canonicalHost' is blocked",
                code = BrowserUrlCheckResult.ReasonCode.DISALLOWED_HOST,
            )
        }

        val addresses = try {
            when {
                isIpv4Literal -> listOf(parseCanonicalIpv4(canonicalHost))
                isIpv6Literal -> listOf(InetAddress.getByName("[$canonicalHost]"))
                else -> dnsResolver.lookup(canonicalHost)
            }
        } catch (e: UnknownHostException) {
            return BrowserUrlCheckResult.Blocked(
                reason = "DNS resolution failed for '$canonicalHost': ${e.message ?: "unknown host"}",
                code = BrowserUrlCheckResult.ReasonCode.DNS_RESOLUTION_FAILED,
            )
        } catch (e: Exception) {
            return BrowserUrlCheckResult.Blocked(
                reason = "Failed to resolve host '$canonicalHost': ${e.message ?: "invalid address"}",
                code = BrowserUrlCheckResult.ReasonCode.DNS_RESOLUTION_FAILED,
            )
        }

        if (addresses.isEmpty()) {
            return BrowserUrlCheckResult.Blocked(
                reason = "DNS resolution returned no addresses for '$canonicalHost'",
                code = BrowserUrlCheckResult.ReasonCode.DNS_RESOLUTION_FAILED,
            )
        }

        val blockedAddress = addresses.firstOrNull { !isPublicInetAddress(it) }
        if (blockedAddress != null) {
            return BrowserUrlCheckResult.Blocked(
                reason = "Blocked non-public IP address ${blockedAddress.hostAddress} for host '$canonicalHost'",
                code = BrowserUrlCheckResult.ReasonCode.DISALLOWED_IP_ADDRESS,
            )
        }

        return BrowserUrlCheckResult.Allowed(
            normalizedUrl = parsed.toString(),
            host = canonicalHost,
            resolvedAddresses = addresses,
        )
    }

    companion object {
        private const val MAX_URL_LENGTH = 8_192
        private val SCHEME_PREFIX_REGEX = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*):")

        private val BLOCKED_EXACT_HOSTS = setOf(
            "localhost",
            "localhost.localdomain",
            "ip6-localhost",
            "ip6-loopback",
            "broadcasthost",
            "local",
        )

        private val BLOCKED_HOST_SUFFIXES = listOf(
            ".localhost",
            ".local",
            ".localdomain",
            ".home.arpa",
        )

        private fun shouldPrependHttps(trimmed: String): Boolean {
            if (SCHEME_PREFIX_REGEX.containsMatchIn(trimmed)) return false
            if (trimmed.startsWith("/") || trimmed.startsWith("\\")) return false
            if (trimmed.any { it.isWhitespace() || it.code <= 0x1F }) return false
            val hostPart = trimmed.substringBefore('/').substringBefore('?').substringBefore('#').substringBefore(':')
            if (hostPart.isEmpty() || '.' !in hostPart) return false
            if (looksLikeNumericOrHexIpv4Attempt(hostPart)) return false
            return true
        }

        private fun extractHostFromAuthority(authority: String): String? {
            if (authority.startsWith("[")) {
                val closeIdx = authority.indexOf(']')
                if (closeIdx <= 1) return null
                val rest = authority.substring(closeIdx + 1)
                if (rest.isNotEmpty() && (!rest.startsWith(":") || rest.substring(1).toIntOrNull() == null)) {
                    return null
                }
                return authority.substring(0, closeIdx + 1)
            }
            val colonCount = authority.count { it == ':' }
            if (colonCount > 1) return null
            val host = if (colonCount == 1) {
                val portStr = authority.substringAfter(':')
                if (portStr.isNotEmpty() && portStr.toIntOrNull() == null) return null
                authority.substringBefore(':')
            } else {
                authority
            }
            return host.takeIf { it.isNotEmpty() }
        }

        private fun isBlockedHostname(host: String): Boolean {
            if (host in BLOCKED_EXACT_HOSTS) return true
            if ('%' in host) return true
            return BLOCKED_HOST_SUFFIXES.any { host.endsWith(it) }
        }

        /**
         * Detects hostnames made purely of dot-separated decimal/octal/hex numeric labels
         * (e.g. `127.0.0.1`, `0177.0.0.1`, `0x7f.0.0.1`, `0x7f000001`, `2130706433`, `127.1`).
         */
        internal fun looksLikeNumericOrHexIpv4Attempt(host: String): Boolean {
            val cleaned = host.trimEnd('.')
            if (cleaned.isEmpty()) return false
            val parts = cleaned.split('.')
            if (parts.any { it.isEmpty() }) return false
            return parts.all { part ->
                part.all { it.isDigit() } ||
                    ((part.startsWith("0x", ignoreCase = true)) &&
                        part.length > 2 &&
                        part.drop(2).all { it.isDigit() || it.lowercaseChar() in 'a'..'f' })
            }
        }

        /**
         * Strict canonical dotted-quad decimal IPv4 literal: 4 octets `0..255` with no leading zeros.
         */
        internal fun isCanonicalIpv4Literal(host: String): Boolean {
            val parts = host.split('.')
            if (parts.size != 4) return false
            for (part in parts) {
                if (part.isEmpty() || part.length > 3 || !part.all { it.isDigit() }) return false
                if (part.length > 1 && part.startsWith('0')) return false
                val value = part.toIntOrNull() ?: return false
                if (value !in 0..255) return false
            }
            return true
        }

        private fun parseCanonicalIpv4(host: String): InetAddress {
            val bytes = host.split('.').map { it.toInt().toByte() }.toByteArray()
            return InetAddress.getByAddress(host, bytes)
        }

        fun isPublicInetAddress(address: InetAddress): Boolean {
            val raw = address.address ?: return false
            return when (raw.size) {
                4 -> isPublicIpv4Bytes(
                    raw[0].toInt() and 0xFF,
                    raw[1].toInt() and 0xFF,
                    raw[2].toInt() and 0xFF,
                    raw[3].toInt() and 0xFF,
                )
                16 -> isPublicIpv6Bytes(raw)
                else -> false
            }
        }

        internal fun isPublicIpv4Bytes(a: Int, b: Int, c: Int, d: Int): Boolean {
            // 0.0.0.0/8 ("this" / unspecified network)
            if (a == 0) return false
            // 10.0.0.0/8 (RFC1918 private)
            if (a == 10) return false
            // 100.64.0.0/10 (RFC6598 CGNAT / Shared Address Space)
            if (a == 100 && b in 64..127) return false
            // 127.0.0.0/8 (Loopback)
            if (a == 127) return false
            // 169.254.0.0/16 (Link-local / cloud instance metadata)
            if (a == 169 && b == 254) return false
            // 172.16.0.0/12 (RFC1918 private: 172.16.0.0 - 172.31.255.255)
            if (a == 172 && b in 16..31) return false
            // 192.0.0.0/24 (IETF Protocol Assignments)
            if (a == 192 && b == 0 && c == 0) return false
            // 192.168.0.0/16 (RFC1918 private)
            if (a == 192 && b == 168) return false
            // 224.0.0.0/4 (Multicast 224..239) and 240.0.0.0/4 (Reserved / Broadcast 240..255)
            if (a >= 224) return false
            // Explicit check against 255.255.255.255 (already covered by a >= 224, kept for clarity)
            if (a == 255 && b == 255 && c == 255 && d == 255) return false
            return true
        }

        internal fun isPublicIpv6Bytes(bytes: ByteArray): Boolean {
            require(bytes.size == 16)
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF

            // Unspecified ::/128 and Loopback ::1/128 and IPv4-compatible ::/96
            val first10Zero = (0 until 10).all { bytes[it].toInt() == 0 }
            val bytes10And11Zero = bytes[10].toInt() == 0 && bytes[11].toInt() == 0
            val bytes10And11Ffff = (bytes[10].toInt() and 0xFF) == 0xFF && (bytes[11].toInt() and 0xFF) == 0xFF

            if (first10Zero && bytes10And11Zero) {
                val b12 = bytes[12].toInt() and 0xFF
                val b13 = bytes[13].toInt() and 0xFF
                val b14 = bytes[14].toInt() and 0xFF
                val b15 = bytes[15].toInt() and 0xFF
                // :: (unspecified) or ::1 (loopback)
                if (b12 == 0 && b13 == 0 && b14 == 0 && (b15 == 0 || b15 == 1)) {
                    return false
                }
                // Deprecated IPv4-compatible IPv6 address ::a.b.c.d
                return isPublicIpv4Bytes(b12, b13, b14, b15)
            }

            // IPv4-mapped IPv6 ::ffff:a.b.c.d (::ffff:0:0/96)
            if (first10Zero && bytes10And11Ffff) {
                return isPublicIpv4Bytes(
                    bytes[12].toInt() and 0xFF,
                    bytes[13].toInt() and 0xFF,
                    bytes[14].toInt() and 0xFF,
                    bytes[15].toInt() and 0xFF,
                )
            }

            // IPv4-translated ::ffff:0:a.b.c.d (RFC 2765, 0:0:0:0:ffff:0:a.b.c.d)
            if ((0 until 8).all { bytes[it].toInt() == 0 } &&
                (bytes[8].toInt() and 0xFF) == 0xFF &&
                (bytes[9].toInt() and 0xFF) == 0xFF &&
                bytes10And11Zero
            ) {
                return isPublicIpv4Bytes(
                    bytes[12].toInt() and 0xFF,
                    bytes[13].toInt() and 0xFF,
                    bytes[14].toInt() and 0xFF,
                    bytes[15].toInt() and 0xFF,
                )
            }

            // NAT64 well-known prefix 64:ff9b::/96 and local-use 64:ff9b:1::/48
            if (b0 == 0x00 && b1 == 0x64 &&
                (bytes[2].toInt() and 0xFF) == 0xFF &&
                (bytes[3].toInt() and 0xFF) == 0x9B
            ) {
                val isWellKnown96 = (4 until 12).all { bytes[it].toInt() == 0 }
                val isLocal48 = bytes[4].toInt() == 0 && (bytes[5].toInt() and 0xFF) == 0x01
                if (isWellKnown96 || isLocal48) {
                    return isPublicIpv4Bytes(
                        bytes[12].toInt() and 0xFF,
                        bytes[13].toInt() and 0xFF,
                        bytes[14].toInt() and 0xFF,
                        bytes[15].toInt() and 0xFF,
                    )
                }
            }

            // Discard-only prefix 100::/64
            if (b0 == 0x01 && b1 == 0x00 && (2 until 8).all { bytes[it].toInt() == 0 }) {
                return false
            }

            // 6to4 2002::/16 embeds IPv4 address in bytes 2..5
            if (b0 == 0x20 && b1 == 0x02) {
                return isPublicIpv4Bytes(
                    bytes[2].toInt() and 0xFF,
                    bytes[3].toInt() and 0xFF,
                    bytes[4].toInt() and 0xFF,
                    bytes[5].toInt() and 0xFF,
                )
            }

            // Teredo 2001:0000::/32 embeds obfuscated (XOR 0xFF) client IPv4 in bytes 12..15
            // and Teredo server IPv4 in bytes 4..7
            if (b0 == 0x20 && b1 == 0x01 && bytes[2].toInt() == 0 && bytes[3].toInt() == 0) {
                val serverOk = isPublicIpv4Bytes(
                    bytes[4].toInt() and 0xFF,
                    bytes[5].toInt() and 0xFF,
                    bytes[6].toInt() and 0xFF,
                    bytes[7].toInt() and 0xFF,
                )
                val clientOk = isPublicIpv4Bytes(
                    (bytes[12].toInt() and 0xFF) xor 0xFF,
                    (bytes[13].toInt() and 0xFF) xor 0xFF,
                    (bytes[14].toInt() and 0xFF) xor 0xFF,
                    (bytes[15].toInt() and 0xFF) xor 0xFF,
                )
                return serverOk && clientOk
            }

            // Unique Local Address (ULA) fc00::/7 (fc00..fdff)
            if ((b0 and 0xFE) == 0xFC) return false

            // Link-local fe80::/10 (fe80..febf)
            if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return false

            // Deprecated Site-local fec0::/10 (fec0..feff)
            if (b0 == 0xFE && (b1 and 0xC0) == 0xC0) return false

            // Multicast ff00::/8
            if (b0 == 0xFF) return false

            return true
        }
    }
}
