package com.openminis.app.ssh

import android.content.Context
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.UIKeyboardInteractive
import com.jcraft.jsch.UserInfo
import com.openminis.app.logging.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.InputStream

/**
 * SSH/SFTP client over JSch (com.github.mwiede:jsch).
 *
 * Host keys are verified TOFU-style: the first connection records the
 * server's SHA256 fingerprint in the profile; a later mismatch aborts
 * the connection. StrictHostKeyChecking is never disabled.
 * Credentials come from [SshServerStore]'s encrypted prefs and are
 * never logged.
 */
object SshClient {
    private const val TAG = "SshClient"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val MAX_OUTPUT_CHARS = 30_000

    /** Send an SSH keepalive every 30 s so idle NAT/firewall mappings and
     *  server ClientAlive timeouts do not drop long, quiet commands. */
    private const val SERVER_ALIVE_INTERVAL_MS = 30_000

    /** Give up after this many unanswered keepalives (~90 s of silence). */
    private const val SERVER_ALIVE_COUNT_MAX = 3

    /** Connection attempts before giving up (command not sent yet). */
    private const val CONNECT_ATTEMPTS = 3

    class SshException(
        message: String,
        /** False for failures retrying cannot fix: missing/bad credentials,
         *  auth rejection, host-key mismatch. */
        val retryable: Boolean = true,
    ) : Exception(message)

    data class ExecResult(
        val stdout: String,
        val stderr: String,
        val exitCode: Int,
        val truncated: Boolean,
        val timedOut: Boolean,
    )

    /** Connect and disconnect; returns the host key fingerprint seen. */
    suspend fun testConnection(context: Context, profile: SshServerProfile): String =
        withContext(Dispatchers.IO) {
            val session = connectWithRetry(context, profile)
            try {
                SshServerStore.get(context, profile.id)?.hostKeyFingerprint
                    ?: profile.hostKeyFingerprint
                    ?: ""
            } finally {
                session.disconnect()
            }
        }

    suspend fun execute(
        context: Context,
        profile: SshServerProfile,
        command: String,
        timeoutSeconds: Int = 120,
    ): ExecResult = withContext(Dispatchers.IO) {
        val session = connectWithRetry(context, profile)
        try {
            val channel = session.openChannel("exec") as ChannelExec
            channel.setCommand(command)
            channel.inputStream = null
            val stdoutStream = channel.inputStream
            val stderrStream = channel.errStream
            channel.connect(CONNECT_TIMEOUT_MS)
            val result = coroutineScope {
                val stdout = async(Dispatchers.IO) { readCapped(stdoutStream) }
                val stderr = async(Dispatchers.IO) { readCapped(stderrStream) }
                val finished = withTimeoutOrNull(timeoutSeconds.coerceIn(1, 600) * 1000L) {
                    while (!channel.isClosed) {
                        kotlinx.coroutines.delay(100)
                    }
                    true
                }
                if (finished == null) {
                    channel.disconnect()
                }
                val (out, outTruncated) = stdout.await()
                val (err, errTruncated) = stderr.await()
                ExecResult(
                    stdout = out,
                    stderr = err,
                    exitCode = if (finished == null) -1 else channel.exitStatus,
                    truncated = outTruncated || errTruncated,
                    timedOut = finished == null,
                )
            }
            channel.disconnect()
            AppLogger.info(
                TAG,
                "exec on ${profile.name} exit=${result.exitCode} timedOut=${result.timedOut}",
            )
            result
        } catch (e: SshException) {
            throw e
        } catch (e: Exception) {
            throw SshException("SSH command failed on ${profile.name}: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            session.disconnect()
        }
    }

    /** Upload a local file to an exact remote file path; returns bytes sent. */
    suspend fun upload(
        context: Context,
        profile: SshServerProfile,
        localFile: File,
        remotePath: String,
    ): Long = withContext(Dispatchers.IO) {
        if (!localFile.isFile) throw SshException("Local file not found: ${localFile.name}")
        withSftp(context, profile) { sftp ->
            localFile.inputStream().use { input ->
                sftp.put(input, remotePath)
            }
            localFile.length()
        }
    }

    /** Download an exact remote file path to a local file; returns bytes received. */
    suspend fun download(
        context: Context,
        profile: SshServerProfile,
        remotePath: String,
        localFile: File,
    ): Long = withContext(Dispatchers.IO) {
        localFile.parentFile?.mkdirs()
        withSftp(context, profile) { sftp ->
            sftp.get(remotePath).use { input ->
                localFile.outputStream().use { output -> input.copyTo(output) }
            }
            localFile.length()
        }
    }

    private suspend fun <T> withSftp(
        context: Context,
        profile: SshServerProfile,
        block: (ChannelSftp) -> T,
    ): T {
        val session = connectWithRetry(context, profile)
        try {
            val channel = session.openChannel("sftp") as ChannelSftp
            channel.connect(CONNECT_TIMEOUT_MS)
            try {
                return block(channel)
            } finally {
                channel.disconnect()
            }
        } catch (e: SshException) {
            throw e
        } catch (e: Exception) {
            throw SshException("SFTP failed on ${profile.name}: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            session.disconnect()
        }
    }

    /**
     * Connect, retrying transient network failures with backoff
     * (1 s, then 2 s). Only the connection phase is retried: no command
     * or file transfer has started yet, so nothing can run twice.
     * A command that disconnects mid-execution is NOT re-run, because
     * how far it got on the server is unknown.
     */
    private fun connectWithRetry(context: Context, profile: SshServerProfile): Session {
        var lastError: SshException? = null
        for (attempt in 1..CONNECT_ATTEMPTS) {
            try {
                return connect(context, profile)
            } catch (e: SshException) {
                if (!e.retryable || attempt == CONNECT_ATTEMPTS) throw e
                lastError = e
                AppLogger.info(
                    TAG,
                    "connect to ${profile.name} failed (attempt $attempt/$CONNECT_ATTEMPTS), retrying: ${e.message}",
                )
                Thread.sleep(1000L shl (attempt - 1))
            }
        }
        throw lastError ?: SshException("Could not connect to ${profile.name}")
    }

    /**
     * BouncyCastle classes JSch's bc.* implementations need on Android
     * for ssh-ed25519 host keys, curve25519 kex and chacha20-poly1305.
     * JSch checks algorithm availability by instantiating its bc.*
     * classes; if BouncyCastle were missing/shrunk away it would
     * silently drop ssh-ed25519 from the proposal and Ed25519-only
     * servers would fail negotiation. We deliberately do NOT register
     * BouncyCastle as a JCA provider: JSch uses its lightweight API
     * directly, and Android already ships a stripped provider named
     * "BC" whose replacement would change app-wide crypto defaults.
     * This check only logs, so a packaging regression is diagnosable
     * from the app log instead of a bare negotiation failure.
     */
    internal val requiredCryptoClasses = listOf(
        "org.bouncycastle.crypto.signers.Ed25519Signer",
        "org.bouncycastle.crypto.params.X25519PrivateKeyParameters",
        "org.bouncycastle.crypto.engines.ChaChaEngine",
        "org.bouncycastle.crypto.macs.Poly1305",
    )

    @Volatile
    private var cryptoChecked = false

    internal fun ensureCryptoAlgorithms() {
        if (cryptoChecked) return
        cryptoChecked = true
        val missing = requiredCryptoClasses.filter { name ->
            runCatching { Class.forName(name) }.isFailure
        }
        if (missing.isEmpty()) {
            AppLogger.info(TAG, "BouncyCastle SSH algorithms available (ed25519/curve25519/chacha20)")
        } else {
            AppLogger.info(
                TAG,
                "WARNING: BouncyCastle classes missing $missing; " +
                    "ssh-ed25519 host keys will fail negotiation",
            )
        }
    }

    private fun connect(context: Context, profile: SshServerProfile): Session {
        ensureCryptoAlgorithms()
        val jsch = JSch()
        when (profile.authType) {
            SshAuthType.PASSWORD -> {
                if (SshServerStore.password(context, profile.id) == null) {
                    throw SshException(
                        "No password saved for server '${profile.name}'. " +
                            "Ask the user to add it in Settings > SSH Servers.",
                        retryable = false,
                    )
                }
            }
            SshAuthType.PRIVATE_KEY -> {
                val key = SshServerStore.privateKey(context, profile.id)
                    ?: throw SshException(
                        "No private key saved for server '${profile.name}'. " +
                            "Ask the user to add it in Settings > SSH Servers.",
                        retryable = false,
                    )
                try {
                    jsch.addIdentity(
                        profile.name,
                        key.toByteArray(Charsets.UTF_8),
                        null,
                        SshServerStore.passphrase(context, profile.id)
                            ?.toByteArray(Charsets.UTF_8),
                    )
                } catch (e: JSchException) {
                    throw SshException(
                        "The saved private key for '${profile.name}' could not be loaded " +
                            "(${e.message}). RSA/ECDSA keys work everywhere; Ed25519 needs a " +
                            "recent Android version.",
                        retryable = false,
                    )
                }
            }
        }

        var presentedFingerprint: String? = null
        var mismatch = false
        // [T-android-ssh-hostkey-nullable] JSch calls getHostKey(host, null)
        // to ask for any key type, and remove(host, null) similarly. The
        // interface is plain Java (platform types), so declaring the
        // parameters non-null made Kotlin insert a null check that crashed
        // "Test connection" with "Parameter specified as non-null is null:
        // getHostKey, parameter type". All parameters are nullable here.
        jsch.setHostKeyRepository(object : HostKeyRepository {
            override fun check(host: String?, key: ByteArray?): Int {
                if (key == null) return HostKeyRepository.NOT_INCLUDED
                val fingerprint = SshHostKey.fingerprint(key)
                presentedFingerprint = fingerprint
                return when (SshHostKey.decide(profile.hostKeyFingerprint, fingerprint)) {
                    SshHostKey.Decision.TRUST_NEW -> {
                        SshServerStore.setHostKeyFingerprint(context, profile.id, fingerprint)
                        AppLogger.info(TAG, "recorded host key for ${profile.name}: $fingerprint")
                        HostKeyRepository.OK
                    }
                    SshHostKey.Decision.MATCH -> HostKeyRepository.OK
                    SshHostKey.Decision.MISMATCH -> {
                        mismatch = true
                        HostKeyRepository.CHANGED
                    }
                }
            }

            override fun add(hostkey: HostKey?, ui: UserInfo?) = Unit
            override fun remove(host: String?, type: String?) = Unit
            override fun remove(host: String?, type: String?, key: ByteArray?) = Unit
            override fun getKnownHostsRepositoryID(): String = "openminis-ssh"
            override fun getHostKey(): Array<HostKey> = emptyArray()
            // Only the fingerprint is persisted (TOFU in check() above), not
            // the key bytes, so there is no HostKey to hand back for any
            // host/type — including type == null (any type). check() remains
            // the authoritative trust decision.
            override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
        })

        val session = jsch.getSession(profile.username, profile.host, profile.port)
        if (profile.authType == SshAuthType.PASSWORD) {
            val password = SshServerStore.password(context, profile.id)
            session.setPassword(password)
            // Some gateways (e.g. Freestyle's SSH proxy) ask for the
            // credential via keyboard-interactive instead of the plain
            // password method; answer a single prompt with the saved
            // password so those servers connect too.
            session.setUserInfo(PasswordUserInfo(password))
        }
        session.setConfig("StrictHostKeyChecking", "yes")
        session.setConfig("PreferredAuthentications", "publickey,password,keyboard-interactive")
        session.setConfig("TCPKeepAlive", "yes")
        session.setServerAliveInterval(SERVER_ALIVE_INTERVAL_MS)
        session.setServerAliveCountMax(SERVER_ALIVE_COUNT_MAX)
        try {
            session.connect(CONNECT_TIMEOUT_MS)
        } catch (e: JSchException) {
            if (mismatch) {
                throw SshException(
                    "Host key for ${profile.name} (${profile.host}) has CHANGED. " +
                        "Saved: ${profile.hostKeyFingerprint}. Presented: $presentedFingerprint. " +
                        "Refusing to connect. If the server was rebuilt, the user must clear " +
                        "the saved fingerprint in Settings > SSH Servers after verifying it.",
                    retryable = false,
                )
            }
            // Auth rejection will not fix itself and repeated attempts can
            // trip server lockouts, so it is never retried.
            val authFailed = e.message?.contains("Auth fail", ignoreCase = true) == true
            throw SshException(
                "Could not connect to ${profile.name} (${profile.displayTarget}): ${e.message}",
                retryable = !authFailed,
            )
        }
        return session
    }

    /**
     * Answers for a keyboard-interactive challenge: only a single
     * prompt is answered, with the saved password (the shape password
     * gateways use). Multi-prompt challenges (2FA etc.) are refused
     * rather than guessed at. Pure, unit-tested.
     */
    internal fun keyboardInteractiveAnswers(password: String?, promptCount: Int): Array<String>? =
        if (password.isNullOrEmpty() || promptCount != 1) null else arrayOf(password)

    /**
     * Non-interactive [UserInfo]: supplies the saved password to the
     * password and keyboard-interactive methods. Host-key trust is
     * decided by the repository above, so yes/no prompts (which JSch
     * would use for unknown host keys) are always refused here.
     */
    private class PasswordUserInfo(private val password: String?) : UserInfo, UIKeyboardInteractive {
        override fun getPassword(): String? = password
        override fun promptPassword(message: String?): Boolean = !password.isNullOrEmpty()
        override fun getPassphrase(): String? = null
        override fun promptPassphrase(message: String?): Boolean = false
        override fun promptYesNo(message: String?): Boolean = false
        override fun showMessage(message: String?) = Unit
        override fun promptKeyboardInteractive(
            destination: String?,
            name: String?,
            instruction: String?,
            prompt: Array<String>?,
            echo: BooleanArray?,
        ): Array<String>? = keyboardInteractiveAnswers(password, prompt?.size ?: 0)
    }

    /** Read a stream fully (so the channel never blocks) but keep only a cap. */
    private fun readCapped(stream: InputStream): Pair<String, Boolean> {
        val buffer = ByteArray(8192)
        val kept = StringBuilder()
        var truncated = false
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            if (kept.length < MAX_OUTPUT_CHARS) {
                val chunk = String(buffer, 0, read, Charsets.UTF_8)
                val room = MAX_OUTPUT_CHARS - kept.length
                if (chunk.length > room) {
                    kept.append(chunk.substring(0, room))
                    truncated = true
                } else {
                    kept.append(chunk)
                }
            } else {
                truncated = true
            }
        }
        return kept.toString() to truncated
    }
}
