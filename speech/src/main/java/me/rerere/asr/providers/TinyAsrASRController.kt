package me.rerere.asr.providers

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.asr.ASRController
import me.rerere.asr.ASRProviderSetting.TinyAsr
import me.rerere.asr.ASRState
import me.rerere.asr.ASRStatus
import me.rerere.asr.ASRVoiceTurn
import me.rerere.asr.appendAmplitude
import me.rerere.asr.calculateRmsAmplitude
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

class TinyAsrASRController internal constructor(
    private val singleTurn: Boolean,
    private val lease: EngineLease,
    private val capture: Capture = ::recordSenseAudio,
    private val main: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val worker: CoroutineDispatcher = Dispatchers.IO,
    private val missingMessage: String = TINY_MISSING_MODEL,
    private val silenceMs: Int = 1200,
    private val onFinished: () -> Unit = {},
) : ASRController {
    constructor(
        context: Context,
        provider: TinyAsr,
        singleTurn: Boolean = false,
        missingMessage: String = TINY_MISSING_MODEL,
        onFinished: () -> Unit = {},
    ) : this(
        singleTurn = singleTurn,
        missingMessage = missingMessage,
        silenceMs = provider.silenceDurationMs.coerceIn(400, 5000),
        lease = { block ->
            TinyAsrModelManager.withEngine(
                TinyAsrModelManager.directory(context, provider.language),
                provider,
                block = block,
            )
        },
        onFinished = onFinished,
    )

    private val scope = CoroutineScope(SupervisorJob() + main)
    private val mutableState = MutableStateFlow(ASRState(isAvailable = true))
    override val state = mutableState.asStateFlow()
    private val stopping = AtomicBoolean()

    @Synchronized
    override fun start(onTranscriptChange: (String) -> Unit) {
        if (!scope.isActive || state.value.isRecording) return
        stopping.set(false)
        mutableState.value = ASRState(status = ASRStatus.Connecting, isAvailable = true)
        scope.launch {
            try {
                withContext(worker) {
                    lease { engine ->
                        currentCoroutineContext().ensureActive()
                        if (!stopping.get()) listen(engine, onTranscriptChange)
                    }
                }
                mutableState.update { it.copy(status = ASRStatus.Idle) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = if (e.message == TINY_MISSING_MODEL) missingMessage else e.message ?: e.toString()
                mutableState.update { it.copy(status = ASRStatus.Error, errorMessage = message) }
            } finally {
                onFinished()
            }
        }
    }

    private suspend fun listen(engine: SenseEngine, notify: (String) -> Unit) = coroutineScope {
        val frames = Channel<ByteArray>(160)
        val microphone = launch {
            try {
                capture(stopping::get) { frames.send(it) }
            } finally {
                frames.close()
            }
        }
        var committed = ""
        var preview: Job? = null
        var segment = 1
        var nextPreview = SAMPLE_RATE * 35 / 100
        val audio = FloatArray(SAMPLE_RATE * 25 + WINDOW)
        var quietAfterSplit = -1
        var used = 0
        val prefix = ArrayDeque<FloatArray>()

        suspend fun publish(text: String, complete: Boolean) = withContext(main) {
            notify(text)
            mutableState.update {
                val turn = if (complete) ASRVoiceTurn("tiny-$segment", true, text) else it.voiceTurn
                it.copy(transcript = text, voiceTurn = turn)
            }
        }

        fun withdrawTurn() = mutableState.update { it.copy(voiceTurn = ASRVoiceTurn()) }

        suspend fun drain(flushing: Boolean, split: Boolean = false): Boolean {
            var finished = false
            while (true) {
                val samples = engine.nextSegment() ?: break
                preview?.cancelAndJoin()
                preview = null
                val text = cleanSenseText(engine.decode(samples))
                committed = joinSenseText(committed, text)
                finished = !split && committed.isNotBlank() && (flushing || !engine.speaking())
                if (text.isNotBlank() || state.value.transcript != committed || finished) {
                    publish(committed, finished)
                }
                if (!split && committed.isBlank() && !engine.speaking()) withdrawTurn()
                used = 0
                nextPreview = SAMPLE_RATE * 35 / 100
                prefix.clear()
                segment++
            }
            return singleTurn && finished
        }

        try {
            for (frame in frames) {
                ensureActive()
                check(!TinyAsrModelManager.deleting) { TINY_MISSING_MODEL }
                val pcm = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                val samples = FloatArray(WINDOW) { pcm.get() / 32768f }
                engine.accept(samples)
                val speaking = engine.speaking()
                val amplitude = calculateRmsAmplitude(frame, frame.size)
                mutableState.update {
                    if (!it.isAvailable) return@update it
                    it.copy(
                        status = if (stopping.get()) ASRStatus.Stopping else ASRStatus.Listening,
                        amplitudes = it.amplitudes.appendAmplitude(amplitude),
                        voiceTurn = if (speaking) ASRVoiceTurn(itemId = "tiny-$segment") else it.voiceTurn,
                    )
                }
                if (drain(false)) return@coroutineScope
                if (!speaking) {
                    if (quietAfterSplit >= 0) {
                        quietAfterSplit += WINDOW
                        if (quietAfterSplit >= silenceMs * SAMPLE_RATE / 1000) {
                            quietAfterSplit = -1
                            if (committed.isNotBlank()) {
                                publish(committed, true)
                                if (singleTurn) return@coroutineScope
                            } else {
                                withdrawTurn()
                            }
                        }
                    }
                    if (prefix.size == 8) prefix.removeFirst()
                    prefix.addLast(samples)
                    continue
                }
                quietAfterSplit = -1
                while (prefix.isNotEmpty()) {
                    prefix.removeFirst().copyInto(audio, used)
                    used += WINDOW
                }
                samples.copyInto(audio, used)
                used += WINDOW
                if (used >= SAMPLE_RATE * 25) {
                    engine.flush()
                    drain(flushing = true, split = true)
                    quietAfterSplit = 0
                    continue
                }
                if (used >= nextPreview && preview?.isActive != true && !stopping.get()) {
                    nextPreview = used + SAMPLE_RATE / 2
                    val snapshot = audio.copyOf(used)
                    preview = launch {
                        val text = cleanSenseText(engine.decode(snapshot))
                        if (text.isNotEmpty()) publish(joinSenseText(committed, text), false)
                    }
                }
            }
            preview?.cancelAndJoin()
            engine.flush()
            drain(true)
            if (quietAfterSplit >= 0 && committed.isNotBlank()) publish(committed, true)
        } finally {
            microphone.cancelAndJoin()
            preview?.cancelAndJoin()
        }
        Unit
    }

    override fun pauseCapture() = stop()

    override fun stop() {
        if (!state.value.isRecording || (singleTurn && state.value.voiceTurn.isComplete)) return
        stopping.set(true)
        mutableState.update { if (it.isRecording) it.copy(status = ASRStatus.Stopping) else it }
    }

    override fun dispose() {
        stopping.set(true)
        scope.cancel()
        mutableState.update { it.copy(status = ASRStatus.Idle, isAvailable = false) }
    }
}
