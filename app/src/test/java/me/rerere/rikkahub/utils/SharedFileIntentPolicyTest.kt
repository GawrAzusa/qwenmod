package me.rerere.rikkahub.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedFileIntentPolicyTest {
    private val pkg = "me.rerere.rikkahub.mod"

    @Test
    fun `content scheme from other app is allowed`() {
        assertTrue(SharedFileIntentPolicy.isAllowed("content", "com.android.gallery.provider", pkg))
        assertTrue(SharedFileIntentPolicy.isAllowed("CONTENT", "com.example.files", pkg))
    }

    @Test
    fun `file and network schemes are rejected`() {
        assertFalse(SharedFileIntentPolicy.isAllowed("file", null, pkg))
        assertFalse(SharedFileIntentPolicy.isAllowed("file", "com.example.files", pkg))
        assertFalse(SharedFileIntentPolicy.isAllowed("http", "example.com", pkg))
        assertFalse(SharedFileIntentPolicy.isAllowed("https", "example.com", pkg))
        assertFalse(SharedFileIntentPolicy.isAllowed(null, null, pkg))
        assertFalse(SharedFileIntentPolicy.isAllowed("", null, pkg))
    }

    @Test
    fun `own provider authorities are rejected even with content scheme`() {
        assertFalse(SharedFileIntentPolicy.isAllowed("content", pkg, pkg))
        assertFalse(SharedFileIntentPolicy.isAllowed("content", "$pkg.fileprovider", pkg))
        assertFalse(SharedFileIntentPolicy.isAllowed("content", "$pkg.documents", pkg))
        assertFalse(SharedFileIntentPolicy.isAllowed("content", "$pkg.shizuku", pkg))
        // 只是前缀相同的其它包不受影响
        assertTrue(SharedFileIntentPolicy.isAllowed("content", "${pkg}other.provider", pkg))
    }

    @Test
    fun `string stream only accepts content uris`() {
        assertEquals(
            "content://com.example.files/doc/1",
            SharedFileIntentPolicy.normalizeContentUriString("  content://com.example.files/doc/1  "),
        )
        assertNull(SharedFileIntentPolicy.normalizeContentUriString("file:///data/user/0/$pkg/databases/rikka_hub.db"))
        assertNull(SharedFileIntentPolicy.normalizeContentUriString("content:/com.example.files/doc/1"))
        assertNull(SharedFileIntentPolicy.normalizeContentUriString("https://example.com/a"))
        assertNull(SharedFileIntentPolicy.normalizeContentUriString(null))
    }
}