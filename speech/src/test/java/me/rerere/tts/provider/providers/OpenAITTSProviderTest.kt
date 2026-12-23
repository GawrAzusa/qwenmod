package me.rerere.tts.provider.providers

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
        override fun close(code: Int, reason: String?): Boolean = true
        override fun cancel() = Unit
    }
}
