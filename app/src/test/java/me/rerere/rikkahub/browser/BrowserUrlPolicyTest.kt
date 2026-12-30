package me.rerere.rikkahub.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger

class BrowserUrlPolicyTest {

    private fun ip(literal: String): InetAddress = InetAddress.getByName(literal)

    private fun fixedResolver(mapping: Map<String, List<InetAddress>>): BrowserDnsResolver =
        BrowserDnsResolver { host ->
            mapping[host.lowercase()]
                ?: throw UnknownHostException("No test DNS entry for $host")
        }

    @Test
    fun allowsPublicHttpAndHttpsUrlsAndBarePublicDomainNavigationInput() {
        val policy = BrowserUrlPolicy(
            dnsResolver = fixedResolver(
                mapOf(
                    "example.com" to listOf(ip("93.184.216.34")),
                    "docs.example.org" to listOf(ip("2606:2800:220:1:248:1893:25c8:1946")),
                ),
            ),
        )

        val httpsAllowed = policy.validate("https://example.com/path?q=1")
        assertTrue("Expected Allowed but got $httpsAllowed", httpsAllowed is BrowserUrlCheckResult.Allowed)
        assertEquals("https://example.com/path?q=1", (httpsAllowed as BrowserUrlCheckResult.Allowed).normalizedUrl)

        val httpAllowed = policy.validate("http://docs.example.org:8080/guide")
        assertTrue("Expected Allowed but got $httpAllowed", httpAllowed is BrowserUrlCheckResult.Allowed)

        val publicIpv4 = policy.validate("https://93.184.216.34/index.html")
        assertTrue("Expected public IPv4 literal allowed: $publicIpv4", publicIpv4 is BrowserUrlCheckResult.Allowed)

        val publicIpv6 = policy.validate("https://[2606:4700:4700::1111]/dns-query")
        assertTrue("Expected public IPv6 literal allowed: $publicIpv6", publicIpv6 is BrowserUrlCheckResult.Allowed)

        // Boundary public IPv4 neighbors outside 172.16/12 and 100.64/10
        assertTrue(policy.validate("https://172.15.255.254/") is BrowserUrlCheckResult.Allowed)
        assertTrue(policy.validate("https://172.32.0.1/") is BrowserUrlCheckResult.Allowed)
        assertTrue(policy.validate("https://100.63.255.254/") is BrowserUrlCheckResult.Allowed)
        assertTrue(policy.validate("https://100.128.0.1/") is BrowserUrlCheckResult.Allowed)

        // Bare domain auto-prefixes https:// ONLY in validateNavigationInput
        val bareDomain = policy.validateNavigationInput("example.com/search?q=rikkahub")
        assertTrue("Expected bare domain allowed in navigation input: $bareDomain", bareDomain is BrowserUrlCheckResult.Allowed)
        assertEquals("https://example.com/search?q=rikkahub", (bareDomain as BrowserUrlCheckResult.Allowed).normalizedUrl)
    }

    @Test
    fun blocksAllDisallowedSchemesAndNeverAutoPrefixesDangerousInputs() {
        val policy = BrowserUrlPolicy(
            dnsResolver = fixedResolver(mapOf("example.com" to listOf(ip("93.184.216.34")))),
        )
        val blockedSchemes = listOf(
            "file:///etc/passwd",
            "file:///sdcard/Download/secret.txt",
            "javascript:alert(document.cookie)",
            "JAVASCRIPT:fetch('http://127.0.0.1')",
            "content://com.android.contacts/contacts",
            "intent://scan/#Intent;scheme=zxing;package=com.google.zxing.client.android;end",
            "data:text/html,<script>alert(1)</script>",
            "blob:https://example.com/550e8400-e29b-41d4-a716-446655440000",
            "about:blank",
            "ftp://example.com/pub/file.txt",
            "ws://example.com/socket",
            "wss://example.com/socket",
            "chrome://settings",
            "mailto:user@example.com",
        )

        for (url in blockedSchemes) {
            val direct = policy.validate(url)
            assertTrue("Expected validate('$url') to be Blocked, got $direct", direct is BrowserUrlCheckResult.Blocked)
            assertEquals(
                "Expected DISALLOWED_SCHEME for '$url'",
                BrowserUrlCheckResult.ReasonCode.DISALLOWED_SCHEME,
                (direct as BrowserUrlCheckResult.Blocked).code,
            )

            val navInput = policy.validateNavigationInput(url)
            assertTrue("Expected validateNavigationInput('$url') to be Blocked", navInput is BrowserUrlCheckResult.Blocked)
        }

        assertTrue(policy.validateNavigationInput("") is BrowserUrlCheckResult.Blocked)
        assertTrue(policy.validateNavigationInput("   ") is BrowserUrlCheckResult.Blocked)
        assertTrue(policy.validateNavigationInput("/etc/passwd") is BrowserUrlCheckResult.Blocked)
        assertTrue(policy.validateNavigationInput("\\\\127.0.0.1\\share") is BrowserUrlCheckResult.Blocked)
    }

    @Test
    fun blocksLocalhostNamesCredentialsAndAuthorityConfusion() {
        val policy = BrowserUrlPolicy(
            dnsResolver = fixedResolver(
                mapOf(
                    "localhost" to listOf(ip("93.184.216.34")),
                    "api.localhost" to listOf(ip("93.184.216.34")),
                    "printer.local" to listOf(ip("93.184.216.34")),
                    "intranet" to listOf(ip("93.184.216.34")),
                    "example.com" to listOf(ip("93.184.216.34")),
                ),
            ),
        )

        val blockedUrls = listOf(
            "http://localhost/",
            "http://LOCALHOST:8080/api",
            "http://localhost./",
            "https://api.localhost/v1",
            "http://printer.local/",
            "http://router.home.arpa/",
            "http://ip6-localhost/",
            "http://ip6-loopback/",
            "http://intranet/admin",
            "https://user:pass@example.com/private",
            "https://admin@example.com/",
            "https://example.com\\@127.0.0.1/",
            "http://127.0.0.1%2eexample.com/",
        )

        for (url in blockedUrls) {
            val res = policy.validate(url)
            assertTrue("Expected '$url' to be Blocked, got $res", res is BrowserUrlCheckResult.Blocked)
        }
    }

    @Test
    fun blocksAllPrivateLoopbackLinkLocalCgnatMulticastAndNonCanonicalIpv4() {
        val policy = BrowserUrlPolicy(dnsResolver = fixedResolver(emptyMap()))

        val blockedIpv4Urls = listOf(
            // Unspecified 0.0.0.0/8
            "http://0.0.0.0/",
            "http://0.1.2.3:8080/",
            // Loopback 127.0.0.0/8
            "http://127.0.0.1/",
            "http://127.0.0.1:3000/debug",
            "http://127.255.255.254/",
            // Link-local & cloud metadata 169.254.0.0/16
            "http://169.254.169.254/latest/meta-data/",
            "http://169.254.0.1/",
            // RFC1918 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16
            "http://10.0.0.1/",
            "http://10.255.255.255/",
            "http://172.16.0.1/",
            "http://172.31.255.254/",
            "http://192.168.0.1/",
            "http://192.168.1.254:8443/",
            // CGNAT 100.64.0.0/10
            "http://100.64.0.1/",
            "http://100.100.100.200/latest/meta-data/",
            "http://100.127.255.254/",
            // IETF protocol assignments 192.0.0.0/24
            "http://192.0.0.1/",
            // Multicast 224.0.0.0/4 & Reserved/Broadcast 240.0.0.0/4
            "http://224.0.0.1/",
            "http://239.255.255.250/",
            "http://240.0.0.1/",
            "http://255.255.255.255/",
            // Non-canonical IPv4 encodings (octal, hex, decimal integer, shorthand, trailing dot)
            "http://0177.0.0.1/",
            "http://0x7f.0.0.1/",
            "http://0x7f000001/",
            "http://2130706433/",
            "http://127.1/",
            "http://127.0.0.1./",
        )

        for (url in blockedIpv4Urls) {
            val res = policy.validate(url)
            assertTrue("Expected '$url' to be Blocked, got $res", res is BrowserUrlCheckResult.Blocked)
        }
    }

    @Test
    fun blocksPrivateLoopbackLinkLocalUlaMulticastAndEmbeddedIpv4InIpv6() {
        val policy = BrowserUrlPolicy(dnsResolver = fixedResolver(emptyMap()))

        val blockedIpv6Urls = listOf(
            "http://[::]/",
            "http://[::1]/",
            "http://[::1]:8080/admin",
            "http://[fe80::1]/",
            "http://[febf::abcd]/",
            "http://[fe80::1%25wlan0]/",
            "http://[fc00::1]/",
            "http://[fd00:ec2::254]/latest/meta-data/",
            "http://[fec0::1]/",
            "http://[ff02::1]/",
            "http://[ff00::1]/",
            // IPv4-mapped / compatible / NAT64 / 6to4 / Teredo embedding non-public IPv4
            "http://[::ffff:127.0.0.1]/",
            "http://[::ffff:10.0.0.1]/",
            "http://[::ffff:169.254.169.254]/",
            "http://[::ffff:192.168.1.1]/",
            "http://[::ffff:100.64.0.1]/",
            "http://[64:ff9b::127.0.0.1]/",
            "http://[64:ff9b::10.0.0.1]/",
            "http://[2002:7f00:0001::1]/",
            "http://[2002:c0a8:0101::1]/",
            // Teredo with obfuscated client IP 127.0.0.1 (XOR 0xffff -> 80ff:fffe)
            "http://[2001:0000:5ef5:79fd:0000:0000:80ff:fffe]/",
        )

        for (url in blockedIpv6Urls) {
            val res = policy.validate(url)
            assertTrue("Expected IPv6 URL '$url' to be Blocked, got $res", res is BrowserUrlCheckResult.Blocked)
        }

        // Transition prefixes embedding a PUBLIC IPv4 (93.184.216.34) remain allowed
        assertTrue(policy.validate("http://[::ffff:93.184.216.34]/") is BrowserUrlCheckResult.Allowed)
        assertTrue(policy.validate("http://[64:ff9b::93.184.216.34]/") is BrowserUrlCheckResult.Allowed)
    }

    @Test
    fun enforcesDnsResolutionMultiRecordChecksAndDnsRebindingProtection() {
        val lookupStep = AtomicInteger(0)
        val rebindPolicy = BrowserUrlPolicy(
            dnsResolver = BrowserDnsResolver { host ->
                when (host) {
                    "mixed.example.com" -> listOf(ip("93.184.216.34"), ip("192.168.1.10"))
                    "ipv6-ula.example.com" -> listOf(ip("fd12:3456:789a::1"))
                    "empty.example.com" -> emptyList()
                    "rebind.attacker.test" -> {
                        if (lookupStep.getAndIncrement() == 0) {
                            listOf(ip("93.184.216.34"))
                        } else {
                            listOf(ip("169.254.169.254"))
                        }
                    }
                    else -> throw UnknownHostException("NXDOMAIN: $host")
                }
            },
        )

        val mixed = rebindPolicy.validate("https://mixed.example.com/")
        assertTrue(mixed is BrowserUrlCheckResult.Blocked)
        assertEquals(
            BrowserUrlCheckResult.ReasonCode.DISALLOWED_IP_ADDRESS,
            (mixed as BrowserUrlCheckResult.Blocked).code,
        )

        val ula = rebindPolicy.validate("https://ipv6-ula.example.com/")
        assertTrue(ula is BrowserUrlCheckResult.Blocked)
        assertEquals(
            BrowserUrlCheckResult.ReasonCode.DISALLOWED_IP_ADDRESS,
            (ula as BrowserUrlCheckResult.Blocked).code,
        )

        val empty = rebindPolicy.validate("https://empty.example.com/")
        assertTrue(empty is BrowserUrlCheckResult.Blocked)
        assertEquals(
            BrowserUrlCheckResult.ReasonCode.DNS_RESOLUTION_FAILED,
            (empty as BrowserUrlCheckResult.Blocked).code,
        )

        val nxdomain = rebindPolicy.validate("https://missing.example.com/")
        assertTrue(nxdomain is BrowserUrlCheckResult.Blocked)
        assertEquals(
            BrowserUrlCheckResult.ReasonCode.DNS_RESOLUTION_FAILED,
            (nxdomain as BrowserUrlCheckResult.Blocked).code,
        )

        // First lookup resolves to public IP -> Allowed; second lookup rebounds to 169.254.169.254 -> Blocked!
        val firstPass = rebindPolicy.validate("https://rebind.attacker.test/step1")
        assertTrue("First pass before rebind should be Allowed", firstPass is BrowserUrlCheckResult.Allowed)

        val reboundPass = rebindPolicy.validate("https://rebind.attacker.test/step1")
        assertTrue("Second pass after DNS rebind to 169.254.169.254 must be Blocked", reboundPass is BrowserUrlCheckResult.Blocked)
        assertEquals(
            BrowserUrlCheckResult.ReasonCode.DISALLOWED_IP_ADDRESS,
            (reboundPass as BrowserUrlCheckResult.Blocked).code,
        )
    }
}
