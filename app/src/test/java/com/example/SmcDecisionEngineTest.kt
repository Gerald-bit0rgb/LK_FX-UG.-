package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.core.SignalNotificationHelper
import com.example.data.local.PreferencesStore
import com.example.data.local.SignalStore
import com.example.data.model.BreakMethod
import com.example.data.model.BreakerBlock
import com.example.data.model.Candle
import com.example.data.model.FeedStatus
import com.example.data.model.FvgZone
import com.example.data.model.MarketBias
import com.example.data.model.MarketQuote
import com.example.data.model.MitigationStatus
import com.example.data.model.MtfConfig
import com.example.data.model.OrderBlock
import com.example.data.model.PdArrayType
import com.example.data.model.PdArrayZoneClass
import com.example.data.model.PremiumDiscountRange
import com.example.data.model.RejectionBlock
import com.example.data.model.SetupStatus
import com.example.data.model.SignalDecision
import com.example.data.model.SignalLifecycleStatus
import com.example.data.model.SmcAnalysisResult
import com.example.data.model.SmcConfig
import com.example.data.model.SpreadGuardConfig
import com.example.data.model.StructureEvent
import com.example.data.model.StructureEventType
import com.example.data.model.StructureTier
import com.example.data.model.SwingPoint
import com.example.data.model.SwingType
import com.example.data.model.Timeframe
import com.example.domain.engine.MtfEngine
import com.example.domain.engine.SignalSafetyValidator
import com.example.domain.engine.SmcDecisionEngine
import com.example.domain.engine.SmcEngine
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

    // Standard ETF dealing range: [1.07500 .. 1.08700] -> 50% equilibrium = 1.08100
    // Discount < 1.08100, Premium > 1.08100
    private val defaultEtfRange = PremiumDiscountRange(
        swingHigh = 1.08700,
        swingLow = 1.07500,
        highTimeMs = baseNowMs - 8 * 3_600_000L,
        lowTimeMs = baseNowMs - 24 * 3_600_000L,
        currentPrice = 1.08020,
        tier = StructureTier.EXTERNAL
    )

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
        bbs: List<BreakerBlock> = emptyList(),
        rbs: List<RejectionBlock> = emptyList(),
        events: List<StructureEvent> = emptyList(),
        premiumDiscount: PremiumDiscountRange? = if (tf == "H1") defaultEtfRange else null,
        lastClosedIdx: Int = 34,
        atr: Double = 0.00100,
        currentPrice: Double = 1.08020
    ): SmcAnalysisResult = SmcAnalysisResult(
        symbol = symbol,
        timeframe = tf,
        analyzedAtMs = baseNowMs,
        lastCandleTimeMs = baseNowMs - 60_000L,
        currentPrice = currentPrice,
        bias = bias,
        externalSwings = premiumDiscount?.let { range ->
            buildList {
                if (range.swingHighIndex >= 0) {
                    add(
                        SwingPoint(
                            index = range.swingHighIndex,
                            timestampMs = range.highTimeMs,
                            price = range.swingHigh,
                            type = SwingType.HIGH,
                            tier = StructureTier.EXTERNAL,
                            confirmed = range.highConfirmed,
                            timeframe = range.timeframe.ifBlank { tf }
                        )
                    )
                }
                if (range.swingLowIndex >= 0) {
                    add(
                        SwingPoint(
                            index = range.swingLowIndex,
                            timestampMs = range.lowTimeMs,
                            price = range.swingLow,
                            type = SwingType.LOW,
                            tier = StructureTier.EXTERNAL,
                            confirmed = range.lowConfirmed,
                            timeframe = range.timeframe.ifBlank { tf }
                        )
                    )
                }
            }
        } ?: emptyList(),
        internalSwings = emptyList(),
        structureEvents = events,
        fvgs = fvgZones,
        orderBlocks = obs,
        breakerBlocks = bbs,
        rejectionBlocks = rbs,
        liquidityLevels = emptyList(),
        sweeps = emptyList(),
        premiumDiscount = premiumDiscount?.let { range ->
            range.copy(
                timeframe = range.timeframe.ifBlank { tf },
                biasContext = range.biasContext.takeIf { it == MarketBias.BULLISH || it == MarketBias.BEARISH } ?: bias
            )
        },
        displacements = emptyList(),
        consolidation = bias == MarketBias.RANGING,
        atrValue = atr,
        lastClosedCandleIndex = lastClosedIdx,
        summaryExplanation = "$tf $bias structure"
    )

    // Strictly below ETF 50% equilibrium (1.08100): [1.07850 .. 1.08050]
    private fun makeHtfBullOb(tf: String = "H1"): OrderBlock = OrderBlock(
        id = "ob_bull_1",
        direction = MarketBias.BULLISH,
        originIndex = 5,
        timestampMs = baseNowMs - 30 * 3_600_000L - 60_000L,
        timeframe = tf,
        upper = 1.08050,
        lower = 1.07850,
        relatedBreakId = "brk_1",
        relatedBreakLabel = "BOS",
        mitigation = MitigationStatus.UNMITIGATED
    )

    // Strictly above ETF 50% equilibrium (1.08100): [1.08150 .. 1.08350]
    private fun makeHtfBearOb(tf: String = "H1"): OrderBlock = OrderBlock(
        id = "ob_bear_1",
        direction = MarketBias.BEARISH,
        originIndex = 5,
        timestampMs = baseNowMs - 30 * 3_600_000L - 60_000L,
        timeframe = tf,
        upper = 1.08350,
        lower = 1.08150,
        relatedBreakId = "brk_2",
        relatedBreakLabel = "BOS",
        mitigation = MitigationStatus.UNMITIGATED
    )

    private fun makeEvent(
        id: String,
        type: StructureEventType,
        dir: MarketBias,
        level: Double = 1.08050,
        breakPx: Double = 1.08080,
        idx: Int = 18,
        ts: Long = baseNowMs - 30 * 60_000L,
        tf: String = "M15"
    ): StructureEvent = StructureEvent(
        id = id,
        type = type,
        direction = dir,
        tier = StructureTier.EXTERNAL,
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
    fun `approves valid BUY signal with bullish DTF, bullish ETF, Discount PD array, and CETF CHoCH inside array`() {
        val dtfCandles = buildClosedCandles(35, stepMs = 4 * 3_600_000L)
        val etfCandles = buildClosedCandles(35, stepMs = 3_600_000L)
        // Confirmation candle index 33 dips into Discount OB [1.07850..1.08050] (low=1.07960) and closes bullish at 1.08090
        val cetfCandles = buildClosedCandles(
            35,
            basePrice = 1.08080,
            lowOverride = { if (it == 33) 1.07960 else null },
            highOverride = { if (it == 33) 1.08120 else null },
            closeOverride = { if (it == 33) 1.08090 else 1.08085 }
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
            quote = liveQuote(price = 1.08090, spread = 0.00010),
            nowMs = baseNowMs
        )

        assertTrue("Expected approved BUY signal, got rejections=${snap.rejectionReasons}", snap.isApprovedSignal)
        assertEquals(SignalDecision.BUY, snap.decision)
        assertEquals(StructureEventType.CHOCH, snap.confirmationEventType)
        assertNotNull(snap.etfDealingRange)
        assertNotNull(snap.htfPdArrayInteraction)
        assertEquals(33, snap.htfPdArrayInteraction!!.candleIndex)
        assertEquals(PdArrayZoneClass.DISCOUNT, snap.htfPdArrayInteraction.pdArray.zoneClassification)
        assertNotNull(snap.signalPlan)
        val plan = snap.signalPlan!!
        assertTrue(plan.stopLoss < plan.entryMid && plan.entryMid < plan.takeProfit1 && plan.takeProfit1 < plan.takeProfit2)
        assertTrue(plan.calculatedRrTp2 >= 1.5)
    }

    @Test
    fun `approves valid SELL signal with bearish DTF, bearish ETF, Premium PD array, and CETF MSS inside array`() {
        val dtfCandles = buildClosedCandles(35, stepMs = 4 * 3_600_000L)
        val etfCandles = buildClosedCandles(35, stepMs = 3_600_000L)
        // Confirmation candle 33 wicks inside Bearish Premium OB [1.08150..1.08350] (high=1.08220) and closes bearish at 1.08080
        val cetfCandles = buildClosedCandles(
            35,
            basePrice = 1.08120,
            highOverride = { if (it == 33) 1.08220 else null },
            lowOverride = { if (it == 33) 1.08050 else null },
            closeOverride = { if (it == 33) 1.08080 else 1.08110 }
        )

        val dtfSmc = makeSmcResult("EURUSD", "H4", MarketBias.BEARISH)
        val etfSmc = makeSmcResult("EURUSD", "H1", MarketBias.BEARISH, obs = listOf(makeHtfBearOb("H1")))
        val cetfSmc = makeSmcResult(
            "EURUSD", "M15", MarketBias.BEARISH,
            events = listOf(makeEvent("mss_1", StructureEventType.MSS, MarketBias.BEARISH, level = 1.08100, breakPx = 1.08080, idx = 33, ts = cetfCandles[33].closeTimeMs))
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
            quote = liveQuote(price = 1.08110, spread = 0.00010),
            nowMs = baseNowMs
        )

        assertTrue("Expected approved SELL signal, got rejections=${snap.rejectionReasons}", snap.isApprovedSignal)
        assertEquals(SignalDecision.SELL, snap.decision)
        assertEquals(StructureEventType.MSS, snap.confirmationEventType)
        assertEquals(PdArrayZoneClass.PREMIUM, snap.htfPdArrayInteraction!!.pdArray.zoneClassification)
        val plan = snap.signalPlan!!
        assertTrue(plan.stopLoss > plan.entryMid && plan.entryMid > plan.takeProfit1 && plan.takeProfit1 > plan.takeProfit2)
    }

    @Test
    fun `rejects bullish PD array located in ETF Premium`() {
        val dtfCandles = buildClosedCandles(35, stepMs = 4 * 3_600_000L)
        val etfCandles = buildClosedCandles(35, stepMs = 3_600_000L)
        // Confirmation candle overlaps [1.08150..1.08350], which is ABOVE ETF equilibrium 1.08100 (Premium!)
        val cetfCandles = buildClosedCandles(
            35,
            basePrice = 1.08200,
            lowOverride = { if (it == 33) 1.08160 else null },
            highOverride = { if (it == 33) 1.08320 else null },
            closeOverride = { if (it == 33) 1.08300 else 1.08210 }
        )

        val bullishObInPremium = makeHtfBullOb("H1").copy(lower = 1.08150, upper = 1.08350)
        val snap = SmcDecisionEngine.evaluateAnalyzed(
            symbol = "EURUSD",
            config = defaultCfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = cetfCandles,
            dtfSmc = makeSmcResult("EURUSD", "H4", MarketBias.BULLISH),
            etfSmc = makeSmcResult("EURUSD", "H1", MarketBias.BULLISH, obs = listOf(bullishObInPremium)),
            cetfSmc = makeSmcResult("EURUSD", "M15", MarketBias.BULLISH, events = listOf(makeEvent("choch_prem", StructureEventType.CHOCH, MarketBias.BULLISH, idx = 33, ts = cetfCandles[33].closeTimeMs))),
            quote = liveQuote(price = 1.08250),
            nowMs = baseNowMs
        )

        assertFalse("Bullish PD array in ETF Premium must be rejected", snap.isApprovedSignal)
        assertEquals(SignalDecision.WAIT, snap.decision)
        assertNull(snap.signalPlan)
        assertTrue(snap.rejectionReasons.any { it.contains("Discount", ignoreCase = true) || it.contains("Premium", ignoreCase = true) })
    }

    @Test
    fun `rejects bearish PD array located in ETF Discount`() {
        val dtfCandles = buildClosedCandles(35, stepMs = 4 * 3_600_000L)
        val etfCandles = buildClosedCandles(35, stepMs = 3_600_000L)
        val cetfCandles = buildClosedCandles(
            35,
            basePrice = 1.07950,
            highOverride = { if (it == 33) 1.08020 else null },
            lowOverride = { if (it == 33) 1.07880 else null },
            closeOverride = { if (it == 33) 1.07900 else 1.07950 }
        )

        val bearishObInDiscount = makeHtfBearOb("H1").copy(lower = 1.07850, upper = 1.08050)
        val snap = SmcDecisionEngine.evaluateAnalyzed(
            symbol = "EURUSD",
            config = defaultCfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = cetfCandles,
            dtfSmc = makeSmcResult("EURUSD", "H4", MarketBias.BEARISH),
            etfSmc = makeSmcResult("EURUSD", "H1", MarketBias.BEARISH, obs = listOf(bearishObInDiscount)),
            cetfSmc = makeSmcResult("EURUSD", "M15", MarketBias.BEARISH, events = listOf(makeEvent("mss_disc", StructureEventType.MSS, MarketBias.BEARISH, idx = 33, ts = cetfCandles[33].closeTimeMs))),
            quote = liveQuote(price = 1.07950),
            nowMs = baseNowMs
        )

        assertFalse("Bearish PD array in ETF Discount must be rejected", snap.isApprovedSignal)
        assertEquals(SignalDecision.WAIT, snap.decision)
        assertNull(snap.signalPlan)
        assertTrue(snap.rejectionReasons.any { it.contains("Premium", ignoreCase = true) || it.contains("Discount", ignoreCase = true) })
    }

    @Test
    fun `rejects PD array crossing equilibrium or located at exact 50 pct equilibrium`() {
        val dtfCandles = buildClosedCandles(35, stepMs = 4 * 3_600_000L)
        val etfCandles = buildClosedCandles(35, stepMs = 3_600_000L)
        val cetfCandles = buildClosedCandles(
            35,
            basePrice = 1.08100,
            lowOverride = { if (it == 33) 1.08020 else null },
            highOverride = { if (it == 33) 1.08180 else null },
            closeOverride = { if (it == 33) 1.08150 else 1.08110 }
        )

        // Equilibrium is 1.08100; [1.08050 .. 1.08150] crosses 50% equilibrium
        val crossingOb = makeHtfBullOb("H1").copy(lower = 1.08050, upper = 1.08150)
        val crossSnap = SmcDecisionEngine.evaluateAnalyzed(
            symbol = "EURUSD",
            config = defaultCfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = cetfCandles,
            dtfSmc = makeSmcResult("EURUSD", "H4", MarketBias.BULLISH),
            etfSmc = makeSmcResult("EURUSD", "H1", MarketBias.BULLISH, obs = listOf(crossingOb)),
            cetfSmc = makeSmcResult("EURUSD", "M15", MarketBias.BULLISH, events = listOf(makeEvent("choch_cross", StructureEventType.CHOCH, MarketBias.BULLISH, idx = 33, ts = cetfCandles[33].closeTimeMs))),
            quote = liveQuote(price = 1.08100),
            nowMs = baseNowMs
        )
        assertFalse("PD array crossing 50% equilibrium must be rejected", crossSnap.isApprovedSignal)
        assertEquals(SignalDecision.WAIT, crossSnap.decision)
        assertNull(crossSnap.signalPlan)
        assertTrue(crossSnap.rejectionReasons.any { it.contains("equilibrium", ignoreCase = true) })

        // Exact 50% equilibrium: upper == 1.08100 (or exact 1.08100..1.08100)
        val exactEqOb = makeHtfBullOb("H1").copy(lower = 1.08020, upper = 1.08100)
        val eqSnap = SmcDecisionEngine.evaluateAnalyzed(
            symbol = "EURUSD",
            config = defaultCfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = cetfCandles,
            dtfSmc = makeSmcResult("EURUSD", "H4", MarketBias.BULLISH),
            etfSmc = makeSmcResult("EURUSD", "H1", MarketBias.BULLISH, obs = listOf(exactEqOb)),
            cetfSmc = makeSmcResult("EURUSD", "M15", MarketBias.BULLISH, events = listOf(makeEvent("choch_eq", StructureEventType.CHOCH, MarketBias.BULLISH, idx = 33, ts = cetfCandles[33].closeTimeMs))),
            quote = liveQuote(price = 1.08100),
            nowMs = baseNowMs
        )
        assertFalse("PD array at exact 50% equilibrium must be rejected", eqSnap.isApprovedSignal)
        assertEquals(SignalDecision.WAIT, eqSnap.decision)
        assertNull(eqSnap.signalPlan)
        assertTrue(eqSnap.rejectionReasons.any { it.contains("equilibrium", ignoreCase = true) })
    }

    @Test
    fun `rejects missing or invalid ETF dealing range and never substitutes DTF dealing range`() {
        val dtfCandles = buildClosedCandles(35, stepMs = 4 * 3_600_000L)
        val etfCandles = buildClosedCandles(35, stepMs = 3_600_000L)
        val cetfCandles = buildClosedCandles(
            35,
            basePrice = 1.08080,
            lowOverride = { if (it == 33) 1.07960 else null },
            closeOverride = { if (it == 33) 1.08090 else 1.08085 }
        )

        // DTF has a wide range making everything look Discount, while ETF dealing range is MISSING (null)
        val dtfWideRange = defaultEtfRange.copy(swingHigh = 1.15000, swingLow = 1.05000)
        val missingEtfSnap = SmcDecisionEngine.evaluateAnalyzed(
            symbol = "EURUSD",
            config = defaultCfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = cetfCandles,
            dtfSmc = makeSmcResult("EURUSD", "H4", MarketBias.BULLISH, premiumDiscount = dtfWideRange),
            etfSmc = makeSmcResult("EURUSD", "H1", MarketBias.BULLISH, obs = listOf(makeHtfBullOb("H1")), premiumDiscount = null),
            cetfSmc = makeSmcResult("EURUSD", "M15", MarketBias.BULLISH, events = listOf(makeEvent("choch_no_etf_pd", StructureEventType.CHOCH, MarketBias.BULLISH, idx = 33, ts = cetfCandles[33].closeTimeMs))),
            quote = liveQuote(),
            nowMs = baseNowMs
        )
        assertFalse("Missing ETF dealing range must not be substituted with DTF dealing range", missingEtfSnap.isApprovedSignal)
        assertEquals(SignalDecision.WAIT, missingEtfSnap.decision)
        assertNull(missingEtfSnap.signalPlan)
        assertTrue(missingEtfSnap.rejectionReasons.any { it.contains("ETF", ignoreCase = true) && it.contains("dealing range", ignoreCase = true) })

        // Verify direct isolation: Bullish ETF OB [1.08150..1.08350] is in ETF Premium (eq=1.08100) even though DTF eq is 1.10000
        val bullishObInEtfPremium = makeHtfBullOb("H1").copy(lower = 1.08150, upper = 1.08350)
        val etfExtracted = SmcDecisionEngine.extractHtfPdArrays(
            direction = MarketBias.BULLISH,
            dtfSmc = makeSmcResult("EURUSD", "H4", MarketBias.BULLISH, premiumDiscount = dtfWideRange),
            etfSmc = makeSmcResult("EURUSD", "H1", MarketBias.BULLISH, obs = listOf(bullishObInEtfPremium), premiumDiscount = defaultEtfRange)
        )
        assertTrue("ETF OB in ETF Premium must be excluded regardless of DTF dealing range", etfExtracted.isEmpty())

        // Verify MtfEngine also ignores DTF dealing range when ETF dealing range is missing
        val mtfNoEtfPd = MtfEngine.analyze(
            symbol = "EURUSD",
            config = defaultCfg.copy(requirePdAlignment = true, requireEtfConfirmation = false),
            dtf = makeSmcResult("EURUSD", "H4", MarketBias.BULLISH, premiumDiscount = dtfWideRange, currentPrice = 1.08020),
            mtf = makeSmcResult("EURUSD", "H1", MarketBias.BULLISH, premiumDiscount = null),
            etf = makeSmcResult("EURUSD", "M15", MarketBias.BULLISH)
        )
        val pdCheck = mtfNoEtfPd.validationChecks.first { it.title.contains("Premium / Discount", ignoreCase = true) }
        assertFalse("MtfEngine must not use DTF dealing range as ETF fallback", pdCheck.passed)
    }

    @Test
    fun `accepts a prior qualifying ETF array interaction followed by external CETF confirmation outside the array`() {
        val dtfCandles = buildClosedCandles(35, stepMs = 4 * 3_600_000L)
        val etfCandles = buildClosedCandles(35, stepMs = 3_600_000L)

        // Bar 30 dips into Discount OB [1.07850..1.08050],
        // Bar 33 (actual CHoCH confirmation candle) trades completely ABOVE the OB [1.08160..1.08240]
        val cetfCandles = buildClosedCandles(
            35,
            basePrice = 1.08180,
            lowOverride = { if (it == 30) 1.07950 else if (it == 33) 1.08160 else 1.08165 },
            highOverride = { if (it == 33) 1.08240 else 1.08200 },
            closeOverride = { if (it == 33) 1.08220 else 1.08185 }
        )

        val snapWithEarlyTap = SmcDecisionEngine.evaluateAnalyzed(
            symbol = "EURUSD",
            config = defaultCfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = cetfCandles,
            dtfSmc = makeSmcResult("EURUSD", "H4", MarketBias.BULLISH),
            etfSmc = makeSmcResult("EURUSD", "H1", MarketBias.BULLISH, obs = listOf(makeHtfBullOb("H1"))),
            cetfSmc = makeSmcResult(
                "EURUSD", "M15", MarketBias.BULLISH,
                events = listOf(makeEvent("choch_late", StructureEventType.CHOCH, MarketBias.BULLISH, idx = 33, ts = cetfCandles[33].closeTimeMs))
            ),
            quote = liveQuote(price = 1.08220),
            nowMs = baseNowMs
        )
        assertTrue("A prior array interaction is sufficient when a later external confirmation closes outside the array", snapWithEarlyTap.isApprovedSignal)
        assertEquals(SignalDecision.BUY, snapWithEarlyTap.decision)
        assertEquals(30, snapWithEarlyTap.htfPdArrayInteraction?.candleIndex)
        assertNotNull(snapWithEarlyTap.signalPlan)

        // Completely outside (neither earlier bar nor confirmation candle ever touched [1.07850..1.08050])
        val allOutsideCandles = buildClosedCandles(
            35,
            basePrice = 1.08250,
            lowOverride = { 1.08200 },
            closeOverride = { 1.08260 }
        )
        val snapAllOutside = SmcDecisionEngine.evaluateAnalyzed(
            symbol = "EURUSD",
            config = defaultCfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = allOutsideCandles,
            dtfSmc = makeSmcResult("EURUSD", "H4", MarketBias.BULLISH),
            etfSmc = makeSmcResult("EURUSD", "H1", MarketBias.BULLISH, obs = listOf(makeHtfBullOb("H1"))),
            cetfSmc = makeSmcResult(
                "EURUSD", "M15", MarketBias.BULLISH,
                events = listOf(makeEvent("choch_out", StructureEventType.CHOCH, MarketBias.BULLISH, idx = 33, ts = allOutsideCandles[33].closeTimeMs))
            ),
            quote = liveQuote(price = 1.08260),
            nowMs = baseNowMs
        )
        assertFalse("Confirmation candle completely outside PD array must be rejected", snapAllOutside.isApprovedSignal)
        assertEquals(SignalDecision.WAIT, snapAllOutside.decision)
        assertNull(snapAllOutside.signalPlan)

        val internalOnly = SmcDecisionEngine.evaluateAnalyzed(
            symbol = "EURUSD",
            config = defaultCfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = cetfCandles,
            dtfSmc = makeSmcResult("EURUSD", "H4", MarketBias.BULLISH),
            etfSmc = makeSmcResult("EURUSD", "H1", MarketBias.BULLISH, obs = listOf(makeHtfBullOb("H1"))),
            cetfSmc = makeSmcResult(
                "EURUSD", "M15", MarketBias.BULLISH,
                events = listOf(
                    makeEvent("internal_choch", StructureEventType.CHOCH, MarketBias.BULLISH, idx = 33, ts = cetfCandles[33].closeTimeMs)
                        .copy(tier = StructureTier.INTERNAL)
                )
            ),
            quote = liveQuote(price = 1.08220),
            nowMs = baseNowMs
        )
        assertFalse("Internal CETF structure must not confirm a signal", internalOnly.isApprovedSignal)
        assertNull(internalOnly.confirmationEventType)
    }

    @Test
    fun `rejects BOS-only confirmation on CETF`() {
        val dtfCandles = buildClosedCandles(35, stepMs = 4 * 3_600_000L)
        val etfCandles = buildClosedCandles(35, stepMs = 3_600_000L)
        val cetfCandles = buildClosedCandles(35, basePrice = 1.08080, lowOverride = { if (it == 33) 1.07960 else null })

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
    fun `rejects unclosed confirmation candle cleanly`() {
        val dtfCandles = buildClosedCandles(35, stepMs = 4 * 3_600_000L)
        val etfCandles = buildClosedCandles(35, stepMs = 3_600_000L)
        val unclosedConfirmCetf = buildClosedCandles(
            35,
            basePrice = 1.08080,
            lowOverride = { if (it == 34) 1.07950 else null },
            highOverride = { if (it == 34) 1.08120 else null },
            closeOverride = { if (it == 34) 1.08100 else 1.08085 },
            closedOverride = { it != 34 } // Latest confirmation bar is still forming!
        )

        val snap = SmcDecisionEngine.evaluateAnalyzed(
            symbol = "EURUSD",
            config = defaultCfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = unclosedConfirmCetf,
            dtfSmc = makeSmcResult("EURUSD", "H4", MarketBias.BULLISH),
            etfSmc = makeSmcResult("EURUSD", "H1", MarketBias.BULLISH, obs = listOf(makeHtfBullOb("H1"))),
            cetfSmc = makeSmcResult(
                "EURUSD", "M15", MarketBias.BULLISH,
                events = listOf(makeEvent("choch_live", StructureEventType.CHOCH, MarketBias.BULLISH, idx = 34, ts = unclosedConfirmCetf[34].closeTimeMs))
            ),
            quote = liveQuote(price = 1.08100),
            nowMs = baseNowMs
        )

        assertFalse("Unclosed confirmation candle must NEVER qualify", snap.isApprovedSignal)
        assertEquals(SignalDecision.WAIT, snap.decision)
        assertNull(snap.signalPlan)
        assertTrue(snap.rejectionReasons.any { it.contains("unclosed", ignoreCase = true) })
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
        val cetfCandles = buildClosedCandles(35, basePrice = 1.08080, lowOverride = { if (it == 33) 1.07960 else null })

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
    fun `recognizes all supported Discount PD-array types FVG IFVG BB RB`() {
        val bullFvg = FvgZone(
            id = "fvg_1", direction = MarketBias.BULLISH, formationIndex = 5,
            timestampMs = baseNowMs - 10 * 3_600_000L, timeframe = "H1",
            upper = 1.07980, lower = 1.07880,
            mitigation = MitigationStatus.UNMITIGATED, mitigationPercent = 0.0
        )
        val bullIfvg = bullFvg.copy(id = "ifvg_1", isInversion = true)
        val bullBb = BreakerBlock(
            id = "bb_1", direction = MarketBias.BULLISH, originIndex = 4,
            timestampMs = baseNowMs - 11 * 3_600_000L, timeframe = "H1",
            upper = 1.07960, lower = 1.07860,
            mitigation = MitigationStatus.UNMITIGATED
        )
        val bullRb = RejectionBlock(
            id = "rb_1", direction = MarketBias.BULLISH, originIndex = 6,
            timestampMs = baseNowMs - 9 * 3_600_000L, timeframe = "H1",
            upper = 1.07940, lower = 1.07840, wickRatio = 0.65,
            mitigation = MitigationStatus.UNMITIGATED
        )
        val etfSmc = makeSmcResult(
            "EURUSD", "H1", MarketBias.BULLISH,
            fvgZones = listOf(bullFvg, bullIfvg),
            bbs = listOf(bullBb),
            rbs = listOf(bullRb)
        )
        val extracted = SmcDecisionEngine.extractHtfPdArrays(
            MarketBias.BULLISH,
            makeSmcResult("EURUSD", "H4", MarketBias.BULLISH),
            etfSmc
        )
        val types = extracted.map { it.type }.toSet()
        assertTrue(PdArrayType.FVG in types)
        assertTrue(PdArrayType.INVERSION_FVG in types)
        assertTrue(PdArrayType.BREAKER_BLOCK in types)
        assertTrue(PdArrayType.REJECTION_BLOCK in types)
        assertTrue(extracted.all { it.zoneClassification == PdArrayZoneClass.DISCOUNT })
    }

    @Test
    fun `rejects stale candles and wide spread relative to risk`() {
        val dtfCandles = buildClosedCandles(35, stepMs = 4 * 3_600_000L)
        val etfCandles = buildClosedCandles(35, stepMs = 3_600_000L)
        val staleCetf = buildClosedCandles(
            35,
            basePrice = 1.08080,
            endTimeMs = baseNowMs - 6 * 3_600_000L, // 6h old on M15 -> stale!
            lowOverride = { if (it == 33) 1.07960 else null },
            closeOverride = { if (it == 33) 1.08090 else 1.08085 }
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
            basePrice = 1.08080,
            lowOverride = { if (it == 33) 1.07960 else null },
            closeOverride = { if (it == 33) 1.08090 else 1.08085 }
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
            quote = liveQuote(price = 1.08090, spread = 0.00200), // spread huge relative to risk
            nowMs = baseNowMs
        )
        assertFalse("Excessive spread relative to risk must be rejected", wideSpreadSnap.isApprovedSignal)
        assertTrue(wideSpreadSnap.rejectionReasons.any { it.contains("spread", ignoreCase = true) })
    }

    @Test
    fun `prevents duplicate notifications and duplicate approval for the same CETF event key`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val store = SignalStore(ctx, "dedup_test_${System.nanoTime()}")
        val key1 = SignalSafetyValidator.buildEventKey("EURUSD", defaultCfg, StructureEventType.CHOCH, 1_000L)
        val key2 = SignalSafetyValidator.buildEventKey("EURUSD", defaultCfg, StructureEventType.MSS, 2_000L)

        assertTrue(store.markSignalNotificationSent(key1))
        assertFalse("Same CETF event key must not alert twice", store.markSignalNotificationSent(key1))
        assertTrue("Distinct new CETF event key must alert once", store.markSignalNotificationSent(key2))

        // Verify engine duplicate prevention blocks already-approved CETF confirmation event
        val dtfCandles = buildClosedCandles(35, stepMs = 4 * 3_600_000L)
        val etfCandles = buildClosedCandles(35, stepMs = 3_600_000L)
        val cetfCandles = buildClosedCandles(
            35,
            basePrice = 1.08080,
            lowOverride = { if (it == 33) 1.07960 else null },
            closeOverride = { if (it == 33) 1.08090 else 1.08085 }
        )
        val evTs = cetfCandles[33].closeTimeMs
        val evKey = SignalSafetyValidator.buildEventKey("EURUSD", defaultCfg, StructureEventType.CHOCH, evTs)
        val dupSnap = SmcDecisionEngine.evaluateAnalyzed(
            symbol = "EURUSD",
            config = defaultCfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = cetfCandles,
            dtfSmc = makeSmcResult("EURUSD", "H4", MarketBias.BULLISH),
            etfSmc = makeSmcResult("EURUSD", "H1", MarketBias.BULLISH, obs = listOf(makeHtfBullOb("H1"))),
            cetfSmc = makeSmcResult("EURUSD", "M15", MarketBias.BULLISH, events = listOf(makeEvent("choch_dup", StructureEventType.CHOCH, MarketBias.BULLISH, idx = 33, ts = evTs))),
            quote = liveQuote(price = 1.08090, spread = 0.00010),
            recentApprovedEventKeys = setOf(evKey),
            nowMs = baseNowMs
        )
        assertFalse("Duplicate confirmation event key must not be approved twice", dupSnap.isApprovedSignal)
        assertTrue(dupSnap.rejectionReasons.any { it.contains("Duplicate", ignoreCase = true) || it.contains("already sent", ignoreCase = true) })
    }

    @Test
    fun `evaluates full lifecycle transitions and expiry accurately`() {
        val dtfCandles = buildClosedCandles(35, stepMs = 4 * 3_600_000L)
        val etfCandles = buildClosedCandles(35, stepMs = 3_600_000L)
        val cetfCandles = buildClosedCandles(
            35,
            basePrice = 1.08080,
            lowOverride = { if (it == 33) 1.07960 else null },
            closeOverride = { if (it == 33) 1.08090 else 1.08085 }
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
            quote = liveQuote(price = 1.08090, spread = 0.00010),
            nowMs = baseNowMs
        )
        assertTrue(base.isApprovedSignal)
        val plan = base.signalPlan!!

        assertEquals(
            SignalLifecycleStatus.EXPIRED,
            SignalSafetyValidator.evaluateLifecycleTransition(base, livePrice = plan.takeProfit1, nowMs = base.expiresAtMs + 1L)
        )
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

        store.updateAutoWatchlistSymbols(setOf("ETHUSDT", "GBPUSD"))
        prefs = store.preferencesFlow.first()
        assertTrue("EURUSD" in prefs.manualWatchlistSymbols)
        assertTrue("XAUUSD" in prefs.manualWatchlistSymbols)
        assertFalse("BTCUSDT" in prefs.autoWatchlistSymbols)
        assertTrue("GBPUSD" in prefs.autoWatchlistSymbols)
        assertEquals(prefs.manualWatchlistSymbols + prefs.autoWatchlistSymbols, prefs.watchlistSymbols)
    }

    @Test
    fun `signal notification text contains the ETF range and prior interaction followed by external CETF confirmation`() {
        val dtfCandles = buildClosedCandles(35, stepMs = 4 * 3_600_000L)
        val etfCandles = buildClosedCandles(35, stepMs = 3_600_000L)
        val cetfCandles = buildClosedCandles(
            35,
            basePrice = 1.08080,
            lowOverride = { if (it == 30 || it == 33) 1.07960 else null },
            closeOverride = { if (it == 33) 1.08090 else 1.08085 }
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
            quote = liveQuote(price = 1.08090, spread = 0.00010),
            nowMs = baseNowMs
        )
        val payload = SignalNotificationHelper.buildSmcSignalNotificationText(snap)
        assertNotNull(payload)
        val (title, shortBody, expanded) = payload!!
        assertTrue(title.contains("EURUSD") && title.contains("BUY"))
        assertTrue(shortBody.startsWith("Entry "))
        assertTrue(shortBody.contains("SL ") && shortBody.contains("TP1 ") && shortBody.contains("TP2 "))
        assertTrue(shortBody.contains("Discount") && shortBody.contains("OB"))
        assertTrue(expanded.contains("Entry:") && expanded.contains("SL:") && expanded.contains("TP1:") && expanded.contains("TP2:"))
        assertTrue(expanded.contains("DTF: H4 Bullish") && expanded.contains("ETF: H1 Bullish") && expanded.contains("CETF: M15"))
        assertTrue(expanded.contains("ETF external dealing range: H") && expanded.contains("EQ 50%"))
        assertTrue(expanded.contains("ETF PD array: OB") && expanded.contains("1.0785") && expanded.contains("1.0805"))
        assertTrue(expanded.contains("ETF-array interaction:") && expanded.contains("CETF confirmation: Closed-candle external CHOCH"))
        assertFalse("Notification must not reference AI/Gemini", (title + shortBody + expanded).contains("Gemini", ignoreCase = true))
        assertFalse("Notification must not reference AI provider", (title + shortBody + expanded).contains("OpenAI", ignoreCase = true))
    }

    @Test
    fun `notification helpers return false when POST_NOTIFICATIONS is not granted`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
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
    fun `SignalStore in-memory cache stays consistent and persists etfDealingRange and zoneClassification`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val scope = "cache_test_${System.nanoTime()}"
        val store = SignalStore(ctx, scope)

        val dtfCandles = buildClosedCandles(35, stepMs = 4 * 3_600_000L)
        val etfCandles = buildClosedCandles(35, stepMs = 3_600_000L)
        val cetfCandles = buildClosedCandles(
            35,
            basePrice = 1.08080,
            lowOverride = { if (it == 33) 1.07960 else null },
            closeOverride = { if (it == 33) 1.08090 else 1.08085 }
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
            quote = liveQuote(price = 1.08090, spread = 0.00010),
            nowMs = baseNowMs
        )

        store.saveSnapshot(snap)
        assertEquals(1, store.loadHistory().size)
        store.updateLifecycle(snap.id, SignalLifecycleStatus.ENTRY_REACHED, 1.07950, baseNowMs + 5_000L)
        assertEquals(SignalLifecycleStatus.ENTRY_REACHED, store.loadHistory().first().lifecycleStatus)

        SignalStore.clearCacheForScope(scope)
        val reloaded = SignalStore(ctx, scope).loadHistory()
        assertEquals(1, reloaded.size)
        val first = reloaded.first()
        assertEquals(SignalLifecycleStatus.ENTRY_REACHED, first.lifecycleStatus)
        assertNotNull(first.etfDealingRange)
        assertEquals(defaultEtfRange.equilibrium, first.etfDealingRange!!.equilibrium, 1e-6)
        assertEquals(PdArrayZoneClass.DISCOUNT, first.htfPdArrayInteraction?.pdArray?.zoneClassification)
    }

    @Test
    fun `editable SpreadGuardConfig controls spread threshold, custom spread override, and advisory mode`() {
        val dtfCandles = buildClosedCandles(35, stepMs = 4 * 3_600_000L)
        val etfCandles = buildClosedCandles(35, stepMs = 3_600_000L)
        // Bar 33 (confirmation bar) overlaps Bearish Premium OB [1.08060..1.08140] (with etfRange eq=1.08000)
        val sgEtfRange = defaultEtfRange.copy(swingHigh = 1.08500, swingLow = 1.07500) // eq = 1.08000
        val cetfCandles = buildClosedCandles(
            35,
            basePrice = 1.08070,
            highOverride = { if (it == 33) 1.08095 else 1.08080 },
            lowOverride = { if (it == 33) 1.07980 else 1.08060 },
            closeOverride = { if (it == 33) 1.08000 else 1.08075 }
        )

        val dtfSmc = makeSmcResult("EURUSD", "H4", MarketBias.BEARISH)
        val etfSmc = makeSmcResult(
            "EURUSD", "H1", MarketBias.BEARISH,
            obs = listOf(makeHtfBearOb("H1").copy(lower = 1.08060, upper = 1.08140)),
            premiumDiscount = sgEtfRange
        )
        val interaction33 = SmcDecisionEngine.findHtfPdArrayInteraction(
            SmcDecisionEngine.extractHtfPdArrays(MarketBias.BEARISH, dtfSmc, etfSmc),
            cetfCandles,
            33
        )
        assertNotNull(interaction33)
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
            htfPdInteraction = interaction33,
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
            spreadGuard = SpreadGuardConfig(),
            etfDealingRange = sgEtfRange,
            confirmationBreakCandleIndex = 33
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
            htfPdInteraction = interaction33,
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
            spreadGuard = SpreadGuardConfig(enabled = true, maxSpreadToRiskPct = 50.0),
            etfDealingRange = sgEtfRange,
            confirmationBreakCandleIndex = 33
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
            htfPdInteraction = interaction33,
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
            ),
            etfDealingRange = sgEtfRange,
            confirmationBreakCandleIndex = 33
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
            htfPdInteraction = interaction33,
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
            spreadGuard = SpreadGuardConfig(enabled = false, maxQuoteAgeSec = 120),
            etfDealingRange = sgEtfRange,
            confirmationBreakCandleIndex = 33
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
            htfPdInteraction = interaction33,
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
            spreadGuard = SpreadGuardConfig(enabled = true, maxSpreadToRiskPct = 50.0, maxQuoteAgeSec = 300),
            etfDealingRange = sgEtfRange,
            confirmationBreakCandleIndex = 33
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

    @Test
    fun `DTF bearish PD array in DTF Premium but ETF Discount is rejected for SELL`() {
        // DTF range [1.07000 .. 1.08400] -> DTF EQ = 1.07700 (so [1.07850 .. 1.08050] is DTF Premium)
        // ETF range [1.07500 .. 1.08700] -> ETF EQ = 1.08100 (so [1.07850 .. 1.08050] is ETF Discount!)
        val dtfRange = PremiumDiscountRange(
            swingHigh = 1.08400,
            swingLow = 1.07000,
            highTimeMs = baseNowMs - 48 * 3_600_000L,
            lowTimeMs = baseNowMs - 12 * 3_600_000L,
            currentPrice = 1.07950,
            tier = StructureTier.EXTERNAL
        )
        val dtfBearObInEtfDiscount = makeHtfBearOb(tf = "H4").copy(
            id = "dtf_ob_bear_wrong_etf_zone",
            lower = 1.07850,
            upper = 1.08050
        )
        val dtfSmc = makeSmcResult(
            "EURUSD", "H4", MarketBias.BEARISH,
            obs = listOf(dtfBearObInEtfDiscount),
            premiumDiscount = dtfRange
        )
        val etfSmc = makeSmcResult("EURUSD", "H1", MarketBias.BEARISH, premiumDiscount = defaultEtfRange)

        val dtfCandles = buildClosedCandles(35, stepMs = 4 * 3_600_000L)
        val etfCandles = buildClosedCandles(35, stepMs = 3_600_000L)
        val cetfCandles = buildClosedCandles(
            35,
            basePrice = 1.07950,
            highOverride = { if (it == 33) 1.08000 else 1.07970 },
            lowOverride = { if (it == 33) 1.07880 else 1.07930 },
            closeOverride = { if (it == 33) 1.07900 else 1.07940 }
        )
        val mssEvent = makeEvent(
            id = "mss_sell_dtf_wrong_zone",
            type = StructureEventType.MSS,
            dir = MarketBias.BEARISH,
            level = 1.07920,
            breakPx = 1.07900,
            idx = 33,
            ts = cetfCandles[33].openTimeMs
        )
        val cetfSmc = makeSmcResult("EURUSD", "M15", MarketBias.BEARISH, events = listOf(mssEvent))

        val extracted = SmcDecisionEngine.extractHtfPdArrays(MarketBias.BEARISH, dtfSmc, etfSmc)
        assertTrue(
            "DTF array in ETF Discount must not qualify for SELL",
            extracted.isEmpty()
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
            quote = liveQuote(price = 1.07940),
            nowMs = baseNowMs
        )
        assertFalse("SELL must not approve when DTF array is in ETF Discount", snap.isApprovedSignal)
        assertTrue(
            "Should explain ETF Discount rejection: ${snap.rejectionReasons}",
            snap.rejectionReasons.any { it.contains("Discount", ignoreCase = true) }
        )
    }

    @Test
    fun `SELL setup with CETF confirmation inside ETF Premium OB is rejected if live price is in ETF Discount`() {
        val dtfCandles = buildClosedCandles(35, stepMs = 4 * 3_600_000L)
        val etfCandles = buildClosedCandles(35, stepMs = 3_600_000L)
        // ETF range [1.07500 .. 1.08700], eq = 1.08100; Bearish OB [1.08150 .. 1.08350] is strictly in ETF Premium.
        // Bar 30 confirms MSS inside the OB, then price drops to 1.07920 (ETF Discount < 1.08100) by bar 34.
        val cetfCandles = buildClosedCandles(
            35,
            basePrice = 1.07950,
            highOverride = { if (it == 30) 1.08240 else 1.07980 },
            lowOverride = { if (it == 30) 1.08060 else 1.07900 },
            closeOverride = { if (it == 30) 1.08080 else 1.07920 }
        )
        val dtfSmc = makeSmcResult("EURUSD", "H4", MarketBias.BEARISH)
        val etfSmc = makeSmcResult(
            "EURUSD", "H1", MarketBias.BEARISH,
            obs = listOf(makeHtfBearOb("H1")),
            premiumDiscount = defaultEtfRange
        )
        val mssEvent = makeEvent(
            id = "mss_sell_price_now_discount",
            type = StructureEventType.MSS,
            dir = MarketBias.BEARISH,
            level = 1.08110,
            breakPx = 1.08080,
            idx = 30,
            ts = cetfCandles[30].openTimeMs
        )
        val cetfSmc = makeSmcResult(
            "EURUSD", "M15", MarketBias.BEARISH,
            events = listOf(mssEvent),
            currentPrice = 1.07920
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
            quote = liveQuote(price = 1.07920),
            nowMs = baseNowMs
        )

        assertFalse("SELL must be rejected when current price/quote is in ETF Discount", snap.isApprovedSignal)
        assertTrue(
            "Rejection should mention ETF Discount: ${snap.rejectionReasons}",
            snap.rejectionReasons.any { it.contains("Discount", ignoreCase = true) }
        )
    }

    @Test
    fun `BUY setup with CETF confirmation inside ETF Discount OB is rejected if live price is in ETF Premium`() {
        val dtfCandles = buildClosedCandles(35, stepMs = 4 * 3_600_000L)
        val etfCandles = buildClosedCandles(35, stepMs = 3_600_000L)
        // ETF range [1.07500 .. 1.08700], eq = 1.08100; Bullish OB [1.07850 .. 1.08050] is strictly in ETF Discount.
        // Bar 30 confirms CHoCH inside OB, then price rallies above 1.08100 to 1.08280 (ETF Premium).
        val cetfCandles = buildClosedCandles(
            35,
            basePrice = 1.08250,
            lowOverride = { if (it == 30) 1.07960 else 1.08220 },
            highOverride = { if (it == 30) 1.08120 else 1.08290 },
            closeOverride = { if (it == 30) 1.08110 else 1.08280 }
        )
        val dtfSmc = makeSmcResult("EURUSD", "H4", MarketBias.BULLISH)
        val etfSmc = makeSmcResult(
            "EURUSD", "H1", MarketBias.BULLISH,
            obs = listOf(makeHtfBullOb("H1")),
            premiumDiscount = defaultEtfRange
        )
        val chochEvent = makeEvent(
            id = "choch_buy_price_now_premium",
            type = StructureEventType.CHOCH,
            dir = MarketBias.BULLISH,
            level = 1.08050,
            breakPx = 1.08110,
            idx = 30,
            ts = cetfCandles[30].openTimeMs
        )
        val cetfSmc = makeSmcResult(
            "EURUSD", "M15", MarketBias.BULLISH,
            events = listOf(chochEvent),
            currentPrice = 1.08280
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
            quote = liveQuote(price = 1.08280),
            nowMs = baseNowMs
        )

        assertFalse("BUY must be rejected when current price/quote is in ETF Premium", snap.isApprovedSignal)
        assertTrue(
            "Rejection should mention ETF Premium: ${snap.rejectionReasons}",
            snap.rejectionReasons.any { it.contains("Premium", ignoreCase = true) }
        )
    }

    @Test
    fun `computeActiveDealingRange anchors bearish swingHigh to highest leg peak instead of trailing minor pivot`() {
        val stepMs = 3_600_000L
        val startMs = baseNowMs - 60 * stepMs
        // With external L=3, R=3:
        // 0..10: rise to 1.0850 (idx 7) -> Swing High
        // 11..15: drop to 1.0810 (idx 12) -> Swing Low
        // 16..20: rally to 1.0880 (idx 18) -> HH
        // 21..25: sell-off to 1.0800 (idx 24) -> Swing Low (breaks 1.0810)
        // 26..32: major Lower High pullback to 1.0860 at idx 29 (confirmed at idx 32)
        // 33..38: minor pause bounce to 1.0818 at idx 35 (confirmed at idx 38, lower than 1.0860)
        // 39..45: bearish BOS breaks 1.0800 down to 1.0772
        val closes = listOf(
            1.0810, 1.0815, 1.0820, 1.0826, 1.0832, 1.0838, 1.0844, 1.0850, 1.0845, 1.0835,
            1.0825, 1.0815, 1.0810, 1.0818, 1.0830, 1.0845, 1.0860, 1.0872, 1.0880, 1.0865,
            1.0848, 1.0832, 1.0818, 1.0808, 1.0800, 1.0812, 1.0826, 1.0840, 1.0852, 1.0860,
            1.0845, 1.0828, 1.0812, 1.0808, 1.0813, 1.0818, 1.0812, 1.0806, 1.0802, 1.0792,
            1.0782, 1.0776, 1.0772, 1.0775, 1.0778
        )
        val candles = closes.mapIndexed { i, c ->
            val openMs = startMs + i * stepMs
            val prev = if (i == 0) c - 0.0002 else closes[i - 1]
            val h = maxOf(prev, c) + if (i == 18 || i == 29) 0.0001 else 0.00004
            val l = minOf(prev, c) - if (i == 24) 0.0001 else 0.00004
            Candle(
                openTimeMs = openMs,
                closeTimeMs = openMs + stepMs - 1L,
                open = prev,
                high = h,
                low = l,
                close = c,
                volume = 100.0,
                closed = true
            )
        }

        val res = SmcEngine.analyze(
            symbol = "EURUSD",
            timeframe = "H1",
            allCandles = candles,
            config = SmcConfig(externalLeftBars = 3, externalRightBars = 3, internalLeftBars = 2, internalRightBars = 2),
            nowMs = baseNowMs
        )

        val pd = res.premiumDiscount
        assertNotNull("Expected valid bearish ETF dealing range", pd)
        assertTrue(
            "Bearish ETF dealing range swingHigh (${pd!!.swingHigh}) should anchor at peak 1.0860, not trailing minor pivot 1.0818",
            pd.swingHigh >= 1.08580
        )
    }
}
