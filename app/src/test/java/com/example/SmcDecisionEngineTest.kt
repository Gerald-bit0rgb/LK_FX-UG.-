package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.core.SignalNotificationHelper
import com.example.data.local.PreferencesStore
import com.example.data.local.SignalStore
import com.example.data.model.BreakMethod
import com.example.data.model.Candle
import com.example.data.model.FeedStatus
import com.example.data.model.FvgZone
import com.example.data.model.MarketBias
import com.example.data.model.MarketQuote
import com.example.data.model.MitigationStatus
import com.example.data.model.MtfConfig
import com.example.data.model.OrderBlock
import com.example.data.model.SignalDecision
import com.example.data.model.SignalLifecycleStatus
import com.example.data.model.SmcAnalysisResult
import com.example.data.model.SpreadGuardConfig
import com.example.data.model.StructureEvent
import com.example.data.model.StructureEventType
import com.example.data.model.StructureTier
import com.example.data.model.Timeframe
import com.example.domain.engine.SignalSafetyValidator
import com.example.domain.engine.SmcDecisionEngine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SmcDecisionEngineTest {

    private val baseNowMs = 1_760_000_000_000L
    private val defaultCfg = MtfConfig(Timeframe.H4, Timeframe.H1, Timeframe.M15, minRiskReward = 1.5)

    private fun buildClosedCandles(
        count: Int,
        basePrice: Double = 1.08000,
        stepMs: Long = 15 * 60_000L,
        endTimeMs: Long = baseNowMs - 60_000L,
        lowOverride: (Int) -> Double? = { null },
        highOverride: (Int) -> Double? = { null },
        closeOverride: (Int) -> Double? = { null },
        closedOverride: (Int) -> Boolean = { true }
    ): List<Candle> {
        val start = endTimeMs - count * stepMs
        return (0 until count).map { i ->
            val openMs = start + i * stepMs
            val closeMs = openMs + stepMs - 1L
            val o = basePrice
            val c = closeOverride(i) ?: (basePrice + 0.00020)
            val l = lowOverride(i) ?: (minOf(o, c) - 0.00010)
            val h = highOverride(i) ?: (maxOf(o, c) + 0.00010)
            Candle(
                openTimeMs = openMs,
                closeTimeMs = closeMs,
                open = o.coerceIn(l, h),
                high = h,
                low = l,
                close = c.coerceIn(l, h),
                volume = 100.0,
                closed = closedOverride(i)
            )
        }
    }

    private fun makeSmcResult(
        symbol: String,
        tf: String,
        bias: MarketBias,
        fvgZones: List<FvgZone> = emptyList(),
        obs: List<OrderBlock> = emptyList(),
        events: List<StructureEvent> = emptyList(),
        lastClosedIdx: Int = 34,
        atr: Double = 0.00100,
        currentPrice: Double = 1.08110
    ): SmcAnalysisResult = SmcAnalysisResult(
        symbol = symbol,
        timeframe = tf,
        analyzedAtMs = baseNowMs,
        lastCandleTimeMs = baseNowMs - 60_000L,
        currentPrice = currentPrice,
        bias = bias,
        externalSwings = emptyList(),
        internalSwings = emptyList(),
        structureEvents = events,
        fvgs = fvgZones,
        orderBlocks = obs,
        liquidityLevels = emptyList(),
        sweeps = emptyList(),
        premiumDiscount = null,
        displacements = emptyList(),
        consolidation = bias == MarketBias.RANGING,
        atrValue = atr,
        lastClosedCandleIndex = lastClosedIdx,
        summaryExplanation = "$tf $bias structure"
    )

    private fun makeHtfBullOb(tf: String = "H1"): OrderBlock = OrderBlock(
        id = "ob_bull_1",
        direction = MarketBias.BULLISH,
        originIndex = 5,
        timestampMs = baseNowMs - 12 * 3_600_000L,
        timeframe = tf,
        upper = 1.08050,
        lower = 1.07850,
        relatedBreakId = "brk_1",
        relatedBreakLabel = "BOS",
        mitigation = MitigationStatus.UNMITIGATED
    )

    private fun makeHtfBearOb(tf: String = "H1"): OrderBlock = OrderBlock(
        id = "ob_bear_1",
        direction = MarketBias.BEARISH,
        originIndex = 5,
        timestampMs = baseNowMs - 12 * 3_600_000L,
        timeframe = tf,
        upper = 1.08250,
        lower = 1.08050,
        relatedBreakId = "brk_2",
        relatedBreakLabel = "BOS",
        mitigation = MitigationStatus.UNMITIGATED
    )

    private fun makeEvent(
        id: String,
        type: StructureEventType,
        dir: MarketBias,
        level: Double = 1.08050,
        breakPx: Double = 1.08120,
        idx: Int = 18,
        ts: Long = baseNowMs - 30 * 60_000L,
        tf: String = "M15"
    ): StructureEvent = StructureEvent(
        id = id,
        type = type,
        direction = dir,
        tier = StructureTier.INTERNAL,
        levelPrice = level,
        breakPrice = breakPx,
        breakCandleIndex = idx,
        brokenSwingIndex = idx - 3,
        timestampMs = ts,
        timeframe = tf,
        method = BreakMethod.CANDLE_CLOSE,
        explanation = "$dir $type at $level"
    )

    private fun liveQuote(symbol: String = "EURUSD", price: Double = 1.08120, spread: Double = 0.00010): MarketQuote =
        MarketQuote(
            symbol = symbol,
            price = price,
            bid = price - spread / 2.0,
            ask = price + spread / 2.0,
            spread = spread,
            providerName = "OANDA",
            feedStatus = FeedStatus.LIVE,
            updatedAtMs = baseNowMs
        )

    @Test
    fun `approves valid BUY signal on closed-candle CETF CHoCH after HTF PD array tap`() {
        val dtfCandles = buildClosedCandles(35, stepMs = 4 * 3_600_000L)
        val etfCandles = buildClosedCandles(35, stepMs = 3_600_000L)
        val cetfCandles = buildClosedCandles(
            35,
            basePrice = 1.08100,
            lowOverride = { if (it == 31) 1.07950 else null },
            highOverride = { if (it == 33) 1.08200 else null },
            closeOverride = { if (it == 33) 1.08160 else 1.08110 }
        )

        val dtfSmc = makeSmcResult("EURUSD", "H4", MarketBias.BULLISH)
        val etfSmc = makeSmcResult("EURUSD", "H1", MarketBias.BULLISH, obs = listOf(makeHtfBullOb("H1")))
        val cetfSmc = makeSmcResult(
            "EURUSD", "M15", MarketBias.BULLISH,
            events = listOf(makeEvent("choch_1", StructureEventType.CHOCH, MarketBias.BULLISH, idx = 33, ts = cetfCandles[33].closeTimeMs))
        )

        val snap = SmcDecisionEngine.evaluateAnalyzed(
            symbol = "EURUSD",
            config = defaultCfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = cetfCandles,
            dtfSmc = dtfSmc,
            etfSmc = etfSmc,
            cetfSmc = cetfSmc,
            quote = liveQuote(price = 1.08120, spread = 0.00010),
            nowMs = baseNowMs
        )

        assertTrue("Expected approved BUY signal, got rejections=${snap.rejectionReasons}", snap.isApprovedSignal)
        assertEquals(SignalDecision.BUY, snap.decision)
        assertEquals(StructureEventType.CHOCH, snap.confirmationEventType)
        assertNotNull(snap.htfPdArrayInteraction)
        assertNotNull(snap.signalPlan)
        val plan = snap.signalPlan!!
        assertTrue(plan.stopLoss < plan.entryMid && plan.entryMid < plan.takeProfit1 && plan.takeProfit1 < plan.takeProfit2)
        assertTrue(plan.calculatedRrTp2 >= 1.5)
    }

    @Test
    fun `approves valid SELL signal on closed-candle CETF MSS after HTF PD array tap`() {
        val dtfCandles = buildClosedCandles(35, stepMs = 4 * 3_600_000L)
        val etfCandles = buildClosedCandles(35, stepMs = 3_600_000L)
        val cetfCandles = buildClosedCandles(
            35,
            basePrice = 1.08000,
            highOverride = { if (it == 30) 1.08120 else null },
            lowOverride = { if (it == 33) 1.07850 else null },
            closeOverride = { if (it == 33) 1.07890 else 1.07980 }
        )

        val dtfSmc = makeSmcResult("EURUSD", "H4", MarketBias.BEARISH)
        val etfSmc = makeSmcResult("EURUSD", "H1", MarketBias.BEARISH, obs = listOf(makeHtfBearOb("H1")))
        val cetfSmc = makeSmcResult(
            "EURUSD", "M15", MarketBias.BEARISH,
            events = listOf(makeEvent("mss_1", StructureEventType.MSS, MarketBias.BEARISH, level = 1.07950, breakPx = 1.07890, idx = 33, ts = cetfCandles[33].closeTimeMs))
        )

        val snap = SmcDecisionEngine.evaluateAnalyzed(
            symbol = "EURUSD",
            config = defaultCfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = cetfCandles,
            dtfSmc = dtfSmc,
            etfSmc = etfSmc,
            cetfSmc = cetfSmc,
            quote = liveQuote(price = 1.07950, spread = 0.00010),
            nowMs = baseNowMs
        )

        assertTrue("Expected approved SELL signal, got rejections=${snap.rejectionReasons}", snap.isApprovedSignal)
        assertEquals(SignalDecision.SELL, snap.decision)
        assertEquals(StructureEventType.MSS, snap.confirmationEventType)
        val plan = snap.signalPlan!!
        assertTrue(plan.stopLoss > plan.entryMid && plan.entryMid > plan.takeProfit1 && plan.takeProfit1 > plan.takeProfit2)
    }

    @Test
    fun `rejects BOS-only confirmation on CETF`() {
        val dtfCandles = buildClosedCandles(35, stepMs = 4 * 3_600_000L)
        val etfCandles = buildClosedCandles(35, stepMs = 3_600_000L)
        val cetfCandles = buildClosedCandles(35, basePrice = 1.08100, lowOverride = { if (it == 31) 1.07950 else null })

        val snap = SmcDecisionEngine.evaluateAnalyzed(
            symbol = "EURUSD",
            config = defaultCfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = cetfCandles,
            dtfSmc = makeSmcResult("EURUSD", "H4", MarketBias.BULLISH),
            etfSmc = makeSmcResult("EURUSD", "H1", MarketBias.BULLISH, obs = listOf(makeHtfBullOb("H1"))),
            cetfSmc = makeSmcResult("EURUSD", "M15", MarketBias.BULLISH, events = listOf(makeEvent("bos_1", StructureEventType.BOS, MarketBias.BULLISH, idx = 33, ts = cetfCandles[33].closeTimeMs))),
            quote = liveQuote(),
            nowMs = baseNowMs
        )

        assertFalse("BOS alone must NEVER qualify", snap.isApprovedSignal)
        assertEquals(SignalDecision.WAIT, snap.decision)
        assertNull(snap.signalPlan)
    }

    @Test
    fun `rejects CETF-local PD array without HTF DTF or ETF interaction`() {
        val dtfCandles = buildClosedCandles(35, stepMs = 4 * 3_600_000L)
        val etfCandles = buildClosedCandles(35, stepMs = 3_600_000L)
        val cetfCandles = buildClosedCandles(35, basePrice = 1.08500) // far above HTF OB [1.0785..1.0805]

        val localOb = makeHtfBullOb("M15").copy(lower = 1.08450, upper = 1.08550)
        val snap = SmcDecisionEngine.evaluateAnalyzed(
            symbol = "EURUSD",
            config = defaultCfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = cetfCandles,
            dtfSmc = makeSmcResult("EURUSD", "H4", MarketBias.BULLISH),
            etfSmc = makeSmcResult("EURUSD", "H1", MarketBias.BULLISH, obs = listOf(makeHtfBullOb("H1"))),
            cetfSmc = makeSmcResult(
                "EURUSD", "M15", MarketBias.BULLISH,
                obs = listOf(localOb),
                events = listOf(makeEvent("choch_local", StructureEventType.CHOCH, MarketBias.BULLISH, idx = 33, ts = cetfCandles[33].closeTimeMs))
            ),
            quote = liveQuote(price = 1.08510),
            nowMs = baseNowMs
        )

        assertFalse("CETF-local PD array alone must not qualify", snap.isApprovedSignal)
        assertNull(snap.htfPdArrayInteraction)
        assertNull(snap.signalPlan)
    }

    @Test
    fun `rejects DTF and ETF disagreement or ranging bias`() {
        val dtfCandles = buildClosedCandles(35, stepMs = 4 * 3_600_000L)
        val etfCandles = buildClosedCandles(35, stepMs = 3_600_000L)
        val cetfCandles = buildClosedCandles(35, basePrice = 1.08100, lowOverride = { if (it == 31) 1.07950 else null })

        val mismatch = SmcDecisionEngine.evaluateAnalyzed(
            symbol = "EURUSD",
            config = defaultCfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = cetfCandles,
            dtfSmc = makeSmcResult("EURUSD", "H4", MarketBias.BULLISH),
            etfSmc = makeSmcResult("EURUSD", "H1", MarketBias.BEARISH, obs = listOf(makeHtfBullOb("H1"))),
            cetfSmc = makeSmcResult("EURUSD", "M15", MarketBias.BULLISH),
            quote = liveQuote(),
            nowMs = baseNowMs
        )
        assertFalse(mismatch.isApprovedSignal)
        assertEquals(SignalDecision.WAIT, mismatch.decision)

        val ranging = SmcDecisionEngine.evaluateAnalyzed(
            symbol = "EURUSD",
            config = defaultCfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = cetfCandles,
            dtfSmc = makeSmcResult("EURUSD", "H4", MarketBias.RANGING),
            etfSmc = makeSmcResult("EURUSD", "H1", MarketBias.RANGING),
            cetfSmc = makeSmcResult("EURUSD", "M15", MarketBias.BULLISH),
            quote = liveQuote(),
            nowMs = baseNowMs
        )
        assertFalse(ranging.isApprovedSignal)
        assertEquals(SignalDecision.NO_TRADE, ranging.decision)
    }

    @Test
    fun `rejects stale candles and wide spread relative to risk`() {
        val dtfCandles = buildClosedCandles(35, stepMs = 4 * 3_600_000L)
        val etfCandles = buildClosedCandles(35, stepMs = 3_600_000L)
        val staleCetf = buildClosedCandles(
            35,
            basePrice = 1.08100,
            endTimeMs = baseNowMs - 6 * 3_600_000L, // 6h old on M15 -> stale!
            lowOverride = { if (it == 31) 1.07950 else null }
        )

        val staleSnap = SmcDecisionEngine.evaluateAnalyzed(
            symbol = "EURUSD",
            config = defaultCfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = staleCetf,
            dtfSmc = makeSmcResult("EURUSD", "H4", MarketBias.BULLISH),
            etfSmc = makeSmcResult("EURUSD", "H1", MarketBias.BULLISH, obs = listOf(makeHtfBullOb("H1"))),
            cetfSmc = makeSmcResult("EURUSD", "M15", MarketBias.BULLISH, events = listOf(makeEvent("choch_stale", StructureEventType.CHOCH, MarketBias.BULLISH, idx = 33, ts = staleCetf[33].closeTimeMs))),
            quote = liveQuote(),
            nowMs = baseNowMs
        )
        assertFalse("Stale CETF candles must be rejected", staleSnap.isApprovedSignal)
        assertTrue(staleSnap.rejectionReasons.any { it.contains("stale", ignoreCase = true) })

        val freshCetf = buildClosedCandles(
            35,
            basePrice = 1.08100,
            lowOverride = { if (it == 31) 1.07950 else null },
            closeOverride = { if (it == 33) 1.08160 else 1.08110 }
        )
        val wideSpreadSnap = SmcDecisionEngine.evaluateAnalyzed(
            symbol = "EURUSD",
            config = defaultCfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = freshCetf,
            dtfSmc = makeSmcResult("EURUSD", "H4", MarketBias.BULLISH),
            etfSmc = makeSmcResult("EURUSD", "H1", MarketBias.BULLISH, obs = listOf(makeHtfBullOb("H1"))),
            cetfSmc = makeSmcResult("EURUSD", "M15", MarketBias.BULLISH, events = listOf(makeEvent("choch_ws", StructureEventType.CHOCH, MarketBias.BULLISH, idx = 33, ts = freshCetf[33].closeTimeMs))),
            quote = liveQuote(price = 1.08120, spread = 0.00200), // spread huge relative to risk
            nowMs = baseNowMs
        )
        assertFalse("Excessive spread relative to risk must be rejected", wideSpreadSnap.isApprovedSignal)
        assertTrue(wideSpreadSnap.rejectionReasons.any { it.contains("spread", ignoreCase = true) })
    }

    @Test
    fun `prevents duplicate notifications for the same CETF event key while allowing distinct events`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val store = SignalStore(ctx, "dedup_test_${System.nanoTime()}")
        val key1 = SignalSafetyValidator.buildEventKey("EURUSD", defaultCfg, StructureEventType.CHOCH, 1_000L)
        val key2 = SignalSafetyValidator.buildEventKey("EURUSD", defaultCfg, StructureEventType.MSS, 2_000L)

        assertTrue(store.markSignalNotificationSent(key1))
        assertFalse("Same CETF event key must not alert twice", store.markSignalNotificationSent(key1))
        assertTrue("Distinct new CETF event key must alert once", store.markSignalNotificationSent(key2))
    }

    @Test
    fun `evaluates full lifecycle transitions and expiry accurately`() {
        val dtfCandles = buildClosedCandles(35, stepMs = 4 * 3_600_000L)
        val etfCandles = buildClosedCandles(35, stepMs = 3_600_000L)
        val cetfCandles = buildClosedCandles(
            35,
            basePrice = 1.08100,
            lowOverride = { if (it == 31) 1.07950 else null },
            closeOverride = { if (it == 33) 1.08160 else 1.08110 }
        )
        val base = SmcDecisionEngine.evaluateAnalyzed(
            symbol = "EURUSD",
            config = defaultCfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = cetfCandles,
            dtfSmc = makeSmcResult("EURUSD", "H4", MarketBias.BULLISH),
            etfSmc = makeSmcResult("EURUSD", "H1", MarketBias.BULLISH, obs = listOf(makeHtfBullOb("H1"))),
            cetfSmc = makeSmcResult("EURUSD", "M15", MarketBias.BULLISH, events = listOf(makeEvent("choch_lc", StructureEventType.CHOCH, MarketBias.BULLISH, idx = 33, ts = cetfCandles[33].closeTimeMs))),
            quote = liveQuote(price = 1.08120, spread = 0.00010),
            nowMs = baseNowMs
        )
        assertTrue(base.isApprovedSignal)
        val plan = base.signalPlan!!

        // Expiry before entry
        assertEquals(
            SignalLifecycleStatus.EXPIRED,
            SignalSafetyValidator.evaluateLifecycleTransition(base, livePrice = plan.takeProfit1, nowMs = base.expiresAtMs + 1L)
        )
        // Entry -> TP1 -> Breakeven -> TP2
        assertEquals(
            SignalLifecycleStatus.ENTRY_REACHED,
            SignalSafetyValidator.evaluateLifecycleTransition(base, livePrice = plan.entryMid, nowMs = baseNowMs + 10_000L)
        )
        val entered = base.copy(lifecycleStatus = SignalLifecycleStatus.ENTRY_REACHED)
        assertEquals(
            SignalLifecycleStatus.TP1_REACHED,
            SignalSafetyValidator.evaluateLifecycleTransition(entered, livePrice = plan.takeProfit1, nowMs = baseNowMs + 20_000L)
        )
        val tp1 = base.copy(lifecycleStatus = SignalLifecycleStatus.TP1_REACHED)
        assertEquals(
            SignalLifecycleStatus.BREAKEVEN,
            SignalSafetyValidator.evaluateLifecycleTransition(tp1, livePrice = plan.entryMid, nowMs = baseNowMs + 30_000L)
        )
        assertEquals(
            SignalLifecycleStatus.TP2_REACHED,
            SignalSafetyValidator.evaluateLifecycleTransition(tp1, livePrice = plan.takeProfit2, nowMs = baseNowMs + 40_000L)
        )
        assertEquals(
            SignalLifecycleStatus.SL_REACHED,
            SignalSafetyValidator.evaluateLifecycleTransition(entered, livePrice = plan.stopLoss, nowMs = baseNowMs + 50_000L)
        )
    }

    @Test
    fun `manual watchlist is never deleted when auto scanner updates autoWatchlistSymbols`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val store = PreferencesStore(ctx)

        store.toggleManualWatchlistSymbol("EURUSD")
        store.toggleManualWatchlistSymbol("XAUUSD")
        store.updateAutoWatchlistSymbols(setOf("BTCUSDT", "ETHUSDT"))

        var prefs = store.preferencesFlow.first()
        assertTrue("EURUSD" in prefs.manualWatchlistSymbols)
        assertTrue("XAUUSD" in prefs.manualWatchlistSymbols)
        assertEquals(setOf("BTCUSDT", "ETHUSDT"), prefs.autoWatchlistSymbols)

        // Scanner removes BTCUSDT (no longer aligned) and adds GBPUSD — manual must remain untouched
        store.updateAutoWatchlistSymbols(setOf("ETHUSDT", "GBPUSD"))
        prefs = store.preferencesFlow.first()
        assertTrue("EURUSD" in prefs.manualWatchlistSymbols)
        assertTrue("XAUUSD" in prefs.manualWatchlistSymbols)
        assertFalse("BTCUSDT" in prefs.autoWatchlistSymbols)
        assertTrue("GBPUSD" in prefs.autoWatchlistSymbols)
        assertEquals(prefs.manualWatchlistSymbols + prefs.autoWatchlistSymbols, prefs.watchlistSymbols)
    }

    @Test
    fun `signal notification text contains full DTF ETF CETF plan with zero AI branding`() {
        val dtfCandles = buildClosedCandles(35, stepMs = 4 * 3_600_000L)
        val etfCandles = buildClosedCandles(35, stepMs = 3_600_000L)
        val cetfCandles = buildClosedCandles(
            35,
            basePrice = 1.08100,
            lowOverride = { if (it == 31) 1.07950 else null },
            closeOverride = { if (it == 33) 1.08160 else 1.08110 }
        )
        val snap = SmcDecisionEngine.evaluateAnalyzed(
            symbol = "EURUSD",
            config = defaultCfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = cetfCandles,
            dtfSmc = makeSmcResult("EURUSD", "H4", MarketBias.BULLISH),
            etfSmc = makeSmcResult("EURUSD", "H1", MarketBias.BULLISH, obs = listOf(makeHtfBullOb("H1"))),
            cetfSmc = makeSmcResult("EURUSD", "M15", MarketBias.BULLISH, events = listOf(makeEvent("choch_notif", StructureEventType.CHOCH, MarketBias.BULLISH, idx = 33, ts = cetfCandles[33].closeTimeMs))),
            quote = liveQuote(price = 1.08120, spread = 0.00010),
            nowMs = baseNowMs
        )
        val payload = SignalNotificationHelper.buildSmcSignalNotificationText(snap)
        assertNotNull(payload)
        val (title, shortBody, expanded) = payload!!
        assertTrue(title.contains("EURUSD") && title.contains("BUY"))
        assertTrue(shortBody.startsWith("Entry "))
        assertTrue(shortBody.contains("SL ") && shortBody.contains("TP1 ") && shortBody.contains("TP2 "))
        assertTrue(shortBody.contains("H4") && shortBody.contains("H1") && shortBody.contains("M15"))
        assertTrue(expanded.contains("Entry:") && expanded.contains("SL:") && expanded.contains("TP1:") && expanded.contains("TP2:"))
        assertTrue(expanded.contains("CHoCH", ignoreCase = true))
        assertFalse("Notification must not reference AI/Gemini", (title + shortBody + expanded).contains("Gemini", ignoreCase = true))
        assertFalse("Notification must not reference AI provider", (title + shortBody + expanded).contains("OpenAI", ignoreCase = true))
    }

    @Test
    fun `notification helpers return false when POST_NOTIFICATIONS is not granted`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        org.robolectric.Shadows.shadowOf(app).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)

        assertFalse(SignalNotificationHelper.notifyTestSignalPreview(ctx))
        assertFalse(SignalNotificationHelper.notifyPriceAlert(ctx, "EURUSD", "Alert", "Hit"))
        assertFalse(
            SignalNotificationHelper.notifyOpenTradeMilestone(
                ctx, "t1", "EURUSD", "BUY", "TP1 Hit", 1.085, 1.080, 1.078, 1.085
            )
        )
    }

    @Test
    fun `SignalStore in-memory cache stays consistent across saveSnapshot and updateLifecycle`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val scope = "cache_test_${System.nanoTime()}"
        val store = SignalStore(ctx, scope)

        val dtfCandles = buildClosedCandles(35, stepMs = 4 * 3_600_000L)
        val etfCandles = buildClosedCandles(35, stepMs = 3_600_000L)
        val cetfCandles = buildClosedCandles(
            35,
            basePrice = 1.08100,
            lowOverride = { if (it == 31) 1.07950 else null },
            closeOverride = { if (it == 33) 1.08160 else 1.08110 }
        )
        val snap = SmcDecisionEngine.evaluateAnalyzed(
            symbol = "EURUSD",
            config = defaultCfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = cetfCandles,
            dtfSmc = makeSmcResult("EURUSD", "H4", MarketBias.BULLISH),
            etfSmc = makeSmcResult("EURUSD", "H1", MarketBias.BULLISH, obs = listOf(makeHtfBullOb("H1"))),
            cetfSmc = makeSmcResult("EURUSD", "M15", MarketBias.BULLISH, events = listOf(makeEvent("choch_cache", StructureEventType.CHOCH, MarketBias.BULLISH, idx = 33, ts = cetfCandles[33].closeTimeMs))),
            quote = liveQuote(price = 1.08120, spread = 0.00010),
            nowMs = baseNowMs
        )

        store.saveSnapshot(snap)
        assertEquals(1, store.loadHistory().size)
        store.updateLifecycle(snap.id, SignalLifecycleStatus.ENTRY_REACHED, 1.07950, baseNowMs + 5_000L)
        assertEquals(SignalLifecycleStatus.ENTRY_REACHED, store.loadHistory().first().lifecycleStatus)

        // Clear cache and verify SharedPreferences persistence matches
        SignalStore.clearCacheForScope(scope)
        val reloaded = SignalStore(ctx, scope).loadHistory()
        assertEquals(1, reloaded.size)
        assertEquals(SignalLifecycleStatus.ENTRY_REACHED, reloaded.first().lifecycleStatus)
    }

    @Test
    fun `editable SpreadGuardConfig controls spread threshold, custom spread override, and advisory mode`() {
        val dtfCandles = buildClosedCandles(35, stepMs = 4 * 3_600_000L)
        val etfCandles = buildClosedCandles(35, stepMs = 3_600_000L)
        val cetfCandles = buildClosedCandles(
            35,
            basePrice = 1.08080,
            highOverride = { if (it == 30) 1.08115 else 1.08090 },
            lowOverride = { if (it == 33) 1.07980 else 1.08065 },
            closeOverride = { if (it == 33) 1.08000 else 1.08075 }
        )

        val dtfSmc = makeSmcResult("EURUSD", "H4", MarketBias.BEARISH)
        val etfSmc = makeSmcResult(
            "EURUSD", "H1", MarketBias.BEARISH,
            obs = listOf(makeHtfBearOb("H1").copy(lower = 1.08060, upper = 1.08140))
        )
        val cetfSmc = makeSmcResult(
            "EURUSD", "M15", MarketBias.BEARISH,
            atr = 0.00020,
            events = listOf(
                makeEvent(
                    "choch_sg",
                    StructureEventType.CHOCH,
                    MarketBias.BEARISH,
                    level = 1.08050,
                    breakPx = 1.08000,
                    idx = 33,
                    ts = cetfCandles[33].closeTimeMs
                )
            )
        )
        val quote15 = liveQuote(symbol = "EURUSD", price = 1.08093, spread = 0.00015)

        // With a tight risk (~0.00034), a 0.00015 spread is ~44% of risk:
        // 1) Default SpreadGuard (25%, enabled=true) rejects
        val vDefault = SignalSafetyValidator.validate(
            symbol = "EURUSD",
            config = defaultCfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = cetfCandles,
            decision = SignalDecision.SELL,
            dtfBias = MarketBias.BEARISH,
            etfBias = MarketBias.BEARISH,
            cetfBias = MarketBias.BEARISH,
            htfPdInteraction = SmcDecisionEngine.findHtfPdArrayInteraction(
                SmcDecisionEngine.extractHtfPdArrays(MarketBias.BEARISH, dtfSmc, etfSmc),
                cetfCandles,
                33
            ),
            confirmationEventType = StructureEventType.CHOCH,
            confirmationCandleClosed = true,
            entryLow = 1.08080,
            entryHigh = 1.08090,
            entryMid = 1.08085,
            stopLoss = 1.08119,
            takeProfit1 = 1.08000,
            takeProfit2 = 1.07900,
            quote = quote15,
            minRiskReward = 1.5,
            nowMs = baseNowMs,
            spreadGuard = SpreadGuardConfig()
        )
        assertFalse("Default 25% Spread Guard should reject 44% spread/risk", vDefault.approved)
        assertTrue(vDefault.rejectionReasons.any { it.contains("Spread Guard", ignoreCase = true) })

        // 2) Raising maxSpreadToRiskPct to 50% approves the same setup
        val vRaisedLimit = SignalSafetyValidator.validate(
            symbol = "EURUSD",
            config = defaultCfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = cetfCandles,
            decision = SignalDecision.SELL,
            dtfBias = MarketBias.BEARISH,
            etfBias = MarketBias.BEARISH,
            cetfBias = MarketBias.BEARISH,
            htfPdInteraction = SmcDecisionEngine.findHtfPdArrayInteraction(
                SmcDecisionEngine.extractHtfPdArrays(MarketBias.BEARISH, dtfSmc, etfSmc),
                cetfCandles,
                33
            ),
            confirmationEventType = StructureEventType.CHOCH,
            confirmationCandleClosed = true,
            entryLow = 1.08080,
            entryHigh = 1.08090,
            entryMid = 1.08085,
            stopLoss = 1.08119,
            takeProfit1 = 1.08000,
            takeProfit2 = 1.07900,
            quote = quote15,
            minRiskReward = 1.5,
            nowMs = baseNowMs,
            spreadGuard = SpreadGuardConfig(enabled = true, maxSpreadToRiskPct = 50.0)
        )
        assertTrue("50% limit should approve 44% spread/risk, got ${vRaisedLimit.rejectionReasons}", vRaisedLimit.approved)

        // 3) Custom spread override for EURUSD (0.00005 -> ~14% of risk) approves at default 25%
        val vCustom = SignalSafetyValidator.validate(
            symbol = "EURUSD",
            config = defaultCfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = cetfCandles,
            decision = SignalDecision.SELL,
            dtfBias = MarketBias.BEARISH,
            etfBias = MarketBias.BEARISH,
            cetfBias = MarketBias.BEARISH,
            htfPdInteraction = SmcDecisionEngine.findHtfPdArrayInteraction(
                SmcDecisionEngine.extractHtfPdArrays(MarketBias.BEARISH, dtfSmc, etfSmc),
                cetfCandles,
                33
            ),
            confirmationEventType = StructureEventType.CHOCH,
            confirmationCandleClosed = true,
            entryLow = 1.08080,
            entryHigh = 1.08090,
            entryMid = 1.08085,
            stopLoss = 1.08119,
            takeProfit1 = 1.08000,
            takeProfit2 = 1.07900,
            quote = quote15,
            minRiskReward = 1.5,
            nowMs = baseNowMs,
            spreadGuard = SpreadGuardConfig(
                enabled = true,
                maxSpreadToRiskPct = 25.0,
                useCustomSpread = true,
                customSpreadBySymbol = mapOf("EURUSD" to 0.00005)
            )
        )
        assertTrue("Custom spread override 0.00005 should pass 25% guard", vCustom.approved)

        // 4) Disabling enforcement makes Spread Guard non-blocking advisory
        val vAdvisory = SignalSafetyValidator.validate(
            symbol = "EURUSD",
            config = defaultCfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = cetfCandles,
            decision = SignalDecision.SELL,
            dtfBias = MarketBias.BEARISH,
            etfBias = MarketBias.BEARISH,
            cetfBias = MarketBias.BEARISH,
            htfPdInteraction = SmcDecisionEngine.findHtfPdArrayInteraction(
                SmcDecisionEngine.extractHtfPdArrays(MarketBias.BEARISH, dtfSmc, etfSmc),
                cetfCandles,
                33
            ),
            confirmationEventType = StructureEventType.CHOCH,
            confirmationCandleClosed = true,
            entryLow = 1.08080,
            entryHigh = 1.08090,
            entryMid = 1.08085,
            stopLoss = 1.08119,
            takeProfit1 = 1.08000,
            takeProfit2 = 1.07900,
            quote = quote15.copy(updatedAtMs = baseNowMs - 200_000L), // older than 120s
            minRiskReward = 1.5,
            nowMs = baseNowMs,
            spreadGuard = SpreadGuardConfig(enabled = false, maxQuoteAgeSec = 120)
        )
        assertTrue("Disabled Spread Guard should not block approval", vAdvisory.approved)
        val guardItem = vAdvisory.checks.first { it.name.contains("Spread Guard") }
        assertFalse(guardItem.blocking)

        // 5) Custom maxQuoteAgeSec (300s) accepts a 200s-old quote when enabled=true
        val vExtendedAge = SignalSafetyValidator.validate(
            symbol = "EURUSD",
            config = defaultCfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = cetfCandles,
            decision = SignalDecision.SELL,
            dtfBias = MarketBias.BEARISH,
            etfBias = MarketBias.BEARISH,
            cetfBias = MarketBias.BEARISH,
            htfPdInteraction = SmcDecisionEngine.findHtfPdArrayInteraction(
                SmcDecisionEngine.extractHtfPdArrays(MarketBias.BEARISH, dtfSmc, etfSmc),
                cetfCandles,
                33
            ),
            confirmationEventType = StructureEventType.CHOCH,
            confirmationCandleClosed = true,
            entryLow = 1.08080,
            entryHigh = 1.08090,
            entryMid = 1.08085,
            stopLoss = 1.08119,
            takeProfit1 = 1.08000,
            takeProfit2 = 1.07900,
            quote = quote15.copy(updatedAtMs = baseNowMs - 200_000L),
            minRiskReward = 1.5,
            nowMs = baseNowMs,
            spreadGuard = SpreadGuardConfig(enabled = true, maxSpreadToRiskPct = 50.0, maxQuoteAgeSec = 300)
        )
        assertTrue("Extended quote age 300s should accept 200s-old quote", vExtendedAge.approved)
    }

    @Test
    fun `PreferencesStore persists and reloads editable SpreadGuardConfig`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val store = PreferencesStore(ctx)
        val custom = SpreadGuardConfig(
            enabled = true,
            maxSpreadToRiskPct = 45.0,
            maxQuoteAgeSec = 240,
            useCustomSpread = true,
            defaultCustomSpread = 0.00010,
            customSpreadBySymbol = mapOf("EURUSD" to 0.00005, "XAUUSD" to 0.25)
        )
        store.updateSpreadGuard(custom)
        val reloaded = store.preferencesFlow.first().spreadGuard
        assertEquals(custom.enabled, reloaded.enabled)
        assertEquals(custom.maxSpreadToRiskPct, reloaded.maxSpreadToRiskPct, 0.001)
        assertEquals(custom.maxQuoteAgeSec, reloaded.maxQuoteAgeSec)
        assertEquals(custom.useCustomSpread, reloaded.useCustomSpread)
        assertEquals(custom.defaultCustomSpread, reloaded.defaultCustomSpread, 0.00001)
        assertEquals(0.00005, reloaded.customSpreadBySymbol["EURUSD"] ?: 0.0, 0.000001)
        assertEquals(0.25, reloaded.customSpreadBySymbol["XAUUSD"] ?: 0.0, 0.001)
    }
}
