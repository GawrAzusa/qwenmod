package me.rerere.rikkahub.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class WebHostHeaderTest {
    @Test
    fun `strips port from hostname and ipv4`() {
        assertEquals("rikkahub.local", normalizeHostHeader("RikkaHub.local:8080"))
        assertEquals("192.168.1.5", normalizeHostHeader("192.168.1.5:8080"))
        assertEquals("localhost", normalizeHostHeader("localhost"))
    }

    @Test
    fun `strips trailing dot of fully qualified mdns name`() {
        assertEquals("rikkahub.local", normalizeHostHeader("rikkahub.local.:8080"))
    }

    @Test
    fun `unwraps bracketed ipv6 with port and zone id`() {
        assertEquals("::1", normalizeHostHeader("[::1]:8080"))
        assertEquals("fe80::1", normalizeHostHeader("[fe80::1%25wlan0]:8080"))
        assertEquals("fe80::abcd", normalizeHostHeader("[FE80::ABCD]"))
    }

    @Test
    fun `keeps bare ipv6 intact`() {
        assertEquals("::1", normalizeHostHeader("::1"))
    }

    @Test
    fun `rejects blank or malformed host`() {
        assertNull(normalizeHostHeader(null))
        assertNull(normalizeHostHeader("   "))
        assertNull(normalizeHostHeader("[::1"))
        assertNull(normalizeHostHeader(":8080"))
    }
}

class WebAuthRateLimiterTest {
    private var now = 1_000_000L

    private fun limiter(maxEntries: Int = 1024) = WebAuthRateLimiter(
        failWindowMillis = 60_000,
        failLimit = 3,
        lockMillis = 30_000,
        maxEntries = maxEntries,
        clock = { now },
    )

    private fun WebAuthRateLimiter.fail(address: String) {
        assertEquals(AuthAttemptDecision.Admitted, tryBeginAttempt(address))
        finishAttempt(address, AuthAttemptOutcome.FAILED)
    }

    @Test
    fun `locks only the address that keeps failing`() {
        val limiter = limiter()
        repeat(3) { limiter.fail("10.0.0.2") }

        assertEquals(AuthAttemptDecision.Rejected(30_000L), limiter.tryBeginAttempt("10.0.0.2"))
        assertEquals(AuthAttemptDecision.Admitted, limiter.tryBeginAttempt("10.0.0.3"))
    }

    @Test
    fun `lock expires after lock duration`() {
        val limiter = limiter()
        repeat(3) { limiter.fail("10.0.0.2") }
        now += 30_001
        assertEquals(AuthAttemptDecision.Admitted, limiter.tryBeginAttempt("10.0.0.2"))
    }

    @Test
    fun `failures outside the window do not accumulate`() {
        val limiter = limiter()
        repeat(2) { limiter.fail("10.0.0.2") }
        now += 60_001
        limiter.fail("10.0.0.2")
        assertEquals(AuthAttemptDecision.Admitted, limiter.tryBeginAttempt("10.0.0.2"))
    }

    @Test
    fun `success resets the address counter`() {
        val limiter = limiter()
        repeat(2) { limiter.fail("10.0.0.2") }
        limiter.tryBeginAttempt("10.0.0.2")
        limiter.finishAttempt("10.0.0.2", AuthAttemptOutcome.SUCCEEDED)
        repeat(2) { limiter.fail("10.0.0.2") }
        assertEquals(AuthAttemptDecision.Admitted, limiter.tryBeginAttempt("10.0.0.2"))
    }

    @Test
    fun `concurrent attempts cannot exceed the failure limit before any of them finishes`() {
        val limiter = limiter()
        val decisions = List(10) { limiter.tryBeginAttempt("10.0.0.2") }

        assertEquals(3, decisions.count { it == AuthAttemptDecision.Admitted })
        assertTrue(decisions.drop(3).all { it == AuthAttemptDecision.Rejected(0L) })

        repeat(3) { limiter.finishAttempt("10.0.0.2", AuthAttemptOutcome.FAILED) }
        assertEquals(AuthAttemptDecision.Rejected(30_000L), limiter.tryBeginAttempt("10.0.0.2"))
    }

    @Test
    fun `abandoned attempts release their slot without counting as failures`() {
        val limiter = limiter()
        repeat(3) { limiter.tryBeginAttempt("10.0.0.2") }
        repeat(3) { limiter.finishAttempt("10.0.0.2", AuthAttemptOutcome.ABANDONED) }

        repeat(2) { limiter.fail("10.0.0.2") }
        assertEquals(AuthAttemptDecision.Admitted, limiter.tryBeginAttempt("10.0.0.2"))
    }

    @Test
    fun `parallel threads are admitted at most failure-limit times`() {
        val limiter = WebAuthRateLimiter(failWindowMillis = 60_000, failLimit = 10, lockMillis = 30_000)
        val admitted = AtomicInteger()
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(16)
        repeat(200) {
            pool.execute {
                start.await()
                if (limiter.tryBeginAttempt("10.0.0.2") == AuthAttemptDecision.Admitted) {
                    admitted.incrementAndGet()
                }
            }
        }
        start.countDown()
        pool.shutdown()
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        assertEquals(10, admitted.get())
    }

    @Test
    fun `tracked addresses stay bounded`() {
        val limiter = limiter(maxEntries = 8)
        repeat(1000) { limiter.fail("10.0.${it / 256}.${it % 256}") }
        assertTrue(limiter.trackedAddressCount() <= 8)
    }

    @Test
    fun `expired entries are purged before evicting a locked address`() {
        val limiter = WebAuthRateLimiter(
            failWindowMillis = 60_000,
            failLimit = 3,
            lockMillis = 120_000,
            maxEntries = 2,
            clock = { now },
        )
        repeat(3) { limiter.fail("10.0.0.1") }
        // 10.0.0.2 比锁定中的 10.0.0.1 更新，单纯按最久未访问淘汰会把 10.0.0.1 挤掉
        limiter.fail("10.0.0.2")
        now += 60_001

        limiter.fail("10.0.0.3")

        assertEquals(AuthAttemptDecision.Rejected(59_999L), limiter.tryBeginAttempt("10.0.0.1"))
    }
}
