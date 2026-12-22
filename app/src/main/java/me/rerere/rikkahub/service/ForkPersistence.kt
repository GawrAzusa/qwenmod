package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.model.Conversation

/**
 * 复制附件并落库一个分支会话，[buildFork] 返回 null 表示找不到分支点。同一个文件只复制一次。
 *
 * 复制阶段每个文件之前都响应取消；落库开始后不可取消，[insert] 抛出异常时必须是没有写入。
 * 所以失败只有两种情况，都还没落库：这时把已经复制出来的文件交给 [deleteCopies] 删掉，不留下半成品。
 *
 * 落库之后分支就算创建成功：[afterInsert]（比如记下记忆整理进度）同样不可取消，它失败时交给 [onAfterInsertFailure]，
 * 仍然返回分支，否则用户以为没创建成功，重试会再多出一个分支
 */
internal suspend fun persistFork(
    buildFork: (copyFile: (String) -> String) -> Conversation?,
    copyFile: (String) -> String,
    insert: suspend (Conversation) -> Unit,
    deleteCopies: (List<String>) -> Unit,
    afterInsert: suspend (Conversation) -> Unit = {},
    onAfterInsertFailure: (Throwable) -> Unit = {},
): Conversation? {
    val job = currentCoroutineContext()[Job]
    val copies = LinkedHashMap<String, String>()
    fun discardCopies() {
        val created = copies.filter { (source, copy) -> source != copy }.values.toList()
        if (created.isNotEmpty()) deleteCopies(created)
    }

    val fork = try {
        buildFork { url ->
            job?.ensureActive()
            copies.getOrPut(url) { copyFile(url) }
        }
    } catch (e: Throwable) {
        discardCopies()
        throw e
    } ?: return null
    withContext(NonCancellable) {
        try {
            insert(fork)
        } catch (e: Throwable) {
            discardCopies()
            throw e
        }
        try {
            afterInsert(fork)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onAfterInsertFailure(e)
        }
    }
    return fork
}
