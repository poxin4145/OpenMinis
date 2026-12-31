package com.openminis.app.ssh

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FreestyleConnectTest {

    @Test
    fun `parses a bare vm id`() {
        assertEquals(
            "vm-0123456789abcdef0123456789abcdef",
            FreestyleConnect.parseVmSelector("  vm-0123456789abcdef0123456789abcdef  "),
        )
    }

    @Test
    fun `parses the whole npx vm ssh command`() {
        assertEquals(
            "vm-0123456789abcdef0123456789abcdef",
            FreestyleConnect.parseVmSelector(
                "npx freestyle@latest vm ssh vm-0123456789abcdef0123456789abcdef " +
                    "--team acct-0123456789abcdef0123456789abcdef",
            ),
        )
    }

    @Test
    fun `parses a slug from the vm ssh command`() {
        assertEquals(
            "development",
            FreestyleConnect.parseVmSelector("freestyle vm ssh development --real-ssh"),
        )
    }

    @Test
    fun `parses an ssh gateway line and drops user and token`() {
        assertEquals(
            "vm-0123456789abcdef0123456789abcdef",
            FreestyleConnect.parseVmSelector(
                "ssh vm-0123456789abcdef0123456789abcdef+root:sometoken@beta-ssh.freestyle.sh",
            ),
        )
    }

    @Test
    fun `rejects input without a vm`() {
        assertNull(FreestyleConnect.parseVmSelector(""))
        assertNull(FreestyleConnect.parseVmSelector("npx freestyle@latest vm ssh"))
    }

    @Test
    fun `sanitizes a pasted api key`() {
        assertEquals("fskey123", FreestyleConnect.sanitizeApiKey("  fskey123  "))
        assertEquals(
            "fskey123",
            FreestyleConnect.sanitizeApiKey("export FREESTYLE_API_KEY=fskey123"),
        )
        assertEquals(
            "fskey123",
            FreestyleConnect.sanitizeApiKey("FREESTYLE_API_KEY=\"fskey123\"\nOTHER=1"),
        )
        assertEquals("fskey123", FreestyleConnect.sanitizeApiKey("API key: fskey123"))
        assertEquals("", FreestyleConnect.sanitizeApiKey("   "))
    }

    @Test
    fun `builds ssh username and default name`() {
        assertEquals("vm-abc", FreestyleConnect.sshUsername("vm-abc", null))
        assertEquals("vm-abc", FreestyleConnect.sshUsername("vm-abc", "  "))
        assertEquals("vm-abc+root", FreestyleConnect.sshUsername("vm-abc", "root"))
        assertEquals(
            "Freestyle 89abcd",
            FreestyleConnect.defaultName("vm-0123456789abcdef0123456789abcd"),
        )
    }

    @Test
    fun `grant body carries allowed linux users only when set`() {
        val unrestricted = FreestyleConnect.grantBody("vm-abc", null)
        assertEquals("vm-abc", unrestricted.getString("vmId"))
        assertTrue(!unrestricted.has("allowedLinuxUsers"))

        val restricted = FreestyleConnect.grantBody("vm-abc", "developer")
        assertEquals("vm-abc", restricted.getString("vmId"))
        assertEquals(
            "developer",
            restricted.getJSONArray("allowedLinuxUsers").getString(0),
        )
    }

    @Test
    fun `parses api responses`() {
        assertEquals(
            "vm-abc",
            FreestyleConnect.parseVmId(JSONObject("""{"id":"vm-abc","state":"running"}""")),
        )
        assertNull(FreestyleConnect.parseVmId(JSONObject("""{"state":"running"}""")))
        assertEquals(
            "idn-1",
            FreestyleConnect.parseIdentityId(JSONObject("""{"id":"idn-1","managed":false}""")),
        )
        assertEquals(
            "tok-1",
            FreestyleConnect.parseToken(
                JSONObject("""{"id":"t1","token":"tok-1","expiresAt":null}"""),
            ),
        )
        assertNull(FreestyleConnect.parseToken(JSONObject("""{"id":"t1"}""")))
    }

    @Test
    fun `error detail explains and quotes the server`() {
        val detail = FreestyleConnect.errorDetail(
            404,
            """{"code":"NOT_FOUND","message":"vm not found"}""",
        )
        assertTrue(detail.contains("404"))
        assertTrue(detail.contains("vm not found"))
        assertTrue(
            FreestyleConnect.errorDetail(401, "not json").contains("API key"),
        )
    }

    @Test
    fun `poll url only follows the api host`() {
        assertEquals(
            "https://api.freestyle.sh/v5/background-requests/req-1",
            FreestyleConnect.resolvePollUrl("""{"requestId":"req-1"}""", null),
        )
        assertEquals(
            "https://api.freestyle.sh/v5/background-requests/req-2",
            FreestyleConnect.resolvePollUrl("""{"resultUrl":"/v5/background-requests/req-2"}""", null),
        )
        assertEquals(
            "https://api.freestyle.sh/v5/background-requests/req-3",
            FreestyleConnect.resolvePollUrl(
                """{"resultUrl":"https://api.freestyle.sh/v5/background-requests/req-3"}""",
                null,
            ),
        )
        assertNull(
            FreestyleConnect.resolvePollUrl(
                """{"resultUrl":"https://evil.example/steal"}""",
                null,
            ),
        )
        assertNull(FreestyleConnect.resolvePollUrl("{}", null))
    }

    @Test
    fun `finds existing profile by host and username for update`() {
        val existing = SshServerProfile(
            id = "p1", name = "Old", host = "beta-ssh.freestyle.sh",
            port = 22, username = "vm-abc+root",
        )
        val otherUser = existing.copy(id = "p2", username = "vm-abc")
        val otherHost = existing.copy(id = "p3", host = "example.com")
        val profiles = listOf(otherUser, otherHost, existing)
        assertEquals(
            "p1",
            FreestyleConnect.findExisting(profiles, "beta-ssh.freestyle.sh", "vm-abc+root")?.id,
        )
        assertNull(
            FreestyleConnect.findExisting(profiles, "beta-ssh.freestyle.sh", "vm-xyz"),
        )
    }

    @Test
    fun `keyboard interactive answers a single prompt with the password`() {
        val answers = SshClient.keyboardInteractiveAnswers("secret", 1)
        assertEquals(listOf("secret"), answers?.toList())
        assertNull(SshClient.keyboardInteractiveAnswers("secret", 2))
        assertNull(SshClient.keyboardInteractiveAnswers("secret", 0))
        assertNull(SshClient.keyboardInteractiveAnswers(null, 1))
        assertNull(SshClient.keyboardInteractiveAnswers("", 1))
    }
}
