package com.openminis.app.github

import android.content.Context
import com.openminis.app.util.EncryptedPrefsFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Storage for the user's GitHub Personal Access Token.
 *
 * The token lives in its own EncryptedSharedPreferences file (same
 * Keystore-backed mechanism as provider API keys, via
 * [EncryptedPrefsFactory]) so a damaged keyset for one feature cannot
 * take the others with it. The token is never logged and never handed
 * to the model: the `github` tool reads it here at call time.
 */
object GitHubStore {
    private const val FILE = "github_secrets"
    private const val KEY_TOKEN = "github_token"
    private const val KEY_LOGIN = "github_login"

    /** Bumped on every save/clear so settings UI can re-read status. */
    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    private fun prefs(context: Context) =
        EncryptedPrefsFactory.safeCreate(context.applicationContext, FILE)

    fun token(context: Context): String? =
        prefs(context).getString(KEY_TOKEN, null)?.takeIf { it.isNotBlank() }

    /** The GitHub login the saved token was verified against, if any. */
    fun login(context: Context): String? =
        prefs(context).getString(KEY_LOGIN, null)?.takeIf { it.isNotBlank() }

    fun isConfigured(context: Context): Boolean = token(context) != null

    fun save(context: Context, token: String, login: String?) {
        val editor = prefs(context).edit().putString(KEY_TOKEN, token.trim())
        if (login.isNullOrBlank()) editor.remove(KEY_LOGIN) else editor.putString(KEY_LOGIN, login)
        editor.apply()
        _version.value += 1
    }

    fun clear(context: Context) {
        prefs(context).edit().remove(KEY_TOKEN).remove(KEY_LOGIN).apply()
        _version.value += 1
    }

    // ── OAuth Client ID ────────────────────────────────────────────────
    // Not a secret (it identifies the user's own OAuth App), so it lives
    // in plain prefs and survives disconnect: signing in again only
    // needs the device-code authorization, not re-creating the app.

    private const val PLAIN_FILE = "github_prefs"
    private const val KEY_CLIENT_ID = "oauth_client_id"

    private fun plainPrefs(context: Context) =
        context.applicationContext.getSharedPreferences(PLAIN_FILE, Context.MODE_PRIVATE)

    fun clientId(context: Context): String? =
        plainPrefs(context).getString(KEY_CLIENT_ID, null)?.takeIf { it.isNotBlank() }

    fun saveClientId(context: Context, clientId: String) {
        plainPrefs(context).edit().putString(KEY_CLIENT_ID, clientId.trim()).apply()
    }
}
