package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
import com.example.data.model.RejectionBlock
import com.example.data.model.PremiumDiscountRange
import com.example.data.model.SignalDecision
import com.example.data.model.SmcAnalysisResult
import com.example.data.model.SmcConfig
import com.example.data.model.SpreadGuardConfig
import com.example.data.model.StructureEvent
import com.example.data.model.StructureEventType
import com.example.data.model.StructureTier
import com.example.data.model.SwingPoint
import com.example.data.model.SwingType
import com.example.data.model.Timeframe
import com.example.data.model.VerificationStatus
import com.example.domain.engine.ChartCoordinateMath
import com.example.domain.engine.EtfDealingRangeAuthority
import com.example.domain.engine.SignalSafetyValidator
import com.example.domain.engine.SmcDecisionEngine
import com.example.domain.engine.SmcEngine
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
class EtfDealingRangeAuthorityTest {

    private val baseNowMs = 1_760_000_000_000L
    private val defaultCfg = MtfConfig(Timeframe.H4, Timeframe.H1, Timeframe.M15, minRiskReward = 1.5)

    private fun buildClosedCandles(
        count: Int,
        basePrice: Double,
        stepMs: Long,
        endTimeMs: Long = baseNowMs - 60_000L,
        highFn: (Int) -> Double = { basePrice + 0.00050 },
        lowFn: (Int) -> Double = { basePrice - 0.00050 },
        closeFn: (Int) -> Double = { basePrice },
        closedFn: (Int) -> Boolean = { true }
    ): List<Candle> {
        val start = endTimeMs - count * stepMs
        return (0 until count).map { i ->
            val openMs = start + i * stepMs
            val closeMs = openMs + stepMs - 1L
            val h = highFn(i)
            val l = lowFn(i)
            val c = closeFn(i).coerceIn(l, h)
            val o = basePrice.coerceIn(l, h)
            Candle(
                openTimeMs = openMs,
                closeTimeMs = closeMs,
                open = o,
                high = h,
                low = l,
                close = c,
                volume = 120.0,
                closed = closedFn(i)
            )
        }
    }

    private fun buildRealBullishEtfSeries(): List<Candle> {
        // Two-wave bullish structure with externalLeftBars=3, externalRightBars=3:
        // Initial swing high @ idx 4 (30.50) -> HL @ idx 10 (low=28.00) -> BOS above 30.50 -> HH @ idx 22 (high=32.50) -> pullback into Discount (29.20)
        val closes = listOf(
            29.0, 29.4, 29.8, 30.1, 30.4, // 0..4 (high @ 4 = 30.55)
            30.0, 29.5, 29.0, 28.6, 28.3, 28.1, // 5..10 (low @ 10 = 28.00)
            28.7, 29.3, 29.9, 30.4, 30.8, 31.2, 31.5, 31.8, 32.0, 32.2, 32.3, 32.4, // 11..22 (high @ 22 = 32.55)
            31.9, 31.5, 31.1, 30.7, 30.3, 29.9, 29.6, 29.3, 29.1, 29.2, 29.1, 29.15, 29.20
        )
        val start = baseNowMs - closes.size * 3_600_000L
        return closes.mapIndexed { i, c ->
            val openMs = start + i * 3_600_000L
            val o = if (i == 0) 28.9 else closes[i - 1]
            val l = if (i == 10) 28.00 else (minOf(o, c) - 0.05)
            val h = when (i) {
                4 -> 30.55
                22 -> 32.55
                else -> maxOf(o, c) + 0.05
            }
            Candle(
                openTimeMs = openMs,
                closeTimeMs = openMs + 3_599_999L,
                open = o.coerceIn(l, h),
                high = h,
                low = l,
                close = c.coerceIn(l, h),
                volume = 150.0,
                closed = true
            )
        }
    }

    private fun buildRealBearishEtfSeries(): List<Candle> {
        // Two-wave bearish structure with externalLeftBars=3, externalRightBars=3:
        // Initial swing low @ idx 4 (29.50) -> LH @ idx 10 (high=32.00) -> BOS below 29.50 -> LL @ idx 22 (low=27.50) -> retracement into Premium (30.80)
        val closes = listOf(
            31.0, 30.6, 30.2, 29.9, 29.6, // 0..4 (low @ 4 = 29.45)
            30.0, 30.5, 31.0, 31.4, 31.7, 31.9, // 5..10 (high @ 10 = 32.00)
            31.3, 30.7, 30.1, 29.6, 29.2, 28.8, 28.5, 28.2, 28.0, 27.8, 27.7, 27.6, // 11..22 (low @ 22 = 27.45)
            28.1, 28.5, 28.9, 29.3, 29.7, 30.1, 30.4, 30.7, 30.9, 30.8, 30.9, 30.85, 30.80
        )
        val start = baseNowMs - closes.size * 3_600_000L
        return closes.mapIndexed { i, c ->
            val openMs = start + i * 3_600_000L
            val o = if (i == 0) 31.1 else closes[i - 1]
            val h = if (i == 10) 32.00 else (maxOf(o, c) + 0.05)
            val l = when (i) {
                4 -> 29.45
                22 -> 27.45
                else -> minOf(o, c) - 0.05
            }
            Candle(
                openTimeMs = openMs,
                closeTimeMs = openMs + 3_599_999L,
                open = o.coerceIn(l, h),
                high = h,
                low = l,
                close = c.coerceIn(l, h),
                volume = 150.0,
                closed = true
            )
        }
    }

    private fun makeVerifiedRange(
        bias: MarketBias,
        etfCandles: List<Candle>,
        lowIdx: Int,
        highIdx: Int,
        currentPrice: Double,
        highConfirmed: Boolean = true,
        lowConfirmed: Boolean = true,
        invalidated: Boolean = false,
        tf: String = "H1"
    ): PremiumDiscountRange = PremiumDiscountRange(
        swingHigh = etfCandles[highIdx].high,
        swingLow = etfCandles[lowIdx].low,
        highTimeMs = etfCandles[highIdx].openTimeMs,
        lowTimeMs = etfCandles[lowIdx].openTimeMs,
        currentPrice = currentPrice,
        tier = StructureTier.EXTERNAL,
        swingHighIndex = highIdx,
        swingLowIndex = lowIdx,
        highConfirmed = highConfirmed,
        lowConfirmed = lowConfirmed,
        timeframe = tf,
        biasContext = bias,
        invalidated = invalidated
    )

    private fun makeBullishRange(
        etfCandles: List<Candle>,
        currentPrice: Double,
        highConfirmed: Boolean = true,
        lowConfirmed: Boolean = true,
        invalidated: Boolean = false,
        tf: String = "H1"
    ): PremiumDiscountRange = makeVerifiedRange(
        MarketBias.BULLISH, etfCandles, lowIdx = 10, highIdx = 22, currentPrice, highConfirmed, lowConfirmed, invalidated, tf
    )

    private fun makeBearishRange(
        etfCandles: List<Candle>,
        currentPrice: Double,
        highConfirmed: Boolean = true,
        lowConfirmed: Boolean = true,
        invalidated: Boolean = false,
        tf: String = "H1"
    ): PremiumDiscountRange = makeVerifiedRange(
        MarketBias.BEARISH, etfCandles, lowIdx = 22, highIdx = 10, currentPrice, highConfirmed, lowConfirmed, invalidated, tf
    )

    private fun makeSmc(
        symbol: String,
        tf: String,
        bias: MarketBias,
        pdRange: PremiumDiscountRange? = null,
        fvgs: List<FvgZone> = emptyList(),
        obs: List<OrderBlock> = emptyList(),
        bbs: List<BreakerBlock> = emptyList(),
        rbs: List<RejectionBlock> = emptyList(),
        events: List<StructureEvent> = emptyList(),
        currentPrice: Double = 29.10,
        lastClosedIdx: Int = 35
    ): SmcAnalysisResult = SmcAnalysisResult(
        symbol = symbol,
        timeframe = tf,
        analyzedAtMs = baseNowMs,
        lastCandleTimeMs = baseNowMs - 60_000L,
        currentPrice = currentPrice,
        bias = bias,
        externalSwings = pdRange?.let { range ->
            listOf(
                SwingPoint(
                    index = range.swingHighIndex,
                    timestampMs = range.highTimeMs,
                    price = range.swingHigh,
                    type = SwingType.HIGH,
                    tier = StructureTier.EXTERNAL,
                    confirmed = range.highConfirmed,
                    timeframe = range.timeframe.ifBlank { tf }
                ),
                SwingPoint(
                    index = range.swingLowIndex,
                    timestampMs = range.lowTimeMs,
                    price = range.swingLow,
                    type = SwingType.LOW,
                    tier = StructureTier.EXTERNAL,
                    confirmed = range.lowConfirmed,
                    timeframe = range.timeframe.ifBlank { tf }
                )
            ).filter { it.index >= 0 }
        } ?: emptyList(),
        internalSwings = emptyList(),
        structureEvents = events,
        fvgs = fvgs,
        orderBlocks = obs,
        rejectionBlocks = rbs,
        breakerBlocks = bbs,
        liquidityLevels = emptyList(),
        sweeps = emptyList(),
        premiumDiscount = pdRange,
        displacements = emptyList(),
        consolidation = false,
        summaryExplanation = "$tf $bias",
        atrValue = 0.25,
        lastClosedCandleIndex = lastClosedIdx
    )

    private fun makeEvent(
        id: String,
        type: StructureEventType,
        dir: MarketBias,
        level: Double,
        breakPx: Double,
        idx: Int,
        ts: Long,
        tf: String = "M15"
    ): StructureEvent = StructureEvent(
        id = id,
        type = type,
        direction = dir,
        tier = StructureTier.EXTERNAL,
        levelPrice = level,
        breakPrice = breakPx,
        breakCandleIndex = idx,
        brokenSwingIndex = (idx - 3).coerceAtLeast(0),
        timestampMs = ts,
        timeframe = tf,
        method = BreakMethod.CANDLE_CLOSE,
        explanation = "$dir $type on $tf"
    )

    private fun makeSpreadSafeQuote(symbol: String, price: Double, spread: Double = 0.01): MarketQuote = MarketQuote(
        symbol = symbol,
        price = price,
        bid = price - spread / 2.0,
        ask = price + spread / 2.0,
        spread = spread,
        providerName = "OANDA",
        feedStatus = FeedStatus.LIVE,
        updatedAtMs = baseNowMs
    )

    // 1. Bullish ETF dealing range selection
    @Test
    fun `01 bullish ETF dealing range selects confirmed low preceding high and computes EQ`() {
        val candles = buildRealBullishEtfSeries()
        val smcCfg = SmcConfig(externalLeftBars = 3, externalRightBars = 3, internalLeftBars = 2, internalRightBars = 2)
        val smc = SmcEngine.analyze("XAGUSD", "H1", candles, smcCfg, baseNowMs)
        val pd = smc.premiumDiscount
        assertNotNull(pd)
        pd!!
        assertEquals(MarketBias.BULLISH, pd.biasContext)
        assertTrue(pd.swingLowIndex in candles.indices && pd.swingHighIndex in candles.indices)
        assertTrue(pd.swingLowIndex < pd.swingHighIndex)
        assertTrue(pd.lowTimeMs < pd.highTimeMs)
        assertEquals((pd.swingHigh + pd.swingLow) / 2.0, pd.equilibrium, 1e-10)
    }

    // 2. Bearish ETF dealing range selection
    @Test
    fun `02 bearish ETF dealing range selects confirmed high preceding low and computes EQ`() {
        val candles = buildRealBearishEtfSeries()
        val smcCfg = SmcConfig(externalLeftBars = 3, externalRightBars = 3, internalLeftBars = 2, internalRightBars = 2)
        val smc = SmcEngine.analyze("XAGUSD", "H1", candles, smcCfg, baseNowMs)
        val pd = smc.premiumDiscount
        assertNotNull(pd)
        pd!!
        assertEquals(MarketBias.BEARISH, pd.biasContext)
        assertTrue(pd.swingHighIndex in candles.indices && pd.swingLowIndex in candles.indices)
        assertTrue(pd.swingHighIndex < pd.swingLowIndex)
        assertTrue(pd.highTimeMs < pd.lowTimeMs)
        assertEquals((pd.swingHigh + pd.swingLow) / 2.0, pd.equilibrium, 1e-10)
    }

    // 3. Wrong structural swing rejection
    @Test
    fun `03 wrong chronological structural swing order is rejected`() {
        val candles = buildRealBearishEtfSeries()
        // For BEARISH, swingLowIndex=8 precedes swingHighIndex=20 (inverted!)
        val badRange = makeVerifiedRange(MarketBias.BEARISH, candles, lowIdx = 10, highIdx = 22, currentPrice = 30.85)
        val etfSmc = makeSmc("XAGUSD", "H1", MarketBias.BEARISH, pdRange = badRange, currentPrice = 30.85)
        val report = EtfDealingRangeAuthority.verifyEtfDealingRange("XAGUSD", "H1", MarketBias.BEARISH, etfSmc, candles)
        assertEquals(VerificationStatus.INVALID_OR_MISMATCH, report.status)
        assertFalse(report.chronologicalOrderValid)
    }

    // 4. Unconfirmed swing rejection
    @Test
    fun `04 unconfirmed swing high or low is rejected`() {
        val candles = buildRealBullishEtfSeries()
        val unconfirmed = makeBullishRange(candles, 29.10, highConfirmed = false)
        val etfSmc = makeSmc("XAGUSD", "H1", MarketBias.BULLISH, pdRange = unconfirmed, currentPrice = 29.10)
        val report = EtfDealingRangeAuthority.verifyEtfDealingRange("XAGUSD", "H1", MarketBias.BULLISH, etfSmc, candles)
        assertEquals(VerificationStatus.INVALID_OR_MISMATCH, report.status)
        assertFalse(report.swingHighConfirmed)
    }

    // 5. Obsolete/invalidated dealing range rejection
    @Test
    fun `05 obsolete invalidated dealing range is rejected when close breaks origin`() {
        val candles = buildRealBearishEtfSeries().toMutableList()
        val originHigh = candles[10].high
        val last = candles.last()
        // Break above origin high on closed candle
        candles[candles.lastIndex] = last.copy(high = originHigh + 0.50, close = originHigh + 0.30, closed = true)
        val range = makeVerifiedRange(MarketBias.BEARISH, candles, lowIdx = 22, highIdx = 10, currentPrice = originHigh + 0.30)
        val etfSmc = makeSmc("XAGUSD", "H1", MarketBias.BEARISH, pdRange = range, currentPrice = originHigh + 0.30)
        val report = EtfDealingRangeAuthority.verifyEtfDealingRange("XAGUSD", "H1", MarketBias.BEARISH, etfSmc, candles)
        assertEquals(VerificationStatus.INVALID_OR_MISMATCH, report.status)
        assertTrue(report.invalidated)
    }

    // 6. Wrong range high or range low detection
    @Test
    fun `06 mismatch between dealing range high low and candle highs lows is detected`() {
        val candles = buildRealBullishEtfSeries()
        val forgedRange = makeBullishRange(candles, 29.10)
            .copy(swingHigh = 34.50) // Not equal to candles[22].high
        val etfSmc = makeSmc("XAGUSD", "H1", MarketBias.BULLISH, pdRange = forgedRange, currentPrice = 29.10)
        val report = EtfDealingRangeAuthority.verifyEtfDealingRange("XAGUSD", "H1", MarketBias.BULLISH, etfSmc, candles)
        assertEquals(VerificationStatus.INVALID_OR_MISMATCH, report.status)
        assertFalse(report.activeLegValid)
    }

    // 7. Wrong candle indexes/timestamps detection
    @Test
    fun `07 wrong swing timestamps relative to candle index are detected`() {
        val candles = buildRealBullishEtfSeries()
        val badTsRange = makeBullishRange(candles, 29.10)
            .copy(highTimeMs = candles[21].openTimeMs) // Mismatch against index 22
        val etfSmc = makeSmc("XAGUSD", "H1", MarketBias.BULLISH, pdRange = badTsRange, currentPrice = 29.10)
        val report = EtfDealingRangeAuthority.verifyEtfDealingRange("XAGUSD", "H1", MarketBias.BULLISH, etfSmc, candles)
        assertEquals(VerificationStatus.INVALID_OR_MISMATCH, report.status)
        assertFalse(report.activeLegValid)
    }

    // 8. Independent EQ 50% mathematical calculation
    @Test
    fun `08 independent EQ 50 percent equals unrounded midpoint`() {
        val high = 1.08753
        val low = 1.07420
        val eq = EtfDealingRangeAuthority.calculateEquilibriumUnrounded(high, low)
        assertEquals(1.080865, eq, 1e-12)
    }

    // 9. Wrong EQ 50% calculation detection
    @Test
    fun `09 wrong EQ 50 percent value passed against true midpoint is rejected`() {
        val candles = buildRealBullishEtfSeries()
        val range = makeBullishRange(candles, 29.10)
        val etfSmc = makeSmc("XAGUSD", "H1", MarketBias.BULLISH, pdRange = range, currentPrice = 29.10)
        val wrongEq = (range.swingHigh + range.swingLow) / 2.0 + 0.12
        val report = EtfDealingRangeAuthority.verifyEtfDealingRange(
            symbol = "XAGUSD",
            expectedEtfTimeframe = "H1",
            expectedBias = MarketBias.BULLISH,
            etfSmc = etfSmc,
            etfCandles = candles,
            displayedEqOverride = wrongEq
        )
        assertEquals(VerificationStatus.INVALID_OR_MISMATCH, report.status)
        assertFalse(report.eqDisplayedMatchValid)
    }

    // 10. Displayed EQ 50% vs calculated EQ 50% disagreement detection
    @Test
    fun `10 displayed dealing range disagreeing with engine calculation is detected`() {
        val candles = buildRealBearishEtfSeries()
        val engineRange = makeBearishRange(candles, 30.85)
        val displayedWrong = engineRange.copy(swingHigh = engineRange.swingHigh + 0.40)
        val etfSmc = makeSmc("XAGUSD", "H1", MarketBias.BEARISH, pdRange = engineRange, currentPrice = 30.85)
        val report = EtfDealingRangeAuthority.verifyEtfDealingRange(
            symbol = "XAGUSD",
            expectedEtfTimeframe = "H1",
            expectedBias = MarketBias.BEARISH,
            etfSmc = etfSmc,
            etfCandles = candles,
            displayedRangeOverride = displayedWrong
        )
        assertEquals(VerificationStatus.INVALID_OR_MISMATCH, report.status)
        assertFalse(report.rangeMatchesChart)
    }

    // 11. EQ 50% line drawing coordinate mismatch detection
    @Test
    fun `11 EQ 50 percent line drawing pixel coordinate mismatch is detected`() {
        val okGeom = ChartCoordinateMath.verifyPremiumDiscountDrawGeometry(
            rangeHigh = 32.10,
            rangeLow = 27.90,
            displayedEq = 30.00,
            chartLo = 27.0,
            chartSpan = 6.0,
            topPad = 20f,
            chartH = 600f
        )
        assertTrue(okGeom.valid)
        assertTrue(okGeom.highY < okGeom.eqY && okGeom.eqY < okGeom.lowY)

        val badGeom = ChartCoordinateMath.verifyPremiumDiscountDrawGeometry(
            rangeHigh = 32.10,
            rangeLow = 27.90,
            displayedEq = 30.35, // Off exact 30.00 midpoint
            chartLo = 27.0,
            chartSpan = 6.0,
            topPad = 20f,
            chartH = 600f
        )
        assertFalse(badGeom.valid)
        assertTrue(badGeom.eqMidpointErrorPx > 1.5f)
    }

    @Test
    fun `chart price scale expands to keep dealing range zones visible`() {
        val range = PremiumDiscountRange(
            swingHigh = 32.10,
            swingLow = 27.90,
            highTimeMs = 2L,
            lowTimeMs = 1L,
            currentPrice = 30.00,
            tier = StructureTier.EXTERNAL,
            timeframe = "H1",
            biasContext = MarketBias.BEARISH
        )

        val bounds = ChartCoordinateMath.calculateVisiblePriceBounds(
            candleLow = 30.8,
            candleHigh = 31.2,
            dealingRange = range,
            includeDealingRange = true
        )
        val geometry = ChartCoordinateMath.verifyPremiumDiscountDrawGeometry(
            rangeHigh = range.swingHigh,
            rangeLow = range.swingLow,
            displayedEq = range.equilibrium,
            chartLo = bounds.low,
            chartSpan = bounds.high - bounds.low,
            topPad = 10f,
            chartH = 500f
        )

        assertTrue(bounds.low < range.swingLow)
        assertTrue(bounds.high > range.swingHigh)
        assertTrue(geometry.detail, geometry.valid)
        assertTrue(geometry.highY > 10f)
        assertTrue(geometry.lowY < 510f)
    }

    @Test
    fun `hidden dealing range overlay does not change candle price scale`() {
        val range = PremiumDiscountRange(
            swingHigh = 32.10,
            swingLow = 27.90,
            highTimeMs = 2L,
            lowTimeMs = 1L,
            currentPrice = 30.00,
            tier = StructureTier.EXTERNAL,
            timeframe = "H1",
            biasContext = MarketBias.BEARISH
        )

        val bounds = ChartCoordinateMath.calculateVisiblePriceBounds(
            candleLow = 30.8,
            candleHigh = 31.2,
            dealingRange = range,
            includeDealingRange = false
        )
        val candleOnly = ChartCoordinateMath.calculateVisiblePriceBounds(
            candleLow = 30.8,
            candleHigh = 31.2,
            dealingRange = null,
            includeDealingRange = false
        )

        assertEquals(candleOnly, bounds)
    }

    // 12. Wrong Premium/Discount zone boundary detection
    @Test
    fun `12 premium and discount zone boundaries align strictly to verified EQ 50 percent`() {
        val candles = buildRealBullishEtfSeries()
        val range = makeBullishRange(candles, 29.10)
        val etfSmc = makeSmc("XAGUSD", "H1", MarketBias.BULLISH, pdRange = range, currentPrice = 29.10)
        val report = EtfDealingRangeAuthority.verifyEtfDealingRange("XAGUSD", "H1", MarketBias.BULLISH, etfSmc, candles)
        assertTrue(report.isVerified)
        assertEquals(range.swingLow, report.discountZoneLow!!, 1e-10)
        assertEquals(report.calculatedEq50!!, report.discountZoneHigh!!, 1e-10)
        assertEquals(report.calculatedEq50!!, report.premiumZoneLow!!, 1e-10)
        assertEquals(range.swingHigh, report.premiumZoneHigh!!, 1e-10)
    }

    // 13. ETF dealing range vs DTF/CETF timeframe mixing rejection
    @Test
    fun `13 mixing DTF or CETF dealing range into ETF verification is rejected`() {
        val candles = buildRealBullishEtfSeries()
        val mixedRange = makeBullishRange(candles, 29.10, tf = "H4")
        val dtfSmcAsEtf = makeSmc("XAGUSD", "H4", MarketBias.BULLISH, pdRange = mixedRange, currentPrice = 29.10)
        val report = EtfDealingRangeAuthority.verifyEtfDealingRange("XAGUSD", "H1", MarketBias.BULLISH, dtfSmcAsEtf, candles)
        assertEquals(VerificationStatus.INVALID_OR_MISMATCH, report.status)
        assertFalse(report.timeframeMatchValid)
    }

    private fun evaluateXagScenario(
        candles: List<Candle>,
        dtfBias: MarketBias,
        etfBias: MarketBias,
        cetfBias: MarketBias,
        pdRange: PremiumDiscountRange?,
        etfFvgs: List<FvgZone> = emptyList(),
        etfObs: List<OrderBlock> = emptyList(),
        etfBbs: List<BreakerBlock> = emptyList(),
        etfRbs: List<RejectionBlock> = emptyList(),
        cetfFvgs: List<FvgZone> = emptyList(),
        cetfObs: List<OrderBlock> = emptyList(),
        cetfEvents: List<StructureEvent>,
        cetfCandleLow: (Int) -> Double,
        cetfCandleHigh: (Int) -> Double,
        cetfCandleClose: (Int) -> Double,
        cetfClosedAtBreak: Boolean = true,
        confirmIdx: Int = 34,
        displayedEtfRange: PremiumDiscountRange? = pdRange,
        displayedEtfEq: Double? = pdRange?.equilibrium
    ) = run {
        val dtfCandles = buildClosedCandles(35, 30.0, 4 * 3_600_000L)
        val cetfCandles = buildClosedCandles(
            count = 35,
            basePrice = pdRange?.currentPrice ?: 30.0,
            stepMs = 15 * 60_000L,
            lowFn = cetfCandleLow,
            highFn = cetfCandleHigh,
            closeFn = cetfCandleClose,
            closedFn = { if (it == confirmIdx) cetfClosedAtBreak else true }
        )
        val dtfSmc = makeSmc("XAGUSD", "H4", dtfBias, pdRange = null, currentPrice = pdRange?.currentPrice ?: 30.0)
        val etfSmc = makeSmc(
            symbol = "XAGUSD",
            tf = "H1",
            bias = etfBias,
            pdRange = pdRange,
            fvgs = etfFvgs,
            obs = etfObs,
            bbs = etfBbs,
            rbs = etfRbs,
            currentPrice = pdRange?.currentPrice ?: 30.0,
            lastClosedIdx = candles.lastIndex
        )
        val cetfSmc = makeSmc(
            symbol = "XAGUSD",
            tf = "M15",
            bias = cetfBias,
            fvgs = cetfFvgs,
            obs = cetfObs,
            events = cetfEvents.map { event ->
                event.copy(
                    timestampMs = cetfCandles.getOrNull(event.breakCandleIndex)?.openTimeMs ?: event.timestampMs,
                    timeframe = "M15"
                )
            },
            currentPrice = cetfCandleClose(confirmIdx),
            lastClosedIdx = if (cetfClosedAtBreak) confirmIdx else confirmIdx - 1
        )
        SmcDecisionEngine.evaluateAnalyzed(
            symbol = "XAGUSD",
            config = defaultCfg,
            dtfCandles = dtfCandles,
            etfCandles = candles,
            cetfCandles = cetfCandles,
            dtfSmc = dtfSmc,
            etfSmc = etfSmc,
            cetfSmc = cetfSmc,
            quote = makeSpreadSafeQuote("XAGUSD", cetfCandleClose(confirmIdx)),
            nowMs = baseNowMs,
            displayedEtfDealingRange = displayedEtfRange,
            displayedEtfEq = displayedEtfEq
        )
    }

    // 14. Bearish FVG in Discount rejected (exact XAGUSD bug case)
    @Test
    fun `14 XAGUSD bearish FVG in ETF Discount is strictly rejected`() {
        val etfCandles = buildRealBearishEtfSeries()
        val range = makeBearishRange(etfCandles, 28.90)
        val discountBearFvg = FvgZone(
            id = "bear_fvg_disc",
            direction = MarketBias.BEARISH,
            formationIndex = 27,
            timestampMs = etfCandles[27].openTimeMs,
            timeframe = "H1",
            upper = 29.40,
            lower = 28.80,
            mitigation = MitigationStatus.UNMITIGATED,
            mitigationPercent = 0.0
        )
        val choch = makeEvent("choch_sell", StructureEventType.CHOCH, MarketBias.BEARISH, 28.90, 28.85, 34, baseNowMs - 15 * 60_000L)
        val snap = evaluateXagScenario(
            candles = etfCandles,
            dtfBias = MarketBias.BEARISH,
            etfBias = MarketBias.BEARISH,
            cetfBias = MarketBias.BEARISH,
            pdRange = range,
            etfFvgs = listOf(discountBearFvg),
            cetfEvents = listOf(choch),
            cetfCandleLow = { if (it == 34) 28.80 else 28.85 },
            cetfCandleHigh = { if (it == 34) 29.20 else 29.10 },
            cetfCandleClose = { 28.88 }
        )
        assertFalse(snap.isApprovedSignal)
        assertEquals(SignalDecision.WAIT, snap.decision)
        assertNotNull(snap.diagnosticReport)
    }

    // 15. Bullish FVG in Premium rejected
    @Test
    fun `15 bullish FVG in ETF Premium is strictly rejected`() {
        val etfCandles = buildRealBullishEtfSeries()
        val range = makeBullishRange(etfCandles, 31.10)
        val premiumBullFvg = FvgZone(
            id = "bull_fvg_prem",
            direction = MarketBias.BULLISH,
            formationIndex = 27,
            timestampMs = etfCandles[27].openTimeMs,
            timeframe = "H1",
            upper = 31.40,
            lower = 30.80,
            mitigation = MitigationStatus.UNMITIGATED,
            mitigationPercent = 0.0
        )
        val choch = makeEvent("choch_buy", StructureEventType.CHOCH, MarketBias.BULLISH, 31.10, 31.20, 34, baseNowMs - 15 * 60_000L)
        val snap = evaluateXagScenario(
            candles = etfCandles,
            dtfBias = MarketBias.BULLISH,
            etfBias = MarketBias.BULLISH,
            cetfBias = MarketBias.BULLISH,
            pdRange = range,
            etfFvgs = listOf(premiumBullFvg),
            cetfEvents = listOf(choch),
            cetfCandleLow = { 30.90 },
            cetfCandleHigh = { 31.30 },
            cetfCandleClose = { 31.18 }
        )
        assertFalse(snap.isApprovedSignal)
        assertEquals(SignalDecision.WAIT, snap.decision)
    }

    // 16. Bearish FVG in Premium accepted (when aligned and confirmed)
    @Test
    fun `16 bearish FVG in verified ETF Premium with closed CETF CHoCH approves SELL`() {
        val etfCandles = buildRealBearishEtfSeries()
        val range = makeBearishRange(etfCandles, 31.10)
        val premiumBearFvg = FvgZone(
            id = "bear_fvg_prem",
            direction = MarketBias.BEARISH,
            formationIndex = 27,
            timestampMs = etfCandles[27].openTimeMs,
            timeframe = "H1",
            upper = 31.40,
            lower = 30.90,
            mitigation = MitigationStatus.UNMITIGATED,
            mitigationPercent = 0.0
        )
        val choch = makeEvent("choch_sell_ok", StructureEventType.CHOCH, MarketBias.BEARISH, 31.05, 30.95, 34, baseNowMs - 15 * 60_000L)
        val snap = evaluateXagScenario(
            candles = etfCandles,
            dtfBias = MarketBias.BEARISH,
            etfBias = MarketBias.BEARISH,
            cetfBias = MarketBias.BEARISH,
            pdRange = range,
            etfFvgs = listOf(premiumBearFvg),
            cetfEvents = listOf(choch),
            cetfCandleLow = { if (it == 34) 30.92 else 30.95 },
            cetfCandleHigh = { if (it == 34) 31.32 else 31.25 },
            cetfCandleClose = { 30.98 }
        )
        assertTrue("Got rejections=${snap.rejectionReasons}", snap.isApprovedSignal)
        assertEquals(SignalDecision.SELL, snap.decision)
        assertEquals(VerificationStatus.VERIFIED, snap.etfVerification?.status)
    }

    // 17. Bullish FVG in Discount accepted (when aligned and confirmed)
    @Test
    fun `17 bullish FVG in verified ETF Discount with closed CETF CHoCH approves BUY`() {
        val etfCandles = buildRealBullishEtfSeries()
        val range = makeBullishRange(etfCandles, currentPrice = 29.10)
        val discountBullFvg = FvgZone(
            id = "bull_fvg_disc",
            direction = MarketBias.BULLISH,
            formationIndex = 27,
            timestampMs = etfCandles[27].openTimeMs,
            timeframe = "H1",
            upper = 29.30,
            lower = 28.80,
            mitigation = MitigationStatus.UNMITIGATED,
            mitigationPercent = 0.0
        )
        val choch = makeEvent("choch_buy_ok", StructureEventType.CHOCH, MarketBias.BULLISH, 29.05, 29.20, 34, baseNowMs - 15 * 60_000L)
        val snap = evaluateXagScenario(
            candles = etfCandles,
            dtfBias = MarketBias.BULLISH,
            etfBias = MarketBias.BULLISH,
            cetfBias = MarketBias.BULLISH,
            pdRange = range,
            etfFvgs = listOf(discountBullFvg),
            cetfEvents = listOf(choch),
            cetfCandleLow = { if (it == 34) 28.90 else 28.95 },
            cetfCandleHigh = { if (it == 34) 29.28 else 29.20 },
            cetfCandleClose = { 29.18 }
        )
        assertTrue("Got rejections=${snap.rejectionReasons}", snap.isApprovedSignal)
        assertEquals(SignalDecision.BUY, snap.decision)
        assertEquals(VerificationStatus.VERIFIED, snap.etfVerification?.status)
    }

    // 18. PD array crossing or touching EQ 50% rejected
    @Test
    fun `18 PD array crossing or touching EQ 50 percent is rejected`() {
        val etfCandles = buildRealBullishEtfSeries()
        val range = makeBullishRange(etfCandles, currentPrice = 29.90)
        val eq = EtfDealingRangeAuthority.calculateEquilibriumUnrounded(range.swingHigh, range.swingLow)
        val crossingFvg = FvgZone(
            id = "cross_eq_fvg",
            direction = MarketBias.BULLISH,
            formationIndex = 24,
            timestampMs = etfCandles[24].openTimeMs,
            timeframe = "H1",
            upper = eq + 0.15,
            lower = eq - 0.15,
            mitigation = MitigationStatus.UNMITIGATED,
            mitigationPercent = 0.0
        )
        val touchingOb = OrderBlock(
            id = "touch_eq_ob",
            direction = MarketBias.BULLISH,
            originIndex = 24,
            timestampMs = etfCandles[24].openTimeMs,
            timeframe = "H1",
            upper = eq,
            lower = eq - 0.25,
            relatedBreakId = "b1",
            relatedBreakLabel = "BOS",
            mitigation = MitigationStatus.UNMITIGATED
        )
        val choch = makeEvent("choch_eq", StructureEventType.CHOCH, MarketBias.BULLISH, eq - 0.05, eq - 0.02, 34, baseNowMs - 15 * 60_000L)
        val snap = evaluateXagScenario(
            candles = etfCandles,
            dtfBias = MarketBias.BULLISH,
            etfBias = MarketBias.BULLISH,
            cetfBias = MarketBias.BULLISH,
            pdRange = range,
            etfFvgs = listOf(crossingFvg),
            etfObs = listOf(touchingOb),
            cetfEvents = listOf(choch),
            cetfCandleLow = { eq - 0.20 },
            cetfCandleHigh = { eq + 0.05 },
            cetfCandleClose = { eq - 0.05 }
        )
        assertFalse(snap.isApprovedSignal)
        assertEquals(SignalDecision.WAIT, snap.decision)
    }

    // 19. OB/BB/RB/FVG validation under corrected ETF range
    @Test
    fun `19 OB BB RB and FVG arrays all qualify strictly under verified ETF P D zones`() {
        val etfCandles = buildRealBullishEtfSeries()
        val range = makeBullishRange(etfCandles, currentPrice = 29.10)
        val choch = makeEvent("choch_all_pd", StructureEventType.CHOCH, MarketBias.BULLISH, 29.05, 29.15, 34, baseNowMs - 15 * 60_000L)

        // Breaker Block in Discount
        val bullBb = BreakerBlock(
            id = "bb_disc", direction = MarketBias.BULLISH, originIndex = 28,
            timestampMs = etfCandles[28].openTimeMs, timeframe = "H1",
            upper = 29.25, lower = 28.85, mitigation = MitigationStatus.UNMITIGATED
        )
        val bbSnap = evaluateXagScenario(
            candles = etfCandles, dtfBias = MarketBias.BULLISH, etfBias = MarketBias.BULLISH, cetfBias = MarketBias.BULLISH,
            pdRange = range, etfBbs = listOf(bullBb), cetfEvents = listOf(choch),
            cetfCandleLow = { 28.90 }, cetfCandleHigh = { 29.22 }, cetfCandleClose = { 29.15 }
        )
        assertTrue("Got BB rejections=${bbSnap.rejectionReasons}", bbSnap.isApprovedSignal)

        // Rejection Block in Discount
        val bullRb = RejectionBlock(
            id = "rb_disc", direction = MarketBias.BULLISH, originIndex = 28,
            timestampMs = etfCandles[28].openTimeMs, timeframe = "H1",
            upper = 29.25, lower = 28.85, wickRatio = 0.65, mitigation = MitigationStatus.UNMITIGATED
        )
        val rbSnap = evaluateXagScenario(
            candles = etfCandles, dtfBias = MarketBias.BULLISH, etfBias = MarketBias.BULLISH, cetfBias = MarketBias.BULLISH,
            pdRange = range, etfRbs = listOf(bullRb), cetfEvents = listOf(choch),
            cetfCandleLow = { 28.90 }, cetfCandleHigh = { 29.22 }, cetfCandleClose = { 29.15 }
        )
        assertTrue("Got RB rejections=${rbSnap.rejectionReasons}", rbSnap.isApprovedSignal)

        // Order Block in Discount
        val bullOb = OrderBlock(
            id = "ob_disc", direction = MarketBias.BULLISH, originIndex = 28,
            timestampMs = etfCandles[28].openTimeMs, timeframe = "H1",
            upper = 29.25, lower = 28.85, relatedBreakId = "b1", relatedBreakLabel = "BOS",
            mitigation = MitigationStatus.UNMITIGATED
        )
        val obSnap = evaluateXagScenario(
            candles = etfCandles, dtfBias = MarketBias.BULLISH, etfBias = MarketBias.BULLISH, cetfBias = MarketBias.BULLISH,
            pdRange = range, etfObs = listOf(bullOb), cetfEvents = listOf(choch),
            cetfCandleLow = { 28.90 }, cetfCandleHigh = { 29.22 }, cetfCandleClose = { 29.15 }
        )
        assertTrue("Got OB rejections=${obSnap.rejectionReasons}", obSnap.isApprovedSignal)
    }

    // 20. Missing or unreliable dealing range rejection
    @Test
    fun `20 missing ETF dealing range returns WAIT and never manufactures signal`() {
        val etfCandles = buildRealBullishEtfSeries()
        val choch = makeEvent("choch_no_pd", StructureEventType.CHOCH, MarketBias.BULLISH, 29.05, 29.15, 34, baseNowMs - 15 * 60_000L)
        val bullFvg = FvgZone("fvg1", MarketBias.BULLISH, 27, etfCandles[27].openTimeMs, "H1", 29.30, 28.80, MitigationStatus.UNMITIGATED, 0.0)
        val snap = evaluateXagScenario(
            candles = etfCandles,
            dtfBias = MarketBias.BULLISH,
            etfBias = MarketBias.BULLISH,
            cetfBias = MarketBias.BULLISH,
            pdRange = null,
            etfFvgs = listOf(bullFvg),
            cetfEvents = listOf(choch),
            cetfCandleLow = { 28.90 },
            cetfCandleHigh = { 29.22 },
            cetfCandleClose = { 29.15 }
        )
        assertFalse(snap.isApprovedSignal)
        assertEquals(VerificationStatus.MISSING, snap.etfVerification?.status)
    }

    // 21. DTF/ETF disagreement rejection
    @Test
    fun `21 DTF and ETF directional disagreement returns WAIT`() {
        val etfCandles = buildRealBullishEtfSeries()
        val range = makeBullishRange(etfCandles, currentPrice = 29.10)
        val fvg = FvgZone("fvg1", MarketBias.BULLISH, 27, etfCandles[27].openTimeMs, "H1", 29.30, 28.80, MitigationStatus.UNMITIGATED, 0.0)
        val choch = makeEvent("c1", StructureEventType.CHOCH, MarketBias.BULLISH, 29.05, 29.15, 34, baseNowMs - 15 * 60_000L)
        val snap = evaluateXagScenario(
            candles = etfCandles,
            dtfBias = MarketBias.BEARISH,
            etfBias = MarketBias.BULLISH,
            cetfBias = MarketBias.BULLISH,
            pdRange = range,
            etfFvgs = listOf(fvg),
            cetfEvents = listOf(choch),
            cetfCandleLow = { 28.90 },
            cetfCandleHigh = { 29.22 },
            cetfCandleClose = { 29.15 }
        )
        assertFalse(snap.isApprovedSignal)
        assertEquals(SignalDecision.WAIT, snap.decision)
    }

    // 22. Prior ETF-array interaction qualifies later external confirmation outside the array
    @Test
    fun `22 subsequent CETF confirmation outside qualifying ETF PD array is accepted after prior interaction`() {
        val etfCandles = buildRealBullishEtfSeries()
        val range = makeBullishRange(etfCandles, currentPrice = 29.75)
        val fvg = FvgZone("fvg1", MarketBias.BULLISH, 27, etfCandles[27].openTimeMs, "H1", 29.20, 28.70, MitigationStatus.UNMITIGATED, 0.0)
        val choch = makeEvent("c22", StructureEventType.CHOCH, MarketBias.BULLISH, 29.70, 29.85, 34, baseNowMs - 15 * 60_000L)
        val snap = evaluateXagScenario(
            candles = etfCandles,
            dtfBias = MarketBias.BULLISH,
            etfBias = MarketBias.BULLISH,
            cetfBias = MarketBias.BULLISH,
            pdRange = range,
            etfFvgs = listOf(fvg),
            cetfEvents = listOf(choch),
            cetfCandleLow = { if (it == 34) 29.60 else 28.90 },
            cetfCandleHigh = { if (it == 34) 29.90 else 29.15 },
            cetfCandleClose = { if (it == 34) 29.85 else 29.00 }
        )
        assertTrue("A prior CETF interaction qualifies even though the later external confirmation is outside the ETF array: ${snap.rejectionReasons}", snap.isApprovedSignal)
        assertEquals(SignalDecision.BUY, snap.decision)
        assertTrue(snap.htfPdArrayInteraction?.candleIndex != 34)
    }

    // 23. Earlier interaction qualifies even when confirmation is outside the array
    @Test
    fun `23 earlier ETF array interaction qualifies a later external break outside the array`() {
        val etfCandles = buildRealBullishEtfSeries()
        val range = makeBullishRange(etfCandles, currentPrice = 29.75)
        val fvg = FvgZone("fvg23", MarketBias.BULLISH, 27, etfCandles[27].openTimeMs, "H1", 29.20, 28.70, MitigationStatus.UNMITIGATED, 0.0)
        val laterChochOutside = makeEvent("c23", StructureEventType.CHOCH, MarketBias.BULLISH, 29.70, 29.85, 34, baseNowMs - 15 * 60_000L)
        val snap = evaluateXagScenario(
            candles = etfCandles,
            dtfBias = MarketBias.BULLISH,
            etfBias = MarketBias.BULLISH,
            cetfBias = MarketBias.BULLISH,
            pdRange = range,
            etfFvgs = listOf(fvg),
            cetfEvents = listOf(laterChochOutside),
            cetfCandleLow = { if (it == 31) 28.90 else 29.60 },
            cetfCandleHigh = { if (it == 31) 29.10 else 29.90 },
            cetfCandleClose = { if (it == 31) 29.00 else 29.85 }
        )
        assertTrue("A confirmed external break after a prior ETF-array tap is valid even when the confirmation candle is outside the array: ${snap.rejectionReasons}", snap.isApprovedSignal)
    }

    // 24. CETF-local array alone rejected
    @Test
    fun `24 CETF local FVG without ETF originating PD array is rejected`() {
        val etfCandles = buildRealBullishEtfSeries()
        val range = makeBullishRange(etfCandles, currentPrice = 29.10)
        val cetfLocalFvg = FvgZone("cetf_fvg", MarketBias.BULLISH, 28, baseNowMs - 3 * 3_600_000L, "M15", 29.30, 28.80, MitigationStatus.UNMITIGATED, 0.0)
        val choch = makeEvent("c24", StructureEventType.CHOCH, MarketBias.BULLISH, 29.05, 29.15, 34, baseNowMs - 15 * 60_000L)
        val snap = evaluateXagScenario(
            candles = etfCandles,
            dtfBias = MarketBias.BULLISH,
            etfBias = MarketBias.BULLISH,
            cetfBias = MarketBias.BULLISH,
            pdRange = range,
            etfFvgs = emptyList(),
            cetfFvgs = listOf(cetfLocalFvg),
            cetfEvents = listOf(choch),
            cetfCandleLow = { 28.90 },
            cetfCandleHigh = { 29.22 },
            cetfCandleClose = { 29.15 }
        )
        assertFalse(snap.isApprovedSignal)
    }

    // 25. BOS alone rejected
    @Test
    fun `25 BOS alone without CHoCH or MSS does not qualify`() {
        val etfCandles = buildRealBullishEtfSeries()
        val range = makeBullishRange(etfCandles, currentPrice = 29.10)
        val fvg = FvgZone("fvg25", MarketBias.BULLISH, 27, etfCandles[27].openTimeMs, "H1", 29.30, 28.80, MitigationStatus.UNMITIGATED, 0.0)
        val bosOnly = makeEvent("bos25", StructureEventType.BOS, MarketBias.BULLISH, 29.05, 29.15, 34, baseNowMs - 15 * 60_000L)
        val snap = evaluateXagScenario(
            candles = etfCandles,
            dtfBias = MarketBias.BULLISH,
            etfBias = MarketBias.BULLISH,
            cetfBias = MarketBias.BULLISH,
            pdRange = range,
            etfFvgs = listOf(fvg),
            cetfEvents = listOf(bosOnly),
            cetfCandleLow = { 28.90 },
            cetfCandleHigh = { 29.22 },
            cetfCandleClose = { 29.15 }
        )
        assertFalse(snap.isApprovedSignal)
    }

    // 26. Unclosed candle rejected
    @Test
    fun `26 unclosed confirmation candle is rejected`() {
        val etfCandles = buildRealBullishEtfSeries()
        val range = makeBullishRange(etfCandles, currentPrice = 29.10)
        val fvg = FvgZone("fvg26", MarketBias.BULLISH, 27, etfCandles[27].openTimeMs, "H1", 29.30, 28.80, MitigationStatus.UNMITIGATED, 0.0)
        val choch = makeEvent("c26", StructureEventType.CHOCH, MarketBias.BULLISH, 29.05, 29.15, 34, baseNowMs - 15 * 60_000L)
        val snap = evaluateXagScenario(
            candles = etfCandles,
            dtfBias = MarketBias.BULLISH,
            etfBias = MarketBias.BULLISH,
            cetfBias = MarketBias.BULLISH,
            pdRange = range,
            etfFvgs = listOf(fvg),
            cetfEvents = listOf(choch),
            cetfCandleLow = { 28.90 },
            cetfCandleHigh = { 29.22 },
            cetfCandleClose = { 29.15 },
            cetfClosedAtBreak = false
        )
        assertFalse(snap.isApprovedSignal)
    }

    // 27. Duplicate confirmation single-alert rule
    @Test
    fun `27 duplicate confirmation event emits only one alert and rejects replay`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val store = SignalStore(ctx, "test_uid_dedupe_27")
        store.markSignalNotificationSent("XAGUSD|BUY|M15|CHOCH|123456")
        assertTrue(store.hasSentSignalNotification("XAGUSD|BUY|M15|CHOCH|123456"))
        assertFalse(store.markSignalNotificationSent("XAGUSD|BUY|M15|CHOCH|123456"))

        val etfCandles = buildRealBullishEtfSeries()
        val range = makeBullishRange(etfCandles, currentPrice = 29.10)
        val fvg = FvgZone("fvg27", MarketBias.BULLISH, 27, etfCandles[27].openTimeMs, "H1", 29.30, 28.80, MitigationStatus.UNMITIGATED, 0.0)
        val choch = makeEvent("c27", StructureEventType.CHOCH, MarketBias.BULLISH, 29.05, 29.15, 34, baseNowMs - 15 * 60_000L)
        val first = evaluateXagScenario(
            candles = etfCandles, dtfBias = MarketBias.BULLISH, etfBias = MarketBias.BULLISH, cetfBias = MarketBias.BULLISH,
            pdRange = range, etfFvgs = listOf(fvg), cetfEvents = listOf(choch),
            cetfCandleLow = { 28.90 }, cetfCandleHigh = { 29.22 }, cetfCandleClose = { 29.15 }
        )
        assertTrue("Got rejections=${first.rejectionReasons}", first.isApprovedSignal)

        val dtfCandles = buildClosedCandles(35, 30.0, 4 * 3_600_000L)
        val cetfCandles = buildClosedCandles(35, 29.10, 15 * 60_000L, lowFn = { 28.90 }, highFn = { 29.22 }, closeFn = { 29.15 })
        val replay = SmcDecisionEngine.evaluateAnalyzed(
            symbol = "XAGUSD",
            config = defaultCfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = cetfCandles,
            dtfSmc = makeSmc("XAGUSD", "H4", MarketBias.BULLISH, currentPrice = 29.10),
            etfSmc = makeSmc("XAGUSD", "H1", MarketBias.BULLISH, pdRange = range, fvgs = listOf(fvg), currentPrice = 29.10, lastClosedIdx = etfCandles.lastIndex),
            cetfSmc = makeSmc("XAGUSD", "M15", MarketBias.BULLISH, events = listOf(choch), currentPrice = 29.15, lastClosedIdx = 34),
            quote = makeSpreadSafeQuote("XAGUSD", 29.15),
            recentApprovedEventKeys = setOf(first.eventKey),
            nowMs = baseNowMs
        )
        assertFalse(replay.isApprovedSignal)
    }

    // 28. Chart and signal engine identical dealing range and EQ 50% calculations
    @Test
    fun `28 chart coordinate authority and signal engine yield identical ETF dealing range and EQ`() {
        val etfCandles = buildRealBullishEtfSeries()
        val cfg = SmcConfig(externalLeftBars = 3, externalRightBars = 3, internalLeftBars = 2, internalRightBars = 2)
        val chartEtfSmc = SmcEngine.analyze("XAGUSD", "H1", etfCandles, cfg, baseNowMs)
        val range = chartEtfSmc.premiumDiscount!!
        val chartEq = EtfDealingRangeAuthority.calculateEquilibriumUnrounded(range.swingHigh, range.swingLow)
        val engineReport = EtfDealingRangeAuthority.verifyEtfDealingRange(
            symbol = "XAGUSD",
            expectedEtfTimeframe = "H1",
            expectedBias = chartEtfSmc.bias,
            etfSmc = chartEtfSmc,
            etfCandles = etfCandles,
            displayedRangeOverride = range,
            displayedEqOverride = chartEq,
            chartLo = 27.0,
            chartSpan = 6.0,
            topPad = 16f,
            chartH = 600f
        )
        assertEquals(VerificationStatus.VERIFIED, engineReport.status)
        assertEquals(chartEq, engineReport.calculatedEq50!!, 1e-12)
        assertTrue(engineReport.rangeMatchesChart)
        assertTrue(engineReport.drawGeometry!!.valid)
    }

    // 29. Stale cached dealing range / EQ 50% rejection
    @Test
    fun `29 stale cached dealing range or stale EQ 50 percent is rejected`() {
        val etfCandles = buildRealBullishEtfSeries()
        val freshRange = makeBullishRange(etfCandles, currentPrice = 29.10)
        val staleCachedRange = freshRange.copy(swingHigh = 31.10, swingLow = 27.50)
        val fvg = FvgZone("fvg29", MarketBias.BULLISH, 27, etfCandles[27].openTimeMs, "H1", 29.30, 28.80, MitigationStatus.UNMITIGATED, 0.0)
        val choch = makeEvent("c29", StructureEventType.CHOCH, MarketBias.BULLISH, 29.05, 29.15, 34, baseNowMs - 15 * 60_000L)
        val snap = evaluateXagScenario(
            candles = etfCandles,
            dtfBias = MarketBias.BULLISH,
            etfBias = MarketBias.BULLISH,
            cetfBias = MarketBias.BULLISH,
            pdRange = freshRange,
            etfFvgs = listOf(fvg),
            cetfEvents = listOf(choch),
            cetfCandleLow = { 28.90 },
            cetfCandleHigh = { 29.22 },
            cetfCandleClose = { 29.15 },
            displayedEtfRange = staleCachedRange,
            displayedEtfEq = staleCachedRange.equilibrium
        )
        assertFalse(snap.isApprovedSignal)
        assertEquals(VerificationStatus.INVALID_OR_MISMATCH, snap.etfVerification?.status)
    }

    // 30. Instrument tick-size precision and floating-point tolerance
    @Test
    fun `30 instrument tick size precision and floating point EQ tolerance behave accurately`() {
        // EURUSD tick ~ 0.00001
        val eurTol = EtfDealingRangeAuthority.eqToleranceFor("EURUSD", 1.08500)
        assertTrue(eurTol in 1e-9..1e-4)

        // XAGUSD tick ~ 0.001
        val xagTol = EtfDealingRangeAuthority.eqToleranceFor("XAGUSD", 30.00)
        assertTrue(xagTol < 0.001)

        // USDJPY tick ~ 0.001
        val jpyTol = EtfDealingRangeAuthority.eqToleranceFor("USDJPY", 150.25)
        assertTrue(jpyTol in 1e-6..1e-2)

        val etfCandles = buildRealBullishEtfSeries()
        val range = makeBullishRange(etfCandles, currentPrice = 29.10)
        val etfSmc = makeSmc("XAGUSD", "H1", MarketBias.BULLISH, pdRange = range, currentPrice = 29.10)
        val tinyFloatDriftEq = EtfDealingRangeAuthority.calculateEquilibriumUnrounded(range.swingHigh, range.swingLow) + 1e-11
        val reportWithinTol = EtfDealingRangeAuthority.verifyEtfDealingRange(
            symbol = "XAGUSD",
            expectedEtfTimeframe = "H1",
            expectedBias = MarketBias.BULLISH,
            etfSmc = etfSmc,
            etfCandles = etfCandles,
            displayedEqOverride = tinyFloatDriftEq
        )
        assertEquals(VerificationStatus.VERIFIED, reportWithinTol.status)
    }

    @Test
    fun `active bullish range uses lowest confirmed origin pivot within the latest break leg`() {
        val candles = buildRealBullishEtfSeries()
        val oldLow = SwingPoint(
            index = 10,
            timestampMs = candles[10].openTimeMs,
            price = candles[10].low,
            type = SwingType.LOW,
            tier = StructureTier.EXTERNAL,
            confirmed = true,
            timeframe = "H1"
        )
        val activeLow = oldLow.copy(index = 14, timestampMs = candles[14].openTimeMs, price = candles[14].low)
        val brokenHigh = SwingPoint(
            index = 4,
            timestampMs = candles[4].openTimeMs,
            price = candles[4].high,
            type = SwingType.HIGH,
            tier = StructureTier.EXTERNAL,
            confirmed = true,
            timeframe = "H1"
        )
        val activeHigh = SwingPoint(
            index = 22,
            timestampMs = candles[22].openTimeMs,
            price = candles[22].high,
            type = SwingType.HIGH,
            tier = StructureTier.EXTERNAL,
            confirmed = true,
            timeframe = "H1"
        )
        val breakEvent = makeEvent(
            id = "bullish_external_bos",
            type = StructureEventType.BOS,
            dir = MarketBias.BULLISH,
            level = brokenHigh.price,
            breakPx = brokenHigh.price + 0.1,
            idx = 16,
            ts = candles[16].openTimeMs,
            tf = "H1"
        ).copy(tier = StructureTier.EXTERNAL, brokenSwingIndex = brokenHigh.index)

        val range = EtfDealingRangeAuthority.calculateActiveStructuralRange(
            closedEtfCandles = candles,
            externalSwings = listOf(brokenHigh, oldLow, activeLow, activeHigh),
            externalEvents = listOf(breakEvent),
            currentPrice = candles.last().close,
            bias = MarketBias.BULLISH,
            timeframe = "H1"
        )

        assertNotNull(range)
        assertEquals(10, range!!.swingLowIndex)
        assertEquals(22, range.swingHighIndex)
    }

    @Test
    fun `active bearish range uses latest confirmed structural high before post-break low`() {
        val candles = buildRealBearishEtfSeries()
        val brokenLow = SwingPoint(
            index = 4,
            timestampMs = candles[4].openTimeMs,
            price = candles[4].low,
            type = SwingType.LOW,
            tier = StructureTier.EXTERNAL,
            confirmed = true,
            timeframe = "H1"
        )
        val activeHigh = SwingPoint(
            index = 10,
            timestampMs = candles[10].openTimeMs,
            price = candles[10].high,
            type = SwingType.HIGH,
            tier = StructureTier.EXTERNAL,
            confirmed = true,
            timeframe = "H1"
        )
        val activeLow = SwingPoint(
            index = 22,
            timestampMs = candles[22].openTimeMs,
            price = candles[22].low,
            type = SwingType.LOW,
            tier = StructureTier.EXTERNAL,
            confirmed = true,
            timeframe = "H1"
        )
        val breakEvent = makeEvent(
            id = "bearish_external_bos",
            type = StructureEventType.BOS,
            dir = MarketBias.BEARISH,
            level = brokenLow.price,
            breakPx = brokenLow.price - 0.1,
            idx = 16,
            ts = candles[16].openTimeMs,
            tf = "H1"
        ).copy(tier = StructureTier.EXTERNAL, brokenSwingIndex = brokenLow.index)

        val range = EtfDealingRangeAuthority.calculateActiveStructuralRange(
            closedEtfCandles = candles,
            externalSwings = listOf(brokenLow, activeHigh, activeLow),
            externalEvents = listOf(breakEvent),
            currentPrice = candles.last().close,
            bias = MarketBias.BEARISH,
            timeframe = "H1"
        )

        assertNotNull(range)
        assertEquals(10, range!!.swingHighIndex)
        assertEquals(22, range.swingLowIndex)
    }

    @Test
    fun `indexed range that does not match latest confirmed ETF structural leg is rejected`() {
        val candles = buildRealBullishEtfSeries()
        val correctRange = makeBullishRange(candles, currentPrice = 29.10)
        val laterLow = SwingPoint(
            index = 18,
            timestampMs = candles[18].openTimeMs,
            price = candles[18].low,
            type = SwingType.LOW,
            tier = StructureTier.EXTERNAL,
            confirmed = true,
            timeframe = "H1"
        )
        val wrongSelection = correctRange.copy(
            swingLow = candles[18].low,
            lowTimeMs = candles[18].openTimeMs,
            swingLowIndex = 18
        )
        val baseSmc = makeSmc("XAGUSD", "H1", MarketBias.BULLISH, pdRange = wrongSelection)
        val smc = baseSmc.copy(
            externalSwings = baseSmc.externalSwings + SwingPoint(
                index = correctRange.swingLowIndex,
                timestampMs = correctRange.lowTimeMs,
                price = correctRange.swingLow,
                type = SwingType.LOW,
                tier = StructureTier.EXTERNAL,
                confirmed = true,
                timeframe = "H1"
            ) + laterLow
        )
        val report = EtfDealingRangeAuthority.verifyEtfDealingRange(
            symbol = "XAGUSD",
            expectedEtfTimeframe = "H1",
            expectedBias = MarketBias.BULLISH,
            etfSmc = smc,
            etfCandles = candles
        )

        assertEquals(VerificationStatus.INVALID_OR_MISMATCH, report.status)
        assertTrue(report.failureReasons.any { it.contains("latest confirmed external structural leg") })
    }

    @Test
    fun `inverted or missing PD array boundaries are not normalized into eligible arrays`() {
        val candles = buildRealBullishEtfSeries()
        val range = makeBullishRange(candles, currentPrice = 29.10)
        val report = EtfDealingRangeAuthority.verifyEtfDealingRange(
            symbol = "XAGUSD",
            expectedEtfTimeframe = "H1",
            expectedBias = MarketBias.BULLISH,
            etfSmc = makeSmc("XAGUSD", "H1", MarketBias.BULLISH, pdRange = range),
            etfCandles = candles
        )

        assertTrue(report.isVerified)
        assertNull(EtfDealingRangeAuthority.classifyPdArray(range.swingLow + 0.1, range.swingLow, report))
        assertFalse(
            EtfDealingRangeAuthority.isInsideDealingRange(range.swingLow + 0.1, range.swingLow, report)
        )
    }
}
