package com.example

import com.example.core.TradeCopyHelper
import com.example.data.model.BreakMethod
import com.example.data.model.Candle
import com.example.data.model.FeedStatus
import com.example.data.model.JournalTrade
import com.example.data.model.MarketBias
import com.example.data.model.MarketQuote
import com.example.data.model.MitigationStatus
import com.example.data.model.MtfConfig
import com.example.data.model.ProviderType
import com.example.data.model.RiskConfig
import com.example.data.model.SetupStatus
import com.example.data.model.SmcConfig
import com.example.data.model.StructureEventType
import com.example.data.model.StructureTier
import com.example.data.model.SwingType
import com.example.data.model.Timeframe
import com.example.data.model.TradePlan
import com.example.data.network.EconomicEvent
import com.example.domain.engine.JournalAnalytics
import com.example.domain.engine.MtfEngine
import com.example.domain.engine.SessionEngine
import com.example.domain.engine.SignalMilestone
import com.example.domain.engine.SmcEngine
import com.example.domain.engine.TradeLifecycleEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Calendar
import java.util.TimeZone
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LkFxEngineTest {

    private fun makeCandle(
        index: Int,
        open: Double,
        high: Double,
        low: Double,
        close: Double,
        closed: Boolean = true,
        stepMs: Long = 3_600_000L,
        baseMs: Long = 1_700_000_000_000L
    ): Candle {
        val openMs = baseMs + index * stepMs
        return Candle(
            openTimeMs = openMs,
            closeTimeMs = openMs + stepMs - 1,
            open = open,
            high = high,
            low = low,
            close = close,
            volume = 100.0,
            closed = closed
        )
    }

    private fun buildBullishSeries(): List<Candle> {
        // Explicit wave creating confirmed swings and bullish break above 106
        val prices = listOf(
            // idx, o, h, l, c
            listOf(98.0, 99.0, 97.5, 98.5),   // 0
            listOf(98.5, 100.0, 98.0, 99.5),  // 1
            listOf(99.5, 101.0, 99.0, 100.5), // 2
            listOf(100.5, 103.0, 100.0, 102.5), // 3
            listOf(102.5, 106.0, 102.0, 105.0), // 4 swing high 106
            listOf(105.0, 105.2, 103.0, 103.5), // 5
            listOf(103.5, 103.8, 101.5, 102.0), // 6
            listOf(102.0, 102.5, 100.5, 101.0), // 7
            listOf(101.0, 101.5, 99.5, 100.8),  // 8 swing low 99.5
            listOf(100.8, 102.5, 100.5, 102.0), // 9
            listOf(102.0, 104.0, 101.8, 103.6), // 10
            listOf(103.6, 105.5, 103.2, 105.0), // 11
            listOf(105.0, 109.0, 104.8, 108.5), // 12 strong BOS close above 106 + bullish FVG
            listOf(108.5, 110.5, 107.8, 110.0), // 13
            listOf(110.0, 112.0, 109.0, 111.2), // 14
            listOf(111.2, 111.5, 108.5, 109.0), // 15
            listOf(109.0, 109.2, 106.8, 107.2), // 16
            listOf(107.2, 107.5, 105.5, 106.5), // 17 HL swing low 105.5
            listOf(106.5, 108.8, 106.2, 108.5), // 18
            listOf(108.5, 111.0, 108.0, 110.5), // 19
            listOf(110.5, 114.5, 110.0, 114.0), // 20 HH break
            listOf(114.0, 116.0, 113.5, 115.2), // 21 external high; confirmed by following candles
            listOf(115.2, 115.5, 114.2, 114.8), // 22
            listOf(114.8, 115.0, 113.8, 114.4), // 23
            listOf(114.4, 114.8, 113.5, 114.0)  // 24
        )
        return prices.mapIndexed { i, p -> makeCandle(i, p[0], p[1], p[2], p[3]) }
    }

    private fun buildBearishSeries(): List<Candle> {
        val base = buildBullishSeries()
        // Mirror around 200 to produce clean downtrend
        return base.map { c ->
            c.copy(
                open = 220.0 - c.open,
                high = 220.0 - c.low,
                low = 220.0 - c.high,
                close = 220.0 - c.close
            )
        }
    }

    // --- SmcEngine tests ---

    @Test
    fun `smc engine handles insufficient history safely`() {
        val tiny = (0 until 5).map { makeCandle(it, 100.0, 101.0, 99.0, 100.5) }
        val result = SmcEngine.analyze("BTCUSDT", "H1", tiny)
        assertEquals(MarketBias.UNCLEAR, result.bias)
        assertTrue(result.structureEvents.isEmpty())
        assertTrue(result.fvgs.isEmpty())
    }

    @Test
    fun `smc engine detects bullish structure and confirmed swings`() {
        val cfg = SmcConfig(externalLeftBars = 3, externalRightBars = 3, internalLeftBars = 2, internalRightBars = 2)
        val result = SmcEngine.analyze("BTCUSDT", "H1", buildBullishSeries(), cfg)
        assertEquals(MarketBias.BULLISH, result.bias)
        assertTrue(result.externalSwings.any { it.type == SwingType.HIGH && it.confirmed && it.price == 106.0 })
        assertTrue(result.structureEvents.any { it.tier == StructureTier.EXTERNAL && it.direction == MarketBias.BULLISH && it.type == StructureEventType.BOS })
        assertNotNull(result.premiumDiscount)
    }

    @Test
    fun `smc engine detects bearish structure`() {
        val cfg = SmcConfig(externalLeftBars = 3, externalRightBars = 3, internalLeftBars = 2, internalRightBars = 2)
        val result = SmcEngine.analyze("ETHUSDT", "H4", buildBearishSeries(), cfg)
        assertEquals(MarketBias.BEARISH, result.bias)
        assertTrue(result.structureEvents.any { it.direction == MarketBias.BEARISH })
    }

    @Test
    fun `smc strategy output is external only and independent of internal swing settings`() {
        val candles = buildBullishSeries()
        val externalOnly = SmcEngine.analyze(
            "BTCUSDT",
            "H1",
            candles,
            SmcConfig(externalLeftBars = 3, externalRightBars = 3, internalLeftBars = 1, internalRightBars = 1)
        )
        val differentInternalSettings = SmcEngine.analyze(
            "BTCUSDT",
            "H1",
            candles,
            SmcConfig(externalLeftBars = 3, externalRightBars = 3, internalLeftBars = 8, internalRightBars = 6)
        )

        assertTrue(externalOnly.internalSwings.isEmpty())
        assertTrue(differentInternalSettings.internalSwings.isEmpty())
        assertTrue(externalOnly.externalSwings.all { it.confirmed })
        assertTrue(differentInternalSettings.externalSwings.all { it.confirmed })
        assertTrue(externalOnly.structureEvents.all { it.tier == StructureTier.EXTERNAL })
        assertEquals(externalOnly.bias, differentInternalSettings.bias)
        assertEquals(externalOnly.externalSwings, differentInternalSettings.externalSwings)
        assertEquals(externalOnly.structureEvents, differentInternalSettings.structureEvents)
        assertEquals(externalOnly.premiumDiscount, differentInternalSettings.premiumDiscount)
    }

    @Test
    fun `smc engine distinguishes wick break vs candle close break`() {
        val candles = listOf(
            makeCandle(0, 98.0, 99.0, 97.0, 98.5),
            makeCandle(1, 98.5, 100.0, 98.0, 99.5),
            makeCandle(2, 99.5, 101.0, 99.0, 100.5),
            makeCandle(3, 100.5, 105.0, 100.0, 104.0), // Swing high 105
            makeCandle(4, 104.0, 104.5, 101.0, 102.0),
            makeCandle(5, 102.0, 102.5, 100.0, 101.0),
            makeCandle(6, 101.0, 101.8, 99.5, 100.5),
            makeCandle(7, 100.5, 102.0, 100.0, 101.5),
            makeCandle(8, 101.5, 104.0, 101.0, 103.5),
            // Candle 9 wicks above 105 (106.5) but closes BELOW (104.2)
            makeCandle(9, 103.5, 106.5, 103.0, 104.2),
            makeCandle(10, 104.2, 104.6, 102.5, 103.0),
            makeCandle(11, 103.0, 103.2, 101.0, 101.5)
        )
        val closeCfg = SmcConfig(externalLeftBars = 2, externalRightBars = 2, breakMethod = BreakMethod.CANDLE_CLOSE)
        val wickCfg = SmcConfig(externalLeftBars = 2, externalRightBars = 2, breakMethod = BreakMethod.WICK)

        val closeRes = SmcEngine.analyze("BTCUSDT", "H1", candles, closeCfg)
        val wickRes = SmcEngine.analyze("BTCUSDT", "H1", candles, wickCfg)

        assertFalse(closeRes.structureEvents.any { it.tier == StructureTier.EXTERNAL && it.direction == MarketBias.BULLISH && it.levelPrice == 105.0 })
        assertTrue(wickRes.structureEvents.any { it.tier == StructureTier.EXTERNAL && it.direction == MarketBias.BULLISH && it.levelPrice == 105.0 })
    }

    @Test
    fun `smc engine detects fvg formation and mitigation states`() {
        val unmitigated = listOf(
            makeCandle(0, 100.0, 101.0, 99.0, 100.5),
            makeCandle(1, 100.5, 108.0, 100.4, 107.5),
            makeCandle(2, 107.5, 109.0, 105.0, 108.5), // Bullish FVG: [101.0, 105.0]
            makeCandle(3, 108.5, 109.5, 106.0, 109.0)
        )
        val fvg1 = SmcEngine.detectFvgs(unmitigated, "BTCUSDT", "H1", minGapPct = 0.01)
        assertEquals(1, fvg1.size)
        assertEquals(MitigationStatus.UNMITIGATED, fvg1.first().mitigation)

        val partial = unmitigated + makeCandle(4, 109.0, 109.0, 103.0, 106.0)
        val fvg2 = SmcEngine.detectFvgs(partial, "BTCUSDT", "H1", minGapPct = 0.01)
        assertEquals(MitigationStatus.PARTIAL, fvg2.first().mitigation)
        assertEquals(50.0, fvg2.first().mitigationPercent, 0.5)

        val mitigated = partial + makeCandle(5, 106.0, 106.2, 100.5, 102.0)
        val fvg3 = SmcEngine.detectFvgs(mitigated, "BTCUSDT", "H1", minGapPct = 0.01)
        assertEquals(MitigationStatus.MITIGATED, fvg3.first().mitigation)
        assertEquals(100.0, fvg3.first().mitigationPercent, 0.1)
    }

    @Test
    fun `smc engine detects order blocks and liquidity sweeps`() {
        val candles = listOf(
            makeCandle(0, 100.0, 101.0, 99.0, 100.0),
            makeCandle(1, 100.0, 102.0, 99.5, 101.5),
            makeCandle(2, 101.5, 106.0, 101.0, 105.0), // Swing high 106
            makeCandle(3, 105.0, 105.2, 102.5, 103.0),
            makeCandle(4, 103.0, 103.2, 100.2, 101.0),
            makeCandle(5, 101.0, 101.5, 99.8, 100.5),  // Swing low 99.8 & bearish origin candle
            makeCandle(6, 100.5, 107.5, 100.4, 107.2), // Strong bullish displacement + BOS
            makeCandle(7, 107.2, 110.0, 106.8, 109.5), // Leaves FVG
            makeCandle(8, 109.5, 111.0, 108.0, 109.0),
            makeCandle(9, 109.0, 109.2, 99.0, 101.5),  // Sweeps SSL 99.8 and reclaims above
            makeCandle(10, 101.5, 104.0, 101.0, 103.5),
            makeCandle(11, 103.5, 105.0, 103.0, 104.5)
        )
        val cfg = SmcConfig(externalLeftBars = 2, externalRightBars = 2, minFvgPct = 0.01, displacementAtrMultiple = 1.0)
        val res = SmcEngine.analyze("BTCUSDT", "H1", candles, cfg)
        assertTrue("Expected at least one OB", res.orderBlocks.isNotEmpty())
        assertTrue("Expected SSL sweep", res.sweeps.any { it.direction == MarketBias.BULLISH && it.reclaimed })
    }

    @Test
    fun `smc engine detects consolidation and avoids look-ahead on unclosed candle`() {
        val flat = (0 until 24).map { i ->
            makeCandle(i, 100.0, 100.4, 99.6, 100.0 + if (i % 2 == 0) 0.1 else -0.1)
        }
        val flatRes = SmcEngine.analyze("BTCUSDT", "H1", flat)
        assertTrue(flatRes.consolidation)
        assertEquals(MarketBias.RANGING, flatRes.bias)

        // Adding a huge unclosed candle must not alter confirmed external swing history
        val base = buildBullishSeries()
        val cfg = SmcConfig(externalLeftBars = 3, externalRightBars = 3)
        val before = SmcEngine.analyze("BTCUSDT", "H1", base, cfg)
        val withUnclosed = base + makeCandle(22, 115.2, 150.0, 80.0, 145.0, closed = false)
        val after = SmcEngine.analyze("BTCUSDT", "H1", withUnclosed, cfg)

        assertEquals(before.externalSwings.filter { it.confirmed }, after.externalSwings.filter { it.confirmed })
        assertEquals(before.structureEvents, after.structureEvents)
    }

    // --- MtfEngine tests ---

    @Test
    fun `mtf engine validates hierarchy and risk reward math`() {
        assertTrue(MtfEngine.isValidHierarchy(MtfConfig(Timeframe.H4, Timeframe.H1, Timeframe.M15)))
        assertFalse(MtfEngine.isValidHierarchy(MtfConfig(Timeframe.H1, Timeframe.H4, Timeframe.M15)))
        assertFalse(MtfEngine.isValidHierarchy(MtfConfig(Timeframe.H4, Timeframe.H1, Timeframe.H1)))

        val bullRr = MtfEngine.calculateRiskReward(MarketBias.BULLISH, entry = 100.0, stopLoss = 95.0, takeProfit = 115.0)
        assertNotNull(bullRr)
        assertEquals(3.0, bullRr!!, 0.001)

        val bearRr = MtfEngine.calculateRiskReward(MarketBias.BEARISH, entry = 100.0, stopLoss = 105.0, takeProfit = 85.0)
        assertNotNull(bearRr)
        assertEquals(3.0, bearRr!!, 0.001)

        assertNull(MtfEngine.calculateRiskReward(MarketBias.BULLISH, entry = 100.0, stopLoss = 105.0, takeProfit = 115.0))
    }

    @Test
    fun `mtf engine returns NO_TRADE when hierarchy invalid or direction ranging`() {
        val flat = (0 until 24).map { i ->
            makeCandle(i, 100.0, 100.3, 99.7, 100.0)
        }
        val flatSmc = SmcEngine.analyze("BTCUSDT", "H4", flat)
        val mtfRes = MtfEngine.analyze("BTCUSDT", MtfConfig(), flatSmc, flatSmc, flatSmc)
        assertEquals(SetupStatus.NO_TRADE, mtfRes.status)
        assertNull(mtfRes.tradePlan)

        val bullSmc = SmcEngine.analyze("BTCUSDT", "H4", buildBullishSeries(), SmcConfig(3, 3, 2, 2))
        val badHierarchy = MtfEngine.analyze("BTCUSDT", MtfConfig(Timeframe.M15, Timeframe.H1, Timeframe.H4), bullSmc, bullSmc, bullSmc)
        assertEquals(SetupStatus.NO_TRADE, badHierarchy.status)
    }

    @Test
    fun `mtf engine generates ordered entry SL TP1 and TP2 signal levels`() {
        val bullCandles = buildBullishSeries()
        // Pull back into discount zone while holding above protected HL (105.5) so bullish HH/HL stays intact
        val pullbackBull = bullCandles.dropLast(2) + listOf(
            makeCandle(20, 108.5, 109.0, 106.0, 106.5),
            makeCandle(21, 106.5, 107.2, 105.8, 106.8)
        )
        val smcCfg = SmcConfig(externalLeftBars = 2, externalRightBars = 2, internalLeftBars = 1, internalRightBars = 1, minFvgPct = 0.01)
        val dtfBull = SmcEngine.analyze("BTCUSDT", "H4", bullCandles, smcCfg)
        val etfBull = SmcEngine.analyze("BTCUSDT", "M15", pullbackBull, smcCfg)
        val bullMtf = MtfEngine.analyze(
            "BTCUSDT",
            MtfConfig(Timeframe.H4, Timeframe.H1, Timeframe.M15, requirePdAlignment = false, requireEtfConfirmation = false),
            dtfBull,
            etfBull,
            etfBull
        )
        val bullPlan = bullMtf.tradePlan
        assertNotNull("Expected bullish tradePlan with Entry/SL/TP1/TP2", bullPlan)
        bullPlan!!
        assertEquals(MarketBias.BULLISH, bullPlan.direction)
        assertTrue(bullPlan.stopLoss < bullPlan.entryMid)
        assertTrue(bullPlan.entryMid < bullPlan.takeProfit1)
        assertTrue(bullPlan.takeProfit1 < bullPlan.takeProfit2)
        assertEquals(bullPlan.takeProfit2, bullPlan.takeProfit, 0.0001)
        assertTrue(bullPlan.riskRewardTp1 > 0.0 && bullPlan.riskRewardTp1 <= bullPlan.riskRewardTp2)

        val bearCandles = buildBearishSeries()
        val pullbackBear = bearCandles.dropLast(2) + listOf(
            makeCandle(20, 111.5, 114.0, 111.0, 113.5),
            makeCandle(21, 113.5, 114.2, 112.8, 113.2)
        )
        val dtfBear = SmcEngine.analyze("ETHUSDT", "H4", bearCandles, smcCfg)
        val etfBear = SmcEngine.analyze("ETHUSDT", "M15", pullbackBear, smcCfg)
        val bearMtf = MtfEngine.analyze(
            "ETHUSDT",
            MtfConfig(Timeframe.H4, Timeframe.H1, Timeframe.M15, requirePdAlignment = false, requireEtfConfirmation = false),
            dtfBear,
            etfBear,
            etfBear
        )
        val bearPlan = bearMtf.tradePlan
        assertNotNull("Expected bearish tradePlan with Entry/SL/TP1/TP2", bearPlan)
        bearPlan!!
        assertEquals(MarketBias.BEARISH, bearPlan.direction)
        assertTrue(bearPlan.stopLoss > bearPlan.entryMid)
        assertTrue(bearPlan.entryMid > bearPlan.takeProfit1)
        assertTrue(bearPlan.takeProfit1 > bearPlan.takeProfit2)
        assertEquals(bearPlan.takeProfit2, bearPlan.takeProfit, 0.0001)
        assertTrue(bearPlan.riskRewardTp1 > 0.0 && bearPlan.riskRewardTp1 <= bearPlan.riskRewardTp2)
    }

    @Test
    fun `chart trade plan computes visible BUY and SELL levels on directional breakout charts`() {
        val cfg = SmcConfig(externalLeftBars = 2, externalRightBars = 2, internalLeftBars = 1, internalRightBars = 1, minFvgPct = 0.01)
        val bullSmc = SmcEngine.analyze("BTCUSDT", "H1", buildBullishSeries(), cfg)
        val bullChartPlan = MtfEngine.buildChartTradePlan("BTCUSDT", bullSmc)
        assertNotNull("Expected chart-grounded BUY signal on bullish breakout", bullChartPlan)
        bullChartPlan!!
        assertEquals(MarketBias.BULLISH, bullChartPlan.direction)
        assertTrue(bullChartPlan.stopLoss < bullChartPlan.entryMid)
        assertTrue(bullChartPlan.entryMid < bullChartPlan.takeProfit1)
        assertTrue(bullChartPlan.takeProfit1 <= bullChartPlan.takeProfit2)

        val bearSmc = SmcEngine.analyze("ETHUSDT", "H1", buildBearishSeries(), cfg)
        val bearChartPlan = MtfEngine.buildChartTradePlan("ETHUSDT", bearSmc)
        assertNotNull("Expected chart-grounded SELL signal on bearish breakdown", bearChartPlan)
        bearChartPlan!!
        assertEquals(MarketBias.BEARISH, bearChartPlan.direction)
        assertTrue(bearChartPlan.stopLoss > bearChartPlan.entryMid)
        assertTrue(bearChartPlan.entryMid > bearChartPlan.takeProfit1)
        assertTrue(bearChartPlan.takeProfit1 >= bearChartPlan.takeProfit2)
    }

    // --- SessionEngine tests ---

    @Test
    fun `session engine accurately applies DST for London and New York`() {
        // Summer: Wednesday July 15, 2026 13:30 UTC
        // London = BST (UTC+1) -> 14:30 local (OPEN: 08:00-17:00)
        // New York = EDT (UTC-4) -> 09:30 local (OPEN: 08:00-17:00)
        val summerCal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            set(2026, Calendar.JULY, 15, 13, 30, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val summerStatuses = SessionEngine.evaluateSessions(summerCal.timeInMillis)
        assertTrue(summerStatuses.first { it.name == "London" }.active)
        assertTrue(summerStatuses.first { it.name == "New York" }.active)
        assertTrue(SessionEngine.activeOverlaps(summerStatuses).contains("London / New York Overlap"))

        // Winter: Wednesday January 14, 2026 12:30 UTC
        // London = GMT (UTC+0) -> 12:30 local (OPEN)
        // New York = EST (UTC-5) -> 07:30 local (CLOSED - opens at 13:00 UTC)
        val winterCal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            set(2026, Calendar.JANUARY, 14, 12, 30, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val winterStatuses = SessionEngine.evaluateSessions(winterCal.timeInMillis)
        assertTrue(winterStatuses.first { it.name == "London" }.active)
        assertFalse(winterStatuses.first { it.name == "New York" }.active)
    }

    @Test
    fun `session engine computes PDH and PDL from previous UTC day candles`() {
        val todayUtc = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            set(2026, Calendar.JULY, 15, 12, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val yesterdayMid = todayUtc - 86_400_000L
        val candles = listOf(
            Candle(yesterdayMid - 3_600_000L, yesterdayMid - 1, 100.0, 112.5, 98.2, 105.0),
            Candle(yesterdayMid, yesterdayMid + 3_599_999L, 105.0, 118.0, 101.0, 110.0),
            Candle(todayUtc - 3_600_000L, todayUtc - 1, 110.0, 130.0, 108.0, 125.0)
        )
        val levels = SessionEngine.computeSessionLevels(candles, nowMs = todayUtc)
        assertEquals(118.0, levels.previousDayHigh!!, 0.001)
        assertEquals(98.2, levels.previousDayLow!!, 0.001)
    }

    // --- JournalAnalytics tests ---

    @Test
    fun `journal analytics handles zero trades cleanly`() {
        val perf = JournalAnalytics.compute(emptyList())
        assertEquals(0, perf.totalTrades)
        assertNull(perf.winRate)
        assertNull(perf.profitFactor)
        assertEquals(0.0, perf.netPnl, 0.001)
        assertEquals(0.0, perf.maxDrawdown, 0.001)
    }

    @Test
    fun `journal analytics calculates win rate profit factor drawdown and R multiple`() {
        val trades = listOf(
            JournalTrade(id = "1", symbol = "BTCUSDT", direction = "LONG", status = "WIN", entryPrice = 100.0, stopLoss = 95.0, takeProfit = 115.0, exitPrice = 115.0, actualPnl = 300.0, rMultiple = 3.0, strategy = "FVG", entryTimeMs = 1L, exitTimeMs = 2L, followedRules = true, followedRisk = true),
            JournalTrade(id = "2", symbol = "ETHUSDT", direction = "SHORT", status = "LOSS", entryPrice = 200.0, stopLoss = 210.0, takeProfit = 180.0, exitPrice = 210.0, actualPnl = -100.0, rMultiple = -1.0, strategy = "FVG", entryTimeMs = 3L, exitTimeMs = 4L, followedRules = false, followedRisk = true),
            JournalTrade(id = "3", symbol = "SOLUSDT", direction = "LONG", status = "LOSS", entryPrice = 50.0, stopLoss = 48.0, takeProfit = 56.0, exitPrice = 48.0, actualPnl = -50.0, rMultiple = -1.0, strategy = "Sweep", entryTimeMs = 5L, exitTimeMs = 6L, followedRules = true, followedRisk = false)
        )
        val perf = JournalAnalytics.compute(trades)
        assertEquals(3, perf.closedTrades)
        assertEquals(33.333, perf.winRate!!, 0.05)
        assertEquals(2.0, perf.profitFactor!!, 0.001) // 300 / 150
        assertEquals(150.0, perf.netPnl, 0.001)
        assertEquals(150.0, perf.maxDrawdown, 0.001) // peak 300 -> 150
        assertEquals(2, perf.maxConsecutiveLosses)

        val rLong = JournalAnalytics.calculateRMultiple("LONG", 100.0, 95.0, 110.0)
        assertEquals(2.0, rLong!!, 0.001)
        val rShort = JournalAnalytics.calculateRMultiple("SHORT", 100.0, 105.0, 90.0)
        assertEquals(2.0, rShort!!, 0.001)
    }

    @Test
    fun `position sizing validates inputs and exports CSV and JSON`() {
        val cfg = RiskConfig(accountBalance = 10_000.0, riskPercent = 1.0, minRiskReward = 2.0)
        val ok = JournalAnalytics.calculatePositionSize(
            config = cfg,
            direction = MarketBias.BULLISH,
            entry = 100.0,
            stopLoss = 95.0,
            takeProfit = 115.0,
            contractSize = 1.0,
            quoteIsUsd = true
        )
        assertTrue(ok.valid)
        assertEquals(100.0, ok.riskAmount, 0.001)
        assertEquals(20.0, ok.units!!, 0.001)
        assertEquals(300.0, ok.potentialReward!!, 0.001)
        assertTrue(ok.warnings.isEmpty())

        val bad = JournalAnalytics.calculatePositionSize(
            config = cfg,
            direction = MarketBias.BULLISH,
            entry = 100.0,
            stopLoss = 105.0,
            takeProfit = 115.0,
            contractSize = null,
            quoteIsUsd = false
        )
        assertFalse(bad.valid)
        assertTrue(bad.warnings.size >= 3)

        val sample = listOf(
            JournalTrade(id = "t1", symbol = "BTCUSDT", direction = "LONG", status = "WIN", entryPrice = 60000.0, stopLoss = 59000.0, takeProfit = 63000.0, actualPnl = 300.0, rMultiple = 3.0, strategy = "OB + \"FVG\"")
        )
        val csv = JournalAnalytics.exportCsv(sample)
        assertTrue(csv.contains("BTCUSDT"))
        assertTrue(csv.contains("\"OB + \"\"FVG\"\"\""))

        val json = JournalAnalytics.exportJson(sample)
        assertTrue(json.contains("\"symbol\": \"BTCUSDT\""))
    }

    @Test
    fun `fx quote conversion calculates accurate JPY cross-pair lot sizing and floating PnL`() {
        val quotes = mapOf(
            "USDJPY" to MarketQuote("USDJPY", price = 150.0, providerName = "Twelve Data", feedStatus = FeedStatus.LIVE),
            "GBPUSD" to MarketQuote("GBPUSD", price = 1.25, providerName = "Twelve Data", feedStatus = FeedStatus.LIVE)
        )
        val jpyRate = JournalAnalytics.convertQuoteToUsdRate("JPY", quotes)
        assertNotNull(jpyRate)
        assertEquals(1.0 / 150.0, jpyRate!!, 0.00001)

        val gbpRate = JournalAnalytics.convertQuoteToUsdRate("GBP", quotes)
        assertEquals(1.25, gbpRate!!, 0.0001)

        // Risk $100 on GBPJPY with 0.50 JPY stop distance (50 pips) at USDJPY = 150.0
        // Units = 100 / (0.50 * (1/150)) = 30,000 -> 0.30 standard lots
        val cfg = RiskConfig(accountBalance = 10_000.0, riskPercent = 1.0, minRiskReward = 2.0)
        val sized = JournalAnalytics.calculatePositionSize(
            config = cfg,
            direction = MarketBias.BULLISH,
            entry = 190.00,
            stopLoss = 189.50,
            takeProfit = 191.50,
            contractSize = 100_000.0,
            quoteIsUsd = false,
            quoteToUsdRate = jpyRate
        )
        assertTrue(sized.valid)
        assertEquals(0.30, sized.lots!!, 0.001)

        // Floating PnL on open GBPJPY LONG 0.30 lots moving +1.00 JPY -> +$200 USD
        val gbpjpyQuote = quotes + ("GBPJPY" to MarketQuote("GBPJPY", price = 191.00, providerName = "Twelve Data", feedStatus = FeedStatus.LIVE))
        val openStatus = TradeLifecycleEngine.evaluateOpenTrade(
            JournalTrade(
                symbol = "GBPJPY",
                direction = "LONG",
                status = "OPEN",
                entryPrice = 190.00,
                stopLoss = 189.50,
                takeProfit = 191.50,
                positionSize = 0.30
            ),
            gbpjpyQuote
        )
        assertEquals(200.0, openStatus.floatingPnlUsd!!, 0.1)
        assertEquals(2.0, openStatus.liveRMultiple!!, 0.01)
        assertEquals("+2.0R (BE safe)", openStatus.milestoneLabel)
    }

    @Test
    fun `mtf engine detects wide live spread and ATR volatility buffer`() {
        val cfg = SmcConfig(externalLeftBars = 2, externalRightBars = 2, internalLeftBars = 1, internalRightBars = 1, minFvgPct = 0.01)
        val bullSmc = SmcEngine.analyze("BTCUSDT", "H1", buildBullishSeries(), cfg)
        assertTrue(bullSmc.atrValue > 0.0)

        val wideSpreadQuote = MarketQuote(
            symbol = "BTCUSDT",
            price = 115.0,
            bid = 112.0,
            ask = 118.0,
            spread = 6.0, // huge % of stop distance
            providerName = "Binance Public",
            feedStatus = FeedStatus.LIVE
        )
        val plan = MtfEngine.buildChartTradePlan("BTCUSDT", bullSmc, wideSpreadQuote)
        assertNotNull(plan)
        assertTrue(plan!!.atrBuffer > 0.0)
        assertNotNull(plan.spreadWarning)
        assertTrue(plan.spreadWarning!!.contains("Wide live spread"))
    }

    @Test
    fun `trade lifecycle detects milestones and news countdown warnings`() {
        val bullPlan = TradePlan(
            symbol = "EURUSD",
            direction = MarketBias.BULLISH,
            entryZoneLow = 100.0,
            entryZoneHigh = 102.0,
            entryMid = 101.0,
            stopLoss = 97.0,
            takeProfit = 111.0,
            takeProfit1 = 106.0,
            takeProfit2 = 111.0,
            riskReward = 2.5,
            riskRewardTp1 = 1.25,
            riskRewardTp2 = 2.5,
            invalidationLevel = 97.0,
            timeframe = "H1",
            evidence = listOf("BOS + FVG"),
            invalidationReason = "Close below 97.0"
        )
        assertEquals(SignalMilestone.ENTRY_TRIGGERED, TradeLifecycleEngine.evaluatePlanMilestone(bullPlan, 101.5))
        assertEquals(SignalMilestone.TP1_HIT, TradeLifecycleEngine.evaluatePlanMilestone(bullPlan, 106.5))
        assertEquals(SignalMilestone.TP2_HIT, TradeLifecycleEngine.evaluatePlanMilestone(bullPlan, 111.0))
        assertEquals(SignalMilestone.SL_HIT, TradeLifecycleEngine.evaluatePlanMilestone(bullPlan, 96.8))
        assertNull(TradeLifecycleEngine.evaluatePlanMilestone(bullPlan, 104.0))

        val now = 1_780_000_000_000L
        val events = listOf(
            EconomicEvent("ev1", "NFP", "USD", "High", now + 25 * 60_000L, "180K", "175K"),
            EconomicEvent("ev2", "CPI", "JPY", "Low", now + 10 * 60_000L, "2.1%", "2.0%")
        )
        val eurUsdWarn = TradeLifecycleEngine.findUpcomingNewsWarning("EURUSD", events, now)
        assertNotNull(eurUsdWarn)
        assertTrue(eurUsdWarn!!.contains("USD") && eurUsdWarn.contains("25m") && eurUsdWarn.contains("NFP"))
        assertNull(TradeLifecycleEngine.findUpcomingNewsWarning("EURGBP", events, now))

        val copiedText = TradeCopyHelper.formatFullSignal("EURUSD", bullPlan)
        assertTrue(copiedText.contains("EURUSD BUY"))
        assertTrue(copiedText.contains("TP1:") && copiedText.contains("TP2:"))

        val usdQuotes = mapOf("EURUSD" to MarketQuote("EURUSD", price = 1.08, providerName = "Deriv Public", feedStatus = FeedStatus.LIVE))
        val fxLotPlan = bullPlan.copy(entryMid = 1.0850, stopLoss = 1.0800)
        // $10,000 * 1% = $100 risk / (0.0050 * 100,000) = 0.20 lots
        val autoLots = TradeLifecycleEngine.calculateRecommendedSize("EURUSD", fxLotPlan, 10_000.0, 1.0, usdQuotes)
        assertEquals(0.20, autoLots!!, 0.001)
    }

    @Test
    fun `session engine evaluates ICT killzones and FX weekend state`() {
        // Wednesday July 15, 2026 13:30 UTC -> 09:30 NY EDT -> inside NY AM Killzone (08:30-11:00 NY)
        val nyAmUtc = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            set(2026, Calendar.JULY, 15, 13, 30, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        assertFalse(SessionEngine.isFxWeekendClosed(nyAmUtc))
        val kz = SessionEngine.evaluateKillzones(nyAmUtc)
        assertTrue(kz.first { it.name == "NY AM Killzone" }.active)
        assertFalse(kz.first { it.name == "London Open Killzone" }.active)

        // Saturday July 18, 2026 12:00 UTC -> FX Weekend Closed
        val satUtc = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            set(2026, Calendar.JULY, 18, 12, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        assertTrue(SessionEngine.isFxWeekendClosed(satUtc))
        assertTrue(SessionEngine.evaluateKillzones(satUtc).none { it.active })
    }

    @Test
    fun `open trade evaluator detects TP HIT and SL HIT milestones`() {
        val trade = JournalTrade(
            id = "tr1",
            symbol = "EURUSD",
            direction = "LONG",
            status = "OPEN",
            entryPrice = 1.0850,
            stopLoss = 1.0800,
            takeProfit = 1.0950,
            positionSize = 0.20
        )
        val tpQuote = mapOf("EURUSD" to MarketQuote("EURUSD", price = 1.0960, providerName = "Deriv", feedStatus = FeedStatus.LIVE))
        val tpRes = TradeLifecycleEngine.evaluateOpenTrade(trade, tpQuote)
        assertEquals("TP HIT", tpRes.milestoneLabel)

        val slQuote = mapOf("EURUSD" to MarketQuote("EURUSD", price = 1.0790, providerName = "Deriv", feedStatus = FeedStatus.LIVE))
        val slRes = TradeLifecycleEngine.evaluateOpenTrade(trade, slQuote)
        assertEquals("SL HIT", slRes.milestoneLabel)
    }

    @Test
    fun `mtf engine blocks trade plan when ETF or CETF is opposite DTF without CHOCH`() {
        val smcCfg = SmcConfig(externalLeftBars = 2, externalRightBars = 2, internalLeftBars = 1, internalRightBars = 1, minFvgPct = 0.01)
        val dtfBull = SmcEngine.analyze("EURUSD", "H4", buildBullishSeries(), smcCfg)
        val bearSeries = SmcEngine.analyze("EURUSD", "M15", buildBearishSeries(), smcCfg)
        val bullCtf = SmcEngine.analyze("EURUSD", "M1", buildBullishSeries(), smcCfg)

        // DTF Bullish (HH/HL) + ETF Bearish (LH/LL) -> MUST block signal and demand Bullish CHOCH/MSS
        val etfConflict = MtfEngine.analyze(
            "EURUSD",
            MtfConfig(Timeframe.H4, Timeframe.M15, Timeframe.M1, requirePdAlignment = false, requireEtfConfirmation = true),
            dtfBull,
            bearSeries,
            bullCtf
        )
        assertEquals(SetupStatus.WAITING, etfConflict.status)
        assertNull("Must not emit a signal when ETF is opposite DTF", etfConflict.tradePlan)
        assertTrue(etfConflict.missingConditions.any { it.contains("CHOCH", ignoreCase = true) })

        // DTF Bullish (HH/HL) + ETF Bullish (HH/HL) + CETF Bearish (LH/LL) -> MUST block signal
        val cetfConflict = MtfEngine.analyze(
            "EURUSD",
            MtfConfig(Timeframe.H4, Timeframe.M15, Timeframe.M1, requirePdAlignment = false, requireEtfConfirmation = true),
            dtfBull,
            bullCtf,
            bearSeries
        )
        assertEquals(SetupStatus.WAITING, cetfConflict.status)
        assertNull("Must not emit a signal when CETF is opposite DTF", cetfConflict.tradePlan)
        assertTrue(cetfConflict.missingConditions.any { it.contains("CHOCH", ignoreCase = true) })
    }

    @Test
    fun `smc engine detects inversion fvg and exposes consequent encroachment`() {
        val candles = listOf(
            makeCandle(0, 100.0, 101.0, 99.0, 100.5),
            makeCandle(1, 100.5, 108.0, 100.4, 107.5),
            makeCandle(2, 107.5, 109.0, 105.0, 108.5), // Bullish FVG [101.0, 105.0], CE = 103.0
            makeCandle(3, 108.5, 108.6, 100.0, 100.2), // Decisive close below 101.0 -> flips to bearish IFVG
            makeCandle(4, 100.2, 100.8, 98.5, 99.0)
        )
        val fvgs = SmcEngine.detectFvgs(candles, "BTCUSDT", "H1", minGapPct = 0.01)
        val ifvg = fvgs.firstOrNull { it.isInversion }
        assertNotNull("Expected Inversion FVG after decisive close through bullish FVG", ifvg)
        assertEquals(MarketBias.BEARISH, ifvg!!.direction)
        assertEquals(103.0, ifvg.consequentEncroachment, 0.001)
    }

    @Test
    fun `smc engine wires session PDH and PDL liquidity levels`() {
        val sess = com.example.data.model.SessionLevelSet(
            previousDayHigh = 120.0,
            previousDayLow = 95.0,
            previousWeekHigh = 125.0,
            previousWeekLow = 90.0
        )
        val cfg = SmcConfig(externalLeftBars = 2, externalRightBars = 2)
        val res = SmcEngine.analyze("EURUSD", "H1", buildBullishSeries(), cfg, sessionLevels = sess)
        assertTrue(res.liquidityLevels.any { it.label == "PDH (BSL)" && it.price == 120.0 })
        assertTrue(res.liquidityLevels.any { it.label == "PDL (SSL)" && it.price == 95.0 })
        assertTrue(res.liquidityLevels.any { it.label == "PWH (BSL)" && it.price == 125.0 })
        assertTrue(res.liquidityLevels.any { it.label == "PWL (SSL)" && it.price == 90.0 })
    }

    @Test
    fun `premium discount range enforces strict 50 pct and OTE zone checks`() {
        val pd = com.example.data.model.PremiumDiscountRange(
            swingHigh = 100.0,
            swingLow = 0.0,
            highTimeMs = 2L,
            lowTimeMs = 1L,
            currentPrice = 30.0,
            tier = StructureTier.EXTERNAL
        )
        assertTrue(pd.isInOteFor(MarketBias.BULLISH)) // 0.618-0.786 retrace = 21.4..38.2
        assertFalse(pd.isInOteFor(MarketBias.BEARISH))
        assertEquals("Discount", pd.zoneLabel)

        val eq = pd.copy(currentPrice = 50.0)
        assertEquals("Equilibrium", eq.zoneLabel)
    }

    @Test
    fun `stateful lifecycle never fires TP before fill and moves stop to breakeven after TP1`() {
        val plan = TradePlan(
            symbol = "EURUSD",
            direction = MarketBias.BULLISH,
            entryZoneLow = 100.0,
            entryZoneHigh = 102.0,
            entryMid = 101.0,
            stopLoss = 97.0,
            takeProfit = 111.0,
            takeProfit1 = 106.0,
            takeProfit2 = 111.0,
            riskReward = 2.5,
            riskRewardTp1 = 1.25,
            riskRewardTp2 = 2.5,
            invalidationLevel = 97.0,
            timeframe = "H1",
            evidence = listOf("BOS + FVG"),
            invalidationReason = "Close below 97.0"
        )
        // Before entry is filled, hitting TP1 or TP2 MUST NOT fire target alerts
        assertNull(TradeLifecycleEngine.evaluateStatefulMilestone(plan, 106.5, entryFilled = false))
        assertNull(TradeLifecycleEngine.evaluateStatefulMilestone(plan, 112.0, entryFilled = false))
        assertEquals(SignalMilestone.ENTRY_TRIGGERED, TradeLifecycleEngine.evaluateStatefulMilestone(plan, 101.0, entryFilled = false))

        // After entry filled, TP1 triggers SL->BE signal
        assertEquals(SignalMilestone.TP1_HIT, TradeLifecycleEngine.evaluateStatefulMilestone(plan, 106.5, entryFilled = true, tp1AlreadyHit = false))
        // After TP1 hit, stop is trailed to entryMid (101.0), so dipping to 100.5 triggers SL_HIT (BE)
        assertEquals(SignalMilestone.SL_HIT, TradeLifecycleEngine.evaluateStatefulMilestone(plan, 100.5, entryFilled = true, tp1AlreadyHit = true))
        // Reaching TP2 after TP1 fires TP2_HIT
        assertEquals(SignalMilestone.TP2_HIT, TradeLifecycleEngine.evaluateStatefulMilestone(plan, 111.2, entryFilled = true, tp1AlreadyHit = true))
    }

    @Test
    fun `correlation warning and daily max loss circuit breaker detect portfolio risk`() {
        val openEur = JournalTrade(id = "1", symbol = "EURUSD", direction = "LONG", status = "OPEN", entryPrice = 1.08, stopLoss = 1.075, takeProfit = 1.095)
        val warn = TradeLifecycleEngine.evaluateCorrelationWarning("GBPUSD", MarketBias.BULLISH, listOf(openEur))
        assertNotNull("Expected stacked short USD warning", warn)
        assertTrue(warn!!.contains("SHORT USD"))

        val noWarn = TradeLifecycleEngine.evaluateCorrelationWarning("USDCHF", MarketBias.BULLISH, listOf(openEur))
        assertNull(noWarn)

        val now = 1_780_000_000_000L
        val lossTrades = listOf(
            JournalTrade(id = "l1", symbol = "EURUSD", direction = "LONG", status = "LOSS", entryPrice = 1.08, stopLoss = 1.075, takeProfit = 1.095, actualPnl = -350.0, entryTimeMs = now - 10_000L, exitTimeMs = now - 5_000L)
        )
        assertTrue(TradeLifecycleEngine.isDailyLossLimitReached(lossTrades, accountBalance = 10_000.0, maxDailyLossPct = 3.0, nowMs = now))
        assertFalse(TradeLifecycleEngine.isDailyLossLimitReached(lossTrades, accountBalance = 20_000.0, maxDailyLossPct = 3.0, nowMs = now))
    }

    @Test
    fun `journal analytics computes expectancy commission and pair or session breakdowns`() {
        val netPnl = JournalAnalytics.calculatePnl(
            direction = "LONG",
            entry = 100.0,
            exit = 110.0,
            size = 2.0,
            contractSize = 1.0,
            quoteToUsdRate = 1.0,
            commission = 3.5
        )
        assertEquals(16.5, netPnl!!, 0.001)

        val trades = listOf(
            JournalTrade(id = "1", symbol = "EURUSD", sessionName = "London", direction = "LONG", status = "WIN", entryPrice = 1.08, stopLoss = 1.075, takeProfit = 1.095, actualPnl = 300.0, rMultiple = 3.0, strategy = "OB"),
            JournalTrade(id = "2", symbol = "EURUSD", sessionName = "New York", direction = "SHORT", status = "LOSS", entryPrice = 1.09, stopLoss = 1.095, takeProfit = 1.075, actualPnl = -100.0, rMultiple = -1.0, strategy = "OB"),
            JournalTrade(id = "3", symbol = "XAUUSD", sessionName = "London", direction = "LONG", status = "LOSS", entryPrice = 2400.0, stopLoss = 2390.0, takeProfit = 2430.0, actualPnl = -100.0, rMultiple = -1.0, strategy = "FVG")
        )
        val perf = JournalAnalytics.compute(trades)
        // Expectancy ($) = (1/3)*300 - (2/3)*100 = 33.333
        assertEquals(33.333, perf.expectancyUsd!!, 0.05)
        // Expectancy (R) = (1/3)*3 - (2/3)*1 = 0.333
        assertEquals(0.333, perf.expectancyR!!, 0.01)
        assertEquals(2, perf.pairStats.size)
        assertEquals("EURUSD", perf.pairStats.first().strategy)
        assertEquals(2, perf.sessionStats.size)
        assertEquals("London", perf.sessionStats.first().strategy)
    }

    @Test
    fun `app check dummy error token decoder extracts underlying error and accepts valid JWT shape`() {
        val dummyErrJson = """{"error":"reCAPTCHA Enterprise verification failed"}"""
        val b64 = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(dummyErrJson.toByteArray())
        assertEquals("reCAPTCHA Enterprise verification failed", com.example.core.extractDummyTokenError(b64))
        assertNull(com.example.core.extractDummyTokenError("eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiIxMjMifQ.c2ln"))
        assertEquals("Empty App Check token.", com.example.core.extractDummyTokenError(""))
    }

    @Test
    fun `price alert evaluator triggers all 7 supported institutional alert conditions`() {
        val quote = MarketQuote(
            symbol = "EURUSD",
            price = 1.0950,
            changePercent24h = 2.4,
            high24h = 1.0960,
            low24h = 1.0800,
            providerName = "OANDA Direct",
            feedStatus = FeedStatus.LIVE
        )
        val sess = com.example.data.model.SessionLevelSet(
            previousDayHigh = 1.0920,
            previousDayLow = 1.0810,
            londonHigh = 1.0940,
            londonLow = 1.0820
        )

        assertNotNull(TradeLifecycleEngine.evaluatePriceAlert(
            com.example.data.model.PriceAlert(id = "a1", symbol = "EURUSD", condition = "CROSS_ABOVE", targetValue = 1.0940),
            quote, sess
        ))
        assertNull(TradeLifecycleEngine.evaluatePriceAlert(
            com.example.data.model.PriceAlert(id = "a2", symbol = "EURUSD", condition = "CROSS_ABOVE", targetValue = 1.1000),
            quote, sess
        ))
        assertNotNull(TradeLifecycleEngine.evaluatePriceAlert(
            com.example.data.model.PriceAlert(id = "a3", symbol = "EURUSD", condition = "CROSS_BELOW", targetValue = 1.0960),
            quote, sess
        ))
        assertNotNull(TradeLifecycleEngine.evaluatePriceAlert(
            com.example.data.model.PriceAlert(id = "a4", symbol = "EURUSD", condition = "PCT_MOVE", targetValue = 2.0),
            quote, sess
        ))
        assertNotNull(TradeLifecycleEngine.evaluatePriceAlert(
            com.example.data.model.PriceAlert(id = "a5", symbol = "EURUSD", condition = "PDH", targetValue = 0.0),
            quote, sess
        ))
        assertNull(TradeLifecycleEngine.evaluatePriceAlert(
            com.example.data.model.PriceAlert(id = "a6", symbol = "EURUSD", condition = "PDL", targetValue = 0.0),
            quote, sess
        ))
        assertNotNull(TradeLifecycleEngine.evaluatePriceAlert(
            com.example.data.model.PriceAlert(id = "a7", symbol = "EURUSD", condition = "SESSION_HIGH", targetValue = 0.0),
            quote, sess
        ))
        val lowQuote = quote.copy(price = 1.0805)
        assertNotNull(TradeLifecycleEngine.evaluatePriceAlert(
            com.example.data.model.PriceAlert(id = "a8", symbol = "EURUSD", condition = "PDL", targetValue = 0.0),
            lowQuote, sess
        ))
        assertNotNull(TradeLifecycleEngine.evaluatePriceAlert(
            com.example.data.model.PriceAlert(id = "a9", symbol = "EURUSD", condition = "SESSION_LOW", targetValue = 0.0),
            lowQuote, sess
        ))
    }

    @Test
    fun `preferences store persists showSwings toggle and guest mode trades alerts and analyses`() = runBlocking {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val store = com.example.data.local.PreferencesStore(ctx)

        store.updateOverlays(com.example.data.local.ChartOverlaySettings(showSwings = true))
        val prefs = store.preferencesFlow.first()
        assertTrue(prefs.overlays.showSwings)

        val trade = JournalTrade(symbol = "XAUUSD", direction = "LONG", status = "OPEN", entryPrice = 2400.0, stopLoss = 2390.0, takeProfit = 2430.0)
        store.saveGuestTrade(trade)
        val trades = store.guestTradesFlow.first()
        assertTrue(trades.any { it.symbol == "XAUUSD" && it.entryPrice == 2400.0 })

        val alert = com.example.data.model.PriceAlert(symbol = "XAUUSD", condition = "PDH", targetValue = 0.0)
        store.saveGuestAlert(alert)
        val alerts = store.guestAlertsFlow.first()
        assertTrue(alerts.any { it.symbol == "XAUUSD" && it.condition == "PDH" })

        val analysis = com.example.data.model.SavedAnalysis(symbol = "XAUUSD", provider = "SMC_ENGINE", bias = "BULLISH", summary = "Test guest save")
        store.saveGuestAnalysis(analysis)
        val analyses = store.guestAnalysesFlow.first()
        assertTrue(analyses.any { it.symbol == "XAUUSD" && it.summary == "Test guest save" })
    }

    @Test
    fun `dual chart tick updater buckets direction H4 and entry M15 candles independently`() {
        val baseH4 = 1_700_006_400_000L // aligned to 4h boundary (multiple of 14_400_000)
        val stepM15 = 15L * 60_000L
        val stepH4 = 240L * 60_000L

        val dirInitial = listOf(
            Candle(baseH4, baseH4 + stepH4 - 1L, 1.0800, 1.0820, 1.0790, 1.0810, closed = false)
        )
        val entryInitial = listOf(
            Candle(baseH4, baseH4 + stepM15 - 1L, 1.0800, 1.0815, 1.0795, 1.0810, closed = false)
        )

        // Tick 20 minutes after baseH4: still inside the same H4 bar, but rolls M15 to a new candle
        val tickTimeMs = baseH4 + 20L * 60_000L
        val (dirAfter, dirRolled) = com.example.ui.viewmodel.DualChartTickUpdater.applyTickToCandles(
            dirInitial, price = 1.0840, tickTimeMs = tickTimeMs, timeframe = Timeframe.H4
        )
        val (entryAfter, entryRolled) = com.example.ui.viewmodel.DualChartTickUpdater.applyTickToCandles(
            entryInitial, price = 1.0840, tickTimeMs = tickTimeMs, timeframe = Timeframe.M15
        )

        assertFalse("H4 bar should remain open within same 4h bucket", dirRolled)
        assertEquals(1, dirAfter.size)
        assertEquals(1.0840, dirAfter.last().high, 0.00001)
        assertEquals(1.0840, dirAfter.last().close, 0.00001)

        assertTrue("M15 bar should roll into new 15m candle", entryRolled)
        assertEquals(2, entryAfter.size)
        assertTrue("Previous M15 bar must be marked closed on rollover", entryAfter.first().closed)
        assertFalse(entryAfter.last().closed)
        assertEquals(baseH4 + stepM15, entryAfter.last().openTimeMs)
        assertEquals(1.0840, entryAfter.last().open, 0.00001)
    }

    @Test
    fun `dual chart live candle updater detects rollover and closes previous bar`() {
        val t0 = 1_700_000_000_000L
        val step = 900_000L
        val existing = listOf(
            Candle(t0, t0 + step - 1L, 100.0, 102.0, 99.5, 101.0, closed = false)
        )
        val nextLive = Candle(t0 + step, t0 + 2 * step - 1L, 101.0, 101.8, 100.9, 101.6, closed = false)

        val (updated, shouldRecompute) = com.example.ui.viewmodel.DualChartTickUpdater.applyLiveCandleUpdate(existing, nextLive)
        assertTrue("Rollover must trigger SMC/session recomputation", shouldRecompute)
        assertEquals(2, updated.size)
        assertTrue("Previous candle should be finalized as closed", updated[0].closed)
        assertEquals(101.6, updated[1].close, 0.0001)
    }

    @Test
    fun `trade lifecycle extracts base and quote currencies for calendar pair filtering`() {
        assertEquals(setOf("EUR", "JPY"), TradeLifecycleEngine.currenciesForSymbol("EURJPY"))
        assertEquals(setOf("USD"), TradeLifecycleEngine.currenciesForSymbol("XAUUSD"))
        assertEquals(setOf("USD"), TradeLifecycleEngine.currenciesForSymbol("BTCUSDT"))
    }

    @Test
    fun `smc engine ignores minor lower high pullbacks so uptrend does not fire bogus mid-range BOS`() {
        val cfg = SmcConfig(externalLeftBars = 2, externalRightBars = 2, internalLeftBars = 1, internalRightBars = 1)
        val candles = listOf(
            makeCandle(0, 98.0, 99.0, 97.5, 98.5),
            makeCandle(1, 98.5, 100.0, 98.0, 99.5),
            makeCandle(2, 99.5, 105.0, 99.0, 104.0),  // swing high 105
            makeCandle(3, 104.0, 104.2, 101.0, 101.5),
            makeCandle(4, 101.5, 101.8, 99.5, 100.5), // swing low 99.5
            makeCandle(5, 100.5, 108.0, 100.0, 107.0), // BOS above 105 -> BULLISH
            makeCandle(6, 107.0, 112.0, 106.5, 111.0), // Macro swing high 112.0
            makeCandle(7, 111.0, 111.2, 107.5, 108.0),
            makeCandle(8, 108.0, 108.2, 105.0, 105.5), // swing low 105.0
            makeCandle(9, 105.5, 107.0, 105.2, 106.5),
            makeCandle(10, 106.5, 109.0, 106.0, 108.0), // Lower high 109.0 (< 112.0)
            makeCandle(11, 108.0, 108.2, 105.8, 106.2),
            makeCandle(12, 106.2, 107.0, 105.6, 106.4), // confirms 109.0 as LH
            makeCandle(13, 106.4, 110.2, 106.2, 110.0), // Recovers above LH 109.0 but STILL below 112.0!
            makeCandle(14, 110.0, 110.5, 109.0, 109.5),
            makeCandle(15, 109.5, 110.0, 108.8, 109.2)
        )
        val res = SmcEngine.analyze("EURUSD", "H4", candles, cfg)
        val extBullEvents = res.structureEvents.filter { it.tier == StructureTier.EXTERNAL && it.direction == MarketBias.BULLISH }
        assertEquals("Only the true macro break above 105.0 should appear, not mid-range 109.0", 1, extBullEvents.size)
        assertEquals(105.0, extBullEvents.first().levelPrice, 0.001)
    }

    @Test
    fun `xauusd contract size uses lots matching journal pnl calculation`() {
        val quotes = mapOf(
            "XAUUSD" to MarketQuote("XAUUSD", price = 2400.0, providerName = "OANDA", feedStatus = FeedStatus.LIVE)
        )
        // Balance $10,000 * 1% = $100 risk. Entry 2400.0 - SL 2390.0 = $10/oz risk -> 10 oz = 0.10 standard lots (100 oz/lot)
        val plan = TradePlan(
            symbol = "XAUUSD",
            direction = MarketBias.BULLISH,
            entryZoneLow = 2398.0,
            entryZoneHigh = 2402.0,
            entryMid = 2400.0,
            stopLoss = 2390.0,
            takeProfit = 2420.0,
            takeProfit1 = 2410.0,
            takeProfit2 = 2420.0,
            riskReward = 2.0,
            riskRewardTp1 = 1.0,
            riskRewardTp2 = 2.0,
            invalidationLevel = 2390.0,
            timeframe = "M15",
            evidence = listOf("BOS + FVG"),
            invalidationReason = "Below 2390"
        )
        val recSize = TradeLifecycleEngine.calculateRecommendedSize("XAUUSD", plan, 10_000.0, 1.0, quotes)
        assertEquals(0.10, recSize!!, 0.0001)
        assertEquals("0.10 lots", TradeLifecycleEngine.formatLotBadge("XAUUSD", plan, 10_000.0, 1.0, quotes))

        // At TP2 (2420.0, +$20/oz move), 0.10 lots * 100 oz * $20 = +$200.00 (2.0R)
        val pnl = JournalAnalytics.calculatePnl(
            direction = "LONG",
            entry = 2400.0,
            exit = 2420.0,
            size = recSize,
            contractSize = 100.0,
            quoteToUsdRate = 1.0
        )
        assertEquals(200.0, pnl!!, 0.01)
    }

    @Test
    fun `mtf engine rejects stale cetf choch older than 30 closed bars`() {
        val cfg = SmcConfig(externalLeftBars = 2, externalRightBars = 2, internalLeftBars = 1, internalRightBars = 1, minFvgPct = 0.01)
        val dtfBull = SmcEngine.analyze("BTCUSDT", "H4", buildBullishSeries(), cfg)
        val mtfBull = SmcEngine.analyze("BTCUSDT", "H1", buildBullishSeries(), cfg)
        val baseEtf = SmcEngine.analyze("BTCUSDT", "M1", buildBullishSeries(), cfg)

        // Simulate an old CHOCH that happened 45 closed candles ago with no recent confirmation
        val staleChoch = com.example.data.model.StructureEvent(
            id = "stale_choch",
            type = StructureEventType.CHOCH,
            direction = MarketBias.BULLISH,
            tier = StructureTier.INTERNAL,
            levelPrice = 105.0,
            breakPrice = 106.0,
            breakCandleIndex = 10,
            brokenSwingIndex = 6,
            timestampMs = 1_700_000_000_000L,
            timeframe = "M1",
            method = BreakMethod.CANDLE_CLOSE,
            explanation = "Stale bullish CHOCH"
        )
        val staleCtf = baseEtf.copy(
            structureEvents = listOf(staleChoch),
            lastClosedCandleIndex = 55
        )
        val res = MtfEngine.analyze(
            symbol = "BTCUSDT",
            config = MtfConfig(Timeframe.H4, Timeframe.H1, Timeframe.M1, requireEtfConfirmation = true, requirePdAlignment = false),
            dtf = dtfBull,
            mtf = mtfBull,
            etf = staleCtf
        )
        assertEquals(SetupStatus.WAITING, res.status)
        assertNull("Stale CHOCH (>30 closed bars old) must not produce an active plan", res.tradePlan)
    }

    @Test
    fun `mtf chart trade plan achieves at least requested minRiskReward for TP2`() {
        val cfg = SmcConfig(externalLeftBars = 2, externalRightBars = 2, internalLeftBars = 1, internalRightBars = 1, minFvgPct = 0.01)
        val bullSmc = SmcEngine.analyze("BTCUSDT", "H1", buildBullishSeries(), cfg)
        val plan = MtfEngine.buildChartTradePlan("BTCUSDT", bullSmc, minRiskReward = 2.5)
        assertNotNull(plan)
        assertTrue("TP2 R:R (${plan!!.riskRewardTp2}) must meet >= 2.5 requested minimum", plan.riskRewardTp2 >= 2.49)
        assertTrue("TP1 must stay below TP2", plan.takeProfit1 < plan.takeProfit2)
    }
}

