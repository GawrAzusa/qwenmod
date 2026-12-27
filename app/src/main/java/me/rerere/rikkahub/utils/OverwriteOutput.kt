package me.rerere.rikkahub.utils

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * MOD: 打开用户在"另存为"里选的文件用于整份覆盖写入
 *
 * 只用 "w" 打开时，Android 10 起不少 provider 不截断，覆盖一个更大的旧文件会在末尾留下旧数据
 * （zip 的尾部目录因此定位出错，备份直接损坏）。先用 "wt"；provider 不支持时退回 "w" 文件描述符：
 * 可寻址的普通文件手动截断，截断不了就报错，不留下看似成功的坏文件；
 * 管道或套接字没有旧内容可残留（provider 收到的就是写入的全部），直接写
 *
 * 退回路径上报错时只打开过 "w" 而没写任何字节，对普通文件不改变原内容
 */
fun ContentResolver.openOutputStreamForOverwrite(uri: Uri): OutputStream = openForOverwrite(
    openTruncating = { openOutputStream(uri, "wt") },
    openWritable = {
        openFileDescriptor(uri, "w")?.let { ParcelFileDescriptor.AutoCloseOutputStream(it) }
    },
)

/** [ContentResolver.openOutputStreamForOverwrite] 的可测部分：两种打开方式由调用方提供 */
internal fun openForOverwrite(
    openTruncating: () -> OutputStream?,
    openWritable: () -> FileOutputStream?,
    isSeekable: (FileOutputStream) -> Boolean = ::isSeekableFile,
    truncate: (FileOutputStream) -> Unit = { it.channel.truncate(0) },
): OutputStream {
    val truncatingError = try {
        return openTruncating() ?: throw FileNotFoundException("Provider returned no stream for mode wt")
    } catch (error: FileNotFoundException) {
        error
    } catch (error: IllegalArgumentException) {
        error
    } catch (error: UnsupportedOperationException) {
        error
    }
    val stream = try {
        openWritable() ?: throw FileNotFoundException("Provider returned no file descriptor for mode w")
    } catch (error: Exception) {
        error.addSuppressed(truncatingError)
        throw error
    }
    if (!isSeekable(stream)) return stream
    try {
        truncate(stream)
    } catch (error: Exception) {
        runCatching { stream.close() }.onFailure(error::addSuppressed)
        throw IOException("Cannot truncate the selected file before overwriting it", error).apply {
            addSuppressed(truncatingError)
        }
    }
    return stream
}

/** fd 是否是可寻址的普通文件；fstat 本身失败时按可寻址处理，交给后面的截断去报错 */
private fun isSeekableFile(stream: FileOutputStream): Boolean {
    val mode = try {
        Os.fstat(stream.fd).st_mode
    } catch (error: ErrnoException) {
        Log.w("OverwriteOutput", "fstat failed, assume seekable", error)
        return true
    }
    return !OsConstants.S_ISFIFO(mode) && !OsConstants.S_ISSOCK(mode)
}
