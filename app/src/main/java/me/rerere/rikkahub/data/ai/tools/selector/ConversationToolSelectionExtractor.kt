package me.rerere.rikkahub.data.ai.tools.selector

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation

data class ConversationRoutingSnapshot(
    val userMessageId: String,
    val userText: String,
    val attachments: Set<AttachmentKind>,
    val stickyToolNames: List<String>,
    val forcedToolNames: Set<String>,
    val enabledSkillNames: Set<String>,
)

/**
 * 从会话历史推导本轮路由输入：
 * - 最近一条用户消息文本与附件类型
 * - 最近一次实际发生过工具调用的助手消息 -> 粘滞工具（不消耗纯文本轮）
 * - 最近用户消息之后的助手工具调用 -> 审批恢复/续写必须保留的工具
 */
object ConversationToolSelectionExtractor {
    fun extract(
        conversation: Conversation,
        enabledSkillNames: Set<String>,
    ): ConversationRoutingSnapshot? {
        val messages = conversation.currentMessages
        val userIndex = messages.indexOfLast { it.role == MessageRole.USER }
        if (userIndex < 0) return null
        val userMessage = messages[userIndex]
        val text = userMessage.parts
            .filterIsInstance<UIMessagePart.Text>()
            .joinToString("\n") { it.text }
            .trim()
        val attachments = buildSet {
            userMessage.parts.forEach { part ->
                when (part) {
                    is UIMessagePart.Image -> add(AttachmentKind.IMAGE)
                    is UIMessagePart.Document -> add(AttachmentKind.DOCUMENT)
                    is UIMessagePart.Audio -> add(AttachmentKind.AUDIO)
                    else -> Unit
                }
            }
        }
        val sticky = messages.subList(0, userIndex)
            .asReversed()
            .firstOrNull { message ->
                message.role == MessageRole.ASSISTANT && message.getTools().any { it.isExecuted }
            }
            ?.getTools()
            ?.filter { it.isExecuted }
            ?.map { it.toolName }
            ?.distinct()
            ?.let { names -> names.takeLast(ToolSelectionEngine.MAX_STICKY).reversed() }
            .orEmpty()

        val forced = messages.subList(userIndex + 1, messages.size)
            .asSequence()
            .filter { it.role == MessageRole.ASSISTANT }
            .flatMap { it.getTools().asSequence() }
            .map { it.toolName }
            .toSet()

        return ConversationRoutingSnapshot(
            userMessageId = userMessage.id.toString(),
            userText = text,
            attachments = attachments,
            stickyToolNames = sticky,
            forcedToolNames = forced,
            enabledSkillNames = enabledSkillNames,
        )
    }
}