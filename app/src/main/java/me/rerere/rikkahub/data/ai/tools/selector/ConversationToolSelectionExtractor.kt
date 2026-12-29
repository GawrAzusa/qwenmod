package me.rerere.rikkahub.data.ai.tools.selector

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation

data class ConversationRoutingSnapshot(
    val userMessageId: String,
    val userText: String,
    val attachments: Set<AttachmentKind>,
    val stickyToolNames: List<String>,
    val usedToolNames: Set<String>,
    val forcedToolNames: Set<String>,
    val enabledSkillNames: Set<String>,
)

/**
 * 从会话历史推导本轮路由输入：
 * - 最近一条用户消息文本与附件类型
 * - 最近一次实际发生过工具调用的助手消息 -> 粘滞工具（不消耗纯文本轮）
 * - 这条用户消息之前用过的全部工具 -> 恢复用过的工具族
 * - 最近用户消息之后的助手工具调用 -> 审批恢复/续写必须保留的工具
 */
object ConversationToolSelectionExtractor {
    fun extract(
        conversation: Conversation,
        enabledSkillNames: Set<String>,
    ): ConversationRoutingSnapshot? {
        val messages = conversation.currentMessages
        // 一轮中途压缩插入的检查点也是用户角色，但它不开启新的一轮；用户消息被删掉只剩检查点时才用它代替，
        // 否则这一轮已经批准的调用就带不出来
        val userIndex = messages.indexOfLast { it.role == MessageRole.USER && !it.isContextCheckpoint }
            .takeIf { it >= 0 }
            ?: messages.indexOfLast { it.role == MessageRole.USER }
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
                    is UIMessagePart.Document, is UIMessagePart.Video -> add(AttachmentKind.DOCUMENT)
                    is UIMessagePart.Audio -> add(AttachmentKind.AUDIO)
                    else -> Unit
                }
            }
        }
        val usedPerMessage = messages.subList(0, userIndex)
            .filter { it.role == MessageRole.ASSISTANT }
            .map { message -> message.getTools().filter { it.isExecuted }.map { it.toolName } }
        val sticky = usedPerMessage.lastOrNull { it.isNotEmpty() }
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
            usedToolNames = usedPerMessage.flatten().toSet(),
            forcedToolNames = forced,
            enabledSkillNames = enabledSkillNames,
        )
    }
}