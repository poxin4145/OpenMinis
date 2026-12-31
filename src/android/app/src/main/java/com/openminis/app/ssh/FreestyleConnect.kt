package com.openminis.app.ssh

import android.content.Context
import com.openminis.app.logging.AppLogger
import com.openminis.app.network.NetworkHttp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * One-tap connection to a Freestyle (freestyle.sh) VM.
 *
 * Freestyle VMs accept SSH through the `beta-ssh.freestyle.sh` gateway
 * with username `<vm-id>` (or `<vm-id>+<linux-user>`) and a scoped
 * identity token as the password. This object turns the user's account
 * API key + VM id into such a token via the official REST API
 * (verified against the `freestyle` npm SDK source, v0.2.30):
 *
 *   GET    /v5/vms/{idOrSlug}                          verify VM, canonical id
 *   POST   /v5/identities                              create identity
 *   POST   /v5/identities/{id}/permissions/vm          grant VM access
 *   POST   /v5/identities/{id}/tokens                  mint identity token
 *   DELETE /v5/identities/{id}                         cleanup on failure
 *
 * Base URL `https://api.freestyle.sh`, auth `Authorization: Bearer
 * <apiKey>`. Like the SDK, requests carry
 * `x-freestyle-background-after-secs: 5`; a `202` answer is followed by
 * polling the background-request result URL until it turns terminal.
 *
 * The account API key is used only for this flow and is never stored.
 * The resulting identity token is saved as the SSH profile password in
 * [SshServerStore]'s encrypted prefs — never in the username, because
 * profile metadata (including the username) is plain prefs and is shown
 * to the model.
 */
object FreestyleConnect {
    private const val TAG = "FreestyleConnect"
    private const val API_BASE = "https://api.freestyle.sh"
    const val SSH_HOST = "beta-ssh.freestyle.sh"
    const val SSH_PORT = 22

    /** Which step of the flow failed, so the UI can explain it. */
    enum class Step { VERIFY_VM, CREATE_IDENTITY, GRANT, CREATE_TOKEN, SAVE_PROFILE }

    class FreestyleException(
        val step: Step,
        val detail: String,
    ) : Exception(detail)

    data class Result(
        val profile: SshServerProfile,
        /** True when an existing host+username profile was updated. */
        val updatedExisting: Boolean,
        /** VM state reported by the API (running/paused/...), if any. */
        val vmState: String?,
    )

    private val baseClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val client: OkHttpClient
        get() = NetworkHttp.client(NetworkHttp.DEFAULT_TAG, baseClient)

    /**
     * Run the whole flow and save the SSH profile. Throws
     * [FreestyleException] with the failing [Step] on any error; a
     * half-created identity is deleted again so no orphan grant/token
     * is left behind.
     */
    suspend fun connect(
        context: Context,
        apiKeyRaw: String,
        vmSelectorRaw: String,
        linuxUserRaw: String,
        nameRaw: String,
    ): Result {
        val apiKey = sanitizeApiKey(apiKeyRaw)
        if (apiKey.isEmpty()) {
            throw FreestyleException(Step.VERIFY_VM, "API key is empty.")
        }
        val selector = parseVmSelector(vmSelectorRaw)
            ?: throw FreestyleException(
                Step.VERIFY_VM,
                "Could not find a VM id in the input. Paste the VM id or the whole " +
                    "`npx freestyle@latest vm ssh ...` command.",
            )
        val linuxUser = linuxUserRaw.trim().takeIf { it.isNotEmpty() }
        if (linuxUser != null && !LINUX_USER_REGEX.matches(linuxUser)) {
            throw FreestyleException(Step.GRANT, "Invalid Linux username: $linuxUser")
        }

        // 1. Verify the API key and resolve slug -> canonical VM id
        //    (grants require the canonical id).
        val vm = request(context, apiKey, "GET", "/v5/vms/${segment(selector)}", null, Step.VERIFY_VM)
        val vmId = parseVmId(vm)
            ?: throw FreestyleException(Step.VERIFY_VM, "Freestyle returned a VM without an id.")
        val vmState = vm.optString("state").takeIf { it.isNotBlank() }

        // 2. Create a dedicated identity for this app/VM.
        val identity = request(context, apiKey, "POST", "/v5/identities", JSONObject(), Step.CREATE_IDENTITY)
        val identityId = parseIdentityId(identity)
            ?: throw FreestyleException(Step.CREATE_IDENTITY, "Freestyle returned an identity without an id.")

        try {
            // 3. Grant it access to the VM (optionally one Linux user).
            request(
                context, apiKey, "POST",
                "/v5/identities/${segment(identityId)}/permissions/vm",
                grantBody(vmId, linuxUser), Step.GRANT,
            )
            // 4. Mint the token that becomes the SSH password.
            val tokenJson = request(
                context, apiKey, "POST",
                "/v5/identities/${segment(identityId)}/tokens",
                JSONObject(), Step.CREATE_TOKEN,
            )
            val token = parseToken(tokenJson)
                ?: throw FreestyleException(Step.CREATE_TOKEN, "Freestyle returned a token response without a token.")

            // 5. Save (or update) the SSH profile.
            val username = sshUsername(vmId, linuxUser)
            val saved = try {
                withContext(Dispatchers.IO) {
                    val existing = findExisting(SshServerStore.list(context), SSH_HOST, username)
                    val profile = if (existing != null) {
                        existing.copy(
                            name = nameRaw.trim().ifEmpty { existing.name },
                            authType = SshAuthType.PASSWORD,
                        )
                    } else {
                        SshServerProfile(
                            name = nameRaw.trim().ifEmpty { defaultName(vmId) },
                            host = SSH_HOST,
                            port = SSH_PORT,
                            username = username,
                            authType = SshAuthType.PASSWORD,
                        )
                    }
                    SshServerStore.save(
                        context, profile,
                        updateCredentials = true,
                        password = token,
                        privateKey = null,
                        passphrase = null,
                    )
                    profile to (existing != null)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw FreestyleException(
                    Step.SAVE_PROFILE,
                    "Could not save the SSH profile: ${e.message ?: e.javaClass.simpleName}",
                )
            }
            AppLogger.info(TAG, "Freestyle VM connected as SSH profile '${saved.first.name}'")
            return Result(profile = saved.first, updatedExisting = saved.second, vmState = vmState)
        } catch (e: Exception) {
            // Best-effort cleanup: deleting the identity revokes its
            // grant and token, so a failed attempt leaves nothing live.
            runCatching {
                request(
                    context, apiKey, "DELETE",
                    "/v5/identities/${segment(identityId)}", null, Step.CREATE_IDENTITY,
                )
            }
            throw e
        }
    }

    // ── HTTP ───────────────────────────────────────────────────────────

    private suspend fun request(
        context: Context,
        apiKey: String,
        method: String,
        path: String,
        body: JSONObject?,
        step: Step,
    ): JSONObject = withContext(Dispatchers.IO) {
        val first = execute(context, apiKey, method, API_BASE + path, body, step)
        if (first.code != 202) {
            return@withContext finalize(first, step)
        }
        // Backgrounded request: poll the result URL like the SDK does.
        val pollUrl = resolvePollUrl(first.body, first.backgroundRequestId)
            ?: throw FreestyleException(step, "Freestyle accepted the request (202) but gave no result URL.")
        repeat(BACKGROUND_POLL_ATTEMPTS) {
            delay(BACKGROUND_POLL_INTERVAL_MS)
            val polled = execute(context, apiKey, "GET", pollUrl, null, step)
            if (polled.code != 202) {
                return@withContext finalize(polled, step)
            }
        }
        throw FreestyleException(step, "Freestyle request did not finish in time. Try again.")
    }

    private class RawResponse(
        val code: Int,
        val body: String,
        val backgroundRequestId: String?,
    )

    private fun execute(
        context: Context,
        apiKey: String,
        method: String,
        url: String,
        body: JSONObject?,
        step: Step,
    ): RawResponse {
        val builder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .header("Accept", "application/json")
            .header("User-Agent", "OpenMinis-Android")
            .header("x-freestyle-background-after-secs", "5")
        when (method) {
            "GET" -> builder.get()
            "POST" -> builder.post((body?.toString() ?: "{}").toRequestBody(JSON_MEDIA))
            "DELETE" -> builder.delete()
            else -> throw FreestyleException(step, "Unsupported HTTP method: $method")
        }
        val response = try {
            client.newCall(builder.build()).execute()
        } catch (e: Exception) {
            // Never log the URL path beyond the route shape or any header.
            AppLogger.warning(TAG, "$method transport failure: ${e.javaClass.simpleName}")
            throw FreestyleException(
                step,
                "Network error talking to Freestyle: ${e.message ?: e.javaClass.simpleName}",
            )
        }
        return response.use { resp ->
            val text = resp.body?.string().orEmpty()
            AppLogger.info(TAG, "$method ${url.substringBefore('?').removePrefix(API_BASE)} HTTP ${resp.code}")
            RawResponse(resp.code, text, resp.header("x-freestyle-background-request-id"))
        }
    }

    private fun finalize(raw: RawResponse, step: Step): JSONObject {
        if (raw.code !in 200..299) {
            throw FreestyleException(step, errorDetail(raw.code, raw.body))
        }
        val text = raw.body.trim()
        if (text.isEmpty()) return JSONObject()
        return runCatching { JSONObject(text) }.getOrElse {
            throw FreestyleException(step, "Unexpected response from Freestyle (HTTP ${raw.code}).")
        }
    }

    // ── Pure helpers (unit-tested) ─────────────────────────────────────

    private val LINUX_USER_REGEX = Regex("^[A-Za-z0-9._-]+$")
    private val VM_ID_REGEX = Regex("vm-[A-Za-z0-9][A-Za-z0-9_-]*")
    private val SELECTOR_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]*$")

    /**
     * Extract a VM id (or slug) from whatever the user pasted: a bare
     * id, a whole `npx freestyle@latest vm ssh vm-... --team ...`
     * command, an `ssh vm-...+root@beta-ssh.freestyle.sh` line, or a
     * slug. Returns null when nothing usable is found.
     */
    internal fun parseVmSelector(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        // A vm-... id anywhere in the paste wins.
        VM_ID_REGEX.find(text)?.value?.let { return it }
        val tokens = text.split(Regex("\\s+"))
            .map { it.trim('`', '"', '\'', ',', ';') }
            .filter { it.isNotEmpty() }
        // `... vm ssh <selector> ...` (slug form).
        val sshIndex = tokens.indexOf("ssh")
        if (sshIndex >= 0) {
            val candidate = tokens.drop(sshIndex + 1)
                .firstOrNull { !it.startsWith("-") }
                ?: return null
            return cleanSelector(candidate)
        }
        return tokens.firstOrNull()?.let { cleanSelector(it) }
    }

    private fun cleanSelector(token: String): String? {
        // ssh form: <vm>[+<user>][:<token>]@<host>
        val beforeAt = token.substringBefore('@')
        val selector = beforeAt.substringBefore(':').substringBefore('+')
        if (selector in setOf("vm", "ssh", "freestyle", "npx")) return null
        return selector.takeIf { SELECTOR_REGEX.matches(it) }
    }

    /**
     * Extract the API key from a paste: a bare key, an
     * `export FREESTYLE_API_KEY=...` line, or `API key: ...` text.
     */
    internal fun sanitizeApiKey(raw: String): String {
        val text = raw.trim()
        if (text.isEmpty()) return ""
        val labelled = Regex(
            "(?i)(?:FREESTYLE_API_KEY|api[_\\s-]?key)\\s*[:=]\\s*[\"']?([^\\s\"']+)",
        ).find(text)?.groupValues?.get(1)
        val candidate = labelled ?: text.split(Regex("\\s+")).firstOrNull().orEmpty()
        val value = if (candidate.contains('=')) candidate.substringAfterLast('=') else candidate
        return value.trim('`', '"', '\'', ',', ';', '，', '。')
    }

    internal fun sshUsername(vmId: String, linuxUser: String?): String =
        if (linuxUser.isNullOrBlank()) vmId else "$vmId+${linuxUser.trim()}"

    internal fun defaultName(vmId: String): String =
        "Freestyle " + vmId.removePrefix("vm-").takeLast(6)

    /** Existing profile for the same gateway host + username, if any. */
    internal fun findExisting(
        profiles: List<SshServerProfile>,
        host: String,
        username: String,
    ): SshServerProfile? = profiles.firstOrNull {
        it.host.equals(host, ignoreCase = true) && it.port == SSH_PORT && it.username == username
    }

    internal fun grantBody(vmId: String, linuxUser: String?): JSONObject {
        val body = JSONObject().put("vmId", vmId)
        if (!linuxUser.isNullOrBlank()) {
            body.put("allowedLinuxUsers", JSONArray().put(linuxUser.trim()))
        }
        return body
    }

    internal fun parseVmId(json: JSONObject): String? =
        json.optString("id").takeIf { it.isNotBlank() }

    internal fun parseIdentityId(json: JSONObject): String? =
        json.optString("id").takeIf { it.isNotBlank() }

    internal fun parseToken(json: JSONObject): String? =
        json.optString("token").takeIf { it.isNotBlank() }

    /** Map an HTTP error body (`{code, message}`) to a fix-it detail. */
    internal fun errorDetail(code: Int, body: String): String {
        val parsed = runCatching { JSONObject(body) }.getOrNull()
        val message = parsed?.optString("message")?.takeIf { it.isNotBlank() }
        val hint = when (code) {
            401, 403 -> "The Freestyle API key was rejected (HTTP $code). " +
                "Check the key belongs to the team that owns this VM."
            404 -> "Not found on Freestyle (404). Check the VM id and that the " +
                "API key's team owns this VM."
            429 -> "Freestyle rate limit hit (429). Wait a moment and retry."
            in 500..599 -> "Freestyle server error (HTTP $code). Retry later."
            else -> "Freestyle API error (HTTP $code)."
        }
        return if (message != null) "$hint Freestyle said: $message" else hint
    }

    /**
     * Resolve where to poll a 202 background request. Only relative
     * paths and absolute URLs on the API host are followed, so a
     * surprise `resultUrl` cannot send the API key elsewhere.
     */
    internal fun resolvePollUrl(acceptedBody: String, backgroundRequestId: String?): String? {
        val parsed = runCatching { JSONObject(acceptedBody) }.getOrNull()
        val resultUrl = parsed?.optString("resultUrl")?.takeIf { it.isNotBlank() }
        if (resultUrl != null) {
            return when {
                resultUrl.startsWith("/") -> API_BASE + resultUrl
                resultUrl.startsWith("$API_BASE/") -> resultUrl
                else -> null
            }
        }
        val requestId = backgroundRequestId?.takeIf { it.isNotBlank() }
            ?: parsed?.optString("requestId")?.takeIf { it.isNotBlank() }
            ?: return null
        return "$API_BASE/v5/background-requests/${segment(requestId)}"
    }

    internal fun segment(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private const val BACKGROUND_POLL_INTERVAL_MS = 2_000L
    private const val BACKGROUND_POLL_ATTEMPTS = 45
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
}
