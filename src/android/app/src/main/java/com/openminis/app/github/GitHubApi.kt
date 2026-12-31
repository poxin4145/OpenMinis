package com.openminis.app.github

import android.content.Context
import com.openminis.app.logging.AppLogger
import com.openminis.app.network.NetworkHttp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Minimal GitHub REST client for the `github` agent tool and the
 * Settings > GitHub connection page.
 *
 * Requests go through [NetworkHttp] so they follow the user's proxy /
 * routing settings, like every other HTTP caller in the app. The token
 * is read from [GitHubStore] at call time and only ever travels in the
 * Authorization header — never in a URL, never into a log line.
 */
object GitHubApi {
    private const val TAG = "GitHubApi"
    private const val API_BASE = "https://api.github.com"

    class GitHubException(message: String) : Exception(message)

    private val baseClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val client: OkHttpClient
        get() = NetworkHttp.client(NetworkHttp.DEFAULT_TAG, baseClient)

    /**
     * One API call. [path] starts with `/` and may carry a query string.
     * Returns the parsed JSON body (JSONObject or JSONArray).
     * Throws [GitHubException] with a model/user-readable message on any
     * HTTP or transport failure.
     */
    suspend fun request(
        context: Context,
        method: String,
        path: String,
        body: JSONObject? = null,
        tokenOverride: String? = null,
    ): Any = withContext(Dispatchers.IO) {
        val token = tokenOverride?.trim()?.takeIf { it.isNotEmpty() } ?: GitHubStore.token(context)
            ?: throw GitHubException(
                "GitHub is not connected. Ask the user to add a Personal Access Token " +
                    "in Settings > GitHub, then retry.",
            )
        val builder = Request.Builder()
            .url(API_BASE + path)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "OpenMinis-Android")
        when (method.uppercase()) {
            "GET" -> builder.get()
            "POST" -> builder.post((body?.toString() ?: "{}").toRequestBody(JSON_MEDIA))
            "PUT" -> builder.put((body?.toString() ?: "{}").toRequestBody(JSON_MEDIA))
            "PATCH" -> builder.patch((body?.toString() ?: "{}").toRequestBody(JSON_MEDIA))
            "DELETE" -> builder.delete()
            else -> throw GitHubException("Unsupported HTTP method: $method")
        }
        val response = try {
            client.newCall(builder.build()).execute()
        } catch (e: Exception) {
            AppLogger.warning(TAG, "$method $path transport failure: ${e.javaClass.simpleName}")
            throw GitHubException("Network error talking to GitHub: ${e.message ?: e.javaClass.simpleName}")
        }
        response.use { resp ->
            val text = resp.body?.string().orEmpty()
            AppLogger.info(TAG, "$method ${path.substringBefore('?')} HTTP ${resp.code}")
            if (!resp.isSuccessful) {
                throw GitHubException(errorMessage(resp.code, text))
            }
            parseBody(text)
        }
    }

    /** Verify a token against GET /user; returns the account login. */
    suspend fun verifyToken(context: Context, token: String): String {
        val user = request(context, "GET", "/user", tokenOverride = token) as? JSONObject
            ?: throw GitHubException("Unexpected response from GitHub /user.")
        return user.optString("login").takeIf { it.isNotBlank() }
            ?: throw GitHubException("GitHub /user response carried no login.")
    }

    // ── Pure helpers (unit-tested) ─────────────────────────────────────

    internal fun parseBody(text: String): Any {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return JSONObject()
        return when (trimmed.first()) {
            '{' -> runCatching { JSONObject(trimmed) }.getOrElse { JSONObject().put("raw", trimmed) }
            '[' -> runCatching { JSONArray(trimmed) }.getOrElse { JSONObject().put("raw", trimmed) }
            else -> JSONObject().put("raw", trimmed)
        }
    }

    /** Map an HTTP error to a message that tells the caller what to fix. */
    internal fun errorMessage(code: Int, body: String): String {
        val detail = runCatching { JSONObject(body).optString("message") }.getOrNull()
            ?.takeIf { it.isNotBlank() }
        val hint = when (code) {
            401 -> "The GitHub token is invalid or expired. Ask the user to reconnect in Settings > GitHub."
            403 -> "GitHub refused the request (403). The token may lack permission for this " +
                "repository/action, or the API rate limit is exhausted."
            404 -> "Not found on GitHub (404). Check the owner/repo/path, and that the token " +
                "can access this repository (fine-grained tokens only see selected repos)."
            409 -> "Conflict (409). The branch or file changed since it was read; re-read and retry."
            422 -> "GitHub rejected the request as invalid (422), e.g. the branch already " +
                "exists or a required field is missing."
            in 500..599 -> "GitHub server error ($code). Retry later."
            else -> "GitHub API error (HTTP $code)."
        }
        return if (detail != null) "$hint GitHub said: $detail" else hint
    }

    /** URL-encode one path segment (repo names, branch names with `/` stay intact per-segment). */
    internal fun segment(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    /** Encode a repo file path segment-by-segment, keeping `/` separators. */
    internal fun filePath(path: String): String =
        path.trim().trim('/').split('/').filter { it.isNotEmpty() }
            .joinToString("/") { segment(it) }

    internal fun base64Encode(text: String): String =
        Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

    internal fun base64Decode(encoded: String): String =
        String(Base64.getMimeDecoder().decode(encoded), Charsets.UTF_8)

    /** Trim a repo object to the fields the model needs. */
    internal fun slimRepo(repo: JSONObject): JSONObject = JSONObject().apply {
        put("full_name", repo.optString("full_name"))
        put("private", repo.optBoolean("private"))
        put("fork", repo.optBoolean("fork"))
        put("default_branch", repo.optString("default_branch"))
        put("description", repo.optString("description"))
        put("language", repo.optString("language"))
        put("updated_at", repo.optString("updated_at"))
        put("html_url", repo.optString("html_url"))
    }

    internal fun slimIssue(issue: JSONObject): JSONObject = JSONObject().apply {
        put("number", issue.optInt("number"))
        put("title", issue.optString("title"))
        put("state", issue.optString("state"))
        put("user", issue.optJSONObject("user")?.optString("login") ?: "")
        put("created_at", issue.optString("created_at"))
        put("updated_at", issue.optString("updated_at"))
        put("html_url", issue.optString("html_url"))
        if (issue.has("pull_request")) put("is_pull_request", true)
    }

    internal fun slimPull(pull: JSONObject): JSONObject = JSONObject().apply {
        put("number", pull.optInt("number"))
        put("title", pull.optString("title"))
        put("state", pull.optString("state"))
        put("draft", pull.optBoolean("draft"))
        put("user", pull.optJSONObject("user")?.optString("login") ?: "")
        put("head", pull.optJSONObject("head")?.optString("ref") ?: "")
        put("base", pull.optJSONObject("base")?.optString("ref") ?: "")
        put("html_url", pull.optString("html_url"))
    }

    internal fun slimRun(run: JSONObject): JSONObject = JSONObject().apply {
        put("id", run.optLong("id"))
        put("name", run.optString("name"))
        put("status", run.optString("status"))
        put("conclusion", run.optString("conclusion"))
        put("branch", run.optString("head_branch"))
        put("event", run.optString("event"))
        put("created_at", run.optString("created_at"))
        put("html_url", run.optString("html_url"))
    }

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
}
