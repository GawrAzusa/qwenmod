package me.rerere.asr.providers

import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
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
        assertTrue(defaults.preferGenAi && defaults.autoDownloadModel && defaults.preferOfflineFallback)
        assertTrue(defaults.supportsServerVadVoiceMode)
        assertTrue(AndroidOnDevice::class in ASRProviderSetting.Types)
        val provider = defaults.copy(
            language = "cmn-Hans-CN", preferGenAi = false, autoDownloadModel = false, preferOfflineFallback = false,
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

    private fun controller(recognize: suspend LocalCapture.(LocalEngine) -> Unit) =
        AndroidOnDeviceASRController(AndroidOnDevice().engines(31), { true }, recognize)

    @Test fun mlKitDictationAccumulatesButVoiceEndsAfterOneUtterance() = runTest {
        for (singleTurn in listOf(false, true)) {
            val updates = mutableListOf<String>()
            val asr = controller {
                listen(stop = {}) {
                    collectResponses(flowOf(
                        SpeechRecognizerResponse.AudioLevelResponse(50),
                        SpeechRecognizerResponse.PartialTextResponse("Hel"),
                        SpeechRecognizerResponse.FinalTextResponse("Hello", emptyList()),
                        SpeechRecognizerResponse.PartialTextResponse("wo"),
                        SpeechRecognizerResponse.FinalTextResponse("world", emptyList()),
                        SpeechRecognizerResponse.CompletedResponse,
                    ), singleTurn)
                }
            }
            asr.start { updates.add(it) }
            assertEquals(ASRStatus.Connecting, asr.state.value.status)
            runCurrent()
            val expected = if (singleTurn) listOf("Hel", "Hello") else listOf("Hel", "Hello", "Hello wo", "Hello world")
            assertEquals(expected, updates)
            assertEquals(expected.last(), asr.state.value.transcript)
            assertEquals(listOf(0.5f), asr.state.value.amplitudes)
            assertTrue(asr.state.value.voiceTurn.isComplete)
            assertEquals(if (singleTurn) "Hello" else "world", asr.state.value.voiceTurn.finalText)
            assertEquals(ASRStatus.Idle, asr.state.value.status)
            asr.dispose()
        }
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
