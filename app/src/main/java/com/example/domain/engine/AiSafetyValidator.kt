package com.example.domain.engine

import com.example.core.FormatUtils
import com.example.data.model.AiChartAnnotation
import com.example.data.model.AiDecision
import com.example.data.model.AiSignalLifecycleStatus
import com.example.data.model.AiSignalPlan
import com.example.data.model.AiSmcAnalysisSnapshot
import com.example.data.model.AssetClass
import com.example.data.model.Candle
import com.example.data.model.MarketBias
import com.example.data.model.MarketQuote
import com.example.data.model.MtfConfig
import com.example.data.model.SafetyCheckItem
import com.example.data.model.SafetyValidationResult
import com.example.data.model.SupportedInstruments
import com.example.data.model.Timeframe
import kotlin.math.abs

/**
 * Pure deterministic Technical Safety Validation Layer.
 *
 * IMPORTANT:
 * - Gemini makes the analytical decision and chooses Entry / SL / TP1 / TP2.
 * - This validator NEVER silently modifies AI-generated analytical levels.
 * - If any blocking safety rule fails, it rejects the signal and records the exact reason.
 */
object AiSafetyValidator {

    const val DEFAULT_SIGNAL_EXPIRY_MS = 4 * 60 * 60_000L // 4 hours max before waiting setup expires
    const val MAX_SPREAD_TO_RISK_RATIO = 0.25

    fun validate(
        symbol: String,
        config: MtfConfig,
        dtfCandles: List<Candle>,
        etfCandles: List<Candle>,
        cetfCandles: List<Candle>,
        decision: AiDecision,
        dtfBias: MarketBias,
        etfBias: MarketBias,
        cetfBias: MarketBias,
        entryLow: Double?,
        entryHigh: Double?,
        entryMid: Double?,
        stopLoss: Double?,
        takeProfit1: Double?,
        takeProfit2: Double?,
        annotations: List<AiChartAnnotation>,
        quote: MarketQuote?,
        isAiGenerated: Boolean,
        minRiskReward: Double,
        nowMs: Long = System.currentTimeMillis(),
        recentApprovedFingerprints: Set<String> = emptySet(),
        candidateFingerprint: String = "",
        expiresAtMs: Long = nowMs + DEFAULT_SIGNAL_EXPIRY_MS
    ): SafetyValidationResult {
        val checks = mutableListOf<SafetyCheckItem>()
        val inst = SupportedInstruments.bySymbol(symbol)

        // 1. API Response Integrity
        checks += SafetyCheckItem(
            name = "AI Response Integrity",
            passed = isAiGenerated,
            detail = if (isAiGenerated) "Verified live Gemini structured output." else "Gemini response unavailable — cannot approve signal as AI.",
            blocking = true
        )

        // 2. Symbol Mapping & Timeframe Hierarchy (Strictly DTF > ETF > CETF)
        val hierarchyOk = config.directionTf.rank > config.middleTf.rank && config.middleTf.rank > config.entryTf.rank
        val symbolValid = inst.symbol.equals(symbol, ignoreCase = true)
        checks += SafetyCheckItem(
            name = "Symbol & 3-TF Hierarchy",
            passed = symbolValid && hierarchyOk,
            detail = if (symbolValid && hierarchyOk) {
                "$symbol · ${config.directionTf.code} (DTF) > ${config.middleTf.code} (ETF) > ${config.entryTf.code} (CETF)"
            } else {
                "Invalid symbol ($symbol) or TF hierarchy (${config.directionTf.code}/${config.middleTf.code}/${config.entryTf.code})."
            },
            blocking = true
        )

        // 3. Market Availability (FX Weekend Check)
        val is24x7 = inst.assetClass == AssetClass.CRYPTO || inst.assetClass == AssetClass.DERIV
        val marketOpen = is24x7 || !SessionEngine.isFxWeekendClosed(nowMs)
        checks += SafetyCheckItem(
            name = "Market Availability",
            passed = marketOpen,
            detail = if (marketOpen) "Market open (${inst.assetClass.label})." else "FX/Metals/Indices market closed for weekend.",
            blocking = true
        )

        // 4. Candle Integrity across all 3 timeframes
        val dtfValid = areCandlesValid(dtfCandles) && dtfCandles.count { it.closed } >= 40
        val etfValid = areCandlesValid(etfCandles) && etfCandles.count { it.closed } >= 40
        val cetfValid = areCandlesValid(cetfCandles) && cetfCandles.count { it.closed } >= 40
        checks += SafetyCheckItem(
            name = "Candle Integrity (DTF/ETF/CETF)",
            passed = dtfValid && etfValid && cetfValid,
            detail = if (dtfValid && etfValid && cetfValid) {
                "Valid OHLC history (${dtfCandles.size}/${etfCandles.size}/${cetfCandles.size} bars)."
            } else {
                "Corrupt or insufficient candle history (DTF=$dtfValid, ETF=$etfValid, CETF=$cetfValid)."
            },
            blocking = true
        )

        // 5. Market Data Freshness
        val maxAgeMs = maxAllowedCandleAgeMs(config.entryTf)
        val latestCetfTs = cetfCandles.maxOfOrNull { it.closeTimeMs.takeIf { c -> c > 0L } ?: it.openTimeMs } ?: 0L
        val ageMs = if (latestCetfTs > 0L) (nowMs - latestCetfTs).coerceAtLeast(0L) else Long.MAX_VALUE
        val fresh = !marketOpen || ageMs <= maxAgeMs
        checks += SafetyCheckItem(
            name = "Market Data Freshness",
            passed = fresh,
            detail = if (fresh) {
                "CETF feed fresh (${ageMs / 60_000L}m lag)."
            } else {
                "Stale CETF candle data (${ageMs / 60_000L}m old; max ${maxAgeMs / 60_000L}m)."
            },
            blocking = true
        )

        // 6. Annotation Coordinate Grounding
        val allSupplied = dtfCandles + etfCandles + cetfCandles
        val globalMinPrice = allSupplied.minOfOrNull { it.low } ?: 0.0
        val globalMaxPrice = allSupplied.maxOfOrNull { it.high } ?: 0.0
        val priceMargin = ((globalMaxPrice - globalMinPrice) * 0.25).coerceAtLeast(globalMaxPrice * 0.01)
        val badAnnotations = annotations.count { ann ->
            val pLo = ann.effectiveLow ?: return@count false
            val pHi = ann.effectiveHigh ?: return@count false
            !pLo.isFinite() || !pHi.isFinite() || pLo <= 0.0 || pHi <= 0.0 ||
                pLo < (globalMinPrice - priceMargin) || pHi > (globalMaxPrice + priceMargin)
        }
        checks += SafetyCheckItem(
            name = "Annotation Coordinate Grounding",
            passed = badAnnotations == 0,
            detail = if (badAnnotations == 0) {
                "${annotations.size} AI annotation(s) grounded within supplied candle bounds."
            } else {
                "$badAnnotations AI annotation(s) fell outside supplied price bounds."
            },
            blocking = false
        )

        // For WAIT / NO_TRADE, no trade levels need approval
        if (!decision.isActionable) {
            return SafetyValidationResult(
                approved = false,
                checks = checks,
                rejectionReasons = listOf("Decision is ${decision.label} — no actionable trade signal proposed.")
            )
        }

        // 7. Three-timeframe directional consistency check (AI labels + independent closed-candle SMC verification)
        val expectedBias = if (decision == AiDecision.BUY) MarketBias.BULLISH else MarketBias.BEARISH
        val dtfAligned = dtfBias == expectedBias
        val etfAligned = etfBias == expectedBias
        val cetfConfirmed = cetfBias == expectedBias
        checks += SafetyCheckItem(
            name = "3-TF Alignment (DTF → ETF → CETF)",
            passed = dtfAligned && etfAligned && cetfConfirmed,
            detail = "DTF=${dtfBias.label}, ETF=${etfBias.label}, CETF=${cetfBias.label} (expected ${expectedBias.label}).",
            blocking = true
        )

        // 7b. Independent Closed-Candle SMC Structure Guard (DTF Direction, ETF/CETF Alignment, P/D Zone)
        val dtfClosed = dtfCandles.filter { it.closed }.ifEmpty { dtfCandles.dropLast(1) }
        val etfClosed = etfCandles.filter { it.closed }.ifEmpty { etfCandles.dropLast(1) }
        val cetfClosed = cetfCandles.filter { it.closed }.ifEmpty { cetfCandles.dropLast(1) }

        val dtfSmc = SmcEngine.analyze(symbol, config.directionTf.code, dtfClosed, nowMs = nowMs)
        val etfSmc = SmcEngine.analyze(symbol, config.middleTf.code, etfClosed, nowMs = nowMs)
        val cetfSmc = SmcEngine.analyze(symbol, config.entryTf.code, cetfClosed, nowMs = nowMs)

        val dtfBiasOpposite = (decision == AiDecision.BUY && dtfSmc.bias == MarketBias.BEARISH) ||
            (decision == AiDecision.SELL && dtfSmc.bias == MarketBias.BULLISH)
        val hasFullDtfHistory = dtfClosed.size >= 40
        val dtfStructurePassed = if (hasFullDtfHistory) {
            dtfSmc.bias == expectedBias
        } else {
            !dtfBiasOpposite
        }
        checks += SafetyCheckItem(
            name = "SMC DTF Structure (${config.directionTf.code})",
            passed = dtfStructurePassed,
            detail = when {
                dtfBiasOpposite -> "BLOCKED: DTF (${config.directionTf.code}) closed candles are ${dtfSmc.bias.label} (${dtfSmc.swingSequenceSummary}) — counter-trend ${decision.label} violates SMC."
                hasFullDtfHistory && dtfSmc.bias != expectedBias -> "DTF (${config.directionTf.code}) is ${dtfSmc.bias.label} (${dtfSmc.swingSequenceSummary}); requires confirmed ${expectedBias.label} structure."
                else -> "DTF (${config.directionTf.code}) ${dtfSmc.bias.label} (${dtfSmc.swingSequenceSummary})."
            },
            blocking = true
        )

        val hasFullLtfHistory = hasFullDtfHistory && etfClosed.size >= 40 && cetfClosed.size >= 40
        val mtfEval = if (hasFullLtfHistory && (dtfSmc.bias == MarketBias.BULLISH || dtfSmc.bias == MarketBias.BEARISH)) {
            MtfEngine.analyze(symbol, config, dtfSmc, etfSmc, cetfSmc, nowMs = nowMs, quote = quote)
        } else null

        if (mtfEval != null) {
            val etfRoleCheck = mtfEval.validationChecks.firstOrNull { it.title.startsWith("ETF alignment") }
            val cetfRoleCheck = mtfEval.validationChecks.firstOrNull { it.title.startsWith("CETF CHOCH/MSS") }
            // Missing MTF checks fail closed. CETF confirmation is mandatory for signal approval.
            val etfRoleOk = etfRoleCheck?.passed == true
            val cetfRoleOk = cetfRoleCheck?.passed == true
            val tfAlignPassed = etfRoleOk && cetfRoleOk
            val alignDetail = when {
                !etfRoleOk -> etfRoleCheck?.detail ?: "ETF (${config.middleTf.code}) not aligned with DTF."
                !cetfRoleOk -> cetfRoleCheck?.detail ?: "CETF (${config.entryTf.code}) awaiting ${expectedBias.label} CHOCH/MSS confirmation."
                else -> "ETF (${config.middleTf.code}) & CETF (${config.entryTf.code}) aligned with ${dtfSmc.bias.label} DTF."
            }
            checks += SafetyCheckItem(
                name = "SMC ETF/CETF Alignment (${config.middleTf.code}/${config.entryTf.code})",
                passed = tfAlignPassed,
                detail = alignDetail,
                blocking = true
            )

            if (config.requirePdAlignment) {
                val pd = dtfSmc.premiumDiscount ?: etfSmc.premiumDiscount
                val proposedEntry = entryMid ?: if (entryLow != null && entryHigh != null) (entryLow + entryHigh) / 2.0 else null
                val entryPct = if (pd != null && proposedEntry != null && pd.swingHigh > pd.swingLow) {
                    ((proposedEntry - pd.swingLow) / (pd.swingHigh - pd.swingLow) * 100.0).takeIf { it in 0.0..100.0 }
                } else null
                val pdOk = when {
                    pd == null -> false
                    decision == AiDecision.BUY -> entryPct != null && entryPct <= 50.0
                    else -> entryPct != null && entryPct >= 50.0
                }
                checks += SafetyCheckItem(
                    name = "SMC Premium/Discount (${config.directionTf.code})",
                    passed = pdOk,
                    detail = if (pd != null) {
                        val shownPct = (entryPct ?: pd.rangePercent).toInt()
                        if (pdOk) "Entry/price aligned with ${expectedBias.label} P/D ($shownPct%)."
                        else "Entry/price ($shownPct%) violates ${decision.label} P/D rule (BUY <= 50% Discount, SELL >= 50% Premium)."
                    } else {
                        "No confirmed dealing range for Premium/Discount verification."
                    },
                    blocking = true
                )
            }
        } else {
            checks += SafetyCheckItem(
                name = "SMC ETF/CETF Alignment (${config.middleTf.code}/${config.entryTf.code})",
                passed = false,
                detail = "Independent three-timeframe structure verification unavailable (insufficient closed-candle history or no directional DTF).",
                blocking = true
            )
            if (config.requirePdAlignment) checks += SafetyCheckItem(
                name = "SMC Premium/Discount (${config.directionTf.code})",
                passed = false,
                detail = "Cannot verify entry Premium/Discount without independent MTF structure evaluation.",
                blocking = true
            )
        }

        // 8. Price Presence, Finite Check, Precision & Ordering
        val eMid = entryMid ?: if (entryLow != null && entryHigh != null) (entryLow + entryHigh) / 2.0 else null
        val sl = stopLoss
        val tp1 = takeProfit1
        val tp2 = takeProfit2
        val allFinite = listOfNotNull(eMid, sl, tp1, tp2).size == 4 &&
            listOf(eMid!!, sl!!, tp1!!, tp2!!).all { it.isFinite() && it > 0.0 }
        val entryRangeFinite = entryLow != null && entryHigh != null && entryLow.isFinite() &&
            entryHigh.isFinite() && entryLow > 0.0 && entryHigh >= entryLow && eMid != null && eMid in entryLow..entryHigh

        val orderingOk = allFinite && entryRangeFinite && when (decision) {
            AiDecision.BUY -> sl!! < eMid!! && tp1!! > eMid && tp2!! >= tp1
            AiDecision.SELL -> sl!! > eMid!! && tp1!! < eMid && tp2!! <= tp1
            else -> false
        }
        val tickMin = estimateMinTick(symbol, eMid ?: 1.0)
        val riskDist = if (allFinite) abs(eMid!! - sl!!) else 0.0
        val tickOk = allFinite && riskDist >= tickMin * 2.0

        checks += SafetyCheckItem(
            name = "Entry / SL / TP Ordering & Tick Size",
            passed = allFinite && orderingOk && tickOk,
            detail = when {
                !allFinite -> "Missing or non-finite Entry / SL / TP1 / TP2 levels."
                !orderingOk -> "Invalid level ordering for ${decision.label}: Entry=${FormatUtils.formatPrice(eMid!!, symbol)}, SL=${FormatUtils.formatPrice(sl!!, symbol)}, TP1=${FormatUtils.formatPrice(tp1!!, symbol)}, TP2=${FormatUtils.formatPrice(tp2!!, symbol)}."
                !tickOk -> "Stop loss distance too narrow relative to instrument tick size."
                else -> "Valid ${decision.label} geometry (Entry ${FormatUtils.formatPrice(eMid!!, symbol)} · SL ${FormatUtils.formatPrice(sl!!, symbol)} · TP1 ${FormatUtils.formatPrice(tp1!!, symbol)} · TP2 ${FormatUtils.formatPrice(tp2!!, symbol)})."
            },
            blocking = true
        )

        // 9. Independent Risk-to-Reward calculation (never trusts AI math blindly)
        val rr1 = if (allFinite && riskDist > 0.0) abs(tp1!! - eMid!!) / riskDist else null
        val rr2 = if (allFinite && riskDist > 0.0) abs(tp2!! - eMid!!) / riskDist else null
        val rrOk = rr2 != null && rr2 >= minRiskReward
        checks += SafetyCheckItem(
            name = "Calculated R:R (>= ${FormatUtils.formatRatio(minRiskReward)})",
            passed = rrOk,
            detail = if (rr2 != null && rr1 != null) {
                "TP1=${FormatUtils.formatRatio(rr1)} · TP2=${FormatUtils.formatRatio(rr2)}"
            } else {
                "Unable to compute R:R from supplied levels."
            },
            blocking = true
        )

        // 10. Live Spread Guard
        val quoteAgeMs = quote?.updatedAtMs?.let { nowMs - it }
        val quoteFresh = quote != null && quote.symbol.equals(symbol, ignoreCase = true) &&
            quote.updatedAtMs > 0L && quoteAgeMs != null && quoteAgeMs in 0L..120_000L
        val bid = quote?.bid?.takeIf { it.isFinite() && it > 0.0 }
        val ask = quote?.ask?.takeIf { it.isFinite() && it > 0.0 }
        val quotePrice = quote?.price?.takeIf { it.isFinite() && it > 0.0 }
        // Calculate spread from the actual bid/ask pair; never trust a provider's
        // derived/estimated spread field for a risk approval.
        val liveSpread = if (bid != null && ask != null && ask >= bid) ask - bid else null
        val quoteGeometryOk = bid != null && ask != null && quotePrice != null &&
            ask > bid && quotePrice in bid..ask
        val spreadRatio = if (liveSpread != null && riskDist > 0.0) liveSpread / riskDist else Double.POSITIVE_INFINITY
        val spreadOk = quoteFresh && quoteGeometryOk && liveSpread != null && liveSpread > 0.0 &&
            spreadRatio <= MAX_SPREAD_TO_RISK_RATIO
        checks += SafetyCheckItem(
            name = "Live Quote & Spread Guard",
            passed = spreadOk,
            detail = if (!quoteFresh) {
                "Missing, mismatched or stale quote (must match $symbol and be no older than 120 seconds)."
            } else if (!quoteGeometryOk || liveSpread == null) {
                "Valid bid, ask and a market price inside the quote range are required."
            } else if (spreadOk) {
                "Spread ${FormatUtils.formatPrice(liveSpread, symbol)} (${(spreadRatio * 100).toInt()}% of stop)."
            } else {
                "Live spread ${FormatUtils.formatPrice(liveSpread, symbol)} exceeds 25% of stop distance (${(spreadRatio * 100).toInt()}%)."
            },
            blocking = true
        )

        // 11. Duplicate Signal Check
        val isDuplicate = candidateFingerprint.isNotBlank() && candidateFingerprint in recentApprovedFingerprints
        checks += SafetyCheckItem(
            name = "Duplicate Signal Guard",
            passed = !isDuplicate,
            detail = if (!isDuplicate) "Unique setup fingerprint." else "Duplicate signal already generated for this setup.",
            blocking = true
        )

        // 12. Signal Expiration Check
        val expiryDurationMs = expiresAtMs - nowMs
        val notExpired = expiryDurationMs in 1L..DEFAULT_SIGNAL_EXPIRY_MS
        checks += SafetyCheckItem(
            name = "Signal Expiration",
            passed = notExpired,
            detail = if (notExpired) "Signal window active (${expiryDurationMs / 60_000L}m remaining)." else "Signal expiry must be in the future and no more than 4 hours away.",
            blocking = true
        )

        val rejections = checks.filter { it.blocking && !it.passed }.map { "${it.name}: ${it.detail}" }
        return SafetyValidationResult(
            approved = rejections.isEmpty(),
            checks = checks,
            rejectionReasons = rejections,
            calculatedRrTp1 = rr1,
            calculatedRrTp2 = rr2
        )
    }

    fun buildSignalFingerprint(
        symbol: String,
        direction: AiDecision,
        entryMid: Double,
        stopLoss: Double,
        takeProfit1: Double
    ): String = "${symbol.uppercase()}_${direction.name}_${FormatUtils.formatPrice(entryMid, symbol)}_${FormatUtils.formatPrice(stopLoss, symbol)}_${FormatUtils.formatPrice(takeProfit1, symbol)}"

    fun areCandlesValid(candles: List<Candle>): Boolean {
        if (candles.size < 10) return false
        var prevTs = -1L
        for (c in candles) {
            if (c.openTimeMs <= 0L || c.openTimeMs <= prevTs) return false
            if (!c.open.isFinite() || !c.high.isFinite() || !c.low.isFinite() || !c.close.isFinite()) return false
            if (c.low <= 0.0 || c.high < c.low) return false
            if (c.open !in c.low..c.high || c.close !in c.low..c.high) return false
            if (c.closeTimeMs <= c.openTimeMs) return false
            prevTs = c.openTimeMs
        }
        return true
    }

    fun maxAllowedCandleAgeMs(tf: Timeframe): Long = when (tf) {
        Timeframe.M1 -> 10 * 60_000L
        Timeframe.M5 -> 25 * 60_000L
        Timeframe.M15 -> 60 * 60_000L
        Timeframe.M30 -> 2 * 60 * 60_000L
        Timeframe.H1 -> 4 * 60 * 60_000L
        Timeframe.H4 -> 12 * 60 * 60_000L
        Timeframe.D1 -> 48 * 60 * 60_000L
        else -> 14 * 24 * 60 * 60_000L
    }

    private fun estimateMinTick(symbol: String, price: Double): Double {
        val up = symbol.uppercase()
        return when {
            up.contains("JPY") -> 0.001
            up.length == 6 && !up.contains("XAU") && !up.contains("XAG") -> 0.00001
            up.contains("XAU") -> 0.01
            up.contains("XAG") -> 0.001
            price >= 1000.0 -> 0.1
            price >= 10.0 -> 0.01
            else -> 0.0001
        }
    }

    /**
     * Evaluates live price transitions for an approved AI signal while preserving existing lifecycle rules:
     * WAITING_FOR_ENTRY -> ENTRY_REACHED -> TP1_REACHED (-> BREAKEVEN) -> TP2_REACHED / SL_REACHED / EXPIRED.
     */
    fun evaluateLifecycleTransition(
        snapshot: AiSmcAnalysisSnapshot,
        livePrice: Double,
        nowMs: Long = System.currentTimeMillis()
    ): AiSignalLifecycleStatus? {
        val plan = snapshot.signalPlan ?: return null
        if (!snapshot.safetyValidation.approved || !livePrice.isFinite() || livePrice <= 0.0) return null

        val current = snapshot.lifecycleStatus
        // Terminal states
        if (current == AiSignalLifecycleStatus.TP2_REACHED ||
            current == AiSignalLifecycleStatus.SL_REACHED ||
            current == AiSignalLifecycleStatus.EXPIRED ||
            current == AiSignalLifecycleStatus.INVALIDATED ||
            current == AiSignalLifecycleStatus.REJECTED
        ) {
            return null
        }

        val isBuy = plan.direction == AiDecision.BUY

        if (current == AiSignalLifecycleStatus.WAITING_FOR_ENTRY) {
            if (nowMs >= snapshot.expiresAtMs) return AiSignalLifecycleStatus.EXPIRED
            val invalidatedBeforeEntry = if (isBuy) livePrice <= plan.stopLoss else livePrice >= plan.stopLoss
            if (invalidatedBeforeEntry) return AiSignalLifecycleStatus.INVALIDATED

            val entryHit = livePrice in plan.entryLow..plan.entryHigh ||
                (isBuy && livePrice <= plan.entryHigh && livePrice > plan.stopLoss) ||
                (!isBuy && livePrice >= plan.entryLow && livePrice < plan.stopLoss)
            if (entryHit) return AiSignalLifecycleStatus.ENTRY_REACHED
            return null
        }

        // Active trade states (ENTRY_REACHED, TP1_REACHED, BREAKEVEN)
        val tp2Hit = if (isBuy) livePrice >= plan.takeProfit2 else livePrice <= plan.takeProfit2
        if (tp2Hit) return AiSignalLifecycleStatus.TP2_REACHED

        val tp1Hit = if (isBuy) livePrice >= plan.takeProfit1 else livePrice <= plan.takeProfit1
        if (tp1Hit && current == AiSignalLifecycleStatus.ENTRY_REACHED) {
            return AiSignalLifecycleStatus.TP1_REACHED
        }

        val slHit = if (isBuy) livePrice <= plan.stopLoss else livePrice >= plan.stopLoss
        if (slHit) return AiSignalLifecycleStatus.SL_REACHED

        // After TP1 is reached, return to entry price indicates Break-Even protection hit
        if (current == AiSignalLifecycleStatus.TP1_REACHED) {
            val beHit = if (isBuy) livePrice <= plan.entryMid else livePrice >= plan.entryMid
            if (beHit) return AiSignalLifecycleStatus.BREAKEVEN
        }

        return null
    }

    /**
     * Checks if an existing AI chart annotation status changed against the latest candle close.
     */
    fun refreshAnnotationStatus(
        ann: AiChartAnnotation,
        latestClose: Double,
        latestHigh: Double,
        latestLow: Double
    ): AiChartAnnotation {
        if (ann.status == com.example.data.model.AiAnnotationStatus.INVALIDATED ||
            ann.status == com.example.data.model.AiAnnotationStatus.BROKEN
        ) return ann

        val lo = ann.effectiveLow ?: return ann
        val hi = ann.effectiveHigh ?: return ann
        val isBull = ann.direction == MarketBias.BULLISH

        val newStatus = when (ann.annotationType) {
            com.example.data.model.AiAnnotationType.ORDER_BLOCK,
            com.example.data.model.AiAnnotationType.FVG -> when {
                isBull && latestClose < lo -> com.example.data.model.AiAnnotationStatus.INVALIDATED
                !isBull && latestClose > hi -> com.example.data.model.AiAnnotationStatus.INVALIDATED
                latestLow <= hi && latestHigh >= lo -> com.example.data.model.AiAnnotationStatus.MITIGATED
                else -> ann.status
            }
            com.example.data.model.AiAnnotationType.BSL,
            com.example.data.model.AiAnnotationType.EQH ->
                if (latestHigh > hi) com.example.data.model.AiAnnotationStatus.BROKEN else ann.status
            com.example.data.model.AiAnnotationType.SSL,
            com.example.data.model.AiAnnotationType.EQL ->
                if (latestLow < lo) com.example.data.model.AiAnnotationStatus.BROKEN else ann.status
            else -> ann.status
        }
        return if (newStatus != ann.status) ann.copy(status = newStatus) else ann
    }
}
