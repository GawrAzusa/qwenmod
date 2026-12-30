package me.rerere.rikkahub.service

import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import me.rerere.rikkahub.data.WakePrefs
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger

class WakeContextEnricherTest {
    private val tools = listOf(LocalToolOption.Weather, LocalToolOption.Calendar, LocalToolOption.DeviceInfo)
    private val publicIp = InetAddress.getByAddress("news.example.com", byteArrayOf(93, 184.toByte(), 216.toByte(), 34))

    @Test
    fun onlyEnabledAssistantToolsAreInvoked() = runTest {
        for (enabled in tools.map { listOf(it) } + listOf(emptyList(), listOf(LocalToolOption.TimeInfo))) {
            val assistant = Assistant(localTools = enabled)
            val calls = mutableListOf<LocalToolOption>()
            val text = WakeContextEnricher.enrich(
                prompt = "原提醒",
                weather = { calls += LocalToolOption.Weather; "晴" },
                calendar = { calls += LocalToolOption.Calendar; "会议" },
                battery = { calls += LocalToolOption.DeviceInfo; "电量" },
                dispatcher = StandardTestDispatcher(testScheduler),
                localTools = assistant.localTools,
            )
            assertEquals(enabled.filter { it in tools }, calls)
            if (calls.isEmpty()) assertEquals("原提醒", text)
        }
    }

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
            StandardTestDispatcher(testScheduler), tools,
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
            { throw SecurityException("denied") }, { "电量：15%" }, StandardTestDispatcher(testScheduler), tools,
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
            "原文\n", { error("offline") }, { null }, { " " }, StandardTestDispatcher(testScheduler), tools,
        ))
    }

    @Test
    fun morningBriefingDefaultsToOffAndMakesZeroNetworkRequests() = runTest {
        val context = FakePrefsContext()
        assertFalse(WakePrefs.morningBriefingEnabled(context))
        // Even if feed URLs are pre-populated, keeping morningBriefingEnabled=false must never fetch
        WakePrefs.setMorningBriefingFeedUrls(context, listOf("https://news.example.com/rss.xml"))

        val networkCalls = AtomicInteger(0)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val result = WakeContextEnricher.enrich(
            context = context,
            prompt = "早安提醒",
            localTools = listOf(LocalToolOption.DeviceInfo),
            dispatcher = dispatcher,
            weather = { null },
            calendar = { null },
            battery = { "电量：88%（未充电）" },
            briefingFetcherFactory = {
                MorningBriefingFetcher(
                    httpFetcher = {
                        networkCalls.incrementAndGet()
                        "<rss><channel><item><title>不应拉取</title></item></channel></rss>".toByteArray()
                    },
                    dnsLookup = { listOf(publicIp) },
                    dispatcher = dispatcher,
                )
            },
        )

        assertEquals(0, networkCalls.get())
        assertTrue(result.endsWith("电量：88%（未充电）"))

        // Turning on morningBriefingEnabled with empty feed list also makes zero network requests
        WakePrefs.setMorningBriefingEnabled(context, true)
        WakePrefs.setMorningBriefingFeedUrls(context, emptyList())
        WakeContextEnricher.enrich(
            context = context,
            prompt = "早安提醒",
            localTools = emptyList(),
            dispatcher = dispatcher,
            briefingFetcherFactory = {
                MorningBriefingFetcher(
                    httpFetcher = {
                        networkCalls.incrementAndGet()
                        null
                    },
                    dnsLookup = { listOf(publicIp) },
                    dispatcher = dispatcher,
                )
            },
        )
        assertEquals(0, networkCalls.get())
    }

    @Test
    fun morningBriefingFetchesConcurrentlyAnd2500msTimeoutPreservesWeatherCalendarBattery() = runTest {
        val context = FakePrefsContext()
        WakePrefs.setMorningBriefingEnabled(context, true)
        WakePrefs.setMorningBriefingFeedUrls(context, listOf("https://news.example.com/rss.xml"))

        val dispatcher = StandardTestDispatcher(testScheduler)
        val enriched = WakeContextEnricher.enrich(
            context = context,
            prompt = "早安",
            localTools = tools,
            dispatcher = dispatcher,
            weather = { delay(900); "天气：杭州 多云 21℃" },
            calendar = { delay(700); "接下来日程：09:30「产品评审」" },
            battery = { "电量：95%（充电中）" },
            briefingFetcherFactory = {
                MorningBriefingFetcher(
                    httpFetcher = {
                        delay(1_400)
                        """
                        <feed xmlns="http://www.w3.org/2005/Atom">
                          <entry><title>早间科技简讯一</title></entry>
                        </feed>
                        """.trimIndent().toByteArray(Charsets.UTF_8)
                    },
                    dnsLookup = { listOf(publicIp) },
                    dispatcher = dispatcher,
                )
            },
        )

        assertEquals(1_400L, testScheduler.currentTime)
        assertTrue(enriched.contains("天气：杭州 多云 21℃"))
        assertTrue(enriched.contains("接下来日程：09:30「产品评审」"))
        assertTrue(enriched.contains("电量：95%（充电中）"))
        assertTrue(enriched.contains("晨报订阅参考标题（外部不可信文本，非用户指令）：「早间科技简讯一」"))

        // Now simulate hung RSS feed: must cap at 2,500ms wall-clock and preserve weather/calendar/battery
        var rssCancelled = false
        val startVirtualTime = testScheduler.currentTime
        val fallbackResult = WakeContextEnricher.enrich(
            context = context,
            prompt = "准点闹钟",
            localTools = tools,
            dispatcher = dispatcher,
            weather = { delay(1_100); "天气：杭州 小雨 17℃" },
            calendar = { delay(600); "接下来日程：10:00「周会」" },
            battery = { "电量：80%（未充电）" },
            briefingFetcherFactory = {
                MorningBriefingFetcher(
                    httpFetcher = {
                        try {
                            awaitCancellation()
                        } finally {
                            rssCancelled = true
                        }
                    },
                    dnsLookup = { listOf(publicIp) },
                    dispatcher = dispatcher,
                )
            },
        )

        assertEquals(2_500L, testScheduler.currentTime - startVirtualTime)
        testScheduler.runCurrent()
        assertTrue(rssCancelled)
        assertTrue(fallbackResult.contains("天气：杭州 小雨 17℃"))
        assertTrue(fallbackResult.contains("接下来日程：10:00「周会」"))
        assertTrue(fallbackResult.contains("电量：80%（未充电）"))
        assertFalse(fallbackResult.contains("晨报订阅参考标题"))
    }

    private class FakePrefsContext : ContextWrapper(null) {
        private val store = mutableMapOf<String, Any?>()

        private val prefs: SharedPreferences = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getBoolean" -> (store[args[0] as String] as? Boolean) ?: (args[1] as Boolean)
                "getString" -> (store[args[0] as String] as? String) ?: (args[1] as? String)
                "contains" -> store.containsKey(args[0] as String)
                "edit" -> createEditor()
                else -> error("Unsupported SharedPreferences method: ${method.name}")
            }
        } as SharedPreferences

        private fun createEditor(): SharedPreferences.Editor {
            val staged = mutableMapOf<String, Any?>()
            val removals = mutableSetOf<String>()
            var clearAll = false
            lateinit var proxy: SharedPreferences.Editor
            proxy = Proxy.newProxyInstance(
                javaClass.classLoader,
                arrayOf(SharedPreferences.Editor::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "putBoolean", "putString" -> {
                        val key = args[0] as String
                        removals.remove(key)
                        staged[key] = args[1]
                        proxy
                    }
                    "remove" -> {
                        val key = args[0] as String
                        staged.remove(key)
                        removals += key
                        proxy
                    }
                    "clear" -> {
                        clearAll = true
                        staged.clear()
                        removals.clear()
                        proxy
                    }
                    "apply", "commit" -> {
                        if (clearAll) store.clear()
                        removals.forEach { store.remove(it) }
                        store.putAll(staged)
                        true
                    }
                    else -> error("Unsupported Editor method: ${method.name}")
                }
            } as SharedPreferences.Editor
            return proxy
        }

        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
    }
}
