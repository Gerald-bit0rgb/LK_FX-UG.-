package com.example.data.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class OpenAiTestResult(val ok: Boolean, val message: String)

/** OpenAI API client used only as the final AI Watchlist provider. */
class OpenAiDirectClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()
) {
    suspend fun testConnection(apiKey: String, modelId: String): OpenAiTestResult = withContext(Dispatchers.IO) {
        val key = apiKey.trim()
        if (!key.startsWith("sk-")) return@withContext OpenAiTestResult(false, "OpenAI API key format is invalid.")
        val body = JSONObject()
            .put("model", OpenAiKeyStore.normalizeModel(modelId))
            .put("messages", org.json.JSONArray().put(JSONObject().put("role", "user").put("content", "Reply with OK.")))
            .put("max_tokens", 8)
        runCatching {
            val request = Request.Builder()
                .url("https://api.openai.com/v1/chat/completions")
                .header("Authorization", "Bearer $key")
                .header("Content-Type", "application/json")
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
            httpClient.newCall(request).execute().use { response ->
                val raw = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val message = runCatching { JSONObject(raw).optJSONObject("error")?.optString("message") }.getOrNull()
                    OpenAiTestResult(false, SecretRedactor.sanitize("OpenAI HTTP ${response.code}: " + (message?.takeIf { !it.isNullOrBlank() } ?: "request failed."), key))
                } else {
                    OpenAiTestResult(true, "OpenAI connection successful using ${OpenAiKeyStore.normalizeModel(modelId)}.")
                }
            }
        }.getOrElse { OpenAiTestResult(false, SecretRedactor.sanitize(it.message ?: "OpenAI connection failed.", key)) }
    }

    suspend fun generateWatchlistJson(apiKey: String, modelId: String, systemInstruction: String, prompt: String): Result<String> =
        withContext(Dispatchers.IO) {
            val key = apiKey.trim()
            if (!key.startsWith("sk-")) return@withContext Result.failure(IllegalArgumentException("OpenAI API key is invalid."))
            val messages = org.json.JSONArray()
                .put(JSONObject().put("role", "system").put("content", systemInstruction))
                .put(JSONObject().put("role", "user").put("content", prompt))
            val body = JSONObject()
                .put("model", OpenAiKeyStore.normalizeModel(modelId))
                .put("messages", messages)
                .put("max_tokens", 4096)
                .put("response_format", JSONObject().put("type", "json_object"))
            runCatching {
                val request = Request.Builder()
                    .url("https://api.openai.com/v1/chat/completions")
                    .header("Authorization", "Bearer $key")
                    .header("Content-Type", "application/json")
                    .post(body.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                httpClient.newCall(request).execute().use { response ->
                    val raw = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        val error = runCatching { JSONObject(raw).optJSONObject("error") }.getOrNull()
                        val code = error?.optString("code").orEmpty()
                        val message = error?.optString("message").orEmpty()
                        throw IllegalStateException(SecretRedactor.sanitize("OpenAI HTTP ${response.code} ${code}: " + message.ifBlank { "request failed." }, key))
                    }
                    val content = JSONObject(raw).optJSONArray("choices")?.optJSONObject(0)
                        ?.optJSONObject("message")?.optString("content").orEmpty()
                    require(content.isNotBlank()) { "OpenAI returned an empty watchlist analysis." }
                    content
                }
            }.fold(
                onSuccess = { Result.success(it) },
                onFailure = { Result.failure(IllegalStateException(SecretRedactor.sanitize(it.message, key))) }
            )
        }
}
