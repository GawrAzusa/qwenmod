package me.rerere.rikkahub.data.db.fts

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageFtsCorruptionPolicyTest {
    @Test
    fun `allows reset when quick check is clean or only reports message_fts`() {
        assertTrue(canResetMessageIndexAfterCorruption(listOf("ok")))
        assertTrue(
            canResetMessageIndexAfterCorruption(
                listOf("malformed inverted index for FTS5 table main.message_fts")
            )
        )
        assertTrue(
            canResetMessageIndexAfterCorruption(
                listOf(
                    "ok",
                    "malformed inverted index for FTS5 table main.message_fts",
                )
            )
        )
    }

    @Test
    fun `rejects reset when the main database reports problems`() {
        assertFalse(canResetMessageIndexAfterCorruption(emptyList()))
        assertFalse(canResetMessageIndexAfterCorruption(listOf("database disk image is malformed")))
        assertFalse(
            canResetMessageIndexAfterCorruption(
                listOf(
                    "malformed inverted index for FTS5 table main.message_fts",
                    "*** in database main *** Page 4: btreeInitPage() returns error code 11",
                )
            )
        )
    }
}