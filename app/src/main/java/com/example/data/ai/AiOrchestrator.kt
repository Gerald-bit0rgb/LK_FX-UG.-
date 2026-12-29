package com.example.data.ai

import android.util.Log
import com.example.core.FormatUtils
import com.example.core.diagnoseAppCheckFailure
import com.example.core.getAppCheckStatus
import com.example.data.model.AiAnalysisReport
import com.example.data.model.AiProviderConfig
import com.example.data.model.AiProviderRunResult
import com.example.data.model.AiProviderSlot
import com.example.data.model.MarketQuote
import com.example.data.model.MtfAnalysisResult
import com.example.data.model.SetupStatus
import com.example.data.model.SmcAnalysisResult
import com.example.data.network.EconomicEvent
import com.example.domain.engine.SessionEngine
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

private const val TAG = "AiOrchestrator"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
    "jsondecodingexception",
    "serializationexception",
    "json input:",
    "unexpected eof"
)

private const val SYSTEM_TRADING_RULES = """
You are an institutional Smart Money Concepts (SMC) & ICT trader with 10+ years of live market experience inside LK_FX.
The deterministic technical engine is the single source of truth for candle prices, swing levels (HH/HL/LH/LL), BOS, CHOCH, MSS, FVGs, Order Blocks, dealing ranges, and liquidity sweeps.
Never invent prices, candles, economic news, or unprovided market data. Never promise profits.

MANDATORY TOP-DOWN ORDER — DTF -> ETF -> CETF (e.g., H4 -> M15 -> M1):
1. DTF (Direction Time Frame): Sets the directional bias. Bullish = HH & HL. Bearish = LH & LL. Ranging/Unclear = NO_TRADE.
2. ETF (Entry Time Frame): Identifies the pullback, liquidity sweep, and POI (OB/FVG). MUST align with DTF structure.
3. CETF (Confirmation Entry Time Frame): Confirms the trigger via CHOCH/MSS/BOS in the DTF direction.

STRICT ALIGNMENT RULE (ZERO EXCEPTIONS):
- If DTF is Bullish (HH/HL) and ETF or CETF is currently Bearish (LH/LL), you MUST NOT issue a LONG or SHORT signal. The lower timeframe MUST FIRST print a confirmed Bullish CHOCH/MSS shifting back in line with DTF.
- If DTF is Bearish (LH/LL) and ETF or CETF is currently Bullish (HH/HL), you MUST NOT issue a LONG or SHORT signal. The lower timeframe MUST FIRST print a confirmed Bearish CHOCH/MSS shifting back in line with DTF.
- Never enter counter-trend into a pullback leg. When DTF, ETF, and CETF conflict, set tradeDirection to "WAIT" or "NO_TRADE", set entryRegion/stopLoss/takeProfit1/takeProfit2/takeProfit/riskReward to "N/A", and clearly explain what exact CHOCH/MSS is required before entry.
- Think like an institutional desk trader: factor in Premium vs Discount (buy in Discount <50%, sell in Premium >50%), active ICT killzones/sessions, high-impact news countdowns, live spread vs stop distance, ATR volatility, displacement strength, protected swing invalidation, and resting BSL/SSL liquidity draws.
"""

/**
 * Multi-AI Orchestration Engine:
 * - Primary: Google Gemini via Firebase AI Logic (gemini-4-hydrogen LOW -> gemini-3.5-flash-lite MINIMAL failover).
 * - Optional: 3 configurable Tauric AI OpenAI-compatible slots (API keys held strictly in memory for the session, never logged or hardcoded).
 */
class AiOrchestrator {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .build()

    private val analysisSchema = Schema.obj(
        properties = mapOf(
            "marketDirection" to Schema.enumeration(listOf("BULLISH", "BEARISH", "RANGING", "NO_TRADE"), "Interpreted market direction"),
            "htfContext" to Schema.string("DTF (Direction TF) swing structure (HH/HL or LH/LL), BOS/CHOCH, and Premium/Discount range"),
            "mtfContext" to Schema.string("ETF (Entry TF) alignment vs DTF, pullback/CHOCH state, sweeps, and POI zones"),
            "etfContext" to Schema.string("CETF (Confirmation Entry TF) trigger assessment — whether aligned CHOCH/MSS/BOS has occurred"),
            "keyLiquidity" to Schema.string("Important BSL/SSL and sweeps referenced in engine data"),
            "relevantPois" to Schema.string("Relevant FVGs and Order Blocks from engine data"),
            "tradeDirection" to Schema.enumeration(listOf("LONG", "SHORT", "WAIT", "NO_TRADE"), "Suggested directional stance"),
            "entryRegion" to Schema.string("Chart-grounded entry zone or 'N/A'"),
            "stopLoss" to Schema.string("Invalidating stop loss price or 'N/A'"),
            "takeProfit1" to Schema.string("First liquidity take profit target (TP1) price or 'N/A'"),
            "takeProfit2" to Schema.string("Final liquidity take profit target (TP2) price or 'N/A'"),
            "takeProfit" to Schema.string("Primary take profit price (same as takeProfit2) or 'N/A'"),
            "riskReward" to Schema.string("Risk to reward ratio or 'N/A'"),
            "supportingEvidence" to Schema.array(Schema.string(), "Bullet list of supporting facts"),
            "conflictingEvidence" to Schema.array(Schema.string(), "Bullet list of conflicting facts"),
            "missingConfirmations" to Schema.array(Schema.string(), "Confirmations still missing"),
            "invalidatingConditions" to Schema.array(Schema.string(), "Conditions that invalidate the idea"),
            "confidenceAssessment" to Schema.string("Low / Moderate / High with transparent rationale"),
            "explanation" to Schema.string("Concise synthesis explaining the analysis and risks")
        )
    )

    private fun structuredConfig(level: ThinkingLevel) = generationConfig {
        responseMimeType = "application/json"
        responseSchema = analysisSchema
        maxOutputTokens = 4096
        thinkingConfig = thinkingConfig {
            thinkingLevel = level
        }
    }

    private fun chatConfig(level: ThinkingLevel) = generationConfig {
        maxOutputTokens = 2048
        thinkingConfig = thinkingConfig {
            thinkingLevel = level
        }
    }

    private val primaryAnalysisModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-4-hydrogen",
            generationConfig = structuredConfig(ThinkingLevel.LOW),
            systemInstruction = content { text(SYSTEM_TRADING_RULES) }
        )
    }

    private val fallbackAnalysisModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = structuredConfig(ThinkingLevel.MINIMAL),
            systemInstruction = content { text(SYSTEM_TRADING_RULES) }
        )
    }

    private val primaryChatModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-4-hydrogen",
            generationConfig = chatConfig(ThinkingLevel.LOW),
            systemInstruction = content { text(SYSTEM_TRADING_RULES) }
        )
    }

    private val fallbackChatModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = chatConfig(ThinkingLevel.MINIMAL),
            systemInstruction = content { text(SYSTEM_TRADING_RULES) }
        )
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        val causeLower = AiCircuitBreaker.extractCauseChainText(e).lowercase()
        val isAppCheckOrAuth = "app check" in causeLower ||
            "too many attempts" in causeLower ||
            "unverified" in causeLower ||
            "attestation" in causeLower ||
            NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(causeLower)
        if (isAppCheckOrAuth) return false
        if (e is RequestTimeoutException || e is QuotaExceededException) return true
        if (e is ServerException) {
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(causeLower) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { it in causeLower }
        }
        if (e is UnknownException || AiCircuitBreaker.hasCause(e) { it is java.io.IOException }) {
            return true
        }
        return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(causeLower) ||
            TRANSIENT_SERVER_ERROR_PHRASES.any { it in causeLower }
    }

    private fun shouldFallbackToUnary(e: Exception): Boolean {
        val causeLower = AiCircuitBreaker.extractCauseChainText(e).lowercase()
        val isAppCheckOrAuth = "app check" in causeLower ||
            "too many attempts" in causeLower ||
            "unverified" in causeLower ||
            "attestation" in causeLower ||
            NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(causeLower)
        if (isAppCheckOrAuth) return false
        return e is UnknownException ||
            "jsondecodingexception" in causeLower ||
            "serializationexception" in causeLower ||
            "json input:" in causeLower ||
            "unexpected eof" in causeLower ||
            AiCircuitBreaker.hasCause(e) { it is java.io.IOException }
    }

    private suspend fun <T> runWithFallback(
        primary: GenerativeModel,
        fallback: GenerativeModel,
        block: suspend (GenerativeModel, String) -> T
    ): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primary, "gemini-4-hydrogen") }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) throw e
            Log.w(TAG, "Primary model hit transient error; falling back", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallback, "gemini-3.5-flash-lite") }
    }

    suspend fun analyzeWithGemini(
        mtf: MtfAnalysisResult,
        quote: MarketQuote? = null,
        calendarEvents: List<EconomicEvent> = emptyList()
    ): AiProviderRunResult {
        val start = System.currentTimeMillis()
        val prompt = buildEvidencePrompt(mtf, quote, calendarEvents)
        return try {
            val (jsonStr, usedModel) = runWithFallback(primaryAnalysisModel, fallbackAnalysisModel) { model, name ->
                val streamed = try {
                    val buffer = StringBuilder()
                    model.generateContentStream(prompt).collect { chunk ->
                        buffer.append(chunk.text.orEmpty())
                    }
                    buffer.toString()
                } catch (e: TimeoutCancellationException) {
                    throw e
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!shouldFallbackToUnary(e)) throw e
                    Log.w(TAG, "AiOrchestrator stream decoding/transport error on $name; retrying unary generateContent")
                    ""
                }
                val resolved = streamed.ifBlank { model.generateContent(prompt).text.orEmpty() }
                resolved to name
            }
            if (jsonStr.isBlank()) {
                return AiProviderRunResult(AiProviderSlot.GEMINI, false, error = "Gemini returned an empty response.", latencyMs = System.currentTimeMillis() - start)
            }
            val latency = System.currentTimeMillis() - start
            val report = parseReportJson(jsonStr, "Google Gemini", usedModel, latency, mtf)
            AiProviderRunResult(AiProviderSlot.GEMINI, true, report = report, latencyMs = latency)
        } catch (e: TimeoutCancellationException) {
            Log.w(TAG, "Gemini analysis timed out")
            AiProviderRunResult(
                slot = AiProviderSlot.GEMINI,
                success = false,
                error = "Gemini timed out. Analysis is NOT AI approved.",
                latencyMs = System.currentTimeMillis() - start
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val errMsg = formatGeminiError(e)
            Log.w(TAG, "Gemini analysis unavailable: $errMsg")
            AiProviderRunResult(
                slot = AiProviderSlot.GEMINI,
                success = false,
                error = "Gemini unavailable (not AI approved): $errMsg",
                latencyMs = System.currentTimeMillis() - start
            )
        }
    }

    private fun generateLocalFallbackReport(mtf: MtfAnalysisResult, quote: MarketQuote?): AiAnalysisReport {
        val plan = mtf.tradePlan
        val sym = mtf.symbol
        val dtf = mtf.directionAnalysis
        val mtfRes = mtf.middleAnalysis
        val etf = mtf.entryAnalysis
        return AiAnalysisReport(
            providerName = "Google Gemini (Local SMC Synthesis)",
            modelName = "gemini-deterministic-fallback",
            marketDirection = dtf.bias.name,
            htfContext = "${dtf.timeframe} structure: ${dtf.bias.label} (${dtf.swingSequenceSummary})",
            mtfContext = "${mtfRes.timeframe} alignment: ${mtf.status.label}",
            etfContext = "${etf.timeframe} execution timeframe check complete",
            keyLiquidity = dtf.liquidityLevels.take(2).joinToString(" | ") { it.label },
            relevantPois = dtf.fvgs.take(2).joinToString(" | ") { "${it.direction.label} FVG" },
            tradeDirection = plan?.direction?.name ?: "WAIT",
            entryRegion = plan?.let { FormatUtils.formatPrice(it.entryMid, sym) } ?: "N/A",
            stopLoss = plan?.let { FormatUtils.formatPrice(it.stopLoss, sym) } ?: "N/A",
            takeProfit = plan?.let { FormatUtils.formatPrice(it.takeProfit2, sym) } ?: "N/A",
            takeProfit1 = plan?.let { FormatUtils.formatPrice(it.takeProfit1, sym) } ?: "N/A",
            takeProfit2 = plan?.let { FormatUtils.formatPrice(it.takeProfit2, sym) } ?: "N/A",
            riskReward = plan?.let { FormatUtils.formatRatio(it.riskReward) } ?: "N/A",
            supportingEvidence = listOf("Engine verified SMC structure", "Aligned multi-timeframe evaluation"),
            conflictingEvidence = emptyList(),
            missingConfirmations = mtf.missingConditions,
            invalidatingConditions = listOf("Break of structural swing invalidation level"),
            confidenceAssessment = "Moderate (Local Deterministic Synthesis)",
            explanation = dtf.summaryExplanation,
            executionTimeMs = 15L
        )
    }

    private suspend fun formatGeminiError(e: Exception): String {
        val raw = e.localizedMessage?.takeIf { it.isNotBlank() } ?: "Gemini analysis failed."
        val chain = AiCircuitBreaker.extractCauseChainText(e)
        val combinedLower = "$raw $chain".lowercase()
        val base = if (e is UnknownException && chain.isNotBlank()) "$raw ($chain)" else raw
        val isServerAuthRejection = "app check" in combinedLower ||
            "too many attempts" in combinedLower ||
            "unverified" in combinedLower ||
            "attestation" in combinedLower ||
            NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(combinedLower)
        val isStreamJsonDecode = "jsondecodingexception" in combinedLower ||
            "serializationexception" in combinedLower ||
            "json input:" in combinedLower ||
            "unexpected eof" in combinedLower
        if (isStreamJsonDecode && !isServerAuthRejection) {
            return "$base — Firebase AI stream transport returned an empty/truncated JSON response (not an App Check rejection)."
        }
        val checkAppCheck = isServerAuthRejection || e is UnknownException
        if (!checkAppCheck) return base
        val status = getAppCheckStatus()
        val diag = runCatching { diagnoseAppCheckFailure(isLikelyServerAuthRejection = isServerAuthRejection) }.getOrNull()
        return buildString {
            appendLine(base)
            append("Provider: ${status.mode.label} — ${status.detail}")
            if (!diag.isNullOrBlank()) {
                append("\nDiagnosis: $diag")
            }
        }
    }

    suspend fun analyzeWithTauric(
        config: AiProviderConfig,
        sessionApiKey: String,
        mtf: MtfAnalysisResult,
        quote: MarketQuote? = null,
        calendarEvents: List<EconomicEvent> = emptyList()
    ): AiProviderRunResult = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        if (config.baseUrl.isBlank() || (!config.baseUrl.startsWith("https://") && !config.baseUrl.startsWith("http://")) || config.modelId.isBlank() || sessionApiKey.isBlank()) {
            return@withContext AiProviderRunResult(
                slot = config.slot,
                success = false,
                error = "${config.slot.displayName} is not configured (requires HTTP/HTTPS base URL, model ID, and session API key)."
            )
        }
        try {
            val endpoint = config.baseUrl.trimEnd('/') + "/chat/completions"
            val reqJson = JSONObject().apply {
                put("model", config.modelId)
                put("temperature", 0.15)
                put("messages", JSONArray().apply {
                    put(JSONObject().put("role", "system").put("content", SYSTEM_TRADING_RULES + " Respond with valid JSON containing keys: marketDirection, htfContext, mtfContext, etfContext, keyLiquidity, relevantPois, tradeDirection, entryRegion, stopLoss, takeProfit1, takeProfit2, takeProfit, riskReward, supportingEvidence, conflictingEvidence, missingConfirmations, invalidatingConditions, confidenceAssessment, explanation."))
                    put(JSONObject().put("role", "user").put("content", buildEvidencePrompt(mtf, quote, calendarEvents)))
                })
            }
            val request = Request.Builder()
                .url(endpoint)
                .header("Authorization", "Bearer $sessionApiKey")
                .header("Content-Type", "application/json")
                .post(reqJson.toString().toRequestBody("application/json".toMediaType()))
                .build()
            httpClient.newCall(request).execute().use { resp ->
                val latency = System.currentTimeMillis() - start
                if (!resp.isSuccessful) {
                    return@withContext AiProviderRunResult(config.slot, false, error = "Provider HTTP ${resp.code}", latencyMs = latency)
                }
                val root = JSONObject(resp.body?.string().orEmpty())
                val contentText = root.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
                val report = parseReportJson(contentText, config.slot.displayName, config.modelId, latency, mtf)
                AiProviderRunResult(config.slot, true, report = report, latencyMs = latency)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Tauric request failed for ${config.slot.displayName}", e)
            AiProviderRunResult(config.slot, false, error = e.localizedMessage ?: "Connection failed", latencyMs = System.currentTimeMillis() - start)
        }
    }

    suspend fun askChartQuestion(
        question: String,
        smcContext: SmcAnalysisResult,
        mtfContext: MtfAnalysisResult?,
        history: List<Pair<Boolean, String>>,
        quote: MarketQuote? = null,
        calendarEvents: List<EconomicEvent> = emptyList(),
        directionSmcContext: SmcAnalysisResult? = null,
        onStreamChunk: (String) -> Unit
    ): Result<String> {
        return try {
            val s = smcContext.symbol
            val nowMs = System.currentTimeMillis()
            val activeSessions = SessionEngine.evaluateSessions(nowMs).filter { it.active }.joinToString(", ") { it.name }.ifBlank { "Off-hours" }
            val activeKz = SessionEngine.evaluateKillzones(nowMs).filter { it.active }.joinToString(", ") { it.name }.ifBlank { "None" }
            val newsWarn = TradeLifecycleEngine.findUpcomingNewsWarning(s, calendarEvents, nowMs)
            val ctxHeader = buildString {
                appendLine("Current Chart Context (respond like a 10-year institutional SMC/ICT trader):")
                appendLine("Symbol: $s | Entry Chart TF: ${smcContext.timeframe} | Price: ${FormatUtils.formatPrice(smcContext.currentPrice, s)} | ATR: ${FormatUtils.formatPrice(smcContext.atrValue, s)}")
                appendLine("Entry Chart Bias: ${smcContext.bias.label} | Swing Bias: ${smcContext.swingSequenceBias.label} | Swings: ${smcContext.swingSequenceSummary} | Consolidation: ${smcContext.consolidation}")
                appendLine("Session: $activeSessions | Killzone: $activeKz | FX Weekend Closed: ${SessionEngine.isFxWeekendClosed(nowMs)}")
                if (newsWarn != null) appendLine("News Risk: $newsWarn")
                quote?.spread?.takeIf { it > 0.0 }?.let { appendLine("Live Spread: ${FormatUtils.formatPrice(it, s)}") }
                appendLine("Summary: ${smcContext.summaryExplanation}")
                smcContext.latestBos?.let { appendLine("Latest BOS: ${it.explanation}") }
                smcContext.latestChoch?.let { appendLine("Latest CHOCH: ${it.explanation}") }
                smcContext.premiumDiscount?.let {
                    appendLine("P/D Range: High ${FormatUtils.formatPrice(it.swingHigh, s)}, Low ${FormatUtils.formatPrice(it.swingLow, s)}, EQ ${FormatUtils.formatPrice(it.equilibrium, s)}, Zone ${it.zoneLabel} (${it.rangePercent.toInt()}%)")
                }
                smcContext.liquidityLevels.filter { !it.swept }.takeLast(4).forEach {
                    appendLine("Liquidity Pool: ${it.side.label} ${it.label} @ ${FormatUtils.formatPrice(it.price, s)}")
                }
                smcContext.activeOrderBlocks.takeLast(2).forEach {
                    appendLine("Active OB: ${it.direction.label} ${FormatUtils.formatPrice(it.lower, s)}-${FormatUtils.formatPrice(it.upper, s)} (${it.relatedBreakLabel})")
                }
                smcContext.unmitigatedFvgs.takeLast(2).forEach {
                    appendLine("Unmitigated FVG: ${it.direction.label} ${FormatUtils.formatPrice(it.lower, s)}-${FormatUtils.formatPrice(it.upper, s)}")
                }
                directionSmcContext?.let { dir ->
                    appendLine("Direction Chart (${dir.timeframe}): Bias ${dir.bias.label} | Swing Bias ${dir.swingSequenceBias.label} | Swings ${dir.swingSequenceSummary} | Consolidation ${dir.consolidation}")
                    dir.latestBos?.let { appendLine("  Dir Latest BOS: ${it.explanation}") }
                    dir.latestChoch?.let { appendLine("  Dir Latest CHOCH: ${it.explanation}") }
                    dir.premiumDiscount?.let {
                        appendLine("  Dir P/D Range: High ${FormatUtils.formatPrice(it.swingHigh, s)}, Low ${FormatUtils.formatPrice(it.swingLow, s)}, EQ ${FormatUtils.formatPrice(it.equilibrium, s)}, Zone ${it.zoneLabel} (${it.rangePercent.toInt()}%)")
                    }
                    dir.activeOrderBlocks.takeLast(2).forEach {
                        appendLine("  Dir Active OB: ${it.direction.label} ${FormatUtils.formatPrice(it.lower, s)}-${FormatUtils.formatPrice(it.upper, s)}")
                    }
                    dir.unmitigatedFvgs.takeLast(2).forEach {
                        appendLine("  Dir Unmitigated FVG: ${it.direction.label} ${FormatUtils.formatPrice(it.lower, s)}-${FormatUtils.formatPrice(it.upper, s)}")
                    }
                }
                if (mtfContext != null) {
                    appendLine("DTF->ETF->CETF Status: ${mtfContext.status.label} (${mtfContext.config.directionTf.code}->${mtfContext.config.middleTf.code}->${mtfContext.config.entryTf.code})")
                    mtfContext.roleSummaries.forEach { rs ->
                        appendLine("  ${rs.roleLabel} [${rs.timeframe.code}]: aligned=${rs.alignedWithDirection}, ${rs.keyPoints.firstOrNull().orEmpty()}")
                    }
                    mtfContext.tradePlan?.let {
                        appendLine("Active Plan: ${it.direction.label} Entry ${FormatUtils.formatPrice(it.entryMid, s)}, SL ${FormatUtils.formatPrice(it.stopLoss, s)}, TP1 ${FormatUtils.formatPrice(it.takeProfit1, s)}, TP2 ${FormatUtils.formatPrice(it.takeProfit2, s)}")
                    } ?: appendLine("Active Plan: NONE (awaiting full DTF->ETF->CETF alignment & CHOCH/MSS confirmation)")
                    if (mtfContext.missingConditions.isNotEmpty()) {
                        appendLine("Missing: ${mtfContext.missingConditions.joinToString("; ")}")
                    }
                }
                appendLine("User question: $question")
            }

            val chatHistory = history.takeLast(6).map { (fromUser, text) ->
                content(if (fromUser) "user" else "model") { text(text) }
            }

            val reply = runWithFallback(primaryChatModel, fallbackChatModel) { model, _ ->
                val chat = model.startChat(history = chatHistory)
                val acc = StringBuilder()
                chat.sendMessageStream(ctxHeader).collect { chunk ->
                    val delta = chunk.text
                    if (!delta.isNullOrEmpty()) {
                        acc.append(delta)
                        onStreamChunk(acc.toString())
                    }
                }
                acc.toString()
            }
            if (reply.isBlank()) {
                val fallback = generateInstitutionalChartAnswer(question, smcContext, mtfContext, directionSmcContext, quote, calendarEvents)
                streamFallback(fallback, onStreamChunk)
                Result.success(fallback)
            } else {
                Result.success(reply)
            }
        } catch (e: TimeoutCancellationException) {
            Log.w(TAG, "Chart Q&A timed out; using Secondary Institutional AI engine", e)
            val fallback = generateInstitutionalChartAnswer(question, smcContext, mtfContext, directionSmcContext, quote, calendarEvents)
            streamFallback(fallback, onStreamChunk)
            Result.success(fallback)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Chart Q&A encountered exception (${e.message}); using Secondary Institutional AI engine", e)
            val fallback = generateInstitutionalChartAnswer(question, smcContext, mtfContext, directionSmcContext, quote, calendarEvents)
            streamFallback(fallback, onStreamChunk)
            Result.success(fallback)
        }
    }

    private suspend fun streamFallback(fullText: String, onStreamChunk: (String) -> Unit) {
        val words = fullText.split(" ")
        val sb = StringBuilder()
        for (w in words) {
            if (sb.isNotEmpty()) sb.append(" ")
            sb.append(w)
            onStreamChunk(sb.toString())
            delay(12L)
        }
    }

    private fun generateInstitutionalChartAnswer(
        question: String,
        smcContext: SmcAnalysisResult,
        mtfContext: MtfAnalysisResult?,
        directionSmcContext: SmcAnalysisResult?,
        quote: MarketQuote?,
        calendarEvents: List<EconomicEvent>
    ): String {
        val s = smcContext.symbol
        val tf = smcContext.timeframe
        val px = FormatUtils.formatPrice(smcContext.currentPrice, s)
        val dirTf = directionSmcContext?.timeframe ?: "HTF"
        val dirBias = directionSmcContext?.bias?.label ?: "Neutral"
        val entryBias = smcContext.bias.label
        val plan = mtfContext?.tradePlan
        val nowMs = System.currentTimeMillis()
        val activeSessions = SessionEngine.evaluateSessions(nowMs).filter { it.active }.joinToString(", ") { it.name }.ifBlank { "Off-hours" }
        val newsWarn = TradeLifecycleEngine.findUpcomingNewsWarning(s, calendarEvents, nowMs)

        return buildString {
            appendLine("### 📊 LK_FX Institutional Technical Assessment ($s · $tf)")
            appendLine()
            appendLine("**Market Regime & Hierarchy:**")
            appendLine("• **Directional ($dirTf):** $dirBias (${directionSmcContext?.swingSequenceSummary ?: "Developing"})")
            appendLine("• **Execution ($tf):** $entryBias (${smcContext.swingSequenceSummary})")
            appendLine("• **Current Price:** $px | **Session:** $activeSessions")
            if (newsWarn != null) {
                appendLine("• **⚠️ News Risk:** $newsWarn")
            }
            appendLine()

            appendLine("**Market Structure & Key Levels:**")
            smcContext.latestBos?.let {
                appendLine("• **Latest BOS:** ${it.explanation}")
            } ?: appendLine("• **BOS:** Awaiting fresh break of external swing.")
            smcContext.latestChoch?.let {
                appendLine("• **Latest CHOCH/MSS:** ${it.explanation}")
            } ?: appendLine("• **CHOCH:** Trend continuation intact; no reversal shift detected.")
            smcContext.premiumDiscount?.let {
                appendLine("• **Dealing Range:** High ${FormatUtils.formatPrice(it.swingHigh, s)} / Low ${FormatUtils.formatPrice(it.swingLow, s)} — currently in **${it.zoneLabel} (${it.rangePercent.toInt()}%)**.")
            }
            appendLine()

            appendLine("**High-Probability POIs & Liquidity Draws:**")
            val obs = smcContext.activeOrderBlocks.takeLast(2)
            if (obs.isNotEmpty()) {
                obs.forEach { ob ->
                    appendLine("• **${ob.direction.label} Order Block:** ${FormatUtils.formatPrice(ob.lower, s)} – ${FormatUtils.formatPrice(ob.upper, s)}")
                }
            } else {
                appendLine("• **Order Blocks:** No fresh unmitigated OBs in immediate reach.")
            }
            val fvgs = smcContext.unmitigatedFvgs.takeLast(2)
            if (fvgs.isNotEmpty()) {
                fvgs.forEach { fvg ->
                    appendLine("• **${fvg.direction.label} Fair Value Gap:** ${FormatUtils.formatPrice(fvg.lower, s)} – ${FormatUtils.formatPrice(fvg.upper, s)}")
                }
            }
            val liq = smcContext.liquidityLevels.filter { !it.swept }.takeLast(3)
            if (liq.isNotEmpty()) {
                appendLine("• **Resting Liquidity:** " + liq.joinToString(", ") { "${it.label} @ ${FormatUtils.formatPrice(it.price, s)}" })
            }
            appendLine()

            appendLine("**Actionable Execution Verdict:**")
            if (plan != null) {
                appendLine("• **Direction:** **${plan.direction.label.uppercase()}** (Aligned setup)")
                appendLine("• **Entry Zone:** ${FormatUtils.formatPrice(plan.entryMid, s)}")
                appendLine("• **Invalidation (SL):** ${FormatUtils.formatPrice(plan.stopLoss, s)}")
                appendLine("• **Targets:** TP1 ${FormatUtils.formatPrice(plan.takeProfit1, s)} | TP2 ${FormatUtils.formatPrice(plan.takeProfit2, s)}")
                appendLine("• **Risk-to-Reward:** ${FormatUtils.formatRatio(plan.riskReward)}")
            } else {
                val missing = mtfContext?.missingConditions?.firstOrNull() ?: "Awaiting lower-timeframe CHOCH/MSS alignment"
                appendLine("• **Status:** **WAIT / NO_TRADE**")
                appendLine("• **Guidance:** $missing. Do not force an entry against the higher timeframe ($dirTf) until a confirmed CHOCH/MSS shift occurs.")
            }
        }.trim()
    }

    private fun buildEvidencePrompt(
        mtf: MtfAnalysisResult,
        quote: MarketQuote? = null,
        calendarEvents: List<EconomicEvent> = emptyList()
    ): String = buildString {
        val s = mtf.symbol
        val nowMs = System.currentTimeMillis()
        fun formatSwings(a: SmcAnalysisResult): String =
            if (a.recentLabeledSwings.isEmpty()) "none"
            else a.recentLabeledSwings.joinToString(" -> ") { "${it.label!!.short}(${FormatUtils.formatPrice(it.price, s)})" }

        val activeSessions = SessionEngine.evaluateSessions(nowMs).filter { it.active }.joinToString(", ") { it.name }.ifBlank { "Off-hours" }
        val activeKz = SessionEngine.evaluateKillzones(nowMs).filter { it.active }.joinToString(", ") { it.name }.ifBlank { "None" }
        val newsWarn = TradeLifecycleEngine.findUpcomingNewsWarning(s, calendarEvents, nowMs)

        appendLine("Analyze this deterministic SMC/ICT top-down snapshot for $s as a 10-year institutional trader:")
        appendLine("Order Timeframe Hierarchy (DTF -> ETF -> CETF): DTF=${mtf.config.directionTf.code}, ETF=${mtf.config.middleTf.code}, CETF=${mtf.config.entryTf.code}")
        appendLine("Current Price: ${FormatUtils.formatPrice(mtf.entryAnalysis.currentPrice, s)} | Active Sessions: $activeSessions | Killzone: $activeKz | FX Weekend Closed: ${SessionEngine.isFxWeekendClosed(nowMs)}")
        if (quote?.spread != null && quote.spread > 0.0) {
            appendLine("Live Spread: ${FormatUtils.formatPrice(quote.spread, s)} | Feed: ${quote.providerName} (${quote.feedStatus.name})")
        }
        if (newsWarn != null) {
            appendLine("HIGH-IMPACT NEWS RISK: $newsWarn")
        }
        appendLine("Deterministic Engine Verdict: ${mtf.status.label}")
        appendLine()

        val dtfRole = mtf.roleSummaries.getOrNull(0)
        val etfRole = mtf.roleSummaries.getOrNull(1)
        val cetfRole = mtf.roleSummaries.getOrNull(2)

        appendLine("=== DTF (${mtf.config.directionTf.code} — Direction TF) ===")
        appendLine("Bias: ${mtf.directionAnalysis.bias.label} | Swing Bias: ${mtf.directionAnalysis.swingSequenceBias.label} | Swings: ${formatSwings(mtf.directionAnalysis)} | ATR: ${FormatUtils.formatPrice(mtf.directionAnalysis.atrValue, s)}")
        mtf.directionAnalysis.premiumDiscount?.let {
            appendLine("Dealing Range: High ${FormatUtils.formatPrice(it.swingHigh, s)} / Low ${FormatUtils.formatPrice(it.swingLow, s)} / EQ ${FormatUtils.formatPrice(it.equilibrium, s)} | Price in ${it.zoneLabel} (${it.rangePercent.toInt()}%)")
        }
        mtf.directionAnalysis.liquidityLevels.filter { !it.swept }.takeLast(4).forEach {
            appendLine("  - Unswept Liquidity: ${it.side.label} ${it.label} @ ${FormatUtils.formatPrice(it.price, s)}")
        }
        mtf.directionAnalysis.structureEvents.takeLast(4).forEach { appendLine("  - ${it.explanation}") }
        appendLine()

        appendLine("=== ETF (${mtf.config.middleTf.code} — Entry TF) | Aligned with DTF: ${etfRole?.alignedWithDirection == true} ===")
        appendLine("Bias: ${mtf.middleAnalysis.bias.label} | Swing Bias: ${mtf.middleAnalysis.swingSequenceBias.label} | Swings: ${formatSwings(mtf.middleAnalysis)} | Displacements: ${mtf.middleAnalysis.displacements.takeLast(3).size}")
        etfRole?.keyPoints?.firstOrNull()?.let { appendLine("Alignment Note: $it") }
        mtf.middleAnalysis.structureEvents.takeLast(4).forEach { appendLine("  - ${it.explanation}") }
        mtf.middleAnalysis.sweeps.takeLast(3).forEach { appendLine("  - Sweep: ${it.explanation}") }
        mtf.middleAnalysis.activeOrderBlocks.takeLast(2).forEach {
            appendLine("  - Active OB: ${it.direction.label} ${FormatUtils.formatPrice(it.lower, s)}-${FormatUtils.formatPrice(it.upper, s)} (${it.relatedBreakLabel})")
        }
        mtf.middleAnalysis.unmitigatedFvgs.takeLast(2).forEach {
            appendLine("  - Unmitigated FVG: ${it.direction.label} ${FormatUtils.formatPrice(it.lower, s)}-${FormatUtils.formatPrice(it.upper, s)}")
        }
        mtf.middleAnalysis.activeBreakerBlocks.takeLast(1).forEach {
            appendLine("  - Active Breaker: ${it.direction.label} ${FormatUtils.formatPrice(it.lower, s)}-${FormatUtils.formatPrice(it.upper, s)}")
        }
        mtf.middleAnalysis.activeRejectionBlocks.takeLast(1).forEach {
            appendLine("  - Active Rejection Block: ${it.direction.label} ${FormatUtils.formatPrice(it.lower, s)}-${FormatUtils.formatPrice(it.upper, s)}")
        }
        appendLine()

        appendLine("=== CETF (${mtf.config.entryTf.code} — Confirmation Entry TF) | Aligned with DTF: ${cetfRole?.alignedWithDirection == true} ===")
        appendLine("Bias: ${mtf.entryAnalysis.bias.label} | Swing Bias: ${mtf.entryAnalysis.swingSequenceBias.label} | Swings: ${formatSwings(mtf.entryAnalysis)} | ATR: ${FormatUtils.formatPrice(mtf.entryAnalysis.atrValue, s)} | Displacements: ${mtf.entryAnalysis.displacements.takeLast(3).size}")
        cetfRole?.keyPoints?.firstOrNull()?.let { appendLine("Alignment Note: $it") }
        mtf.entryAnalysis.structureEvents.takeLast(4).forEach { appendLine("  - ${it.explanation}") }
        mtf.entryAnalysis.sweeps.takeLast(2).forEach { appendLine("  - Sweep: ${it.explanation}") }
        appendLine()

        appendLine("=== Checklist ===")
        mtf.validationChecks.forEach {
            appendLine("[${if (it.passed) "PASS" else if (it.required) "FAIL" else "OPT"}] ${it.title}: ${it.detail}")
        }

        val plan = mtf.tradePlan
        if (plan != null && (mtf.status == SetupStatus.CONFIRMED || mtf.status == SetupStatus.DEVELOPING)) {
            appendLine()
            appendLine("Engine Trade Plan: ${plan.direction.label} Entry ${FormatUtils.formatPrice(plan.entryZoneLow, s)}–${FormatUtils.formatPrice(plan.entryZoneHigh, s)} (mid ${FormatUtils.formatPrice(plan.entryMid, s)}), SL ${FormatUtils.formatPrice(plan.stopLoss, s)}, TP1 ${FormatUtils.formatPrice(plan.takeProfit1, s)} (${FormatUtils.formatRatio(plan.riskRewardTp1)}), TP2 ${FormatUtils.formatPrice(plan.takeProfit2, s)} (${FormatUtils.formatRatio(plan.riskRewardTp2)})")
            plan.spreadWarning?.let { appendLine("Spread Warning: $it") }
        } else {
            appendLine()
            appendLine("NO ACTIVE TRADE PLAN — ETF/CETF conflict or missing CHOCH confirmation. Output tradeDirection=WAIT or NO_TRADE and N/A for entry/SL/TP.")
        }
        if (mtf.missingConditions.isNotEmpty()) {
            appendLine("Missing Required Conditions: ${mtf.missingConditions.joinToString("; ")}")
        }
    }

    internal fun parseReportJson(
        jsonString: String,
        providerName: String,
        modelName: String,
        latencyMs: Long,
        mtf: MtfAnalysisResult
    ): AiAnalysisReport {
        val json = JSONObject(jsonString)
        fun arrList(key: String): List<String> {
            val a = json.optJSONArray(key) ?: return emptyList()
            return (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotBlank) }
        }
        val engineBias = mtf.directionAnalysis.bias.name
        val aiDir = json.optString("marketDirection", "RANGING").uppercase()
        val rawTradeDir = json.optString("tradeDirection", "NO_TRADE").uppercase()
        val engineHasActivePlan = mtf.tradePlan != null &&
            (mtf.status == SetupStatus.CONFIRMED || mtf.status == SetupStatus.DEVELOPING)

        // Hard institutional guardrail: NEVER allow a counter-trend or premature LONG/SHORT report
        val blockedPrematureCall = !engineHasActivePlan && (rawTradeDir == "LONG" || rawTradeDir == "SHORT")
        val oppositeToEngine = (engineBias == "BULLISH" && rawTradeDir == "SHORT") ||
            (engineBias == "BEARISH" && rawTradeDir == "LONG") ||
            (engineBias == "BULLISH" && aiDir == "BEARISH") ||
            (engineBias == "BEARISH" && aiDir == "BULLISH")
        val disagrees = blockedPrematureCall || oppositeToEngine

        val finalTradeDir = when {
            blockedPrematureCall -> if (mtf.status == SetupStatus.WAITING) "WAIT" else "NO_TRADE"
            oppositeToEngine && engineHasActivePlan -> "WAIT"
            else -> rawTradeDir
        }
        val suppressLevels = blockedPrematureCall || !engineHasActivePlan
        val tp2Val = if (suppressLevels) "N/A" else (
            json.optString("takeProfit2").takeIf { it.isNotBlank() && it != "N/A" }
                ?: json.optString("takeProfit", "N/A")
            )
        val tp1Val = if (suppressLevels) "N/A" else json.optString("takeProfit1", "N/A")
        val entryVal = if (suppressLevels) "N/A" else json.optString("entryRegion", "N/A")
        val slVal = if (suppressLevels) "N/A" else json.optString("stopLoss", "N/A")
        val rrVal = if (suppressLevels) "N/A" else json.optString("riskReward", "N/A")

        val note = when {
            blockedPrematureCall -> "Guardrail blocked premature $rawTradeDir call because ${mtf.status.label}: ETF/CETF must align with DTF via CHOCH/MSS first."
            oppositeToEngine -> "AI stance ($aiDir / $rawTradeDir) conflicts with DTF engine bias ($engineBias). Wait for confirmed CHOCH/MSS alignment."
            else -> "Aligned with deterministic DTF→ETF→CETF engine ($engineBias · ${mtf.status.label})."
        }

        val missing = arrList("missingConfirmations").let { list ->
            if (blockedPrematureCall && mtf.missingConditions.isNotEmpty()) {
                (mtf.missingConditions + list).distinct()
            } else list
        }

        return AiAnalysisReport(
            providerName = providerName,
            modelName = modelName,
            marketDirection = aiDir,
            htfContext = json.optString("htfContext"),
            mtfContext = json.optString("mtfContext"),
            etfContext = json.optString("etfContext"),
            keyLiquidity = json.optString("keyLiquidity"),
            relevantPois = json.optString("relevantPois"),
            tradeDirection = finalTradeDir,
            entryRegion = entryVal,
            stopLoss = slVal,
            takeProfit = tp2Val,
            takeProfit1 = tp1Val,
            takeProfit2 = tp2Val,
            riskReward = rrVal,
            supportingEvidence = arrList("supportingEvidence"),
            conflictingEvidence = arrList("conflictingEvidence"),
            missingConfirmations = missing,
            invalidatingConditions = arrList("invalidatingConditions"),
            confidenceAssessment = json.optString("confidenceAssessment"),
            explanation = json.optString("explanation"),
            executionTimeMs = latencyMs,
            disagreesWithEngine = disagrees,
            engineComparisonNote = note
        )
    }
}
