package com.example.domain.engine

import com.example.core.FormatUtils
import com.example.data.model.EtfRangeVerificationReport
import com.example.data.model.Candle
import com.example.data.model.HtfPdArrayRef
import com.example.data.model.MarketBias
import com.example.data.model.MarketQuote
import com.example.data.model.MitigationStatus
import com.example.data.model.MtfConfig
import com.example.data.model.PdArrayInteraction
import com.example.data.model.PdArrayType
import com.example.data.model.PdArrayZoneClass
import com.example.data.model.PremiumDiscountRange
import com.example.data.model.SafetyCheckItem
import com.example.data.model.SafetyValidationResult
import com.example.data.model.SessionLevelSet
import com.example.data.model.SignalDecision
import com.example.data.model.SignalLifecycleStatus
import com.example.data.model.SignalTimeframeSummary
import com.example.data.model.SmcAnalysisResult
import com.example.data.model.SmcConfig
import com.example.data.model.SmcSignalPlan
import com.example.data.model.SmcSignalSnapshot
import com.example.data.model.SpreadGuardConfig
import com.example.data.model.StructureEvent
import com.example.data.model.StructureEventType
import com.example.data.model.StructureTier
import com.example.data.model.SwingType
import com.example.data.model.TimeframeRole
import com.example.data.model.VerificationStatus
import kotlin.math.abs

/**
 * Single authoritative deterministic Three-Timeframe SMC Decision Engine.
 * Used identically across Open Chart, Market Scanner, Foreground Sentinel Service,
 * and WorkManager Background Worker.
 *
 * Non-negotiable decision rules (DTF -> ETF -> CETF):
 * 1. DTF establishes directional bias (BULLISH or BEARISH). DTF dealing range is NEVER used
 *    to classify ETF PD arrays as Premium or Discount.
 * 2. ETF agrees with DTF bias and independently provides a confirmed, chronologically ordered,
 *    non-invalidated ETF dealing range and exact unrounded 50% equilibrium.
 *    - BUY requires bullish ETF PD array strictly in ETF Discount (upper < ETF 50% eq).
 *    - SELL requires bearish ETF PD array strictly in ETF Premium (lower > ETF 50% eq).
 *    - Arrays at 50% equilibrium or crossing equilibrium are rejected.
 * 3. Qualifying PD arrays originate strictly from ETF (OB, FVG, IFVG, BB, RB).
 * 4. Price must interact with a qualifying ETF array before CETF prints a closed-candle external
 *    CHoCH or MSS in the same direction (BOS alone never qualifies; unfinished candles never qualify).
 * 5. Confirmation may occur outside the ETF array; CETF-local arrays never qualify.
 * 6. Each distinct qualifying CETF confirmation event generates exactly ONE event key / alert.
 */
object SmcDecisionEngine {

    private const val MAX_CONFIRMATION_AGE_BARS = 18
    private const val MAX_INTERACTION_LOOKBACK_BARS = 24

    fun isValidHierarchy(config: MtfConfig): Boolean =
        config.directionTf.rank > config.middleTf.rank && config.middleTf.rank > config.entryTf.rank

    fun isDtfEtfAligned(dtfBias: MarketBias, etfBias: MarketBias): Boolean =
        (dtfBias == MarketBias.BULLISH && etfBias == MarketBias.BULLISH) ||
            (dtfBias == MarketBias.BEARISH && etfBias == MarketBias.BEARISH)

    fun isValidDealingRange(pd: PremiumDiscountRange?): Boolean =
        pd != null &&
            pd.isValidBounds &&
            pd.highConfirmed &&
            pd.lowConfirmed &&
            !pd.invalidated

    /**
     * Classifies a PD array using its actual [lower, upper] boundaries against the supplied
     * dealing range's 50% equilibrium.
     */
    fun classifyPdArrayZone(
        lower: Double,
        upper: Double,
        dealingRange: PremiumDiscountRange?,
        symbol: String = ""
    ): PdArrayZoneClass? {
        if (!isValidDealingRange(dealingRange)) return null
        val range = dealingRange!!
        val eq = EtfDealingRangeAuthority.calculateEquilibriumUnrounded(range.swingHigh, range.swingLow)
        val tolerance = if (symbol.isNotBlank()) {
            EtfDealingRangeAuthority.eqToleranceFor(symbol, eq)
        } else {
            maxOf((range.swingHigh - range.swingLow) * 1e-6, 1e-9)
        }
        return EtfDealingRangeAuthority.classifyPdArrayBounds(lower, upper, eq, tolerance)
    }

    /**
     * Classifies a single price point strictly against the supplied dealing range's 50% equilibrium.
     */
    fun classifyPriceZone(
        price: Double,
        dealingRange: PremiumDiscountRange?,
        symbol: String = ""
    ): PdArrayZoneClass? {
        if (!isValidDealingRange(dealingRange)) return null
        val range = dealingRange!!
        if (!price.isFinite() || price <= 0.0) return null
        val eq = EtfDealingRangeAuthority.calculateEquilibriumUnrounded(range.swingHigh, range.swingLow)
        val eps = if (symbol.isNotBlank()) {
            EtfDealingRangeAuthority.eqToleranceFor(symbol, eq)
        } else {
            maxOf((range.swingHigh - range.swingLow) * 1e-6, 1e-9)
        }
        return when {
            price < eq - eps -> PdArrayZoneClass.DISCOUNT
            price > eq + eps -> PdArrayZoneClass.PREMIUM
            else -> PdArrayZoneClass.EQUILIBRIUM
        }
    }

    fun buildCandleCloseFingerprint(
        symbol: String,
        config: MtfConfig,
        dtfClosed: List<Candle>,
        etfClosed: List<Candle>,
        cetfClosed: List<Candle>
    ): String {
        val d = dtfClosed.lastOrNull()?.openTimeMs ?: 0L
        val e = etfClosed.lastOrNull()?.openTimeMs ?: 0L
        val c = cetfClosed.lastOrNull()?.openTimeMs ?: 0L
        return "${symbol.uppercase()}|${config.directionTf.code}:$d|${config.middleTf.code}:$e|${config.entryTf.code}:$c"
    }

    private data class PdExtractionResult(
        val qualifying: List<HtfPdArrayRef>,
        val disqualified: List<Pair<HtfPdArrayRef, String>>
    )

    /**
     * Extracts valid unmitigated/partially mitigated PD arrays strictly from ETF
     * that satisfy the verified ETF dealing range's Premium/Discount rule.
     */
    fun extractHtfPdArrays(
        direction: MarketBias,
        dtfSmc: SmcAnalysisResult,
        etfSmc: SmcAnalysisResult,
        etfReport: EtfRangeVerificationReport? = null,
        etfCandles: List<Candle> = emptyList()
    ): List<HtfPdArrayRef> =
        extractHtfPdArraysWithDiagnostics(direction, dtfSmc, etfSmc, etfReport, etfCandles).qualifying

    private fun extractHtfPdArraysWithDiagnostics(
        direction: MarketBias,
        dtfSmc: SmcAnalysisResult,
        etfSmc: SmcAnalysisResult,
        etfReport: EtfRangeVerificationReport? = null,
        etfCandles: List<Candle> = emptyList()
    ): PdExtractionResult {
        if (direction != MarketBias.BULLISH && direction != MarketBias.BEARISH) {
            return PdExtractionResult(emptyList(), emptyList())
        }
        val requiredZone = if (direction == MarketBias.BULLISH) {
            PdArrayZoneClass.DISCOUNT
        } else {
            PdArrayZoneClass.PREMIUM
        }
        val verifiedReport = etfReport ?: EtfDealingRangeAuthority.verifyEtfDealingRange(
            symbol = etfSmc.symbol,
            expectedEtfTimeframe = etfSmc.timeframe,
            expectedBias = direction,
            etfSmc = etfSmc
        )
        if (!verifiedReport.isVerified) {
            return PdExtractionResult(emptyList(), emptyList())
        }
        val calcEq = verifiedReport.calculatedEq50 ?: return PdExtractionResult(emptyList(), emptyList())
        val calcHigh = verifiedReport.calculatedRangeHigh ?: return PdExtractionResult(emptyList(), emptyList())
        val calcLow = verifiedReport.calculatedRangeLow ?: return PdExtractionResult(emptyList(), emptyList())

        val qualifying = mutableListOf<HtfPdArrayRef>()
        val disqualified = mutableListOf<Pair<HtfPdArrayRef, String>>()

        fun addCandidate(
            role: TimeframeRole,
            tf: String,
            rawId: String,
            type: PdArrayType,
            lowerRaw: Double,
            upperRaw: Double,
            originIndex: Int,
            timestampMs: Long,
            mitigation: MitigationStatus
        ) {
            if (mitigation == MitigationStatus.MITIGATED) return
            val boundariesValid = lowerRaw.isFinite() && upperRaw.isFinite() &&
                lowerRaw > 0.0 && upperRaw > lowerRaw
            val lo = lowerRaw
            val hi = upperRaw
            val etfZone = if (boundariesValid) {
                EtfDealingRangeAuthority.classifyPdArray(lo, hi, verifiedReport)
            } else null
            val ref = HtfPdArrayRef(
                id = "${role.code}_$rawId",
                type = type,
                sourceRole = role,
                timeframe = tf,
                direction = direction,
                lower = lo,
                upper = hi,
                timestampMs = timestampMs,
                mitigation = mitigation,
                zoneClassification = etfZone,
                etfEquilibrium = calcEq,
                etfSwingHigh = calcHigh,
                etfSwingLow = calcLow
            )

            // DTF never supplies or qualifies ETF PD arrays
            if (role != TimeframeRole.ETF) {
                val locText = etfZone?.label ?: "Unclassified"
                disqualified += ref to "${role.code} ($tf) ${type.label} in ETF $locText cannot substitute for a qualifying ETF (${etfSmc.timeframe}) ${requiredZone.label} PD array."
                return
            }

            if (!boundariesValid) {
                disqualified += ref to "ETF (${etfSmc.timeframe}) ${type.label} has missing, non-finite, or inverted price boundaries [$lo–$hi] — rejected."
                return
            }

            if (!tf.equals(etfSmc.timeframe, ignoreCase = true)) {
                disqualified += ref to "ETF ${type.label} origin timeframe $tf does not match ETF analysis timeframe ${etfSmc.timeframe} — rejected."
                return
            }
            if (etfCandles.isNotEmpty()) {
                val originCandle = etfCandles.getOrNull(originIndex)
                if (originCandle == null || !originCandle.closed || originCandle.openTimeMs != timestampMs) {
                    disqualified += ref to "ETF ${type.label} origin index/time is not grounded in a closed candle on ETF ${etfSmc.timeframe} — rejected."
                    return
                }
            }

            val insideActiveRange = EtfDealingRangeAuthority.isInsideDealingRange(lo, hi, verifiedReport)
            if (!insideActiveRange) {
                disqualified += ref to "ETF (${etfSmc.timeframe}) ${type.label} [${FormatUtils.formatPrice(lo, etfSmc.symbol)}–${FormatUtils.formatPrice(hi, etfSmc.symbol)}] lies outside the active ETF dealing range [${FormatUtils.formatPrice(calcLow, etfSmc.symbol)}–${FormatUtils.formatPrice(calcHigh, etfSmc.symbol)}] — rejected."
                return
            }

            when (etfZone) {
                requiredZone -> qualifying += ref
                null -> disqualified += ref to "ETF (${etfSmc.timeframe}) ${type.label} rejected: ETF dealing range verification failed."
                PdArrayZoneClass.CROSSING_EQUILIBRIUM -> disqualified += ref to "ETF (${etfSmc.timeframe}) ${type.label} [${FormatUtils.formatPrice(lo, etfSmc.symbol)}–${FormatUtils.formatPrice(hi, etfSmc.symbol)}] crosses ETF 50% equilibrium (${FormatUtils.formatPrice(calcEq, etfSmc.symbol)}) — rejected."
                PdArrayZoneClass.EQUILIBRIUM -> disqualified += ref to "ETF (${etfSmc.timeframe}) ${type.label} lies on/touches ETF 50% equilibrium (${FormatUtils.formatPrice(calcEq, etfSmc.symbol)}) — rejected."
                else -> disqualified += ref to "ETF (${etfSmc.timeframe}) ${type.label} is in ETF ${etfZone.label} (50% EQ ${FormatUtils.formatPrice(calcEq, etfSmc.symbol)}), must be strictly in ETF ${requiredZone.label} for ${direction.label} setups."
            }
        }

        // Only collect ETF-originating PD arrays as candidates (DTF recorded strictly in disqualified diagnostics)
        etfSmc.activeOrderBlocks.filter { it.direction == direction }.forEach { ob ->
            addCandidate(TimeframeRole.ETF, etfSmc.timeframe, ob.id, PdArrayType.ORDER_BLOCK, ob.lower, ob.upper, ob.originIndex, ob.timestampMs, ob.mitigation)
        }
        etfSmc.unmitigatedFvgs.filter { it.direction == direction }.forEach { fvg ->
            val fvgType = if (fvg.isInversion) PdArrayType.INVERSION_FVG else PdArrayType.FVG
            addCandidate(TimeframeRole.ETF, etfSmc.timeframe, fvg.id, fvgType, fvg.lower, fvg.upper, fvg.formationIndex, fvg.timestampMs, fvg.mitigation)
        }
        etfSmc.activeBreakerBlocks.filter { it.direction == direction }.forEach { bb ->
            addCandidate(TimeframeRole.ETF, etfSmc.timeframe, bb.id, PdArrayType.BREAKER_BLOCK, bb.lower, bb.upper, bb.originIndex, bb.timestampMs, bb.mitigation)
        }
        etfSmc.activeRejectionBlocks.filter { it.direction == direction }.forEach { rb ->
            addCandidate(TimeframeRole.ETF, etfSmc.timeframe, rb.id, PdArrayType.REJECTION_BLOCK, rb.lower, rb.upper, rb.originIndex, rb.timestampMs, rb.mitigation)
        }

        dtfSmc.activeOrderBlocks.filter { it.direction == direction }.forEach { ob ->
            addCandidate(TimeframeRole.DTF, dtfSmc.timeframe, ob.id, PdArrayType.ORDER_BLOCK, ob.lower, ob.upper, ob.originIndex, ob.timestampMs, ob.mitigation)
        }
        dtfSmc.unmitigatedFvgs.filter { it.direction == direction }.forEach { fvg ->
            val fvgType = if (fvg.isInversion) PdArrayType.INVERSION_FVG else PdArrayType.FVG
            addCandidate(TimeframeRole.DTF, dtfSmc.timeframe, fvg.id, fvgType, fvg.lower, fvg.upper, fvg.formationIndex, fvg.timestampMs, fvg.mitigation)
        }
        dtfSmc.activeBreakerBlocks.filter { it.direction == direction }.forEach { bb ->
            addCandidate(TimeframeRole.DTF, dtfSmc.timeframe, bb.id, PdArrayType.BREAKER_BLOCK, bb.lower, bb.upper, bb.originIndex, bb.timestampMs, bb.mitigation)
        }
        dtfSmc.activeRejectionBlocks.filter { it.direction == direction }.forEach { rb ->
            addCandidate(TimeframeRole.DTF, dtfSmc.timeframe, rb.id, PdArrayType.REJECTION_BLOCK, rb.lower, rb.upper, rb.originIndex, rb.timestampMs, rb.mitigation)
        }

        return PdExtractionResult(qualifying = qualifying, disqualified = disqualified)
    }

    /**
     * Explicit deterministic ranking priority when multiple qualifying ETF PD arrays overlap the
     * CETF confirmation candle:
     * 1. Strictly ETF-originating arrays before any diagnostic DTF ref.
     * 2. Unmitigated (fresh) arrays before partially mitigated arrays.
     * 3. Institutional array hierarchy: OB -> BB -> FVG -> IFVG -> RB.
     * 4. Closest midpoint to the CETF confirmation candle close.
     * 5. Most recently formed array (highest timestampMs).
     * 6. Lexicographical ID tie-breaker for 100% deterministic repeatability.
     */
    fun pdArrayTypePriority(type: PdArrayType): Int = when (type) {
        PdArrayType.ORDER_BLOCK -> 0
        PdArrayType.BREAKER_BLOCK -> 1
        PdArrayType.FVG -> 2
        PdArrayType.INVERSION_FVG -> 3
        PdArrayType.REJECTION_BLOCK -> 4
    }

    fun selectDeterministicPdArray(
        candidates: List<HtfPdArrayRef>,
        referenceClose: Double
    ): HtfPdArrayRef = candidates.sortedWith(
        compareBy<HtfPdArrayRef>(
            { it.sourceRole != TimeframeRole.ETF },
            { if (it.mitigation == MitigationStatus.UNMITIGATED) 0 else 1 },
            { pdArrayTypePriority(it.type) },
            { abs(referenceClose - it.midpoint) },
            { -it.timestampMs },
            { it.id }
        )
    ).first()

    /**
     * Checks whether the specified closed CETF confirmation/break candle at [confirmationCandleIndex]
     * occurred inside/overlapped one of the qualifying HTF PD arrays.
     * Earlier interactions do NOT substitute for the confirmation candle itself occurring inside the array.
     */
    fun findHtfPdArrayInteraction(
        htfPdArrays: List<HtfPdArrayRef>,
        cetfClosed: List<Candle>,
        confirmationCandleIndex: Int = cetfClosed.lastIndex
    ): PdArrayInteraction? {
        if (htfPdArrays.isEmpty() || cetfClosed.isEmpty()) return null
        val c = cetfClosed.getOrNull(confirmationCandleIndex) ?: return null
        if (!c.closed) return null
        val matches = htfPdArrays.filter { pd ->
            pd.isHigherTimeframe &&
                pd.timestampMs <= c.closeTimeMs &&
                c.low <= pd.upper &&
                c.high >= pd.lower
        }
        if (matches.isEmpty()) return null
        val chosen = selectDeterministicPdArray(matches, c.close)
        return PdArrayInteraction(
            pdArray = chosen,
            candleIndex = confirmationCandleIndex,
            candleTimestampMs = c.openTimeMs,
            candleLow = c.low,
            candleHigh = c.high,
            candleClose = c.close
        )
    }

    private fun findEarlierPdArrayInteraction(
        htfPdArrays: List<HtfPdArrayRef>,
        cetfClosed: List<Candle>,
        beforeCandleIndex: Int
    ): PdArrayInteraction? {
        if (htfPdArrays.isEmpty() || cetfClosed.isEmpty() || beforeCandleIndex <= 0) return null
        val endIdx = (beforeCandleIndex - 1).coerceIn(0, cetfClosed.lastIndex)
        val startIdx = (endIdx - MAX_INTERACTION_LOOKBACK_BARS).coerceAtLeast(0)
        for (i in endIdx downTo startIdx) {
            val c = cetfClosed[i]
            if (!c.closed) continue
            val matches = htfPdArrays.filter { pd ->
                pd.isHigherTimeframe &&
                    pd.timestampMs <= c.closeTimeMs &&
                    c.low <= pd.upper &&
                    c.high >= pd.lower
            }
            if (matches.isNotEmpty()) {
                val chosen = selectDeterministicPdArray(matches, c.close)
                return PdArrayInteraction(
                    pdArray = chosen,
                    candleIndex = i,
                    candleTimestampMs = c.openTimeMs,
                    candleLow = c.low,
                    candleHigh = c.high,
                    candleClose = c.close
                )
            }
        }
        return null
    }

    /**
     * Evaluates closed candles on all three timeframes through the single unified SMC engine.
     */
    fun evaluate(
        symbol: String,
        config: MtfConfig,
        dtfCandles: List<Candle>,
        etfCandles: List<Candle>,
        cetfCandles: List<Candle>,
        smcConfig: SmcConfig = SmcConfig(),
        quote: MarketQuote? = null,
        sessionLevels: SessionLevelSet? = null,
        recentApprovedEventKeys: Set<String> = emptySet(),
        nowMs: Long = System.currentTimeMillis(),
        spreadGuard: SpreadGuardConfig = SpreadGuardConfig()
    ): SmcSignalSnapshot {
        val dtfClosed = EtfDealingRangeAuthority.normalizeCandles(dtfCandles).filter { it.closed }
        val etfClosed = EtfDealingRangeAuthority.normalizeCandles(etfCandles).filter { it.closed }
        val cetfClosed = EtfDealingRangeAuthority.normalizeCandles(cetfCandles).filter { it.closed }

        val mergedSessions = sessionLevels ?: run {
            val dS = SessionEngine.computeSessionLevels(dtfClosed, nowMs = nowMs)
            val eS = SessionEngine.computeSessionLevels(etfClosed, nowMs = nowMs)
            eS.copy(
                previousDayHigh = eS.previousDayHigh ?: dS.previousDayHigh,
                previousDayLow = eS.previousDayLow ?: dS.previousDayLow,
                previousWeekHigh = eS.previousWeekHigh ?: dS.previousWeekHigh,
                previousWeekLow = eS.previousWeekLow ?: dS.previousWeekLow
            )
        }

        val dtfSmc = SmcEngine.analyze(symbol, config.directionTf.code, dtfClosed, smcConfig, nowMs, mergedSessions)
        val etfSmc = SmcEngine.analyze(symbol, config.middleTf.code, etfClosed, smcConfig, nowMs, mergedSessions)
        val cetfSmc = SmcEngine.analyze(symbol, config.entryTf.code, cetfClosed, smcConfig, nowMs, mergedSessions)

        return evaluateAnalyzed(
            symbol = symbol,
            config = config,
            dtfCandles = dtfClosed,
            etfCandles = etfClosed,
            cetfCandles = cetfClosed,
            dtfSmc = dtfSmc,
            etfSmc = etfSmc,
            cetfSmc = cetfSmc,
            quote = quote,
            recentApprovedEventKeys = recentApprovedEventKeys,
            nowMs = nowMs,
            spreadGuard = spreadGuard
        )
    }

    /**
     * Core decision evaluator operating on already-computed SmcAnalysisResult instances.
     * Ensures zero duplication between chart display, scanner, and background monitor.
     */
    fun evaluateAnalyzed(
        symbol: String,
        config: MtfConfig,
        dtfCandles: List<Candle>,
        etfCandles: List<Candle>,
        cetfCandles: List<Candle>,
        dtfSmc: SmcAnalysisResult,
        etfSmc: SmcAnalysisResult,
        cetfSmc: SmcAnalysisResult,
        quote: MarketQuote? = null,
        recentApprovedEventKeys: Set<String> = emptySet(),
        nowMs: Long = System.currentTimeMillis(),
        spreadGuard: SpreadGuardConfig = SpreadGuardConfig(),
        displayedEtfDealingRange: PremiumDiscountRange? = null,
        displayedEtfEq: Double? = null
    ): SmcSignalSnapshot {
        val cleanSym = symbol.uppercase()
        val normalizedDtfCandles = EtfDealingRangeAuthority.normalizeCandles(dtfCandles)
        val normalizedEtfCandles = EtfDealingRangeAuthority.normalizeCandles(etfCandles)
        val normalizedCetfCandles = EtfDealingRangeAuthority.normalizeCandles(cetfCandles)
        val fp = buildCandleCloseFingerprint(
            cleanSym,
            config,
            normalizedDtfCandles,
            normalizedEtfCandles,
            normalizedCetfCandles
        )

        val dtfBias = dtfSmc.bias
        val etfBias = etfSmc.bias
        val cetfBias = cetfSmc.bias

        val dtfSummary = toTfSummary(TimeframeRole.DTF, config.directionTf.code, dtfSmc)
        val etfSummary = toTfSummary(TimeframeRole.ETF, config.middleTf.code, etfSmc)
        val cetfSummary = toTfSummary(TimeframeRole.CETF, config.entryTf.code, cetfSmc)

        val etfVerification = EtfDealingRangeAuthority.verifyEtfDealingRange(
            symbol = cleanSym,
            expectedEtfTimeframe = config.middleTf.code,
            expectedBias = etfBias,
            etfSmc = etfSmc,
            etfCandles = normalizedEtfCandles,
            displayedRangeOverride = displayedEtfDealingRange,
            displayedEqOverride = displayedEtfEq
        )
        val validEtfPd = if (etfVerification.isVerified) etfSmc.premiumDiscount else null

        val identityFailures = buildList {
            if (!dtfSmc.symbol.equals(cleanSym, ignoreCase = true)) {
                add("DTF analysis symbol ${dtfSmc.symbol} does not match $cleanSym.")
            }
            if (!dtfSmc.timeframe.equals(config.directionTf.code, ignoreCase = true)) {
                add("DTF analysis timeframe ${dtfSmc.timeframe} does not match ${config.directionTf.code}.")
            }
            if (!etfSmc.symbol.equals(cleanSym, ignoreCase = true)) {
                add("ETF analysis symbol ${etfSmc.symbol} does not match $cleanSym.")
            }
            if (!etfSmc.timeframe.equals(config.middleTf.code, ignoreCase = true)) {
                add("ETF analysis timeframe ${etfSmc.timeframe} does not match ${config.middleTf.code}.")
            }
            if (!cetfSmc.symbol.equals(cleanSym, ignoreCase = true)) {
                add("CETF analysis symbol ${cetfSmc.symbol} does not match $cleanSym.")
            }
            if (!cetfSmc.timeframe.equals(config.entryTf.code, ignoreCase = true)) {
                add("CETF analysis timeframe ${cetfSmc.timeframe} does not match ${config.entryTf.code}.")
            }
        }
        if (identityFailures.isNotEmpty()) {
            return buildRejectedOrWaitSnapshot(
                symbol = cleanSym,
                config = config,
                nowMs = nowMs,
                fp = fp,
                dtf = dtfSummary,
                etf = etfSummary,
                cetf = cetfSummary,
                etfDealingRange = validEtfPd,
                etfVerification = etfVerification,
                decision = SignalDecision.NO_TRADE,
                summary = "Timeframe or symbol mismatch in analysis inputs.",
                supporting = emptyList(),
                conflicting = identityFailures,
                missing = emptyList(),
                rejectionReasons = identityFailures
            )
        }

        val supporting = mutableListOf<String>()
        val conflicting = mutableListOf<String>()
        val missing = mutableListOf<String>()

        // Rule 1: DTF must establish valid BULLISH or BEARISH direction
        val dtfDirectional = dtfBias == MarketBias.BULLISH || dtfBias == MarketBias.BEARISH
        if (!dtfDirectional) {
            conflicting += "DTF (${config.directionTf.code}) is ${dtfBias.label} — requires clear Bullish or Bearish direction."
            return buildRejectedOrWaitSnapshot(
                symbol = cleanSym,
                config = config,
                nowMs = nowMs,
                fp = fp,
                dtf = dtfSummary,
                etf = etfSummary,
                cetf = cetfSummary,
                etfDealingRange = validEtfPd,
                etfVerification = etfVerification,
                decision = SignalDecision.NO_TRADE,
                summary = "DTF (${config.directionTf.code}) is ${dtfBias.label}. Waiting for directional structure before scanning entries.",
                supporting = supporting,
                conflicting = conflicting,
                missing = listOf("Clear Bullish/Bearish DTF direction"),
                rejectionReasons = listOf("DTF (${config.directionTf.code}) direction is ${dtfBias.label} (must be Bullish or Bearish).")
            )
        }
        supporting += "DTF (${config.directionTf.code}) established ${dtfBias.label} direction (${dtfSmc.swingSequenceSummary})."

        // Rule 2: ETF must agree with DTF
        if (!isDtfEtfAligned(dtfBias, etfBias)) {
            val reason = "ETF (${config.middleTf.code}) is ${etfBias.label}, disagreeing with ${dtfBias.label} DTF (${config.directionTf.code})."
            conflicting += reason
            return buildRejectedOrWaitSnapshot(
                symbol = cleanSym,
                config = config,
                nowMs = nowMs,
                fp = fp,
                dtf = dtfSummary,
                etf = etfSummary,
                cetf = cetfSummary,
                etfDealingRange = validEtfPd,
                etfVerification = etfVerification,
                decision = SignalDecision.WAIT,
                summary = "DTF (${dtfBias.label}) and ETF (${etfBias.label}) disagree. Wait for ETF alignment before CETF confirmation.",
                supporting = supporting,
                conflicting = conflicting,
                missing = listOf("${dtfBias.label} alignment on ETF (${config.middleTf.code})"),
                rejectionReasons = listOf(reason)
            )
        }
        supporting += "ETF (${config.middleTf.code}) agrees ${etfBias.label} (${etfSmc.swingSequenceSummary})."

        // Rule 2b: ETF must pass authoritative ETF dealing range & EQ 50% verification (never substitute DTF/CETF)
        if (!etfVerification.isVerified || validEtfPd == null) {
            val primaryFail = etfVerification.failureReasons.firstOrNull()
                ?: "ETF (${config.middleTf.code}) dealing range is missing or invalid — cannot calculate 50% equilibrium for Premium/Discount validation."
            conflicting += etfVerification.failureReasons
            if (etfVerification.status == VerificationStatus.MISSING) missing += primaryFail
            return buildRejectedOrWaitSnapshot(
                symbol = cleanSym,
                config = config,
                nowMs = nowMs,
                fp = fp,
                dtf = dtfSummary,
                etf = etfSummary,
                cetf = cetfSummary,
                etfDealingRange = null,
                etfVerification = etfVerification,
                decision = SignalDecision.WAIT,
                summary = "DTF & ETF aligned ${dtfBias.label}, but ETF dealing range failed verification: $primaryFail",
                supporting = supporting,
                conflicting = conflicting,
                missing = if (missing.isEmpty()) listOf("Verified confirmed ETF (${config.middleTf.code}) dealing range & EQ 50%") else missing,
                rejectionReasons = etfVerification.failureReasons.ifEmpty { listOf(primaryFail) }
            )
        }
        val requiredZone = if (dtfBias == MarketBias.BULLISH) PdArrayZoneClass.DISCOUNT else PdArrayZoneClass.PREMIUM
        val zoneDirDesc = if (dtfBias == MarketBias.BULLISH) "below" else "above"
        supporting += "ETF (${config.middleTf.code}) verified 50% EQ=${FormatUtils.formatPrice(etfVerification.calculatedEq50 ?: validEtfPd.equilibrium, cleanSym)} (${FormatUtils.formatPrice(validEtfPd.swingLow, cleanSym)}–${FormatUtils.formatPrice(validEtfPd.swingHigh, cleanSym)}); requires ${requiredZone.label} ($zoneDirDesc 50%)."

        // Rule 3: Identify qualifying ETF PD arrays strictly in Discount (BUY) or Premium (SELL)
        val extraction = extractHtfPdArraysWithDiagnostics(
            dtfBias,
            dtfSmc,
            etfSmc,
            etfVerification,
            normalizedEtfCandles
        )
        val htfPdArrays = extraction.qualifying
        if (htfPdArrays.isEmpty()) {
            val diag = extraction.disqualified.firstOrNull()?.second
            val reason = diag ?: "No unmitigated ${dtfBias.label} ${requiredZone.label} PD array (OB/FVG/IFVG/BB/RB) available on ETF (${config.middleTf.code})."
            if (diag != null) conflicting += diag else missing += reason
            return buildRejectedOrWaitSnapshot(
                symbol = cleanSym,
                config = config,
                nowMs = nowMs,
                fp = fp,
                dtf = dtfSummary,
                etf = etfSummary,
                cetf = cetfSummary,
                etfDealingRange = validEtfPd,
                etfVerification = etfVerification,
                candidatePdArray = extraction.disqualified.firstOrNull()?.first,
                decision = SignalDecision.WAIT,
                summary = if (diag != null) {
                    "WAIT: ETF PD array(s) disqualified under ETF ${requiredZone.label} rule ($diag)"
                } else {
                    "DTF & ETF aligned ${dtfBias.label}, but no qualifying ${requiredZone.label} ETF PD array found."
                },
                supporting = supporting,
                conflicting = conflicting,
                missing = if (missing.isEmpty()) listOf("Qualifying ${requiredZone.label} ETF PD array") else missing,
                rejectionReasons = listOf(reason)
            )
        }

        // Rule 4: Locate latest fresh same-direction CETF CHoCH or MSS
        val oppositeBias = if (dtfBias == MarketBias.BULLISH) MarketBias.BEARISH else MarketBias.BULLISH
        val latestIdx = normalizedCetfCandles.lastIndex
        val cetfEvents = cetfSmc.structureEvents
            .filter {
                it.tier == StructureTier.EXTERNAL &&
                    it.timeframe.equals(config.entryTf.code, ignoreCase = true)
            }
            .sortedBy { it.timestampMs }
        val lastOppEvent = cetfEvents.lastOrNull { it.direction == oppositeBias }
        val freshSameDirEvents = cetfEvents.filter { ev ->
            ev.direction == dtfBias &&
                ev.breakCandleIndex in 0..latestIdx &&
                (latestIdx - ev.breakCandleIndex) <= MAX_CONFIRMATION_AGE_BARS &&
                (lastOppEvent == null || ev.timestampMs >= lastOppEvent.timestampMs)
        }
        val confirmChochOrMss = freshSameDirEvents.lastOrNull {
            it.type == StructureEventType.CHOCH || it.type == StructureEventType.MSS
        }
        val bosOnlyEvent = if (confirmChochOrMss == null) {
            freshSameDirEvents.lastOrNull { it.type == StructureEventType.BOS }
        } else null

        if (confirmChochOrMss == null) {
            val bosRejection = if (bosOnlyEvent != null) {
                "BOS alone on CETF (${config.entryTf.code}) never qualifies as final confirmation — requires closed-candle external ${dtfBias.label} CHoCH or MSS after interaction with a qualifying ${requiredZone.label} ETF PD array."
            } else null
            val missingMsg = bosRejection
                ?: "Awaiting fresh closed-candle external ${dtfBias.label} CHoCH or MSS on CETF (${config.entryTf.code}) after interaction with a qualifying ${requiredZone.label} ETF PD array."
            if (bosRejection != null) conflicting += bosRejection
            missing += missingMsg
            val recentTap = findEarlierPdArrayInteraction(htfPdArrays, normalizedCetfCandles, latestIdx + 1)
            if (recentTap != null) {
                val p = recentTap.pdArray
                supporting += "CETF interacted with ${p.sourceRole.code} (${p.timeframe}) ${p.type.label} (${p.zoneClassification?.label ?: requiredZone.label}); awaiting a subsequent external CHoCH/MSS."
            }
            return buildRejectedOrWaitSnapshot(
                symbol = cleanSym,
                config = config,
                nowMs = nowMs,
                fp = fp,
                dtf = dtfSummary,
                etf = etfSummary,
                cetf = cetfSummary,
                etfDealingRange = validEtfPd,
                etfVerification = etfVerification,
                candidatePdArray = recentTap?.pdArray ?: htfPdArrays.firstOrNull(),
                decision = SignalDecision.WAIT,
                summary = if (bosRejection != null) {
                    "DTF/ETF aligned ${dtfBias.label}. Rejected CETF BOS-only event — waiting for confirmed external CHoCH or MSS after interaction with a ${requiredZone.label} ETF array."
                } else {
                    "DTF/ETF aligned ${dtfBias.label}. Monitoring CETF (${config.entryTf.code}) for closed-candle external CHoCH/MSS after interaction with a qualifying ${requiredZone.label} ETF PD array."
                },
                htfPdArrayInteraction = recentTap,
                confirmationEventType = bosOnlyEvent?.type,
                confirmationEventTimestampMs = bosOnlyEvent?.timestampMs,
                supporting = supporting,
                conflicting = conflicting,
                missing = missing,
                rejectionReasons = listOfNotNull(bosRejection ?: missingMsg)
            )
        }

        // Rule 4b: Confirmation candle MUST be fully closed
        val confirmCandle = normalizedCetfCandles.getOrNull(confirmChochOrMss.breakCandleIndex)
        val confirmEventMatchesCandle = confirmCandle != null &&
            (confirmChochOrMss.timestampMs == confirmCandle.openTimeMs ||
                confirmChochOrMss.timestampMs == confirmCandle.closeTimeMs) &&
            confirmChochOrMss.direction == dtfBias
        val confirmCandleClosed = confirmEventMatchesCandle && confirmCandle?.closed == true
        if (!confirmCandleClosed) {
            val reason = if (!confirmEventMatchesCandle) {
                "CETF (${config.entryTf.code}) confirmation event index/timeframe does not match its candle."
            } else {
                "CETF (${config.entryTf.code}) ${confirmChochOrMss.type.label} is on an unclosed candle — unfinished candles never qualify as confirmation."
            }
            conflicting += reason
            missing += "Wait for ${config.entryTf.code} candle close confirming ${dtfBias.label} ${confirmChochOrMss.type.label}."
            return buildRejectedOrWaitSnapshot(
                symbol = cleanSym,
                config = config,
                nowMs = nowMs,
                fp = fp,
                dtf = dtfSummary,
                etf = etfSummary,
                cetf = cetfSummary,
                etfDealingRange = validEtfPd,
                etfVerification = etfVerification,
                candidatePdArray = htfPdArrays.firstOrNull(),
                decision = SignalDecision.WAIT,
                summary = "Rejected: Unfinished CETF ${confirmChochOrMss.type.label} candle. Waiting for closed-candle confirmation.",
                htfPdArrayInteraction = null,
                confirmationEventType = confirmChochOrMss.type,
                confirmationEventTimestampMs = confirmChochOrMss.timestampMs,
                supporting = supporting,
                conflicting = conflicting,
                missing = missing,
                rejectionReasons = listOf(reason)
            )
        }

        // The ETF array is the reaction area; confirmation may happen later and outside it.
        val htfInteraction = findEarlierPdArrayInteraction(
            htfPdArrays = htfPdArrays,
            cetfClosed = normalizedCetfCandles,
            beforeCandleIndex = confirmChochOrMss.breakCandleIndex
        )

        if (htfInteraction == null) {
            val disqualifiedBeforeConfirm = findEarlierPdArrayInteraction(
                htfPdArrays = extraction.disqualified.map { it.first },
                cetfClosed = normalizedCetfCandles,
                beforeCandleIndex = confirmChochOrMss.breakCandleIndex
            )
            val reason = when {
                disqualifiedBeforeConfirm != null -> {
                    val badReason = extraction.disqualified.firstOrNull {
                        it.first.id == disqualifiedBeforeConfirm.pdArray.id
                    }?.second
                    "CETF interacted with disqualified ${disqualifiedBeforeConfirm.pdArray.sourceRole.code} ${disqualifiedBeforeConfirm.pdArray.type.label} before confirmation: ${badReason ?: "violates ${requiredZone.label} rule"}."
                }
                else -> {
                    "CETF external ${confirmChochOrMss.type.label} confirmation has no preceding interaction with a qualifying ETF ${requiredZone.label} PD array. CETF-local PD arrays alone do not qualify."
                }
            }
            conflicting += reason
            return buildRejectedOrWaitSnapshot(
                symbol = cleanSym,
                config = config,
                nowMs = nowMs,
                fp = fp,
                dtf = dtfSummary,
                etf = etfSummary,
                cetf = cetfSummary,
                etfDealingRange = validEtfPd,
                etfVerification = etfVerification,
                candidatePdArray = disqualifiedBeforeConfirm?.pdArray ?: htfPdArrays.firstOrNull(),
                decision = SignalDecision.WAIT,
                summary = "Rejected: CETF external confirmation lacks a prior interaction with a qualifying ${requiredZone.label} ETF PD array.",
                htfPdArrayInteraction = null,
                confirmationEventType = confirmChochOrMss.type,
                confirmationEventTimestampMs = confirmChochOrMss.timestampMs,
                supporting = supporting,
                conflicting = conflicting,
                missing = listOf("Prior CETF interaction with qualifying ${requiredZone.label} ETF PD array"),
                rejectionReasons = listOf(reason)
            )
        }

        val tappedPd = htfInteraction.pdArray
        val pdZoneLabel = tappedPd.zoneClassification?.label ?: requiredZone.label
        supporting += "CETF interacted with ${tappedPd.sourceRole.code} (${tappedPd.timeframe}) ${tappedPd.type.label} [$pdZoneLabel · ${FormatUtils.formatPrice(tappedPd.lower, cleanSym)}–${FormatUtils.formatPrice(tappedPd.upper, cleanSym)}] before confirmation."
        supporting += "CETF (${config.entryTf.code}) subsequently confirmed closed-candle external ${dtfBias.label} ${confirmChochOrMss.type.label} @ ${FormatUtils.formatPrice(confirmChochOrMss.levelPrice, cleanSym)}."

        val decision = if (dtfBias == MarketBias.BULLISH) SignalDecision.BUY else SignalDecision.SELL
        val eventKey = SignalSafetyValidator.buildEventKey(cleanSym, config, confirmChochOrMss.type, confirmChochOrMss.timestampMs)

        // Build deterministic chart-grounded trade plan snapped to tick size
        val plan = buildPlanFromConfirmation(
            symbol = cleanSym,
            decision = decision,
            config = config,
            dtfSmc = dtfSmc,
            etfSmc = etfSmc,
            cetfSmc = cetfSmc,
            tappedPd = tappedPd,
            confirmEvent = confirmChochOrMss,
            supporting = supporting,
            conflicting = conflicting,
            quote = quote,
            spreadGuard = spreadGuard
        )

        val effectiveCetfBias = if (confirmChochOrMss.direction == dtfBias) dtfBias else cetfBias
        val safety = SignalSafetyValidator.validate(
            symbol = cleanSym,
            config = config,
            dtfCandles = normalizedDtfCandles,
            etfCandles = normalizedEtfCandles,
            cetfCandles = normalizedCetfCandles,
            decision = decision,
            dtfBias = dtfBias,
            etfBias = etfBias,
            cetfBias = effectiveCetfBias,
            htfPdInteraction = htfInteraction,
            confirmationEventType = confirmChochOrMss.type,
            confirmationCandleClosed = confirmCandleClosed,
            entryLow = plan?.entryLow,
            entryHigh = plan?.entryHigh,
            entryMid = plan?.entryMid,
            stopLoss = plan?.stopLoss,
            takeProfit1 = plan?.takeProfit1,
            takeProfit2 = plan?.takeProfit2,
            quote = quote,
            minRiskReward = config.minRiskReward,
            nowMs = nowMs,
            recentApprovedEventKeys = recentApprovedEventKeys,
            eventKey = eventKey,
            expiresAtMs = nowMs + SignalSafetyValidator.DEFAULT_SIGNAL_EXPIRY_MS,
            spreadGuard = spreadGuard,
            etfDealingRange = validEtfPd,
            confirmationBreakCandleIndex = confirmChochOrMss.breakCandleIndex,
            etfVerification = etfVerification,
            displayedEtfDealingRange = displayedEtfDealingRange,
            displayedEtfEq = displayedEtfEq
        )

        val validatedPlan = plan?.copy(
            calculatedRrTp1 = safety.calculatedRrTp1 ?: plan.calculatedRrTp1,
            calculatedRrTp2 = safety.calculatedRrTp2 ?: plan.calculatedRrTp2
        )

        val explanation = if (safety.approved && validatedPlan != null) {
            "DTF (${config.directionTf.code}) ${dtfBias.label} → ETF (${config.middleTf.code}) ${etfBias.label} · $pdZoneLabel ${tappedPd.sourceRole.code} ${tappedPd.type.label} → " +
                "CETF (${config.entryTf.code}) subsequent closed-candle external ${confirmChochOrMss.type.label} after PD-array interaction."
        } else {
            "Setup rejected: ${safety.rejectionReasons.firstOrNull() ?: "Failed safety check."}"
        }

        val finalDiagnostic = EtfDealingRangeAuthority.buildDiagnosticReport(
            symbol = cleanSym,
            dtfTf = config.directionTf.code,
            dtfBias = dtfBias,
            etfTf = config.middleTf.code,
            etfBias = etfBias,
            cetfTf = config.entryTf.code,
            cetfBias = effectiveCetfBias,
            rangeVerification = etfVerification,
            candidatePdArray = tappedPd,
            interaction = htfInteraction,
            confirmationEventType = confirmChochOrMss.type,
            confirmationEventTimestampMs = confirmChochOrMss.timestampMs,
            finalDecision = decision,
            failureReasons = safety.rejectionReasons
        )

        return SmcSignalSnapshot(
            id = "smc_${cleanSym}_${confirmChochOrMss.type.name}_${confirmChochOrMss.timestampMs}",
            eventKey = eventKey,
            symbol = cleanSym,
            generatedAtMs = nowMs,
            expiresAtMs = nowMs + SignalSafetyValidator.DEFAULT_SIGNAL_EXPIRY_MS,
            candleFingerprint = fp,
            dtf = dtfSummary,
            etf = etfSummary,
            cetf = cetfSummary,
            decision = decision,
            summaryExplanation = explanation,
            htfPdArrayInteraction = htfInteraction,
            etfDealingRange = validEtfPd,
            confirmationEventType = confirmChochOrMss.type,
            confirmationEventTimestampMs = confirmChochOrMss.timestampMs,
            supportingEvidence = supporting,
            conflictingEvidence = conflicting,
            missingConfirmations = emptyList(),
            rejectionReasons = safety.rejectionReasons,
            invalidatingConditions = listOfNotNull(validatedPlan?.invalidationCondition),
            signalPlan = validatedPlan,
            safetyValidation = safety,
            lifecycleStatus = if (safety.approved && validatedPlan != null) {
                SignalLifecycleStatus.WAITING_FOR_ENTRY
            } else {
                SignalLifecycleStatus.REJECTED
            },
            etfVerification = etfVerification,
            diagnosticReport = finalDiagnostic
        )
    }

    private fun buildPlanFromConfirmation(
        symbol: String,
        decision: SignalDecision,
        config: MtfConfig,
        dtfSmc: SmcAnalysisResult,
        etfSmc: SmcAnalysisResult,
        cetfSmc: SmcAnalysisResult,
        tappedPd: HtfPdArrayRef,
        confirmEvent: StructureEvent,
        supporting: List<String>,
        conflicting: List<String>,
        quote: MarketQuote?,
        spreadGuard: SpreadGuardConfig = SpreadGuardConfig()
    ): SmcSignalPlan? {
        val isBuy = decision == SignalDecision.BUY
        val entryLowRaw = minOf(tappedPd.lower, tappedPd.upper)
        val entryHighRaw = maxOf(tappedPd.lower, tappedPd.upper)
        val entryLow = SignalSafetyValidator.roundToTick(entryLowRaw, symbol)
        val entryHigh = SignalSafetyValidator.roundToTick(entryHighRaw, symbol)
        val entryMid = SignalSafetyValidator.roundToTick((entryLow + entryHigh) / 2.0, symbol)

        val customSpread = spreadGuard.customSpreadFor(symbol)
        val atr = cetfSmc.atrValue.takeIf { it > 0.0 } ?: etfSmc.atrValue
        val atrBuf = if (atr > 0.0) {
            (atr * 0.35).coerceIn(entryMid * 0.0002, entryMid * 0.015)
        } else {
            entryMid * 0.0012
        }
        val activeSpreadForBuf = customSpread ?: quote?.effectiveSpread ?: 0.0
        val spreadBuf = activeSpreadForBuf.coerceAtLeast(0.0) * 1.25
        val buffer = maxOf(atrBuf, spreadBuf)

        val maxSpreadRatio = spreadGuard.effectiveMaxSpreadRatio
        val maxSpreadPctInt = (maxSpreadRatio * 100.0).toInt()
        val liveOrCustomSpread = customSpread ?: quote?.let { q ->
            val b = q.bid
            val a = q.ask
            if (b != null && a != null && a > b) a - b else null
        }

        val stopLoss: Double
        val tp1: Double
        val tp2: Double
        val spreadWarn: String?

        if (isBuy) {
            val protectedLow = listOfNotNull(
                cetfSmc.lastConfirmedSwingLow?.price,
                entryLow
            ).minOrNull() ?: entryLow
            val rawSl = (protectedLow - buffer).coerceAtLeast(entryMid * 0.02)
            stopLoss = SignalSafetyValidator.roundToTick(rawSl, symbol)
            val risk = entryMid - stopLoss
            if (risk <= 0.0) return null

            val structuralHighs = buildList {
                dtfSmc.lastConfirmedSwingHigh?.price?.let(::add)
                etfSmc.lastConfirmedSwingHigh?.price?.let(::add)
                dtfSmc.externalSwings.filter { it.type == SwingType.HIGH }.forEach { add(it.price) }
                etfSmc.externalSwings.filter { it.type == SwingType.HIGH }.forEach { add(it.price) }
                (dtfSmc.liquidityLevels + etfSmc.liquidityLevels)
                    .filter { it.side.name == "BUY_SIDE" && !it.swept }
                    .forEach { add(it.price) }
            }.filter { it > entryMid + risk * 0.5 }.distinct().sorted()

            val minRrTarget = entryMid + risk * maxOf(1.5, config.minRiskReward)
            val rawTp2 = dtfSmc.lastConfirmedSwingHigh?.price?.takeIf { it >= minRrTarget }
                ?: structuralHighs.lastOrNull { it >= minRrTarget }
                ?: (entryMid + risk * maxOf(3.0, config.minRiskReward + 0.5))
            tp2 = SignalSafetyValidator.roundToTick(rawTp2, symbol)

            val rawTp1 = structuralHighs.firstOrNull { it >= entryMid + risk * 0.75 && it < tp2 * 0.9985 }
                ?: (entryMid + risk * 1.5).coerceAtMost(entryMid + (tp2 - entryMid) * 0.6)
            tp1 = SignalSafetyValidator.roundToTick(rawTp1, symbol)

            spreadWarn = if (liveOrCustomSpread != null && liveOrCustomSpread > risk * maxSpreadRatio) {
                "Spread ${FormatUtils.formatPrice(liveOrCustomSpread, symbol)} exceeds $maxSpreadPctInt% of risk."
            } else null
        } else {
            val protectedHigh = listOfNotNull(
                cetfSmc.lastConfirmedSwingHigh?.price,
                entryHigh
            ).maxOrNull() ?: entryHigh
            val rawSl = protectedHigh + buffer
            stopLoss = SignalSafetyValidator.roundToTick(rawSl, symbol)
            val risk = stopLoss - entryMid
            if (risk <= 0.0) return null

            val structuralLows = buildList {
                dtfSmc.lastConfirmedSwingLow?.price?.let(::add)
                etfSmc.lastConfirmedSwingLow?.price?.let(::add)
                dtfSmc.externalSwings.filter { it.type == SwingType.LOW }.forEach { add(it.price) }
                etfSmc.externalSwings.filter { it.type == SwingType.LOW }.forEach { add(it.price) }
                (dtfSmc.liquidityLevels + etfSmc.liquidityLevels)
                    .filter { it.side.name == "SELL_SIDE" && !it.swept }
                    .forEach { add(it.price) }
            }.filter { it > 0.0 && it < entryMid - risk * 0.5 }.distinct().sortedDescending()

            val floor = (entryMid * 0.05).coerceAtLeast(1e-6)
            val minRrTarget = entryMid - risk * maxOf(1.5, config.minRiskReward)
            val rawTp2 = dtfSmc.lastConfirmedSwingLow?.price?.takeIf { it > 0.0 && it <= minRrTarget }
                ?: structuralLows.lastOrNull { it > 0.0 && it <= minRrTarget }
                ?: (entryMid - risk * maxOf(3.0, config.minRiskReward + 0.5)).coerceAtLeast(floor)
            tp2 = SignalSafetyValidator.roundToTick(rawTp2, symbol)

            val rawTp1 = structuralLows.firstOrNull { it <= entryMid - risk * 0.75 && it > tp2 * 1.0015 }
                ?: (entryMid - risk * 1.5).coerceAtLeast(entryMid - (entryMid - tp2) * 0.6)
            tp1 = SignalSafetyValidator.roundToTick(rawTp1, symbol)

            spreadWarn = if (liveOrCustomSpread != null && liveOrCustomSpread > risk * maxSpreadRatio) {
                "Spread ${FormatUtils.formatPrice(liveOrCustomSpread, symbol)} exceeds $maxSpreadPctInt% of risk."
            } else null
        }

        val risk = abs(entryMid - stopLoss)
        val rr1 = if (risk > 0.0) abs(tp1 - entryMid) / risk else 0.0
        val rr2 = if (risk > 0.0) abs(tp2 - entryMid) / risk else 0.0
        val pdZoneLabel = tappedPd.zoneClassification?.label ?: if (isBuy) "Discount" else "Premium"

        return SmcSignalPlan(
            symbol = symbol,
            direction = decision,
            entryLow = entryLow,
            entryHigh = entryHigh,
            entryMid = entryMid,
            stopLoss = stopLoss,
            takeProfit1 = tp1,
            takeProfit2 = tp2,
            calculatedRrTp1 = rr1,
            calculatedRrTp2 = rr2,
            invalidationCondition = if (isBuy) {
                "Candle close below ${FormatUtils.formatPrice(stopLoss, symbol)} invalidates bullish setup."
            } else {
                "Candle close above ${FormatUtils.formatPrice(stopLoss, symbol)} invalidates bearish setup."
            },
            supportingEvidence = supporting,
            conflictingEvidence = conflicting,
            missingConfirmations = emptyList(),
            explanation = "DTF ${dtfSmc.bias.label} → ETF ${etfSmc.bias.label} ($pdZoneLabel) → ${tappedPd.sourceRole.code} ${tappedPd.type.label} → CETF ${confirmEvent.type.label}",
            atrBuffer = buffer,
            spreadWarning = spreadWarn
        )
    }

    private fun toTfSummary(role: TimeframeRole, tfCode: String, smc: SmcAnalysisResult): SignalTimeframeSummary {
        val lastEv = smc.structureEvents.lastOrNull()
        return SignalTimeframeSummary(
            role = role,
            timeframe = tfCode,
            bias = smc.bias,
            swingSequence = smc.swingSequenceSummary,
            summary = smc.summaryExplanation,
            latestEventType = lastEv?.type,
            latestEventDirection = lastEv?.direction,
            latestEventTimestampMs = lastEv?.timestampMs,
            keyEvidence = buildList {
                add("Swings: ${smc.swingSequenceSummary}")
                smc.latestBos?.let { add("BOS: ${it.direction.label}") }
                smc.latestChoch?.let { add("CHoCH: ${it.direction.label}") }
                smc.latestMss?.let { add("MSS: ${it.direction.label}") }
                smc.premiumDiscount?.let { add("Range: ${it.zoneLabel} (${it.rangePercent.toInt()}% · EQ ${FormatUtils.formatPrice(it.equilibrium, smc.symbol)})") }
            }
        )
    }

    private fun buildRejectedOrWaitSnapshot(
        symbol: String,
        config: MtfConfig,
        nowMs: Long,
        fp: String,
        dtf: SignalTimeframeSummary,
        etf: SignalTimeframeSummary,
        cetf: SignalTimeframeSummary,
        etfDealingRange: PremiumDiscountRange? = null,
        etfVerification: EtfRangeVerificationReport,
        candidatePdArray: HtfPdArrayRef? = null,
        decision: SignalDecision,
        summary: String,
        htfPdArrayInteraction: PdArrayInteraction? = null,
        confirmationEventType: StructureEventType? = null,
        confirmationEventTimestampMs: Long? = null,
        supporting: List<String>,
        conflicting: List<String>,
        missing: List<String>,
        rejectionReasons: List<String>
    ): SmcSignalSnapshot {
        val expectedBias = if (dtf.bias == MarketBias.BULLISH || dtf.bias == MarketBias.BEARISH) dtf.bias else null
        val requiredZone = when (expectedBias) {
            MarketBias.BULLISH -> PdArrayZoneClass.DISCOUNT
            MarketBias.BEARISH -> PdArrayZoneClass.PREMIUM
            else -> null
        }
        val etfPdValid = etfVerification.isVerified && isValidDealingRange(etfDealingRange)
        val zoneMatched = requiredZone != null && htfPdArrayInteraction?.pdArray?.zoneClassification == requiredZone

        val safety = SafetyValidationResult(
            approved = false,
            checks = listOf(
                SafetyCheckItem(
                    name = "DTF (${config.directionTf.code}) Direction",
                    passed = dtf.bias == MarketBias.BULLISH || dtf.bias == MarketBias.BEARISH,
                    detail = "${dtf.bias.label} (${dtf.swingSequence})"
                ),
                SafetyCheckItem(
                    name = "ETF (${config.middleTf.code}) Agreement",
                    passed = isDtfEtfAligned(dtf.bias, etf.bias),
                    detail = "${etf.bias.label} (${etf.swingSequence})"
                ),
                SafetyCheckItem(
                    name = "ETF Dealing Range & EQ 50% Verification",
                    passed = etfVerification.isVerified,
                    detail = if (etfVerification.isVerified) {
                        "Verified EQ 50%=${FormatUtils.formatPrice(etfVerification.calculatedEq50 ?: 0.0, symbol)}"
                    } else {
                        etfVerification.failureReasons.firstOrNull() ?: "ETF dealing range verification failed"
                    }
                ),
                SafetyCheckItem(
                    name = "ETF Premium/Discount Range & Array",
                    passed = etfPdValid && zoneMatched,
                    detail = when {
                        !etfPdValid -> etfVerification.failureReasons.firstOrNull() ?: "ETF dealing range missing/invalid"
                        htfPdArrayInteraction == null -> rejectionReasons.firstOrNull { it.contains("equilibrium", true) || it.contains("Discount", true) || it.contains("Premium", true) }
                            ?: "No qualifying ${requiredZone?.label ?: ""} ETF PD array hit on confirmation candle"
                        else -> "${htfPdArrayInteraction.pdArray.sourceRole.code} ${htfPdArrayInteraction.pdArray.type.label} (${htfPdArrayInteraction.pdArray.zoneClassification?.label ?: "Unclassified"})"
                    }
                ),
                SafetyCheckItem(
                    name = "CETF CHoCH/MSS Confirmation",
                    passed = confirmationEventType == StructureEventType.CHOCH || confirmationEventType == StructureEventType.MSS,
                    detail = when (confirmationEventType) {
                        StructureEventType.BOS -> "BOS alone rejected — requires CHoCH or MSS"
                        StructureEventType.CHOCH, StructureEventType.MSS -> "${confirmationEventType.label} detected"
                        null -> "Awaiting closed-candle CHoCH/MSS inside qualifying array"
                    }
                )
            ),
            rejectionReasons = rejectionReasons
        )

        val diagReport = EtfDealingRangeAuthority.buildDiagnosticReport(
            symbol = symbol,
            dtfTf = config.directionTf.code,
            dtfBias = dtf.bias,
            etfTf = config.middleTf.code,
            etfBias = etf.bias,
            cetfTf = config.entryTf.code,
            cetfBias = cetf.bias,
            rangeVerification = etfVerification,
            candidatePdArray = candidatePdArray ?: htfPdArrayInteraction?.pdArray,
            interaction = htfPdArrayInteraction,
            confirmationEventType = confirmationEventType,
            confirmationEventTimestampMs = confirmationEventTimestampMs,
            finalDecision = decision,
            failureReasons = rejectionReasons
        )

        return SmcSignalSnapshot(
            id = "smc_${symbol}_${decision.name}_${nowMs}",
            eventKey = "",
            symbol = symbol,
            generatedAtMs = nowMs,
            expiresAtMs = nowMs + SignalSafetyValidator.DEFAULT_SIGNAL_EXPIRY_MS,
            candleFingerprint = fp,
            dtf = dtf,
            etf = etf,
            cetf = cetf,
            decision = decision,
            summaryExplanation = summary,
            htfPdArrayInteraction = htfPdArrayInteraction,
            etfDealingRange = etfDealingRange,
            confirmationEventType = confirmationEventType,
            confirmationEventTimestampMs = confirmationEventTimestampMs,
            supportingEvidence = supporting,
            conflictingEvidence = conflicting,
            missingConfirmations = missing,
            rejectionReasons = rejectionReasons,
            invalidatingConditions = emptyList(),
            signalPlan = null,
            safetyValidation = safety,
            lifecycleStatus = SignalLifecycleStatus.REJECTED,
            etfVerification = etfVerification,
            diagnosticReport = diagReport
        )
    }
}
