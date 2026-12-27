package me.rerere.rikkahub.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedFileIntentPolicyTest {
    private val pkg = "me.rerere.rikkahub.mod"

    // 模拟 PackageManager：只认识本应用一个不以包名开头的 provider 和一个外部 provider
    private val providerOwners = mapOf(
        "androidx-startup-custom" to pkg,
        "com.android.providers.media.documents" to "com.android.providers.media.module",
    )
    private val providerPackageOf: (String) -> String? = { providerOwners[it] }

    private fun isAllowed(scheme: String?, authority: String?) =
        SharedFileIntentPolicy.isAllowed(scheme, authority, pkg, providerPackageOf)

    @Test
    fun `content scheme from other app is allowed`() {
        assertTrue(isAllowed("content", "com.android.gallery.provider"))
        assertTrue(isAllowed("CONTENT", "com.example.files"))
        assertTrue(isAllowed("content", "com.android.providers.media.documents"))
    }

    @Test
    fun `cross user uri from other app is allowed`() {
        assertTrue(isAllowed("content", "10@com.android.providers.media.documents"))
        assertTrue(isAllowed("content", "0@com.example.files"))
    }

    @Test
    fun `file and network schemes are rejected`() {
        assertFalse(isAllowed("file", null))
        assertFalse(isAllowed("file", "com.example.files"))
        assertFalse(isAllowed("http", "example.com"))
        assertFalse(isAllowed("https", "example.com"))
        assertFalse(isAllowed(null, null))
        assertFalse(isAllowed("", null))
    }

    @Test
    fun `content uri without authority is rejected`() {
        assertFalse(isAllowed("content", null))
        assertFalse(isAllowed("content", ""))
    }

    @Test
    fun `own provider authorities are rejected even with content scheme`() {
        assertFalse(isAllowed("content", pkg))
        assertFalse(isAllowed("content", "$pkg.fileprovider"))
        assertFalse(isAllowed("content", "$pkg.documents"))
        assertFalse(isAllowed("content", "$pkg.shizuku"))
        // 只是前缀相同的其它包不受影响
        assertTrue(isAllowed("content", "${pkg}other.provider"))
    }

    @Test
    fun `own provider with user id prefix is rejected`() {
        assertFalse(isAllowed("content", "0@$pkg.fileprovider"))
        assertFalse(isAllowed("content", "10@$pkg.fileprovider"))
        assertFalse(isAllowed("content", "999@$pkg"))
        assertFalse(isAllowed("content", "abc@$pkg.fileprovider"))
        assertFalse(isAllowed("content", "a@b@$pkg.fileprovider"))
    }

    @Test
    fun `own provider is matched case insensitively`() {
        assertFalse(isAllowed("content", "ME.RERERE.RIKKAHUB.MOD.FileProvider"))
        assertFalse(isAllowed("content", "0@Me.Rerere.Rikkahub.Mod.fileprovider"))
    }

    @Test
    fun `own provider not named after the package is rejected via package manager`() {
        assertFalse(isAllowed("content", "androidx-startup-custom"))
        assertFalse(isAllowed("content", "0@androidx-startup-custom"))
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

    @Test
    fun `granted internal file is matched by its exact uri only`() {
        val grants = SharedFileGrants()
        val photo = "content://$pkg.fileprovider/cache/shortcut_camera_1f0c.jpg"
        grants.grant(photo)

        assertTrue(grants.isGranted(photo))
        assertFalse(grants.isGranted("content://$pkg.fileprovider/cache/shortcut_camera_other.jpg"))
        assertFalse(grants.isGranted("content://0@$pkg.fileprovider/cache/shortcut_camera_1f0c.jpg"))
        assertFalse(grants.isGranted("content://$pkg.fileprovider/upload/datastore/settings.preferences_pb"))
    }

    @Test
    fun `released grant no longer allows the file`() {
        val grants = SharedFileGrants()
        val photo = "content://$pkg.fileprovider/cache/shortcut_camera_1f0c.jpg"
        grants.grant(photo)
        grants.release(photo)

        assertFalse(grants.isGranted(photo))
    }
}
