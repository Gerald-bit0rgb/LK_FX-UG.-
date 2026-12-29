package com.example.data.ai

import android.util.Log
import com.example.core.FormatUtils
import com.example.core.diagnoseAppCheckFailure
import com.example.core.getAppCheckStatus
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
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.UnknownException
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

private const val TAG = "GeminiSmcEngine"
private const val PRIMARY_TIMEOUT_MS = 28_000L
private const val FALLBACK_TIMEOUT_MS = 32_000L
private const val CANDLES_PER_TF_DTF = 80
private const val CANDLES_PER_TF_LOWER = 60

private val TRANSIENT_HTTP_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_PHRASES = listOf(
    "unavailable", "overloaded", "high demand", "resource exhausted",
    "resource_exhausted", "quota", "rate limit", "too many requests", "deadline exceeded",
    "jsondecodingexception", "serializationexception", "json input:", "unexpected eof"
)

private const val PRIMARY_SMC_SYSTEM_INSTRUCTION = """
You are the PRIMARY Smart Money Concepts (SMC) & ICT analytical engine inside LK_FX.
You independently analyze the supplied closed OHLC candle histories for EXACTLY THREE TIMEFRAMES:
1. DTF (Direction Timeframe): Determines overall market direction using confirmed external/internal swings (HH, HL, LH, LL), BOS, CHOCH, key BSL/SSL liquidity, dealing range, Premium/Discount, and Equilibrium (50%).
2. ETF (Entry Timeframe): Identifies the setup, liquidity pools (BSL, SSL, EQH, EQL), sweeps, BOS/CHOCH, Bullish/Bearish Order Blocks (OB), Bullish/Bearish Fair Value Gaps (FVG), Premium/Discount, and relationship to DTF direction.
3. CETF (Confirmation Entry Timeframe): Confirms the actual entry opportunity via structure shift (CHOCH/MSS/BOS), sweeps, relevant OBs/FVGs, entry conditions, and invalidation conditions.

PRESERVE THE EXISTING LK_FX STRATEGY:
- NEVER introduce a fourth, middle, or dealer timeframe.
- Use confirmed market structure (closed candles), NOT merely the latest candle color.
- DTF establishes direction -> ETF identifies the setup and POI -> CETF provides MANDATORY entry confirmation -> YOU make the final decision: BUY, SELL, WAIT, or NO_TRADE.
- Strictly aligned (ZERO COUNTER-TREND EXCEPTIONS):
  * BUY requires DTF=BULLISH (HH/HL), ETF=BULLISH setup, CETF=BULLISH CHOCH/MSS/BOS confirmation.
  * SELL requires DTF=BEARISH (LH/LL), ETF=BEARISH setup, CETF=BEARISH CHOCH/MSS/BOS confirmation.
  * A DTF Discount zone or CETF counter-trend bounce does NOT flip a BEARISH DTF into BUY! A DTF Premium zone or CETF pullback does NOT flip a BULLISH DTF into SELL!
- If timeframes conflict (e.g. DTF=BEARISH while CETF=BULLISH), confirmation is missing, or structure is unclear/ranging, return WAIT or NO_TRADE and omit trade_plan prices (set to 0 or null).
- Respect Premium/Discount methodology (buy in Discount <= 50%, sell in Premium >= 50%).
- Entry must sit at a valid identified OB/FVG/POI. Stop Loss must sit beyond the protected invalidation swing/level with buffer. TP1 and TP2 must target real resting liquidity / opposite swing structure achieving R:R >= minimum R:R.

GROUNDING RULES (CRITICAL):
- NEVER invent candle timestamps, prices, or coordinates.
- Every annotation's startTimestampMs (and optional endTimestampMs) MUST come directly from the supplied candle timestamps for that timeframe.
- Every price, priceLow, and priceHigh MUST come directly from the supplied candle OHLC data.
- For every timeframe (DTF, ETF, CETF), emit clear, concise, high-signal SMC annotations covering:
  - External & internal swing highs/lows & HH/HL/LH/LL
  - BOS and CHOCH/MSS structure breaks
  - BSL, SSL, EQH, EQL, Liquidity Pools, and Liquidity Sweeps
  - Active Bullish/Bearish Order Blocks (priceLow..priceHigh)
  - Active Bullish/Bearish Fair Value Gaps (priceLow..priceHigh)
  - Dealing Range: PREMIUM_ZONE (red), DISCOUNT_ZONE (green), EQUILIBRIUM (50% line)
- Keep labels short (e.g., "HH", "HL", "BOS", "CHOCH", "BSL", "SSL", "OB", "FVG", "EQ 50%") and provide a sharp, transparent explanation for each annotation.
"""

/**
 * Primary AI-Powered Three-Timeframe SMC Engine powered by Gemini (Firebase AI Logic).
 *
 * - Analyzes raw closed candles across EXACTLY DTF, ETF, and CETF.
 * - Returns structured JSON with chart-grounded SMC annotations and final BUY/SELL/WAIT/NO_TRADE decision.
 * - Runs independent technical safety validation without mutating AI levels.
 * - NEVER disguises fallback or unavailable responses as AI-approved signals.
 */
class GeminiSmcEngine {

    private val annotationSchema = Schema.obj(
        properties = mapOf(
            "annotationType" to Schema.enumeration(
                listOf(
                    "SWING_HIGH", "SWING_LOW", "HH", "HL", "LH", "LL",
                    "BOS", "CHOCH", "MSS",
                    "BSL", "SSL", "EQH", "EQL", "LIQUIDITY_POOL", "LIQUIDITY_SWEEP",
                    "ORDER_BLOCK", "FVG",
                    "PREMIUM_ZONE", "DISCOUNT_ZONE", "EQUILIBRIUM"
                ),
                "SMC annotation category"
            ),
            "direction" to Schema.enumeration(listOf("BULLISH", "BEARISH", "RANGING", "UNCLEAR"), "Bias/direction of annotation"),
            "price" to Schema.double("Exact single price for lines/points (0 if zone)", nullable = true),
            "priceLow" to Schema.double("Lower bound for zone/rectangle (0 if single line)", nullable = true),
            "priceHigh" to Schema.double("Upper bound for zone/rectangle (0 if single line)", nullable = true),
            "startTimestampMs" to Schema.integer("Exact openTimeMs from the supplied candle history"),
            "endTimestampMs" to Schema.integer("Optional ending openTimeMs from supplied candle history", nullable = true),
            "status" to Schema.enumeration(listOf("ACTIVE", "MITIGATED", "INVALIDATED", "BROKEN"), "Current annotation status"),
            "label" to Schema.string("Short crisp chart label (e.g. BOS, CHOCH, Bull OB, FVG, BSL)"),
            "explanation" to Schema.string("Clear reason referencing the candle/structure evidence"),
            "confidence" to Schema.enumeration(listOf("High", "Moderate", "Low"), "Confidence assessment")
        ),
        optionalProperties = listOf("price", "priceLow", "priceHigh", "endTimestampMs")
    )

    private val tfSchema = Schema.obj(
        properties = mapOf(
            "timeframe" to Schema.string("Actual timeframe code e.g. H4, H1, M15"),
            "bias" to Schema.enumeration(listOf("BULLISH", "BEARISH", "RANGING", "UNCLEAR"), "Confirmed structural bias"),
            "structureSummary" to Schema.string("Concise summary of swings, BOS/CHOCH, liquidity, dealing range, and POIs"),
            "keyEvidence" to Schema.array(Schema.string(), "Bullet list of verified evidence on this timeframe"),
            "annotations" to Schema.array(annotationSchema, "Grounded SMC chart annotations strictly belonging to this timeframe")
        )
    )

    private val tradePlanSchema = Schema.obj(
        properties = mapOf(
            "entryLow" to Schema.double("Lower edge of entry zone (or 0 if WAIT/NO_TRADE)", nullable = true),
            "entryHigh" to Schema.double("Upper edge of entry zone (or 0 if WAIT/NO_TRADE)", nullable = true),
            "entryMid" to Schema.double("Primary entry price (or 0 if WAIT/NO_TRADE)", nullable = true),
            "stopLoss" to Schema.double("Invalidating stop loss price (or 0 if WAIT/NO_TRADE)", nullable = true),
            "takeProfit1" to Schema.double("First liquidity target TP1 (or 0 if WAIT/NO_TRADE)", nullable = true),
            "takeProfit2" to Schema.double("Main liquidity target TP2 (or 0 if WAIT/NO_TRADE)", nullable = true),
            "invalidationCondition" to Schema.string("Exact condition that invalidates this setup")
        ),
        optionalProperties = listOf("entryLow", "entryHigh", "entryMid", "stopLoss", "takeProfit1", "takeProfit2")
    )

    private val fullSchema = Schema.obj(
        properties = mapOf(
            "symbol" to Schema.string("Analyzed instrument symbol"),
            "direction_timeframe" to tfSchema,
            "entry_timeframe" to tfSchema,
            "confirmation_entry_timeframe" to tfSchema,
            "decision" to Schema.enumeration(listOf("BUY", "SELL", "WAIT", "NO_TRADE"), "Final AI trading decision"),
            "confidence" to Schema.enumeration(listOf("High", "Moderate", "Low"), "Overall confidence"),
            "summaryExplanation" to Schema.string("Clear synthesis linking DTF -> ETF -> CETF to the final decision"),
            "supportingEvidence" to Schema.array(Schema.string(), "Facts supporting the decision"),
            "conflictingEvidence" to Schema.array(Schema.string(), "Facts conflicting with a trade entry"),
            "missingConfirmations" to Schema.array(Schema.string(), "Confirmations still missing"),
            "invalidatingConditions" to Schema.array(Schema.string(), "Conditions that invalidate the view"),
            "trade_plan" to tradePlanSchema
        ),
        optionalProperties = listOf("trade_plan")
    )

    private fun buildConfig(level: ThinkingLevel) = generationConfig {
        responseMimeType = "application/json"
        responseSchema = fullSchema
        maxOutputTokens = 8192
        thinkingConfig = thinkingConfig {
            thinkingLevel = level
        }
    }

    private val primaryModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-4-hydrogen",
            generationConfig = buildConfig(ThinkingLevel.LOW),
            systemInstruction = content { text(PRIMARY_SMC_SYSTEM_INSTRUCTION) }
        )
    }

    private val fallbackModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = buildConfig(ThinkingLevel.MINIMAL),
            systemInstruction = content { text(PRIMARY_SMC_SYSTEM_INSTRUCTION) }
        )
    }

    private fun isTransientFailure(e: Exception): Boolean {
        val causeLower = AiCircuitBreaker.extractCauseChainText(e).lowercase()
        val isAppCheckOrAuth = "app check" in causeLower ||
            "too many attempts" in causeLower ||
            "unverified" in causeLower ||
            "attestation" in causeLower ||
            NON_TRANSIENT_HTTP_REGEX.containsMatchIn(causeLower)
        if (isAppCheckOrAuth) return false
        if (e is RequestTimeoutException || e is QuotaExceededException) return true
        if (e is ServerException) {
            return TRANSIENT_HTTP_REGEX.containsMatchIn(causeLower) || TRANSIENT_PHRASES.any { it in causeLower }
        }
        if (e is UnknownException || AiCircuitBreaker.hasCause(e) { it is java.io.IOException }) {
            return true
        }
        return TRANSIENT_HTTP_REGEX.containsMatchIn(causeLower) || TRANSIENT_PHRASES.any { it in causeLower }
    }

    private fun shouldFallbackToUnary(e: Exception): Boolean {
        val causeLower = AiCircuitBreaker.extractCauseChainText(e).lowercase()
        val isAppCheckOrAuth = "app check" in causeLower ||
            "too many attempts" in causeLower ||
            "unverified" in causeLower ||
            "attestation" in causeLower ||
            NON_TRANSIENT_HTTP_REGEX.containsMatchIn(causeLower)
        if (isAppCheckOrAuth) return false
        return e is UnknownException ||
            "jsondecodingexception" in causeLower ||
            "serializationexception" in causeLower ||
            "json input:" in causeLower ||
            "unexpected eof" in causeLower ||
            AiCircuitBreaker.hasCause(e) { it is java.io.IOException }
    }

    private suspend fun generateJsonWithStreamFallback(
        model: GenerativeModel,
        modelName: String,
        prompt: String
    ): Pair<String, String> {
        val streamed = try {
            val sb = StringBuilder()
            model.generateContentStream(prompt).collect { chunk ->
                sb.append(chunk.text.orEmpty())
            }
            sb.toString()
        } catch (e: TimeoutCancellationException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!shouldFallbackToUnary(e)) throw e
            Log.w(TAG, "Stream decoding/transport error on $modelName; retrying unary generateContent")
            ""
        }
        if (streamed.isNotBlank()) return streamed to modelName

        val unaryText = model.generateContent(prompt).text.orEmpty()
        return unaryText to modelName
    }

    private suspend fun <T> runWithFallback(block: suspend (GenerativeModel, String) -> T): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primaryModel, "gemini-4-hydrogen") }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out; failing over to flash-lite", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientFailure(e)) throw e
            Log.w(TAG, "Primary model transient failure; failing over to flash-lite", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallbackModel, "gemini-3.5-flash-lite") }
    }

    suspend fun analyzeThreeTimeframes(
        symbol: String,
        config: MtfConfig,
        dtfCandles: List<Candle>,
        etfCandles: List<Candle>,
        cetfCandles: List<Candle>,
        quote: MarketQuote? = null,
        calendarEvents: List<EconomicEvent> = emptyList(),
        recentApprovedFingerprints: Set<String> = emptySet(),
        deterministicComparison: MtfAnalysisResult? = null,
        nowMs: Long = System.currentTimeMillis(),
        ignoreCooldown: Boolean = false
    ): Result<AiSmcAnalysisSnapshot> {
        if (!ignoreCooldown) {
            val active = AiCircuitBreaker.activeCooldown(nowMs)
            if (active != null) {
                val remSec = ((active.untilMs - nowMs) / 1000L).coerceAtLeast(1L)
                val reasonLower = active.reason.lowercase()
                val prefix = when {
                    active.isAppCheckError -> "App Check cooldown"
                    "quota" in reasonLower || "429" in reasonLower || "rate limit" in reasonLower -> "Rate-limit cooldown"
                    else -> "Transport cooldown"
                }
                return Result.failure(
                    IllegalStateException("$prefix (${remSec}s left): ${active.reason}")
                )
            }
        }

        val dtfClosed = dtfCandles.filter { it.closed }.ifEmpty { dtfCandles.dropLast(1) }
        val etfClosed = etfCandles.filter { it.closed }.ifEmpty { etfCandles.dropLast(1) }
        val cetfClosed = cetfCandles.filter { it.closed }.ifEmpty { cetfCandles.dropLast(1) }

        val candleFp = buildCandleCloseFingerprint(
            symbol, config, dtfClosed, etfClosed, cetfClosed
        )

        val prompt = buildThreeTimeframePrompt(
            symbol = symbol,
            config = config,
            fullDtfClosed = dtfClosed,
            fullEtfClosed = etfClosed,
            fullCetfClosed = cetfClosed,
            quote = quote,
            calendarEvents = calendarEvents,
            nowMs = nowMs
        )

        return try {
            val (jsonText, usedModel) = runWithFallback { model, name ->
                generateJsonWithStreamFallback(model, name, prompt)
            }
            if (jsonText.isBlank()) {
                return Result.failure(IllegalStateException("Gemini returned an empty SMC analysis response."))
            }

            AiCircuitBreaker.recordSuccess()
            val snapshot = parseAndValidateResponse(
                jsonText = jsonText,
                symbol = symbol,
                config = config,
                modelName = usedModel,
                candleFingerprint = candleFp,
                dtfCandles = dtfClosed,
                etfCandles = etfClosed,
                cetfCandles = cetfClosed,
                quote = quote,
                recentApprovedFingerprints = recentApprovedFingerprints,
                deterministicComparison = deterministicComparison,
                nowMs = nowMs
            )
            Result.success(snapshot)
        } catch (e: TimeoutCancellationException) {
            Log.w(TAG, "Watchlist Gemini 3-TF SMC analysis timed out")
            Result.failure(IllegalStateException("Gemini timed out. Signal NOT marked AI approved."))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = formatError(e)
            AiCircuitBreaker.recordFailure(e, msg, nowMs = System.currentTimeMillis())
            Log.w(TAG, "Watchlist Gemini 3-TF scan unavailable: $msg")
            Result.failure(IllegalStateException(msg, e))
        }
    }

    internal fun parseAndValidateResponse(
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
        val dtf = parseTfNode(root.getJSONObject("direction_timeframe"), symbol, TimeframeRole.DTF, config.directionTf.code)
        val etf = parseTfNode(root.getJSONObject("entry_timeframe"), symbol, TimeframeRole.ETF, config.middleTf.code)
        val cetf = parseTfNode(root.getJSONObject("confirmation_entry_timeframe"), symbol, TimeframeRole.CETF, config.entryTf.code)

        val decision = AiDecision.fromRaw(root.optString("decision", "NO_TRADE"))
        val confidence = root.optString("confidence", "Moderate")
        val summary = root.optString("summaryExplanation")
        val supporting = jsonStringList(root.optJSONArray("supportingEvidence"))
        val conflicting = jsonStringList(root.optJSONArray("conflictingEvidence"))
        val missing = jsonStringList(root.optJSONArray("missingConfirmations"))
        val invalidations = jsonStringList(root.optJSONArray("invalidatingConditions"))

        val tpObj = root.optJSONObject("trade_plan")
        val rawEntryLow = tpObj.optPositiveDouble("entryLow")
        val rawEntryHigh = tpObj.optPositiveDouble("entryHigh")
        val rawEntryMid = tpObj.optPositiveDouble("entryMid")
        val rawSl = tpObj.optPositiveDouble("stopLoss")
        val rawTp1 = tpObj.optPositiveDouble("takeProfit1")
        val rawTp2 = tpObj.optPositiveDouble("takeProfit2")
        val invalidCond = tpObj?.optString("invalidationCondition").orEmpty()
            .ifBlank { invalidations.firstOrNull().orEmpty() }

        val entryMidCandidate = rawEntryMid ?: if (rawEntryLow != null && rawEntryHigh != null) (rawEntryLow + rawEntryHigh) / 2.0 else null
        val fp = if (decision.isActionable && entryMidCandidate != null && rawSl != null && rawTp1 != null) {
            AiSafetyValidator.buildSignalFingerprint(symbol, decision, entryMidCandidate, rawSl, rawTp1)
        } else ""

        val allAnns = dtf.annotations + etf.annotations + cetf.annotations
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
            entryLow = rawEntryLow,
            entryHigh = rawEntryHigh,
            entryMid = entryMidCandidate,
            stopLoss = rawSl,
            takeProfit1 = rawTp1,
            takeProfit2 = rawTp2,
            annotations = allAnns,
            quote = quote,
            isAiGenerated = true,
            minRiskReward = config.minRiskReward,
            nowMs = nowMs,
            recentApprovedFingerprints = recentApprovedFingerprints,
            candidateFingerprint = fp,
            expiresAtMs = expiresAtMs
        )

        val signalPlan = if (decision.isActionable &&
            entryMidCandidate != null &&
            rawSl != null && rawTp1 != null && rawTp2 != null
        ) {
            val lo = if (rawEntryLow != null && rawEntryHigh != null) minOf(rawEntryLow, rawEntryHigh) else entryMidCandidate
            val hi = if (rawEntryLow != null && rawEntryHigh != null) maxOf(rawEntryLow, rawEntryHigh) else entryMidCandidate
            AiSignalPlan(
                symbol = symbol,
                direction = decision,
                entryLow = lo,
                entryHigh = hi,
                entryMid = entryMidCandidate,
                stopLoss = rawSl,
                takeProfit1 = rawTp1,
                takeProfit2 = rawTp2,
                calculatedRrTp1 = validation.calculatedRrTp1 ?: 0.0,
                calculatedRrTp2 = validation.calculatedRrTp2 ?: 0.0,
                invalidationCondition = invalidCond,
                supportingEvidence = supporting,
                conflictingEvidence = conflicting,
                missingConfirmations = missing,
                confidence = confidence,
                explanation = summary
            )
        } else null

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
                    "Diagnostic SmcEngine/MtfEngine differs (DTF ${detBias.label}, ${det.status.label}). Gemini holds primary analytical authority."
                }
            )
        }

        val initialLifecycle = when {
            decision.isActionable && validation.approved && signalPlan != null -> AiSignalLifecycleStatus.WAITING_FOR_ENTRY
            else -> AiSignalLifecycleStatus.REJECTED
        }

        return AiSmcAnalysisSnapshot(
            id = "ai_${symbol}_${UUID.randomUUID().toString().take(8)}",
            symbol = symbol.uppercase(),
            generatedAtMs = nowMs,
            expiresAtMs = expiresAtMs,
            candleFingerprint = candleFingerprint,
            isAiGenerated = true,
            providerLabel = "Google Gemini",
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
            comparison = comparison,
            lifecycleStatus = initialLifecycle
        )
    }

    private fun parseTfNode(
        obj: JSONObject,
        symbol: String,
        role: TimeframeRole,
        actualTf: String
    ): AiTimeframeAnalysis {
        val bias = runCatching {
            MarketBias.valueOf(obj.optString("bias", "UNCLEAR").trim().uppercase())
        }.getOrDefault(MarketBias.UNCLEAR)
        val summary = obj.optString("structureSummary")
        val evidence = jsonStringList(obj.optJSONArray("keyEvidence"))
        val annsArr = obj.optJSONArray("annotations")
        val anns = (0 until (annsArr?.length() ?: 0)).mapNotNull { i ->
            val o = annsArr?.optJSONObject(i) ?: return@mapNotNull null
            val ts = o.optLong("startTimestampMs", 0L)
            if (ts <= 0L) return@mapNotNull null
            val endTs = if (o.has("endTimestampMs") && !o.isNull("endTimestampMs")) o.optLong("endTimestampMs").takeIf { it > 0L } else null
            val p = o.optPositiveDouble("price")
            val pLow = o.optPositiveDouble("priceLow")
            val pHigh = o.optPositiveDouble("priceHigh")
            if (p == null && pLow == null && pHigh == null) return@mapNotNull null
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
        return AiTimeframeAnalysis(
            role = role,
            timeframe = actualTf,
            bias = bias,
            structureSummary = summary,
            keyEvidence = evidence,
            annotations = anns
        )
    }

    private fun buildThreeTimeframePrompt(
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

        appendLine("Analyze $symbol using STRICTLY THREE TIMEFRAMES (DTF -> ETF -> CETF) as the primary SMC/ICT engine.")
        appendLine("DTF=${config.directionTf.code}, ETF=${config.middleTf.code}, CETF=${config.entryTf.code}")
        appendLine("Minimum Required Risk:Reward = ${FormatUtils.formatRatio(config.minRiskReward)}")
        appendLine("Current Price: ${quote?.price?.let { FormatUtils.formatPrice(it, symbol) } ?: cetfCandles.lastOrNull()?.close?.let { FormatUtils.formatPrice(it, symbol) } ?: "N/A"}")
        quote?.spread?.takeIf { it > 0.0 }?.let { appendLine("Live Spread: ${FormatUtils.formatPrice(it, symbol)}") }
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
        appendLine("Candle format: [openTimeMs, open, high, low, close, volume]")
        appendLine()
        appendLine("=== DTF (${config.directionTf.code} — Direction Timeframe, ${dtfCandles.size} closed bars) ===")
        dtfCandles.forEach { appendLine(formatCandleCsv(it, symbol)) }
        appendLine()
        appendLine("=== ETF (${config.middleTf.code} — Entry Timeframe, ${etfCandles.size} closed bars) ===")
        etfCandles.forEach { appendLine(formatCandleCsv(it, symbol)) }
        appendLine()
        appendLine("=== CETF (${config.entryTf.code} — Confirmation Entry Timeframe, ${cetfCandles.size} closed bars) ===")
        cetfCandles.forEach { appendLine(formatCandleCsv(it, symbol)) }
        appendLine()
        appendLine("Instructions:")
        appendLine("- Ground every annotation timestamp and price strictly in the supplied candles above.")
        appendLine("- Return concise high-value SMC annotations for EACH of DTF, ETF, and CETF (max ~10-12 key annotations per timeframe so JSON stays clean and readable).")
        appendLine("- Include PREMIUM_ZONE, DISCOUNT_ZONE, and EQUILIBRIUM for DTF dealing range.")
        appendLine("- Include BOS/CHOCH/MSS, HH/HL/LH/LL swings, BSL/SSL/EQH/EQL/LIQUIDITY_SWEEP, ORDER_BLOCK, and FVG where genuinely present.")
        appendLine("- Only return decision=BUY or SELL when DTF direction, ETF setup, and CETF confirmation ALL align with R:R >= ${FormatUtils.formatRatio(config.minRiskReward)}. Otherwise return WAIT or NO_TRADE.")
    }

    private fun formatCandleCsv(c: Candle, symbol: String): String {
        val o = FormatUtils.formatPrice(c.open, symbol)
        val h = FormatUtils.formatPrice(c.high, symbol)
        val l = FormatUtils.formatPrice(c.low, symbol)
        val cl = FormatUtils.formatPrice(c.close, symbol)
        return "[${c.openTimeMs},$o,$h,$l,$cl,${c.volume.toLong()}]"
    }

    private fun JSONObject?.optPositiveDouble(key: String): Double? {
        if (this == null || !has(key) || isNull(key)) return null
        val v = optDouble(key, Double.NaN)
        return v.takeIf { it.isFinite() && it > 0.0 }
    }

    private fun jsonStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
    }

    private suspend fun formatError(e: Exception): String {
        val raw = e.localizedMessage?.takeIf { it.isNotBlank() } ?: "Gemini SMC analysis failed."
        val rootCause = unwrapRootMessage(e)
        val combinedLower = "$raw ${rootCause.orEmpty()}".lowercase()
        val isGenericUnknown = e is UnknownException || "something unexpected" in combinedLower
        val baseMsg = if (isGenericUnknown && !rootCause.isNullOrBlank()) {
            "$raw ($rootCause)"
        } else {
            raw
        }
        val isServerAuthRejection = "app check" in combinedLower ||
            "too many attempts" in combinedLower ||
            "unverified" in combinedLower ||
            "attestation" in combinedLower ||
            NON_TRANSIENT_HTTP_REGEX.containsMatchIn(combinedLower)
        val isStreamJsonDecode = "jsondecodingexception" in combinedLower ||
            "serializationexception" in combinedLower ||
            "json input:" in combinedLower ||
            "unexpected eof" in combinedLower
        if (isStreamJsonDecode && !isServerAuthRejection) {
            return "$baseMsg — Firebase AI stream transport returned an empty/truncated JSON response (not an App Check rejection)."
        }
        val checkAppCheck = isServerAuthRejection || isGenericUnknown
        if (!checkAppCheck) return baseMsg
        val status = getAppCheckStatus()
        val diag = runCatching { diagnoseAppCheckFailure(isLikelyServerAuthRejection = isServerAuthRejection) }.getOrNull()
        return buildString {
            append(baseMsg)
            append(" (${status.mode.label})")
            if (!diag.isNullOrBlank()) append(" — $diag")
        }
    }

    private fun unwrapRootMessage(t: Throwable): String? {
        var cur: Throwable? = t.cause
        var best: String? = null
        var depth = 0
        while (cur != null && depth < 6) {
            val cls = cur::class.java.simpleName
            val msg = cur.localizedMessage?.trim().orEmpty()
            best = if (msg.isNotEmpty()) "$cls: $msg" else cls
            cur = cur.cause
            depth++
        }
        return best
    }

    companion object {
        /**
         * Generates a deterministic candle-close fingerprint across exactly DTF, ETF, and CETF.
         * Prevents calling Gemini on every price tick or re-analyzing unchanged closed bars.
         */
        fun buildCandleCloseFingerprint(
            symbol: String,
            config: MtfConfig,
            dtfClosed: List<Candle>,
            etfClosed: List<Candle>,
            cetfClosed: List<Candle>
        ): String {
            val dTs = dtfClosed.lastOrNull()?.openTimeMs ?: 0L
            val eTs = etfClosed.lastOrNull()?.openTimeMs ?: 0L
            val cTs = cetfClosed.lastOrNull()?.openTimeMs ?: 0L
            return "${symbol.uppercase()}|DTF:${config.directionTf.code}:$dTs|ETF:${config.middleTf.code}:$eTs|CETF:${config.entryTf.code}:$cTs"
        }
    }
}
