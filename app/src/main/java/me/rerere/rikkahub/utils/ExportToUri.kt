package me.rerere.rikkahub.utils

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.R
import me.rerere.ui.toast.ToastType
import me.rerere.ui.toast.ToasterState
import java.io.File
import java.io.OutputStream

private const val TAG = "ExportToUri"

/**
 * MOD: 把内存里现成的内容（[write] 不会中途等待外部数据）整份覆盖写进用户在"另存为"里选的 [uri]
 * 失败时记日志并弹出导出失败提示，取消照常抛出；写到一半失败或取消时删掉半截目标。返回是否写入成功
 */
suspend fun Context.exportToUri(uri: Uri, toaster: ToasterState, write: suspend (OutputStream) -> Unit): Boolean =
    reportExportFailure(onFailure = { showExportFailure(toaster, it) }) {
        writeTargetOrDelete(
            openTarget = { contentResolver.openOutputStreamForOverwrite(uri) },
            deleteTarget = { contentResolver.deleteExportTarget(uri) },
            write = write,
        )
    }

/**
 * MOD: 内容要从慢的或可能中断的来源读取（如 SSH 工作区）时用，见 [writeUriViaTempFile]。提示规则同 [exportToUri]
 */
suspend fun Context.exportToUriViaTempFile(uri: Uri, toaster: ToasterState, fill: suspend (OutputStream) -> Unit) {
    reportExportFailure(onFailure = { showExportFailure(toaster, it) }) {
        contentResolver.writeUriViaTempFile(uri, cacheDir, fill)
    }
}

/**
 * 先由 [fill] 把内容完整写进 [cacheDir] 的临时文件，成功后才打开 [uri] 覆盖写入：
 * 读取途中失败或取消不碰用户的原文件，写目标时中断才删掉半截目标
 */
suspend fun ContentResolver.writeUriViaTempFile(uri: Uri, cacheDir: File, fill: suspend (OutputStream) -> Unit) {
    exportViaTempFile(
        newTempFile = { File.createTempFile("export_", ".tmp", cacheDir) },
        fillTempFile = { file -> withContext(Dispatchers.IO) { file.outputStream().use { fill(it) } } },
        openTarget = { openOutputStreamForOverwrite(uri) },
        deleteTarget = { deleteExportTarget(uri) },
    )
}

/** 删掉没写完的导出目标；provider 不支持删除时报错，由调用方附在原错误上 */
fun ContentResolver.deleteExportTarget(uri: Uri) {
    check(DocumentsContract.deleteDocument(this, uri)) { "Cannot delete $uri" }
}

private fun Context.showExportFailure(toaster: ToasterState, error: Exception) {
    Log.e(TAG, "export failed", error)
    toaster.show(getString(R.string.chat_page_export_failed, error.message.orEmpty()), type = ToastType.Error)
}

/** 执行 [export]，失败时在调用方的线程上调用 [onFailure] 并返回 false，取消照常抛出 */
internal suspend fun reportExportFailure(onFailure: (Exception) -> Unit, export: suspend () -> Unit): Boolean {
    try {
        export()
        return true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        onFailure(error)
        return false
    }
}

/**
 * 打开 [openTarget] 并用 [write] 写入，要么写完，要么不留半截文件：
 * 打开后没写完（失败或取消，旧内容已被截断、新内容不完整）才用 [deleteTarget] 删掉目标；
 * 打开失败（含无法截断）时原文件没被碰过，不删
 */
internal suspend fun writeTargetOrDelete(
    openTarget: () -> OutputStream,
    deleteTarget: () -> Unit,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    write: suspend (OutputStream) -> Unit,
) {
    var targetOpened = false
    var targetComplete = false
    try {
        withContext(ioDispatcher) {
            val output = openTarget()
            targetOpened = true
            output.use { write(it) }
            targetComplete = true
        }
    } catch (error: Throwable) {
        if (targetOpened && !targetComplete) {
            withContext(NonCancellable + ioDispatcher) {
                runCatching(deleteTarget).onFailure(error::addSuppressed)
            }
        }
        throw error
    }
}

/**
 * 先用 [newTempFile] 建好临时文件、[fillTempFile] 完整写好，成功后才经 [writeTargetOrDelete] 复制到目标
 *
 * 临时文件一建好就登记到外层变量，填充中途失败或取消时 finally 都能删到它，填充本身可以随时取消。
 * 用户在"另存为"里可能选了覆盖一个已有文件：填充失败或取消时目标还没被碰过，不删
 */
internal suspend fun exportViaTempFile(
    newTempFile: () -> File,
    fillTempFile: suspend (File) -> Unit,
    openTarget: () -> OutputStream,
    deleteTarget: () -> Unit,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    var tempFile: File? = null
    try {
        withContext(ioDispatcher) { tempFile = newTempFile() }
        val source = checkNotNull(tempFile)
        fillTempFile(source)
        writeTargetOrDelete(openTarget, deleteTarget, ioDispatcher) { target ->
            source.inputStream().use { it.copyTo(target) }
        }
    } finally {
        tempFile?.let { file -> withContext(NonCancellable + ioDispatcher) { file.delete() } }
    }
}
