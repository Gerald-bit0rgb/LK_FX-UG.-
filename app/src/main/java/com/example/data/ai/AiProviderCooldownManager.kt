package com.example.data.ai

import com.example.data.model.AiSmcAnalysisSnapshot

import java.util.concurrent.ConcurrentHashMap

/**
 * Provider-isolated retry scheduling for an ordered AI failover chain.
 *
 * Temporary failures briefly skip only the affected provider. Every new job can recheck
 * providers whose retry time has arrived, preserving the configured priority order.
 * Authentication, permission, and exhausted-billing failures remain blocked until repaired.
 */
class AiProviderCooldownManager(
    private val baseRetryDelayMs: Long = DEFAULT_BASE_RETRY_DELAY_MS,
    private val maxRetryDelayMs: Long = DEFAULT_MAX_RETRY_DELAY_MS
) {
    enum class Status {
        AVAILABLE,
        RETRY_LATER,
        NEEDS_CONFIGURATION,
        BILLING_ACTION_REQUIRED
    }

    data class Failure(
        val httpStatus: Int? = null,
        val errorCode: String? = null,
        val message: String? = null,
        val timedOut: Boolean = false,
        val networkError: Boolean = false
    )

    data class State(
        val status: Status,
        val retryAtMs: Long = 0L,
        val consecutiveTransientFailures: Int = 0,
        val reason: String = ""
    ) {
        fun remainingMs(nowMs: Long): Long =
            if (status == Status.RETRY_LATER) (retryAtMs - nowMs).coerceAtLeast(0L) else 0L
    }

    private val states = ConcurrentHashMap<String, State>()
    private val lock = Any()

    fun state(providerId: String, nowMs: Long = System.currentTimeMillis()): State {
        val key = normalize(providerId)
        val current = states[key] ?: return State(Status.AVAILABLE)
        if (current.status == Status.RETRY_LATER && current.retryAtMs <= nowMs) {
            // A due provider is eligible for a single fresh attempt on the next job.
            // Keep the failure count until success so repeated failures back off safely.
            return State(
                status = Status.AVAILABLE,
                consecutiveTransientFailures = current.consecutiveTransientFailures,
                reason = "Retry window opened; provider can be rechecked."
            )
        }
        return current
    }

    fun canAttempt(providerId: String, nowMs: Long = System.currentTimeMillis()): Boolean =
        state(providerId, nowMs).status == Status.AVAILABLE

    /** Returns available providers in their original priority order; never rotates priority. */
    fun eligibleProvidersInPriorityOrder(
        providerIds: List<String>,
        nowMs: Long = System.currentTimeMillis()
    ): List<String> = providerIds.filter { canAttempt(it, nowMs) }

    fun recordSuccess(providerId: String) {
        states.remove(normalize(providerId))
    }

    fun recordFailure(
        providerId: String,
        failure: Failure,
        nowMs: Long = System.currentTimeMillis()
    ): State = synchronized(lock) {
        val key = normalize(providerId)
        val previous = states[key]
        val code = failure.errorCode.orEmpty().lowercase()
        val message = failure.message.orEmpty().lowercase()

        val billingExhausted = code in BILLING_ERROR_CODES ||
            "insufficient_quota" in message ||
            "billing hard limit" in message ||
            "billing limit" in message ||
            "quota has been exceeded" in message

        if (billingExhausted) {
            return@synchronized State(
                status = Status.BILLING_ACTION_REQUIRED,
                consecutiveTransientFailures = previous?.consecutiveTransientFailures ?: 0,
                reason = "Provider billing or quota needs attention."
            ).also { states[key] = it }
        }

        val credentialRejected = failure.httpStatus == 401 ||
            code in AUTH_ERROR_CODES ||
            "invalid api key" in message ||
            "incorrect api key" in message

        val permissionRejected = failure.httpStatus == 403 ||
            code in PERMISSION_ERROR_CODES ||
            "permission denied" in message

        if (credentialRejected || permissionRejected) {
            return@synchronized State(
                status = Status.NEEDS_CONFIGURATION,
                consecutiveTransientFailures = previous?.consecutiveTransientFailures ?: 0,
                reason = if (credentialRejected) {
                    "API key rejected. Update this provider's key in app settings."
                } else {
                    "Provider permission rejected. Check its key and project permissions."
                }
            ).also { states[key] = it }
        }

        val rateLimited = failure.httpStatus == 429 ||
            code in RATE_LIMIT_ERROR_CODES ||
            "rate limit" in message ||
            "too many requests" in message

        val transientServer = failure.httpStatus in 500..599 ||
            failure.timedOut || failure.networkError ||
            code in TRANSIENT_ERROR_CODES

        if (rateLimited || transientServer) {
            val failures = ((previous?.consecutiveTransientFailures ?: 0) + 1).coerceAtMost(20)
            val multiplier = 1L shl (failures - 1).coerceAtMost(20)
            val retryDelay = safeMultiply(baseRetryDelayMs, multiplier).coerceAtMost(maxRetryDelayMs)
            val retryAt = safeAdd(nowMs, retryDelay)
            return@synchronized State(
                status = Status.RETRY_LATER,
                retryAtMs = retryAt,
                consecutiveTransientFailures = failures,
                reason = when {
                    rateLimited -> "Rate limit reached; provider skipped until its next retry window."
                    failure.timedOut -> "Provider timed out; it will be rechecked automatically."
                    failure.networkError -> "Network error; provider will be rechecked automatically."
                    else -> "Provider temporarily unavailable; it will be rechecked automatically."
                }
            ).also { states[key] = it }
        }

        // A malformed request or other non-transient 4xx is not a provider outage.
        State(
            status = Status.AVAILABLE,
            consecutiveTransientFailures = previous?.consecutiveTransientFailures ?: 0,
            reason = failure.message?.take(240).orEmpty().ifBlank { "Provider request failed." }
        ).also { states[key] = it }
    }

    fun clear(providerId: String) {
        states.remove(normalize(providerId))
    }

    private fun normalize(providerId: String): String =
        providerId.trim().lowercase().also { require(it.isNotEmpty()) { "providerId must not be blank" } }

    private fun safeMultiply(value: Long, multiplier: Long): Long =
        if (value > Long.MAX_VALUE / multiplier) Long.MAX_VALUE else value * multiplier

    private fun safeAdd(value: Long, increment: Long): Long =
        if (value > Long.MAX_VALUE - increment) Long.MAX_VALUE else value + increment

    companion object {
        const val DEFAULT_BASE_RETRY_DELAY_MS = 15_000L
        const val DEFAULT_MAX_RETRY_DELAY_MS = 2 * 60_000L

        private val BILLING_ERROR_CODES = setOf("insufficient_quota", "billing_hard_limit_reached")
        private val AUTH_ERROR_CODES = setOf("invalid_api_key", "authentication_error")
        private val PERMISSION_ERROR_CODES = setOf("permission_denied", "insufficient_permissions")
        private val RATE_LIMIT_ERROR_CODES = setOf("rate_limit_exceeded", "requests_per_minute")
        private val TRANSIENT_ERROR_CODES = setOf("server_error", "service_unavailable", "timeout")
    }
}


/** Shared process-wide recycling state for the ordered AI Watchlist chain. */
object WatchlistProviderRecycling {
    val manager = AiProviderCooldownManager()

    /** A provider result is acceptable only if a BUY/SELL passed the final validator. WAIT/NO_TRADE is a valid completed analysis. */
    fun isUsable(snapshot: AiSmcAnalysisSnapshot): Boolean =
        !snapshot.decision.isActionable || snapshot.isApprovedAiSignal

    fun recordFailure(providerId: String, error: Throwable) {
        val message = SecretRedactor.sanitize(error.message ?: error.javaClass.simpleName).take(500)
        val lower = message.lowercase()
        val status = Regex("HTTP\\s+(\\d{3})", RegexOption.IGNORE_CASE)
            .find(message)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val appCheckTransient = lower.contains("app check") || lower.contains("attestation")
        manager.recordFailure(
            providerId,
            AiProviderCooldownManager.Failure(
                httpStatus = if (appCheckTransient) null else status,
                message = message,
                timedOut = error is java.net.SocketTimeoutException || lower.contains("timeout"),
                networkError = appCheckTransient || error is java.io.IOException ||
                    lower.contains("network") || lower.contains("connection reset")
            )
        )
    }
}
