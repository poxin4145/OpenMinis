package com.openminis.app.github

import com.openminis.app.logging.AppLogger
import com.openminis.app.network.NetworkHttp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * GitHub OAuth device flow (RFC 8628) for Settings > GitHub
 * "Sign in with GitHub".
 *
 * The user creates their own OAuth App on GitHub (device flow enabled)
 * and pastes its Client ID into the app once; the Client ID is not a
 * secret. The resulting access token is stored exactly like a PAT, in
 * the encrypted [GitHubStore], and is never logged or given to the
 * model.
 *
 * Requests go through [NetworkHttp] so they follow the user's proxy /
 * routing settings.
 */
object GitHubOAuth {
    private const val TAG = "GitHubOAuth"
    const val DEVICE_CODE_URL = "https://github.com/login/device/code"
    const val ACCESS_TOKEN_URL = "https://github.com/login/oauth/access_token"
    const val CREATE_APP_URL = "https://github.com/settings/developers"

    /**
     * The broadest standard scope set GitHub offers an OAuth App:
     * repository read/write, workflow files, org reading, gists and
     * profile. Account security/billing are never grantable.
     */
    const val SCOPE = "repo workflow read:org gist user"

    class OAuthException(message: String) : Exception(message)

    data class DeviceCode(
        val deviceCode: String,
        val userCode: String,
        val verificationUri: String,
        val expiresInSeconds: Long,
        val intervalSeconds: Long,
    )

    sealed interface PollResult {
        data class Success(val accessToken: String) : PollResult
        data object Pending : PollResult
        data object SlowDown : PollResult
        data class Failed(val message: String) : PollResult
    }

    private val baseClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val client: OkHttpClient
        get() = NetworkHttp.client(NetworkHttp.DEFAULT_TAG, baseClient)

    /** Step 1: ask GitHub for a device/user code pair. */
    suspend fun requestDeviceCode(clientId: String): DeviceCode = withContext(Dispatchers.IO) {
        val body = postForm(
            DEVICE_CODE_URL,
            mapOf("client_id" to clientId.trim(), "scope" to SCOPE),
        )
        parseDeviceCode(body)
    }

    /**
     * Step 2: poll until the user authorizes, denies, or the code
     * expires. Cancellable: cancelling the calling coroutine stops the
     * polling between (and during) waits.
     */
    suspend fun pollForToken(clientId: String, device: DeviceCode): String {
        var intervalMs = device.intervalSeconds.coerceAtLeast(1) * 1000
        val deadline = System.currentTimeMillis() + device.expiresInSeconds.coerceAtLeast(1) * 1000
        while (true) {
            coroutineContext.ensureActive()
            if (System.currentTimeMillis() >= deadline) {
                throw OAuthException("The sign-in code expired. Start sign-in again.")
            }
            delay(intervalMs)
            coroutineContext.ensureActive()
            val body = withContext(Dispatchers.IO) {
                postForm(
                    ACCESS_TOKEN_URL,
                    mapOf(
                        "client_id" to clientId.trim(),
                        "device_code" to device.deviceCode,
                        "grant_type" to "urn:ietf:params:oauth:grant-type:device_code",
                    ),
                )
            }
            when (val result = parseTokenResponse(body)) {
                is PollResult.Success -> return result.accessToken
                PollResult.Pending -> Unit
                // GitHub asks us to back off by 5s on slow_down.
                PollResult.SlowDown -> intervalMs += 5_000
                is PollResult.Failed -> throw OAuthException(result.message)
            }
        }
    }

    private fun postForm(url: String, fields: Map<String, String>): JSONObject {
        val form = FormBody.Builder().apply {
            fields.forEach { (k, v) -> add(k, v) }
        }.build()
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "OpenMinis-Android")
            .post(form)
            .build()
        val response = try {
            client.newCall(request).execute()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.warning(TAG, "device flow transport failure: ${e.javaClass.simpleName}")
            throw OAuthException("Network error talking to GitHub: ${e.message ?: e.javaClass.simpleName}")
        }
        response.use { resp ->
            val text = resp.body?.string().orEmpty()
            AppLogger.info(TAG, "device flow ${url.substringAfterLast('/')} HTTP ${resp.code}")
            val json = runCatching { JSONObject(text) }.getOrNull()
                ?: throw OAuthException("Unexpected response from GitHub (HTTP ${resp.code}).")
            return json
        }
    }

    // ── Pure parsing (unit-tested) ─────────────────────────────────────

    internal fun parseDeviceCode(json: JSONObject): DeviceCode {
        json.optString("error").takeIf { it.isNotBlank() }?.let { error ->
            throw OAuthException(deviceCodeErrorMessage(error, json.optString("error_description")))
        }
        val deviceCode = json.optString("device_code").takeIf { it.isNotBlank() }
            ?: throw OAuthException("GitHub did not return a device code.")
        val userCode = json.optString("user_code").takeIf { it.isNotBlank() }
            ?: throw OAuthException("GitHub did not return a user code.")
        return DeviceCode(
            deviceCode = deviceCode,
            userCode = userCode,
            verificationUri = json.optString("verification_uri")
                .takeIf { it.isNotBlank() } ?: "https://github.com/login/device",
            expiresInSeconds = json.optLong("expires_in", 900),
            intervalSeconds = json.optLong("interval", 5),
        )
    }

    internal fun parseTokenResponse(json: JSONObject): PollResult {
        json.optString("access_token").takeIf { it.isNotBlank() }?.let {
            return PollResult.Success(it)
        }
        return when (val error = json.optString("error")) {
            "authorization_pending" -> PollResult.Pending
            "slow_down" -> PollResult.SlowDown
            "expired_token" -> PollResult.Failed("The sign-in code expired. Start sign-in again.")
            "access_denied" -> PollResult.Failed("Sign-in was denied on GitHub.")
            "incorrect_device_code" -> PollResult.Failed("GitHub rejected the device code. Start sign-in again.")
            "incorrect_client_credentials", "unauthorized_client" -> PollResult.Failed(
                "GitHub rejected the Client ID ($error). Check the Client ID and make sure " +
                    "Device Flow is enabled for the OAuth App.",
            )
            "" -> PollResult.Failed("Unexpected response from GitHub during sign-in.")
            else -> PollResult.Failed(
                json.optString("error_description").takeIf { it.isNotBlank() }
                    ?: "GitHub sign-in failed: $error",
            )
        }
    }

    private fun deviceCodeErrorMessage(error: String, description: String): String = when (error) {
        "unauthorized_client", "incorrect_client_credentials" ->
            "GitHub rejected the Client ID ($error). Check the Client ID and make sure " +
                "Device Flow is enabled for the OAuth App (GitHub Settings > Developer " +
                "settings > OAuth Apps > your app > Enable Device Flow)."
        else -> description.takeIf { it.isNotBlank() } ?: "GitHub sign-in failed: $error"
    }
}
