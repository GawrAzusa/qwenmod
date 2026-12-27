package me.rerere.rikkahub.web.routes

import io.ktor.http.ContentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FileResponseModeTest {
    private fun assertInline(declared: String, expected: String = declared) {
        val mode = resolveFileResponseMode(declared)
        assertFalse("$declared should be inline", mode.isAttachment)
        assertEquals(expected, mode.contentType.toString())
    }

    private fun assertDownload(declared: String?) {
        val mode = resolveFileResponseMode(declared)
        assertTrue("$declared should be downloaded", mode.isAttachment)
        assertEquals(ContentType.Application.OctetStream, mode.contentType)
    }

    @Test
    fun `raster images pdf and plain text are inline`() {
        listOf(
            "image/png",
            "image/jpeg",
            "image/gif",
            "image/webp",
            "image/avif",
            "image/bmp",
            "image/x-ms-bmp",
            "image/jpg",
            "image/heic",
            "image/heif",
            "application/pdf",
            "text/plain",
        ).forEach { assertInline(it) }
    }

    @Test
    fun `audio and video are inline`() {
        listOf("audio/mpeg", "audio/ogg", "audio/x-wav", "video/mp4", "video/webm").forEach { assertInline(it) }
    }

    @Test
    fun `type is normalized and only charset survives`() {
        assertInline("IMAGE/PNG", "image/png")
        assertInline("Image/HEIC", "image/heic")
        assertInline("text/plain; charset=utf-8; foo=bar", "text/plain; charset=utf-8")
        assertInline("video/mp4; codecs=avc1", "video/mp4")
    }

    @Test
    fun `markup and script types are downloaded`() {
        listOf(
            "text/html", "application/xhtml+xml", "image/svg+xml", "text/xml", "application/xml",
            "text/css", "text/javascript", "application/javascript", "application/json", "text/markdown",
        ).forEach { assertDownload(it) }
    }

    @Test
    fun `xml suffixed and xsl types are downloaded`() {
        listOf(
            "application/x-foo+xml",
            "image/x+xml",
            "text/xsl",
            "audio/x+xml",
            "video/foo+xml",
            "audio/xml",
        ).forEach { assertDownload(it) }
    }

    @Test
    fun `missing unknown and malformed types are downloaded`() {
        listOf(null, "", "   ", "application/octet-stream", "foo", "image/*", "*/*", "image/x-icon", "audio/")
            .forEach { assertDownload(it) }
    }
}
