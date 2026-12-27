package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FileSearchIndexTest {
    @Test
    fun `tokenize splits whitespace case insensitively and supports chinese`() {
        assertEquals(listOf("合同", "2026"), tokenizeFileQuery("  合同  2026  "))
        assertEquals(emptyList<String>(), tokenizeFileQuery("   "))
        assertEquals(listOf("report", "pdf"), tokenizeFileQuery("Report PDF"))
    }

    @Test
    fun `excluded paths skip android data obb and private dirs`() {
        assertTrue(isExcludedIndexPath("Android/data/com.foo/files", "/storage/emulated/0/Android/data/com.foo/files/a.txt"))
        assertTrue(isExcludedIndexPath("Android/obb/com.foo", "/storage/emulated/0/Android/obb/com.foo/a.obb"))
        assertTrue(isExcludedIndexPath("", "/data/user/0/me.rerere.rikkahub/cache/a.txt"))
        assertFalse(isExcludedIndexPath("Download/合同", "/storage/emulated/0/Download/合同/a.pdf"))
        assertFalse(isExcludedIndexPath("DCIM/Camera", "/storage/emulated/0/DCIM/Camera/IMG_1.jpg"))
    }
}