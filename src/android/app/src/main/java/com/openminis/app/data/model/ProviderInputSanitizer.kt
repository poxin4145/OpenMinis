package com.openminis.app.data.model

/**
 * [T-android-provider-input-sanitize] Users often paste a whole config block
 * ("address / key / model name" lines copied from a gateway page) into the
 * API-key or base-URL field. The single-line field showed only the first
 * line, so the extra text was invisible until refresh failed with e.g.
 * `Invalid URL port: "poxin-free\n模型名称:..."`.
 *
 * The fields now display multiline (everything typed is visible), and saving
 * keeps only the effective value:
 * - API key: the first whitespace-delimited token. Real keys/tokens never
 *   contain whitespace, so this is a no-op for a correctly pasted key.
 * - Base URL: the first http(s) URL found in the text (trailing CJK/ASCII
 *   punctuation stripped); without a scheme, the first token.
 */
object ProviderInputSanitizer {

    fun sanitizeApiKey(raw: String): String =
        raw.trim().split(Regex("\\s+")).firstOrNull().orEmpty()

    fun sanitizeBaseUrl(raw: String): String {
        val text = raw.trim()
        if (text.isEmpty()) return ""
        val url = Regex("https?://\\S+", RegexOption.IGNORE_CASE).find(text)?.value
            ?: text.split(Regex("\\s+")).first()
        return url.trimEnd(',', '，', '。', ';', '；', ')', '）', ']', '】', '"', '\'', '>')
            .trimEnd('/')
    }
}
