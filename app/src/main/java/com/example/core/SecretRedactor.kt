package com.example.core

/**
 * Scrubs API keys, tokens, and credential patterns from error strings, logs, and crash traces.
 */
object SecretRedactor {
    private val GOOGLE_KEY_PATTERN = Regex("AIza[0-9A-Za-z_\\-]{20,}")
    private val OPENAI_KEY_PATTERN = Regex("sk-[0-9A-Za-z_\\-]{20,}")
    private val QUERY_KEY_PATTERN = Regex("([?&](?:key|api_key|apikey|token|access_token)=)[^&\\s\"')]+", RegexOption.IGNORE_CASE)
    private val HEADER_KEY_PATTERN = Regex("((?:authorization|x-goog-api-key|x-api-key)\\s*[:=]\\s*)(?:Bearer\\s+)?[^\\s,\"')]+", RegexOption.IGNORE_CASE)

    fun sanitize(text: String?, vararg explicitSecrets: String): String {
        if (text.isNullOrEmpty()) return ""
        var cleaned: String = text
        for (secret in explicitSecrets) {
            val trimmed = secret.trim()
            if (trimmed.length >= 6) {
                cleaned = cleaned.replace(trimmed, "[REDACTED]")
            }
        }
        cleaned = GOOGLE_KEY_PATTERN.replace(cleaned, "[REDACTED_KEY]")
        cleaned = OPENAI_KEY_PATTERN.replace(cleaned, "[REDACTED_KEY]")
        cleaned = QUERY_KEY_PATTERN.replace(cleaned, "$1[REDACTED]")
        cleaned = HEADER_KEY_PATTERN.replace(cleaned, "$1[REDACTED]")
        return cleaned
    }

    fun maskKey(apiKey: String?): String {
        val clean = apiKey?.trim().orEmpty()
        if (clean.isEmpty()) return "Not configured"
        if (clean.length <= 8) return "••••" + clean.takeLast(2)
        return clean.take(4) + "••••" + clean.takeLast(4)
    }
}
