package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import java.time.Clock
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Request-only: never add the moving clock to system instructions or stored history. */
class TransientTurnTimeTransformer(
    private val clock: Clock = Clock.systemDefaultZone(),
) : InputMessageTransformer {
    override suspend fun transform(ctx: TransformerContext, messages: List<UIMessage>) = applyTo(messages)

    internal fun applyTo(messages: List<UIMessage>): List<UIMessage> {
        val index = messages.indexOfLast { it.role == MessageRole.USER && !it.isSynthetic }
        if (index < 0) return messages
        val user = messages[index]
        if (user.isContextCheckpoint || user.isNoticeOnly) return messages
        if (user.parts.any { it is UIMessagePart.Text && "<current_local_time>" in it.text }) return messages
        val time = formatter.format(clock.instant().atZone(clock.zone))
        val tag = UIMessagePart.Text("\n<current_local_time>$time</current_local_time>")
        return messages.toMutableList().apply { this[index] = user.copy(parts = user.parts + tag) }
    }

    private companion object {
        val formatter: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm (EEE, VV, xxx)", Locale.ENGLISH)
    }
}
