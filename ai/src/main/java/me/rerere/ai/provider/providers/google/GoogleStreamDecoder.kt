package me.rerere.ai.provider.providers.google

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.stream.DecodeResult
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.provider.stream.StreamChunkDecoder
import me.rerere.ai.ui.GoogleThoughtMetadata
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.json
import me.rerere.common.http.jsonPrimitiveOrNull
import kotlin.time.Clock

internal class GoogleStreamDecoder(
    private val responseId: String,
    private val model: String,
) : StreamChunkDecoder {
    private val streamState = GoogleStreamState()
    private var finishReason: String? = null
    private var finished = false
    private var toolSequence = 0

    override fun accept(event: SseEvent): DecodeResult {
        if (finished) return DecodeResult(completed = true)
        if (event.data == "[DONE]") return DecodeResult(finish(), completed = true)

        val jsonData = json.parseToJsonElement(event.data).jsonObject
        val blockedReason = jsonData["promptFeedback"]?.jsonObject
            ?.get("blockReason")?.jsonPrimitiveOrNull?.contentOrNull
        if (blockedReason != null) error("Prompt feedback: $blockedReason")

        val chunks = buildList {
            parseUsage(jsonData["usageMetadata"] as? JsonObject)?.let { add(StreamChunk.Usage(it)) }
            val candidate = jsonData["candidates"]?.jsonArray?.firstOrNull()?.jsonObject ?: return@buildList
            candidate["finishReason"]?.jsonPrimitive?.contentOrNull?.let { finishReason = it }
            val content = candidate["content"]?.jsonObject ?: return@buildList
            val parts = content["parts"]?.jsonArray?.mapIndexedNotNull { index, part ->
                parsePart(part.jsonObject, index)
            }.orEmpty()
            addAll(streamState.append(parts, responseId))
            val annotations = parseAnnotations(candidate["groundingMetadata"] as? JsonObject)
            if (annotations.isNotEmpty()) add(StreamChunk.Annotations(annotations))
        }
        return DecodeResult(chunks)
    }

    override fun onClosed(): List<StreamChunk> = finish()

    private fun finish(): List<StreamChunk> {
        if (finished) return emptyList()
        finished = true
        return streamState.finish(finishReason, responseId, model)
    }

    private fun parsePart(part: JsonObject, index: Int): GooglePart? = when {
        part.containsKey("text") -> {
            val text = part["text"]?.jsonPrimitive?.contentOrNull ?: ""
            val metadata = part.toGoogleThoughtMetadata()
            if (part["thought"]?.jsonPrimitive?.booleanOrNull == true) {
                UIMessagePart.Reasoning(text, Clock.System.now(), null, metadata).wrap()
            } else {
                UIMessagePart.Text(text, metadata).wrap()
            }
        }
        part.containsKey("functionCall") -> {
            val functionCall = part["functionCall"]!!.jsonObject
            val toolCallId = functionCall["id"]?.jsonPrimitive?.contentOrNull
                ?: "$responseId:tool-${++toolSequence}"
            UIMessagePart.Tool(
                toolCallId = toolCallId,
                toolName = functionCall["name"]?.jsonPrimitive?.contentOrNull ?: "",
                input = functionCall["args"]?.let(json::encodeToString) ?: "",
                output = emptyList(),
                metadata = GoogleThoughtMetadata(
                    thoughtSignature = part["thoughtSignature"]?.jsonPrimitive?.contentOrNull,
                ).toMetadata(),
            ).wrap()
        }

        part.containsKey("toolCall") -> {
            val toolCall = part["toolCall"]!!.jsonObject
            UIMessagePart.ServerTool(
                toolCallId = toolCall["id"]?.jsonPrimitive?.contentOrNull
                    ?: "$responseId:server-tool-${++toolSequence}",
                toolName = toolCall["toolType"]?.jsonPrimitive?.contentOrNull ?: "",
                input = toolCall["args"],
                status = ServerToolStatus.IN_PROGRESS,
                metadata = ServerToolMetadata(
                    protocol = ServerToolProtocol.GOOGLE_GENERATE_CONTENT,
                    call = part,
                    callIndex = index,
                ).toMetadata(),
            ).wrap()
        }

        part.containsKey("toolResponse") -> {
            val toolResponse = part["toolResponse"]!!.jsonObject
            UIMessagePart.ServerTool(
                toolCallId = toolResponse["id"]?.jsonPrimitive?.contentOrNull
                    ?: "$responseId:server-tool-${++toolSequence}",
                toolName = toolResponse["toolType"]?.jsonPrimitive?.contentOrNull ?: "",
                output = toolResponse["response"],
                status = ServerToolStatus.COMPLETED,
                metadata = ServerToolMetadata(
                    protocol = ServerToolProtocol.GOOGLE_GENERATE_CONTENT,
                    result = part,
                    resultIndex = index,
                ).toMetadata(),
            ).wrap()
        }
        part.containsKey("inlineData") -> {
            val inlineData = part["inlineData"]!!.jsonObject
            val mimeType = inlineData["mimeType"]?.jsonPrimitive?.contentOrNull ?: "image/png"
            require(mimeType.startsWith("image/")) { "Only image mime type is supported" }
            if (part["thought"]?.jsonPrimitive?.booleanOrNull == true) {
                UIMessagePart.Reasoning("[Draft Image]\n", Clock.System.now(), null).wrap()
            } else {
                GooglePart.InlineImage(
                    mimeType = mimeType,
                    data = inlineData["data"]?.jsonPrimitive?.contentOrNull ?: "",
                    metadata = part.toGoogleThoughtMetadata(),
                )
            }
        }
        // Gemini 可能单独下发只含 thoughtSignature 的 part，按空文本处理，由 GoogleStreamState 挂到相邻 part 上
        part.containsKey("thoughtSignature") -> UIMessagePart.Text("", part.toGoogleThoughtMetadata()).wrap()

        // 未知 part 不中断整个流，直接跳过
        else -> null
    }

    private fun parseAnnotations(metadata: JsonObject?): List<UIMessageAnnotation> =
        metadata?.get("groundingChunks")?.jsonArray.orEmpty().mapNotNull { chunk ->
            val web = chunk.jsonObject["web"]?.jsonObject ?: return@mapNotNull null
            val url = web["uri"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val title = web["title"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            UIMessageAnnotation.UrlCitation(title, url)
        }

    private fun parseUsage(usage: JsonObject?): TokenUsage? {
        if (usage == null) return null
        val promptTokens = usage["promptTokenCount"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val thoughtTokens = usage["thoughtsTokenCount"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val cachedTokens = usage["cachedContentTokenCount"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val candidateTokens = usage["candidatesTokenCount"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val totalTokens = usage["totalTokenCount"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        return TokenUsage(
            promptTokens = promptTokens,
            completionTokens = candidateTokens + thoughtTokens,
            totalTokens = totalTokens,
            cachedTokens = cachedTokens,
        )
    }

    /** inlineData 图片直接带解析出的 mime 和原始 base64，不拼成 data URL 再拆开，省掉整段数据的复制 */
    private sealed interface GooglePart {
        data class Ui(val part: UIMessagePart) : GooglePart
        data class InlineImage(val mimeType: String, val data: String, val metadata: JsonObject?) : GooglePart
    }

    private fun UIMessagePart.wrap(): GooglePart = GooglePart.Ui(this)

    private class GoogleStreamState {
        private var sequence = 0
        private var textId: String? = null
        private var textHasMetadata = false
        private var reasoningId: String? = null
        private var reasoningHasMetadata = false
        private var imageId: String? = null
        private val openToolIds = linkedSetOf<String>()

        fun append(parts: List<GooglePart>, responseId: String): List<StreamChunk> = buildList {
            parts.forEach { decoded ->
                val part = when (decoded) {
                    is GooglePart.Ui -> decoded.part
                    is GooglePart.InlineImage -> {
                        addAll(appendImage(decoded, responseId))
                        return@forEach
                    }
                }
                when (part) {
                    is UIMessagePart.Text -> when {
                        part.text.isNotEmpty() -> {
                            addAll(closeReasoning())
                            addAll(closeImage())
                            addAll(closeTools())
                            val id = textId ?: nextId(responseId, "text").also {
                                textId = it
                                add(StreamChunk.TextStart(it, part.metadata))
                            }
                            if (part.metadata != null) textHasMetadata = true
                            add(StreamChunk.TextDelta(id, part.text, part.metadata))
                        }

                        else -> part.metadata?.let { addAll(appendStandaloneMetadata(it, responseId)) }
                    }
                    is UIMessagePart.Reasoning -> if (part.reasoning.isNotEmpty() || part.metadata != null) {
                        addAll(closeText())
                        addAll(closeImage())
                        addAll(closeTools())
                        val id = reasoningId ?: nextId(responseId, "reasoning").also {
                            reasoningId = it
                            add(StreamChunk.ReasoningStart(it, part.metadata))
                        }
                        if (part.metadata != null) reasoningHasMetadata = true
                        add(StreamChunk.ReasoningDelta(id, part.reasoning, part.metadata))
                    }
                    is UIMessagePart.Tool -> {
                        addAll(closeText())
                        addAll(closeReasoning())
                        addAll(closeImage())
                        val id = part.toolCallId.ifBlank { nextId(responseId, "tool") }
                        if (openToolIds.add(id)) add(StreamChunk.ToolCallStart(id, part.toolName, part.metadata))
                        if (part.input.isNotEmpty()) {
                            add(StreamChunk.ToolCallDelta(id, inputDelta = part.input, metadata = part.metadata))
                        }
                    }
                    is UIMessagePart.ServerTool -> {
                        addAll(closeText())
                        addAll(closeReasoning())
                        addAll(closeImage())
                        addAll(
                            closeTools()
                        )
                        if (part.status == ServerToolStatus.IN_PROGRESS) {
                            add(
                                StreamChunk.ServerToolStart(
                                    id = part.toolCallId,
                                    toolName = part.toolName,
                                    input = part.input,
                                    metadata = part.metadata,
                                )
                            )
                        } else {
                            add(
                                StreamChunk.ServerToolEnd(
                                    id = part.toolCallId,
                                    input = part.input,
                                    output = part.output,
                                    status = part.status,
                                    metadata = part.metadata,
                                )
                            )
                        }
                    }
                    else -> Unit
                }
            }
        }

        private fun appendImage(image: GooglePart.InlineImage, responseId: String): List<StreamChunk> = buildList {
            addAll(closeText())
            addAll(closeReasoning())
            addAll(closeTools())
            // 每个 inlineData 都是一张完整图片：同一事件多张或跨事件依次下发时，
            // 都必须先结束上一张，否则多张图片的 base64 会被拼进同一个块 (F-RAI-2)
            addAll(closeImage())
            val id = nextId(responseId, "image")
            imageId = id
            add(StreamChunk.ImageStart(id = id, mimeType = image.mimeType, metadata = image.metadata))
            add(StreamChunk.ImageDelta(id, image.data, image.metadata))
        }

        fun finish(reason: String?, responseId: String, model: String): List<StreamChunk> = buildList {
            addAll(closeText())
            addAll(closeReasoning())
            addAll(closeImage())
            addAll(closeTools())
            add(StreamChunk.Finish(reason, responseId, model))
        }

        /**
         * 处理不带文本的签名 part（`{"thoughtSignature": ...}` 或 `{"text": "", "thoughtSignature": ...}`）：
         * 优先挂到当前还没有签名的文本/思考块上；否则单独开一个空文本块保存签名，保证回放时能原样带回。
         */
        private fun appendStandaloneMetadata(metadata: JsonObject, responseId: String): List<StreamChunk> = buildList {
            val currentText = textId
            val currentReasoning = reasoningId
            when {
                currentText != null && !textHasMetadata -> {
                    textHasMetadata = true
                    add(StreamChunk.TextDelta(currentText, "", metadata))
                }

                currentReasoning != null && !reasoningHasMetadata -> {
                    reasoningHasMetadata = true
                    add(StreamChunk.ReasoningDelta(currentReasoning, "", metadata))
                }

                else -> {
                    addAll(closeText())
                    addAll(closeReasoning())
                    addAll(closeImage())
                    addAll(closeTools())
                    val id = nextId(responseId, "text")
                    textId = id
                    textHasMetadata = true
                    add(StreamChunk.TextStart(id, metadata))
                }
            }
        }

        private fun closeText() = textId?.let {
            textId = null
            textHasMetadata = false
            listOf(StreamChunk.TextEnd(it))
        }.orEmpty()
        private fun closeReasoning() = reasoningId?.let {
            reasoningId = null
            reasoningHasMetadata = false
            listOf(StreamChunk.ReasoningEnd(it))
        }.orEmpty()
        private fun closeImage() = imageId?.let {
            imageId = null
            listOf(StreamChunk.ImageEnd(it))
        }.orEmpty()
        private fun closeTools() = openToolIds.toList().map { StreamChunk.ToolCallEnd(it) }.also {
            openToolIds.clear()
        }
        private fun nextId(responseId: String, kind: String): String =
            "$responseId:$kind-${++sequence}"
    }

    private fun JsonObject.toGoogleThoughtMetadata() =
        this["thoughtSignature"]?.jsonPrimitive?.contentOrNull?.let {
            GoogleThoughtMetadata(thoughtSignature = it).toMetadata()
        }
}
