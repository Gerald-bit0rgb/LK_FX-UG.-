package com.example.data.ai

import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.UnknownException
import java.io.IOException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Shared thread-safe circuit breaker / backoff guard across the foreground Watchlist AI Scanner
 * and [com.example.core.MarketMonitorService].
 *
 * Prevents hammering Firebase App Check or Gemini quota when attestation fails (HTTP 403 /
 * "Too many attempts"), rate limits fire (HTTP 429), or SDK transport throws [UnknownException],
 * while surfacing an honest diagnostic message.
 * NEVER falls back to deterministic SmcEngine/MtfEngine signals.
 */
object AiCircuitBreaker {

    const val APP_CHECK_COOLDOWN_MS = 120_000L // 2 min cooldown on App Check / 403 failures
    const val RATE_LIMIT_COOLDOWN_MS = 60_000L // 1 min cooldown on 429 / quota / transport failures

    data class CooldownState(
        val untilMs: Long = 0L,
        val reason: String = "",
        val isAppCheckError: Boolean = false
    )

    private val stateRef = AtomicReference(CooldownState())

    fun remainingCooldownMs(nowMs: Long = System.currentTimeMillis()): Long {
        val current = stateRef.get()
        return (current.untilMs - nowMs).coerceAtLeast(0L)
    }

    fun activeCooldown(nowMs: Long = System.currentTimeMillis()): CooldownState? {
        val current = stateRef.get()
        return if (current.untilMs > nowMs) current else null
    }

    fun recordSuccess() {
        stateRef.set(CooldownState())
    }

    /**
     * Extracts class names + messages across the full [Throwable] cause chain so wrapped errors
     * inside Firebase's [UnknownException] ("Something unexpected happened.") are never hidden.
     */
    fun extractCauseChainText(throwable: Throwable?): String {
        if (throwable == null) return ""
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        val parts = mutableListOf<String>()
        var cur: Throwable? = throwable
        var depth = 0
        while (cur != null && depth < 8 && seen.add(cur)) {
            val cls = cur::class.java.simpleName
            val msg = cur.localizedMessage?.trim().orEmpty()
            parts += if (msg.isNotEmpty()) "$cls: $msg" else cls
            cur = cur.cause
            depth++
        }
        return parts.joinToString(" <- ")
    }

    fun hasCause(throwable: Throwable?, predicate: (Throwable) -> Boolean): Boolean {
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        var cur: Throwable? = throwable
        var depth = 0
        while (cur != null && depth < 8 && seen.add(cur)) {
            if (predicate(cur)) return true
            cur = cur.cause
            depth++
        }
        return false
    }

    fun recordFailure(throwable: Throwable?, message: String? = null, nowMs: Long = System.currentTimeMillis()) {
        val causeText = extractCauseChainText(throwable)
        val combined = buildString {
            append(message.orEmpty())
            append(' ')
            append(causeText)
        }.lowercase()
        // Only classify as an App Check error from the actual exception chain (or when no throwable was supplied
        // / server explicitly rejected the token), so diagnostic text saying "App Check token is valid" never
        // falsely triggers an App Check cooldown.
        val authSource = if (throwable != null) causeText.lowercase() else message.orEmpty().lowercase()

        val isAppCheck = "app check" in authSource ||
            "too many attempts" in authSource ||
            "unverified" in authSource ||
            "attestation" in authSource ||
            "server rejected token" in combined ||
            Regex("\\b403\\b").containsMatchIn(authSource) ||
            (throwable is ServerException && "permission" in authSource)

        val isRateLimit = throwable is QuotaExceededException ||
            "rate limit" in combined ||
            "too many requests" in combined ||
            "resource_exhausted" in combined ||
            "resource exhausted" in combined ||
            "quota" in combined ||
            Regex("\\b429\\b").containsMatchIn(combined)

        val isTransportOrUnknown = throwable is UnknownException ||
            throwable is RequestTimeoutException ||
            hasCause(throwable) { it is IOException } ||
            "jsondecodingexception" in combined ||
            "serializationexception" in combined ||
            "json input:" in combined ||
            "unexpected eof" in combined ||
            "something unexpected" in combined ||
            "unable to resolve host" in combined ||
            "failed to connect" in combined ||
            "timed out" in combined

        if (isAppCheck) {
            val cleanMsg = message?.takeIf { it.isNotBlank() }
                ?: causeText.takeIf { it.isNotBlank() }
                ?: "Firebase App Check attestation rejected."
            stateRef.set(
                CooldownState(
                    untilMs = nowMs + APP_CHECK_COOLDOWN_MS,
                    reason = cleanMsg,
                    isAppCheckError = true
                )
            )
        } else if (isRateLimit || isTransportOrUnknown) {
            val cleanMsg = message?.takeIf { it.isNotBlank() }
                ?: causeText.takeIf { it.isNotBlank() }
                ?: "Gemini Watchlist Scanner temporarily unavailable."
            stateRef.set(
                CooldownState(
                    untilMs = nowMs + RATE_LIMIT_COOLDOWN_MS,
                    reason = cleanMsg,
                    isAppCheckError = false
                )
            )
        }
    }

    fun clear() {
        stateRef.set(CooldownState())
    }
}
