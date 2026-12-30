package com.example.data.ai

import android.content.Context

data class OpenAiConfig(val apiKey: String, val modelId: String)

data class OpenAiUiState(
    val configured: Boolean = false,
    val maskedKey: String = "Not configured",
    val modelId: String = OpenAiKeyStore.DEFAULT_MODEL_ID,
    val testing: Boolean = false,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val lastTestOk: Boolean? = null
)

/** Stores the OpenAI Watchlist backup key encrypted with Android Keystore AES-GCM. */
class OpenAiKeyStore(
    context: Context,
    private val cipher: GeminiSecretCipher = AndroidKeystoreGeminiCipher("lkfx_openai_aes_key")
) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun save(apiKey: String, modelId: String = DEFAULT_MODEL_ID): Boolean {
        val clean = apiKey.trim()
        if (!clean.startsWith("sk-") || clean.length < 20) return false
        val encrypted = cipher.encrypt(clean) ?: return false
        return prefs.edit()
            .putString(KEY_CT, encrypted.first)
            .putString(KEY_IV, encrypted.second)
            .putString(KEY_MODEL, normalizeModel(modelId))
            .commit()
    }

    fun load(): OpenAiConfig? {
        val ct = prefs.getString(KEY_CT, null) ?: return null
        val iv = prefs.getString(KEY_IV, null) ?: return null
        val key = cipher.decrypt(ct, iv)?.trim().orEmpty()
        if (key.isEmpty()) return null
        return OpenAiConfig(key, normalizeModel(prefs.getString(KEY_MODEL, DEFAULT_MODEL_ID).orEmpty()))
    }

    fun saveModelOnly(modelId: String) {
        prefs.edit().putString(KEY_MODEL, normalizeModel(modelId)).commit()
    }

    fun clear() {
        prefs.edit().remove(KEY_CT).remove(KEY_IV).commit()
    }

    fun toUiState(): OpenAiUiState {
        val config = load()
        return OpenAiUiState(
            configured = config != null,
            maskedKey = config?.apiKey?.let { SecretRedactor.maskKey(it) } ?: "Not configured",
            modelId = config?.modelId ?: normalizeModel(prefs.getString(KEY_MODEL, DEFAULT_MODEL_ID).orEmpty())
        )
    }

    companion object {
        const val PREFS_NAME = "lkfx_openai_secure_key"
        const val DEFAULT_MODEL_ID = "gpt-4.1-mini"
        private const val KEY_CT = "openai_key_ct"
        private const val KEY_IV = "openai_key_iv"
        private const val KEY_MODEL = "openai_model_id"
        private val MODEL_REGEX = Regex("^[a-zA-Z0-9._-]+$")
        fun normalizeModel(raw: String): String {
            val value = raw.trim()
            return if (value.isNotEmpty() && MODEL_REGEX.matches(value)) value else DEFAULT_MODEL_ID
        }
    }
}
