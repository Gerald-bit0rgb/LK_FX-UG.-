package com.example

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.ai.AiCircuitBreaker
import com.example.data.ai.ChartDrawingsResult
import com.example.data.ai.GeminiDirectClient
import com.example.data.ai.GeminiJobRole
import com.example.data.ai.GeminiKeyStore
import com.example.data.ai.GeminiSecretCipher
import com.example.data.ai.SecretRedactor
import com.example.data.local.PreferencesStore
import com.example.data.model.AiAnnotationStatus
import com.example.data.model.AiAnnotationType
import com.example.data.model.AiChartAnnotation
import com.example.data.model.AiDecision
import com.example.data.model.AiSignalLifecycleStatus
import com.example.data.model.Candle
import com.example.data.model.MarketBias
import com.example.data.model.MtfConfig
import com.example.data.model.Timeframe
import com.example.data.model.TimeframeRole
import com.example.ui.viewmodel.TradingViewModel
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class GeminiMultiKeyTest {

    private val baseMs = 1_768_392_000_000L // Wed 2026-01-14 12:00:00 UTC

    private class FakeReversibleCipher : GeminiSecretCipher {
        override fun encrypt(plaintext: String): Pair<String, String> {
            val reversed = plaintext.reversed()
            return "ENC:$reversed" to "IV:fake_iv_123"
        }

        override fun decrypt(ctBase64: String, ivBase64: String): String? {
            if (!ctBase64.startsWith("ENC:") || ivBase64 != "IV:fake_iv_123") return null
            return ctBase64.removePrefix("ENC:").reversed()
        }
    }

    private class FailingCipher : GeminiSecretCipher {
        override fun encrypt(plaintext: String): Pair<String, String>? = null
        override fun decrypt(ctBase64: String, ivBase64: String): String? = null
    }

    @Before
    fun setUp() {
        AiCircuitBreaker.clear()
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.getSharedPreferences(GeminiKeyStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        AiCircuitBreaker.clear()
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.getSharedPreferences(GeminiKeyStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun makeCandles(
        count: Int = 20,
        basePrice: Double = 1.1600,
        stepMs: Long = 15 * 60_000L
    ): List<Candle> {
        val start = baseMs - (count * stepMs)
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
                volume = 1200.0,
                closed = true
            )
        }
    }

    @Test
    fun `GeminiKeyStore stores only ciphertext and isolates Key 1 and Key 2`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val store = GeminiKeyStore(app, FakeReversibleCipher())
        val key1 = "AIzaSyTestChartAnalysisKey111111111"
        val key2 = "AIzaSyTestChartDrawingsKey222222222"

        assertTrue(store.save(GeminiJobRole.CHART_ANALYSIS, key1, "gemini-2.5-pro"))
        assertTrue(store.save(GeminiJobRole.CHART_DRAWINGS, key2, "gemini-2.5-flash"))

        val prefs = app.getSharedPreferences(GeminiKeyStore.PREFS_NAME, Context.MODE_PRIVATE)
        val allStored = prefs.all.values.joinToString("|")
        assertFalse("Raw Key #1 must never be stored", allStored.contains(key1))
        assertFalse("Raw Key #2 must never be stored", allStored.contains(key2))

        val loaded1 = store.load(GeminiJobRole.CHART_ANALYSIS)
        val loaded2 = store.load(GeminiJobRole.CHART_DRAWINGS)
        assertNotNull(loaded1)
        assertNotNull(loaded2)
        assertEquals(key1, loaded1?.apiKey)
        assertEquals("gemini-2.5-pro", loaded1?.modelId)
        assertEquals(key2, loaded2?.apiKey)
        assertEquals("gemini-2.5-flash", loaded2?.modelId)

        assertEquals("AIza••••1111", store.getMaskedKey(GeminiJobRole.CHART_ANALYSIS))
        assertEquals("AIza••••2222", store.getMaskedKey(GeminiJobRole.CHART_DRAWINGS))

        store.clear(GeminiJobRole.CHART_ANALYSIS)
        assertNull(store.load(GeminiJobRole.CHART_ANALYSIS))
        assertNotNull(store.load(GeminiJobRole.CHART_DRAWINGS))
    }

    @Test
    fun `GeminiKeyStore never falls back to plaintext when cipher fails`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val store = GeminiKeyStore(app, FailingCipher())
        val secret = "AIzaSySecretThatMustNeverBePlaintext999"

        assertFalse(store.save(GeminiJobRole.CHART_ANALYSIS, secret))
        assertNull(store.load(GeminiJobRole.CHART_ANALYSIS))
        val prefs = app.getSharedPreferences(GeminiKeyStore.PREFS_NAME, Context.MODE_PRIVATE)
        assertTrue(prefs.all.isEmpty())
    }

    @Test
    fun `SecretRedactor strips explicit keys, AIza tokens, query params, and header values`() {
        val raw = "Crash with explicit_secret_123 and AIzaSyAbCdEfGhIjKlMnOpQrStUvWxYz12345 " +
            "url=https://generativelanguage.googleapis.com/v1beta/models?key=superSecretParam " +
            "x-goog-api-key: anotherHeaderSecret"
        val cleaned = SecretRedactor.sanitize(raw, "explicit_secret_123")
        assertFalse(cleaned.contains("explicit_secret_123"))
        assertFalse(cleaned.contains("AIzaSyAbCdEfGhIjKlMnOpQrStUvWxYz12345"))
        assertFalse(cleaned.contains("superSecretParam"))
        assertFalse(cleaned.contains("anotherHeaderSecret"))
        assertTrue(cleaned.contains("[REDACTED]"))
        assertTrue(cleaned.contains("[REDACTED_KEY]"))
    }

    @Test
    fun `GeminiDirectClient sends API key exclusively in header and never in URL query string`() {
        val client = GeminiDirectClient()
        val secret = "AIzaSyHeaderOnlyVerificationKey12345"

        val infoReq = client.buildModelInfoRequest(secret, "gemini-2.5-flash")
        assertEquals(secret, infoReq.header("x-goog-api-key"))
        assertFalse(infoReq.url.toString().contains("key="))
        assertFalse(infoReq.url.toString().contains(secret))

        val genReq = client.buildGenerateRequest(secret, "gemini-2.5-pro", JSONObject().put("test", true))
        assertEquals(secret, genReq.header("x-goog-api-key"))
        assertFalse(genReq.url.toString().contains("key="))
        assertFalse(genReq.url.toString().contains(secret))
    }

    @Test
    fun `filterStrictlyGroundedAnnotations omits invented timestamps, invalid ranges, and incomplete zones`() {
        val candles = makeCandles(count = 10, basePrice = 1.1600)
        val c0 = candles.first()
        val c5 = candles[5]
        val c8 = candles[8]
        val midPrice = (c5.low + c5.high) / 2.0

        val annotations = listOf(
            // Valid point annotation on exact candle
            AiChartAnnotation(
                id = "ok_bos",
                symbol = "EURUSD",
                timeframeRole = TimeframeRole.ETF,
                timeframe = "H1",
                annotationType = AiAnnotationType.BOS,
                direction = MarketBias.BULLISH,
                price = midPrice,
                startTimestampMs = c5.openTimeMs,
                status = AiAnnotationStatus.ACTIVE,
                label = "BOS",
                explanation = "Confirmed break of structure"
            ),
            // Valid zone annotation within range & exact timestamps
            AiChartAnnotation(
                id = "ok_ob",
                symbol = "EURUSD",
                timeframeRole = TimeframeRole.ETF,
                timeframe = "H1",
                annotationType = AiAnnotationType.ORDER_BLOCK,
                direction = MarketBias.BULLISH,
                priceLow = c0.low + 0.0001,
                priceHigh = c0.high - 0.0001,
                startTimestampMs = c0.openTimeMs,
                endTimestampMs = c8.openTimeMs,
                status = AiAnnotationStatus.ACTIVE,
                label = "Bullish OB",
                explanation = "Discount order block"
            ),
            // Invented timestamp (not an exact candle openTimeMs) -> MUST be omitted
            AiChartAnnotation(
                id = "bad_ts",
                symbol = "EURUSD",
                timeframeRole = TimeframeRole.ETF,
                timeframe = "H1",
                annotationType = AiAnnotationType.SWING_HIGH,
                direction = MarketBias.BULLISH,
                price = midPrice,
                startTimestampMs = c5.openTimeMs + 1234L,
                status = AiAnnotationStatus.ACTIVE,
                label = "Invented TS",
                explanation = "Off-candle timestamp"
            ),
            // Out-of-range price -> MUST be omitted
            AiChartAnnotation(
                id = "bad_price",
                symbol = "EURUSD",
                timeframeRole = TimeframeRole.ETF,
                timeframe = "H1",
                annotationType = AiAnnotationType.BSL,
                direction = MarketBias.BEARISH,
                price = candles.maxOf { it.high } + 0.0500,
                startTimestampMs = c5.openTimeMs,
                status = AiAnnotationStatus.ACTIVE,
                label = "Invented Price",
                explanation = "Out-of-range price"
            ),
            // Zone missing priceHigh -> MUST be omitted
            AiChartAnnotation(
                id = "bad_zone",
                symbol = "EURUSD",
                timeframeRole = TimeframeRole.ETF,
                timeframe = "H1",
                annotationType = AiAnnotationType.FVG,
                direction = MarketBias.BULLISH,
                priceLow = c0.low,
                priceHigh = null,
                startTimestampMs = c0.openTimeMs,
                status = AiAnnotationStatus.ACTIVE,
                label = "Incomplete FVG",
                explanation = "Missing upper bound"
            ),
            // endTimestampMs before startTimestampMs -> MUST be omitted
            AiChartAnnotation(
                id = "bad_end_ts",
                symbol = "EURUSD",
                timeframeRole = TimeframeRole.ETF,
                timeframe = "H1",
                annotationType = AiAnnotationType.ORDER_BLOCK,
                direction = MarketBias.BULLISH,
                priceLow = c0.low,
                priceHigh = c0.high,
                startTimestampMs = c8.openTimeMs,
                endTimestampMs = c0.openTimeMs,
                status = AiAnnotationStatus.ACTIVE,
                label = "Inverted Span",
                explanation = "End before start"
            )
        )

        val kept = GeminiDirectClient.filterStrictlyGroundedAnnotations(annotations, candles)
        assertEquals(listOf("ok_bos", "ok_ob"), kept.map { it.id })
    }

    @Test
    fun `mergeDrawingsIntoSnapshot preserves Key 1 decision, biases, POIs and omits Entry SL TP`() {
        val client = GeminiDirectClient()
        val cfg = MtfConfig(Timeframe.H4, Timeframe.H1, Timeframe.M15, minRiskReward = 2.0)
        val dtf = makeCandles(count = 20, stepMs = 4 * 3_600_000L)
        val etf = makeCandles(count = 20, stepMs = 3_600_000L)
        val cetf = makeCandles(count = 20, stepMs = 15 * 60_000L)

        val analysisJson = """
            {
              "symbol": "EURUSD",
              "direction_timeframe": {"timeframe":"H4","bias":"BULLISH","structureSummary":"DTF HH/HL bullish","keyEvidence":["External BOS"]},
              "entry_timeframe": {"timeframe":"H1","bias":"BULLISH","structureSummary":"ETF SSL sweep into OB","keyEvidence":["Discount OB POI"]},
              "confirmation_entry_timeframe": {"timeframe":"M15","bias":"BULLISH","structureSummary":"CETF CHOCH confirmed","keyEvidence":["Bullish MSS"]},
              "decision": "BUY",
              "confidence": "High",
              "summaryExplanation": "Aligned DTF->ETF->CETF bullish setup.",
              "supportingEvidence": ["DTF bullish","ETF sweep","CETF CHOCH"],
              "conflictingEvidence": [],
              "missingConfirmations": [],
              "invalidatingConditions": ["Close below 1.1600"],
              "trade_plan": {
                "entryLow": 1.1620,
                "entryHigh": 1.1622,
                "entryMid": 1.1621,
                "stopLoss": 1.1601,
                "takeProfit1": 1.1641,
                "takeProfit2": 1.1661,
                "invalidationCondition": "Close below 1.1601"
              }
            }
        """.trimIndent()

        val key1Snap = client.parseAnalysisResponse(
            jsonText = analysisJson,
            symbol = "EURUSD",
            config = cfg,
            modelName = "gemini-2.5-pro",
            candleFingerprint = "fp_1",
            dtfCandles = dtf,
            etfCandles = etf,
            cetfCandles = cetf,
            quote = null,
            recentApprovedFingerprints = emptySet(),
            deterministicComparison = null,
            nowMs = baseMs
        )

        assertNull("Key #1 must never populate signalPlan", key1Snap.signalPlan)
        assertNull("Key #1 must never expose Entry/SL/TP via toTradePlanOrNull", key1Snap.toTradePlanOrNull())
        assertFalse(key1Snap.isApprovedAiSignal)

        val serialized = client.serializeAnalysisForDrawings(key1Snap)
        assertEquals("BUY", serialized.getString("decision"))
        assertEquals("Discount OB POI", serialized.getJSONObject("entry_timeframe").getJSONArray("keyEvidence").getString(0))
        assertFalse("Key #2 drawing input must never contain trade_plan", serialized.has("trade_plan"))

        val groundedAnn = AiChartAnnotation(
            id = "grounded_etf_1",
            symbol = "EURUSD",
            timeframeRole = TimeframeRole.ETF,
            timeframe = "H1",
            annotationType = AiAnnotationType.BOS,
            direction = MarketBias.BULLISH,
            price = etf[10].close,
            startTimestampMs = etf[10].openTimeMs,
            status = AiAnnotationStatus.ACTIVE,
            label = "BOS",
            explanation = "Grounded BOS mark"
        )
        val drawings = ChartDrawingsResult(
            dtfAnnotations = emptyList(),
            etfAnnotations = listOf(groundedAnn),
            cetfAnnotations = emptyList(),
            omittedCount = 2,
            modelName = "gemini-2.5-flash"
        )

        val merged = GeminiDirectClient.mergeDrawingsIntoSnapshot(key1Snap, drawings)
        assertEquals(key1Snap.decision, merged.decision)
        assertNull(merged.signalPlan)
        assertNull(merged.toTradePlanOrNull())
        assertEquals(key1Snap.dtf.bias, merged.dtf.bias)
        assertEquals(key1Snap.etf.bias, merged.etf.bias)
        assertEquals(key1Snap.cetf.bias, merged.cetf.bias)
        assertEquals(key1Snap.etf.keyEvidence, merged.etf.keyEvidence)
        assertEquals(key1Snap.safetyValidation, merged.safetyValidation)
        assertEquals(key1Snap.lifecycleStatus, merged.lifecycleStatus)
        assertEquals(1, merged.allAnnotations.size)
        assertEquals("grounded_etf_1", merged.allAnnotations.first().id)
        assertTrue(merged.providerLabel.contains("Key #2"))
    }

    @Test
    fun `TradingViewModel reports honest Key 1 missing error without falling back to Watchlist`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = TradingViewModel(PreferencesStore(app), app)
        try {
            vm.runOpenChartAiAnalysis("EURUSD", force = true)
            assertEquals("EURUSD", vm.state.value.openChartAiSymbol)
            assertEquals("Key #1 required", vm.state.value.openChartAiStatus)
            assertTrue(vm.state.value.aiSmcError.orEmpty().contains("More → AI Providers"))
            assertFalse(vm.state.value.autoMonitorStatus.geminiStatus.contains("Key #1"))
            assertFalse(vm.state.value.autoMonitorStatus.geminiStatus.contains("Unavailable"))
        } finally {
            vm.clearForTest()
        }
    }

    @Test
    fun `diagnostic overlays default off so charts draw nothing automatically without Key 2`() {
        val defaults = com.example.data.local.ChartOverlaySettings()
        assertFalse(defaults.showStructure)
        assertFalse(defaults.showFvg)
        assertFalse(defaults.showOrderBlocks)
        assertFalse(defaults.showRejectionBlocks)
        assertFalse(defaults.showBreakerBlocks)
        assertFalse(defaults.showLiquidity)
        assertFalse(defaults.showPremiumDiscount)
        assertFalse(defaults.showSwings)
        assertFalse(defaults.showSessionLevels)
        assertTrue(defaults.showVolume)
        assertTrue(defaults.showAiAnnotations)
    }

    @Test
    fun `AiSignalStore isolates Watchlist Scanner snapshots and fingerprints from Open Chart`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val store = com.example.data.local.AiSignalStore(app, "iso_test_user")
        val client = GeminiDirectClient()
        val cfg = MtfConfig(Timeframe.H4, Timeframe.H1, Timeframe.M15, minRiskReward = 2.0)
        val dtf = makeCandles(count = 20, stepMs = 4 * 3_600_000L)
        val etf = makeCandles(count = 20, stepMs = 3_600_000L)
        val cetf = makeCandles(count = 20, stepMs = 15 * 60_000L)

        // 1. Key #1 Open Chart snapshot starts with zero drawings (drawingsGeneratedByKey2 = false)
        val key1Json = """
            {
              "symbol": "BTCUSDT",
              "direction_timeframe": {"timeframe":"H4","bias":"BULLISH","structureSummary":"DTF HH/HL","keyEvidence":["BOS"]},
              "entry_timeframe": {"timeframe":"H1","bias":"BULLISH","structureSummary":"ETF sweep","keyEvidence":["OB"]},
              "confirmation_entry_timeframe": {"timeframe":"M15","bias":"BULLISH","structureSummary":"CETF shift","keyEvidence":["CHOCH"]},
              "decision": "BUY",
              "confidence": "High",
              "summaryExplanation": "Aligned BUY setup.",
              "supportingEvidence": ["DTF"],
              "conflictingEvidence": [],
              "missingConfirmations": [],
              "invalidatingConditions": ["SL hit"],
              "trade_plan": {"entryLow":1.1620,"entryHigh":1.1622,"entryMid":1.1621,"stopLoss":1.1601,"takeProfit1":1.1641,"takeProfit2":1.1661,"invalidationCondition":"SL"}
            }
        """.trimIndent()
        val key1Snap = client.parseAnalysisResponse(
            key1Json, "BTCUSDT", cfg, "gemini-2.5-pro", "open_fp_btc",
            dtf, etf, cetf, null, emptySet(), null, baseMs
        )
        assertFalse(key1Snap.drawingsGeneratedByKey2)
        assertTrue(key1Snap.allAnnotations.isEmpty())
        assertTrue(key1Snap.isOpenChartKey1Snapshot)

        // 2. Watchlist Scanner snapshot saved to shared history MUST NOT leak into loadLatestOpenChartBySymbol
        val watchlistSnap = key1Snap.copy(
            id = "wl_btc_1",
            providerLabel = "Google Gemini",
            dtf = key1Snap.dtf.copy(
                annotations = listOf(
                    AiChartAnnotation(
                        "wl_ann_1", "BTCUSDT", TimeframeRole.DTF, "H4",
                        AiAnnotationType.BOS, MarketBias.BULLISH,
                        price = dtf[5].close, startTimestampMs = dtf[5].openTimeMs,
                        label = "WL BOS", explanation = "Watchlist mark"
                    )
                )
            ),
            drawingsGeneratedByKey2 = false
        )
        store.saveSnapshot(watchlistSnap)
        store.setLastCandleFingerprint("BTCUSDT", "wl_fp_btc")

        assertTrue(store.loadLatestOpenChartBySymbol().isEmpty())
        assertNull(store.getLastOpenChartCandleFingerprint("BTCUSDT"))
        assertEquals("wl_fp_btc", store.getLastCandleFingerprint("BTCUSDT"))

        // 3. Merging Key #2 sets drawingsGeneratedByKey2 = true, and stripping removes annotations while preserving Key #1 plan
        val drawings = ChartDrawingsResult(
            dtfAnnotations = listOf(
                AiChartAnnotation(
                    "k2_ann_1", "BTCUSDT", TimeframeRole.DTF, "H4",
                    AiAnnotationType.ORDER_BLOCK, MarketBias.BULLISH,
                    priceLow = dtf[4].low, priceHigh = dtf[4].high,
                    startTimestampMs = dtf[4].openTimeMs, label = "Key2 OB", explanation = "OB"
                )
            ),
            etfAnnotations = emptyList(),
            cetfAnnotations = emptyList(),
            omittedCount = 0,
            modelName = "gemini-2.5-flash"
        )
        val merged = GeminiDirectClient.mergeDrawingsIntoSnapshot(key1Snap, drawings)
        assertTrue(merged.drawingsGeneratedByKey2)
        assertEquals(1, merged.allAnnotations.size)

        store.saveOpenChartSnapshot(merged)
        store.setLastOpenChartCandleFingerprint("BTCUSDT", "open_fp_btc")
        assertTrue(store.loadLatestOpenChartBySymbol()["BTCUSDT"]?.drawingsGeneratedByKey2 == true)

        store.stripOpenChartAnnotations()
        val afterStrip = store.loadLatestOpenChartBySymbol()["BTCUSDT"]
        assertNotNull(afterStrip)
        assertFalse(afterStrip!!.drawingsGeneratedByKey2)
        assertTrue(afterStrip.allAnnotations.isEmpty())
        assertEquals(AiDecision.BUY, afterStrip.decision)
        assertEquals(key1Snap.signalPlan, afterStrip.signalPlan)
    }

    @Test
    fun `toTradePlanOrNull always blocks Key 1 and Key 2 snapshots even when trade_plan JSON is present`() {
        val client = GeminiDirectClient()
        val cfg = MtfConfig(Timeframe.H4, Timeframe.H1, Timeframe.M15, minRiskReward = 2.0)
        val dtf = makeCandles(count = 20, stepMs = 4 * 3_600_000L)
        val etf = makeCandles(count = 20, stepMs = 3_600_000L)
        val cetf = makeCandles(count = 20, stepMs = 15 * 60_000L)

        val key1Json = """
            {
              "symbol": "EURUSD",
              "direction_timeframe": {"timeframe":"H4","bias":"BEARISH","structureSummary":"DTF LH/LL","keyEvidence":["BOS"]},
              "entry_timeframe": {"timeframe":"H1","bias":"BEARISH","structureSummary":"ETF BSL sweep","keyEvidence":["Supply OB"]},
              "confirmation_entry_timeframe": {"timeframe":"M15","bias":"BEARISH","structureSummary":"CETF bearish CHOCH","keyEvidence":["MSS"]},
              "decision": "SELL",
              "confidence": "High",
              "summaryExplanation": "Aligned bearish DTF->ETF->CETF.",
              "supportingEvidence": ["DTF bearish","ETF sweep","CETF CHOCH"],
              "conflictingEvidence": [],
              "missingConfirmations": [],
              "invalidatingConditions": ["Close above 1.1700"],
              "trade_plan": {
                "entryLow": 1.1680,
                "entryHigh": 1.1682,
                "entryMid": 1.1681,
                "stopLoss": 1.1701,
                "takeProfit1": 1.1661,
                "takeProfit2": 1.1641,
                "invalidationCondition": "Close above 1.1701"
              }
            }
        """.trimIndent()
        val key1Snap = client.parseAnalysisResponse(
            key1Json, "EURUSD", cfg, "gemini-2.5-pro", "fp_sell",
            dtf, etf, cetf, null, emptySet(), null, baseMs
        )
        assertNull(key1Snap.signalPlan)
        assertNull(key1Snap.toTradePlanOrNull())
        assertFalse(key1Snap.isApprovedAiSignal)

        val merged = GeminiDirectClient.mergeDrawingsIntoSnapshot(
            key1Snap,
            ChartDrawingsResult(emptyList(), emptyList(), emptyList(), omittedCount = 0, modelName = "gemini-2.5-flash")
        )
        assertNull(merged.signalPlan)
        assertNull(merged.toTradePlanOrNull())
        assertFalse(merged.isApprovedAiSignal)

        // Even if a legacy Key #1 snapshot had signalPlan attached manually, toTradePlanOrNull and store decode must block it
        val legacyPlan = com.example.data.model.AiSignalPlan(
            symbol = "EURUSD",
            direction = AiDecision.SELL,
            entryLow = 1.1680,
            entryHigh = 1.1682,
            entryMid = 1.1681,
            stopLoss = 1.1701,
            takeProfit1 = 1.1661,
            takeProfit2 = 1.1641,
            calculatedRrTp1 = 1.0,
            calculatedRrTp2 = 2.0,
            invalidationCondition = "Close above 1.1701",
            supportingEvidence = listOf("DTF bearish"),
            conflictingEvidence = emptyList(),
            missingConfirmations = emptyList(),
            confidence = "High",
            explanation = "Legacy Key 1 fixture"
        )
        val forcedKey1WithPlan = key1Snap.copy(
            signalPlan = legacyPlan,
            safetyValidation = key1Snap.safetyValidation.copy(approved = true)
        )
        assertNull(forcedKey1WithPlan.toTradePlanOrNull())
        assertFalse(forcedKey1WithPlan.isApprovedAiSignal)

        val app = ApplicationProvider.getApplicationContext<Application>()
        val store = com.example.data.local.AiSignalStore(app, "legacy_strip_user")
        store.saveOpenChartSnapshot(forcedKey1WithPlan)
        val reloaded = store.loadLatestOpenChartBySymbol()["EURUSD"]
        assertNotNull(reloaded)
        assertNull(reloaded?.signalPlan)
        assertNull(reloaded?.toTradePlanOrNull())
    }
}
