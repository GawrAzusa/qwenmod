package me.rerere.ai.util

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FileEncoderImageUrlTest {
    @Test
    fun `data url without prefix returns pure base64 and real mime`() {
        val encoded = UIMessagePart.Image("data:image/jpeg;base64,QUJD")
            .encodeBase64(withPrefix = false)
            .getOrThrow()

        assertEquals("QUJD", encoded.base64)
        assertEquals("image/jpeg", encoded.mimeType)
    }

    @Test
    fun `data url with prefix keeps full data uri`() {
        val encoded = UIMessagePart.Image("data:image/png;charset=utf-8;base64,QUJD")
            .encodeBase64(withPrefix = true)
            .getOrThrow()

        assertEquals("data:image/png;base64,QUJD", encoded.base64)
        assertEquals("image/png", encoded.mimeType)
    }

    @Test
    fun `non base64 data url still passes through when prefix requested`() {
        val raw = "data:image/svg+xml;utf8,<svg/>"
        val encoded = UIMessagePart.Image(raw)
            .encodeBase64(withPrefix = true)
            .getOrThrow()

        assertEquals(raw, encoded.base64)
        assertEquals("image/svg+xml", encoded.mimeType)
    }

    @Test
    fun `mime type comes only from a short image header`() {
        assertEquals("image/svg+xml", imageMimeTypeOfDataUrl("data:IMAGE/SVG+XML;utf8,<svg/>"))
        assertEquals(null, imageMimeTypeOfDataUrl("data:" + "A".repeat(100_000)))
        assertEquals(null, imageMimeTypeOfDataUrl("data:text/plain;base64,QUJD"))
        assertEquals(null, imageMimeTypeOfDataUrl("data:image/png" + "A".repeat(200) + ";base64,QUJD"))
        assertEquals(null, imageMimeTypeOfDataUrl("https://example.com/a.png"))
    }

    @Test
    fun `a data url without separators is not taken as its own mime type`() {
        val raw = "data:" + "A".repeat(10_000)
        val encoded = UIMessagePart.Image(raw).encodeBase64(withPrefix = true).getOrThrow()

        assertEquals("image/png", encoded.mimeType)
    }

    @Test
    fun `non base64 or non image data url fails cleanly`() {
        assertTrue(
            UIMessagePart.Image("data:image/png,raw-text")
                .encodeBase64(withPrefix = false)
                .isFailure
        )
        assertTrue(
            UIMessagePart.Image("data:text/plain;base64,QUJD")
                .encodeBase64(withPrefix = false)
                .isFailure
        )
        assertTrue(
            UIMessagePart.Image("data:image/png;base64,")
                .encodeBase64(withPrefix = false)
                .isFailure
        )
    }

    @Test
    fun `http url stays url and guesses mime from path`() {
        val encoded = UIMessagePart.Image("https://example.com/a.JPG?token=1")
            .encodeBase64(withPrefix = false)
            .getOrThrow()

        assertEquals("https://example.com/a.JPG?token=1", encoded.base64)
        assertEquals("image/jpeg", encoded.mimeType)
        assertEquals("image/png", guessRemoteImageMimeType("https://example.com/signed-url"))
        assertEquals("image/webp", guessRemoteImageMimeType("https://example.com/a.webp#x"))
    }
}
