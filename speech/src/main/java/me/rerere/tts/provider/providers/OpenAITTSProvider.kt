package me.rerere.tts.provider.providers

import android.content.Context
import android.util.Log
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.tts.model.AudioChunk
import me.rerere.tts.model.AudioFormat
import me.rerere.tts.model.TTSRequest
import me.rerere.tts.provider.TTSProvider
import me.rerere.tts.provider.TTSProviderException
import me.rerere.tts.provider.TTSProviderSetting
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.Base64
import java.util.concurrent.TimeUnit

private const val TAG = "OpenAITTSProvider"
private const val PCM_RATE = 24000
private const val INSTRUCTIONS =
    "You are a text-to-speech reader. Read the user's text aloud verbatim, " +
        "naturally and expressively in its original language. Do not add, omit, translate, summarize, answer, " +
        "or comment on anything—only speak the exact text inside <tts>...</tts>."

class OpenAITTSProvider internal constructor(
    private val httpClient: OkHttpClient,
    private val webSockets: WebSocket.Factory = httpClient,
) : TTSProvider<TTSProviderSetting.OpenAI> {
    constructor() : this(OkHttpClient.Builder().readTimeout(120, TimeUnit.SECONDS).build())

    override fun generateSpeech(
        context: Context,
        providerSetting: TTSProviderSetting.OpenAI,
        request: TTSRequest
    ): Flow<AudioChunk> {
        Log.i(TAG, "generateSpeech: model=${providerSetting.model}, voice=${providerSetting.voice}, chars=${request.text.length}")
        return generateSpeech(providerSetting, request.text)
    }

    internal fun generateSpeech(setting: TTSProviderSetting.OpenAI, text: String): Flow<AudioChunk> {
        val base = setting.baseUrl.trim()
        return if (
            setting.model.contains("realtime", ignoreCase = true) ||
            base.startsWith("wss://", ignoreCase = true) ||
            base.startsWith("ws://", ignoreCase = true)
        ) {
            realtimeSpeech(setting, text)
        } else {
            legacySpeech(setting, text)
        }
    }

    private fun legacySpeech(setting: TTSProviderSetting.OpenAI, text: String) = flow {
        val body = buildJsonObject {
            put("model", setting.model)
            put("input", text)
            put("voice", setting.voice)
            put("response_format", "mp3")
        }
        val request = Request.Builder()
            .url("${setting.baseUrl.trim().trimEnd('/')}/audio/speech")
            .header("Authorization", "Bearer ${setting.apiKey.trim()}")
            .header("Content-Type", "application/json")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        val audio = httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val error = try {
                    (Json.parseToJsonElement(response.body.string()) as? JsonObject)?.errorMessage()
                } catch (_: SerializationException) {
                    null
                }
                throw TTSProviderException(
                    "TTS request failed: ${response.code} ${error ?: response.message}",
                    response.code
                )
            }
            response.body.bytes()
        }
        emit(AudioChunk(audio, AudioFormat.MP3, isLast = true, metadata = setting.metadata()))
    }

    // TtsController prefetches chunks concurrently; each synthesis owns its own Realtime WebSocket.
    private fun realtimeSpeech(setting: TTSProviderSetting.OpenAI, inputText: String) = callbackFlow<AudioChunk> {
        require(setting.apiKey.isNotBlank()) { "OpenAI Realtime TTS API Key is required" }
        val url = openAIRealtimeUrl(setting.baseUrl, setting.model)
        val requestBuilder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${setting.apiKey.trim()}")
        val request = requestBuilder.build()
        val model = request.url.queryParameter("model") ?: setting.model
        val metadata = setting.metadata(model)

        val listener = object : WebSocketListener() {
            private var awaitingUpdate = false
            private var hasAudio = false
            @Volatile var completed = false

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val event = Json.parseToJsonElement(text).jsonObject
                    when (event.string("type")) {
                        "session.created" -> {
                            awaitingUpdate = true
                            webSocket.sendEvent(sessionUpdate(model, setting.voice))
                        }
                        "session.updated" -> {
                            if (!awaitingUpdate) return
                            awaitingUpdate = false
                            webSocket.sendEvent(inputMessage(inputText))
                            webSocket.sendEvent(responseCreate)
                        }
                        "response.output_audio.delta", "response.audio.delta" -> {
                            val data = Base64.getDecoder().decode(event.string("delta").orEmpty())
                            if (data.isNotEmpty()) {
                                hasAudio = true
                                trySend(AudioChunk(data, AudioFormat.PCM, PCM_RATE, metadata = metadata))
                            }
                        }
                        "response.done" -> {
                            val response = event["response"] as? JsonObject
                            val status = response?.string("status")
                            if (status != null && status != "completed") {
                                val details = response["status_details"] as? JsonObject
                                throw TTSProviderException(
                                    details?.errorMessage() ?: "OpenAI Realtime TTS $status",
                                    0
                                )
                            }
                            if (!hasAudio) {
                                throw TTSProviderException("OpenAI Realtime TTS returned no audio", 0)
                            }
                            trySend(
                                AudioChunk(
                                    byteArrayOf(),
                                    AudioFormat.PCM,
                                    PCM_RATE,
                                    isLast = true,
                                    metadata = metadata
                                )
                            )
                            completed = true
                            webSocket.close(1000, "done")
                            channel.close()
                        }
                        "error" -> {
                            throw TTSProviderException(
                                event.errorMessage() ?: "OpenAI Realtime TTS error",
                                0
                            )
                        }
                    }
                } catch (e: TTSProviderException) {
                    completed = true
                    webSocket.cancel()
                    channel.close(e)
                } catch (e: Exception) {
                    completed = true
                    webSocket.cancel()
                    channel.close(TTSProviderException("Invalid OpenAI Realtime TTS event", 0, e))
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
                if (!completed) {
                    channel.close(
                        TTSProviderException("OpenAI Realtime TTS closed before response.done ($code)", 0)
                    )
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!completed) {
                    val detail = t.message ?: response?.message.orEmpty()
                    val msg = if (detail.isNotBlank()) {
                        "OpenAI Realtime TTS connection failed: $detail"
                    } else {
                        "OpenAI Realtime TTS connection failed"
                    }
                    channel.close(TTSProviderException(msg, response?.code ?: 0, t))
                }
            }
        }

        val socket = webSockets.newWebSocket(request, listener)
        val timeout = launch {
            delay(90_000)
            if (!listener.completed) {
                listener.completed = true
                socket.cancel()
                channel.close(TTSProviderException("OpenAI Realtime TTS timed out", 408))
            }
        }
        awaitClose {
            timeout.cancel()
            if (!listener.completed) {
                socket.cancel()
            }
        }
    }.buffer(Channel.UNLIMITED)
}

internal fun openAIRealtimeUrl(baseUrl: String, model: String): String {
    val normalized = baseUrl.trim().replaceFirst(Regex("^ws(s?)://", RegexOption.IGNORE_CASE), "http$1://")
    val base = normalized.toHttpUrl()
    val path = base.encodedPath.trimEnd('/')
    val endpoint = when {
        path.endsWith("/realtime") -> path
        path.endsWith("/v1") -> "$path/realtime"
        else -> "$path/v1/realtime"
    }
    val url = base.newBuilder().encodedPath(endpoint).fragment(null).apply {
        if ("model" !in base.queryParameterNames) {
            addQueryParameter("model", model.trim())
        }
    }.build()
    return url.toString().replaceFirst("http", "ws")
}

internal fun sessionUpdate(model: String, voice: String) = buildJsonObject {
    put("type", "session.update")
    putJsonObject("session") {
        put("type", "realtime")
        putJsonArray("output_modalities") { add(JsonPrimitive("audio")) }
        put("instructions", INSTRUCTIONS)
        putJsonObject("audio") {
            putJsonObject("output") {
                put("voice", voice)
                putJsonObject("format") {
                    put("type", "audio/pcm")
                    put("rate", PCM_RATE)
                }
            }
        }
        put("tool_choice", "none")
        if (model.startsWith("gpt-realtime-2", ignoreCase = true)) {
            putJsonObject("reasoning") { put("effort", "minimal") }
        }
    }
}

private fun inputMessage(text: String) = buildJsonObject {
    put("type", "conversation.item.create")
    putJsonObject("item") {
        put("type", "message")
        put("role", "user")
        putJsonArray("content") {
            addJsonObject {
                put("type", "input_text")
                put("text", "<tts>\n$text\n</tts>")
            }
        }
    }
}

private val responseCreate = buildJsonObject {
    put("type", "response.create")
    putJsonObject("response") {
        putJsonArray("output_modalities") { add(JsonPrimitive("audio")) }
    }
}

private fun WebSocket.sendEvent(event: JsonObject) {
    if (!send(event.toString())) {
        throw TTSProviderException("OpenAI Realtime TTS send failed", 0)
    }
}

private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.errorMessage() = (this["error"] as? JsonObject)?.string("message")

private fun TTSProviderSetting.OpenAI.metadata(model: String = this.model) =
    mapOf("provider" to "openai", "model" to model, "voice" to voice)
