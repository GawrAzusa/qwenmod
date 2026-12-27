package me.rerere.rikkahub.ui.pages.backup

import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

class LocalBackupFilesTest {
    @get:Rule
    val temp = TemporaryFolder()

    // 只看被测代码建的 zip，不断言目录为空：Windows 上安全软件扫描新文件时会在同目录短暂留下自己的 *.tmp 条目
    private fun File.zipsLeft() = listFiles().orEmpty().map { it.name }.filter { it.endsWith(".zip") }

    @Test
    fun `temp copy is handed to the block and removed afterwards`() = runTest {
        val cache = temp.newFolder()
        var seen: ByteArray? = null
        withTempCopy(
            cache,
            "temp_",
            { ByteArrayInputStream(byteArrayOf(1, 2, 3)) },
            StandardTestDispatcher(testScheduler)
        ) {
            seen = it.readBytes()
        }

        assertArrayEquals(byteArrayOf(1, 2, 3), seen)
        assertEquals(emptyList<String>(), cache.zipsLeft())
    }

    @Test
    fun `temp copy is removed when the page leaves during the copy`() = runTest {
        val cache = temp.newFolder()
        var blockRan = false
        lateinit var job: Job
        job = launch {
            withTempCopy(
                cacheDir = cache,
                prefix = "temp_",
                openSource = {
                    // 模拟复制中途离开页面：阻塞复制仍会跑完
                    job.cancel()
                    ByteArrayInputStream(ByteArray(16))
                },
                ioDispatcher = StandardTestDispatcher(testScheduler),
            ) { blockRan = true }
        }
        job.join()

        assertFalse(blockRan)
        assertEquals(emptyList<String>(), cache.zipsLeft())
    }

    @Test
    fun `temp copy is removed when the source cannot be read`() = runTest {
        val cache = temp.newFolder()
        val result = runCatching {
            withTempCopy(cache, "temp_", { failingInput() }, StandardTestDispatcher(testScheduler)) { }
        }

        assertTrue(result.exceptionOrNull() is IOException)
        assertEquals(emptyList<String>(), cache.zipsLeft())
    }

    private fun failingInput(): InputStream = object : InputStream() {
        override fun read(): Int = throw IOException("provider gone")
    }
}
