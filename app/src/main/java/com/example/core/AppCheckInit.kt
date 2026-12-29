package com.example.core

import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.BuildConfig
import com.google.firebase.FirebaseApp
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.appcheck.debug.DebugAppCheckProviderFactory
import com.google.firebase.appcheck.recaptcha.RecaptchaAppCheckProviderFactory

private const val TAG = "AppCheckInit"

// App Check contract keys defined by the Firebase SDK and runtime harness.
private const val DEBUG_TOKEN_EXTRA = "FIREBASE_APPCHECK_DEBUG_TOKEN"
private const val DEBUG_STORE_PREFIX = "com.google.firebase.appcheck.debug.store."
private const val DEBUG_SECRET_KEY = "com.google.firebase.appcheck.debug.DEBUG_SECRET"
private const val META_PREFS_NAME = "lkfx_appcheck_meta"
private const val HARNESS_TOKEN_SAVED_KEY = "harness_debug_token_saved"
private const val RECAPTCHA_SITE_KEY_RES = "recaptcha_site_key"
private const val PENDING_RECAPTCHA_PLACEHOLDER = "recaptcha-site-key-pending-publish"

enum class AppCheckMode(val label: String) {
    UNINITIALIZED("INITIALIZING"),
    DEBUG_HARNESS("DEBUG · HARNESS"),
    RECAPTCHA("RECAPTCHA LIVE"),
    DEBUG_LOCAL("DEBUG · UNVERIFIED"),
    MISSING_CONFIG("CONFIG MISSING"),
    ERROR("INIT ERROR")
}

data class AppCheckStatus(
    val mode: AppCheckMode,
    val detail: String
)

@Volatile
private var currentStatus = AppCheckStatus(
    mode = AppCheckMode.UNINITIALIZED,
    detail = "App Check has not initialized yet."
)

fun getAppCheckStatus(): AppCheckStatus = currentStatus

/**
 * On-demand diagnostic check for physical devices without Logcat access.
 * Forces an App Check token check and decodes any dummy error payload returned by Firebase App Check.
 */
fun verifyAppCheckToken(onResult: (ok: Boolean, message: String) -> Unit) {
    try {
        val status = currentStatus
        FirebaseAppCheck.getInstance()
            .getAppCheckToken(true)
            .addOnSuccessListener { token ->
                val embeddedErr = extractDummyTokenError(token.token)
                if (embeddedErr != null) {
                    onResult(false, "${status.mode.label} attestation error: $embeddedErr")
                } else {
                    val remainingSec = ((token.expireTimeMillis - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
                    onResult(true, "${status.mode.label} token issued (valid ~${remainingSec}s).")
                }
            }
            .addOnFailureListener { e ->
                val msg = e.localizedMessage?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                onResult(false, "${status.mode.label} token failed: $msg")
            }
    } catch (e: Exception) {
        onResult(false, e.localizedMessage ?: "App Check verification error.")
    }
}

suspend fun diagnoseAppCheckFailure(isLikelyServerAuthRejection: Boolean = false): String? =
    kotlinx.coroutines.withTimeoutOrNull(4_000L) {
        kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            verifyAppCheckToken { ok, message ->
                if (cont.isActive) {
                    val formatted = when {
                        ok && isLikelyServerAuthRejection ->
                            "$message Server rejected token (check reCAPTCHA Enterprise key / App Check project binding)."
                        ok ->
                            "$message Client App Check token is valid — failure was a transport/response error, not App Check rejection."
                        else -> message
                    }
                    cont.resumeWith(Result.success(formatted))
                }
            }
        }
    }

internal fun extractDummyTokenError(rawToken: String?): String? {
    if (rawToken.isNullOrBlank()) return "Empty App Check token."
    val parts = rawToken.split('.')
    if (parts.size == 3) return null // Valid 3-segment signed JWT
    return try {
        val decoded = String(
            android.util.Base64.decode(parts[0], android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING),
            Charsets.UTF_8
        )
        val obj = org.json.JSONObject(decoded)
        obj.optString("error").takeIf { it.isNotBlank() }
    } catch (_: Exception) {
        null
    }
}

fun configureAppCheck(context: Context, intent: Intent?) {
    try {
        if (FirebaseApp.getApps(context).isEmpty()) {
            val app = FirebaseApp.initializeApp(context)
            if (app == null) {
                currentStatus = AppCheckStatus(
                    mode = AppCheckMode.MISSING_CONFIG,
                    detail = "FirebaseApp failed to initialize. Confirm app/google-services.json is bundled."
                )
                Log.e(TAG, currentStatus.detail)
                return
            }
        }

        val incomingDebugToken = intent?.getStringExtra(DEBUG_TOKEN_EXTRA)
        // Avoid redundant provider re-installation on Activity rotation/recreation
        // unless a new harness debug token arrived in the launch Intent.
        if (incomingDebugToken.isNullOrEmpty() &&
            currentStatus.mode != AppCheckMode.UNINITIALIZED &&
            currentStatus.mode != AppCheckMode.ERROR
        ) {
            return
        }

        val persistenceKey = FirebaseApp.getInstance().persistenceKey
        val debugPrefs = context.getSharedPreferences(
            "$DEBUG_STORE_PREFIX$persistenceKey",
            Context.MODE_PRIVATE
        )

        if (BuildConfig.DEBUG) {
            if (!incomingDebugToken.isNullOrEmpty()) {
                debugPrefs.edit()
                    .putString(DEBUG_SECRET_KEY, incomingDebugToken)
                    .commit()
                currentStatus = AppCheckStatus(
                    mode = AppCheckMode.DEBUG_HARNESS,
                    detail = "Using registered App Check debug token from launch environment."
                )
                Log.d(TAG, "App Check debug secret saved from launch Intent.")
            } else {
                currentStatus = AppCheckStatus(
                    mode = AppCheckMode.DEBUG_LOCAL,
                    detail = "Using Debug App Check provider for local development."
                )
                Log.w(TAG, "No debug token found in launch Intent extra.")
            }
            FirebaseAppCheck.getInstance().installAppCheckProviderFactory(
                DebugAppCheckProviderFactory.getInstance()
            )
            Log.d(TAG, "DebugAppCheckProviderFactory installed for DEBUG build.")
        } else {
            if (!installRecaptchaProvider(context)) {
                currentStatus = AppCheckStatus(
                    mode = AppCheckMode.MISSING_CONFIG,
                    detail = "Release build is missing a valid recaptcha_site_key in firebase_applet_config.xml."
                )
            }
        }
    } catch (e: Throwable) {
        currentStatus = AppCheckStatus(
            mode = AppCheckMode.ERROR,
            detail = e.localizedMessage ?: "Failed to initialize Firebase App Check."
        )
        Log.e(TAG, "Failed to initialize Firebase App Check", e)
    }
}

private fun installRecaptchaProvider(context: Context): Boolean {
    val resId = context.resources.getIdentifier(
        RECAPTCHA_SITE_KEY_RES,
        "string",
        context.packageName
    )
    if (resId == 0) {
        Log.e(TAG, "recaptcha_site_key string resource not found in package.")
        return false
    }
    val siteKey = context.getString(resId)
    if (siteKey.isBlank() || siteKey == PENDING_RECAPTCHA_PLACEHOLDER) {
        Log.e(TAG, "recaptcha_site_key resource string is blank or pending.")
        return false
    }
    FirebaseAppCheck.getInstance().installAppCheckProviderFactory(
        RecaptchaAppCheckProviderFactory.getInstance(siteKey)
    )
    currentStatus = AppCheckStatus(
        mode = AppCheckMode.RECAPTCHA,
        detail = "Attesting via reCAPTCHA Enterprise (Firebase App Check)."
    )
    Log.d(TAG, "RecaptchaAppCheckProviderFactory installed.")
    return true
}
