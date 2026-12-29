package me.rerere.rikkahub.service

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.common.http.awaitUse
import me.rerere.rikkahub.data.ai.account.ChatGPTAuth
import me.rerere.rikkahub.data.ai.account.GrokAuth
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.data.datastore.getSelectedTTSProvider
import me.rerere.tts.provider.TTSProviderSetting
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.koin.java.KoinJavaComponent
import java.util.concurrent.TimeUnit

internal class WakeConnectionPrewarmer {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var lastWakeMs: Long? = null

    @Synchronized
    internal fun admit(now: Long): Boolean {
        if (lastWakeMs?.let { now - it < 15_000L } == true) return false
        lastWakeMs = now
        return true
    }

    fun onWake(context: Context, settings: Settings) {
        if (!admit(SystemClock.elapsedRealtime())) return
        scope.launch {
            bestEffort {
                val voice = FloatingWakePrefs.voiceReplyEnabled(context)
                    ?: settings.displaySetting.autoPlayTTSAfterGeneration
                val koin = KoinJavaComponent.getKoin()
                warm(settings, voice, koin.get()) { provider ->
                    // Only the shared GoogleProvider owns its in-memory Vertex token cache.
                    // Its read-only model lookup authorizes without starting a generation.
                    koin.get<ProviderManager>().getProviderByType(provider).listModels(provider)
                }
            }
        }
    }

    internal suspend fun warm(
        settings: Settings,
        voice: Boolean,
        shared: OkHttpClient,
        authorizeVertex: suspend (ProviderSetting.Google) -> Unit,
    ) = coroutineScope {
        val provider = settings.getCurrentChatModel()?.findProvider(settings.providers)
        val tts = if (voice) settings.getSelectedTTSProvider() else null
        val client = probeClient(shared)
        for (url in origins(provider, tts, System.currentTimeMillis())) {
            launch {
                bestEffort {
                    val request = Request.Builder().url(url).head().build()
                    client.newCall(request).awaitUse { Unit } // Even 404/405 establishes a reusable connection.
                }
            }
        }
        if (provider is ProviderSetting.Google && provider.vertexAI && provider.useServiceAccount) {
            launch { bestEffort { authorizeVertex(provider) } }
        }
    }

    private suspend fun bestEffort(action: suspend () -> Unit) {
        try {
            withTimeoutOrNull(3_000L) { action() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Speculative only. Never log endpoint, headers, credential or exception text.
        }
    }

    internal fun probeClient(shared: OkHttpClient): OkHttpClient = shared.newBuilder()
        .callTimeout(3, TimeUnit.SECONDS)
        .followRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    internal fun origins(provider: ProviderSetting?, tts: TTSProviderSetting?, now: Long): Set<HttpUrl> = buildSet {
        fun addOrigin(endpoint: String?) {
            val url = endpoint?.toHttpUrlOrNull() ?: return
            if (!url.isHttps || '{' in url.host || '}' in url.host) return
            // Rebuild from the authority only: provider URLs may include secrets in any other component.
            add(HttpUrl.Builder().scheme("https").host(url.host).port(url.port).addPathSegment("favicon.ico").build())
        }
        when (provider) {
            is ProviderSetting.Account -> {
                // AccountCredentialProvider.getCredential may rotate and persist plaintext settings.
                // Check the provider's in-memory expiry only; warm the issuer if refresh is imminent.
                val expires = provider.credential?.expiresAt ?: 0L
                val needsRefresh = expires > 0 && now >= expires - TimeUnit.MINUTES.toMillis(5)
                when (provider) {
                    is ProviderSetting.ChatGPT -> {
                        addOrigin("https://chatgpt.com")
                        if (needsRefresh) addOrigin(ChatGPTAuth.TOKEN_ENDPOINT)
                    }
                    is ProviderSetting.Grok -> {
                        addOrigin("https://api.x.ai")
                        if (needsRefresh) addOrigin(GrokAuth.TOKEN_ENDPOINT)
                    }
                }
            }
            is ProviderSetting.Google -> with(provider) {
                when {
                    !vertexAI -> addOrigin(baseUrl)
                    useInteractionsApi && useServiceAccount && location in setOf("us", "eu") ->
                        addOrigin("https://aiplatform.$location.rep.googleapis.com")
                    else -> addOrigin("https://aiplatform.googleapis.com")
                }
            }
            is ProviderSetting.ApiKey -> addOrigin(provider.baseUrl)
            null -> Unit
        }
        addOrigin(tts?.cloudEndpoint())
    }

    private fun TTSProviderSetting.cloudEndpoint(): String? = when (this) {
        is TTSProviderSetting.SystemTTS -> null
        is TTSProviderSetting.OpenAI -> baseUrl
        is TTSProviderSetting.Gemini -> baseUrl
        is TTSProviderSetting.MiniMax -> baseUrl
        is TTSProviderSetting.Qwen -> baseUrl
        is TTSProviderSetting.Groq -> baseUrl
        is TTSProviderSetting.XAI -> baseUrl
        is TTSProviderSetting.MiMo -> baseUrl
        is TTSProviderSetting.ElevenLabs -> baseUrl
        is TTSProviderSetting.Step -> baseUrl
        is TTSProviderSetting.FishAudio -> baseUrl
        is TTSProviderSetting.Volcengine -> baseUrl
        is TTSProviderSetting.DeepSeek -> baseUrl
    }
}
