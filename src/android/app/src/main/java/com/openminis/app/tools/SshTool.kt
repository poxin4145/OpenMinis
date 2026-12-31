package com.openminis.app.tools

import android.content.Context
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.offload.OffloadPermissionManager
import com.openminis.app.sandbox.PRootKernel
import com.openminis.app.ssh.SshClient
import com.openminis.app.ssh.SshCommandRisk
import com.openminis.app.ssh.SshServerStore
import com.openminis.app.ui.chat.ToolTitleReminder
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Direct SSH access to servers the user saved in Settings > SSH
 * Servers. Listing servers is ungated; running commands and SFTP
 * transfers ask for confirmation (OffloadPermissionManager
 * "ssh_execute", default Ask once per session), and commands
 * classified dangerous always prompt ("ssh_dangerous").
 * Credentials never reach the model: the tool resolves them from
 * encrypted storage by server name/id.
 */
object SshTool {
    const val NAME = "ssh"

    fun definition(): AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = "Operate the user's saved SSH servers directly (Settings > SSH Servers). " +
            "Actions: list_servers, execute (run a shell command on a server, returns " +
            "stdout/stderr/exit code), upload (local /var/minis file to the server via SFTP), " +
            "download (server file to a local /var/minis path via SFTP). Executing commands " +
            "and transfers ask the user for confirmation; dangerous commands (recursive " +
            "delete, shutdown, firewall/user changes, disk writes) always prompt. If no " +
            "server is saved, tell the user to add one in Settings > SSH Servers.",
        parameters = mapOf(
            "tool_title" to AgentToolParam("string", "A concise 5-10 word summary shown to the user (e.g. 'Check disk space on VPS', 'Upload backup to server'). Use the same language as the user."),
            "action" to AgentToolParam(
                "string",
                "list_servers: saved servers (names/targets only, no credentials). execute: needs server and command. upload/download: need server, local_path and remote_path.",
                enumValues = listOf("list_servers", "execute", "upload", "download"),
            ),
            "server" to AgentToolParam("string", "Saved server name (or id), as returned by list_servers."),
            "command" to AgentToolParam("string", "execute only: shell command to run on the server."),
            "timeout_seconds" to AgentToolParam("integer", "execute only: timeout in seconds (default 120, max 600)."),
            "local_path" to AgentToolParam("string", "upload/download: local Linux path, e.g. /var/minis/workspace/backup.tar.gz."),
            "remote_path" to AgentToolParam("string", "upload/download: exact file path on the server, e.g. /home/user/backup.tar.gz."),
        ),
        required = listOf("tool_title", "action"),
        propertyOrdering = listOf(
            "tool_title", "action", "server", "command", "timeout_seconds",
            "local_path", "remote_path",
        ),
    )

    suspend fun execute(argsJson: String, sessionId: String, context: Context): ToolExecutionResult {
        val args = runCatching { JSONObject(argsJson) }.getOrElse { JSONObject() }
        val toolTitle = ToolTitleReminder.titleOf(args) ?: NAME
        val action = args.optString("action").trim().lowercase()
        return try {
            val out = when (action) {
                "list_servers" -> listServers(context)
                "execute" -> executeCommand(args, sessionId, context, toolTitle)
                "upload" -> transfer(args, sessionId, context, toolTitle, upload = true)
                "download" -> transfer(args, sessionId, context, toolTitle, upload = false)
                else -> return ToolExecutionResult(
                    errorJson("bad_action", "Unknown action '$action'. Use list_servers, execute, upload, or download."),
                    false, toolTitle = toolTitle,
                )
            }
            ToolExecutionResult(out.toString(), true, toolTitle = toolTitle)
        } catch (e: PermissionDenied) {
            ToolExecutionResult(
                errorJson("permission_denied", e.message ?: "The user did not approve this SSH operation."),
                false, toolTitle = toolTitle,
            )
        } catch (e: SshClient.SshException) {
            ToolExecutionResult(errorJson("ssh_error", e.message ?: "SSH error"), false, toolTitle = toolTitle)
        } catch (e: IllegalArgumentException) {
            ToolExecutionResult(errorJson("bad_arguments", e.message ?: "Missing argument"), false, toolTitle = toolTitle)
        } catch (e: Exception) {
            ToolExecutionResult(
                errorJson("error", "SSH tool failed: ${e.message ?: e.javaClass.simpleName}"),
                false, toolTitle = toolTitle,
            )
        }
    }

    private class PermissionDenied(message: String) : Exception(message)

    private fun listServers(context: Context): JSONObject {
        val servers = JSONArray()
        for (profile in SshServerStore.list(context)) {
            servers.put(
                JSONObject()
                    .put("id", profile.id)
                    .put("name", profile.name)
                    .put("target", profile.displayTarget)
                    .put("auth", profile.authType.name.lowercase())
                    .put("host_key_recorded", profile.hostKeyFingerprint != null),
            )
        }
        return JSONObject().put("ok", true).put("servers", servers)
    }

    private fun resolveServer(args: JSONObject, context: Context) =
        SshServerStore.get(context, require(args, "server"))
            ?: throw SshClient.SshException(
                "No saved SSH server named '${args.optString("server")}'. " +
                    "Use list_servers, or ask the user to add one in Settings > SSH Servers.",
            )

    private suspend fun executeCommand(
        args: JSONObject,
        sessionId: String,
        context: Context,
        toolTitle: String,
    ): JSONObject {
        val profile = resolveServer(args, context)
        val command = require(args, "command")
        val assessment = SshCommandRisk.classify(command)
        if (assessment.risk == SshCommandRisk.Risk.DANGEROUS) {
            val decision = OffloadPermissionManager.checkPermissionDetailed(
                toolName = "ssh_dangerous",
                toolTitle = toolTitle,
                sessionId = sessionId,
                description = "Dangerous command on ${profile.name} (${profile.displayTarget})" +
                    " — ${assessment.reason}:\n$command",
                alwaysAsk = true,
            )
            if (!decision.allowed) {
                throw PermissionDenied(
                    "The user did not approve this dangerous SSH command. Do not retry it without asking.",
                )
            }
        } else {
            val decision = OffloadPermissionManager.checkPermissionDetailed(
                toolName = "ssh_execute",
                toolTitle = toolTitle,
                sessionId = sessionId,
                description = "Run on ${profile.name} (${profile.displayTarget}):\n$command",
            )
            if (!decision.allowed) {
                throw PermissionDenied(
                    "The user did not approve running SSH commands in this session. Do not retry without asking.",
                )
            }
        }
        val result = SshClient.execute(
            context, profile, command,
            timeoutSeconds = args.optInt("timeout_seconds", 120),
        )
        return JSONObject()
            .put("ok", !result.timedOut && result.exitCode == 0)
            .put("server", profile.name)
            .put("exit_code", result.exitCode)
            .put("timed_out", result.timedOut)
            .put("truncated", result.truncated)
            .put("stdout", result.stdout)
            .put("stderr", result.stderr)
    }

    private suspend fun transfer(
        args: JSONObject,
        sessionId: String,
        context: Context,
        toolTitle: String,
        upload: Boolean,
    ): JSONObject {
        val profile = resolveServer(args, context)
        val localPath = require(args, "local_path")
        val remotePath = require(args, "remote_path")
        val localFile: File = PRootKernel.resolveSessionHostPath(sessionId, localPath, context)
            ?: throw IllegalArgumentException("Cannot resolve local path: $localPath")

        val decision = OffloadPermissionManager.checkPermissionDetailed(
            toolName = "ssh_execute",
            toolTitle = toolTitle,
            sessionId = sessionId,
            description = if (upload) {
                "Upload $localPath to ${profile.name} (${profile.displayTarget}):$remotePath"
            } else {
                "Download ${profile.name} (${profile.displayTarget}):$remotePath to $localPath"
            },
        )
        if (!decision.allowed) {
            throw PermissionDenied("The user did not approve this SFTP transfer. Do not retry without asking.")
        }

        val bytes = if (upload) {
            SshClient.upload(context, profile, localFile, remotePath)
        } else {
            SshClient.download(context, profile, remotePath, localFile)
        }
        return JSONObject()
            .put("ok", true)
            .put("server", profile.name)
            .put("direction", if (upload) "upload" else "download")
            .put("local_path", localPath)
            .put("remote_path", remotePath)
            .put("bytes", bytes)
    }

    private fun require(args: JSONObject, field: String): String =
        args.optString(field).trim().takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("'$field' is required for this action.")

    private fun errorJson(code: String, message: String): String =
        JSONObject().put("ok", false).put("error", code).put("message", message).toString()
}
