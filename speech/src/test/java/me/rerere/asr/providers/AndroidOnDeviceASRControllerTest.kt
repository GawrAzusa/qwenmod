package me.rerere.asr.providers

import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import me.rerere.asr.ASRProviderSetting
import me.rerere.asr.ASRProviderSetting.AndroidOnDevice
import me.rerere.asr.ASRStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
class AndroidOnDeviceASRControllerTest {
    @Before fun before() { Dispatchers.setMain(StandardTestDispatcher()) }
    @After fun after() { Dispatchers.resetMain() }

    @Test fun defaultsAndPolymorphicRoundTrip() {
        val defaults = Json.decodeFromString<ASRProviderSetting>("""{"type":"android_on_device"}""") as AndroidOnDevice
        assertEquals("Pixel / Android On-Device", defaults.name)
        assertNotEquals(defaults.id, AndroidOnDevice().id)
        assertEquals("", defaults.language)
        assertEquals(1800, defaults.silenceDurationMs)
        assertTrue(defaults.preferGenAi && defaults.autoDownloadModel && defaults.preferOfflineFallback)
        assertTrue(defaults.supportsServerVadVoiceMode)
        assertTrue(AndroidOnDevice::class in ASRProviderSetting.Types)
        val provider = defaults.copy(
            language = "cmn-Hans-CN", preferGenAi = false, autoDownloadModel = false, preferOfflineFallback = false,
            silenceDurationMs = 3_200,
        )
        val json = Json.encodeToString<ASRProviderSetting>(provider)
        assertFalse(json.contains("apiKey"))
        assertEquals(provider, Json.decodeFromString<ASRProviderSetting>(json))
        assertEquals(provider.copy(name = "Local"), provider.copyProvider(name = "Local"))
    }

    @Test fun localePreservesLanguageScriptAndRegion() {
        assertEquals(Locale.getDefault(), recognitionLocale("  "))
        for (tag in listOf("zh", "zh-CN", "cmn-Hans-CN", "en-US", "ja-JP")) {
            assertEquals(tag, recognitionLocale(" $tag ").toLanguageTag())
        }
        assertEquals(Locale.US, recognitionLocale("en_US"))
    }

    @Test fun mlKitPrefersSpeechTagsWithoutChangingPlatformLocales() {
        fun tags(raw: String) = mlKitCandidateLocales(recognitionLocale(raw)).map(Locale::toLanguageTag)
        for (raw in listOf("zh-CN", "zh", "zh_CN", "zh-Hans-CN", "cmn", "cmn-Hans-CN")) {
            assertEquals(raw, listOf("cmn-Hans-CN", "zh-CN"), tags(raw))
        }
        for (raw in listOf("zh-TW", "zh-Hant", "cmn-Hant", "zh-Hant-TW")) {
            assertEquals(listOf("cmn-Hant-TW", raw), tags(raw))
        }
        assertEquals(listOf("cmn-Hant-TW"), tags("cmn-Hant-TW"))
        for (raw in listOf("zh-HK", "zh-MO", "zh-Hant-HK", "yue")) {
            assertEquals(listOf("yue-Hant-HK", "cmn-Hant-TW", raw), tags(raw))
        }
        assertEquals(listOf("yue-Hant-HK", "cmn-Hant-TW"), tags("yue-Hant-HK"))
        for (tag in listOf("en-US", "ja-JP", "ko-KR", "de-DE", "fr-FR", "es-ES", "it-IT", "pt-BR", "ru-RU", "hi-IN")) {
            val bare = tag.substringBefore('-')
            assertEquals(listOf(tag, bare), tags(bare))
        }
        assertEquals(listOf("en-GB"), tags("en-GB"))
        assertEquals(listOf("nl"), tags("nl"))
    }

    @Test fun platformAndPreferenceGates() {
        val provider = AndroidOnDevice()
        assertEquals(listOf(LocalEngine.System), provider.engines(30))
        assertEquals(LocalEngine.entries, provider.engines(31))
        assertEquals(listOf(LocalEngine.OnDevice, LocalEngine.System), provider.copy(preferGenAi = false).engines(35))
        assertEquals(listOf(LocalEngine.System), provider.copy(preferGenAi = false, preferOfflineFallback = false).engines(35))
    }

    @Test fun downloadsOnlyWhenAllowedAndWaitsForCompletion() = runTest {
        assertTrue(modelReady(FeatureStatus.AVAILABLE, true) { error("already present") })
        assertFalse(modelReady(FeatureStatus.UNAVAILABLE, true) { error("unsupported") })
        assertFalse(modelReady(FeatureStatus.DOWNLOADABLE, false) { error("disabled") })
        assertFalse(modelReady(FeatureStatus.DOWNLOADABLE, true) { emptyFlow() })
        assertTrue(modelReady(FeatureStatus.DOWNLOADABLE, true) {
            flowOf(DownloadStatus.DownloadStarted(42L), DownloadStatus.DownloadCompleted)
        })
    }

    @Test fun alreadyDownloadingWaitsEvenWhenNewDownloadsDisabled() = runTest {
        assertTrue(modelReady(FeatureStatus.DOWNLOADING, false) {
            flow {
                delay(900)
                emit(DownloadStatus.DownloadCompleted)
            }
        })
        assertEquals(900L, testScheduler.currentTime)
    }

    @Test fun incompleteDownloadObserverRechecksStatus() = runTest {
        val statuses = ArrayDeque(listOf(FeatureStatus.DOWNLOADING, FeatureStatus.AVAILABLE))
        assertTrue(modelReady(FeatureStatus.DOWNLOADING, true, { statuses.removeFirst() }) { emptyFlow() })
        assertEquals(1_000L, testScheduler.currentTime)
    }

    private class FakeClient(
        val status: suspend () -> Int = { FeatureStatus.AVAILABLE },
        val downloads: () -> Flow<DownloadStatus> = { error("Unexpected download") },
    ) : MlKitSpeechClient {
        var warms = 0
        var closed = false
        override suspend fun checkStatus() = status()
        override fun download() = downloads()
        override suspend fun warmup() { warms++ }
        override fun responses() = emptyFlow<SpeechRecognizerResponse>()
        override suspend fun stop() = Unit
        override fun close() { closed = true }
    }

    @Test fun unavailableOrRejectedLocaleTriesSecondaryBeforeChangingMode() = runTest {
        for (throws in listOf(false, true)) {
            val tried = mutableListOf<String>()
            val first = FakeClient(status = {
                if (throws) error("unsupported locale") else FeatureStatus.UNAVAILABLE
            })
            val second = FakeClient()
            val runtime = MlKitSpeechRuntime(backgroundScope) { locale, mode ->
                tried += "$mode:${locale.toLanguageTag()}"
                if (locale.language == "cmn") first else second
            }
            val result = runtime.select(LocalEngine.Advanced, Locale.CHINA, true, 8_000) { _, client ->
                assertTrue(client === second)
                true
            }
            assertEquals(AndroidOnDeviceModelStatus.AdvancedReady("zh-CN"), result)
            assertEquals(listOf("Advanced:cmn-Hans-CN", "Advanced:zh-CN"), tried)
            assertTrue(first.closed)
            assertEquals(0, first.warms)
            assertEquals(1, second.warms)
        }
    }

    @Test fun streamRejectedBeforeSpeechTriesSecondaryLocaleInSameMode() = runTest {
        val runtime = MlKitSpeechRuntime(backgroundScope) { _, _ -> FakeClient() }
        val attempts = mutableListOf<String>()
        val result = runtime.select(LocalEngine.Advanced, Locale.CHINA, true, 8_000) { locale, _ ->
            attempts += locale.toLanguageTag()
            locale == Locale.CHINA
        }
        assertEquals(listOf("cmn-Hans-CN", "zh-CN"), attempts)
        assertEquals(AndroidOnDeviceModelStatus.AdvancedReady("zh-CN"), result)
    }

    @Test fun slowDownloadSurvivesWakeTimeoutAndNextWakeReusesWarmClient() = runTest {
        var installed = false
        var created = 0
        var downloads = 0
        val client = FakeClient(
            status = { if (installed) FeatureStatus.AVAILABLE else FeatureStatus.DOWNLOADABLE },
            downloads = {
                flow {
                    downloads++
                    emit(DownloadStatus.DownloadProgress(42L))
                    delay(10_000)
                    installed = true
                    emit(DownloadStatus.DownloadCompleted)
                }
            },
        )
        val runtime = MlKitSpeechRuntime(backgroundScope) { _, _ -> created++; client }
        suspend fun wake() = runtime.select(LocalEngine.Advanced, Locale.CHINA, true, 8_000,
            started = testScheduler.timeSource.markNow())
        val first = async { wake() }
        val second = async { wake() }
        val pending = AndroidOnDeviceModelStatus.Preparing("cmn-Hans-CN", 42L)
        assertEquals(pending, first.await())
        assertEquals(pending, second.await())
        assertEquals(8_000L, testScheduler.currentTime)
        assertEquals(0, client.warms)
        advanceTimeBy(2_001)
        assertTrue(installed)
        assertEquals(1, client.warms)
        assertEquals(AndroidOnDeviceModelStatus.AdvancedReady("cmn-Hans-CN"), wake())
        assertEquals(1, client.warms)
        assertEquals(1, downloads)
        assertEquals(1, created)
        assertFalse(client.closed)
    }

    @Test fun statusTimeoutIsIndependentOfDownloadAndBasicHasItsOwnClient() = runTest {
        val slow = FakeClient(status = { awaitCancellation() })
        val basic = FakeClient()
        val runtime = MlKitSpeechRuntime(backgroundScope) { _, mode ->
            if (mode == LocalEngine.Advanced) slow else basic
        }
        val advanced = runtime.select(LocalEngine.Advanced, Locale.US, true, 45_000)
        assertEquals(AndroidOnDeviceModelStatus.Fallback.Unavailable, advanced)
        assertEquals(4_000L, testScheduler.currentTime)
        assertTrue(slow.closed)
        assertEquals(AndroidOnDeviceModelStatus.BasicReady("en-US"),
            runtime.select(LocalEngine.Basic, Locale.US, true, 45_000))
        assertEquals(1, basic.warms)
    }

    @Test fun idleEvictionNeverClosesAnActiveMicrophone() = runTest {
        val clients = mutableListOf<FakeClient>()
        val runtime = MlKitSpeechRuntime(backgroundScope) { _, _ -> FakeClient().also { clients += it } }
        runtime.select(LocalEngine.Advanced, Locale.US, true, 8_000) { _, _ ->
            for (locale in listOf(Locale.JAPAN, Locale.FRANCE, Locale.ITALY)) {
                runtime.select(LocalEngine.Advanced, locale, true, 8_000)
            }
            assertFalse(clients.first().closed)
            assertTrue(clients[1].closed)
            true
        }
        assertTrue(clients.first().closed)
        assertFalse(clients.last().closed)
    }

    @Test fun completedStreamRearmsAndKeepsTheDeadlineOfTheLastSegment() = runTest {
        var starts = 0
        var closed = 0
        val asr = controller {
            listen(stop = {}) {
                collectResponses(flow {
                    try {
                        when (++starts) {
                            1 -> emit(SpeechRecognizerResponse.FinalTextResponse("你好", emptyList()))
                            2 -> {
                                delay(400)
                                emit(SpeechRecognizerResponse.FinalTextResponse("明天见", emptyList()))
                            }
                            else -> delay(300)
                        }
                        emit(SpeechRecognizerResponse.CompletedResponse)
                    } finally {
                        closed++
                    }
                }, singleTurn = true)
            }
        }
        asr.start {}
        advanceTimeBy(2_299)
        assertEquals("你好 明天见", asr.state.value.transcript)
        assertEquals(ASRStatus.Listening, asr.state.value.status)
        assertFalse(asr.state.value.voiceTurn.isComplete)
        advanceTimeBy(1)
        runCurrent()
        assertEquals("你好 明天见", asr.state.value.voiceTurn.finalText)
        assertEquals(ASRStatus.Idle, asr.state.value.status)
        assertEquals(starts, closed)
        asr.dispose()
    }

    @Test fun emptyFirstStreamAndAbandonedPartialDoNotCutOffOrHangTheTurn() = runTest {
        var starts = 0
        val asr = controller {
            listen(stop = {}) {
                collectResponses(flow {
                    when (++starts) {
                        1 -> Unit
                        2 -> emit(SpeechRecognizerResponse.FinalTextResponse("你好", emptyList()))
                        3 -> emit(SpeechRecognizerResponse.PartialTextResponse("嗯"))
                        else -> awaitCancellation()
                    }
                    emit(SpeechRecognizerResponse.CompletedResponse)
                }, singleTurn = true)
            }
        }
        asr.start {}
        advanceTimeBy(1_999)
        assertEquals(ASRStatus.Listening, asr.state.value.status)
        assertEquals("你好", asr.state.value.transcript)
        advanceTimeBy(1)
        runCurrent()
        assertEquals("你好", asr.state.value.voiceTurn.finalText)
        assertEquals(ASRStatus.Idle, asr.state.value.status)
        asr.dispose()
    }

    @Test fun zeroSilenceEndsOnFirstFinalWithoutReopening() = runTest {
        var starts = 0
        val asr = controller {
            listen(stop = {}) {
                collectResponses(flow {
                    starts++
                    emit(SpeechRecognizerResponse.FinalTextResponse("你好", emptyList()))
                    awaitCancellation()
                }, singleTurn = true, silenceDurationMs = 0L)
            }
        }
        asr.start {}
        runCurrent()
        assertEquals("你好", asr.state.value.voiceTurn.finalText)
        assertEquals(ASRStatus.Idle, asr.state.value.status)
        assertEquals(1, starts)
        asr.dispose()
    }

    @Test fun reopenFailurePreservesCommittedSpeech() = runTest {
        var starts = 0
        val asr = controller {
            listen(stop = {}) {
                collectResponses(flow {
                    if (++starts > 1) error("mic unavailable")
                    emit(SpeechRecognizerResponse.FinalTextResponse("你好", emptyList()))
                    emit(SpeechRecognizerResponse.CompletedResponse)
                }, singleTurn = true)
            }
        }
        asr.start {}
        advanceUntilIdle()
        assertEquals(2, starts)
        assertEquals("你好", asr.state.value.voiceTurn.finalText)
        assertEquals(ASRStatus.Idle, asr.state.value.status)
        asr.dispose()
    }

    private fun controller(recognize: suspend LocalCapture.(LocalEngine) -> Unit) =
        AndroidOnDeviceASRController(AndroidOnDevice().engines(31), { true }, recognize)

    @Test fun mlKitDictationReportsEachSegmentButVoiceCompletesWithBoth() = runTest {
        for (singleTurn in listOf(false, true)) {
            val updates = mutableListOf<String>()
            val stopped = CompletableDeferred<Unit>()
            val asr = controller {
                listen(stop = { stopped.complete(Unit) }) {
                    var first = true
                    collectResponses(flow {
                        if (!first) {
                            stopped.await()
                            emit(SpeechRecognizerResponse.CompletedResponse)
                            return@flow
                        }
                        first = false
                        emit(SpeechRecognizerResponse.AudioLevelResponse(50))
                        emit(SpeechRecognizerResponse.PartialTextResponse("Hel"))
                        emit(SpeechRecognizerResponse.FinalTextResponse("Hello", emptyList()))
                        emit(SpeechRecognizerResponse.PartialTextResponse("wo"))
                        emit(SpeechRecognizerResponse.FinalTextResponse("world", emptyList()))
                        emit(SpeechRecognizerResponse.CompletedResponse)
                    }, singleTurn)
                }
            }
            asr.start { updates.add(it) }
            assertEquals(ASRStatus.Connecting, asr.state.value.status)
            runCurrent()
            val expected = listOf("Hel", "Hello", "Hello wo", "Hello world")
            assertEquals(expected, updates)
            assertEquals(expected.last(), asr.state.value.transcript)
            assertEquals(listOf(0.5f), asr.state.value.amplitudes)
            if (singleTurn) advanceTimeBy(1_800) else {
                advanceTimeBy(101) // 下一个流已经打开，没有声音
                asr.stop()
            }
            runCurrent()
            assertTrue(asr.state.value.voiceTurn.isComplete)
            assertEquals(if (singleTurn) "Hello world" else "world", asr.state.value.voiceTurn.finalText)
            assertEquals(ASRStatus.Idle, asr.state.value.status)
            asr.dispose()
        }
    }

    @Test fun blankFinalAndAudioAloneDoNotStartOrEndSpeech() = runTest {
        val stopped = CompletableDeferred<Unit>()
        val asr = controller {
            listen(stop = { stopped.complete(Unit) }) {
                collectResponses(flow {
                    emit(SpeechRecognizerResponse.AudioLevelResponse(90))
                    emit(SpeechRecognizerResponse.FinalTextResponse(" ", emptyList()))
                    stopped.await()
                    emit(SpeechRecognizerResponse.CompletedResponse)
                }, singleTurn = true)
            }
        }
        val updates = mutableListOf<String>()
        asr.start { updates.add(it) }
        runCurrent()
        assertTrue(updates.isEmpty())
        assertEquals(ASRStatus.Listening, asr.state.value.status)
        assertEquals(null, asr.state.value.voiceTurn.itemId)
        asr.stop()
        runCurrent()
        assertEquals(ASRStatus.Idle, asr.state.value.status)
        assertFalse(asr.state.value.voiceTurn.isComplete)
        asr.dispose()
    }

    @Test fun openStreamEndsOnlyAfterFullSilenceWindow() = runTest {
        val asr = controller {
            listen(stop = {}) {
                collectResponses(flow {
                    emit(SpeechRecognizerResponse.FinalTextResponse("Hello", emptyList()))
                    delay(400)
                    emit(SpeechRecognizerResponse.FinalTextResponse("", emptyList()))
                    awaitCancellation()
                }, singleTurn = true)
            }
        }
        asr.start {}
        advanceTimeBy(1_799)
        assertEquals(ASRStatus.Listening, asr.state.value.status)
        assertEquals("Hello", asr.state.value.transcript)
        assertFalse(asr.state.value.voiceTurn.speechEnded)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(ASRStatus.Idle, asr.state.value.status)
        assertEquals("Hello", asr.state.value.voiceTurn.finalText)
        assertTrue(asr.state.value.voiceTurn.isComplete)
        asr.dispose()
    }

    @Test fun mlKitReopensAfterSilentCompletionButNotAfterStop() = runTest {
        var starts = 0
        val asr = controller {
            listen(stop = {}) {
                collectResponses(flow {
                    when (++starts) {
                        1 -> delay(300)
                        2 -> emit(SpeechRecognizerResponse.AudioLevelResponse(50))
                        3 -> emit(SpeechRecognizerResponse.FinalTextResponse(" ", emptyList()))
                        4 -> emit(SpeechRecognizerResponse.FinalTextResponse("Hello", emptyList()))
                        else -> awaitCancellation()
                    }
                    emit(SpeechRecognizerResponse.CompletedResponse)
                }, singleTurn = true)
            }
        }
        asr.start {}
        advanceTimeBy(599)
        assertEquals(3, starts)
        assertEquals(ASRStatus.Listening, asr.state.value.status)
        assertEquals(null, asr.state.value.voiceTurn.itemId)
        advanceTimeBy(1)
        runCurrent()
        assertEquals("Hello", asr.state.value.transcript)
        assertEquals(ASRStatus.Listening, asr.state.value.status)
        advanceTimeBy(1_800)
        runCurrent()
        assertEquals("Hello", asr.state.value.voiceTurn.finalText)
        assertEquals(ASRStatus.Idle, asr.state.value.status)
        starts = 1
        asr.start {}
        runCurrent()
        asr.pauseCapture()
        advanceTimeBy(101) // 重新监听的间隔过去了，但没有再打开新的流
        assertEquals(ASRStatus.Idle, asr.state.value.status)
        advanceUntilIdle()
        assertEquals(2, starts)
        asr.dispose()
    }

    @Test fun immediateEmptyCompletionStillAllowsFallback() = runTest {
        val tried = mutableListOf<LocalEngine>()
        val asr = controller { engine ->
            tried.add(engine)
            listen(stop = {}) {
                if (engine == LocalEngine.Advanced) {
                    collectResponses(flowOf(SpeechRecognizerResponse.CompletedResponse), singleTurn = true)
                } else {
                    text("fallback", final = true)
                }
            }
        }
        asr.start {}
        advanceTimeBy(100)
        runCurrent()
        assertEquals(listOf(LocalEngine.Advanced, LocalEngine.Basic), tried)
        assertEquals("fallback", asr.state.value.voiceTurn.finalText)
        asr.dispose()
    }

    @Test fun newPartialCancelsGraceUntilNextFinalOnBothEngines() = runTest {
        for (engine in listOf(LocalEngine.Advanced, LocalEngine.OnDevice)) {
            val updates = mutableListOf<String>()
            var starts = 0
            val asr = controller {
                listen(stop = {}) {
                    if (engine == LocalEngine.Advanced) {
                        collectResponses(flow {
                            emit(SpeechRecognizerResponse.FinalTextResponse("Hello", emptyList()))
                            delay(400)
                            emit(SpeechRecognizerResponse.PartialTextResponse("wo"))
                            delay(400)
                            emit(SpeechRecognizerResponse.FinalTextResponse("world", emptyList()))
                            awaitCancellation()
                        }, singleTurn = true, silenceDurationMs = 600)
                    } else {
                        collectAndroidResults(engine, singleTurn = true, silenceDurationMs = 600) { partial ->
                            when (++starts) {
                                1 -> "Hello"
                                2 -> {
                                    delay(400)
                                    partial("wo")
                                    delay(400)
                                    "world"
                                }
                                else -> awaitCancellation()
                            }
                        }
                    }
                }
            }
            asr.start { updates.add(it) }
            advanceTimeBy(799)
            assertEquals("Hello wo", asr.state.value.transcript)
            assertFalse(asr.state.value.voiceTurn.speechEnded)
            advanceTimeBy(600)
            assertEquals(listOf("Hello", "Hello wo", "Hello world"), updates)
            assertEquals(ASRStatus.Listening, asr.state.value.status)
            assertFalse(asr.state.value.voiceTurn.speechEnded)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(ASRStatus.Idle, asr.state.value.status)
            assertEquals("Hello world", asr.state.value.voiceTurn.finalText)
            asr.dispose()
        }
    }

    @Test fun pauseAndStopFlushGraceImmediately() = runTest {
        for (pause in listOf(true, false)) {
            var released = false
            val asr = controller {
                listen(stop = {}) {
                    collectResponses(flow {
                        try {
                            emit(SpeechRecognizerResponse.FinalTextResponse("Hello", emptyList()))
                            awaitCancellation()
                        } finally {
                            released = true
                        }
                    }, singleTurn = true)
                }
            }
            asr.start {}
            runCurrent()
            assertFalse(asr.state.value.voiceTurn.speechEnded)
            if (pause) asr.pauseCapture() else asr.stop()
            runCurrent()
            assertTrue(released)
            assertTrue(asr.state.value.voiceTurn.isComplete)
            assertEquals("Hello", asr.state.value.voiceTurn.finalText)
            assertEquals(ASRStatus.Idle, asr.state.value.status)
            asr.dispose()
        }
    }

    @Test fun manualStopKeepsTheSentenceStillBeingSpoken() = runTest {
        for (mlKit in listOf(true, false)) {
            val stopped = CompletableDeferred<Unit>()
            var starts = 0
            val asr = controller {
                listen(stop = { stopped.complete(Unit) }) {
                    if (mlKit) {
                        collectResponses(flow {
                            emit(SpeechRecognizerResponse.FinalTextResponse("Hello", emptyList()))
                            emit(SpeechRecognizerResponse.PartialTextResponse("wo"))
                            stopped.await()
                            delay(400)
                            emit(SpeechRecognizerResponse.FinalTextResponse("world", emptyList()))
                            emit(SpeechRecognizerResponse.CompletedResponse)
                        }, singleTurn = true)
                    } else {
                        collectAndroidResults(LocalEngine.OnDevice, singleTurn = true, silenceDurationMs = 1_800) { partial ->
                            if (++starts == 1) "Hello" else {
                                partial("wo")
                                stopped.await()
                                delay(400)
                                "world"
                            }
                        }
                    }
                }
            }
            asr.start {}
            runCurrent()
            assertEquals("Hello wo", asr.state.value.transcript)
            asr.stop()
            advanceTimeBy(401)
            assertEquals("mlKit=$mlKit", "Hello world", asr.state.value.voiceTurn.finalText)
            assertEquals(ASRStatus.Idle, asr.state.value.status)
            asr.dispose()
        }
    }

    @Test fun stopBeforeTheFirstPartialWaitsForTheRecognizer() = runTest {
        for (singleTurn in listOf(false, true)) for (mlKit in listOf(true, false)) {
            val stopped = CompletableDeferred<Unit>()
            val updates = mutableListOf<String>()
            val asr = controller {
                listen(stop = { stopped.complete(Unit) }) {
                    if (mlKit) {
                        collectResponses(flow {
                            stopped.await()
                            delay(400)
                            emit(SpeechRecognizerResponse.FinalTextResponse("Hello", emptyList()))
                            emit(SpeechRecognizerResponse.CompletedResponse)
                        }, singleTurn)
                    } else {
                        collectAndroidResults(LocalEngine.System, singleTurn, silenceDurationMs = 1_800) {
                            stopped.await()
                            delay(400)
                            "Hello"
                        }
                    }
                }
            }
            asr.start { updates.add(it) }
            runCurrent()
            asr.stop()
            advanceTimeBy(401)
            assertEquals("singleTurn=$singleTurn mlKit=$mlKit", listOf("Hello"), updates)
            assertEquals("Hello", asr.state.value.voiceTurn.finalText)
            assertEquals(ASRStatus.Idle, asr.state.value.status)
            asr.dispose()
        }
    }

    @Test fun recognizerThatNeverAnswersAStopKeepsWhatWasConfirmed() = runTest {
        for (spoken in listOf(true, false)) {
            var starts = 0
            val asr = controller {
                listen(stop = {}) {
                    collectAndroidResults(LocalEngine.OnDevice, singleTurn = true, silenceDurationMs = 1_800) { partial ->
                        if (spoken && ++starts == 1) return@collectAndroidResults "Hello"
                        if (spoken) partial("wo")
                        awaitCancellation()
                    }
                }
            }
            asr.start {}
            runCurrent()
            asr.stop()
            advanceTimeBy(6_000)
            assertEquals(ASRStatus.Idle, asr.state.value.status)
            assertEquals(null, asr.state.value.errorMessage)
            assertEquals(if (spoken) "Hello" else "", asr.state.value.transcript)
            assertEquals(if (spoken) "Hello" else null, asr.state.value.voiceTurn.finalText)
            asr.dispose()
        }
    }

    @Test fun recognizerErrorAfterStopKeepsWhatWasConfirmed() = runTest {
        val stopped = CompletableDeferred<Unit>()
        var starts = 0
        val asr = controller {
            listen(stop = { stopped.complete(Unit) }) {
                collectAndroidResults(LocalEngine.OnDevice, singleTurn = true, silenceDurationMs = 1_800) { partial ->
                    if (++starts == 1) "Hello" else {
                        partial("wo")
                        stopped.await()
                        error("Android speech recognition error: 5")
                    }
                }
            }
        }
        asr.start {}
        runCurrent()
        asr.stop()
        runCurrent()
        assertEquals("Hello", asr.state.value.voiceTurn.finalText)
        assertEquals(ASRStatus.Idle, asr.state.value.status)
        asr.dispose()
    }

    @Test fun stopKeepsAnUnconfirmedPartialAndReportsTheFailure() = runTest {
        // 收尾时识别器报错，或者说没认出来，都不能把已经显示的文字静默删掉
        for (committed in listOf(false, true)) for (singleTurn in listOf(false, true)) {
            if (singleTurn && committed) continue // 有确认的句子可以交差，见上一条用例
            for (mlKit in listOf(false, true)) for (failure in listOf(false, true)) {
                val case = "committed=$committed singleTurn=$singleTurn mlKit=$mlKit failure=$failure"
                val stopped = CompletableDeferred<Unit>()
                val updates = mutableListOf<String>()
                var starts = 0
                val asr = controller {
                    listen(stop = { stopped.complete(Unit) }) {
                        if (mlKit) {
                            collectResponses(flow {
                                if (committed) emit(SpeechRecognizerResponse.FinalTextResponse("Hello", emptyList()))
                                emit(SpeechRecognizerResponse.PartialTextResponse("wo"))
                                stopped.await()
                                if (failure) error("recognizer failed")
                                emit(SpeechRecognizerResponse.CompletedResponse)
                            }, singleTurn)
                        } else {
                            collectAndroidResults(LocalEngine.OnDevice, singleTurn, silenceDurationMs = 1_800) { partial ->
                                if (committed && ++starts == 1) return@collectAndroidResults "Hello"
                                partial("wo")
                                stopped.await()
                                if (failure) error("recognizer failed")
                                ""
                            }
                        }
                    }
                }
                asr.start { updates.add(it) }
                runCurrent()
                val shown = if (committed) "Hello wo" else "wo"
                assertEquals(case, shown, asr.state.value.transcript)
                asr.stop()
                runCurrent()
                assertEquals(case, ASRStatus.Error, asr.state.value.status)
                // 识别器给了原因就要原样报出来
                val reason = if (failure) "recognizer failed" else "Speech recognition ended without a final result"
                assertEquals(case, reason, asr.state.value.errorMessage)
                assertEquals(case, shown, asr.state.value.transcript)
                assertEquals(case, shown, updates.last())
                asr.dispose()
            }
        }
    }

    @Test fun unconfirmedPartialWaitsForASlowFinalUntilTheDeadline() = runTest {
        for (singleTurn in listOf(false, true)) for (answers in listOf(true, false)) {
            val case = "singleTurn=$singleTurn answers=$answers"
            val stopped = CompletableDeferred<Unit>()
            val asr = controller {
                listen(stop = { stopped.complete(Unit) }) {
                    collectAndroidResults(LocalEngine.OnDevice, singleTurn, silenceDurationMs = 1_800) { partial ->
                        partial("wo")
                        stopped.await()
                        if (!answers) awaitCancellation()
                        delay(10_000)
                        "world"
                    }
                }
            }
            asr.start {}
            runCurrent()
            asr.stop()
            advanceTimeBy(9_000)
            assertEquals(case, ASRStatus.Stopping, asr.state.value.status)
            advanceTimeBy(5_001)
            assertEquals(case, if (answers) ASRStatus.Idle else ASRStatus.Error, asr.state.value.status)
            assertEquals(case, if (answers) "world" else "wo", asr.state.value.transcript)
            asr.dispose()
        }
    }

    @Test fun androidRetriesEmptyResultsButOnlyOnDeviceRearmsAfterSpeech() = runTest {
        for (engine in listOf(LocalEngine.OnDevice, LocalEngine.System)) {
            var starts = 0
            val asr = controller {
                listen(stop = {}) {
                    collectAndroidResults(engine, singleTurn = true, silenceDurationMs = 1_800) { partial ->
                        when (++starts) {
                            1 -> ""
                            2 -> {
                                partial("noise")
                                " "
                            }
                            3 -> null // temporarily busy
                            4 -> "Hello"
                            else -> ""
                        }
                    }
                }
            }
            asr.start {}
            advanceTimeBy(299)
            assertEquals(ASRStatus.Listening, asr.state.value.status)
            assertEquals("", asr.state.value.transcript)
            assertEquals(null, asr.state.value.voiceTurn.itemId)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(if (engine == LocalEngine.OnDevice) 5 else 4, starts)
            assertEquals(ASRStatus.Idle, asr.state.value.status)
            assertEquals("Hello", asr.state.value.voiceTurn.finalText)
            asr.dispose()
        }
    }

    @Test fun androidSilentStopEndsWithoutAnErrorWhateverTheRecognizerReports() = runTest {
        for (failure in listOf(false, true)) {
            val stopped = CompletableDeferred<Unit>()
            var starts = 0
            val asr = controller {
                listen(stop = { stopped.complete(Unit) }) {
                    collectAndroidResults(LocalEngine.OnDevice, singleTurn = true, silenceDurationMs = 1_800) {
                        starts++
                        stopped.await()
                        if (failure) error("Android speech recognition error: 5")
                        ""
                    }
                }
            }
            asr.start {}
            runCurrent()
            asr.stop()
            runCurrent()
            assertEquals(1, starts)
            assertEquals(ASRStatus.Idle, asr.state.value.status)
            assertEquals(null, asr.state.value.errorMessage)
            assertEquals(null, asr.state.value.voiceTurn.itemId)
            asr.dispose()
        }
    }

    @Test fun androidDictationDiscardsUnmatchedPartialAndContinues() = runTest {
        var starts = 0
        val stopped = CompletableDeferred<Unit>()
        val asr = controller {
            listen(stop = { stopped.complete(Unit) }) {
                collectAndroidResults(LocalEngine.System, singleTurn = false, silenceDurationMs = 1_800) { partial ->
                    when (++starts) {
                        1 -> "Hello"
                        2 -> {
                            partial("noise")
                            ""
                        }
                        else -> {
                            stopped.await()
                            ""
                        }
                    }
                }
            }
        }
        asr.start {}
        advanceTimeBy(101)
        assertEquals(3, starts)
        assertEquals(ASRStatus.Listening, asr.state.value.status)
        assertEquals("Hello", asr.state.value.transcript)
        asr.stop()
        runCurrent()
        assertEquals(ASRStatus.Idle, asr.state.value.status)
        assertEquals("Hello", asr.state.value.voiceTurn.finalText)
        asr.dispose()
    }

    @Test fun persistentBusyStopsAfterThreeRetries() = runTest {
        var starts = 0
        val asr = AndroidOnDeviceASRController(listOf(LocalEngine.System), { true }, {
            listen(stop = {}) {
                collectAndroidResults(LocalEngine.System, singleTurn = true, silenceDurationMs = 1_800) {
                    starts++
                    null
                }
            }
        })
        asr.start {}
        advanceTimeBy(301)
        assertEquals(4, starts)
        assertEquals(ASRStatus.Error, asr.state.value.status)
        assertEquals("Android speech recognition error: 8", asr.state.value.errorMessage)
        asr.dispose()
    }

    @Test fun fallbackOnlyBeforeSpeechAndPauseWaitsForFinal() = runTest {
        val tried = mutableListOf<LocalEngine>()
        val endpoint = CompletableDeferred<Unit>()
        val final = CompletableDeferred<String>()
        var stops = 0
        val asr = controller { engine ->
            tried.add(engine)
            if (engine != LocalEngine.System) error("unavailable")
            listen(stop = { stops++ }) {
                level(-1f)
                level(1.2f)
                begin()
                text("test", final = false)
                endpoint.await()
                end()
                text(final.await(), final = true)
            }
        }
        asr.start {}
        runCurrent()
        assertEquals(LocalEngine.entries, tried)
        val turn = asr.state.value.voiceTurn
        assertTrue(turn.itemId != null && !turn.speechEnded)
        assertEquals(listOf(0f, 1f), asr.state.value.amplitudes)
        endpoint.complete(Unit)
        runCurrent()
        asr.pauseCapture()
        asr.pauseCapture()
        runCurrent()
        assertEquals(1, stops)
        assertEquals(ASRStatus.Listening, asr.state.value.status)
        assertTrue(asr.state.value.voiceTurn.speechEnded)
        assertFalse(asr.state.value.voiceTurn.isComplete)
        final.complete("tested")
        runCurrent()
        assertEquals(turn.itemId, asr.state.value.voiceTurn.itemId)
        assertEquals("tested", asr.state.value.voiceTurn.finalText)
        assertTrue(asr.state.value.voiceTurn.isComplete)
        asr.dispose()
    }

    @Test fun speechFailureDoesNotReopenOrSubmitPartial() = runTest {
        val tried = mutableListOf<LocalEngine>()
        val asr = controller { engine ->
            tried.add(engine)
            listen(stop = {}) {
                text("unfinished", final = false)
                error("interrupted")
            }
        }
        asr.start {}
        runCurrent()
        assertEquals(listOf(LocalEngine.Advanced), tried)
        assertEquals(ASRStatus.Error, asr.state.value.status)
        assertEquals("interrupted", asr.state.value.errorMessage)
        assertFalse(asr.state.value.voiceTurn.isComplete)
        asr.dispose()
    }

    @Test fun manualStopDrainsOnceAndDisposeCancelsNextCapture() = runTest {
        val result = CompletableDeferred<String>()
        var closes = 0
        var stops = 0
        val asr = controller {
            try {
                listen(stop = { stops++ }) {
                    if (closes > 0) awaitCancellation()
                    text(result.await(), final = true)
                }
            } finally {
                closes++
            }
        }
        var heard = ""
        asr.start { heard = it }
        runCurrent()
        asr.stop()
        asr.stop()
        runCurrent()
        assertEquals(ASRStatus.Stopping, asr.state.value.status)
        assertEquals(1, stops)
        result.complete("done")
        runCurrent()
        assertEquals("done", heard)
        assertEquals(ASRStatus.Idle, asr.state.value.status)
        asr.start {}
        runCurrent()
        assertEquals(null, asr.state.value.voiceTurn.itemId)
        asr.dispose()
        asr.dispose()
        runCurrent()
        assertEquals(2, closes)
        assertFalse(asr.state.value.isRecording)
    }

    @Test fun stoppingDuringSetupCancelsWithoutStartingAnotherEngine() = runTest {
        var attempts = 0
        var released = 0
        val asr = controller {
            attempts++
            try {
                awaitCancellation()
            } finally {
                released++
            }
        }
        asr.start {}
        runCurrent()
        asr.stop()
        asr.stop()
        runCurrent()
        assertEquals(ASRStatus.Idle, asr.state.value.status)
        assertEquals(1, attempts)
        assertEquals(1, released)
        asr.dispose()
    }

    @Test fun permissionFailureNeverFallsBack() = runTest {
        val tried = mutableListOf<LocalEngine>()
        val asr = controller {
            tried.add(it)
            throw SecurityException("Microphone permission is required")
        }
        asr.start {}
        runCurrent()
        assertEquals(listOf(LocalEngine.Advanced), tried)
        assertEquals(ASRStatus.Error, asr.state.value.status)
        assertEquals("Microphone permission is required", asr.state.value.errorMessage)
        asr.dispose()
    }

    @Test fun missingFinalTimesOutInsteadOfReopening() = runTest {
        var attempts = 0
        val asr = controller {
            attempts++
            listen(stop = {}) { awaitCancellation() }
        }
        asr.start {}
        runCurrent()
        asr.stop()
        advanceUntilIdle()
        assertEquals(1, attempts)
        assertEquals(ASRStatus.Error, asr.state.value.status)
        assertEquals("Timed out waiting for final ASR result", asr.state.value.errorMessage)
        asr.dispose()
    }
}
