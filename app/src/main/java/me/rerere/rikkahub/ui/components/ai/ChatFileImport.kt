package me.rerere.rikkahub.ui.components.ai

import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.files.FilesManager

/**
 * 在 [ioDispatcher] 上执行 [copy]，回到调用方线程后返回结果
 *
 * 复制文件的阻塞 IO 不响应协程取消：调用方（例如离开页面后的 rememberCoroutineScope）在复制期间被取消时，
 * 复制仍会跑完，而 withContext 切回调用方时会因取消丢掉结果。所以在 IO 块里先记下结果，
 * 取消时用 [discard] 删掉复制出来的文件，避免留下没有任何地方引用的孤儿文件
 * 返回之后到调用方使用结果之间没有挂起点，调用方拿到结果就能同步提交到界面状态
 */
internal suspend fun <T> importOffMainThread(
    copy: () -> T,
    discard: (T) -> Unit,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
): T {
    var copied: CopiedValue<T>? = null
    try {
        return withContext(ioDispatcher) { copy().also { copied = CopiedValue(it) } }
    } catch (cancelled: CancellationException) {
        copied?.let { value ->
            runCatching { withContext(ioDispatcher + NonCancellable) { discard(value.value) } }
                .onFailure(cancelled::addSuppressed)
        }
        throw cancelled
    }
}

private class CopiedValue<T>(val value: T)

/** 把外部 Uri 复制成聊天附件（IO 线程），读取失败的 Uri 不在结果里 */
internal suspend fun FilesManager.importChatFiles(uris: List<Uri>): List<Uri> = importOffMainThread(
    copy = { createChatFilesByContents(uris) },
    discard = { deleteChatFiles(it) },
)
