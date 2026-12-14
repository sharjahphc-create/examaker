package com.example.core.network

import com.example.core.model.SessionExpiredException

/**
 * Validates bearer tokens, client-generated IDs, and path identifiers to match
 * Examaker-Server Phase 2 bounds and prevent header/path/query injection.
 */
object ClientInputValidator {
    const val MAX_CLIENT_ID_LENGTH = 64
    const val MAX_RESOURCE_ID_LENGTH = 128

    fun buildBearerAuthorizationHeader(sessionToken: String): String {
        val trimmed = sessionToken.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }) {
            throw SessionExpiredException(
                supportCode = "ERR-AUTH-INVALID",
                message = "Session token is missing or malformed. Sign in again with your PIN.",
            )
        }
        return "Bearer $trimmed"
    }

    fun isValidClientId(value: String, maxLength: Int = MAX_CLIENT_ID_LENGTH): Boolean =
        value.isNotEmpty() &&
            value.length <= maxLength &&
            value.all { ch -> ch.code in 0x21..0x7E }

    fun requireValidClientId(
        value: String,
        fieldName: String,
        maxLength: Int = MAX_CLIENT_ID_LENGTH,
    ): String {
        if (!isValidClientId(value, maxLength)) {
            throw IllegalArgumentException("Invalid $fieldName: must be 1..$maxLength printable ASCII chars.")
        }
        return value
    }

    fun isValidAssetId(assetId: String): Boolean {
        if (assetId.isEmpty() || assetId.length > MAX_RESOURCE_ID_LENGTH) return false
        if (assetId == "." || assetId == "..") return false
        return assetId.all { ch ->
            ch.code in 0x21..0x7E &&
                ch != '/' &&
                ch != '\\' &&
                ch != '?' &&
                ch != '#' &&
                ch != '%'
        }
    }

    fun requireValidAssetId(assetId: String): String {
        if (!isValidAssetId(assetId)) {
            throw IllegalArgumentException("Invalid assetId")
        }
        return assetId
    }
}
