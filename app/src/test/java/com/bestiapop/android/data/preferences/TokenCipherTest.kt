package com.bestiapop.android.data.preferences

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bestiapop.android.testutil.MediumTest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@Category(MediumTest::class)
class TokenCipherTest {
    @Test
    fun aesGcmTokenCipher_roundTripsUsesRandomIvAndRejectsTampering() {
        val key =
            KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val cipher = AesGcmTokenCipher { key }

        val first = cipher.encrypt("lb-secret-token")
        val second = cipher.encrypt("lb-secret-token")

        assertTrue(first.startsWith("enc:v1:"))
        assertNotEquals(first, second)
        assertEquals("lb-secret-token", cipher.decrypt(first))
        assertEquals("lb-secret-token", cipher.decrypt(second))
        assertEquals("legacy-plaintext-token", cipher.decrypt("legacy-plaintext-token"))

        val tampered = first.dropLast(2) + if (first.endsWith("AA")) "BB" else "AA"
        assertEquals("", cipher.decrypt(tampered))
    }

    @Test
    fun listenBrainzPreferencesRepository_storesEncryptedTokenAndReadsPlaintext() =
        runTest {
            val context: Context = ApplicationProvider.getApplicationContext()
            val key =
                KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            val cipher = AesGcmTokenCipher { key }
            val repository = ListenBrainzPreferencesRepository(context, cipher)

            repository.clear()
            repository.setToken("my-token-123")

            assertEquals("my-token-123", repository.settingsFlow.first().userToken)
            repository.clear()
        }
}
