package com.example.domain.engine

import com.example.core.FormatUtils
import com.example.data.model.AssetClass
import com.example.data.model.Candle
import com.example.data.model.MarketBias
import com.example.data.model.MarketQuote
import com.example.data.model.MtfConfig
import com.example.data.model.PdArrayInteraction
import com.example.data.model.EtfRangeVerificationReport
import com.example.data.model.PdArrayZoneClass
import com.example.data.model.PremiumDiscountRange
import com.example.data.model.SafetyCheckItem
import com.example.data.model.SafetyValidationResult
import com.example.data.model.SignalDecision
import com.example.data.model.SignalLifecycleStatus
import com.example.data.model.SmcAnalysisResult
import com.example.data.model.SmcSignalSnapshot
import com.example.data.model.SpreadGuardConfig
import com.example.data.model.StructureEventType
import com.example.data.model.SupportedInstruments
import com.example.data.model.Timeframe
import com.example.data.model.TimeframeRole
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Pure deterministic Technical Safety Validation Layer.
 * Enforces every blocking safety gate before any 3-TF SMC signal can be approved
 * or trigger an Android notification.
 */
object SignalSafetyValidator {

    const val DEFAULT_SIGNAL_EXPIRY_MS = 4 * 60 * 60_000L
    const val MAX_SPREAD_TO_RISK_RATIO = 0.25
    const val MAX_QUOTE_AGE_MS = 120_000L

    fun validate(
        symbol: String,
        config: MtfConfig,
        dtfCandles: List<Candle>,
        etfCandles: List<Candle>,
        cetfCandles: List<Candle>,
        decision: SignalDecision,
        dtfBias: MarketBias,
        etfBias: MarketBias,
        cetfBias: MarketBias,
        htfPdInteraction: PdArrayInteraction?,
        confirmationEventType: StructureEventType?,
        confirmationCandleClosed: Boolean,
        entryLow: Double?,
        entryHigh: Double?,
        entryMid: Double?,
        stopLoss: Double?,
        takeProfit1: Double?,
        takeProfit2: Double?,
        quote: MarketQuote?,
        minRiskReward: Double,
        nowMs: Long = System.currentTimeMillis(),
        recentApprovedEventKeys: Set<String> = emptySet(),
        eventKey: String = "",
        expiresAtMs: Long = nowMs + DEFAULT_SIGNAL_EXPIRY_MS,
        spreadGuard: SpreadGuardConfig = SpreadGuardConfig(),
        etfDealingRange: PremiumDiscountRange? = null,
        confirmationBreakCandleIndex: Int? = null,
        etfVerification: EtfRangeVerificationReport? = null,
        displayedEtfDealingRange: PremiumDiscountRange? = null,
        displayedEtfEq: Double? = null
    ): SafetyValidationResult {
        val checks = mutableListOf<SafetyCheckItem>()
        val inst = SupportedInstruments.bySymbol(symbol)

        // 1. Symbol & Timeframe Hierarchy (DTF > ETF > CETF)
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

        // 2. Market Availability (FX weekend guard)
        val is24x7 = inst.assetClass == AssetClass.CRYPTO || inst.assetClass == AssetClass.DERIV
        val marketOpen = is24x7 || !SessionEngine.isFxWeekendClosed(nowMs)
        checks += SafetyCheckItem(
            name = "Market Availability",
            passed = marketOpen,
            detail = if (marketOpen) "Market open (${inst.assetClass.label})." else "FX/Metals/Indices market closed for weekend.",
            blocking = true
        )

        // 3. Candle Integrity across DTF/ETF/CETF
        val dtfValid = areCandlesValid(dtfCandles) && dtfCandles.count { it.closed } >= 30
        val etfValid = areCandlesValid(etfCandles) && etfCandles.count { it.closed } >= 30
        val cetfValid = areCandlesValid(cetfCandles) && cetfCandles.count { it.closed } >= 30
        checks += SafetyCheckItem(
            name = "Candle Integrity (DTF/ETF/CETF)",
            passed = dtfValid && etfValid && cetfValid,
            detail = if (dtfValid && etfValid && cetfValid) {
                "Valid OHLC history (${dtfCandles.count { it.closed }}/${etfCandles.count { it.closed }}/${cetfCandles.count { it.closed }} closed bars)."
            } else {
                "Corrupt or insufficient closed candle history (DTF=$dtfValid, ETF=$etfValid, CETF=$cetfValid)."
            },
            blocking = true
        )

        // 4. Candle Freshness
        val maxAgeMs = maxAllowedCandleAgeMs(config.entryTf)
        val latestCetfTs = cetfCandles.filter { it.closed }
            .maxOfOrNull { it.closeTimeMs.takeIf { c -> c > 0L } ?: it.openTimeMs }
            ?: cetfCandles.maxOfOrNull { it.closeTimeMs.takeIf { c -> c > 0L } ?: it.openTimeMs }
            ?: 0L
        val ageMs = if (latestCetfTs > 0L) (nowMs - latestCetfTs).coerceAtLeast(0L) else Long.MAX_VALUE
        val fresh = !marketOpen || ageMs <= maxAgeMs
        checks += SafetyCheckItem(
            name = "Candle Freshness",
            passed = fresh,
            detail = if (fresh) {
                "CETF feed fresh (${ageMs / 60_000L}m lag)."
            } else {
                "Stale CETF candle data (${ageMs / 60_000L}m old; max ${maxAgeMs / 60_000L}m)."
            },
            blocking = true
        )

        // Non-actionable decisions never approve a signal
        if (!decision.isActionable) {
            return SafetyValidationResult(
                approved = false,
                checks = checks,
                rejectionReasons = listOf("Decision is ${decision.label} — waiting for full 3-TF confirmation.")
            )
        }

        // 5. Three-timeframe directional agreement
        val expectedBias = if (decision == SignalDecision.BUY) MarketBias.BULLISH else MarketBias.BEARISH
        val dtfAligned = dtfBias == expectedBias
        val etfAligned = etfBias == expectedBias
        val cetfAligned = cetfBias == expectedBias
        checks += SafetyCheckItem(
            name = "3-TF Directional Agreement",
            passed = dtfAligned && etfAligned && cetfAligned,
            detail = "DTF=${dtfBias.label}, ETF=${etfBias.label}, CETF=${cetfBias.label} (expected ${expectedBias.label}).",
            blocking = true
        )

        // 6. ETF Dealing Range & EQ 50% Independent Verification + PD-Array Location
        val expectedZone = if (decision == SignalDecision.BUY) {
            PdArrayZoneClass.DISCOUNT
        } else {
            PdArrayZoneClass.PREMIUM
        }
        val syntheticEtfSmc = etfDealingRange?.let { pd ->
            SmcAnalysisResult(
                symbol = symbol,
                timeframe = pd.timeframe.ifBlank { config.middleTf.code },
                analyzedAtMs = nowMs,
                lastCandleTimeMs = etfCandles.lastOrNull()?.openTimeMs ?: nowMs,
                currentPrice = pd.currentPrice,
                bias = etfBias,
                externalSwings = emptyList(),
                internalSwings = emptyList(),
                structureEvents = emptyList(),
                fvgs = emptyList(),
                orderBlocks = emptyList(),
                liquidityLevels = emptyList(),
                sweeps = emptyList(),
                premiumDiscount = pd,
                displacements = emptyList(),
                consolidation = false,
                summaryExplanation = ""
            )
        }
        val effectiveVerification = etfVerification ?: EtfDealingRangeAuthority.verifyEtfDealingRange(
            symbol = symbol,
            expectedEtfTimeframe = config.middleTf.code,
            expectedBias = etfBias,
            etfSmc = syntheticEtfSmc,
            etfCandles = etfCandles,
            displayedRangeOverride = displayedEtfDealingRange,
            displayedEqOverride = displayedEtfEq
        )
        val etfRangeValid = effectiveVerification.isVerified && SmcDecisionEngine.isValidDealingRange(etfDealingRange)
        val calcEq = effectiveVerification.calculatedEq50 ?: etfDealingRange?.equilibrium

        checks += SafetyCheckItem(
            name = "ETF Dealing Range & EQ 50% Verification",
            passed = etfRangeValid,
            detail = if (etfRangeValid && calcEq != null) {
                "Verified ETF (${config.middleTf.code}) EQ 50%=${FormatUtils.formatPrice(calcEq, symbol)} [${FormatUtils.formatPrice(effectiveVerification.calculatedRangeLow ?: 0.0, symbol)}–${FormatUtils.formatPrice(effectiveVerification.calculatedRangeHigh ?: 0.0, symbol)}]."
            } else {
                effectiveVerification.failureReasons.firstOrNull()
                    ?: "ETF (${config.middleTf.code}) dealing range or EQ 50% verification failed."
            },
            blocking = true
        )

        val pdRef = htfPdInteraction?.pdArray
        val pdFromEtfOnly = pdRef != null && pdRef.sourceRole == TimeframeRole.ETF &&
            (pdRef.timeframe.isBlank() || pdRef.timeframe.equals(config.middleTf.code, ignoreCase = true))
        val pdZoneAgainstEtf = if (etfRangeValid && pdRef != null) {
            EtfDealingRangeAuthority.classifyPdArray(pdRef.lower, pdRef.upper, effectiveVerification)
        } else null
        val pdInsideActiveRange = etfRangeValid && pdRef != null &&
            EtfDealingRangeAuthority.isInsideDealingRange(pdRef.lower, pdRef.upper, effectiveVerification)
        val pdZoneOk = etfRangeValid && pdFromEtfOnly && pdInsideActiveRange && pdRef!!.direction == expectedBias &&
            pdZoneAgainstEtf == expectedZone && pdRef.zoneClassification == expectedZone

        val entryZoneOk = if (etfRangeValid && entryLow != null && entryHigh != null) {
            EtfDealingRangeAuthority.classifyPdArray(entryLow, entryHigh, effectiveVerification) == expectedZone
        } else true

        val latestCetfClose = cetfCandles.filter { it.closed }.lastOrNull()?.close
        val latestCetfZone = if (etfRangeValid && latestCetfClose != null) {
            EtfDealingRangeAuthority.classifyPrice(latestCetfClose, effectiveVerification)
        } else null
        val liveQuotePx = quote?.price?.takeIf { it.isFinite() && it > 0.0 }
        val liveQuoteZone = if (etfRangeValid && liveQuotePx != null) {
            EtfDealingRangeAuthority.classifyPrice(liveQuotePx, effectiveVerification)
        } else null
        val latestPriceOk = (latestCetfZone == null || latestCetfZone == expectedZone) &&
            (liveQuoteZone == null || liveQuoteZone == expectedZone)

        val confirmCandleIdx = confirmationBreakCandleIndex ?: htfPdInteraction?.candleIndex
        val confirmCandle = confirmCandleIdx?.let { cetfCandles.getOrNull(it) }
        val confirmInsidePd = pdRef != null &&
            htfPdInteraction != null &&
            confirmCandle != null &&
            confirmCandle.closed &&
            htfPdInteraction.candleIndex == confirmCandleIdx &&
            confirmCandle.low <= pdRef.upper &&
            confirmCandle.high >= pdRef.lower

        checks += SafetyCheckItem(
            name = "ETF P/D Rule & ETF PD-Array",
            passed = pdZoneOk && entryZoneOk && latestPriceOk && confirmInsidePd,
            detail = when {
                !etfRangeValid ->
                    effectiveVerification.failureReasons.firstOrNull()
                        ?: "Missing or invalid ETF (${config.middleTf.code}) dealing range for 50% equilibrium."
                pdRef == null || !pdFromEtfOnly || pdRef.direction != expectedBias ->
                    "No valid ETF (${config.middleTf.code}) PD array interaction. DTF/CETF arrays do not qualify."
                !pdInsideActiveRange ->
                    "Rejected: ${pdRef.sourceRole.code} ${pdRef.type.label} [${FormatUtils.formatPrice(pdRef.lower, symbol)}–${FormatUtils.formatPrice(pdRef.upper, symbol)}] is outside active ETF dealing range [${FormatUtils.formatPrice(effectiveVerification.calculatedRangeLow ?: 0.0, symbol)}–${FormatUtils.formatPrice(effectiveVerification.calculatedRangeHigh ?: 0.0, symbol)}]."
                !pdZoneOk ->
                    "Rejected: ${pdRef.sourceRole.code} ${pdRef.type.label} (${pdZoneAgainstEtf?.label ?: pdRef.zoneClassification?.label ?: "Unclassified"}) violates ETF ${expectedZone.label} rule (EQ ${FormatUtils.formatPrice(calcEq ?: 0.0, symbol)})."
                !entryZoneOk ->
                    "Rejected: Trade entry zone violates ETF ${expectedZone.label} rule (EQ ${FormatUtils.formatPrice(calcEq ?: 0.0, symbol)})."
                !latestPriceOk -> {
                    val offendingPx = if (liveQuoteZone != null && liveQuoteZone != expectedZone) liveQuotePx!! else latestCetfClose!!
                    val offendingZone = if (liveQuoteZone != null && liveQuoteZone != expectedZone) liveQuoteZone else latestCetfZone
                    "Rejected: Current price (${FormatUtils.formatPrice(offendingPx, symbol)}) is in ETF ${offendingZone?.label ?: "invalid"} (50% EQ ${FormatUtils.formatPrice(calcEq ?: 0.0, symbol)}); ${decision.label} requires price in ETF ${expectedZone.label}."
                }
                !confirmInsidePd ->
                    "Rejected: CETF confirmation candle did not occur inside qualifying ${pdRef.sourceRole.code} ${pdRef.type.label}."
                else ->
                    "CETF confirmation candle inside ${pdRef.sourceRole.code} (${pdRef.timeframe}) ${pdRef.type.label} [${expectedZone.label} · ${FormatUtils.formatPrice(pdRef.lower, symbol)}–${FormatUtils.formatPrice(pdRef.upper, symbol)}]."
            },
            blocking = true
        )

        // 7. Closed-Candle Confirmation Event (Strictly CHoCH or MSS — NEVER BOS alone)
        val isChochOrMss = confirmationEventType == StructureEventType.CHOCH || confirmationEventType == StructureEventType.MSS
        val confOk = isChochOrMss && confirmationCandleClosed
        checks += SafetyCheckItem(
            name = "CETF Closed-Candle CHoCH/MSS",
            passed = confOk,
            detail = when {
                confirmationEventType == StructureEventType.BOS ->
                    "Rejected: BOS alone never qualifies as final CETF confirmation — requires CHoCH or MSS."
                !isChochOrMss ->
                    "Missing confirmed ${expectedBias.label} CHoCH or MSS on ${config.entryTf.code}."
                !confirmationCandleClosed ->
                    "Confirmation ${confirmationEventType.label} occurred on an unclosed candle — wait for candle close."
                else ->
                    "Confirmed closed-candle ${expectedBias.label} ${confirmationEventType.label} on ${config.entryTf.code}."
            },
            blocking = true
        )

        // 8. Entry / SL / TP Ordering & Instrument Tick-Size Precision
        val eMid = entryMid ?: if (entryLow != null && entryHigh != null) (entryLow + entryHigh) / 2.0 else null
        val sl = stopLoss
        val tp1 = takeProfit1
        val tp2 = takeProfit2
        val allFinite = listOfNotNull(eMid, sl, tp1, tp2).size == 4 &&
            listOf(eMid!!, sl!!, tp1!!, tp2!!).all { it.isFinite() && it > 0.0 }
        val entryRangeFinite = entryLow != null && entryHigh != null &&
            entryLow.isFinite() && entryHigh.isFinite() &&
            entryLow > 0.0 && entryHigh >= entryLow &&
            eMid != null && eMid in entryLow..entryHigh

        val orderingOk = allFinite && entryRangeFinite && when (decision) {
            SignalDecision.BUY -> sl!! < eMid!! && tp1!! > eMid && tp2!! >= tp1
            SignalDecision.SELL -> sl!! > eMid!! && tp1!! < eMid && tp2!! <= tp1
            else -> false
        }
        val tickMin = estimateMinTick(symbol, eMid ?: 1.0)
        val tickAligned = allFinite && listOf(eMid!!, sl!!, tp1!!, tp2!!).all { isTickAligned(it, tickMin) }
        val riskDist = if (allFinite) abs(eMid!! - sl!!) else 0.0
        val riskWideEnough = allFinite && riskDist >= tickMin * 2.0

        checks += SafetyCheckItem(
            name = "Entry / SL / TP Ordering & Tick Size",
            passed = allFinite && orderingOk && riskWideEnough && tickAligned,
            detail = when {
                !allFinite -> "Missing or non-finite Entry / SL / TP1 / TP2 levels."
                !orderingOk -> "Invalid ${decision.label} level ordering: E=${FormatUtils.formatPrice(eMid!!, symbol)}, SL=${FormatUtils.formatPrice(sl!!, symbol)}, TP1=${FormatUtils.formatPrice(tp1!!, symbol)}, TP2=${FormatUtils.formatPrice(tp2!!, symbol)}."
                !riskWideEnough -> "Stop loss distance too narrow relative to instrument tick size ($tickMin)."
                !tickAligned -> "Prices must conform to instrument tick size ($tickMin)."
                else -> "Valid ${decision.label} geometry (tick $tickMin)."
            },
            blocking = true
        )

        // 9. Independent Risk-to-Reward Calculation
        val rr1 = if (allFinite && riskDist > 0.0) abs(tp1!! - eMid!!) / riskDist else null
        val rr2 = if (allFinite && riskDist > 0.0) abs(tp2!! - eMid!!) / riskDist else null
        val rrOk = rr2 != null && rr2 >= minRiskReward
        checks += SafetyCheckItem(
            name = "Risk/Reward (>= ${FormatUtils.formatRatio(minRiskReward)})",
            passed = rrOk,
            detail = if (rr1 != null && rr2 != null) {
                "TP1=${FormatUtils.formatRatio(rr1)} · TP2=${FormatUtils.formatRatio(rr2)}"
            } else {
                "Unable to calculate R:R from supplied levels."
            },
            blocking = true
        )

        // 10. Spread Relative to Risk Guard
        val maxQuoteAgeMs = spreadGuard.effectiveMaxQuoteAgeMs
        val maxSpreadRatio = spreadGuard.effectiveMaxSpreadRatio
        val maxSpreadPctInt = (maxSpreadRatio * 100.0).toInt()
        val customSpread = spreadGuard.customSpreadFor(symbol)
        val quoteAgeMs = quote?.updatedAtMs?.let { nowMs - it }
        val quoteFresh = quote != null &&
            quote.symbol.equals(symbol, ignoreCase = true) &&
            quote.updatedAtMs > 0L && quoteAgeMs != null &&
            quoteAgeMs in 0L..maxQuoteAgeMs
        val bid = quote?.bid?.takeIf { it.isFinite() && it > 0.0 }
        val ask = quote?.ask?.takeIf { it.isFinite() && it > 0.0 }
        val quotePrice = quote?.price?.takeIf { it.isFinite() && it > 0.0 }
        val liveSpread = customSpread ?: if (bid != null && ask != null && ask >= bid) ask - bid else null
        val quoteGeometryOk = if (customSpread != null) {
            quotePrice != null
        } else {
            bid != null && ask != null && quotePrice != null && ask > bid && quotePrice in bid..ask
        }
        val spreadRatio = if (liveSpread != null && riskDist > 0.0) liveSpread / riskDist else Double.POSITIVE_INFINITY
        val spreadOk = quoteFresh && quoteGeometryOk && liveSpread != null &&
            liveSpread > 0.0 && spreadRatio <= maxSpreadRatio
        val spreadSourceLabel = if (customSpread != null) "Custom spread" else "Spread"
        checks += SafetyCheckItem(
            name = "Live Quote & Spread Guard",
            passed = spreadOk,
            detail = when {
                !quoteFresh -> "Missing, mismatched, or stale quote (must be <= ${spreadGuard.maxQuoteAgeSec}s old)."
                !quoteGeometryOk || liveSpread == null -> "Valid live bid/ask quote required to verify spread."
                spreadOk -> "$spreadSourceLabel ${FormatUtils.formatPrice(liveSpread, symbol)} (${(spreadRatio * 100).toInt()}% of risk; limit $maxSpreadPctInt%)."
                else -> "$spreadSourceLabel ${FormatUtils.formatPrice(liveSpread, symbol)} exceeds $maxSpreadPctInt% of risk (${(spreadRatio * 100).toInt()}%)."
            },
            blocking = spreadGuard.enabled
        )

        // 11. Duplicate Event Prevention
        val isDuplicate = eventKey.isNotBlank() && eventKey in recentApprovedEventKeys
        checks += SafetyCheckItem(
            name = "Duplicate-Event Prevention",
            passed = !isDuplicate,
            detail = if (!isDuplicate) "Distinct CETF confirmation event." else "Alert already sent for this exact CETF confirmation event.",
            blocking = true
        )

        // 12. Signal Expiry Window
        val expiryDurationMs = expiresAtMs - nowMs
        val notExpired = expiryDurationMs in 1L..DEFAULT_SIGNAL_EXPIRY_MS
        checks += SafetyCheckItem(
            name = "Signal Expiry Window",
            passed = notExpired,
            detail = if (notExpired) "Active (${expiryDurationMs / 60_000L}m remaining)." else "Signal expired or invalid expiry window.",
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

    fun buildEventKey(
        symbol: String,
        config: MtfConfig,
        eventType: StructureEventType,
        eventTimestampMs: Long
    ): String = "${symbol.uppercase()}|${config.directionTf.code}|${config.middleTf.code}|${config.entryTf.code}|${eventType.name}|$eventTimestampMs"

    fun buildSignalFingerprint(
        symbol: String,
        direction: SignalDecision,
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

    fun estimateMinTick(symbol: String, price: Double): Double {
        val up = symbol.uppercase()
        return when {
            up.contains("JPY") -> 0.001
            up.length == 6 && !up.contains("XAU") && !up.contains("XAG") -> 0.00001
            up.contains("XAU") -> 0.01
            up.contains("XAG") -> 0.001
            up.contains("STEP") -> 0.1
            up.startsWith("V") || up.contains("BOOM") || up.contains("CRASH") -> 0.01
            price >= 1000.0 -> 0.1
            price >= 10.0 -> 0.01
            else -> 0.0001
        }
    }

    fun roundToTick(price: Double, symbol: String): Double {
        val tick = estimateMinTick(symbol, abs(price).coerceAtLeast(0.0001))
        if (!price.isFinite() || tick <= 0.0) return price
        return (price / tick).roundToLong() * tick
    }

    private fun isTickAligned(price: Double, tick: Double): Boolean {
        if (!price.isFinite() || tick <= 0.0) return false
        val scaled = price / tick
        return abs(scaled - scaled.roundToLong()) <= 1e-3
    }

    /**
     * Evaluates live price transitions for an approved deterministic SMC signal:
     * WAITING_FOR_ENTRY -> ENTRY_REACHED -> TP1_REACHED (-> BREAKEVEN) -> TP2_REACHED / SL_REACHED / EXPIRED.
     */
    fun evaluateLifecycleTransition(
        snapshot: SmcSignalSnapshot,
        livePrice: Double,
        nowMs: Long = System.currentTimeMillis()
    ): SignalLifecycleStatus? {
        val plan = snapshot.signalPlan ?: return null
        if (!snapshot.safetyValidation.approved || !livePrice.isFinite() || livePrice <= 0.0) return null

        val current = snapshot.lifecycleStatus
        if (current == SignalLifecycleStatus.TP2_REACHED ||
            current == SignalLifecycleStatus.SL_REACHED ||
            current == SignalLifecycleStatus.EXPIRED ||
            current == SignalLifecycleStatus.INVALIDATED ||
            current == SignalLifecycleStatus.REJECTED
        ) {
            return null
        }

        val isBuy = plan.direction == SignalDecision.BUY

        if (current == SignalLifecycleStatus.WAITING_FOR_ENTRY) {
            if (nowMs >= snapshot.expiresAtMs) return SignalLifecycleStatus.EXPIRED
            val invalidatedBeforeEntry = if (isBuy) livePrice <= plan.stopLoss else livePrice >= plan.stopLoss
            if (invalidatedBeforeEntry) return SignalLifecycleStatus.INVALIDATED

            val entryHit = livePrice in plan.entryLow..plan.entryHigh ||
                (isBuy && livePrice <= plan.entryHigh && livePrice > plan.stopLoss) ||
                (!isBuy && livePrice >= plan.entryLow && livePrice < plan.stopLoss)
            if (entryHit) return SignalLifecycleStatus.ENTRY_REACHED
            return null
        }

        val tp2Hit = if (isBuy) livePrice >= plan.takeProfit2 else livePrice <= plan.takeProfit2
        if (tp2Hit) return SignalLifecycleStatus.TP2_REACHED

        val tp1Hit = if (isBuy) livePrice >= plan.takeProfit1 else livePrice <= plan.takeProfit1
        if (tp1Hit && current == SignalLifecycleStatus.ENTRY_REACHED) {
            return SignalLifecycleStatus.TP1_REACHED
        }

        val slHit = if (isBuy) livePrice <= plan.stopLoss else livePrice >= plan.stopLoss
        if (slHit) return SignalLifecycleStatus.SL_REACHED

        if (current == SignalLifecycleStatus.TP1_REACHED) {
            val beHit = if (isBuy) livePrice <= plan.entryMid else livePrice >= plan.entryMid
            if (beHit) return SignalLifecycleStatus.BREAKEVEN
        }

        return null
    }
}
