package io.github.martinzitka.trailog.remote

import android.content.Context
import kotlinx.serialization.json.Json

/**
 * The non-secret half of the server account: which server, and who is signed in to it.
 *
 * Neither is a credential. The URL is typed by the user and shown on screen; the account is what
 * `/me` returned, cached so the app can say who is signed in without a network round trip, and so
 * it can say it with no network at all. Tokens never live here — they are in [TokenStore].
 */
interface AccountPrefs {
    /** The server last signed in to, or last chosen on the sign-in screen. */
    var serverUrl: String?

    /** The signed-in account, or null. Present exactly when tokens are, in normal operation. */
    var account: Account?
}

/**
 * [AccountPrefs] in ordinary SharedPreferences, which CLAUDE.md permits for what is not a secret.
 * Writes are synchronous (`commit`) so the account and the tokens it goes with are on disk together.
 */
class SharedAccountPrefs(context: Context) : AccountPrefs {

    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    override var serverUrl: String?
        get() = prefs.getString(KEY_SERVER, null)
        set(value) {
            prefs.edit().putString(KEY_SERVER, value).commit()
        }

    override var account: Account?
        get() = prefs.getString(KEY_ACCOUNT, null)?.let {
            runCatching { json.decodeFromString(Account.serializer(), it) }.getOrNull()
        }
        set(value) {
            prefs.edit()
                .putString(KEY_ACCOUNT, value?.let { json.encodeToString(Account.serializer(), it) })
                .commit()
        }

    private companion object {
        const val FILE = "server_account"
        const val KEY_SERVER = "server_url"
        const val KEY_ACCOUNT = "account"
        val json = Json { ignoreUnknownKeys = true }
    }
}
