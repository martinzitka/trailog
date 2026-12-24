package io.github.martinzitka.trailog.remote

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * [EncryptedTokenStore] over real SharedPreferences (Robolectric) with a software AES-GCM cipher
 * standing in for the Keystore one, which Robolectric cannot provide. What is tested: only
 * ciphertext reaches the preferences file, the round trip, and that every failure — an
 * invalidated key, tampered bytes, a broken key on write — ends in "no session", never in an
 * exception. Not tested: [KeystoreSecretCipher] itself, which needs a device.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EncryptedTokenStoreTest {

    private val prefs: SharedPreferences = ApplicationProvider.getApplicationContext<Context>()
        .getSharedPreferences("test_secrets", Context.MODE_PRIVATE)
        .also { it.edit().clear().commit() }

    private val cipher = SoftwareCipher()
    private val store = EncryptedTokenStore(prefs, cipher)

    private val pair = TokenPair("access-secret-value", "refresh-secret-value")

    @Test fun `tokens round-trip`() {
        assertTrue(store.writeTokens(pair))
        val read = store.readTokens()
        assertEquals("access-secret-value", read?.accessToken)
        assertEquals("refresh-secret-value", read?.refreshToken)
    }

    @Test fun `only ciphertext is persisted`() {
        store.writeTokens(pair)
        store.writePendingSignIn(PendingBrowserSignIn("https://example.org", "state-value", "verifier-value", 1))
        val everything = prefs.all.values.joinToString()
        for (secret in listOf("access-secret-value", "refresh-secret-value", "verifier-value", "state-value")) {
            assertFalse("$secret must not be stored in plaintext", secret in everything)
        }
    }

    @Test fun `each write uses a fresh IV`() {
        store.writeTokens(pair)
        val first = prefs.all.values.single()
        store.writeTokens(pair)
        assertTrue(first != prefs.all.values.single())
    }

    @Test fun `a lost or invalidated key reads as no session and drops the value`() {
        store.writeTokens(pair)
        cipher.failDecrypt = true

        assertNull(store.readTokens())
        assertTrue("the undecryptable value is removed", prefs.all.isEmpty())
    }

    @Test fun `tampered ciphertext reads as no session`() {
        store.writeTokens(pair)
        val key = prefs.all.keys.single()
        val stored = prefs.getString(key, null)!!
        val flipped = stored.replaceRange(10, 11, if (stored[10] == 'A') "B" else "A")
        prefs.edit().putString(key, flipped).commit()

        assertNull(store.readTokens())
    }

    @Test fun `garbage reads as no session`() {
        store.writeTokens(pair)
        prefs.edit().putString(prefs.all.keys.single(), "%%% not base64").commit()
        assertNull(store.readTokens())
    }

    @Test fun `a write with an invalidated key starts over with a new key`() {
        cipher.failNextEncrypt = 1
        assertTrue(store.writeTokens(pair))
        assertEquals(1, cipher.resets)
        assertEquals("refresh-secret-value", store.readTokens()?.refreshToken)
    }

    @Test fun `a write that cannot be encrypted at all stores nothing and says so`() {
        store.writeTokens(pair)
        cipher.failNextEncrypt = Int.MAX_VALUE
        assertFalse(store.writeTokens(TokenPair("new-access", "new-refresh")))
        assertTrue("the old pair is not left behind either", prefs.all.isEmpty())
    }

    @Test fun `clearing removes the value`() {
        store.writeTokens(pair)
        store.clearTokens()
        assertNull(store.readTokens())
    }

    /** AES-GCM in software, with switches for the failures the Keystore can produce. */
    private class SoftwareCipher : SecretCipher {
        private var key: SecretKey = newKey()
        var failDecrypt = false
        var failNextEncrypt = 0
        var resets = 0

        override fun encrypt(plaintext: ByteArray): ByteArray {
            if (failNextEncrypt > 0) {
                failNextEncrypt--
                throw GeneralSecurityException("key permanently invalidated")
            }
            val iv = ByteArray(12).also(SecureRandom()::nextBytes)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            return iv + c.doFinal(plaintext)
        }

        override fun decrypt(blob: ByteArray): ByteArray {
            if (failDecrypt) throw AEADBadTagException()
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob.copyOfRange(0, 12)))
            return c.doFinal(blob.copyOfRange(12, blob.size))
        }

        override fun reset() {
            resets++
            key = newKey()
        }

        private fun newKey() = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    }
}
