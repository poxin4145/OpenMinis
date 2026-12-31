package com.openminis.app.github

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class GitHubOAuthTest {

    @Test
    fun `parse device code response`() {
        val device = GitHubOAuth.parseDeviceCode(
            JSONObject(
                """{"device_code":"dc","user_code":"WDJB-MJHT",""" +
                    """"verification_uri":"https://github.com/login/device",""" +
                    """"expires_in":900,"interval":5}""",
            ),
        )
        assertEquals("dc", device.deviceCode)
        assertEquals("WDJB-MJHT", device.userCode)
        assertEquals("https://github.com/login/device", device.verificationUri)
        assertEquals(900L, device.expiresInSeconds)
        assertEquals(5L, device.intervalSeconds)
    }

    @Test
    fun `device code error mentions device flow for bad client`() {
        try {
            GitHubOAuth.parseDeviceCode(JSONObject("""{"error":"unauthorized_client"}"""))
            fail("expected OAuthException")
        } catch (e: GitHubOAuth.OAuthException) {
            assertTrue(e.message!!.contains("Device Flow"))
        }
    }

    @Test
    fun `parse token responses`() {
        assertEquals(
            GitHubOAuth.PollResult.Success("gho_x"),
            GitHubOAuth.parseTokenResponse(JSONObject("""{"access_token":"gho_x"}""")),
        )
        assertEquals(
            GitHubOAuth.PollResult.Pending,
            GitHubOAuth.parseTokenResponse(JSONObject("""{"error":"authorization_pending"}""")),
        )
        assertEquals(
            GitHubOAuth.PollResult.SlowDown,
            GitHubOAuth.parseTokenResponse(JSONObject("""{"error":"slow_down"}""")),
        )
        val expired = GitHubOAuth.parseTokenResponse(JSONObject("""{"error":"expired_token"}"""))
        assertTrue(expired is GitHubOAuth.PollResult.Failed)
        val denied = GitHubOAuth.parseTokenResponse(JSONObject("""{"error":"access_denied"}"""))
        assertTrue(denied is GitHubOAuth.PollResult.Failed)
    }
}
