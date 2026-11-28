package com.flow.yandexmusic.domain.crypto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TokenExtractorTest {

    @Test
    fun `extractToken handles raw, prefixes, fragment URLs, query URLs, and rejects non-token URLs`() {
        val expected = "y0_AgAAAAABcDefGhi12345"

        assertEquals(expected, TokenExtractor.extractToken("  $expected \n"))
        assertEquals(expected, TokenExtractor.extractToken("OAuth $expected"))
        assertEquals(expected, TokenExtractor.extractToken("oauth $expected"))
        assertEquals(expected, TokenExtractor.extractToken("Bearer $expected"))
        assertEquals(expected, TokenExtractor.extractToken("bearer $expected"))

        val fragmentUrl =
            "https://music.yandex.ru/#access_token=$expected&token_type=bearer&expires_in=31536000"
        assertEquals(expected, TokenExtractor.extractToken(fragmentUrl))

        val queryUrl = "https://music.yandex.ru/?access_token=$expected&state=ok"
        assertEquals(expected, TokenExtractor.extractToken(queryUrl))

        val fragmentOnly = "#access_token=$expected&expires_in=1000"
        assertEquals(expected, TokenExtractor.extractToken(fragmentOnly))

        assertTrue(TokenExtractor.extractToken("   ").isEmpty())
        assertTrue(TokenExtractor.extractToken("https://music.yandex.ru/home").isEmpty())
    }

    @Test
    fun `oauthAuthorizeUrl contains official clientId and minimal scopes`() {
        val minUrl = TokenExtractor.oauthAuthorizeUrl(minimalScope = true, forceConfirm = true)
        assertTrue(minUrl.contains("client_id=23cabbbdc6cd418abb4b39c32c41195d"))
        assertTrue(minUrl.contains("response_type=token"))
        assertTrue(minUrl.contains("scope=music:content%20music:read%20music:write"))
        assertTrue(minUrl.contains("force_confirm=yes"))
    }
}
