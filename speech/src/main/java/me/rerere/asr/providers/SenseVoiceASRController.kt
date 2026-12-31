package me.rerere.asr.providers

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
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
import me.rerere.asr.ASRProviderSetting.SenseVoice
import me.rerere.asr.ASRState
import me.rerere.asr.ASRStatus
import me.rerere.asr.ASRVoiceTurn
import me.rerere.asr.appendAmplitude
import me.rerere.asr.calculateRmsAmplitude
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

private val metadata = Regex("""<\|[^|>]*\|>""")
internal fun cleanSenseText(text: String) = text.replace(metadata, "").trim()

internal fun joinSenseText(left: String, right: String): String {
    if (left.isEmpty()) return right
    if (right.isEmpty()) return left
    fun Char.latinWord() = isDigit() || Character.UnicodeScript.of(code) == Character.UnicodeScript.LATIN
    val space = right.first().latinWord() && (left.last().latinWord() || left.last() in ".,?!:;")
    return if (space) "$left $right" else left + right
}

internal typealias EngineLease = suspend (suspend (SenseEngine) -> Unit) -> Unit
internal typealias Capture = suspend (stopping: () -> Boolean, emit: suspend (ByteArray) -> Unit) -> Unit

class SenseVoiceASRController internal constructor(
    private val singleTurn: Boolean,
    private val lease: EngineLease,
    private val capture: Capture = ::recordSenseAudio,
    private val main: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val worker: CoroutineDispatcher = Dispatchers.IO,
    private val missingMessage: String = MISSING_MODEL,
    private val silenceMs: Int = 1200,
    private val onFinished: () -> Unit = {},
) : ASRController {
    constructor(
        context: Context,
        provider: SenseVoice,
        singleTurn: Boolean = false,
        missingMessage: String = MISSING_MODEL,
        onFinished: () -> Unit = {},
    ) : this(
        singleTurn = singleTurn,
        missingMessage = missingMessage,
        silenceMs = provider.silenceDurationMs.coerceIn(400, 5000),
        lease = { block -> SenseVoiceModelManager.withEngine(SenseVoiceModelManager.directory(context), provider, block = block) },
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
                val message = if (e.message == MISSING_MODEL) missingMessage else e.message ?: e.toString()
                mutableState.update { it.copy(status = ASRStatus.Error, errorMessage = message) }
            } finally {
                onFinished()
            }
        }
    }

    private suspend fun listen(engine: SenseEngine, notify: (String) -> Unit) = coroutineScope {
        // Keep reading the microphone during offline inference. Never drop final segments or
        // queue obsolete partials when a slow CPU takes longer than the preview interval.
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
        // Sherpa lowers its VAD threshold after maxSpeechDuration, but an uninterrupted
        // signal can outlive that limit. Bound native and preview buffers independently.
        val audio = FloatArray(SAMPLE_RATE * 25 + WINDOW)
        var quietAfterSplit = -1
        var used = 0
        val prefix = ArrayDeque<FloatArray>()

        suspend fun publish(text: String, complete: Boolean) = withContext(main) {
            notify(text)
            mutableState.update {
                val turn = if (complete) ASRVoiceTurn("sense-$segment", true, text) else it.voiceTurn
                it.copy(transcript = text, voiceTurn = turn)
            }
        }

        // 噪声也会触发 VAD，识别不出文字时撤销这句话，否则使用方会一直以为用户还在说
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
                check(!SenseVoiceModelManager.deleting) { MISSING_MODEL }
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
                        voiceTurn = if (speaking) ASRVoiceTurn(itemId = "sense-$segment") else it.voiceTurn,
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
                    // Silero confirms speech after ~200 ms. Include the onset in the first preview.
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

@SuppressLint("MissingPermission") // Permission is requested by the chat / assistant entry point.
internal suspend fun recordSenseAudio(stopping: () -> Boolean, emit: suspend (ByteArray) -> Unit) {
    val channel = AudioFormat.CHANNEL_IN_MONO
    val format = AudioFormat.ENCODING_PCM_16BIT
    val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, channel, format)
    check(minimum > 0) { "16 kHz PCM recording unavailable" }
    val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE, channel, format, maxOf(minimum, WINDOW * 8))
    try {
        check(recorder.state == AudioRecord.STATE_INITIALIZED) { "Cannot initialize microphone" }
        recorder.startRecording()
        check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Cannot start microphone" }
        while (!stopping()) {
            val frame = ByteArray(WINDOW * 2)
            var offset = 0
            while (offset < frame.size) {
                currentCoroutineContext().ensureActive()
                val n = recorder.read(frame, offset, frame.size - offset)
                check(n > 0) { "AudioRecord.read: $n" }
                offset += n
            }
            emit(frame)
        }
    } finally {
        try {
            if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
        } finally {
            recorder.release()
        }
    }
}
