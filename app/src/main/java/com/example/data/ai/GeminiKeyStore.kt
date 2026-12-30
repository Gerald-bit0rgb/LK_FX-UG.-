package com.example.data.ai

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class GeminiJobRole(
    val id: String,
    val displayName: String,
    val jobDescription: String
) {
    CHART_ANALYSIS(
        id = "chart_analysis",
        displayName = "Watchlist Gemini Backup #1",
        jobDescription = "First sequential backup used only by the AI Watchlist Scanner. Performs complete DTF/ETF/CETF analysis and candle-grounded drawings when keyless Firebase Gemini is unavailable. Never used for open-chart analysis."
    ),
    CHART_DRAWINGS(
        id = "chart_drawings",
        displayName = "Watchlist Gemini Backup #2",
        jobDescription = "Second sequential backup used only by the AI Watchlist Scanner when keyless Firebase Gemini and Watchlist Backup #1 are unavailable. Performs complete analysis and drawings. Never used for open-chart analysis."
    )
}

data class CustomGeminiConfig(
    val role: GeminiJobRole,
    val apiKey: String,
    val modelId: String = GeminiKeyStore.DEFAULT_MODEL_ID
)

data class CustomGeminiUiState(
    val role: GeminiJobRole,
    val configured: Boolean = false,
    val maskedKey: String = "Not configured",
    val modelId: String = GeminiKeyStore.DEFAULT_MODEL_ID,
    val testing: Boolean = false,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val lastTestOk: Boolean? = null
)

/**
 * Scrubs API keys and credential patterns from error strings, logs, and crash traces.
 */
object SecretRedactor {
    private val GOOGLE_KEY_PATTERN = Regex("AIza[0-9A-Za-z_\\-]{20,}")
    private val QUERY_KEY_PATTERN = Regex("([?&](?:key|api_key|apikey)=)[^&\\s\"')]+", RegexOption.IGNORE_CASE)
    private val HEADER_KEY_PATTERN = Regex("(x-goog-api-key\\s*[:=]\\s*)[^\\s,\"')]+", RegexOption.IGNORE_CASE)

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

/**
 * Abstraction around symmetric encryption so production ALWAYS uses Android Keystore
 * AES-256-GCM while JVM unit tests can inject a deterministic test cipher.
 */
interface GeminiSecretCipher {
    fun encrypt(plaintext: String): Pair<String, String>?
    fun decrypt(ctBase64: String, ivBase64: String): String?
}

class AndroidKeystoreGeminiCipher(
    private val keyAlias: String = DEFAULT_KEY_ALIAS
) : GeminiSecretCipher {

    private fun getOrCreateKey(): SecretKey? = runCatching {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = ks.getKey(keyAlias, null) as? SecretKey
        if (existing != null) return@runCatching existing

        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        gen.init(spec)
        gen.generateKey()
    }.getOrNull()

    override fun encrypt(plaintext: String): Pair<String, String>? = runCatching {
        val key = getOrCreateKey() ?: return@runCatching null
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        Base64.encodeToString(ct, Base64.NO_WRAP) to Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
    }.getOrNull()

    override fun decrypt(ctBase64: String, ivBase64: String): String? = runCatching {
        val key = getOrCreateKey() ?: return@runCatching null
        val cipher = Cipher.getInstance(TRANSFORMATION)
        val iv = Base64.decode(ivBase64, Base64.NO_WRAP)
        val ct = Base64.decode(ctBase64, Base64.NO_WRAP)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        String(cipher.doFinal(ct), Charsets.UTF_8)
    }.getOrNull()

    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val DEFAULT_KEY_ALIAS = "lkfx_custom_gemini_aes_key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
    }
}

/**
 * Stores the user's two custom Gemini API keys exclusively on-device,
 * encrypted using Android Keystore AES-256-GCM.
 *
 * - Never stores plaintext keys.
 * - Never falls back to plaintext if Keystore encryption fails.
 * - Never exposes keys in logs, crash reports, GitHub, or cloud storage.
 */
class GeminiKeyStore(
    context: Context,
    private val cipher: GeminiSecretCipher = AndroidKeystoreGeminiCipher()
) {
    private val prefs by lazy {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun save(role: GeminiJobRole, apiKey: String, modelId: String = DEFAULT_MODEL_ID): Boolean {
        val cleanKey = apiKey.trim()
        val cleanModel = normalizeModelId(modelId)
        if (cleanKey.isEmpty()) return false
        val (ct, iv) = cipher.encrypt(cleanKey) ?: return false
        prefs.edit()
            .putString(ctKey(role), ct)
            .putString(ivKey(role), iv)
            .putString(modelKey(role), cleanModel)
            .commit()
        return true
    }

    fun saveModelOnly(role: GeminiJobRole, modelId: String) {
        prefs.edit().putString(modelKey(role), normalizeModelId(modelId)).commit()
    }

    fun load(role: GeminiJobRole): CustomGeminiConfig? {
        val ct = prefs.getString(ctKey(role), null) ?: return null
        val iv = prefs.getString(ivKey(role), null) ?: return null
        val model = normalizeModelId(prefs.getString(modelKey(role), DEFAULT_MODEL_ID).orEmpty())
        val plain = cipher.decrypt(ct, iv)?.trim().orEmpty()
        if (plain.isEmpty()) return null
        return CustomGeminiConfig(role = role, apiKey = plain, modelId = model)
    }

    fun loadModelId(role: GeminiJobRole): String =
        normalizeModelId(prefs.getString(modelKey(role), DEFAULT_MODEL_ID).orEmpty())

    fun hasKey(role: GeminiJobRole): Boolean =
        !prefs.getString(ctKey(role), null).isNullOrEmpty() &&
            !prefs.getString(ivKey(role), null).isNullOrEmpty()

    fun getMaskedKey(role: GeminiJobRole): String =
        load(role)?.let { SecretRedactor.maskKey(it.apiKey) } ?: "Not configured"

    fun clear(role: GeminiJobRole) {
        prefs.edit()
            .remove(ctKey(role))
            .remove(ivKey(role))
            .commit()
    }

    fun toUiState(role: GeminiJobRole): CustomGeminiUiState {
        val loaded = load(role)
        return CustomGeminiUiState(
            role = role,
            configured = loaded != null,
            maskedKey = loaded?.let { SecretRedactor.maskKey(it.apiKey) } ?: "Not configured",
            modelId = loaded?.modelId ?: loadModelId(role)
        )
    }

    private fun ctKey(role: GeminiJobRole) = "${role.id}_key_ct"
    private fun ivKey(role: GeminiJobRole) = "${role.id}_key_iv"
    private fun modelKey(role: GeminiJobRole) = "${role.id}_model_id"

    companion object {
        const val PREFS_NAME = "lkfx_gemini_secure_keys"
        const val DEFAULT_MODEL_ID = "gemini-3.5-flash-lite"
        val SUPPORTED_MODEL_OPTIONS = listOf(
            "gemini-3.5-flash-lite",
            "gemini-2.5-flash",
            "gemini-2.5-pro"
        )

        private val SAFE_MODEL_REGEX = Regex("^[a-zA-Z0-9._-]+$")

        fun normalizeModelId(raw: String): String {
            val clean = raw.trim().removePrefix("models/")
            return if (clean.isNotEmpty() && SAFE_MODEL_REGEX.matches(clean)) clean else DEFAULT_MODEL_ID
        }
    }
}
