package com.example

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.example.core.SignalNotificationHelper
import com.example.core.TimeUtils
import com.example.data.ai.AiCircuitBreaker
import com.example.data.ai.GeminiSmcEngine
import com.example.data.local.AiSignalStore
import com.example.data.local.PreferencesStore
import com.example.data.model.AiDecision
import com.example.data.model.AiSignalLifecycleStatus
import com.example.data.model.Candle
import com.example.data.model.FeedStatus
import com.example.data.model.MarketQuote
import com.example.data.model.MtfConfig
import com.example.data.model.Timeframe
import com.example.domain.engine.AiSafetyValidator
import com.example.domain.engine.AlgorithmicSmcEngine
import com.example.ui.viewmodel.TradingViewModel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AiDualSystemsTest {

    private val openWeekdayMs = 1_768_392_000_000L // Wed 2026-01-14 12:00:00 UTC
    private val defaultCfg = MtfConfig(
        directionTf = Timeframe.H4,
        middleTf = Timeframe.H1,
        entryTf = Timeframe.M15,
        minRiskReward = 2.0
    )

    @Before
    fun setUp() {
        AiCircuitBreaker.clear()
    }

    @After
    fun tearDown() {
        AiCircuitBreaker.clear()
    }

    private fun makeCandles(
        count: Int = 20,
        basePrice: Double = 1.1600,
        stepMs: Long = 15 * 60_000L,
        endTimeMs: Long = openWeekdayMs - 60_000L
    ): List<Candle> {
        val start = endTimeMs - (count * stepMs)
        return (0 until count).map { i ->
            val o = basePrice + i * 0.0002
            val c = o + 0.0001
            Candle(
                openTimeMs = start + i * stepMs,
                closeTimeMs = start + (i + 1) * stepMs - 1L,
                open = o,
                high = maxOf(o, c) + 0.0005,
                low = minOf(o, c) - 0.0005,
                close = c,
                volume = 1000.0,
                closed = true
            )
        }
    }

    private fun makeApprovedSnapshot(
        symbol: String = "EURUSD",
        decision: String = "BUY",
        entryMid: Double = 1.16500,
        sl: Double = 1.16300,
        tp1: Double = 1.16700,
        tp2: Double = 1.16900
    ) = GeminiSmcEngine().parseAndValidateResponse(
        jsonText = """
            {
              "symbol": "$symbol",
              "direction_timeframe": {
                "timeframe": "H4",
                "bias": "${if (decision == "BUY") "BULLISH" else "BEARISH"}",
                "structureSummary": "DTF confirmed structure.",
                "keyEvidence": ["HH/HL intact"],
                "annotations": []
              },
              "entry_timeframe": {
                "timeframe": "H1",
                "bias": "${if (decision == "BUY") "BULLISH" else "BEARISH"}",
                "structureSummary": "ETF liquidity sweep and POI.",
                "keyEvidence": ["OB intact"],
                "annotations": []
              },
              "confirmation_entry_timeframe": {
                "timeframe": "M15",
                "bias": "${if (decision == "BUY") "BULLISH" else "BEARISH"}",
                "structureSummary": "CETF confirmation shift.",
                "keyEvidence": ["CHOCH closed"],
                "annotations": []
              },
              "decision": "$decision",
              "confidence": "High",
              "summaryExplanation": "DTF aligned structure, ETF liquidity sweep and POI, CETF confirmation.",
              "supportingEvidence": ["DTF aligned", "ETF sweep", "CETF CHOCH"],
              "conflictingEvidence": [],
              "missingConfirmations": [],
              "invalidatingConditions": ["Close beyond SL"],
              "trade_plan": {
                "entryLow": ${entryMid - 0.0001},
                "entryHigh": ${entryMid + 0.0001},
                "entryMid": $entryMid,
                "stopLoss": $sl,
                "takeProfit1": $tp1,
                "takeProfit2": $tp2,
                "invalidationCondition": "Close beyond SL"
              }
            }
        """.trimIndent(),
        symbol = symbol,
        config = defaultCfg,
        modelName = "gemini-4-hydrogen",
        candleFingerprint = "fp_$symbol",
        dtfCandles = makeCandles(basePrice = entryMid, stepMs = 4 * 3_600_000L),
        etfCandles = makeCandles(basePrice = entryMid, stepMs = 3_600_000L),
        cetfCandles = makeCandles(basePrice = entryMid, stepMs = 15 * 60_000L),
        quote = MarketQuote(symbol, price = entryMid, bid = entryMid - 0.0001, ask = entryMid + 0.0001, spread = 0.0002, providerName = "Test", feedStatus = FeedStatus.LIVE),
        recentApprovedFingerprints = emptySet(),
        deterministicComparison = null,
        nowMs = openWeekdayMs
    ).let { parsed ->
        // Lifecycle and notification tests use a synthetic already-approved fixture.
        // The real approval rules are exercised independently in AiSmcEngineTest.
        parsed.copy(
            safetyValidation = com.example.data.model.SafetyValidationResult(
                approved = true,
                checks = emptyList(),
                rejectionReasons = emptyList()
            ),
            lifecycleStatus = AiSignalLifecycleStatus.WAITING_FOR_ENTRY
        )
    }

    @Test
    fun `notification payload includes all required fields and blocks unapproved signals`() {
        val snap = makeApprovedSnapshot()
        assertTrue(snap.isApprovedAiSignal)

        val payload = SignalNotificationHelper.buildAiSignalNotificationText(snap, TimeUtils.UTC_ID)
        assertNotNull(payload)
        val (title, shortBody, expanded) = payload!!

        assertTrue(title.contains("LK_FX"))
        assertTrue(title.contains("BUY"))
        assertTrue(shortBody.contains("EURUSD"))
        assertTrue(expanded.contains("Pair: EURUSD"))
        assertTrue(expanded.contains("Direction: BUY"))
        assertTrue(expanded.contains("Entry: 1.16500"))
        assertTrue(expanded.contains("Stop Loss: 1.16300"))
        assertTrue(expanded.contains("Take Profit 1: 1.16700"))
        assertTrue(expanded.contains("Take Profit 2: 1.16900"))
        assertTrue(expanded.contains("Risk-to-Reward: 1:2"))
        assertTrue(expanded.contains("DTF (H4): Bullish"))
        assertTrue(expanded.contains("ETF (H1): Bullish"))
        assertTrue(expanded.contains("CETF (M15): Bullish"))
        assertTrue(expanded.contains("Reason: DTF aligned structure"))
        assertTrue(expanded.contains("Created:"))

        val unapproved = snap.copy(decision = AiDecision.WAIT, safetyValidation = snap.safetyValidation.copy(approved = false))
        assertNull(SignalNotificationHelper.buildAiSignalNotificationText(unapproved, TimeUtils.UTC_ID))
    }

    @Test
    fun `watchlist algorithmic fallback is diagnostic and cannot authorize alerts`() {
        val candles = makeCandles(count = 60)
        val fallback = AlgorithmicSmcEngine.analyzeWatchlistConfirmation(
            symbol = "EURUSD",
            config = defaultCfg,
            dtfCandles = candles,
            etfCandles = candles,
            cetfCandles = candles,
            quote = MarketQuote(
                symbol = "EURUSD",
                price = candles.last().close,
                providerName = "Test",
                feedStatus = FeedStatus.LIVE,
                updatedAtMs = openWeekdayMs
            ),
            nowMs = openWeekdayMs,
            failureReason = "Firebase Gemini: App Check token rejected"
        )
        assertFalse(fallback.isAiGenerated)
        assertFalse(fallback.isApprovedAiSignal)
        assertEquals(AiDecision.WAIT, fallback.decision)
        assertNull(fallback.signalPlan)
        assertTrue(fallback.safetyValidation.rejectionReasons.first().contains("App Check token rejected"))
        assertNull(SignalNotificationHelper.buildAiSignalNotificationText(fallback, TimeUtils.UTC_ID))
    }

    @Test
    fun `AiSignalStore drops diagnostic fallback spam and preserves real AI signals`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val store = AiSignalStore(app, "user_diag_filter")
        val realSnap = makeApprovedSnapshot("EURUSD")
        val candles = makeCandles(count = 60)
        val fallback = AlgorithmicSmcEngine.analyzeWatchlistConfirmation(
            symbol = "V100",
            config = defaultCfg,
            dtfCandles = candles,
            etfCandles = candles,
            cetfCandles = candles,
            quote = MarketQuote(
                symbol = "V100",
                price = candles.last().close,
                providerName = "Test",
                feedStatus = FeedStatus.LIVE,
                updatedAtMs = openWeekdayMs
            ),
            nowMs = openWeekdayMs
        )

        store.saveSnapshot(realSnap)
        store.saveSnapshot(fallback)

        val history = store.loadHistory()
        assertEquals(1, history.size)
        assertEquals("EURUSD", history.first().symbol)
        assertTrue(history.first().isAiGenerated)
    }

    @Test
    fun `algorithmic fallback cannot be approved as a Gemini AI signal`() {
        val algorithmicFallback = makeApprovedSnapshot().copy(isAiGenerated = false)
        assertFalse(algorithmicFallback.isApprovedAiSignal)
        assertNull(SignalNotificationHelper.buildAiSignalNotificationText(algorithmicFallback, TimeUtils.UTC_ID))
    }

    @Test
    fun `notification tap intent routes to exact pair chart`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val pending = SignalNotificationHelper.buildTapIntent(app, "XAUUSD", 42)
        val intent = org.robolectric.Shadows.shadowOf(pending).savedIntent
        assertEquals("XAUUSD", intent.getStringExtra(SignalNotificationHelper.EXTRA_NAV_SYMBOL))
        assertEquals("CHARTS", intent.getStringExtra(SignalNotificationHelper.EXTRA_NAV_TAB))
        assertEquals(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP, intent.flags)
    }

    @Test
    fun `circuit breaker backs off on App Check and rate limit errors without falling back`() {
        val t0 = 1_000_000L
        AiCircuitBreaker.recordFailure(
            IllegalStateException("Firebase App Check token is invalid. (DEBUG · UNVERIFIED) — Too many attempts."),
            nowMs = t0
        )
        val appCheckCd = AiCircuitBreaker.activeCooldown(t0 + 1_000L)
        assertNotNull(appCheckCd)
        assertTrue(appCheckCd!!.isAppCheckError)
        assertTrue(AiCircuitBreaker.remainingCooldownMs(t0) >= AiCircuitBreaker.APP_CHECK_COOLDOWN_MS - 1_000L)
        assertNull(AiCircuitBreaker.activeCooldown(t0 + AiCircuitBreaker.APP_CHECK_COOLDOWN_MS + 1L))

        AiCircuitBreaker.recordFailure(IllegalStateException("HTTP 429 quota exceeded"), nowMs = t0)
        val rateCd = AiCircuitBreaker.activeCooldown(t0 + 1_000L)
        assertNotNull(rateCd)
        assertFalse(rateCd!!.isAppCheckError)
        assertEquals(AiCircuitBreaker.RATE_LIMIT_COOLDOWN_MS, rateCd.untilMs - t0)

        AiCircuitBreaker.recordSuccess()
        assertNull(AiCircuitBreaker.activeCooldown(t0))
    }

    private fun makeUnknownException(message: String, cause: Throwable): com.google.firebase.ai.type.UnknownException {
        val ctor = com.google.firebase.ai.type.UnknownException::class.java
            .getDeclaredConstructor(String::class.java, Throwable::class.java)
        ctor.isAccessible = true
        return ctor.newInstance(message, cause)
    }

    @Test
    fun `circuit breaker unwraps UnknownException causes and pauses on App Check and transport errors`() {
        val t0 = 2_000_000L
        val appCheckUnknown = makeUnknownException(
            "Something unexpected happened.",
            IllegalStateException("Too many attempts")
        )
        val chain = AiCircuitBreaker.extractCauseChainText(appCheckUnknown)
        assertTrue(chain.contains("UnknownException: Something unexpected happened."))
        assertTrue(chain.contains("IllegalStateException: Too many attempts"))

        AiCircuitBreaker.recordFailure(appCheckUnknown, nowMs = t0)
        val cd1 = AiCircuitBreaker.activeCooldown(t0 + 1_000L)
        assertNotNull(cd1)
        assertTrue(cd1!!.isAppCheckError)
        assertEquals(AiCircuitBreaker.APP_CHECK_COOLDOWN_MS, cd1.untilMs - t0)

        AiCircuitBreaker.clear()
        val offlineUnknown = makeUnknownException(
            "Something unexpected happened.",
            java.net.UnknownHostException("offline")
        )
        AiCircuitBreaker.recordFailure(offlineUnknown, nowMs = t0)
        val cd2 = AiCircuitBreaker.activeCooldown(t0 + 1_000L)
        assertNotNull(cd2)
        assertFalse(cd2!!.isAppCheckError)
        assertEquals(AiCircuitBreaker.RATE_LIMIT_COOLDOWN_MS, cd2.untilMs - t0)

        AiCircuitBreaker.clear()
        val streamJsonUnknown = makeUnknownException(
            "Something unexpected happened.",
            IllegalStateException("JsonDecodingException: Expected end of the object '}', but had 'EOF' instead at path: $ JSON input: {}")
        )
        AiCircuitBreaker.recordFailure(
            streamJsonUnknown,
            message = "Something unexpected happened. (JsonDecodingException: Expected end of the object '}', but had 'EOF' instead at path: $ JSON input: {}) — Client App Check token is valid.",
            nowMs = t0
        )
        val cd3 = AiCircuitBreaker.activeCooldown(t0 + 1_000L)
        assertNotNull(cd3)
        assertFalse("Stream JsonDecodingException must NOT be classified as App Check cooldown", cd3!!.isAppCheckError)
        assertEquals(AiCircuitBreaker.RATE_LIMIT_COOLDOWN_MS, cd3.untilMs - t0)
    }

    @Test
    fun `AiSignalStore isolates users and deduplicates signal and lifecycle notifications across service instances`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val userAView = AiSignalStore(app, "user_alpha")
        val userAService = AiSignalStore(app, "user_alpha")
        val userB = AiSignalStore(app, "user_beta")

        val snap = makeApprovedSnapshot("EURUSD")
        val plan = snap.signalPlan!!
        val sigFp = AiSafetyValidator.buildSignalFingerprint("EURUSD", plan.direction, plan.entryMid, plan.stopLoss, plan.takeProfit1)

        userAView.saveSnapshot(snap)
        assertEquals(1, userAService.loadHistory().size)
        assertEquals(0, userB.loadHistory().size)

        // First notification allowed, second blocked across ViewModel & MarketMonitorService instances
        assertTrue(userAView.markSignalNotificationSent(sigFp))
        assertFalse(userAService.markSignalNotificationSent(sigFp))
        // User B remains strictly isolated
        assertTrue(userB.markSignalNotificationSent(sigFp))

        // Lifecycle transition dedup
        assertTrue(userAService.markLifecycleNotificationSent(snap.id, AiSignalLifecycleStatus.ENTRY_REACHED))
        assertFalse(userAView.markLifecycleNotificationSent(snap.id, AiSignalLifecycleStatus.ENTRY_REACHED))
        assertTrue(userAView.markLifecycleNotificationSent(snap.id, AiSignalLifecycleStatus.TP1_REACHED))
    }

    @Test
    fun `all 8 lifecycle states transition properly for SELL setup`() {
        var snap = makeApprovedSnapshot(
            symbol = "GBPUSD",
            decision = "SELL",
            entryMid = 1.30000,
            sl = 1.30200,
            tp1 = 1.29800,
            tp2 = 1.29500
        )
        assertEquals(AiSignalLifecycleStatus.WAITING_FOR_ENTRY, snap.lifecycleStatus)
        assertEquals(AiSignalLifecycleStatus.INVALIDATED, AiSafetyValidator.evaluateLifecycleTransition(snap, 1.30250, openWeekdayMs + 60_000L))
        assertEquals(AiSignalLifecycleStatus.EXPIRED, AiSafetyValidator.evaluateLifecycleTransition(snap, 1.29500, snap.expiresAtMs + 1L))
        assertEquals(AiSignalLifecycleStatus.ENTRY_REACHED, AiSafetyValidator.evaluateLifecycleTransition(snap, 1.30000, openWeekdayMs + 60_000L))

        snap = snap.copy(lifecycleStatus = AiSignalLifecycleStatus.ENTRY_REACHED)
        assertEquals(AiSignalLifecycleStatus.TP1_REACHED, AiSafetyValidator.evaluateLifecycleTransition(snap, 1.29790, openWeekdayMs + 60_000L))
        assertEquals(AiSignalLifecycleStatus.SL_REACHED, AiSafetyValidator.evaluateLifecycleTransition(snap, 1.30210, openWeekdayMs + 60_000L))

        snap = snap.copy(lifecycleStatus = AiSignalLifecycleStatus.TP1_REACHED)
        assertEquals(AiSignalLifecycleStatus.BREAKEVEN, AiSafetyValidator.evaluateLifecycleTransition(snap, 1.30010, openWeekdayMs + 60_000L))
        assertEquals(AiSignalLifecycleStatus.TP2_REACHED, AiSafetyValidator.evaluateLifecycleTransition(snap, 1.29490, openWeekdayMs + 60_000L))
    }

    @Test
    fun `three-timeframe hierarchy strictly rejects invalid or duplicate ordering`() {
        val badCfg = MtfConfig(directionTf = Timeframe.H1, middleTf = Timeframe.H4, entryTf = Timeframe.M15)
        val res = AiSafetyValidator.validate(
            symbol = "EURUSD",
            config = badCfg,
            dtfCandles = makeCandles(),
            etfCandles = makeCandles(),
            cetfCandles = makeCandles(),
            decision = AiDecision.BUY,
            dtfBias = com.example.data.model.MarketBias.BULLISH,
            etfBias = com.example.data.model.MarketBias.BULLISH,
            cetfBias = com.example.data.model.MarketBias.BULLISH,
            entryLow = 1.1649,
            entryHigh = 1.1651,
            entryMid = 1.1650,
            stopLoss = 1.1630,
            takeProfit1 = 1.1670,
            takeProfit2 = 1.1690,
            annotations = emptyList(),
            quote = null,
            isAiGenerated = true,
            minRiskReward = 2.0,
            nowMs = openWeekdayMs
        )
        assertFalse(res.approved)
        assertTrue(res.rejectionReasons.any { it.contains("3-TF Hierarchy") })
    }

    @Test
    fun `independent watchlist pairs produce unique candle-close fingerprints`() {
        val d = makeCandles(stepMs = 4 * 3_600_000L)
        val m = makeCandles(stepMs = 3_600_000L)
        val e = makeCandles(stepMs = 15 * 60_000L)
        val fpEur = GeminiSmcEngine.buildCandleCloseFingerprint("EURUSD", defaultCfg, d, m, e)
        val fpXau = GeminiSmcEngine.buildCandleCloseFingerprint("XAUUSD", defaultCfg, d, m, e)
        val fpBtc = GeminiSmcEngine.buildCandleCloseFingerprint("BTCUSDT", defaultCfg, d, m, e)
        assertNotEquals(fpEur, fpXau)
        assertNotEquals(fpXau, fpBtc)
        assertNotEquals(fpEur, fpBtc)
    }

}
