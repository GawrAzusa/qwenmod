package me.rerere.rikkahub.ui.pages.backup

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream

/**
 * 把 [openSource] 的内容复制成 [cacheDir] 里的临时 zip 交给 [block]（ZipFile 需要随机读取），
 * 结束后无论成功、失败还是取消都删掉临时文件
 *
 * 阻塞复制不响应取消，复制期间被取消时 withContext 会丢掉返回值，
 * 所以临时文件建好就先登记到外层变量，finally 不依赖返回值也能删到它
 */
internal suspend fun <T> withTempCopy(
    cacheDir: File,
    prefix: String,
    openSource: () -> InputStream?,
    ioDispatcher: CoroutineDispatcher,
    block: suspend (File) -> T,
): T {
    var tempFile: File? = null
    try {
        withContext(ioDispatcher) {
            val file = File.createTempFile(prefix, ".zip", cacheDir)
            tempFile = file
            val input = openSource() ?: error("Cannot open the selected file")
            input.use { source -> file.outputStream().use { source.copyTo(it) } }
        }
        return block(checkNotNull(tempFile))
    } finally {
        tempFile?.let { file -> withContext(NonCancellable + ioDispatcher) { file.delete() } }
    }
}
