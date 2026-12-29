package me.rerere.rikkahub.service

import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.OAuthCredential
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.tts.provider.TTSProviderSetting
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue

class WakeConnectionPrewarmerTest {
    private val warmer = WakeConnectionPrewarmer()

    @Test
    fun cooldownIsSharedAndDoesNotSlideOnSuppressedWakes() {
        assertTrue(warmer.admit(0))
        assertFalse(warmer.admit(1))
        assertFalse(warmer.admit(14_999))
        assertTrue(warmer.admit(15_000))
    }

    @Test
    fun stripsCredentialsAndDeduplicatesHttpsOriginsOnly() {
        val provider = ProviderSetting.Claude(baseUrl = "https://user:pass@chat.example:8443/private?key=value#id")
        val tts = TTSProviderSetting.OpenAI(baseUrl = "https://chat.example:8443/tts")
        assertEquals(listOf("https://chat.example:8443/favicon.ico"), warmer.origins(provider, tts, 0).map { it.toString() })
        assertTrue(warmer.origins(provider.copy(baseUrl = "http://example.org"), TTSProviderSetting.SystemTTS(), 0).isEmpty())
        assertTrue(warmer.origins(provider.copy(baseUrl = "bad url"), TTSProviderSetting.Qwen(), 0).isEmpty())
    }

    @Test
    fun checksAccountExpiryWithoutSendingCredentialsOrRotatingTokens() {
        val account = ProviderSetting.ChatGPT(credential = OAuthCredential(accessToken = "", expiresAt = 600_000))
        assertEquals(listOf("chatgpt.com"), warmer.origins(account, null, 0).map { it.host })
        assertEquals(setOf("chatgpt.com", "auth.openai.com"), warmer.origins(account, null, 300_000).map { it.host }.toSet())
        assertEquals(setOf("api.x.ai", "auth.x.ai"),
            warmer.origins(ProviderSetting.Grok(credential = account.credential), null, 700_000).map { it.host }.toSet())
    }

    @Test
    fun selectedAssistantOverrideAndVoicePreferenceDriveIndependentSharedPoolProbes() = runBlocking {
        val requests = ConcurrentLinkedQueue<okhttp3.Request>()
        val shared = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests.add(request)
            if (request.url.host == "tts.example") throw IOException("offline")
            Response.Builder().request(request).protocol(Protocol.HTTP_2).code(404).message("missing")
                .body("".toResponseBody()).build()
        }.build()
        val client = warmer.probeClient(shared)
        assertSame(shared.connectionPool, client.connectionPool)
        assertEquals(3_000, client.callTimeoutMillis)
        assertFalse(client.followRedirects)
        val model = Model(providerOverwrite = ProviderSetting.OpenAI(baseUrl = "https://chat.example/v1"))
        val assistant = Assistant(chatModelId = model.id)
        val tts = TTSProviderSetting.OpenAI(baseUrl = "https://tts.example/v1")
        val settings = Settings(
            assistants = listOf(assistant), assistantId = assistant.id,
            providers = listOf(ProviderSetting.OpenAI(models = listOf(model))),
            selectedTTSProviderId = tts.id, ttsProviders = listOf(tts),
        )
        var authorized = false
        warmer.warm(settings, false, shared) { authorized = true }
        assertEquals("chat.example", requests.single().url.host)
        requests.clear()
        warmer.warm(settings, true, shared) { authorized = true }
        assertFalse(authorized)
        assertEquals(setOf("chat.example", "tts.example"), requests.map { it.url.host }.toSet())
        assertTrue(requests.all { it.method == "HEAD" && it.headers.size == 0 })

        val google = ProviderSetting.Google(models = listOf(model.copy(providerOverwrite = null)),
            vertexAI = true, useServiceAccount = true, useInteractionsApi = true, location = "eu")
        requests.clear()
        warmer.warm(settings.copy(providers = listOf(google)), false, shared) {
            authorized = true
            throw IOException("offline")
        }
        assertTrue(authorized)
        assertEquals("aiplatform.eu.rep.googleapis.com", requests.single().url.host)
    }
}
