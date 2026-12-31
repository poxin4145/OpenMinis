package com.openminis.app.github

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubApiTest {

    @Test
    fun `error message maps status codes to actionable hints`() {
        assertTrue(GitHubApi.errorMessage(401, "{}").contains("invalid or expired"))
        assertTrue(GitHubApi.errorMessage(403, "{}").contains("403"))
        assertTrue(GitHubApi.errorMessage(404, "{}").contains("404"))
        assertTrue(GitHubApi.errorMessage(422, "{}").contains("422"))
        assertTrue(GitHubApi.errorMessage(500, "{}").contains("server error"))
    }

    @Test
    fun `error message includes GitHub detail when present`() {
        val msg = GitHubApi.errorMessage(422, """{"message":"Reference already exists"}""")
        assertTrue(msg.contains("Reference already exists"))
    }

    @Test
    fun `parse body distinguishes objects arrays and empty`() {
        assertTrue(GitHubApi.parseBody("""{"a":1}""") is JSONObject)
        assertTrue(GitHubApi.parseBody("""[1,2]""") is JSONArray)
        assertTrue(GitHubApi.parseBody("") is JSONObject)
        assertEquals("hello", (GitHubApi.parseBody("hello") as JSONObject).optString("raw"))
    }

    @Test
    fun `file path encodes segments but keeps separators`() {
        assertEquals("src/main%20dir/A%2BB.kt", GitHubApi.filePath("/src/main dir/A+B.kt"))
        assertEquals("README.md", GitHubApi.filePath("README.md"))
    }

    @Test
    fun `base64 round trip keeps unicode`() {
        val text = "你好 GitHub\nline2"
        assertEquals(text, GitHubApi.base64Decode(GitHubApi.base64Encode(text)))
        // GitHub wraps content base64 with newlines; decoder must cope.
        val wrapped = GitHubApi.base64Encode(text).chunked(4).joinToString("\n")
        assertEquals(text, GitHubApi.base64Decode(wrapped))
    }

    @Test
    fun `slim repo keeps only model relevant fields`() {
        val repo = JSONObject(
            """{"full_name":"a/b","private":true,"fork":false,"default_branch":"main",""" +
                """"description":"d","language":"Kotlin","updated_at":"2026-01-01",""" +
                """"html_url":"https://github.com/a/b","size":12345,"owner":{"login":"a"}}""",
        )
        val slim = GitHubApi.slimRepo(repo)
        assertEquals("a/b", slim.optString("full_name"))
        assertTrue(slim.optBoolean("private"))
        assertFalse(slim.has("size"))
        assertFalse(slim.has("owner"))
    }

    @Test
    fun `slim issue marks pull requests`() {
        val issue = JSONObject(
            """{"number":7,"title":"t","state":"open","user":{"login":"x"},""" +
                """"pull_request":{"url":"u"},"html_url":"h"}""",
        )
        assertTrue(GitHubApi.slimIssue(issue).optBoolean("is_pull_request"))
        val plain = JSONObject("""{"number":8,"title":"t","state":"open","user":{"login":"x"}}""")
        assertFalse(GitHubApi.slimIssue(plain).has("is_pull_request"))
    }

    @Test
    fun `slim run keeps status and conclusion`() {
        val run = JSONObject(
            """{"id":42,"name":"Android","status":"completed","conclusion":"success",""" +
                """"head_branch":"android-only","event":"push","html_url":"h"}""",
        )
        val slim = GitHubApi.slimRun(run)
        assertEquals(42L, slim.optLong("id"))
        assertEquals("success", slim.optString("conclusion"))
        assertEquals("android-only", slim.optString("branch"))
    }
}
