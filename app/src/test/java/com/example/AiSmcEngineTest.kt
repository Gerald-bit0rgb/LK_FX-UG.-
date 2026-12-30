package com.example

import com.example.data.ai.GeminiSmcEngine
import com.example.data.local.ChartOverlaySettings
import com.example.data.model.AiAnnotationStatus
import com.example.data.model.AiAnnotationType
import com.example.data.model.AiChartAnnotation
import com.example.data.model.AiDecision
import com.example.data.model.AiSignalLifecycleStatus
import com.example.data.model.Candle
import com.example.data.model.FeedStatus
import com.example.data.model.MarketBias
import com.example.data.model.MarketQuote
import com.example.data.model.MtfConfig
import com.example.data.model.Timeframe
import com.example.data.model.TimeframeRole
import com.example.domain.engine.AiSafetyValidator
import com.example.ui.components.filterAiAnnotations
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AiSmcEngineTest {

    // Wednesday 2026-01-14 12:00:00 UTC (FX market open)
    private val openWeekdayMs = 1_768_392_000_000L
    // Saturday 2026-01-17 12:00:00 UTC (FX weekend closed)
    private val weekendSaturdayMs = 1_768_651_200_000L

    private val defaultCfg = MtfConfig(
        directionTf = Timeframe.H4,
        middleTf = Timeframe.H1,
        entryTf = Timeframe.M15,
        minRiskReward = 2.0
    )

    private fun makeCandles(
        count: Int = 20,
        basePrice: Double = 1.1000,
        stepMs: Long = 15 * 60_000L,
        endTimeMs: Long = openWeekdayMs - 60_000L
    ): List<Candle> {
        val start = endTimeMs - (count * stepMs)
        return (0 until count).map { i ->
            val o = basePrice + i * 0.0002
            val c = o + 0.0001
            val h = maxOf(o, c) + 0.0005
            val l = minOf(o, c) - 0.0005
            Candle(
                openTimeMs = start + i * stepMs,
                closeTimeMs = start + (i + 1) * stepMs - 1L,
                open = o,
                high = h,
                low = l,
                close = c,
                volume = 1000.0,
                closed = true
            )
        }
    }

    private fun makeSampleJson(
        decision: String = "BUY",
        dtfBias: String = "BULLISH",
        etfBias: String = "BULLISH",
        cetfBias: String = "BULLISH",
        entryMid: Double = 1.1010,
        sl: Double = 1.0990,
        tp1: Double = 1.1035,
        tp2: Double = 1.1060,
        startTs: Long
    ): String = """
        {
          "symbol": "EURUSD",
          "direction_timeframe": {
            "timeframe": "H4",
            "bias": "$dtfBias",
            "structureSummary": "Bullish HH/HL sequence above equilibrium.",
            "keyEvidence": ["HH confirmed", "Bullish BOS"],
            "annotations": [
              {
                "annotationType": "BOS",
                "direction": "BULLISH",
                "price": 1.1020,
                "startTimestampMs": $startTs,
                "status": "ACTIVE",
                "label": "BOS",
                "explanation": "DTF bullish break of structure",
                "confidence": "High"
              },
              {
                "annotationType": "PREMIUM_ZONE",
                "direction": "BEARISH",
                "priceLow": 1.1025,
                "priceHigh": 1.1050,
                "startTimestampMs": $startTs,
                "status": "ACTIVE",
                "label": "Premium",
                "explanation": "Upper half of DTF range",
                "confidence": "High"
              }
            ]
          },
          "entry_timeframe": {
            "timeframe": "H1",
            "bias": "$etfBias",
            "structureSummary": "ETF bullish order block resting in discount.",
            "keyEvidence": ["Bullish OB intact"],
            "annotations": [
              {
                "annotationType": "ORDER_BLOCK",
                "direction": "BULLISH",
                "priceLow": 1.1000,
                "priceHigh": 1.1015,
                "startTimestampMs": $startTs,
                "status": "ACTIVE",
                "label": "Bull OB",
                "explanation": "ETF unmitigated demand OB",
                "confidence": "High"
              }
            ]
          },
          "confirmation_entry_timeframe": {
            "timeframe": "M15",
            "bias": "$cetfBias",
            "structureSummary": "CETF CHOCH confirmed post sweep.",
            "keyEvidence": ["SSL swept", "CHOCH closed"],
            "annotations": [
              {
                "annotationType": "CHOCH",
                "direction": "BULLISH",
                "price": 1.1012,
                "startTimestampMs": $startTs,
                "status": "ACTIVE",
                "label": "CHOCH",
                "explanation": "CETF bullish confirmation shift",
                "confidence": "High"
              }
            ]
          },
          "decision": "$decision",
          "confidence": "High",
          "summaryExplanation": "All three timeframes aligned bullish.",
          "supportingEvidence": ["DTF bullish BOS", "ETF OB in discount", "CETF CHOCH"],
          "conflictingEvidence": [],
          "missingConfirmations": [],
          "invalidatingConditions": ["Close below 1.0990"],
          "trade_plan": {
            "entryLow": ${entryMid - 0.0002},
            "entryHigh": ${entryMid + 0.0002},
            "entryMid": $entryMid,
            "stopLoss": $sl,
            "takeProfit1": $tp1,
            "takeProfit2": $tp2,
            "invalidationCondition": "Close below 1.0990"
          }
        }
    """.trimIndent()

    @Test
    fun `parseAndValidateResponse rejects signal when closed structural history is insufficient`() {
        val dtf = makeCandles(stepMs = 4 * 3_600_000L)
        val etf = makeCandles(stepMs = 3_600_000L)
        val cetf = makeCandles(stepMs = 15 * 60_000L)
        val json = makeSampleJson(startTs = cetf[10].openTimeMs)
        val engine = GeminiSmcEngine()
        val snap = engine.parseAndValidateResponse(
            jsonText = json,
            symbol = "EURUSD",
            config = defaultCfg,
            modelName = "gemini-4-hydrogen",
            candleFingerprint = "fp1",
            dtfCandles = dtf,
            etfCandles = etf,
            cetfCandles = cetf,
            quote = MarketQuote("EURUSD", price = 1.1010, bid = 1.1009, ask = 1.1011, spread = 0.0002, providerName = "Test", feedStatus = FeedStatus.LIVE, updatedAtMs = openWeekdayMs),
            recentApprovedFingerprints = emptySet(),
            deterministicComparison = null,
            nowMs = openWeekdayMs
        )
        assertFalse("Insufficient independent structure must block approval: ${snap.safetyValidation.rejectionReasons}", snap.isApprovedAiSignal)
        assertTrue(snap.safetyValidation.rejectionReasons.any { it.contains("Candle Integrity") || it.contains("SMC ETF/CETF Alignment") })
        assertEquals(AiDecision.BUY, snap.decision)
        assertEquals(4, snap.allAnnotations.size)
        assertEquals(TimeframeRole.DTF, snap.dtf.role)
        assertEquals(TimeframeRole.ETF, snap.etf.role)
        assertEquals(TimeframeRole.CETF, snap.cetf.role)
        assertEquals(AiSignalLifecycleStatus.REJECTED, snap.lifecycleStatus)
        assertNotNull(snap.signalPlan)
        assertEquals(2.5, snap.signalPlan!!.calculatedRrTp2, 0.05)
    }

    @Test
    fun `validator rejects unconfirmed structure and invalid SELL BUY level ordering`() {
        val dtf = makeCandles(stepMs = 4 * 3_600_000L)
        val etf = makeCandles(stepMs = 3_600_000L)
        val cetf = makeCandles(stepMs = 15 * 60_000L)

        val validSell = AiSafetyValidator.validate(
            symbol = "EURUSD",
            config = defaultCfg,
            dtfCandles = dtf,
            etfCandles = etf,
            cetfCandles = cetf,
            decision = AiDecision.SELL,
            dtfBias = MarketBias.BEARISH,
            etfBias = MarketBias.BEARISH,
            cetfBias = MarketBias.BEARISH,
            entryLow = 1.1020,
            entryHigh = 1.1024,
            entryMid = 1.1022,
            stopLoss = 1.1042,
            takeProfit1 = 1.0992,
            takeProfit2 = 1.0972,
            annotations = emptyList(),
            quote = MarketQuote("EURUSD", price = 1.1022, bid = 1.1021, ask = 1.1023, spread = 0.0002, providerName = "Test", feedStatus = FeedStatus.LIVE, updatedAtMs = openWeekdayMs),
            isAiGenerated = true,
            minRiskReward = 2.0,
            nowMs = openWeekdayMs
        )
        assertFalse("20-bar synthetic history must not bypass the independent MTF structure gate", validSell.approved)
        assertTrue(validSell.rejectionReasons.any { it.contains("SMC ETF/CETF Alignment") })

        val badOrdering = AiSafetyValidator.validate(
            symbol = "EURUSD",
            config = defaultCfg,
            dtfCandles = dtf,
            etfCandles = etf,
            cetfCandles = cetf,
            decision = AiDecision.BUY,
            dtfBias = MarketBias.BULLISH,
            etfBias = MarketBias.BULLISH,
            cetfBias = MarketBias.BULLISH,
            entryLow = 1.1010,
            entryHigh = 1.1012,
            entryMid = 1.1011,
            stopLoss = 1.1025, // Invalid: SL above BUY entry
            takeProfit1 = 1.1030,
            takeProfit2 = 1.1050,
            annotations = emptyList(),
            quote = null,
            isAiGenerated = true,
            minRiskReward = 2.0,
            nowMs = openWeekdayMs
        )
        assertFalse(badOrdering.approved)
        assertTrue(badOrdering.rejectionReasons.any { it.contains("Ordering") })
    }

    @Test
    fun `validator rejects low RR, wide spread, weekend FX, stale data, duplicates, non-AI, and TF conflict`() {
        val dtf = makeCandles(stepMs = 4 * 3_600_000L)
        val etf = makeCandles(stepMs = 3_600_000L)
        val cetf = makeCandles(stepMs = 15 * 60_000L)

        // Low R:R
        val lowRr = AiSafetyValidator.validate(
            "EURUSD", defaultCfg, dtf, etf, cetf, AiDecision.BUY,
            MarketBias.BULLISH, MarketBias.BULLISH, MarketBias.BULLISH,
            1.1010, 1.1012, 1.1011, 1.0991, 1.1021, 1.1031,
            emptyList(), null, true, 2.0, openWeekdayMs
        )
        assertFalse(lowRr.approved)
        assertTrue(lowRr.rejectionReasons.any { it.contains("R:R") })

        // Wide spread (>25% of 0.0020 risk = 0.0005)
        val wideSpread = AiSafetyValidator.validate(
            "EURUSD", defaultCfg, dtf, etf, cetf, AiDecision.BUY,
            MarketBias.BULLISH, MarketBias.BULLISH, MarketBias.BULLISH,
            1.1010, 1.1012, 1.1011, 1.0991, 1.1035, 1.1060,
            emptyList(), MarketQuote("EURUSD", price = 1.1011, bid = 1.1006, ask = 1.1016, spread = 0.0010, providerName = "Test", feedStatus = FeedStatus.LIVE, updatedAtMs = openWeekdayMs),
            true, 2.0, openWeekdayMs
        )
        assertFalse(wideSpread.approved)
        assertTrue(wideSpread.rejectionReasons.any { it.contains("Spread") })

        // FX weekend closed
        val weekend = AiSafetyValidator.validate(
            "EURUSD", defaultCfg, dtf, etf, cetf, AiDecision.BUY,
            MarketBias.BULLISH, MarketBias.BULLISH, MarketBias.BULLISH,
            1.1010, 1.1012, 1.1011, 1.0991, 1.1035, 1.1060,
            emptyList(), null, true, 2.0, weekendSaturdayMs
        )
        assertFalse(weekend.approved)
        assertTrue(weekend.rejectionReasons.any { it.contains("Market Availability") })

        // Stale CETF candles (3 hours old vs 60m max for M15)
        val staleCetf = makeCandles(stepMs = 15 * 60_000L, endTimeMs = openWeekdayMs - 3 * 3_600_000L)
        val stale = AiSafetyValidator.validate(
            "EURUSD", defaultCfg, dtf, etf, staleCetf, AiDecision.BUY,
            MarketBias.BULLISH, MarketBias.BULLISH, MarketBias.BULLISH,
            1.1010, 1.1012, 1.1011, 1.0991, 1.1035, 1.1060,
            emptyList(), null, true, 2.0, openWeekdayMs
        )
        assertFalse(stale.approved)
        assertTrue(stale.rejectionReasons.any { it.contains("Freshness") })

        // Duplicate fingerprint
        val fp = AiSafetyValidator.buildSignalFingerprint("EURUSD", AiDecision.BUY, 1.1011, 1.0991, 1.1035)
        val dup = AiSafetyValidator.validate(
            "EURUSD", defaultCfg, dtf, etf, cetf, AiDecision.BUY,
            MarketBias.BULLISH, MarketBias.BULLISH, MarketBias.BULLISH,
            1.1010, 1.1012, 1.1011, 1.0991, 1.1035, 1.1060,
            emptyList(), null, true, 2.0, openWeekdayMs,
            recentApprovedFingerprints = setOf(fp), candidateFingerprint = fp
        )
        assertFalse(dup.approved)
        assertTrue(dup.rejectionReasons.any { it.contains("Duplicate") })

        // Non-AI response rejected
        val nonAi = AiSafetyValidator.validate(
            "EURUSD", defaultCfg, dtf, etf, cetf, AiDecision.BUY,
            MarketBias.BULLISH, MarketBias.BULLISH, MarketBias.BULLISH,
            1.1010, 1.1012, 1.1011, 1.0991, 1.1035, 1.1060,
            emptyList(), null, false, 2.0, openWeekdayMs
        )
        assertFalse(nonAi.approved)
        assertTrue(nonAi.rejectionReasons.any { it.contains("AI Response Integrity") })

        // 3-TF conflict rejected
        val conflict = AiSafetyValidator.validate(
            "EURUSD", defaultCfg, dtf, etf, cetf, AiDecision.BUY,
            MarketBias.BEARISH, MarketBias.BULLISH, MarketBias.BULLISH,
            1.1010, 1.1012, 1.1011, 1.0991, 1.1035, 1.1060,
            emptyList(), null, true, 2.0, openWeekdayMs
        )
        assertFalse(conflict.approved)
        assertTrue(conflict.rejectionReasons.any { it.contains("3-TF Alignment") })
    }

    @Test
    fun `filterAiAnnotations toggles DTF ETF CETF and categories independently`() {
        val anns = listOf(
            AiChartAnnotation("1", "EURUSD", TimeframeRole.DTF, "H4", AiAnnotationType.BOS, MarketBias.BULLISH, price = 1.10, startTimestampMs = 1L, label = "BOS", explanation = ""),
            AiChartAnnotation("2", "EURUSD", TimeframeRole.ETF, "H1", AiAnnotationType.ORDER_BLOCK, MarketBias.BULLISH, priceLow = 1.09, priceHigh = 1.10, startTimestampMs = 1L, label = "OB", explanation = ""),
            AiChartAnnotation("3", "EURUSD", TimeframeRole.CETF, "M15", AiAnnotationType.FVG, MarketBias.BULLISH, priceLow = 1.095, priceHigh = 1.098, startTimestampMs = 1L, label = "FVG", explanation = "")
        )
        assertEquals(0, filterAiAnnotations(anns, ChartOverlaySettings(showAiAnnotations = false)).size)
        assertEquals(1, filterAiAnnotations(anns, ChartOverlaySettings(showAiAnnotations = true, showAiDtf = true, showAiEtf = false, showAiCetf = false, showAiBosChoch = true)).size)
        assertEquals(2, filterAiAnnotations(anns, ChartOverlaySettings(showAiAnnotations = true, showAiDtf = true, showAiEtf = true, showAiCetf = true, showAiBosChoch = true, showAiFvgs = true, showAiOrderBlocks = false)).size)
        assertEquals(2, filterAiAnnotations(anns, ChartOverlaySettings(showAiAnnotations = true, showAiDtf = true, showAiEtf = true, showAiCetf = true, showAiBosChoch = true, showAiOrderBlocks = true, showAiFvgs = false)).size)
        assertEquals(2, filterAiAnnotations(anns, ChartOverlaySettings(showAiAnnotations = true, showAiDtf = true, showAiEtf = true, showAiCetf = true, showAiOrderBlocks = true, showAiFvgs = true, showAiBosChoch = false)).size)
    }

    @Test
    fun `lifecycle transitions progress accurately across BUY trade states`() {
        val dtf = makeCandles(stepMs = 4 * 3_600_000L)
        val etf = makeCandles(stepMs = 3_600_000L)
        val cetf = makeCandles(stepMs = 15 * 60_000L)
        val engine = GeminiSmcEngine()
        var snap = engine.parseAndValidateResponse(
            makeSampleJson(startTs = cetf[10].openTimeMs),
            "EURUSD", defaultCfg, "gemini-4-hydrogen", "fp1",
            dtf, etf, cetf, null, emptySet(), null, openWeekdayMs
        ).let { parsed ->
            // This test isolates lifecycle transitions from the separate safety-approval tests.
            parsed.copy(
                safetyValidation = com.example.data.model.SafetyValidationResult(
                    approved = true,
                    checks = emptyList(),
                    rejectionReasons = emptyList()
                ),
                lifecycleStatus = AiSignalLifecycleStatus.WAITING_FOR_ENTRY
            )
        }

        assertEquals(AiSignalLifecycleStatus.ENTRY_REACHED, AiSafetyValidator.evaluateLifecycleTransition(snap, 1.1010, openWeekdayMs + 60_000L))
        assertEquals(AiSignalLifecycleStatus.EXPIRED, AiSafetyValidator.evaluateLifecycleTransition(snap, 1.1050, snap.expiresAtMs + 1L))

        snap = snap.copy(lifecycleStatus = AiSignalLifecycleStatus.ENTRY_REACHED)
        assertEquals(AiSignalLifecycleStatus.TP1_REACHED, AiSafetyValidator.evaluateLifecycleTransition(snap, 1.1036, openWeekdayMs + 60_000L))
        assertEquals(AiSignalLifecycleStatus.SL_REACHED, AiSafetyValidator.evaluateLifecycleTransition(snap, 1.0989, openWeekdayMs + 60_000L))

        snap = snap.copy(lifecycleStatus = AiSignalLifecycleStatus.TP1_REACHED)
        assertEquals(AiSignalLifecycleStatus.BREAKEVEN, AiSafetyValidator.evaluateLifecycleTransition(snap, 1.1010, openWeekdayMs + 60_000L))
        assertEquals(AiSignalLifecycleStatus.TP2_REACHED, AiSafetyValidator.evaluateLifecycleTransition(snap, 1.1061, openWeekdayMs + 60_000L))
    }

    @Test
    fun `refreshAnnotationStatus updates OB mitigation invalidation and BSL broken`() {
        val ob = AiChartAnnotation(
            "ob1", "EURUSD", TimeframeRole.ETF, "H1",
            AiAnnotationType.ORDER_BLOCK, MarketBias.BULLISH,
            priceLow = 1.1000, priceHigh = 1.1015, startTimestampMs = 1L,
            status = AiAnnotationStatus.ACTIVE, label = "Bull OB", explanation = ""
        )
        assertEquals(AiAnnotationStatus.MITIGATED, AiSafetyValidator.refreshAnnotationStatus(ob, 1.1018, 1.1025, 1.1010).status)
        assertEquals(AiAnnotationStatus.INVALIDATED, AiSafetyValidator.refreshAnnotationStatus(ob, 1.0990, 1.1012, 1.0988).status)

        val bsl = AiChartAnnotation(
            "bsl1", "EURUSD", TimeframeRole.DTF, "H4",
            AiAnnotationType.BSL, MarketBias.BEARISH,
            price = 1.1050, startTimestampMs = 1L,
            status = AiAnnotationStatus.ACTIVE, label = "BSL", explanation = ""
        )
        assertEquals(AiAnnotationStatus.BROKEN, AiSafetyValidator.refreshAnnotationStatus(bsl, 1.1052, 1.1058, 1.1040).status)
    }

    @Test
    fun `buildCandleCloseFingerprint stays stable on same close and changes when new bar closes`() {
        val dtf = makeCandles(stepMs = 4 * 3_600_000L)
        val etf = makeCandles(stepMs = 3_600_000L)
        val cetf1 = makeCandles(stepMs = 15 * 60_000L)
        val cetf2 = cetf1 + Candle(
            openTimeMs = cetf1.last().openTimeMs + 15 * 60_000L,
            closeTimeMs = cetf1.last().closeTimeMs + 15 * 60_000L,
            open = 1.1040, high = 1.1050, low = 1.1035, close = 1.1045, volume = 500.0, closed = true
        )
        val fp1 = GeminiSmcEngine.buildCandleCloseFingerprint("EURUSD", defaultCfg, dtf, etf, cetf1)
        val fp1Again = GeminiSmcEngine.buildCandleCloseFingerprint("EURUSD", defaultCfg, dtf, etf, cetf1)
        val fp2 = GeminiSmcEngine.buildCandleCloseFingerprint("EURUSD", defaultCfg, dtf, etf, cetf2)

        assertEquals(fp1, fp1Again)
        assertNotEquals(fp1, fp2)
    }

    /**
     * Generates a realistic multi-swing wave series where SmcEngine confirms genuine HH/HL (bullish)
     * or LH/LL (bearish) external structure and BOS breaks on closed candles.
     */
    private fun makeStructuredWaveCandles(
        stepMs: Long,
        bullish: Boolean,
        basePrice: Double = 50_000.0,
        endTimeMs: Long = openWeekdayMs - 60_000L
    ): List<Candle> {
        val count = 84
        val start = endTimeMs - (count * stepMs)
        // Repeat a 14-bar impulse-pullback cycle 6 times so 5-left/5-right external pivots & BOS form cleanly
        val upWave = listOf(0.0, 220.0, 480.0, 760.0, 1050.0, 1300.0, 1080.0, 860.0, 680.0, 790.0, 960.0, 1180.0, 1420.0, 1650.0)
        val stepShift = 950.0
        return (0 until count).map { idx ->
            val cycle = idx / upWave.size
            val inCycle = idx % upWave.size
            val rawOffset = cycle * stepShift + upWave[inCycle]
            val mid = if (bullish) basePrice + rawOffset else basePrice + 8_000.0 - rawOffset
            val prevMid = if (idx == 0) mid else {
                val pCycle = (idx - 1) / upWave.size
                val pIn = (idx - 1) % upWave.size
                val pRaw = pCycle * stepShift + upWave[pIn]
                if (bullish) basePrice + pRaw else basePrice + 8_000.0 - pRaw
            }
            val o = prevMid
            val c = mid
            val h = maxOf(o, c) + 95.0
            val l = minOf(o, c) - 95.0
            Candle(
                openTimeMs = start + idx * stepMs,
                closeTimeMs = start + (idx + 1) * stepMs - 1L,
                open = o,
                high = h,
                low = l,
                close = c,
                volume = 2500.0,
                closed = true
            )
        }
    }

    @Test
    fun `validator blocks counter-trend BUY when DTF closed candles are BEARISH even if AI claims BULLISH`() {
        val bearDtf = makeStructuredWaveCandles(stepMs = 4 * 3_600_000L, bullish = false)
        val bearEtf = makeStructuredWaveCandles(stepMs = 15 * 60_000L, bullish = false)
        val bullCetf = makeStructuredWaveCandles(stepMs = 60_000L, bullish = true)
        val dtfSmc = com.example.domain.engine.SmcEngine.analyze("BTCUSDT", "H4", bearDtf, nowMs = openWeekdayMs)
        assertEquals("Precondition: fixture DTF must be BEARISH", MarketBias.BEARISH, dtfSmc.bias)

        val currentPrice = bullCetf.last().close
        val json = makeSampleJson(
            decision = "BUY",
            dtfBias = "BULLISH",
            etfBias = "BULLISH",
            cetfBias = "BULLISH",
            entryMid = currentPrice,
            sl = currentPrice - 400.0,
            tp1 = currentPrice + 600.0,
            tp2 = currentPrice + 1000.0,
            startTs = bullCetf[40].openTimeMs
        ).replace("\"EURUSD\"", "\"BTCUSDT\"")

        val cfg = MtfConfig(Timeframe.H4, Timeframe.M15, Timeframe.M1, minRiskReward = 2.0)
        val snap = GeminiSmcEngine().parseAndValidateResponse(
            jsonText = json,
            symbol = "BTCUSDT",
            config = cfg,
            modelName = "gemini-4-hydrogen",
            candleFingerprint = "fp_btc_counter",
            dtfCandles = bearDtf,
            etfCandles = bearEtf,
            cetfCandles = bullCetf,
            quote = MarketQuote("BTCUSDT", price = currentPrice, bid = currentPrice - 1.0, ask = currentPrice + 1.0, spread = 2.0, providerName = "Test", feedStatus = FeedStatus.LIVE, updatedAtMs = openWeekdayMs),
            recentApprovedFingerprints = emptySet(),
            deterministicComparison = null,
            nowMs = openWeekdayMs
        )

        assertFalse("Counter-trend BUY against BEARISH DTF MUST NOT be approved", snap.isApprovedAiSignal)
        assertEquals(AiSignalLifecycleStatus.REJECTED, snap.lifecycleStatus)
        assertTrue(
            "Expected DTF structure block reason, got: ${snap.safetyValidation.rejectionReasons}",
            snap.safetyValidation.rejectionReasons.any { it.contains("SMC DTF Structure") && it.contains("Bearish") }
        )
    }

    @Test
    fun `validator enforces CETF alignment and P-D discipline on structured 3-TF histories`() {
        val bullDtf = makeStructuredWaveCandles(stepMs = 4 * 3_600_000L, bullish = true)
        val bullEtf = makeStructuredWaveCandles(stepMs = 15 * 60_000L, bullish = true)
        val bearCetf = makeStructuredWaveCandles(stepMs = 60_000L, bullish = false)
        val bullDtfSmc = com.example.domain.engine.SmcEngine.analyze("BTCUSDT", "H4", bullDtf, nowMs = openWeekdayMs)
        assertEquals("Precondition: fixture DTF must be BULLISH", MarketBias.BULLISH, bullDtfSmc.bias)

        val pd = bullDtfSmc.premiumDiscount!!
        val discountEntry = (pd.swingLow + pd.equilibrium) / 2.0
        val cfg = MtfConfig(Timeframe.H4, Timeframe.M15, Timeframe.M1, minRiskReward = 2.0)

        // Opposite CETF (BEARISH) against BULLISH DTF must be rejected
        val conflictingCetf = AiSafetyValidator.validate(
            symbol = "BTCUSDT",
            config = cfg,
            dtfCandles = bullDtf,
            etfCandles = bullEtf,
            cetfCandles = bearCetf,
            decision = AiDecision.BUY,
            dtfBias = MarketBias.BULLISH,
            etfBias = MarketBias.BULLISH,
            cetfBias = MarketBias.BULLISH,
            entryLow = discountEntry - 20.0,
            entryHigh = discountEntry + 20.0,
            entryMid = discountEntry,
            stopLoss = discountEntry - 300.0,
            takeProfit1 = discountEntry + 450.0,
            takeProfit2 = discountEntry + 750.0,
            annotations = emptyList(),
            quote = MarketQuote("BTCUSDT", price = discountEntry, bid = discountEntry - 1.0, ask = discountEntry + 1.0, spread = 2.0, providerName = "Test", feedStatus = FeedStatus.LIVE, updatedAtMs = openWeekdayMs),
            isAiGenerated = true,
            minRiskReward = 2.0,
            nowMs = openWeekdayMs
        )
        assertFalse(conflictingCetf.approved)
        assertTrue(
            "Expected CETF alignment rejection, got: ${conflictingCetf.rejectionReasons}",
            conflictingCetf.rejectionReasons.any { it.contains("SMC ETF/CETF Alignment") }
        )

        // Aligned BULLISH DTF + BULLISH ETF + BULLISH CETF with Discount entry is approved
        val bullCetf = makeStructuredWaveCandles(stepMs = 60_000L, bullish = true)
        val alignedBuy = AiSafetyValidator.validate(
            symbol = "BTCUSDT",
            config = cfg,
            dtfCandles = bullDtf,
            etfCandles = bullEtf,
            cetfCandles = bullCetf,
            decision = AiDecision.BUY,
            dtfBias = MarketBias.BULLISH,
            etfBias = MarketBias.BULLISH,
            cetfBias = MarketBias.BULLISH,
            entryLow = discountEntry - 20.0,
            entryHigh = discountEntry + 20.0,
            entryMid = discountEntry,
            stopLoss = discountEntry - 300.0,
            takeProfit1 = discountEntry + 450.0,
            takeProfit2 = discountEntry + 750.0,
            annotations = emptyList(),
            quote = MarketQuote("BTCUSDT", price = discountEntry, bid = discountEntry - 1.0, ask = discountEntry + 1.0, spread = 2.0, providerName = "Test", feedStatus = FeedStatus.LIVE, updatedAtMs = openWeekdayMs),
            isAiGenerated = true,
            minRiskReward = 2.0,
            nowMs = openWeekdayMs
        )
        assertTrue(
            "Expected aligned BUY in Discount to be approved, got: ${alignedBuy.rejectionReasons}",
            alignedBuy.approved
        )
    }
}
