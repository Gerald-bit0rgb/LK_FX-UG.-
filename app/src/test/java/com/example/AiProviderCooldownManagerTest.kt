package com.example

import com.example.data.ai.AiProviderCooldownManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiProviderCooldownManagerTest {

    @Test
    fun `temporary failure briefly skips provider then automatically rechecks it`() {
        val manager = AiProviderCooldownManager()
        val first = manager.recordFailure(
            "openai",
            AiProviderCooldownManager.Failure(httpStatus = 429, errorCode = "rate_limit_exceeded"),
            nowMs = 1_000L
        )
        assertEquals(AiProviderCooldownManager.Status.RETRY_LATER, first.status)
        assertEquals(15_000L, first.remainingMs(1_000L))
        assertFalse(manager.canAttempt("openai", 15_999L))
        assertTrue(manager.canAttempt("openai", 16_000L))

        val second = manager.recordFailure(
            "openai",
            AiProviderCooldownManager.Failure(httpStatus = 429),
            nowMs = 16_000L
        )
        assertEquals(30_000L, second.remainingMs(16_000L))
    }

    @Test
    fun `retry delay grows but is capped`() {
        val manager = AiProviderCooldownManager(baseRetryDelayMs = 10L, maxRetryDelayMs = 25L)
        var state = manager.recordFailure("openai", AiProviderCooldownManager.Failure(httpStatus = 503), 0L)
        assertEquals(10L, state.remainingMs(0L))
        state = manager.recordFailure("openai", AiProviderCooldownManager.Failure(httpStatus = 503), 10L)
        assertEquals(20L, state.remainingMs(10L))
        state = manager.recordFailure("openai", AiProviderCooldownManager.Failure(httpStatus = 503), 30L)
        assertEquals(25L, state.remainingMs(30L))
    }

    @Test
    fun `eligible providers preserve configured priority while failed provider is skipped`() {
        val manager = AiProviderCooldownManager()
        val priority = listOf("firebase", "gemini-backup-1", "gemini-backup-2", "openai")
        manager.recordFailure("gemini-backup-1", AiProviderCooldownManager.Failure(httpStatus = 503), 100L)

        assertEquals(
            listOf("firebase", "gemini-backup-2", "openai"),
            manager.eligibleProvidersInPriorityOrder(priority, 100L)
        )
        assertEquals(priority, manager.eligibleProvidersInPriorityOrder(priority, 15_100L))
    }

    @Test
    fun `billing exhaustion requires action and is not retried automatically`() {
        val manager = AiProviderCooldownManager()
        val state = manager.recordFailure(
            "openai",
            AiProviderCooldownManager.Failure(httpStatus = 429, errorCode = "insufficient_quota"),
            nowMs = 10L
        )
        assertEquals(AiProviderCooldownManager.Status.BILLING_ACTION_REQUIRED, state.status)
        assertTrue(manager.canAttempt("gemini", 10L))
        assertFalse(manager.canAttempt("openai", 10L))
    }

    @Test
    fun `invalid credentials and permission errors require configuration repair`() {
        val manager = AiProviderCooldownManager()
        val invalidKey = manager.recordFailure(
            "openai",
            AiProviderCooldownManager.Failure(httpStatus = 401, errorCode = "invalid_api_key")
        )
        assertEquals(AiProviderCooldownManager.Status.NEEDS_CONFIGURATION, invalidKey.status)

        val forbidden = manager.recordFailure(
            "openai",
            AiProviderCooldownManager.Failure(httpStatus = 403, errorCode = "permission_denied")
        )
        assertEquals(AiProviderCooldownManager.Status.NEEDS_CONFIGURATION, forbidden.status)
    }

    @Test
    fun `success clears only the selected provider state`() {
        val manager = AiProviderCooldownManager()
        manager.recordFailure("openai", AiProviderCooldownManager.Failure(httpStatus = 503), 0L)
        manager.recordFailure("gemini-backup-1", AiProviderCooldownManager.Failure(httpStatus = 429), 0L)

        manager.recordSuccess("openai")

        assertTrue(manager.canAttempt("openai", 1L))
        assertFalse(manager.canAttempt("gemini-backup-1", 1L))
    }

    @Test
    fun `server and network failures retry while ordinary bad requests do not`() {
        val manager = AiProviderCooldownManager()
        assertEquals(
            AiProviderCooldownManager.Status.RETRY_LATER,
            manager.recordFailure("openai", AiProviderCooldownManager.Failure(httpStatus = 503), 0L).status
        )
        assertEquals(
            AiProviderCooldownManager.Status.AVAILABLE,
            manager.recordFailure("other", AiProviderCooldownManager.Failure(httpStatus = 400), 0L).status
        )
    }
}
