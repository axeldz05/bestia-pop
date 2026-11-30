package com.bestiapop.android.data.preferences

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface TokenCipher {
    fun encrypt(plain: String): String

    fun decrypt(stored: String): String
}

internal class AesGcmTokenCipher(
    private val keyProvider: () -> SecretKey?,
) : TokenCipher {
    override fun encrypt(plain: String): String {
        val trimmed = plain.trim()
        if (trimmed.isEmpty()) return ""
        val key = keyProvider() ?: return trimmed
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val encrypted = cipher.doFinal(trimmed.toByteArray(StandardCharsets.UTF_8))
            val encoder = Base64.getEncoder()
            "$PREFIX${encoder.encodeToString(iv)}:${encoder.encodeToString(encrypted)}"
        }.getOrDefault(trimmed)
    }

    override fun decrypt(stored: String): String {
        if (stored.isBlank()) return ""
        if (!stored.startsWith(PREFIX)) return stored
        val key = keyProvider() ?: return ""
        val payload = stored.removePrefix(PREFIX)
        val sep = payload.indexOf(':')
        if (sep <= 0 || sep >= payload.length - 1) return ""
        return runCatching {
            val decoder = Base64.getDecoder()
            val iv = decoder.decode(payload.substring(0, sep))
            val ciphertext = decoder.decode(payload.substring(sep + 1))
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)
        }.getOrDefault("")
    }

    private companion object {
        const val PREFIX = "enc:v1:"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_BITS = 128
    }
}

object KeystoreTokenCipher : TokenCipher {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "bestiapop_listenbrainz_token_v1"

    private val delegate = AesGcmTokenCipher(::getOrCreateKey)

    override fun encrypt(plain: String): String = delegate.encrypt(plain)

    override fun decrypt(stored: String): String = delegate.decrypt(stored)

    @Synchronized
    private fun getOrCreateKey(): SecretKey? =
        runCatching {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) return@runCatching existing
            val generator =
                KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec =
                KeyGenParameterSpec
                    .Builder(
                        KEY_ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            generator.init(spec)
            generator.generateKey()
        }.getOrNull()
}
