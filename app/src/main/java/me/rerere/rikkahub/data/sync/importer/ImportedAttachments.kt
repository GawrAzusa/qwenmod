package me.rerere.rikkahub.data.sync.importer

import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.localFileUrls

/**
 * MOD: 第三方会话导入时存下的附件归导入过程所有，会话落库成功后才移交给会话
 *
 * 导入器先存附件、整段会话解析完才落库，中途解析或落库失败、被取消时这些文件没有会话引用。
 * 附件可能被后面的会话复用（Chatbox 按资源去重），所以不按会话删，而是导入结束时删掉
 * 没被任何已落库会话引用的；被跳过的会话存下的附件也一并清理
 */
internal class ImportedAttachments {
    private val pending = LinkedHashSet<String>()

    /** 登记刚存下的附件地址并原样返回 */
    fun saved(url: String): String = url.also { pending += it }

    /**
     * 落库成功后立即调用，中间不能有挂起点：落库不可取消，返回后会话已提交，
     * 之后才收到的取消不能删掉它引用的文件
     */
    fun committed(conversation: Conversation) {
        pending -= conversation.messageNodes.flatMap { node -> node.messages.flatMap { it.parts } }.localFileUrls()
    }

    internal fun remaining(): List<String> = pending.toList()
}

/** 在 [block] 里导入；结束时（含失败、取消）用 [deleteFiles] 删掉没移交给已落库会话的附件 */
internal suspend fun <T> withImportedAttachments(
    deleteFiles: (List<String>) -> Unit,
    block: suspend (ImportedAttachments) -> T,
): T {
    val attachments = ImportedAttachments()
    try {
        return block(attachments)
    } finally {
        val orphans = attachments.remaining()
        if (orphans.isNotEmpty()) deleteFiles(orphans)
    }
}
