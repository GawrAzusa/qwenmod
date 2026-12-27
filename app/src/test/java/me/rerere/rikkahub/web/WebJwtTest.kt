package me.rerere.rikkahub.web

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebJwtTest {
    private val now = 1_750_000_000_000L

    private fun sign(
        secret: String = "secret",
        expiresAt: Long = now + 60_000,
        tokenVersion: Int = 1,
        tokenId: String = "test-token",
    ) = WebJwt.sign(
        secret = secret,
        issuer = "rikkahub-web",
        audience = "rikkahub-web-client",
        subject = "web-access",
        issuedAtMillis = now,
        expiresAtMillis = expiresAt,
        tokenVersion = tokenVersion,
        tokenId = tokenId,
    )

    private fun verify(
        token: String,
        secret: String = "secret",
        audience: String = "rikkahub-web-client",
        tokenVersion: Int = 1,
        nowMillis: Long = now,
    ) = WebJwt.verify(
        token = token,
        secret = secret,
        issuer = "rikkahub-web",
        audience = audience,
        subject = "web-access",
        tokenVersion = tokenVersion,
        nowMillis = nowMillis,
    )

    @Test
    fun `verifies a token it signed`() {
        assertTrue(verify(sign()))
    }

    @Test
    fun `rejects tokens with a different token version`() {
        assertFalse(verify(sign(tokenVersion = 1), tokenVersion = 2))
    }

    @Test
    fun `rejects legacy java-jwt tokens without version claim`() {
        // 旧版 java-jwt 签发的 token 没有 ver 声明，改造后一律拒绝（签名密钥也已更换）
        val token = "eyJ0eXAiOiJKV1QiLCJhbGciOiJIUzI1NiJ9." +
            "eyJzdWIiOiJ3ZWItYWNjZXNzIiwiYXVkIjoicmlra2FodWItd2ViLWNsaWVudCIsImlzcyI6InJpa2thaHViLXdlYiIsImV4cCI6MTgwMDAwMDAwMCwiaWF0IjoxNzAwMDAwMDAwfQ." +
            "YqARR0VPeii0WuIw5zKJnJx6sR7XXclvWRSrQWaV9QA"
        assertFalse(verify(token))
    }

    @Test
    fun `rejects wrong secret, audience and expired tokens`() {
        assertFalse(verify(sign(), secret = "other"))
        assertFalse(verify(sign(), audience = "someone-else"))
        assertFalse(verify(sign(expiresAt = now - 1_000)))
        assertFalse(verify(sign(), nowMillis = now - 10_000))
    }

    @Test
    fun `rejects tampered or malformed tokens`() {
        val (header, payload, signature) = sign().split('.')
        val forged = WebJwt.sign(
            secret = "attacker",
            issuer = "rikkahub-web",
            audience = "rikkahub-web-client",
            subject = "web-access",
            issuedAtMillis = now,
            expiresAtMillis = now + 3_600_000_000,
            tokenVersion = 1,
        ).split('.')[1]
        assertFalse(verify("$header.$forged.$signature"))
        assertFalse(verify("$header.$payload"))
        assertFalse(verify("$header.$payload.!!!"))
        assertFalse(verify(""))
    }
}