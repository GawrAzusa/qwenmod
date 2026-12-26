package me.rerere.tts.provider.providers

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.tts.controller.collectToResponse
import me.rerere.tts.controller.retryingSynthesis
import me.rerere.tts.model.AudioFormat
import me.rerere.tts.provider.TTSProviderException
import me.rerere.tts.provider.TTSProviderSetting
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.Timeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.ProtocolException
import java.util.Base64

class OpenAITTSProviderTest {

    @Test
    fun `default OpenAI TTS setting targets gpt-realtime-2_1-mini and marin`() {
        val setting = TTSProviderSetting.OpenAI()
        assertEquals("gpt-realtime-2.1-mini", setting.model)
        assertEquals("marin", setting.voice)
    }

    @Test
    fun `openAIRealtimeUrl normalizes http and ws endpoints`() {
        assertEquals(
            "wss://api.openai.com/v1/realtime?model=gpt-realtime-2.1-mini",
            openAIRealtimeUrl("https://api.openai.com/v1", "gpt-realtime-2.1-mini")
        )
        assertEquals(
            "wss://proxy.example.com/v1/realtime?model=gpt-realtime-2.1",
            openAIRealtimeUrl("https://proxy.example.com", "gpt-realtime-2.1")
        )
        assertEquals(
            "wss://proxy.example.com/custom/realtime?foo=bar&model=gpt-realtime-2.1-mini",
            openAIRealtimeUrl("wss://proxy.example.com/custom/realtime?foo=bar", "gpt-realtime-2.1-mini")
        )
    }

    @Test
    fun `realtimeSpeech streams 24kHz PCM chunks and minimal reasoning for gpt-realtime-2_1-mini`() = runBlocking {
        val sentFrames = mutableListOf<String>()
        var capturedRequest: Request? = null
        val chunk1 = byteArrayOf(1, 2, 3, 4)
        val chunk2 = byteArrayOf(5, 6, 7, 8)

        val wsFactory = WebSocket.Factory { request, listener ->
            capturedRequest = request
            object : FakeWebSocket(request) {
                init {
                    listener.onMessage(this, """{"type":"session.created"}""")
                }

                override fun send(text: String): Boolean {
                    sentFrames += text
                    val type = Json.parseToJsonElement(text).jsonObject["type"]?.jsonPrimitive?.content
                    when (type) {
                        "session.update" -> {
                            listener.onMessage(this, """{"type":"session.updated"}""")
                        }
                        "response.create" -> {
                            val b1 = Base64.getEncoder().encodeToString(chunk1)
                            val b2 = Base64.getEncoder().encodeToString(chunk2)
                            listener.onMessage(this, """{"type":"response.output_audio.delta","delta":"$b1"}""")
                            listener.onMessage(this, """{"type":"response.output_audio.delta","delta":"$b2"}""")
                            listener.onMessage(this, """{"type":"response.done","response":{"status":"completed"}}""")
                        }
                    }
                    return true
                }
            }
        }

        val provider = OpenAITTSProvider(OkHttpClient(), wsFactory)
        val setting = TTSProviderSetting.OpenAI(
            apiKey = "test-openai-key",
            baseUrl = "https://api.openai.com/v1",
            model = "gpt-realtime-2.1-mini",
            voice = "marin"
        )
        val chunks = provider.generateSpeech(setting, "你好，大小姐").toList()

        assertEquals("https://api.openai.com/v1/realtime?model=gpt-realtime-2.1-mini", capturedRequest?.url?.toString())
        assertEquals("Bearer test-openai-key", capturedRequest?.header("Authorization"))
        assertEquals(3, sentFrames.size)

        val sessionObj = Json.parseToJsonElement(sentFrames[0]).jsonObject["session"]!!.jsonObject
        assertEquals("realtime", sessionObj["type"]?.jsonPrimitive?.content)
        assertEquals("audio", sessionObj["output_modalities"]?.jsonArray?.single()?.jsonPrimitive?.content)
        assertEquals("minimal", sessionObj["reasoning"]?.jsonObject?.get("effort")?.jsonPrimitive?.content)
        val audioOut = sessionObj["audio"]!!.jsonObject["output"]!!.jsonObject
        assertEquals("marin", audioOut["voice"]?.jsonPrimitive?.content)
        assertEquals("audio/pcm", audioOut["format"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
        assertEquals(24000, audioOut["format"]?.jsonObject?.get("rate")?.jsonPrimitive?.content?.toInt())

        assertEquals(3, chunks.size)
        assertArrayEquals(chunk1, chunks[0].data)
        assertEquals(AudioFormat.PCM, chunks[0].format)
        assertEquals(24000, chunks[0].sampleRate)
        assertFalse(chunks[0].isLast)
        assertArrayEquals(chunk2, chunks[1].data)
        assertTrue(chunks[2].isLast)
        assertEquals(0, chunks[2].data.size)
    }

    @Test
    fun `sessionUpdate omits reasoning for older gpt-realtime-mini`() {
        val obj = sessionUpdate("gpt-realtime-mini", "cedar")["session"]!!.jsonObject
        assertNull(obj["reasoning"])
    }

    @Test
    fun `realtimeSpeech surfaces server error events as TTSProviderException`() = runBlocking {
        val wsFactory = WebSocket.Factory { request, listener ->
            object : FakeWebSocket(request) {
                init {
                    listener.onMessage(
                        this,
                        """{"type":"error","error":{"message":"Invalid voice selection"}}"""
                    )
                }
            }
        }
        val provider = OpenAITTSProvider(OkHttpClient(), wsFactory)
        val setting = TTSProviderSetting.OpenAI(apiKey = "test-key", model = "gpt-realtime-2.1-mini")
        try {
            provider.generateSpeech(setting, "测试").toList()
            fail("Expected TTSProviderException")
        } catch (e: TTSProviderException) {
            assertTrue(e.message!!.contains("Invalid voice selection"))
        }
    }

    private fun realtimeFailure(canSend: Boolean = true, event: WebSocketListener.(WebSocket) -> Unit): Throwable {
        val provider = OpenAITTSProvider(OkHttpClient(), WebSocket.Factory { request, listener ->
            object : FakeWebSocket(request) {
                init { listener.event(this) }
                override fun send(text: String) = canSend
            }
        })
        val setting = TTSProviderSetting.OpenAI(apiKey = "test-key", model = "gpt-realtime-2.1-mini")
        return checkNotNull(runCatching { runBlocking { provider.generateSpeech(setting, "测试").toList() } }.exceptionOrNull())
    }

    private fun WebSocketListener.audio(webSocket: WebSocket, pcm: ByteArray) = onMessage(
        webSocket, """{"type":"response.output_audio.delta","delta":"${Base64.getEncoder().encodeToString(pcm)}"}""",
    )

    private fun upgradeResponse(webSocket: WebSocket, code: Int) = Response.Builder()
        .request(webSocket.request()).protocol(Protocol.HTTP_1_1).code(code).message("rejected").build()

    @Test
    fun `dropped realtime connection fails like any other network error`() {
        assertTrue(realtimeFailure { onFailure(it, IOException("connection reset"), null) } is IOException)
        assertTrue(realtimeFailure(canSend = false) { onMessage(it, """{"type":"session.created"}""") } is IOException)
        for (code in listOf(1001, 1005, 1011, 1013)) {
            assertTrue("$code", realtimeFailure { onClosing(it, code, "") } is IOException)
        }
        val overloaded = realtimeFailure { onFailure(it, ProtocolException("Expected 101"), upgradeResponse(it, 503)) }
        assertTrue((overloaded as TTSProviderException).isRetryable)
    }

    @Test
    fun `retry after a mid-stream drop starts over without repeating the received audio`() = runTest {
        val full = byteArrayOf(1, 2, 3, 4)
        var attempts = 0
        val provider = OpenAITTSProvider(OkHttpClient(), WebSocket.Factory { request, listener ->
            val attempt = ++attempts
            object : FakeWebSocket(request) {
                init {
                    if (attempt == 1) {
                        listener.audio(this, full.copyOf(2))
                        listener.onFailure(this, IOException("connection reset"), null)
                    } else {
                        listener.audio(this, full)
                        listener.onMessage(this, """{"type":"response.done","response":{"status":"completed"}}""")
                    }
                }
            }
        })
        val setting = TTSProviderSetting.OpenAI(apiKey = "test-key", model = "gpt-realtime-2.1-mini")
        val response = retryingSynthesis(onRetry = { _, _, _ -> }) {
            collectToResponse(provider.generateSpeech(setting, "测试"))
        }
        assertEquals(2, attempts)
        assertArrayEquals(full, response.audioData)
    }

    @Test
    fun `retry gives up at once on a rejected key and after three dropped connections`() = runTest {
        for ((expected, event) in listOf<Pair<Int, WebSocketListener.(WebSocket) -> Unit>>(
            1 to { onFailure(it, ProtocolException("Expected 101"), upgradeResponse(it, 401)) },
            3 to { onFailure(it, IOException("connection reset"), null) },
        )) {
            var attempts = 0
            val failure = runCatching {
                retryingSynthesis(onRetry = { _, _, _ -> }) {
                    attempts++
                    throw realtimeFailure(event = event)
                }
            }.exceptionOrNull()
            assertEquals("$failure", expected, attempts)
        }
    }

    @Test
    fun `cancelling a synthesis is not retried as a dropped connection`() = runTest {
        var attempts = 0
        val provider = OpenAITTSProvider(OkHttpClient(), WebSocket.Factory { request, listener ->
            attempts++
            object : FakeWebSocket(request) {
                init { listener.audio(this, byteArrayOf(1, 2)) }
                // 和 OkHttp 一样，取消连接后会再收到一次网络失败
                override fun cancel() = listener.onFailure(this, IOException("Canceled"), null)
            }
        })
        val setting = TTSProviderSetting.OpenAI(apiKey = "test-key", model = "gpt-realtime-2.1-mini")
        var failure: Throwable? = null
        val synthesis = launch {
            failure = runCatching {
                retryingSynthesis(onRetry = { _, _, _ -> }) { collectToResponse(provider.generateSpeech(setting, "测试")) }
            }.exceptionOrNull()
        }
        runCurrent()
        synthesis.cancelAndJoin()
        assertEquals(1, attempts)
        assertTrue("$failure", failure is CancellationException)
    }

    @Test
    fun `rejected realtime connection stays permanent`() {
        val unauthorized = realtimeFailure { onFailure(it, ProtocolException("Expected 101"), upgradeResponse(it, 401)) }
        assertEquals(401, (unauthorized as TTSProviderException).statusCode)
        assertFalse(unauthorized.isRetryable)
        for (code in listOf(1008, 3000)) {
            val rejected = realtimeFailure { onClosing(it, code, "invalid_api_key") }
            assertFalse("$code", (rejected as TTSProviderException).isRetryable)
        }
    }

    @Test
    fun `legacySpeech routes non-realtime models to HTTP audio speech endpoint`() = runBlocking {
        var capturedRequest: Request? = null
        val mp3Bytes = byteArrayOf(0x49, 0x44, 0x33)
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                capturedRequest = chain.request()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(mp3Bytes.toResponseBody("audio/mpeg".toMediaType()))
                    .build()
            }
            .build()

        val provider = OpenAITTSProvider(client)
        val setting = TTSProviderSetting.OpenAI(
            apiKey = "legacy-key",
            baseUrl = "https://api.openai.com/v1",
            model = "gpt-4o-mini-tts",
            voice = "alloy"
        )
        val chunks = provider.generateSpeech(setting, "Hello").toList()
        assertEquals("https://api.openai.com/v1/audio/speech", capturedRequest?.url?.toString())
        assertEquals(1, chunks.size)
        assertEquals(AudioFormat.MP3, chunks[0].format)
        assertTrue(chunks[0].isLast)
        assertArrayEquals(mp3Bytes, chunks[0].data)
    }

    private open class FakeWebSocket(private val req: Request) : WebSocket {
        override fun request(): Request = req
        override fun queueSize(): Long = 0L
        override fun send(text: String): Boolean = true
        override fun send(bytes: ByteString): Boolean = true
        // 和 OkHttp 一样拒绝不能主动发送的关闭码
        override fun close(code: Int, reason: String?): Boolean {
            require(code in 1000..4999 && code !in 1004..1006 && code !in 1015..2999) { "Code $code is reserved" }
            return true
        }
        override fun cancel() = Unit
    }
}
