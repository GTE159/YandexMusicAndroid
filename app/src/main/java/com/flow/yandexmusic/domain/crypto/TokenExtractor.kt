package com.flow.yandexmusic.domain.crypto

import java.net.URI
import java.net.URLDecoder

object TokenExtractor {
    const val OAUTH_BASE_URL = "https://oauth.yandex.ru"
    const val OAUTH_CLIENT_ID = "23cabbbdc6cd418abb4b39c32c41195d"
    const val OAUTH_CLIENT_SECRET = "53bc75238f0c4d08a118e51fe9203300"
    const val MINIMAL_MUSIC_SCOPES = "music:content music:read music:write"
    const val OAUTH_URL_STRING =
        "https://oauth.yandex.ru/authorize?response_type=token&client_id=$OAUTH_CLIENT_ID"

    fun oauthAuthorizeUrl(minimalScope: Boolean = true, forceConfirm: Boolean = true): String {
        val params = buildList {
            add("response_type=token")
            add("client_id=$OAUTH_CLIENT_ID")
            if (minimalScope) {
                add("scope=${MINIMAL_MUSIC_SCOPES.replace(" ", "%20")}")
            }
            if (forceConfirm) {
                add("force_confirm=yes")
            }
        }
        return "$OAUTH_BASE_URL/authorize?${params.joinToString("&")}"
    }

    /**
     * Extracts and sanitizes OAuth access_token from raw token string, OAuth/Bearer header value,
     * redirect URL with #access_token=..., or ?access_token=... query.
     */
    fun extractToken(rawInput: String): String {
        var trimmed = rawInput.trim()
        val lower = trimmed.lowercase()
        if (lower.startsWith("oauth ")) {
            trimmed = trimmed.drop("oauth ".length).trim()
        } else if (lower.startsWith("bearer ")) {
            trimmed = trimmed.drop("bearer ".length).trim()
        }
        if (trimmed.isEmpty()) return ""

        var candidate = ""

        val tokenMarker = "access_token="
        val markerIdx = trimmed.indexOf(tokenMarker)
        if (markerIdx >= 0) {
            val afterMarker = trimmed.substring(markerIdx + tokenMarker.length)
            val extracted = afterMarker.takeWhile {
                it != '&' && it != '#' && !it.isWhitespace() && it != '"' && it != '\''
            }
            if (extracted.isNotEmpty()) {
                candidate = extracted
            }
        }

        if (candidate.isEmpty()) {
            try {
                val uri = URI(trimmed)
                val fragment = uri.rawFragment
                if (!fragment.isNullOrEmpty()) {
                    for (param in fragment.split("&")) {
                        val pair = param.split("=", limit = 2)
                        if (pair.size == 2 && pair[0] == "access_token") {
                            candidate = pair[1]
                            break
                        }
                    }
                }
                if (candidate.isEmpty() && !uri.rawQuery.isNullOrEmpty()) {
                    for (param in uri.rawQuery.split("&")) {
                        val pair = param.split("=", limit = 2)
                        if (pair.size == 2 && pair[0] == "access_token") {
                            candidate = pair[1]
                            break
                        }
                    }
                }
            } catch (_: Exception) {
                // Not a valid URI; handled below
            }
        }

        if (candidate.isEmpty()) {
            val trimmedLower = trimmed.lowercase()
            if (trimmedLower.startsWith("http://") || trimmedLower.startsWith("https://")) {
                return ""
            }
            candidate = trimmed
        }

        val decoded = try {
            URLDecoder.decode(candidate, Charsets.UTF_8.name())
        } catch (_: Exception) {
            candidate
        }

        return decoded.filter { ch ->
            ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
                ch == '-' || ch == '_' || ch == '.' || ch == ':'
        }
    }
}
