package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.assistant.CLOCK_CONFIRMATION
import me.rerere.rikkahub.assistant.TOOL_PREVIEW_SHA256
import me.rerere.rikkahub.assistant.isClockTool
import me.rerere.rikkahub.assistant.sha256
import me.rerere.rikkahub.data.ai.tools.isTruncatedToolOutput
import me.rerere.rikkahub.data.ai.tools.local.ALARM_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.local.SYSTEM_ALARM_RECEIPT
import me.rerere.rikkahub.data.ai.tools.local.SentSystemAlarms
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
    private val offloadedOutput = Regex("""^\[Tool output offloaded: tool=([^,]+), chars=([1-9][0-9]*)] """)

    internal fun previewBinding(name: String, text: String): JsonPrimitive? {
        val kind = when {
            isOffloadedToolOutput(name, text) -> "offloaded"
            isTruncatedToolOutput(text) -> "truncated"
            else -> return null
        }
        return JsonPrimitive("$kind\n$name\n$text".sha256())
    }

    private fun isOffloadedToolOutput(name: String, text: String): Boolean {
        val header = offloadedOutput.find(text) ?: return false
        val (_, tool, count) = header.groupValues
        val length = count.toIntOrNull() ?: return false
        return tool == name && length > maxToolChars && text.length - header.value.length in 1..previewChars
    }

    private fun UIMessage.isTurnInput() =
        role == MessageRole.USER && !isSynthetic && !isNoticeOnly && !isContextCheckpoint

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

        val currentUser = messages.indexOfLast { it.isTurnInput() }
        val recentStart = messages.size - protectedRecentMessages
        // Reserve protected images before considering older tool results, even on long turns.
        fun reserve(parts: List<UIMessagePart>) {
            for (part in parts.asReversed()) {
                if (slots == 0 || remaining == 0L) return
                when (part) {
                    is UIMessagePart.Image -> retain(part)
                    is UIMessagePart.Tool -> reserve(part.output)
                    else -> Unit
                }
            }
        }
        messages.takeLast(protectedRecentMessages).asReversed().forEach { reserve(it.parts) }
        if (currentUser in 0 until recentStart) reserve(messages[currentUser].parts)

        // Clock evidence flows forward within a turn; image budget is allocated newest first below.
        var sentAlarms = SentSystemAlarms()
        val compacted = messages.mapIndexed { position, message ->
            if (position >= recentStart) return@mapIndexed message
            if (message.isTurnInput()) sentAlarms = SentSystemAlarms()
            if (position == currentUser) return@mapIndexed message
            fun compact(part: UIMessagePart, turn: SentSystemAlarms?): UIMessagePart {
                if (part !is UIMessagePart.Tool) return part
                val output = compactText(part, turn)
                if (message.role == MessageRole.ASSISTANT) turn?.recordFromToolPart(part)
                return part.copy(output = output.map { compact(it, null) })
            }
            message.copy(parts = message.parts.map { compact(it, sentAlarms) })
        }
        return compacted.asReversed().mapIndexed { index, message ->
            val position = messages.lastIndex - index
            if (position >= recentStart || position == currentUser) return@mapIndexed message
            var imageIndex = 0
            fun project(parts: List<UIMessagePart>): List<UIMessagePart> = parts.asReversed().map { part ->
                when (part) {
                    is UIMessagePart.Image -> {
                        imageIndex++
                        // Prior turns stay offloaded; spare budget is for earlier images in this turn.
                        if (position > currentUser && retain(part)) part else UIMessagePart.Text(
                            "[Historical image offloaded: msg=${message.id}, ref=$imageIndex]",
                        )
                    }
                    is UIMessagePart.Tool -> part.copy(output = project(part.output))
                    else -> part
                }
            }.asReversed()
            message.copy(parts = project(message.parts))
        }.asReversed()
    }

    private fun compactText(tool: UIMessagePart.Tool, sentAlarms: SentSystemAlarms?): List<UIMessagePart> {
        fun metadata(text: String) = toolPreviewMetadata(
            tool.toolName, if (isClockTool(tool.toolName)) tool.inputAsJson() as? JsonObject else null,
            tool.output, sentAlarms, text,
        )
        val texts = tool.output.filterIsInstance<UIMessagePart.Text>()
        val length = texts.sumOf { it.text.length }
        if (length <= maxToolChars) {
            // A second projection sees the short preview, not the original oversized result.
            val text = tool.output.singleOrNull() as? UIMessagePart.Text ?: return tool.output
            if (!isClockTool(tool.toolName)) return tool.output
            val saved = text.metadata
            val hasEvidence = saved != null &&
                (CLOCK_CONFIRMATION in saved || SYSTEM_ALARM_RECEIPT in saved || TOOL_PREVIEW_SHA256 in saved)
            if (tool.toolName != ALARM_TOOL_NAME && !hasEvidence) return tool.output
            val checked = metadata(text.text)
            return if (checked == saved) tool.output else listOf(text.copy(metadata = checked))
        }
        val preview = buildString(previewChars) {
            for (part in texts) {
                append(part.text, 0, minOf(part.text.length, previewChars - this.length))
                if (this.length == previewChars) break
            }
        }.dropLastWhile { it.isHighSurrogate() }
        val offloadedText = "[Tool output offloaded: tool=${tool.toolName}, chars=$length] $preview"
        val firstText = tool.output.indexOfFirst { it is UIMessagePart.Text }
        return tool.output.mapIndexedNotNull { index, part ->
            when {
                part !is UIMessagePart.Text -> part
                index == firstText -> UIMessagePart.Text(offloadedText, metadata = metadata(offloadedText))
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
