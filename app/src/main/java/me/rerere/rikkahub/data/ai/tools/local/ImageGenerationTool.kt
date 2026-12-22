package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.await
import me.rerere.mediagen.model.MediaGenerationModel
import me.rerere.mediagen.model.MediaGenerationOutput
import me.rerere.mediagen.model.MediaGenerationRequest
import me.rerere.mediagen.model.MediaGenerationStatus
import me.rerere.mediagen.model.MediaKind
import me.rerere.mediagen.provider.MediaGenerationManager
import me.rerere.mediagen.provider.MediaGenerationParameter
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.mediagen.provider.capabilities
import okhttp3.Headers.Companion.toHeaders
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.time.Duration.Companion.minutes

private val imageSizes = mapOf(
    "1:1" to "1024x1024", "16:9" to "1536x864", "9:16" to "864x1536",
    "3:2" to "1536x1024", "2:3" to "1024x1536", "4:3" to "1280x960", "3:4" to "960x1280",
)

internal fun buildImageGenerationTool(
    providers: suspend () -> List<MediaGenerationProviderSetting>,
    manager: MediaGenerationManager,
    client: OkHttpClient,
    saveImage: (ByteArray, String) -> String,
    preferredModelIdProvider: () -> String? = { null },
): Tool = Tool(
    name = "generate_image",
    description = "用户要求绘图时，调用独立的媒体生成模型创建图片。图片会直接显示在对话中，无需重复生成。",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putJsonObject("prompt") {
                    put("type", "string")
                    put("description", "详细绘图提示词，包括主体、场景、构图、风格、光线和文字要求。")
                }
                putJsonObject("aspect_ratio") {
                    put("type", "string")
                    put("description", "可选宽高比：${imageSizes.keys.joinToString()}。")
                }
                putJsonObject("model_id") {
                    put("type", "string")
                    put("description", "仅用户指定时填写已配置的绘图模型 ID，否则使用助手默认绘图模型。")
                }
            },
            required = listOf("prompt"),
        )
    },
    execute = execute@{ input ->
        fun argument(name: String): String? = (input.jsonObject[name] as? JsonPrimitive)
            ?.takeIf { it.isString }?.content?.trim()?.takeIf(String::isNotEmpty)
        val prompt = requireNotNull(argument("prompt")) { "请提供详细绘图提示词。" }
        val ratio = argument("aspect_ratio")
        require(ratio == null || ratio in imageSizes) { "不支持此宽高比，可选：${imageSizes.keys.joinToString()}。" }
        val settings = providers()
        val (provider, model) = resolveImageModel(settings, argument("model_id"), preferredModelIdProvider())
            ?: return@execute listOf(UIMessagePart.Text("请先在设置「媒体生成 / 助手默认绘图模型」中配置绘图供应商、密钥和图片模型。"))

        val request = when {
            ratio == null -> MediaGenerationRequest(prompt = prompt)
            MediaGenerationParameter.ASPECT_RATIO in provider.capabilities(MediaKind.IMAGE)!!.parameters ->
                MediaGenerationRequest(prompt = prompt, aspectRatio = ratio)
            provider is MediaGenerationProviderSetting.Volcengine ->
                MediaGenerationRequest(prompt = "$prompt\n画面宽高比：$ratio")
            else -> MediaGenerationRequest(prompt = prompt, resolution = imageSizes.getValue(ratio))
        }
        val task = withTimeoutOrNull(10.minutes) { manager.generate(provider, model, request).last() }
            ?: error("等待图片生成超时，请勿重复提交。")
        check(task.status == MediaGenerationStatus.SUCCEEDED) { "绘图失败：${task.error?.message ?: task.status}" }
        val image = task.outputs.firstOrNull { it.mimeType.startsWith("image/") }
            ?: error("绘图服务未返回图片。")
        val uri = withContext(Dispatchers.IO) {
            val (bytes, mime) = image.readImage(provider, client)
            check(bytes.isNotEmpty()) { "绘图服务返回了空图片。" }
            saveImage(bytes, mime)
        }
        listOf(UIMessagePart.Image(url = uri), UIMessagePart.Text("已使用 ${model.modelId} 生成图片并保存到对话附件。"))
    },
)

private fun resolveImageModel(
    providers: List<MediaGenerationProviderSetting>,
    requested: String?,
    preferred: String?,
): Pair<MediaGenerationProviderSetting, MediaGenerationModel>? {
    // mediagen 没有单独的 enabled 标志；仅使用具备图像能力且已完成配置的条目。
    val candidates = providers.flatMap { provider ->
        if (provider.apiKey.isBlank() || provider.baseUrl.isBlank() || MediaKind.IMAGE !in provider.supportedKinds) {
            return@flatMap emptyList()
        }
        if (provider is MediaGenerationProviderSetting.Aliyun && provider.workspaceId.isBlank() &&
            MediaGenerationProviderSetting.Aliyun.WORKSPACE_PLACEHOLDER in provider.baseUrl
        ) return@flatMap emptyList()
        provider.models.filter { it.kind == MediaKind.IMAGE && it.modelId.isNotBlank() }.map { provider to it }
    }
    return listOfNotNull(requested, preferred).firstNotNullOfOrNull { id ->
        candidates.firstOrNull { (_, model) -> model.id.toString() == id || model.modelId == id }
    } ?: candidates.firstOrNull()
}

// 附件接口接收内存字节，限制未知长度下载，避免错误地址耗尽堆内存。
private const val MAX_DOWNLOAD_BYTES = 32L * 1024 * 1024

private suspend fun MediaGenerationOutput.readImage(
    provider: MediaGenerationProviderSetting,
    client: OkHttpClient,
): Pair<ByteArray, String> {
    data?.let { return it to mimeType }
    val address = checkNotNull(url) { "绘图服务未返回图片地址。" }
    val request = Request.Builder().url(address).headers(provider.downloadHeaders(address).toHeaders()).build()
    return client.newCall(request).await().use { response ->
        check(response.isSuccessful) { "图片下载失败：HTTP ${response.code}" }
        val type = response.body.contentType()
        check(type == null || type.type == "image" || type.subtype == "octet-stream") { "下载结果不是图片。" }
        val source = response.body.source()
        check(!source.request(MAX_DOWNLOAD_BYTES + 1)) { "生成图片超过 32 MiB，无法保存。" }
        source.readByteArray() to if (type?.type == "image") "image/${type.subtype}" else mimeType
    }
}
