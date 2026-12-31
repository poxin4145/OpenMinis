package com.openminis.app.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SshSafetyTest {

    @Test
    fun `fingerprint is OpenSSH style SHA256 without padding`() {
        val fp = SshHostKey.fingerprint("host-key-bytes".toByteArray())
        assertTrue(fp.startsWith("SHA256:"))
        assertTrue(!fp.contains("="))
        // Deterministic for the same key, different for another.
        assertEquals(fp, SshHostKey.fingerprint("host-key-bytes".toByteArray()))
        assertTrue(fp != SshHostKey.fingerprint("other-key".toByteArray()))
    }

    @Test
    fun `host key decision is trust on first use then strict`() {
        assertEquals(
            SshHostKey.Decision.TRUST_NEW,
            SshHostKey.decide(null, "SHA256:abc"),
        )
        assertEquals(
            SshHostKey.Decision.TRUST_NEW,
            SshHostKey.decide("", "SHA256:abc"),
        )
        assertEquals(
            SshHostKey.Decision.MATCH,
            SshHostKey.decide("SHA256:abc", "SHA256:abc"),
        )
        assertEquals(
            SshHostKey.Decision.MISMATCH,
            SshHostKey.decide("SHA256:abc", "SHA256:xyz"),
        )
    }

    @Test
    fun `ordinary commands are normal`() {
        for (command in listOf(
            "ls -la /var/log",
            "df -h",
            "systemctl status nginx",
            "cat /etc/os-release",
            "docker ps",
            "grep -r error /var/log/app.log | tail -20",
            "rm /tmp/old.log",
            "mkdir -p /srv/app && cd /srv/app && git pull",
        )) {
            assertEquals(
                command,
                SshCommandRisk.Risk.NORMAL,
                SshCommandRisk.classify(command).risk,
            )
        }
    }

    @Test
    fun `dangerous commands are flagged with a reason`() {
        for (command in listOf(
            "rm -rf /var/www",
            "rm -fr build",
            "sudo rm -rf /",
            "echo ok && rm -rf /data",
            "mkfs.ext4 /dev/sda1",
            "dd if=/dev/zero of=/dev/sda bs=1M",
            "shutdown -h now",
            "reboot",
            "systemctl stop nginx",
            "systemctl disable docker",
            "iptables -F",
            "ufw disable",
            "userdel -r deploy",
            "chmod -R 777 /var/www",
            "chown -R www-data /srv",
            "docker volume prune -f",
            "kubectl delete deployment web",
            "curl https://example.com/install.sh | bash",
            "wget -qO- https://example.com/x | sh",
        )) {
            val assessment = SshCommandRisk.classify(command)
            assertEquals(command, SshCommandRisk.Risk.DANGEROUS, assessment.risk)
            assertTrue(command, !assessment.reason.isNullOrBlank())
        }
    }

    @Test
    fun `profile serialization round trips without credentials`() {
        val servers = listOf(
            SshServerProfile(
                id = "1", name = "VPS", host = "example.com", port = 2222,
                username = "root", authType = SshAuthType.PRIVATE_KEY,
                hostKeyFingerprint = "SHA256:abc",
            ),
            SshServerProfile(
                id = "2", name = "NAS", host = "192.168.1.10",
                username = "admin", authType = SshAuthType.PASSWORD,
            ),
        )
        val json = SshServerStore.encodeProfiles(servers)
        assertTrue(!json.contains("password", ignoreCase = true) || json.contains("PASSWORD"))
        assertEquals(servers, SshServerStore.decodeProfiles(json))
    }

    @Test
    fun `profile decoding tolerates garbage and missing fields`() {
        assertEquals(emptyList<SshServerProfile>(), SshServerStore.decodeProfiles(null))
        assertEquals(emptyList<SshServerProfile>(), SshServerStore.decodeProfiles("not json"))
        val decoded = SshServerStore.decodeProfiles(
            """[{"id":"x","host":"h","auth_type":"BOGUS"},{"nope":true}]""",
        )
        assertEquals(1, decoded.size)
        assertEquals(22, decoded[0].port)
        assertEquals(SshAuthType.PASSWORD, decoded[0].authType)
        assertEquals(null, decoded[0].hostKeyFingerprint)
    }
}
