package io.github.martinzitka.trailog.remote

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.ByteBuffer
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The access and refresh tokens of one session, always stored and replaced together.
 *
 * Not a data class: no generated toString may ever print a token.
 */
@Serializable
class TokenPair(val accessToken: String, val refreshToken: String) {
    override fun toString(): String = "TokenPair(redacted)"
}

/**
 * A browser sign-in that has been started and not yet finished: the PKCE verifier and state the
 * redirect must match, and the server it was started against (ADR 0033).
 *
 * Kept with the tokens rather than in memory because the user leaves the app for the browser, and
 * the system may kill the process while they type their password at the identity provider. It is
 * a secret of the same kind as a token — whoever holds the verifier can redeem a login code meant
 * for this app — so it gets the same storage, and it is single-use and short-lived.
 */
@Serializable
class PendingBrowserSignIn(
    val server: String,
    val state: String,
    val verifier: String,
    /** Wall-clock milliseconds when the sign-in was started. */
    val startedAt: Long,
) {
    override fun toString(): String = "PendingBrowserSignIn(redacted)"
}

/**
 * The account's secrets: the token pair, and a browser sign-in in progress.
 *
 * An interface so the client is tested against an in-memory fake, and so the storage could be
 * replaced without touching anything else.
 *
 * Methods are blocking and must be called off the main thread. A read that cannot be decrypted
 * returns null (and the unreadable value is dropped): the caller sees no session, never an
 * exception. A write returns false if it could not be made; the caller then treats the session as
 * lost. Each write is atomic — a token pair is one value, so a crash can never leave a new access
 * token next to an old refresh token.
 */
interface TokenStore {
    fun readTokens(): TokenPair?

    /** Replaces the stored pair durably before returning. False if it could not be stored. */
    fun writeTokens(tokens: TokenPair): Boolean

    fun clearTokens()

    fun readPendingSignIn(): PendingBrowserSignIn?

    /** False if it could not be stored. */
    fun writePendingSignIn(pending: PendingBrowserSignIn): Boolean

    fun clearPendingSignIn()
}

/**
 * Authenticated encryption of small secrets. [encrypt] returns a self-contained blob (IV and
 * ciphertext with its tag); [decrypt] reverses it. Both throw on any failure, including a key
 * that is gone or a blob that was tampered with; [EncryptedTokenStore] turns that into "no
 * session". An interface so that failure path is testable without a real Keystore.
 */
interface SecretCipher {
    fun encrypt(plaintext: ByteArray): ByteArray
    fun decrypt(blob: ByteArray): ByteArray

    /** Discards the key, so the next [encrypt] starts afresh. Earlier blobs become unreadable. */
    fun reset()
}

/**
 * [SecretCipher] on a non-exportable AES-256-GCM key generated inside the Android Keystore
 * (CLAUDE.md, ADR 0033). The key material never enters the app's memory; the Keystore does the
 * encryption. Every encryption gets a fresh random 96-bit IV chosen by the Keystore, stored in
 * front of the ciphertext: `[iv length][iv][ciphertext + 128-bit tag]`.
 *
 * Not unit-tested: Robolectric has no AndroidKeyStore provider. It is a thin adapter over the
 * platform; everything that decides what happens on failure is in [EncryptedTokenStore] and is
 * tested with another [SecretCipher].
 */
class KeystoreSecretCipher(private val alias: String = DEFAULT_ALIAS) : SecretCipher {

    override fun encrypt(plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        val sealed = cipher.doFinal(plaintext)
        return ByteBuffer.allocate(1 + iv.size + sealed.size).put(iv.size.toByte()).put(iv).put(sealed).array()
    }

    override fun decrypt(blob: ByteArray): ByteArray {
        val buffer = ByteBuffer.wrap(blob)
        val ivLength = buffer.get().toInt()
        require(ivLength in 12..16 && blob.size > 1 + ivLength) { "Malformed blob" }
        val iv = ByteArray(ivLength).also(buffer::get)
        val sealed = ByteArray(buffer.remaining()).also(buffer::get)
        val key = existingKey() ?: throw IllegalStateException("No key")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(sealed)
    }

    override fun reset() {
        keyStore().deleteEntry(alias)
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private fun existingKey(): SecretKey? = keyStore().getKey(alias, null) as SecretKey?

    private fun key(): SecretKey = existingKey() ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        .apply {
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(KEY_BITS)
                    // The Keystore picks every IV; the app cannot reuse one by mistake.
                    .setRandomizedEncryptionRequired(true)
                    .build(),
            )
        }
        .generateKey()

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val DEFAULT_ALIAS = "trailog_server_account"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_BITS = 256
        const val TAG_BITS = 128
    }
}

/**
 * [TokenStore] that persists only ciphertext from [cipher], in ordinary SharedPreferences.
 *
 * **Failure never crashes and never leaks.** A value that will not decrypt — the Keystore key was
 * invalidated or lost (a device restore, a cleared lock screen on some devices), or the stored
 * bytes are corrupt — is deleted and read as absent, so the app is simply signed out and the user
 * signs in again. A write whose encryption fails discards the key and tries once more with a new
 * one; if that fails too, nothing is stored and the write reports false. No exception message,
 * plaintext or ciphertext is ever logged.
 *
 * Writes use `commit()`, not `apply()`: a refresh token is single-use, and once the server has
 * rotated it the new one must be on disk before it is relied on.
 */
class EncryptedTokenStore(
    private val prefs: SharedPreferences,
    private val cipher: SecretCipher,
) : TokenStore {

    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE),
        KeystoreSecretCipher(),
    )

    override fun readTokens(): TokenPair? = read(KEY_TOKENS, TokenPair.serializer())

    override fun writeTokens(tokens: TokenPair): Boolean = write(KEY_TOKENS, TokenPair.serializer(), tokens)

    override fun clearTokens() = remove(KEY_TOKENS)

    override fun readPendingSignIn(): PendingBrowserSignIn? = read(KEY_PENDING, PendingBrowserSignIn.serializer())

    override fun writePendingSignIn(pending: PendingBrowserSignIn): Boolean =
        write(KEY_PENDING, PendingBrowserSignIn.serializer(), pending)

    override fun clearPendingSignIn() = remove(KEY_PENDING)

    private fun <T> read(key: String, serializer: KSerializer<T>): T? {
        val stored = prefs.getString(key, null) ?: return null
        return try {
            val plain = cipher.decrypt(decoder.decode(stored))
            json.decodeFromString(serializer, plain.decodeToString())
        } catch (_: Exception) {
            // Undecryptable or undecodable: the secret is gone either way. Dropped, not logged.
            remove(key)
            null
        }
    }

    private fun <T> write(key: String, serializer: KSerializer<T>, value: T): Boolean {
        val plain = json.encodeToString(serializer, value).encodeToByteArray()
        val blob = try {
            cipher.encrypt(plain)
        } catch (_: Exception) {
            // Typically KeyPermanentlyInvalidatedException. Start over with a new key; whatever
            // else was stored under the old one is unreadable now and will be dropped on read.
            try {
                cipher.reset()
                cipher.encrypt(plain)
            } catch (_: Exception) {
                remove(key)
                return false
            }
        }
        return prefs.edit().putString(key, encoder.encodeToString(blob)).commit()
    }

    private fun remove(key: String) {
        prefs.edit().remove(key).commit()
    }

    private companion object {
        const val FILE = "server_account_secrets"
        const val KEY_TOKENS = "tokens"
        const val KEY_PENDING = "pending_browser_sign_in"

        val json = Json { ignoreUnknownKeys = true }
        val encoder: Base64.Encoder = Base64.getEncoder()
        val decoder: Base64.Decoder = Base64.getDecoder()
    }
}
