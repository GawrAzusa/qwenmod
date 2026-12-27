package me.rerere.rikkahub.vscreen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualDisplayFlagsTest {

    /** 模拟系统按权限拒绝：请求了 [denied] 里的任一 flag 就抛 SecurityException，返回最终建屏成功的 flag */
    private fun createdFlags(sdkInt: Int, denied: Int): Int = VirtualDisplayFlags.createFirstAllowed(
        attempts = VirtualDisplayFlags.attempts(sdkInt),
        onDenied = { _, _ -> },
    ) { flags ->
        if (flags and denied != 0) throw SecurityException("denied")
        flags
    }

    private fun Int.has(flag: Int) = this and flag != 0

    @Test
    fun `all privileged flags are kept when the system allows them`() {
        val flags = createdFlags(sdkInt = 34, denied = 0)
        assertTrue(flags.has(VirtualDisplayFlags.TRUSTED))
        assertTrue(flags.has(VirtualDisplayFlags.OWN_DISPLAY_GROUP))
        assertTrue(flags.has(VirtualDisplayFlags.ALWAYS_UNLOCKED))
        assertTrue(flags.has(VirtualDisplayFlags.OWN_FOCUS))
    }

    @Test
    fun `denied always unlocked does not cost the own display group`() {
        val flags = createdFlags(sdkInt = 34, denied = VirtualDisplayFlags.ALWAYS_UNLOCKED)
        assertFalse(flags.has(VirtualDisplayFlags.ALWAYS_UNLOCKED))
        assertTrue(flags.has(VirtualDisplayFlags.OWN_DISPLAY_GROUP))
        assertTrue(flags.has(VirtualDisplayFlags.TRUSTED))
    }

    @Test
    fun `denied trusted alone does not cost the own display group`() {
        val flags = createdFlags(sdkInt = 34, denied = VirtualDisplayFlags.TRUSTED)
        assertTrue(flags.has(VirtualDisplayFlags.OWN_DISPLAY_GROUP))
        assertTrue(flags.has(VirtualDisplayFlags.ALWAYS_UNLOCKED))
        // OWN_FOCUS 只对受信任的屏有效
        assertFalse(flags.has(VirtualDisplayFlags.OWN_FOCUS))
    }

    @Test
    fun `without the trusted display permission a plain display is still created`() {
        val flags = createdFlags(
            sdkInt = 34,
            denied = VirtualDisplayFlags.TRUSTED or VirtualDisplayFlags.OWN_DISPLAY_GROUP or
                VirtualDisplayFlags.ALWAYS_UNLOCKED,
        )
        assertFalse(flags.has(VirtualDisplayFlags.OWN_DISPLAY_GROUP))
        assertTrue(flags.has(VirtualDisplayFlags.PUBLIC))
        assertTrue(flags.has(VirtualDisplayFlags.OWN_CONTENT_ONLY))
    }

    @Test
    fun `below android 13 no privileged flag is requested`() {
        val privileged = VirtualDisplayFlags.TRUSTED or VirtualDisplayFlags.OWN_DISPLAY_GROUP or
            VirtualDisplayFlags.ALWAYS_UNLOCKED
        assertTrue(VirtualDisplayFlags.attempts(32).none { it.has(privileged) })
    }

    @Test
    fun `the last denial and other failures reach the caller`() {
        val denied = mutableListOf<Int>()
        assertThrows(SecurityException::class.java) {
            VirtualDisplayFlags.createFirstAllowed(listOf(3, 2, 1), { flags, _ -> denied += flags }) {
                throw SecurityException("always")
            }
        }
        assertEquals(listOf(3, 2), denied)

        var calls = 0
        assertThrows(IllegalArgumentException::class.java) {
            VirtualDisplayFlags.createFirstAllowed(listOf(3, 2, 1), { _, _ -> }) {
                calls++
                throw IllegalArgumentException("bad surface")
            }
        }
        assertEquals(1, calls)
    }
}
