package me.rerere.rikkahub.data.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class WriteNewFilesOrCleanupTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `all files are written when every write succeeds`() {
        val dir = temp.newFolder()
        val files = writeNewFilesOrCleanup(
            items = listOf("a", "b"),
            newFile = { dir.resolve("$it.txt") },
            write = { file, text -> file.writeText(text) },
        )

        assertEquals(listOf("a", "b"), files.map { it.readText() })
    }

    @Test
    fun `failed write removes the partial file and the ones written before it`() {
        val dir = temp.newFolder()
        val result = runCatching {
            writeNewFilesOrCleanup(
                items = listOf("a", "b"),
                newFile = { dir.resolve("$it.txt") },
                write = { file, text ->
                    file.writeText("partial $text")
                    if (text == "b") throw IOException("disk full")
                },
            )
        }

        assertTrue(result.exceptionOrNull() is IOException)
        assertFalse(dir.resolve("a.txt").exists())
        assertFalse(dir.resolve("b.txt").exists())
    }

    @Test
    fun `file is deleted when the work on it fails`() {
        val file = temp.newFile("managed.bin")
        val result = runCatching {
            file.deleteOnFailure {
                file.writeText("partial")
                throw IOException("database insert failed")
            }
        }

        assertTrue(result.exceptionOrNull() is IOException)
        assertTrue(!file.exists())
    }

    @Test
    fun `file is kept and the result returned when the work succeeds`() {
        val file = temp.newFile("managed.bin")
        val result = file.deleteOnFailure {
            file.writeText("done")
            42
        }

        assertEquals(42, result)
        assertEquals("done", file.readText())
    }
}
