package com.openminis.app.tools

import android.content.Context
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.github.GitHubApi
import com.openminis.app.offload.OffloadPermissionManager
import com.openminis.app.ui.chat.ToolTitleReminder
import org.json.JSONArray
import org.json.JSONObject

/**
 * Direct GitHub access with the user's Personal Access Token
 * (Settings > GitHub). Read actions run immediately; write actions
 * (create_or_update_file / create_branch / create_pull_request) go
 * through the same per-session confirmation as other integrations
 * (OffloadPermissionManager "github_write", default Ask once).
 */
object GitHubTool {
    const val NAME = "github"

    private val WRITE_ACTIONS = setOf("create_or_update_file", "create_branch", "create_pull_request")

    fun definition(): AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = "Work with the user's GitHub account directly (Personal Access Token from " +
            "Settings > GitHub). Actions: list_repos (the user's repositories), get_file " +
            "(read a file from a repo), create_or_update_file (commit a file change), " +
            "create_branch, create_pull_request, list_issues, list_pull_requests, " +
            "list_workflow_runs (GitHub Actions status). Write actions ask the user for " +
            "confirmation first. If GitHub is not connected, the result says so — tell the " +
            "user to add a token in Settings > GitHub instead of retrying.",
        parameters = mapOf(
            "tool_title" to AgentToolParam("string", "A concise 5-10 word summary shown to the user (e.g. 'List my GitHub repositories', 'Commit fix to OpenMinis'). Use the same language as the user."),
            "action" to AgentToolParam(
                "string",
                "What to do. list_repos needs no other fields. get_file / create_or_update_file need owner, repo, path (create_or_update_file also content and message). create_branch needs owner, repo, branch. create_pull_request needs owner, repo, title, head, base. list_issues / list_pull_requests / list_workflow_runs need owner and repo.",
                enumValues = listOf(
                    "list_repos", "get_file", "create_or_update_file", "create_branch",
                    "create_pull_request", "list_issues", "list_pull_requests", "list_workflow_runs",
                ),
            ),
            "owner" to AgentToolParam("string", "Repository owner (user or organization login)."),
            "repo" to AgentToolParam("string", "Repository name (without the owner)."),
            "path" to AgentToolParam("string", "File path inside the repo, e.g. src/Main.kt (get_file / create_or_update_file)."),
            "branch" to AgentToolParam("string", "Branch name: the ref to read from (get_file, default: default branch), the branch to commit to (create_or_update_file, default: default branch), or the new branch to create (create_branch)."),
            "from_branch" to AgentToolParam("string", "create_branch only: branch to fork from (default: the repo's default branch)."),
            "content" to AgentToolParam("string", "create_or_update_file only: the full new file content (UTF-8 text)."),
            "message" to AgentToolParam("string", "create_or_update_file only: commit message."),
            "title" to AgentToolParam("string", "create_pull_request only: PR title."),
            "body" to AgentToolParam("string", "create_pull_request only: PR description (Markdown)."),
            "head" to AgentToolParam("string", "create_pull_request only: branch with the changes (optionally user:branch for a fork)."),
            "base" to AgentToolParam("string", "create_pull_request only: branch to merge into."),
            "state" to AgentToolParam("string", "list_issues / list_pull_requests: open (default), closed, or all.", enumValues = listOf("open", "closed", "all")),
            "page" to AgentToolParam("integer", "list_repos: page number (default 1)."),
            "per_page" to AgentToolParam("integer", "List actions: items per page (default 30, max 100)."),
            "max_length" to AgentToolParam("integer", "get_file: maximum characters of file content to return (default 30000, max 80000)."),
        ),
        required = listOf("tool_title", "action"),
        propertyOrdering = listOf(
            "tool_title", "action", "owner", "repo", "path", "branch", "from_branch",
            "content", "message", "title", "body", "head", "base", "state",
            "page", "per_page", "max_length",
        ),
    )

    suspend fun execute(argsJson: String, sessionId: String, context: Context): ToolExecutionResult {
        val args = runCatching { JSONObject(argsJson) }.getOrElse { JSONObject() }
        val toolTitle = ToolTitleReminder.titleOf(args) ?: NAME
        val action = args.optString("action").trim().lowercase()
        return try {
            if (action in WRITE_ACTIONS) {
                val decision = OffloadPermissionManager.checkPermissionDetailed(
                    toolName = "github_write",
                    toolTitle = toolTitle,
                    sessionId = sessionId,
                    description = writeSummary(action, args),
                )
                if (!decision.allowed) {
                    return ToolExecutionResult(
                        errorJson("permission_denied", "The user did not approve this GitHub write operation. Do not retry it without asking."),
                        false, toolTitle = toolTitle,
                    )
                }
            }
            val out = when (action) {
                "list_repos" -> listRepos(context, args)
                "get_file" -> getFile(context, args)
                "create_or_update_file" -> createOrUpdateFile(context, args)
                "create_branch" -> createBranch(context, args)
                "create_pull_request" -> createPullRequest(context, args)
                "list_issues" -> listIssues(context, args)
                "list_pull_requests" -> listPullRequests(context, args)
                "list_workflow_runs" -> listWorkflowRuns(context, args)
                else -> return ToolExecutionResult(
                    errorJson("bad_action", "Unknown action '$action'. Use one of the actions in the tool description."),
                    false, toolTitle = toolTitle,
                )
            }
            ToolExecutionResult(out.toString(), true, toolTitle = toolTitle)
        } catch (e: GitHubApi.GitHubException) {
            ToolExecutionResult(errorJson("github_error", e.message ?: "GitHub error"), false, toolTitle = toolTitle)
        } catch (e: IllegalArgumentException) {
            ToolExecutionResult(errorJson("bad_arguments", e.message ?: "Missing argument"), false, toolTitle = toolTitle)
        } catch (e: Exception) {
            ToolExecutionResult(
                errorJson("error", "GitHub tool failed: ${e.message ?: e.javaClass.simpleName}"),
                false, toolTitle = toolTitle,
            )
        }
    }

    private fun writeSummary(action: String, args: JSONObject): String {
        val repo = "${args.optString("owner")}/${args.optString("repo")}"
        return when (action) {
            "create_or_update_file" ->
                "Commit ${args.optString("path")} to $repo" +
                    args.optString("branch").takeIf { it.isNotBlank() }?.let { " (branch $it)" }.orEmpty() +
                    ": \"${args.optString("message")}\""
            "create_branch" -> "Create branch ${args.optString("branch")} in $repo"
            "create_pull_request" ->
                "Open a pull request in $repo: ${args.optString("head")} -> ${args.optString("base")} " +
                    "(\"${args.optString("title")}\")"
            else -> "GitHub write operation on $repo"
        }
    }

    private fun require(args: JSONObject, field: String): String =
        args.optString(field).trim().takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("'$field' is required for this action.")

    private fun ownerRepo(args: JSONObject): Pair<String, String> =
        GitHubApi.segment(require(args, "owner")) to GitHubApi.segment(require(args, "repo"))

    private fun perPage(args: JSONObject): Int = args.optInt("per_page", 30).coerceIn(1, 100)

    private suspend fun listRepos(context: Context, args: JSONObject): JSONObject {
        val page = args.optInt("page", 1).coerceAtLeast(1)
        val result = GitHubApi.request(
            context, "GET",
            "/user/repos?sort=updated&per_page=${perPage(args)}&page=$page",
        ) as? JSONArray ?: JSONArray()
        val repos = JSONArray()
        for (i in 0 until result.length()) {
            result.optJSONObject(i)?.let { repos.put(GitHubApi.slimRepo(it)) }
        }
        return JSONObject().put("ok", true).put("page", page).put("repos", repos)
    }

    private suspend fun getFile(context: Context, args: JSONObject): JSONObject {
        val (owner, repo) = ownerRepo(args)
        val path = GitHubApi.filePath(require(args, "path"))
        val branch = args.optString("branch").trim()
        val query = if (branch.isEmpty()) "" else "?ref=${GitHubApi.segment(branch)}"
        val result = GitHubApi.request(context, "GET", "/repos/$owner/$repo/contents/$path$query")
        val obj = result as? JSONObject
            ?: throw GitHubApi.GitHubException("That path is a directory, not a file. Give a file path.")
        if (obj.optString("type") != "file") {
            throw GitHubApi.GitHubException("That path is a ${obj.optString("type")}, not a file.")
        }
        val encoded = obj.optString("content")
        val text = if (encoded.isNotBlank()) {
            runCatching { GitHubApi.base64Decode(encoded) }.getOrElse {
                throw GitHubApi.GitHubException("Could not decode the file content (binary file?).")
            }
        } else {
            throw GitHubApi.GitHubException(
                "GitHub returned no inline content (file too large for the contents API).",
            )
        }
        val maxLength = args.optInt("max_length", 30_000).coerceIn(1_000, 80_000)
        val truncated = text.length > maxLength
        return JSONObject()
            .put("ok", true)
            .put("path", obj.optString("path"))
            .put("sha", obj.optString("sha"))
            .put("size", obj.optLong("size"))
            .put("truncated", truncated)
            .put("content", if (truncated) text.substring(0, maxLength) else text)
    }

    private suspend fun createOrUpdateFile(context: Context, args: JSONObject): JSONObject {
        val (owner, repo) = ownerRepo(args)
        val rawPath = require(args, "path")
        val path = GitHubApi.filePath(rawPath)
        val content = args.optString("content")
        if (!args.has("content")) throw IllegalArgumentException("'content' is required for create_or_update_file.")
        val message = require(args, "message")
        val branch = args.optString("branch").trim()

        // Existing file? Its blob sha is required to update it.
        val query = if (branch.isEmpty()) "" else "?ref=${GitHubApi.segment(branch)}"
        val existingSha = try {
            (GitHubApi.request(context, "GET", "/repos/$owner/$repo/contents/$path$query") as? JSONObject)
                ?.optString("sha")?.takeIf { it.isNotBlank() }
        } catch (e: GitHubApi.GitHubException) {
            if (e.message?.contains("404") == true) null else throw e
        }

        val body = JSONObject()
            .put("message", message)
            .put("content", GitHubApi.base64Encode(content))
        if (branch.isNotEmpty()) body.put("branch", branch)
        if (existingSha != null) body.put("sha", existingSha)

        val result = GitHubApi.request(context, "PUT", "/repos/$owner/$repo/contents/$path", body)
            as? JSONObject ?: JSONObject()
        return JSONObject()
            .put("ok", true)
            .put("created", existingSha == null)
            .put("path", rawPath)
            .put("commit_sha", result.optJSONObject("commit")?.optString("sha") ?: "")
            .put("html_url", result.optJSONObject("content")?.optString("html_url") ?: "")
    }

    private suspend fun createBranch(context: Context, args: JSONObject): JSONObject {
        val (owner, repo) = ownerRepo(args)
        val branch = require(args, "branch")
        var from = args.optString("from_branch").trim()
        if (from.isEmpty()) {
            val repoInfo = GitHubApi.request(context, "GET", "/repos/$owner/$repo") as? JSONObject
            from = repoInfo?.optString("default_branch")?.takeIf { it.isNotBlank() }
                ?: throw GitHubApi.GitHubException("Could not determine the repo's default branch.")
        }
        val ref = GitHubApi.request(
            context, "GET",
            "/repos/$owner/$repo/git/ref/heads/${GitHubApi.filePath(from)}",
        ) as? JSONObject
        val sha = ref?.optJSONObject("object")?.optString("sha")?.takeIf { it.isNotBlank() }
            ?: throw GitHubApi.GitHubException("Could not resolve branch '$from' to a commit.")
        GitHubApi.request(
            context, "POST", "/repos/$owner/$repo/git/refs",
            JSONObject().put("ref", "refs/heads/$branch").put("sha", sha),
        )
        return JSONObject().put("ok", true).put("branch", branch).put("from_branch", from).put("sha", sha)
    }

    private suspend fun createPullRequest(context: Context, args: JSONObject): JSONObject {
        val (owner, repo) = ownerRepo(args)
        val body = JSONObject()
            .put("title", require(args, "title"))
            .put("head", require(args, "head"))
            .put("base", require(args, "base"))
        args.optString("body").takeIf { it.isNotBlank() }?.let { body.put("body", it) }
        val result = GitHubApi.request(context, "POST", "/repos/$owner/$repo/pulls", body)
            as? JSONObject ?: JSONObject()
        return JSONObject().put("ok", true).put("pull_request", GitHubApi.slimPull(result))
    }

    private suspend fun listIssues(context: Context, args: JSONObject): JSONObject {
        val (owner, repo) = ownerRepo(args)
        val state = args.optString("state", "open").ifBlank { "open" }
        val result = GitHubApi.request(
            context, "GET",
            "/repos/$owner/$repo/issues?state=$state&per_page=${perPage(args)}",
        ) as? JSONArray ?: JSONArray()
        val issues = JSONArray()
        for (i in 0 until result.length()) {
            result.optJSONObject(i)?.let { issues.put(GitHubApi.slimIssue(it)) }
        }
        return JSONObject().put("ok", true).put("issues", issues)
    }

    private suspend fun listPullRequests(context: Context, args: JSONObject): JSONObject {
        val (owner, repo) = ownerRepo(args)
        val state = args.optString("state", "open").ifBlank { "open" }
        val result = GitHubApi.request(
            context, "GET",
            "/repos/$owner/$repo/pulls?state=$state&per_page=${perPage(args)}",
        ) as? JSONArray ?: JSONArray()
        val pulls = JSONArray()
        for (i in 0 until result.length()) {
            result.optJSONObject(i)?.let { pulls.put(GitHubApi.slimPull(it)) }
        }
        return JSONObject().put("ok", true).put("pull_requests", pulls)
    }

    private suspend fun listWorkflowRuns(context: Context, args: JSONObject): JSONObject {
        val (owner, repo) = ownerRepo(args)
        val result = GitHubApi.request(
            context, "GET",
            "/repos/$owner/$repo/actions/runs?per_page=${perPage(args)}",
        ) as? JSONObject ?: JSONObject()
        val runsArray = result.optJSONArray("workflow_runs") ?: JSONArray()
        val runs = JSONArray()
        for (i in 0 until runsArray.length()) {
            runsArray.optJSONObject(i)?.let { runs.put(GitHubApi.slimRun(it)) }
        }
        return JSONObject()
            .put("ok", true)
            .put("total_count", result.optInt("total_count"))
            .put("runs", runs)
    }

    private fun errorJson(code: String, message: String): String =
        JSONObject().put("ok", false).put("error", code).put("message", message).toString()
}
