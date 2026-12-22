package me.rerere.rikkahub.data.ai.tools.local

import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.mediagen.model.MediaGenerationModel
import me.rerere.mediagen.model.MediaKind
import me.rerere.mediagen.provider.MediaGenerationManager
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.rikkahub.data.datastore.putSettings
import me.rerere.rikkahub.data.datastore.toSettings
import me.rerere.rikkahub.di.preferredAssistantImageModel
import me.rerere.rikkahub.ui.pages.setting.assistantImageChoices
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageGenerationToolTest {
    private val first = MediaGenerationModel("first", MediaKind.IMAGE)
    private val preferred = MediaGenerationModel("preferred", MediaKind.IMAGE)
    private val explicit = MediaGenerationModel("explicit", MediaKind.IMAGE)
    private val video = MediaGenerationModel("video", MediaKind.VIDEO)
    private val provider = MediaGenerationProviderSetting.OpenAI(apiKey = "test", models = listOf(video, first))
    private val unavailable = listOf(
        provider.copy(apiKey = "  "),
        provider.copy(models = listOf(video, first.copy(modelId = ""))),
        MediaGenerationProviderSetting.MiniMax(apiKey = "test", models = listOf(first)),
        MediaGenerationProviderSetting.Aliyun(apiKey = "test"),
    )
    private var providers: List<MediaGenerationProviderSetting> = unavailable + listOf(
        provider,
        provider.copy(models = listOf(preferred, explicit)),
    )
    private var preferredId: String? = preferred.id.toString()
    private var result = """{"data":[{"b64_json":"aW1hZ2U="}]}"""
    private val requests = mutableListOf<Request>()
    private val saved = mutableListOf<Pair<String, String>>()
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        requests += request
        val body = if (request.method == "POST") {
            result.toResponseBody()
        } else {
            "download".toResponseBody("image/webp".toMediaType())
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_2).code(200).message("").body(body).build()
    }.build()
    private val tool = buildImageGenerationTool(
        providers = { providers },
        preferredModelIdProvider = { preferredId },
        manager = MediaGenerationManager(client),
        client = client,
        saveImage = { data, mime ->
            saved += data.decodeToString() to mime
            "file:///upload/created"
        },
    )

    private fun draw(modelId: String? = null, ratio: String? = null, prompt: String = "山间小屋") = runBlocking {
        tool.execute(buildJsonObject {
            put("prompt", prompt)
            modelId?.let { put("model_id", it) }
            ratio?.let { put("aspect_ratio", it) }
        })
    }

    private fun lastBody() = Buffer().let { buffer ->
        requests.last().body!!.writeTo(buffer)
        Json.parseToJsonElement(buffer.readUtf8()).jsonObject
    }

    @Test
    fun `ChatGPT model tools and local drawing opt in survive storage independently`() {
        val old = emptyPreferences().toSettings()
        val model = Model(modelId = "chat", tools = setOf(BuiltInTools.Search))
        val account = ProviderSetting.ChatGPT(models = listOf(model))
        val enabled = account.editModel(model.copy(tools = model.tools + BuiltInTools.ImageGeneration))
        val assistant = old.assistants.first()
        val updated = old.copy(
            providers = listOf(enabled),
            assistants = listOf(assistant.copy(localTools = assistant.localTools + LocalToolOption.ImageGeneration)),
        )
        val restored = mutablePreferencesOf().apply { putSettings(updated) }.toSettings()
        val storedModel = (restored.providers.single() as ProviderSetting.ChatGPT).models.single()
        assertEquals(setOf(BuiltInTools.Search, BuiltInTools.ImageGeneration), storedModel.tools)
        assertTrue(LocalToolOption.ImageGeneration in restored.assistants.single().localTools)
        assertTrue(restored.mediaGenerationProviders.isEmpty())
    }

    @Test
    fun `assistant picker survives preferences and the live LocalTools binding resolves each request`() {
        val old = emptyPreferences().toSettings()
        assertEquals("", old.displaySetting.defaultAssistantImageModelId)
        val configured = old.copy(
            mediaGenerationProviders = providers,
            displaySetting = old.displaySetting.copy(defaultAssistantImageModelId = preferred.id.toString()),
        )
        val stored = mutablePreferencesOf().apply { putSettings(configured) }
        val settings = MutableStateFlow(stored.toSettings())
        assertEquals(
            listOf(first, preferred, explicit).map { it.id.toString() },
            settings.value.assistantImageChoices().keys.toList()
        )
        val local = buildImageGenerationTool(
            providers = { settings.value.mediaGenerationProviders },
            preferredModelIdProvider = settings::preferredAssistantImageModel,
            manager = MediaGenerationManager(client),
            client = client,
            saveImage = { _, _ -> "file:///drawing.png" },
        )
        fun submit() = runBlocking {
            local.execute(buildJsonObject { put("prompt", "draw") })
            lastBody()["model"]!!.jsonPrimitive.content
        }
        assertEquals("preferred", submit())
        settings.value = configured.copy(displaySetting = old.displaySetting)
        assertEquals("first", submit())
    }

    @Test
    fun `explicit model overrides preferred UUID then falls back to first usable image model`() {
        draw("explicit")
        assertEquals("explicit", lastBody()["model"]!!.jsonPrimitive.content)
        draw("missing")
        assertEquals("preferred", lastBody()["model"]!!.jsonPrimitive.content)
        preferredId = "removed"
        draw("video")
        assertEquals("first", lastBody()["model"]!!.jsonPrimitive.content)
    }

    @Test
    fun `unconfigured or unusable providers return settings guidance without submission`() {
        for (settings in listOf(emptyList(), unavailable)) {
            providers = settings
            val text = (draw().single() as UIMessagePart.Text).text
            assertTrue(text.contains("媒体生成 / 助手默认绘图模型"))
        }
        assertTrue(requests.isEmpty())
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `inline bytes become a local image and text with a resolution for pixel based models`() {
        assertEquals("generate_image", tool.name)
        assertEquals(listOf("prompt"), (tool.parameters() as InputSchema.Obj).required)
        val parts = draw(ratio = "16:9")
        assertEquals("山间小屋", lastBody()["prompt"]!!.jsonPrimitive.content)
        assertEquals("1536x864", lastBody()["size"]!!.jsonPrimitive.content)
        assertEquals(listOf("image" to "image/png"), saved)
        assertEquals("file:///upload/created", parts.filterIsInstance<UIMessagePart.Image>().single().url)
        assertTrue(parts.filterIsInstance<UIMessagePart.Text>().single().text.contains("preferred"))
    }

    @Test
    fun `provider supporting aspect ratios receives ratio instead of pixel dimensions`() {
        providers = listOf(MediaGenerationProviderSetting.OpenRouter(apiKey = "test", models = listOf(first)))
        draw(ratio = "9:16")
        assertEquals("9:16", lastBody()["aspect_ratio"]!!.jsonPrimitive.content)
        assertNull(lastBody()["size"])
    }

    @Test
    fun `remote output is downloaded before returning without forwarding credentials to CDN`() {
        result = """{"data":[{"url":"https://cdn.example/image"}]}"""
        val parts = draw()
        assertEquals(2, requests.size)
        assertNull(requests.last().header("Authorization"))
        assertEquals(listOf("download" to "image/webp"), saved)
        assertEquals("file:///upload/created", parts.filterIsInstance<UIMessagePart.Image>().single().url)
    }

    @Test
    fun `invalid input and missing output never report successful generation`() {
        assertThrows(IllegalArgumentException::class.java) { draw(prompt = "  ") }
        assertThrows(IllegalArgumentException::class.java) { draw(ratio = "not-a-ratio") }
        assertTrue(requests.isEmpty())
        result = """{"data":[]}"""
        assertThrows(IllegalStateException::class.java) { draw() }
        assertTrue(saved.isEmpty())
    }
}
