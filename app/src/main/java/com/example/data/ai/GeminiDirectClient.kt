package com.example.data.ai

import com.example.core.FormatUtils
import com.example.data.model.AiAnnotationStatus
import com.example.data.model.AiAnnotationType
import com.example.data.model.AiChartAnnotation
import com.example.data.model.AiDecision
import com.example.data.model.AiSignalLifecycleStatus
import com.example.data.model.AiSignalPlan
import com.example.data.model.AiSmcAnalysisSnapshot
import com.example.data.model.AiTimeframeAnalysis
import com.example.data.model.Candle
import com.example.data.model.EngineComparison
import com.example.data.model.MarketBias
import com.example.data.model.MarketQuote
import com.example.data.model.MtfAnalysisResult
import com.example.data.model.MtfConfig
import com.example.data.model.TimeframeRole
import com.example.data.network.EconomicEvent
import com.example.domain.engine.AiSafetyValidator
import com.example.domain.engine.MtfEngine
import com.example.domain.engine.SessionEngine
import com.example.domain.engine.SmcEngine
import com.example.domain.engine.TradeLifecycleEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

private const val GEMINI_API_BASE = "https://generativelanguage.googleapis.com/v1beta/models"
private const val CANDLES_PER_TF_DTF = 80
private const val CANDLES_PER_TF_LOWER = 60
private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

private const val OPEN_CHART_ANALYSIS_SYSTEM_INSTRUCTION = """
You are the OPEN CHART Smart Money Concepts (SMC) & ICT analytical engine inside LK_FX.
Analyze the supplied closed OHLC candle histories for EXACTLY THREE TIMEFRAMES:
1. DTF (Direction Timeframe): Overall bias using confirmed HH/HL/LH/LL, BOS, CHOCH, BSL/SSL liquidity, dealing range, Premium/Discount, Equilibrium (50%).
2. ETF (Entry Timeframe): Setup, liquidity pools, sweeps, BOS/CHOCH, Bullish/Bearish OBs, Bullish/Bearish FVGs, Premium/Discount, relationship to DTF.
3. CETF (Confirmation Entry Timeframe): Structural confirmation readiness via CHOCH/MSS/BOS, sweeps, OBs/FVGs, POIs, and invalidation.

RULES (STRICT SMC STRUCTURE ONLY — NO ENTRY / SL / TP):
- NEVER generate, suggest, or output Entry, Stop Loss (SL), Take Profit (TP1/TP2), or a trade_plan. Entry/SL/TP trade signals belong exclusively to Watchlist AI on confirmed setups.
- NEVER introduce a fourth, middle, or dealer timeframe.
- Use confirmed market structure (closed candles), NOT the latest candle color.
- BUY readiness requires DTF=BULLISH (HH/HL), ETF=BULLISH, CETF=BULLISH CHOCH/MSS/BOS. SELL readiness requires DTF=BEARISH (LH/LL), ETF=BEARISH, CETF=BEARISH CHOCH/MSS/BOS.
- A DTF Discount zone or CETF counter-trend bounce does NOT flip a BEARISH DTF into BUY! A DTF Premium zone or CETF pullback does NOT flip a BULLISH DTF into SELL!
- When timeframes conflict or confirmation is missing, return WAIT or NO_TRADE.
- Return ONLY valid JSON matching the requested schema. Do NOT generate chart drawing arrays or Entry/SL/TP fields in this call.
"""

private const val CHART_DRAWINGS_SYSTEM_INSTRUCTION = """
You are the CHART DRAWINGS & ANNOTATIONS engine inside LK_FX.
You receive:
1. The COMPLETE structured JSON output from the Open Chart Analysis engine (decision, DTF/ETF/CETF biases, summaries, POIs, evidence, invalidations).
2. The exact closed OHLC candle histories for DTF, ETF, and CETF.

CRITICAL RULES:
- NEVER generate or draw Entry, Stop Loss (SL), or Take Profit (TP1/TP2) levels on the chart.
- PRESERVE the original decision, direction, POIs, and biases verbatim. NEVER invent a different direction, modify POIs, or contradict the analysis.
- Map each SMC annotation (HH, HL, LH, LL, SWING_HIGH, SWING_LOW, BOS, CHOCH, MSS, BSL, SSL, EQH, EQL, LIQUIDITY_POOL, LIQUIDITY_SWEEP, ORDER_BLOCK, FVG, PREMIUM_ZONE, DISCOUNT_ZONE, EQUILIBRIUM) STRICTLY onto REAL candle coordinates supplied below.
- Every startTimestampMs (and optional endTimestampMs) MUST exactly match an openTimeMs from THAT timeframe's candle list.
- Every price, priceLow, and priceHigh MUST lie strictly within that timeframe's supplied candle [minLow, maxHigh] range.
- If you cannot confidently map an annotation to real candle coordinates, OMIT IT. Never invent coordinates.
- Return ONLY valid JSON matching the drawings schema.
"""

data class ChartDrawingsResult(
    val dtfAnnotations: List<AiChartAnnotation>,
    val etfAnnotations: List<AiChartAnnotation>,
    val cetfAnnotations: List<AiChartAnnotation>,
    val omittedCount: Int,
    val modelName: String
)

data class GeminiTestResult(
    val ok: Boolean,
    val message: String
)

/**
 * Direct HTTPS Gemini client for the two user-provided encrypted sequential backup keys.
 * Either backup can replace Main Gemini for a complete workflow: three-timeframe SMC
 * analysis, signal evaluation, and candle-grounded chart drawings. Backup #1 is tried
 * before Backup #2; a provider is accepted only when all required stages succeed.
 *
 * Security:
 * - API key is sent EXCLUSIVELY in the `x-goog-api-key` HTTP header (NEVER in the URL query string).
 * - Zero HTTP body/header logging interceptors.
 * - Every error/exception message is scrubbed through [SecretRedactor].
 */
class GeminiDirectClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()
) {

    internal fun buildModelInfoRequest(apiKey: String, modelId: String): Request {
        val safeModel = GeminiKeyStore.normalizeModelId(modelId)
        return Request.Builder()
            .url("$GEMINI_API_BASE/$safeModel")
            .header("x-goog-api-key", apiKey.trim())
            .get()
            .build()
    }

    internal fun buildGenerateRequest(apiKey: String, modelId: String, bodyJson: JSONObject): Request {
        val safeModel = GeminiKeyStore.normalizeModelId(modelId)
        return Request.Builder()
            .url("$GEMINI_API_BASE/$safeModel:generateContent")
            .header("x-goog-api-key", apiKey.trim())
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
    }

    suspend fun testConnection(apiKey: String, modelId: String): GeminiTestResult = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            return@withContext GeminiTestResult(false, "Please enter a Gemini API key first.")
        }
        val safeModel = GeminiKeyStore.normalizeModelId(modelId)
        try {
            val req = buildModelInfoRequest(cleanKey, safeModel)
            httpClient.newCall(req).execute().use { resp ->
                val rawBody = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    GeminiTestResult(true, "Connected to $safeModel (key verified).")
                } else {
                    GeminiTestResult(false, formatHttpError(resp.code, rawBody, cleanKey))
                }
            }
        } catch (io: IOException) {
            GeminiTestResult(
                false,
                "Network error: ${SecretRedactor.sanitize(io.localizedMessage ?: "Unable to reach Gemini API", cleanKey)}"
            )
        } catch (e: Exception) {
            GeminiTestResult(
                false,
                SecretRedactor.sanitize(e.localizedMessage ?: "Gemini connection test failed.", cleanKey)
            )
        }
    }

    suspend fun analyzeOpenChart(
        apiKey: String,
        modelId: String,
        symbol: String,
        config: MtfConfig,
        dtfCandles: List<Candle>,
        etfCandles: List<Candle>,
        cetfCandles: List<Candle>,
        quote: MarketQuote? = null,
        calendarEvents: List<EconomicEvent> = emptyList(),
        recentApprovedFingerprints: Set<String> = emptySet(),
        deterministicComparison: MtfAnalysisResult? = null,
        nowMs: Long = System.currentTimeMillis()
    ): Result<AiSmcAnalysisSnapshot> = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            return@withContext Result.failure(
                IllegalStateException("Custom Gemini backup key is not configured. Add it in More → AI Providers.")
            )
        }
        val safeModel = GeminiKeyStore.normalizeModelId(modelId)
        val dtfClosed = dtfCandles.filter { it.closed }.ifEmpty { dtfCandles.dropLast(1) }
        val etfClosed = etfCandles.filter { it.closed }.ifEmpty { etfCandles.dropLast(1) }
        val cetfClosed = cetfCandles.filter { it.closed }.ifEmpty { cetfCandles.dropLast(1) }
        val candleFp = GeminiSmcEngine.buildCandleCloseFingerprint(symbol, config, dtfClosed, etfClosed, cetfClosed)

        val prompt = buildAnalysisPrompt(
            symbol = symbol,
            config = config,
            fullDtfClosed = dtfClosed,
            fullEtfClosed = etfClosed,
            fullCetfClosed = cetfClosed,
            quote = quote,
            calendarEvents = calendarEvents,
            nowMs = nowMs
        )

        val requestJson = buildGeminiBody(
            systemInstruction = OPEN_CHART_ANALYSIS_SYSTEM_INSTRUCTION,
            userPrompt = prompt,
            maxOutputTokens = 4096
        )

        try {
            val req = buildGenerateRequest(cleanKey, safeModel, requestJson)
            httpClient.newCall(req).execute().use { resp ->
                val rawBody = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException(formatHttpError(resp.code, rawBody, cleanKey)))
                }
                val text = extractGeminiText(rawBody)
                    ?: return@withContext Result.failure(IllegalStateException("Gemini backup returned an empty response."))
                val cleanJson = stripMarkdownFences(text)
                val snap = parseAnalysisResponse(
                    jsonText = cleanJson,
                    symbol = symbol,
                    config = config,
                    modelName = safeModel,
                    candleFingerprint = candleFp,
                    dtfCandles = dtfClosed,
                    etfCandles = etfClosed,
                    cetfCandles = cetfClosed,
                    quote = quote,
                    recentApprovedFingerprints = recentApprovedFingerprints,
                    deterministicComparison = deterministicComparison,
                    nowMs = nowMs
                )
                Result.success(snap)
            }
        } catch (e: Exception) {
            Result.failure(
                IllegalStateException(
                    SecretRedactor.sanitize(e.localizedMessage ?: "Open Chart Analysis failed.", cleanKey)
                )
            )
        }
    }

    /** OpenAI watchlist fallback: full DTF/ETF/CETF analysis plus a separate grounded drawings pass. */
    suspend fun analyzeWatchlistSignalWithOpenAi(
        apiKey: String, modelId: String, symbol: String, config: MtfConfig,
        dtfCandles: List<Candle>, etfCandles: List<Candle>, cetfCandles: List<Candle>,
        quote: MarketQuote? = null, calendarEvents: List<EconomicEvent> = emptyList(),
        recentApprovedFingerprints: Set<String> = emptySet(),
        deterministicComparison: MtfAnalysisResult? = null,
        nowMs: Long = System.currentTimeMillis()
    ): Result<AiSmcAnalysisSnapshot> = withContext(Dispatchers.IO) {
        val key = apiKey.trim()
        if (!key.startsWith("sk-")) return@withContext Result.failure(IllegalArgumentException("OpenAI API key is invalid."))
        val d = dtfCandles.filter { it.closed }.ifEmpty { dtfCandles.dropLast(1) }
        val e = etfCandles.filter { it.closed }.ifEmpty { etfCandles.dropLast(1) }
        val lower = cetfCandles.filter { it.closed }.ifEmpty { cetfCandles.dropLast(1) }
        val fp = GeminiSmcEngine.buildCandleCloseFingerprint(symbol, config, d, e, lower)
        val prompt = buildAnalysisPrompt(symbol, config, d, e, lower, quote, calendarEvents, nowMs)
        val instruction = """
            You are the OpenAI AI Watchlist provider. Analyze only the supplied closed candles
            across DTF, ETF and CETF. Return strict JSON with exactly these timeframe keys:
            direction_timeframe, entry_timeframe, confirmation_entry_timeframe.
            Each timeframe object must include bias (BULLISH, BEARISH, RANGING, UNCLEAR),
            structureSummary and keyEvidence (array). Also include decision (BUY, SELL, WAIT, NO_TRADE),
            confidence, summaryExplanation, supportingEvidence, conflictingEvidence,
            missingConfirmations, invalidatingConditions, and trade_plan.
            trade_plan must contain entryLow, entryHigh, entryMid, stopLoss, takeProfit1,
            takeProfit2 and invalidationCondition. Only issue BUY/SELL when DTF and ETF agree
            and CETF confirms; require at least 1:2 risk/reward. Otherwise use WAIT and omit trade_plan.
            Use only the supplied candles and quote. Never invent prices, levels or timestamps.
        """.trimIndent()
        val generated = OpenAiDirectClient().generateWatchlistJson(key, modelId, instruction, prompt)
        val rawJson = generated.getOrElse { return@withContext Result.failure(it) }
        val parsed = runCatching {
            parseWatchlistSignalResponse(
                jsonText = stripMarkdownFences(rawJson), symbol = symbol, config = config,
                modelName = OpenAiKeyStore.normalizeModel(modelId), candleFingerprint = fp,
                dtfCandles = d, etfCandles = e, cetfCandles = lower, quote = quote,
                recentApprovedFingerprints = recentApprovedFingerprints,
                deterministicComparison = deterministicComparison, nowMs = nowMs
            )
        }.getOrElse { return@withContext Result.failure(IllegalStateException(SecretRedactor.sanitize(it.message, key))) }
        val drawings = generateOpenAiChartDrawings(key, modelId, parsed, d, e, lower).getOrNull()
        val finalSnapshot = if (drawings != null) {
            mergeAndValidateDrawingsIntoSnapshot(
                original = parsed,
                drawings = drawings,
                config = config,
                dtfCandles = d,
                etfCandles = e,
                cetfCandles = lower,
                quote = quote,
                recentApprovedFingerprints = recentApprovedFingerprints,
                nowMs = nowMs
            ).copy(providerLabel = "OpenAI Watchlist Backup #3")
        } else {
            parsed.copy(
                providerLabel = "OpenAI Watchlist Backup #3",
                drawingsGeneratedByKey2 = false
            )
        }
        if (!WatchlistProviderRecycling.isUsable(finalSnapshot)) {
            return@withContext Result.failure(
                IllegalStateException("OpenAI Watchlist candidate failed final SMC safety validation.")
            )
        }
        Result.success(finalSnapshot)
    }

    private suspend fun generateOpenAiChartDrawings(
        apiKey: String, modelId: String, snapshot: AiSmcAnalysisSnapshot,
        dtfCandles: List<Candle>, etfCandles: List<Candle>, cetfCandles: List<Candle>
    ): Result<ChartDrawingsResult> = withContext(Dispatchers.IO) {
        val analysisJson = serializeAnalysisForDrawings(snapshot)
        val prompt = buildDrawingsPrompt(
            analysisSnapshot = snapshot, analysisJson = analysisJson,
            dtfCandles = dtfCandles.takeLast(CANDLES_PER_TF_DTF),
            etfCandles = etfCandles.takeLast(CANDLES_PER_TF_LOWER),
            cetfCandles = cetfCandles.takeLast(CANDLES_PER_TF_LOWER)
        )
        val generated = OpenAiDirectClient().generateWatchlistJson(
            apiKey = apiKey, modelId = modelId,
            systemInstruction = CHART_DRAWINGS_SYSTEM_INSTRUCTION, prompt = prompt
        )
        val rawJson = generated.getOrElse { return@withContext Result.failure(it) }
        runCatching {
            parseAndGroundDrawings(
                jsonText = stripMarkdownFences(rawJson), symbol = snapshot.symbol,
                dtfTf = snapshot.dtf.timeframe, etfTf = snapshot.etf.timeframe, cetfTf = snapshot.cetf.timeframe,
                dtfCandles = dtfCandles, etfCandles = etfCandles, cetfCandles = cetfCandles,
                modelName = OpenAiKeyStore.normalizeModel(modelId)
            )
        }.fold(
            onSuccess = { Result.success(it) },
            onFailure = { Result.failure(IllegalStateException(SecretRedactor.sanitize(it.message, apiKey))) }
        )
    }
    suspend fun analyzeWatchlistSignal(
        apiKey: String,
        modelId: String,
        symbol: String,
        config: MtfConfig,
        dtfCandles: List<Candle>,
        etfCandles: List<Candle>,
        cetfCandles: List<Candle>,
        quote: MarketQuote? = null,
        calendarEvents: List<EconomicEvent> = emptyList(),
        recentApprovedFingerprints: Set<String> = emptySet(),
        deterministicComparison: MtfAnalysisResult? = null,
        nowMs: Long = System.currentTimeMillis()
    ): Result<AiSmcAnalysisSnapshot> = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("Backup Gemini API key is empty"))
        }
        val safeModel = GeminiKeyStore.normalizeModelId(modelId)
        val dtfClosed = dtfCandles.filter { it.closed }.ifEmpty { dtfCandles.dropLast(1) }
        val etfClosed = etfCandles.filter { it.closed }.ifEmpty { etfCandles.dropLast(1) }
        val cetfClosed = cetfCandles.filter { it.closed }.ifEmpty { cetfCandles.dropLast(1) }
        val candleFp = GeminiSmcEngine.buildCandleCloseFingerprint(symbol, config, dtfClosed, etfClosed, cetfClosed)

        val prompt = buildAnalysisPrompt(
            symbol = symbol,
            config = config,
            fullDtfClosed = dtfClosed,
            fullEtfClosed = etfClosed,
            fullCetfClosed = cetfClosed,
            quote = quote,
            calendarEvents = calendarEvents,
            nowMs = nowMs
        )

        val watchlistInstruction = """
        You are the Watchlist SMC Confirmation Engine for $symbol.
        Analyze closed candles across DTF (${config.directionTf.code}), ETF (${config.middleTf.code}), and CETF (${config.entryTf.code}).
        If DTF and ETF are aligned in bias, and CETF provides entry confirmation (CHOCH/BOS), emit BUY or SELL with trade_plan containing:
        - entryLow, entryHigh, entryMid
        - stopLoss (placed beyond invalidating swing/OB)
        - takeProfit1 (minimum 1:2 Risk-Reward)
        - takeProfit2 (minimum 1:3.5 Risk-Reward)
        - invalidationCondition
        If timeframes conflict or confirmation is missing, return decision=WAIT without trade_plan.
        Return strictly JSON with keys: decision, confidence, summaryExplanation, supportingEvidence, conflictingEvidence, missingConfirmations, invalidatingConditions, trade_plan, direction_timeframe, entry_timeframe, confirmation_entry_timeframe.
        """.trimIndent()

        val requestJson = buildGeminiBody(
            systemInstruction = watchlistInstruction,
            userPrompt = prompt,
            maxOutputTokens = 4096
        )

        try {
            val req = buildGenerateRequest(cleanKey, safeModel, requestJson)
            httpClient.newCall(req).execute().use { resp ->
                val rawBody = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException(formatHttpError(resp.code, rawBody, cleanKey)))
                }
                val text = extractGeminiText(rawBody)
                    ?: return@withContext Result.failure(IllegalStateException("Gemini returned empty text"))
                val cleanJson = stripMarkdownFences(text)
                val snap = parseWatchlistSignalResponse(
                    jsonText = cleanJson,
                    symbol = symbol,
                    config = config,
                    modelName = safeModel,
                    candleFingerprint = candleFp,
                    dtfCandles = dtfClosed,
                    etfCandles = etfClosed,
                    cetfCandles = cetfClosed,
                    quote = quote,
                    recentApprovedFingerprints = recentApprovedFingerprints,
                    deterministicComparison = deterministicComparison,
                    nowMs = nowMs
                )
                Result.success(snap)
            }
        } catch (e: Exception) {
            Result.failure(
                IllegalStateException(
                    SecretRedactor.sanitize(e.localizedMessage ?: "Backup Gemini analysis failed.", cleanKey)
                )
            )
        }
    }

    suspend fun generateChartDrawings(
        apiKey: String,
        modelId: String,
        analysisSnapshot: AiSmcAnalysisSnapshot,
        dtfCandles: List<Candle>,
        etfCandles: List<Candle>,
        cetfCandles: List<Candle>
    ): Result<ChartDrawingsResult> = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            return@withContext Result.failure(
                IllegalStateException("Gemini backup key is not configured. Add it in More → AI Providers.")
            )
        }
        val safeModel = GeminiKeyStore.normalizeModelId(modelId)
        val dtfClosed = dtfCandles.filter { it.closed }.ifEmpty { dtfCandles.dropLast(1) }
        val etfClosed = etfCandles.filter { it.closed }.ifEmpty { etfCandles.dropLast(1) }
        val cetfClosed = cetfCandles.filter { it.closed }.ifEmpty { cetfCandles.dropLast(1) }

        val analysisJson = serializeAnalysisForDrawings(analysisSnapshot)
        val prompt = buildDrawingsPrompt(
            analysisSnapshot = analysisSnapshot,
            analysisJson = analysisJson,
            dtfCandles = dtfClosed.takeLast(CANDLES_PER_TF_DTF),
            etfCandles = etfClosed.takeLast(CANDLES_PER_TF_LOWER),
            cetfCandles = cetfClosed.takeLast(CANDLES_PER_TF_LOWER)
        )
        val requestJson = buildGeminiBody(
            systemInstruction = CHART_DRAWINGS_SYSTEM_INSTRUCTION,
            userPrompt = prompt,
            maxOutputTokens = 6144
        )

        try {
            val req = buildGenerateRequest(cleanKey, safeModel, requestJson)
            httpClient.newCall(req).execute().use { resp ->
                val rawBody = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException(formatHttpError(resp.code, rawBody, cleanKey)))
                }
                val text = extractGeminiText(rawBody)
                    ?: return@withContext Result.failure(IllegalStateException("Gemini backup returned an empty SMC drawings response."))
                val cleanJson = stripMarkdownFences(text)
                val parsed = parseAndGroundDrawings(
                    jsonText = cleanJson,
                    symbol = analysisSnapshot.symbol,
                    dtfTf = analysisSnapshot.dtf.timeframe,
                    etfTf = analysisSnapshot.etf.timeframe,
                    cetfTf = analysisSnapshot.cetf.timeframe,
                    dtfCandles = dtfClosed,
                    etfCandles = etfClosed,
                    cetfCandles = cetfClosed,
                    modelName = safeModel
                )
                Result.success(parsed)
            }
        } catch (e: Exception) {
            Result.failure(
                IllegalStateException(
                    SecretRedactor.sanitize(e.localizedMessage ?: "Chart Drawings generation failed.", cleanKey)
                )
            )
        }
    }

    internal fun serializeAnalysisForDrawings(snapshot: AiSmcAnalysisSnapshot): JSONObject = JSONObject().apply {
        put("symbol", snapshot.symbol)
        put("decision", snapshot.decision.name)
        put("confidence", snapshot.confidence)
        put("summaryExplanation", snapshot.summaryExplanation)
        put("supportingEvidence", JSONArray(snapshot.supportingEvidence))
        put("conflictingEvidence", JSONArray(snapshot.conflictingEvidence))
        put("missingConfirmations", JSONArray(snapshot.missingConfirmations))
        put("invalidatingConditions", JSONArray(snapshot.invalidatingConditions))
        put("direction_timeframe", JSONObject().apply {
            put("timeframe", snapshot.dtf.timeframe)
            put("bias", snapshot.dtf.bias.name)
            put("structureSummary", snapshot.dtf.structureSummary)
            put("keyEvidence", JSONArray(snapshot.dtf.keyEvidence))
        })
        put("entry_timeframe", JSONObject().apply {
            put("timeframe", snapshot.etf.timeframe)
            put("bias", snapshot.etf.bias.name)
            put("structureSummary", snapshot.etf.structureSummary)
            put("keyEvidence", JSONArray(snapshot.etf.keyEvidence))
        })
        put("confirmation_entry_timeframe", JSONObject().apply {
            put("timeframe", snapshot.cetf.timeframe)
            put("bias", snapshot.cetf.bias.name)
            put("structureSummary", snapshot.cetf.structureSummary)
            put("keyEvidence", JSONArray(snapshot.cetf.keyEvidence))
        })
    }

    internal fun parseAnalysisResponse(
        jsonText: String,
        symbol: String,
        config: MtfConfig,
        modelName: String,
        candleFingerprint: String,
        dtfCandles: List<Candle>,
        etfCandles: List<Candle>,
        cetfCandles: List<Candle>,
        quote: MarketQuote?,
        recentApprovedFingerprints: Set<String>,
        deterministicComparison: MtfAnalysisResult?,
        nowMs: Long
    ): AiSmcAnalysisSnapshot {
        val root = JSONObject(jsonText)
        val parseTf: (String, TimeframeRole, String) -> AiTimeframeAnalysis = { key, role, tf ->
            val obj = root.optJSONObject(key) ?: JSONObject()
            val bias = runCatching {
                MarketBias.valueOf(obj.optString("bias", "UNCLEAR").trim().uppercase())
            }.getOrDefault(MarketBias.UNCLEAR)
            AiTimeframeAnalysis(
                role = role,
                timeframe = tf,
                bias = bias,
                structureSummary = obj.optString("structureSummary"),
                keyEvidence = jsonStringList(obj.optJSONArray("keyEvidence")),
                annotations = emptyList() // Grounded drawings are added by the same active backup provider.
            )
        }

        val dtf = parseTf("direction_timeframe", TimeframeRole.DTF, config.directionTf.code)
        val etf = parseTf("entry_timeframe", TimeframeRole.ETF, config.middleTf.code)
        val cetf = parseTf("confirmation_entry_timeframe", TimeframeRole.CETF, config.entryTf.code)

        val rawDecision = AiDecision.fromRaw(root.optString("decision", "NO_TRADE"))
        val dtfBiasOk = when (rawDecision) {
            AiDecision.BUY -> dtf.bias == MarketBias.BULLISH && etf.bias == MarketBias.BULLISH && cetf.bias == MarketBias.BULLISH
            AiDecision.SELL -> dtf.bias == MarketBias.BEARISH && etf.bias == MarketBias.BEARISH && cetf.bias == MarketBias.BEARISH
            else -> true
        }
        val decision = if (dtfBiasOk) rawDecision else AiDecision.WAIT
        val confidence = root.optString("confidence", "Moderate")
        val summary = root.optString("summaryExplanation")
        val supporting = jsonStringList(root.optJSONArray("supportingEvidence"))
        val conflicting = jsonStringList(root.optJSONArray("conflictingEvidence"))
        val missing = if (dtfBiasOk) {
            jsonStringList(root.optJSONArray("missingConfirmations"))
        } else {
            (jsonStringList(root.optJSONArray("missingConfirmations")) +
                "3-TF alignment required (${dtf.timeframe} ${dtf.bias.label} / ${etf.timeframe} ${etf.bias.label} / ${cetf.timeframe} ${cetf.bias.label}).")
                .distinct()
        }
        val invalidations = jsonStringList(root.optJSONArray("invalidatingConditions"))

        val expiresAtMs = nowMs + AiSafetyValidator.DEFAULT_SIGNAL_EXPIRY_MS
        val hierarchyOk = MtfEngine.isValidHierarchy(config)
        val validation = com.example.data.model.SafetyValidationResult(
            approved = false, // Open-chart analysis is not independently signal-authorizing; only the validated AI signal workflow can approve trades.
            checks = listOf(
                com.example.data.model.SafetyCheckItem(
                    name = "3-TF SMC Hierarchy (DTF > ETF > CETF)",
                    passed = hierarchyOk,
                    detail = "${config.directionTf.code} > ${config.middleTf.code} > ${config.entryTf.code}",
                    blocking = false
                ),
                com.example.data.model.SafetyCheckItem(
                    name = "Open Chart Scope (No Entry/SL/TP)",
                    passed = true,
                    detail = "Open-chart SMC analysis and drawings do not independently authorize Entry/SL/TP alerts.",
                    blocking = false
                )
            ),
            rejectionReasons = emptyList()
        )

        val comparison = deterministicComparison?.let { det ->
            val detBias = det.directionAnalysis.bias
            val agrees = when (decision) {
                AiDecision.BUY -> detBias == MarketBias.BULLISH
                AiDecision.SELL -> detBias == MarketBias.BEARISH
                AiDecision.WAIT, AiDecision.NO_TRADE -> !det.status.name.equals("CONFIRMED", ignoreCase = true)
            }
            EngineComparison(
                deterministicBias = detBias,
                deterministicStatus = det.status,
                agreesWithAi = agrees,
                note = if (agrees) {
                    "Diagnostic engine agrees (DTF ${detBias.label}, ${det.status.label})."
                } else {
                    "Diagnostic SmcEngine/MtfEngine differs (DTF ${detBias.label}, ${det.status.label}). The active Gemini backup holds chart-analysis authority."
                }
            )
        }

        return AiSmcAnalysisSnapshot(
            id = "ai_${symbol}_${UUID.randomUUID().toString().take(8)}",
            symbol = symbol.uppercase(),
            generatedAtMs = nowMs,
            expiresAtMs = expiresAtMs,
            candleFingerprint = candleFingerprint,
            isAiGenerated = true,
            providerLabel = "Open Chart · Custom Gemini Backup",
            modelName = modelName,
            dtf = dtf,
            etf = etf,
            cetf = cetf,
            decision = decision,
            confidence = confidence,
            summaryExplanation = summary,
            supportingEvidence = supporting,
            conflictingEvidence = conflicting,
            missingConfirmations = missing,
            invalidatingConditions = invalidations,
            signalPlan = null,
            safetyValidation = validation,
            comparison = comparison,
            lifecycleStatus = AiSignalLifecycleStatus.WAITING_FOR_ENTRY
        )
    }

    internal fun parseWatchlistSignalResponse(
        jsonText: String,
        symbol: String,
        config: MtfConfig,
        modelName: String,
        candleFingerprint: String,
        dtfCandles: List<Candle>,
        etfCandles: List<Candle>,
        cetfCandles: List<Candle>,
        quote: MarketQuote?,
        recentApprovedFingerprints: Set<String>,
        deterministicComparison: MtfAnalysisResult?,
        nowMs: Long
    ): AiSmcAnalysisSnapshot {
        val root = JSONObject(jsonText)
        val parseTf: (String, TimeframeRole, String) -> AiTimeframeAnalysis = { key, role, tf ->
            val obj = root.optJSONObject(key) ?: JSONObject()
            val bias = runCatching {
                MarketBias.valueOf(obj.optString("bias", "UNCLEAR").trim().uppercase())
            }.getOrDefault(MarketBias.UNCLEAR)
            AiTimeframeAnalysis(
                role = role,
                timeframe = tf,
                bias = bias,
                structureSummary = obj.optString("structureSummary"),
                keyEvidence = jsonStringList(obj.optJSONArray("keyEvidence")),
                annotations = emptyList()
            )
        }

        val dtf = parseTf("direction_timeframe", TimeframeRole.DTF, config.directionTf.code)
        val etf = parseTf("entry_timeframe", TimeframeRole.ETF, config.middleTf.code)
        val cetf = parseTf("confirmation_entry_timeframe", TimeframeRole.CETF, config.entryTf.code)

        val rawDecision = AiDecision.fromRaw(root.optString("decision", "NO_TRADE"))
        val aligned = (dtf.bias == MarketBias.BULLISH && etf.bias == MarketBias.BULLISH && (cetf.bias == MarketBias.BULLISH || rawDecision == AiDecision.BUY)) ||
            (dtf.bias == MarketBias.BEARISH && etf.bias == MarketBias.BEARISH && (cetf.bias == MarketBias.BEARISH || rawDecision == AiDecision.SELL))
        val decision = if (aligned && rawDecision.isActionable) rawDecision else AiDecision.WAIT

        val confidence = root.optString("confidence", "Moderate")
        val summary = root.optString("summaryExplanation")
        val supporting = jsonStringList(root.optJSONArray("supportingEvidence"))
        val conflicting = jsonStringList(root.optJSONArray("conflictingEvidence"))
        val missing = jsonStringList(root.optJSONArray("missingConfirmations"))
        val invalidations = jsonStringList(root.optJSONArray("invalidatingConditions"))

        val tpObj = root.optJSONObject("trade_plan")
        val rawEntryLow = tpObj?.optPositiveDouble("entryLow")
        val rawEntryHigh = tpObj?.optPositiveDouble("entryHigh")
        val rawEntryMid = tpObj?.optPositiveDouble("entryMid")
        val rawSl = tpObj?.optPositiveDouble("stopLoss")
        val rawTp1 = tpObj?.optPositiveDouble("takeProfit1")
        val rawTp2 = tpObj?.optPositiveDouble("takeProfit2")
        val invalidCond = tpObj?.optString("invalidationCondition").orEmpty()
            .ifBlank { invalidations.firstOrNull().orEmpty() }

        val currentPrice = quote?.price ?: cetfCandles.lastOrNull()?.close ?: 1.0
        val entryMidCandidate = rawEntryMid ?: currentPrice
        val fp = if (decision.isActionable && rawSl != null && rawTp1 != null) {
            AiSafetyValidator.buildSignalFingerprint(symbol, decision, entryMidCandidate, rawSl, rawTp1)
        } else ""

        val expiresAtMs = nowMs + AiSafetyValidator.DEFAULT_SIGNAL_EXPIRY_MS
        val validation = AiSafetyValidator.validate(
            symbol = symbol,
            config = config,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = cetfCandles,
            decision = decision,
            dtfBias = dtf.bias,
            etfBias = etf.bias,
            cetfBias = cetf.bias,
            entryLow = rawEntryLow ?: entryMidCandidate,
            entryHigh = rawEntryHigh ?: entryMidCandidate,
            entryMid = entryMidCandidate,
            stopLoss = rawSl,
            takeProfit1 = rawTp1,
            takeProfit2 = rawTp2,
            annotations = emptyList(),
            quote = quote,
            isAiGenerated = true,
            minRiskReward = config.minRiskReward,
            nowMs = nowMs,
            recentApprovedFingerprints = recentApprovedFingerprints,
            candidateFingerprint = fp,
            expiresAtMs = expiresAtMs
        )

        val signalPlan = if (decision.isActionable && rawSl != null && rawTp1 != null && rawTp2 != null) {
            AiSignalPlan(
                symbol = symbol,
                direction = decision,
                entryLow = rawEntryLow ?: entryMidCandidate,
                entryHigh = rawEntryHigh ?: entryMidCandidate,
                entryMid = entryMidCandidate,
                stopLoss = rawSl,
                takeProfit1 = rawTp1,
                takeProfit2 = rawTp2,
                calculatedRrTp1 = validation.calculatedRrTp1 ?: 2.0,
                calculatedRrTp2 = validation.calculatedRrTp2 ?: 3.5,
                invalidationCondition = invalidCond,
                supportingEvidence = supporting,
                conflictingEvidence = conflicting,
                missingConfirmations = missing,
                confidence = confidence,
                explanation = summary
            )
        } else null

        return AiSmcAnalysisSnapshot(
            id = "gemini_backup_${System.currentTimeMillis()}",
            symbol = symbol.uppercase(),
            generatedAtMs = nowMs,
            expiresAtMs = expiresAtMs,
            candleFingerprint = candleFingerprint,
            isAiGenerated = true,
            providerLabel = "Backup AI ($modelName)",
            modelName = modelName,
            dtf = dtf,
            etf = etf,
            cetf = cetf,
            decision = decision,
            confidence = confidence,
            summaryExplanation = summary,
            supportingEvidence = supporting,
            conflictingEvidence = conflicting,
            missingConfirmations = missing,
            invalidatingConditions = invalidations,
            signalPlan = signalPlan,
            safetyValidation = validation,
            comparison = deterministicComparison?.let { det ->
                val detBias = det.directionAnalysis.bias
                val agrees = when (decision) {
                    AiDecision.BUY -> detBias == MarketBias.BULLISH
                    AiDecision.SELL -> detBias == MarketBias.BEARISH
                    AiDecision.WAIT, AiDecision.NO_TRADE -> !det.status.name.equals("CONFIRMED", ignoreCase = true)
                }
                EngineComparison(
                    deterministicBias = detBias,
                    deterministicStatus = det.status,
                    agreesWithAi = agrees,
                    note = if (agrees) {
                        "Diagnostic engine agrees (DTF ${detBias.label}, ${det.status.label})."
                    } else {
                        "Diagnostic SmcEngine/MtfEngine differs (DTF ${detBias.label}, ${det.status.label})."
                    }
                )
            },
            lifecycleStatus = if (validation.approved && signalPlan != null) {
                AiSignalLifecycleStatus.WAITING_FOR_ENTRY
            } else {
                AiSignalLifecycleStatus.REJECTED
            }
        )
    }

    internal fun parseAndGroundDrawings(
        jsonText: String,
        symbol: String,
        dtfTf: String,
        etfTf: String,
        cetfTf: String,
        dtfCandles: List<Candle>,
        etfCandles: List<Candle>,
        cetfCandles: List<Candle>,
        modelName: String
    ): ChartDrawingsResult {
        val root = JSONObject(jsonText)
        val (dAnns, dOmit) = parseTfAnnotations(root.optJSONArray("dtf_annotations"), symbol, TimeframeRole.DTF, dtfTf, dtfCandles)
        val (eAnns, eOmit) = parseTfAnnotations(root.optJSONArray("etf_annotations"), symbol, TimeframeRole.ETF, etfTf, etfCandles)
        val (cAnns, cOmit) = parseTfAnnotations(root.optJSONArray("cetf_annotations"), symbol, TimeframeRole.CETF, cetfTf, cetfCandles)
        return ChartDrawingsResult(
            dtfAnnotations = dAnns,
            etfAnnotations = eAnns,
            cetfAnnotations = cAnns,
            omittedCount = dOmit + eOmit + cOmit,
            modelName = modelName
        )
    }

    private fun parseTfAnnotations(
        arr: JSONArray?,
        symbol: String,
        role: TimeframeRole,
        actualTf: String,
        candles: List<Candle>
    ): Pair<List<AiChartAnnotation>, Int> {
        if (arr == null || arr.length() == 0) return emptyList<AiChartAnnotation>() to 0
        val rawList = (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val ts = o.optLong("startTimestampMs", 0L)
            val endTs = if (o.has("endTimestampMs") && !o.isNull("endTimestampMs")) o.optLong("endTimestampMs").takeIf { it > 0L } else null
            val p = o.optPositiveDouble("price")
            val pLow = o.optPositiveDouble("priceLow")
            val pHigh = o.optPositiveDouble("priceHigh")
            val type = AiAnnotationType.fromRaw(o.optString("annotationType", "LIQUIDITY_POOL"))
            val dir = runCatching {
                MarketBias.valueOf(o.optString("direction", "UNCLEAR").trim().uppercase())
            }.getOrDefault(MarketBias.UNCLEAR)
            AiChartAnnotation(
                id = "${role.code}_${actualTf}_${i}_${ts}",
                symbol = symbol.uppercase(),
                timeframeRole = role,
                timeframe = actualTf,
                annotationType = type,
                direction = dir,
                price = p,
                priceLow = pLow?.let { lo -> pHigh?.let { hi -> minOf(lo, hi) } ?: lo },
                priceHigh = pHigh?.let { hi -> pLow?.let { lo -> maxOf(lo, hi) } ?: hi },
                startTimestampMs = ts,
                endTimestampMs = endTs,
                status = AiAnnotationStatus.fromRaw(o.optString("status", "ACTIVE")),
                label = o.optString("label").ifBlank { type.label },
                explanation = o.optString("explanation"),
                confidence = o.optString("confidence", "Moderate")
            )
        }
        val kept = filterStrictlyGroundedAnnotations(rawList, candles)
        val omitted = (arr.length() - kept.size).coerceAtLeast(0)
        return kept to omitted
    }

    private fun buildGeminiBody(systemInstruction: String, userPrompt: String, maxOutputTokens: Int): JSONObject =
        JSONObject().apply {
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", systemInstruction)))
            })
            put("contents", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
            }))
            put("generationConfig", JSONObject().apply {
                put("responseMimeType", "application/json")
                put("maxOutputTokens", maxOutputTokens)
            })
        }

    private fun buildAnalysisPrompt(
        symbol: String,
        config: MtfConfig,
        fullDtfClosed: List<Candle>,
        fullEtfClosed: List<Candle>,
        fullCetfClosed: List<Candle>,
        quote: MarketQuote?,
        calendarEvents: List<EconomicEvent>,
        nowMs: Long
    ): String = buildString {
        val dtfCandles = fullDtfClosed.takeLast(CANDLES_PER_TF_DTF)
        val etfCandles = fullEtfClosed.takeLast(CANDLES_PER_TF_LOWER)
        val cetfCandles = fullCetfClosed.takeLast(CANDLES_PER_TF_LOWER)

        val dtfSmc = SmcEngine.analyze(symbol, config.directionTf.code, fullDtfClosed, nowMs = nowMs)
        val etfSmc = SmcEngine.analyze(symbol, config.middleTf.code, fullEtfClosed, nowMs = nowMs)
        val cetfSmc = SmcEngine.analyze(symbol, config.entryTf.code, fullCetfClosed, nowMs = nowMs)
        val mtfSummary = MtfEngine.analyze(symbol, config, dtfSmc, etfSmc, cetfSmc, nowMs = nowMs, quote = quote)

        val activeSessions = SessionEngine.evaluateSessions(nowMs).filter { it.active }.joinToString(", ") { it.name }.ifBlank { "Off-hours" }
        val activeKz = SessionEngine.evaluateKillzones(nowMs).filter { it.active }.joinToString(", ") { it.name }.ifBlank { "None" }
        val newsWarn = TradeLifecycleEngine.findUpcomingNewsWarning(symbol, calendarEvents, nowMs)
        val fxClosed = SessionEngine.isFxWeekendClosed(nowMs)

        appendLine("Analyze $symbol using STRICTLY THREE TIMEFRAMES: DTF=${config.directionTf.code}, ETF=${config.middleTf.code}, CETF=${config.entryTf.code}.")
        appendLine("Minimum Risk:Reward = ${FormatUtils.formatRatio(config.minRiskReward)}")
        appendLine("Current Price: ${quote?.price?.let { FormatUtils.formatPrice(it, symbol) } ?: cetfCandles.lastOrNull()?.close?.let { FormatUtils.formatPrice(it, symbol) } ?: "N/A"}")
        appendLine("Active Sessions: $activeSessions | Killzone: $activeKz | FX Weekend Closed: $fxClosed")
        if (newsWarn != null) appendLine("High-Impact News Risk: $newsWarn")
        appendLine()
        appendLine("=== VERIFIED CLOSED-CANDLE SMC STRUCTURE (MUST RESPECT) ===")
        appendLine("DTF (${config.directionTf.code}): Confirmed Bias=${dtfSmc.bias.label} | Swings=${dtfSmc.swingSequenceSummary}" +
            (dtfSmc.premiumDiscount?.let { " | Range=${FormatUtils.formatPrice(it.swingLow, symbol)}..${FormatUtils.formatPrice(it.swingHigh, symbol)} (${it.zoneLabel} ${it.rangePercent.toInt()}%)" } ?: ""))
        dtfSmc.latestBos?.let { appendLine("  DTF Latest BOS: ${it.direction.label} @ ${FormatUtils.formatPrice(it.levelPrice, symbol)}") }
        dtfSmc.latestChoch?.let { appendLine("  DTF Latest CHOCH: ${it.direction.label} @ ${FormatUtils.formatPrice(it.levelPrice, symbol)}") }
        val etfRole = mtfSummary.roleSummaries.getOrNull(1)
        val cetfRole = mtfSummary.roleSummaries.getOrNull(2)
        appendLine("ETF (${config.middleTf.code}): Bias=${etfSmc.bias.label} | Swings=${etfSmc.swingSequenceSummary} | AlignedWithDTF=${etfRole?.alignedWithDirection == true} (${etfRole?.keyPoints?.firstOrNull().orEmpty()})")
        appendLine("CETF (${config.entryTf.code}): Bias=${cetfSmc.bias.label} | Swings=${cetfSmc.swingSequenceSummary} | AlignedWithDTF=${cetfRole?.alignedWithDirection == true} (${cetfRole?.keyPoints?.firstOrNull().orEmpty()})")
        if (mtfSummary.missingConditions.isNotEmpty()) {
            appendLine("Missing Alignment Conditions: ${mtfSummary.missingConditions.joinToString("; ")}")
        }
        appendLine("BINDING RULE: NEVER emit BUY if DTF Bias is BEARISH; NEVER emit SELL if DTF Bias is BULLISH. Return WAIT or NO_TRADE when ETF/CETF conflict with DTF.")
        appendLine()
        appendLine("Return JSON with keys: symbol, direction_timeframe{timeframe,bias,structureSummary,keyEvidence}, entry_timeframe{timeframe,bias,structureSummary,keyEvidence}, confirmation_entry_timeframe{timeframe,bias,structureSummary,keyEvidence}, decision(BUY|SELL|WAIT|NO_TRADE), confidence(High|Moderate|Low), summaryExplanation, supportingEvidence[], conflictingEvidence[], missingConfirmations[], invalidatingConditions[]. Do NOT include Entry, SL, TP1, TP2, or trade_plan.")
        appendLine("Candle format: [openTimeMs, open, high, low, close, volume]")
        appendLine("=== DTF (${config.directionTf.code}) ===")
        dtfCandles.forEach { appendLine(formatCandleCsv(it, symbol)) }
        appendLine("=== ETF (${config.middleTf.code}) ===")
        etfCandles.forEach { appendLine(formatCandleCsv(it, symbol)) }
        appendLine("=== CETF (${config.entryTf.code}) ===")
        cetfCandles.forEach { appendLine(formatCandleCsv(it, symbol)) }
    }

    private fun buildDrawingsPrompt(
        analysisSnapshot: AiSmcAnalysisSnapshot,
        analysisJson: JSONObject,
        dtfCandles: List<Candle>,
        etfCandles: List<Candle>,
        cetfCandles: List<Candle>
    ): String = buildString {
        appendLine("Complete structured SMC output from Open Chart Analysis (PRESERVE EXACTLY — do NOT modify decision, POIs, or biases, and do NOT invent Entry/SL/TP levels):")
        appendLine(analysisJson.toString())
        appendLine()
        appendLine("Return JSON with keys: dtf_annotations[], etf_annotations[], cetf_annotations[].")
        appendLine("Each annotation object: {annotationType, direction(BULLISH|BEARISH|RANGING|UNCLEAR), price(number|null), priceLow(number|null), priceHigh(number|null), startTimestampMs(integer), endTimestampMs(integer|null), status(ACTIVE|MITIGATED|INVALIDATED|BROKEN), label, explanation, confidence(High|Moderate|Low)}.")
        appendLine("Allowed annotationType: SWING_HIGH, SWING_LOW, HH, HL, LH, LL, BOS, CHOCH, MSS, BSL, SSL, EQH, EQL, LIQUIDITY_POOL, LIQUIDITY_SWEEP, ORDER_BLOCK, FVG, PREMIUM_ZONE, DISCOUNT_ZONE, EQUILIBRIUM.")
        appendLine("If an annotation cannot be mapped strictly to an actual openTimeMs and price within that timeframe's candles below, OMIT it.")
        appendLine("=== DTF (${analysisSnapshot.dtf.timeframe}) candles [openTimeMs,open,high,low,close,volume] ===")
        dtfCandles.forEach { appendLine(formatCandleCsv(it, analysisSnapshot.symbol)) }
        appendLine("=== ETF (${analysisSnapshot.etf.timeframe}) candles [openTimeMs,open,high,low,close,volume] ===")
        etfCandles.forEach { appendLine(formatCandleCsv(it, analysisSnapshot.symbol)) }
        appendLine("=== CETF (${analysisSnapshot.cetf.timeframe}) candles [openTimeMs,open,high,low,close,volume] ===")
        cetfCandles.forEach { appendLine(formatCandleCsv(it, analysisSnapshot.symbol)) }
    }

    private fun extractGeminiText(rawBody: String): String? = runCatching {
        val root = JSONObject(rawBody)
        root.optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts")
            ?.optJSONObject(0)
            ?.optString("text")
            ?.takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun stripMarkdownFences(raw: String): String {
        val t = raw.trim()
        if (!t.startsWith("```")) return t
        val afterFirst = t.substringAfter('\n', t)
        return afterFirst.substringBeforeLast("```", afterFirst).trim()
    }

    private fun formatHttpError(code: Int, rawBody: String, apiKey: String): String {
        val serverMsg = runCatching {
            JSONObject(rawBody).optJSONObject("error")?.optString("message").orEmpty()
        }.getOrDefault("")
        val cleanMsg = SecretRedactor.sanitize(serverMsg.ifBlank { "HTTP $code error" }, apiKey)
        return when (code) {
            400 -> "Invalid request or API key format ($cleanMsg)."
            401, 403 -> "API key rejected or lacks Gemini API permission ($cleanMsg)."
            404 -> "Selected Gemini model not found ($cleanMsg)."
            429 -> "Rate limit / quota reached on this API key ($cleanMsg)."
            else -> "Gemini API error ($code): $cleanMsg"
        }
    }

    private fun formatCandleCsv(c: Candle, symbol: String): String =
        "[${c.openTimeMs},${FormatUtils.formatPrice(c.open, symbol)},${FormatUtils.formatPrice(c.high, symbol)},${FormatUtils.formatPrice(c.low, symbol)},${FormatUtils.formatPrice(c.close, symbol)},${c.volume.toLong()}]"

    private fun JSONObject?.optPositiveDouble(key: String): Double? {
        if (this == null || !has(key) || isNull(key)) return null
        val v = optDouble(key, Double.NaN)
        return v.takeIf { it.isFinite() && it > 0.0 }
    }

    private fun jsonStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
    }

    companion object {
        private val ZONE_TYPES = setOf(
            AiAnnotationType.ORDER_BLOCK,
            AiAnnotationType.FVG,
            AiAnnotationType.PREMIUM_ZONE,
            AiAnnotationType.DISCOUNT_ZONE
        )

        /**
         * Strictly omits any annotation that cannot be mapped to actual supplied candle coordinates.
         * Never invents or clamps timestamps/prices.
         */
        fun filterStrictlyGroundedAnnotations(
            annotations: List<AiChartAnnotation>,
            candles: List<Candle>
        ): List<AiChartAnnotation> {
            if (candles.isEmpty()) return emptyList()
            val validTimestamps = candles.map { it.openTimeMs }.toSet()
            val minLow = candles.minOf { it.low }
            val maxHigh = candles.maxOf { it.high }

            return annotations.filter { ann ->
                if (ann.startTimestampMs !in validTimestamps) return@filter false
                val endTs = ann.endTimestampMs
                if (endTs != null && (endTs !in validTimestamps || endTs < ann.startTimestampMs)) return@filter false

                if (ann.annotationType in ZONE_TYPES) {
                    val lo = ann.priceLow ?: return@filter false
                    val hi = ann.priceHigh ?: return@filter false
                    if (!lo.isFinite() || !hi.isFinite() || lo <= 0.0 || hi < lo) return@filter false
                    lo >= minLow && hi <= maxHigh
                } else {
                    val p = ann.price ?: ann.priceLow ?: ann.priceHigh ?: return@filter false
                    if (!p.isFinite() || p <= 0.0 || p < minLow || p > maxHigh) return@filter false
                    val lo = ann.priceLow
                    val hi = ann.priceHigh
                    if (lo != null && (lo < minLow || lo > maxHigh || !lo.isFinite())) return@filter false
                    if (hi != null && (hi < minLow || hi > maxHigh || !hi.isFinite())) return@filter false
                    true
                }
            }
        }

        /**
         * Merges candle-grounded drawings from the active Gemini provider while STRICTLY
         * preserving the original decision, direction, biases, summaries, POIs, Entry, SL,
         * TP1, TP2, calculated R:R, safety validation, and lifecycle status.
         */
        fun mergeDrawingsIntoSnapshot(
            original: AiSmcAnalysisSnapshot,
            drawings: ChartDrawingsResult
        ): AiSmcAnalysisSnapshot = original.copy(
            dtf = original.dtf.copy(annotations = drawings.dtfAnnotations),
            etf = original.etf.copy(annotations = drawings.etfAnnotations),
            cetf = original.cetf.copy(annotations = drawings.cetfAnnotations),
            providerLabel = "${original.providerLabel} + SMC Drawings",
            drawingsGeneratedByKey2 = true
        )

        /**
         * Re-run the shared safety validator after the separate drawings pass so
         * candle-grounded CETF CHOCH/MSS/BOS evidence is included in approval.
         */
        fun mergeAndValidateDrawingsIntoSnapshot(
            original: AiSmcAnalysisSnapshot,
            drawings: ChartDrawingsResult,
            config: MtfConfig,
            dtfCandles: List<Candle>,
            etfCandles: List<Candle>,
            cetfCandles: List<Candle>,
            quote: MarketQuote?,
            recentApprovedFingerprints: Set<String>,
            nowMs: Long
        ): AiSmcAnalysisSnapshot {
            val merged = mergeDrawingsIntoSnapshot(original, drawings)
            val plan = merged.signalPlan
            val candidateFingerprint = if (plan != null) {
                AiSafetyValidator.buildSignalFingerprint(
                    merged.symbol, plan.direction, plan.entryMid, plan.stopLoss, plan.takeProfit1
                )
            } else ""
            val validation = AiSafetyValidator.validate(
                symbol = merged.symbol,
                config = config,
                dtfCandles = dtfCandles,
                etfCandles = etfCandles,
                cetfCandles = cetfCandles,
                decision = merged.decision,
                dtfBias = merged.dtf.bias,
                etfBias = merged.etf.bias,
                cetfBias = merged.cetf.bias,
                entryLow = plan?.entryLow,
                entryHigh = plan?.entryHigh,
                entryMid = plan?.entryMid,
                stopLoss = plan?.stopLoss,
                takeProfit1 = plan?.takeProfit1,
                takeProfit2 = plan?.takeProfit2,
                annotations = merged.allAnnotations,
                quote = quote,
                isAiGenerated = true,
                minRiskReward = config.minRiskReward,
                nowMs = nowMs,
                recentApprovedFingerprints = recentApprovedFingerprints,
                candidateFingerprint = candidateFingerprint,
                expiresAtMs = merged.expiresAtMs
            )
            val lifecycle = if (validation.approved && plan != null) {
                AiSignalLifecycleStatus.WAITING_FOR_ENTRY
            } else {
                AiSignalLifecycleStatus.REJECTED
            }
            return merged.copy(safetyValidation = validation, lifecycleStatus = lifecycle)
        }
    }
}
