package me.rerere.rikkahub.utils

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile

class OverwriteOutputTest {
    @get:Rule
    val temp = TemporaryFolder()

    /** 模拟只支持 "w" 且不截断的 provider：写入位置在开头，旧内容不动 */
    private fun nonTruncatingStream(file: File) = FileOutputStream(RandomAccessFile(file, "rw").fd)

    private fun oldBackup(): File = temp.newFile("backup.zip").apply { writeBytes(ByteArray(10) { 9 }) }

    @Test
    fun `truncating mode is used when the provider supports it`() {
        val stream = ByteArrayOutputStream()
        var fallbackUsed = false
        val opened = openForOverwrite(
            openTruncating = { stream },
            openWritable = {
                fallbackUsed = true
                null
            },
        )

        assertSame(stream, opened)
        assertTrue(!fallbackUsed)
    }

    @Test
    fun `fallback truncates so a shorter write leaves no old bytes`() {
        val file = oldBackup()
        openForOverwrite(
            openTruncating = { throw FileNotFoundException("mode wt not supported") },
            openWritable = { nonTruncatingStream(file) },
            isSeekable = { true },
        ).use { it.write(byteArrayOf(1, 2, 3)) }

        assertArrayEquals(byteArrayOf(1, 2, 3), file.readBytes())
    }

    @Test
    fun `fallback is used when wt is rejected as an invalid mode`() {
        val file = oldBackup()
        openForOverwrite(
            openTruncating = { throw IllegalArgumentException("Invalid mode: wt") },
            openWritable = { nonTruncatingStream(file) },
            isSeekable = { true },
        ).use { it.write(byteArrayOf(4)) }

        assertArrayEquals(byteArrayOf(4), file.readBytes())
    }

    @Test
    fun `failure to truncate is reported instead of writing a corrupt file`() {
        val file = oldBackup()
        val result = runCatching {
            openForOverwrite(
                openTruncating = { null },
                openWritable = { nonTruncatingStream(file) },
                isSeekable = { true },
                truncate = { throw IOException("cannot truncate") },
            )
        }

        assertTrue(result.exceptionOrNull() is IOException)
        assertArrayEquals(ByteArray(10) { 9 }, file.readBytes())
    }

    @Test
    fun `fallback failure keeps the original error attached`() {
        val result = runCatching {
            openForOverwrite(
                openTruncating = { throw FileNotFoundException("wt") },
                openWritable = { throw FileNotFoundException("w") },
            )
        }

        val error = result.exceptionOrNull()
        assertTrue(error is FileNotFoundException)
        assertTrue(error!!.suppressed.any { it.message == "wt" })
    }

    @Test
    fun `pipe from a w only provider is written directly without truncating`() {
        val file = temp.newFile("pipe-sink")
        var truncateCalled = false
        openForOverwrite(
            openTruncating = { throw UnsupportedOperationException("only w") },
            openWritable = { FileOutputStream(file) },
            isSeekable = { false },
            truncate = {
                truncateCalled = true
                throw IOException("ESPIPE")
            },
        ).use { it.write(byteArrayOf(5, 6)) }

        assertTrue(!truncateCalled)
        assertArrayEquals(byteArrayOf(5, 6), file.readBytes())
    }
}
