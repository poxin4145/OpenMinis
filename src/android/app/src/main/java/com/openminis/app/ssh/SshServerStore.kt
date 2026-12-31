package com.openminis.app.ssh

import android.content.Context
import com.openminis.app.util.EncryptedPrefsFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class SshAuthType { PASSWORD, PRIVATE_KEY }

/**
 * A saved SSH server. Metadata only — passwords, private keys and
 * passphrases live in [SshServerStore]'s encrypted prefs, never here,
 * so this object is safe to log and to show the model.
 */
data class SshServerProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val host: String,
    val port: Int = 22,
    val username: String,
    val authType: SshAuthType = SshAuthType.PASSWORD,
    /** OpenSSH-style SHA256 fingerprint recorded on first connect (TOFU). */
    val hostKeyFingerprint: String? = null,
) {
    val displayTarget: String get() = "$username@$host:$port"
}

/**
 * Saved SSH servers: profiles in plain prefs as JSON, credentials in
 * their own EncryptedSharedPreferences file (same Keystore-backed
 * mechanism as provider API keys). Credentials are never logged and
 * never handed to the model.
 */
object SshServerStore {
    private const val PROFILE_FILE = "ssh_servers"
    private const val PROFILE_KEY = "servers_json"
    private const val SECRET_FILE = "ssh_secrets"

    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    private fun profilePrefs(context: Context) =
        context.applicationContext.getSharedPreferences(PROFILE_FILE, Context.MODE_PRIVATE)

    private fun secretPrefs(context: Context) =
        EncryptedPrefsFactory.safeCreate(context.applicationContext, SECRET_FILE)

    fun list(context: Context): List<SshServerProfile> =
        decodeProfiles(profilePrefs(context).getString(PROFILE_KEY, null))

    fun get(context: Context, idOrName: String): SshServerProfile? {
        val servers = list(context)
        return servers.firstOrNull { it.id == idOrName }
            ?: servers.firstOrNull { it.name.equals(idOrName, ignoreCase = true) }
    }

    /**
     * Insert or update a profile. When [updateCredentials] is true the
     * credential fields replace what is stored (blank clears that
     * field); when false stored credentials are left untouched, so
     * editing a server's name/host does not require re-entering secrets.
     */
    fun save(
        context: Context,
        profile: SshServerProfile,
        updateCredentials: Boolean = false,
        password: String? = null,
        privateKey: String? = null,
        passphrase: String? = null,
    ) {
        val servers = list(context).toMutableList()
        val index = servers.indexOfFirst { it.id == profile.id }
        if (index >= 0) servers[index] = profile else servers.add(profile)
        profilePrefs(context).edit()
            .putString(PROFILE_KEY, encodeProfiles(servers))
            .apply()
        if (updateCredentials) {
            val editor = secretPrefs(context).edit()
            fun put(key: String, value: String?) {
                if (value.isNullOrEmpty()) editor.remove(key) else editor.putString(key, value)
            }
            put("ssh_password_${profile.id}", password)
            put("ssh_private_key_${profile.id}", privateKey)
            put("ssh_passphrase_${profile.id}", passphrase)
            editor.apply()
        }
        _version.value += 1
    }

    fun delete(context: Context, id: String) {
        val servers = list(context).filterNot { it.id == id }
        profilePrefs(context).edit()
            .putString(PROFILE_KEY, encodeProfiles(servers))
            .apply()
        secretPrefs(context).edit()
            .remove("ssh_password_$id")
            .remove("ssh_private_key_$id")
            .remove("ssh_passphrase_$id")
            .apply()
        _version.value += 1
    }

    /** Record (or clear, with null) the trusted host key fingerprint. */
    fun setHostKeyFingerprint(context: Context, id: String, fingerprint: String?) {
        val servers = list(context).map {
            if (it.id == id) it.copy(hostKeyFingerprint = fingerprint) else it
        }
        profilePrefs(context).edit()
            .putString(PROFILE_KEY, encodeProfiles(servers))
            .apply()
        _version.value += 1
    }

    fun password(context: Context, id: String): String? =
        secretPrefs(context).getString("ssh_password_$id", null)?.takeIf { it.isNotEmpty() }

    fun privateKey(context: Context, id: String): String? =
        secretPrefs(context).getString("ssh_private_key_$id", null)?.takeIf { it.isNotEmpty() }

    fun passphrase(context: Context, id: String): String? =
        secretPrefs(context).getString("ssh_passphrase_$id", null)?.takeIf { it.isNotEmpty() }

    fun hasCredential(context: Context, profile: SshServerProfile): Boolean =
        when (profile.authType) {
            SshAuthType.PASSWORD -> password(context, profile.id) != null
            SshAuthType.PRIVATE_KEY -> privateKey(context, profile.id) != null
        }

    // ── Pure serialization (unit-tested) ───────────────────────────────

    internal fun encodeProfiles(servers: List<SshServerProfile>): String {
        val array = JSONArray()
        for (server in servers) {
            array.put(
                JSONObject()
                    .put("id", server.id)
                    .put("name", server.name)
                    .put("host", server.host)
                    .put("port", server.port)
                    .put("username", server.username)
                    .put("auth_type", server.authType.name)
                    .put("host_key_fingerprint", server.hostKeyFingerprint ?: JSONObject.NULL),
            )
        }
        return array.toString()
    }

    internal fun decodeProfiles(json: String?): List<SshServerProfile> {
        if (json.isNullOrBlank()) return emptyList()
        val array = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        val out = mutableListOf<SshServerProfile>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val id = obj.optString("id").takeIf { it.isNotBlank() } ?: continue
            val host = obj.optString("host").takeIf { it.isNotBlank() } ?: continue
            out.add(
                SshServerProfile(
                    id = id,
                    name = obj.optString("name").ifBlank { host },
                    host = host,
                    port = obj.optInt("port", 22).coerceIn(1, 65535),
                    username = obj.optString("username"),
                    authType = runCatching {
                        SshAuthType.valueOf(obj.optString("auth_type"))
                    }.getOrDefault(SshAuthType.PASSWORD),
                    hostKeyFingerprint = obj.optString("host_key_fingerprint")
                        .takeIf { it.isNotBlank() && it != "null" },
                ),
            )
        }
        return out
    }
}
