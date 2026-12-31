package com.openminis.app.ssh

import java.security.MessageDigest
import java.util.Base64

/**
 * Pure safety logic for SSH: host key fingerprinting (TOFU) and
 * dangerous-command classification. No Android dependencies so both
 * are unit-tested directly.
 */
object SshHostKey {
    /** OpenSSH-style fingerprint: `SHA256:<base64 without padding>`. */
    fun fingerprint(keyBytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(keyBytes)
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
    }

    enum class Decision { TRUST_NEW, MATCH, MISMATCH }

    /**
     * What to do with a presented host key: trust-and-record on first
     * sight, accept a match, refuse a change (possible MITM or a
     * rebuilt server — the user must clear the saved fingerprint in
     * Settings after verifying out of band).
     */
    fun decide(storedFingerprint: String?, presentedFingerprint: String): Decision = when {
        storedFingerprint.isNullOrBlank() -> Decision.TRUST_NEW
        storedFingerprint == presentedFingerprint -> Decision.MATCH
        else -> Decision.MISMATCH
    }
}

/**
 * Classifies a shell command the agent wants to run on a saved server.
 * DANGEROUS commands always prompt the user, even after they allowed
 * SSH for the session. This is a safety net, not a sandbox: it errs
 * toward prompting.
 */
object SshCommandRisk {
    enum class Risk { NORMAL, DANGEROUS }

    data class Assessment(val risk: Risk, val reason: String? = null)

    private val DANGEROUS_PATTERNS: List<Pair<Regex, String>> = listOf(
        Regex("""\brm\s+(-[a-zA-Z]*[rf][a-zA-Z]*\s+|--recursive|--force)""") to
            "recursive/forced delete (rm)",
        Regex("""\b(mkfs(\.\w+)?|wipefs|shred|fdisk|parted|sgdisk)\b""") to
            "disk formatting/partitioning",
        Regex("""\bdd\s+[^|;&]*\bof=/dev/""") to "raw disk write (dd)",
        Regex(""">\s*/dev/(sd|nvme|vd|hd|mmcblk)""") to "raw disk write (redirect)",
        Regex("""\b(shutdown|reboot|poweroff|halt)\b""") to "shutdown/reboot",
        Regex("""\binit\s+[06]\b""") to "shutdown/reboot (init)",
        Regex("""\bsystemctl\s+(reboot|poweroff|halt|kexec)\b""") to "shutdown/reboot (systemctl)",
        Regex("""\b(iptables|ip6tables|nft)\b[^|;&]*\s(-F|--flush|-P|--policy|-D|--delete|-I|-A)\b""") to
            "firewall change",
        Regex("""\b(ufw|firewall-cmd)\b[^|;&]*\b(disable|stop|reset|remove|delete)\b""") to
            "firewall change",
        Regex("""\bip\s+link\s+set\s+\S+\s+down\b""") to "network interface down",
        Regex("""\b(useradd|userdel|usermod|groupadd|groupdel|passwd|visudo)\b""") to
            "user/permission change",
        Regex("""\bchmod\s+(-[a-zA-Z]*R[a-zA-Z]*\s+|--recursive)""") to
            "recursive permission change (chmod)",
        Regex("""\bchown\s+(-[a-zA-Z]*R[a-zA-Z]*\s+|--recursive)""") to
            "recursive ownership change (chown)",
        Regex("""\bsystemctl\s+(stop|disable|mask)\b""") to "stopping/disabling a service",
        Regex("""\bservice\s+\S+\s+stop\b""") to "stopping a service",
        Regex("""\bkill\s+(-9|-KILL|-s\s+KILL)\s+1\b""") to "killing init",
        Regex("""\bdocker\s+(rm|rmi|volume\s+rm|system\s+prune|volume\s+prune)\b""") to
            "docker removal/prune",
        Regex("""\bkubectl\s+delete\b""") to "kubectl delete",
        Regex("""\b(curl|wget)\b[^|;&]*\|\s*(sudo\s+)?(sh|bash|zsh|python3?)\b""") to
            "pipe download into a shell",
        Regex(""":\s*\(\s*\)\s*\{""") to "fork bomb",
        Regex("""\btruncate\s+-s\s*0\b""") to "truncating a file to zero",
        Regex(""">\s*/etc/(passwd|shadow|sudoers)\b""") to "overwriting account files",
    )

    fun classify(command: String): Assessment {
        // Check each segment of a compound command, so
        // `echo ok && rm -rf /` is caught as well as a bare `rm -rf /`.
        val segments = command.split(Regex("""&&|\|\||;|\n"""))
        for (segment in segments) {
            val normalized = segment.trim()
                .removePrefix("sudo ")
                .trim()
            for ((pattern, reason) in DANGEROUS_PATTERNS) {
                if (pattern.containsMatchIn(normalized)) {
                    return Assessment(Risk.DANGEROUS, reason)
                }
            }
        }
        return Assessment(Risk.NORMAL)
    }
}
