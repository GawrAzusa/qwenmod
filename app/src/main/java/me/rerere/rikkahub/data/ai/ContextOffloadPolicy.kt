package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.JsonObject
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.assistant.isClockTool
import me.rerere.rikkahub.data.ai.tools.toolPreviewMetadata
import java.io.File
import java.net.URI
import java.net.URISyntaxException

/** Request-only projection. Neither the agent history nor stored attachments are changed. */
internal object ContextOffloadPolicy {
    private const val protectedRecentMessages = 4
    private const val maxImages = 4
    private const val maxImageBytes = 20L * 1024 * 1024
    private const val maxToolChars = 1200
    private const val previewChars = 200

    fun apply(
        messages: List<UIMessage>,
        estimateBytes: (String) -> Long = ::imageBytes,
    ): List<UIMessage> {
        var slots = maxImages
        var remaining = maxImageBytes
        // Visit newest first, including images inside tool results. Once full, skip even file stats.
        fun retain(image: UIMessagePart.Image): Boolean {
            if (slots == 0 || remaining == 0L) return false
            val size = estimateBytes(image.url)
            if (size > remaining) {
                remaining = 0
                return false
            }
            remaining -= size
            slots--
            return true
        }

        return messages.asReversed().mapIndexed { index, message ->
            val recent = index < protectedRecentMessages
            var imageIndex = 0
            fun project(parts: List<UIMessagePart>): List<UIMessagePart> = parts.asReversed().map { part ->
                when (part) {
                    is UIMessagePart.Image -> {
                        imageIndex++
                        if (recent && retain(part)) part else UIMessagePart.Text(
                            "[Historical image offloaded: msg=${message.id}, ref=$imageIndex]",
                        )
                    }
                    is UIMessagePart.Tool -> {
                        val output = if (recent) part.output else compactText(part)
                        part.copy(output = project(output))
                    }
                    else -> part
                }
            }.asReversed()
            message.copy(parts = project(message.parts))
        }.asReversed()
    }

    private fun compactText(tool: UIMessagePart.Tool): List<UIMessagePart> {
        val texts = tool.output.filterIsInstance<UIMessagePart.Text>()
        val length = texts.sumOf { it.text.length }
        if (length <= maxToolChars) return tool.output
        val preview = buildString(previewChars) {
            for (part in texts) {
                append(part.text, 0, minOf(part.text.length, previewChars - this.length))
                if (this.length == previewChars) break
            }
        }.dropLastWhile { it.isHighSurrogate() }
        val firstText = tool.output.indexOfFirst { it is UIMessagePart.Text }
        return tool.output.mapIndexedNotNull { index, part ->
            when {
                part !is UIMessagePart.Text -> part
                index == firstText -> UIMessagePart.Text(
                    "[Tool output offloaded: tool=${tool.toolName}, chars=$length] $preview",
                    metadata = toolPreviewMetadata(
                        tool.toolName, if (isClockTool(tool.toolName)) tool.inputAsJson() as? JsonObject else null, tool.output,
                    ),
                )
                else -> null
            }
        }
    }

    private fun imageBytes(url: String): Long {
        // Never decode data URLs or open a content/network stream just to estimate its size.
        if (url.startsWith("data:", ignoreCase = true)) return url.length * 3L / 4
        if (url.startsWith("file:/")) {
            val path = try {
                URI(url).path
            } catch (_: URISyntaxException) {
                null // A non-escaped file name still consumes an unknown-size slot.
            }
            if (path != null) File(path).length().takeIf { it > 0 }?.let { return it }
        }
        return maxImageBytes / maxImages
    }
}
