package me.rerere.rikkahub.data.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Base64DataUrlTest {
    @Test
    fun `valid base64 image data url is parsed`() {
        val parsed = parseBase64ImageDataUrl("data:image/jpeg;charset=utf-8;base64,QUJD")

        assertEquals("image/jpeg", parsed?.mimeType)
        assertEquals("QUJD", parsed?.base64)
    }

    @Test
    fun `case insensitive data uri tokens are accepted`() {
        val parsed = parseBase64ImageDataUrl("DATA:IMAGE/PNG;BASE64,QUJD")

        assertEquals("image/png", parsed?.mimeType)
        assertEquals("QUJD", parsed?.base64)
    }

    @Test
    fun `invalid data urls are rejected`() {
        assertNull(parseBase64ImageDataUrl("https://example.com/a.png"))
        assertNull(parseBase64ImageDataUrl("data:image/png,raw-text"))
        assertNull(parseBase64ImageDataUrl("data:text/plain;base64,QUJD"))
        assertNull(parseBase64ImageDataUrl("data:image/png;base64,"))
        assertNull(parseBase64ImageDataUrl("data:image/png;base64"))
    }
}