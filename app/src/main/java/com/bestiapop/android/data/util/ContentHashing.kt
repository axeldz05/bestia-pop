package com.bestiapop.android.data.util

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

internal fun sha256Hex(
    input: String,
    length: Int = 24,
): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(StandardCharsets.UTF_8))
    val builder = StringBuilder(digest.size * 2)
    for (byte in digest) {
        val value = byte.toInt() and 0xFF
        builder.append(HEX_DIGITS[value ushr 4])
        builder.append(HEX_DIGITS[value and 0x0F])
        if (builder.length >= length) break
    }
    return builder.substring(0, length.coerceAtMost(builder.length))
}

private const val HEX_DIGITS = "0123456789abcdef"
