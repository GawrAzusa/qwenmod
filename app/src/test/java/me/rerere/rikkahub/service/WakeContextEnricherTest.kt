package me.rerere.rikkahub.service

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeContextEnricherTest {
    @Test
    fun weatherAndBatterySummariesOnlyUseAvailableFacts() {
        val forecast = """{"city":"上海","current":{"temperature_c":18.5,"weather":"阴"}}"""
        assertEquals("天气：上海 阴 18.5℃", WakeContextEnricher.weatherSummary(forecast))
        assertNull(WakeContextEnricher.weatherSummary("""{"error":"NO_CITY"}"""))
        assertEquals("电量：72%（充电中）", WakeContextEnricher.batterySummary(72, true))
        assertEquals("电量：3%（未充电）", WakeContextEnricher.batterySummary(3, false))
        assertNull(WakeContextEnricher.batterySummary(Int.MIN_VALUE, false))
    }

    @Test
    fun collectsConcurrentlyInStableOrder() = runTest {
        val result = WakeContextEnricher.enrich(
            "叫我起床", { delay(1_500); "晴" }, { delay(1_200); "08:00 开会" }, { "电量：90%" },
            StandardTestDispatcher(testScheduler),
        )
        assertEquals(1_500L, testScheduler.currentTime)
        assertTrue(result.startsWith("叫我起床\n\n[唤醒实况摘要]"))
        assertTrue(result.endsWith("晴\n08:00 开会\n电量：90%"))
    }

    @Test
    fun timeoutAndPermissionFailurePreserveOtherFacts() = runTest {
        var cancelled = false
        val result = WakeContextEnricher.enrich(
            "提醒", { try { awaitCancellation() } finally { cancelled = true } },
            { throw SecurityException("denied") }, { "电量：15%" }, StandardTestDispatcher(testScheduler),
        )
        assertEquals(1_800L, testScheduler.currentTime)
        testScheduler.runCurrent()
        assertTrue(cancelled)
        assertTrue(result.endsWith("电量：15%"))
        assertFalse(result.contains("denied"))
    }

    @Test
    fun noFactsLeavesNoticeUntouched() = runTest {
        assertEquals("原文\n", WakeContextEnricher.enrich(
            "原文\n", { error("offline") }, { null }, { " " }, StandardTestDispatcher(testScheduler),
        ))
    }
}
