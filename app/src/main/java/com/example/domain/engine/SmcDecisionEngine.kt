package com.example.domain.engine

import com.example.core.FormatUtils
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
import com.example.data.model.SwingType
import com.example.data.model.TimeframeRole
import kotlin.math.abs

/**
 * Single authoritative deterministic Three-Timeframe SMC Decision Engine.
 * Used identically across Open Chart, Market Scanner, Foreground Sentinel Service,
 * and WorkManager Background Worker.
 *
 * Non-negotiable decision rules (DTF -> ETF -> CETF):
 * 1. DTF establishes directional bias (BULLISH or BEARISH). DTF dealing range is NEVER used
 *    to classify ETF PD arrays as Premium or Discount.
 * 2. ETF agrees with DTF bias and provides a valid ETF dealing range & 50% equilibrium.
 *    - BUY requires bullish ETF PD array strictly in ETF Discount (upper < ETF 50% eq).
 *    - SELL requires bearish ETF PD array strictly in ETF Premium (lower > ETF 50% eq).
 *    - Arrays at 50% equilibrium or crossing equilibrium are rejected.
 * 3. Qualifying HTF PD arrays come strictly from ETF (or DTF when DTF independently satisfies
 *    its own valid Premium/Discount location rule). Recognized types: OB, FVG, IFVG, BB, RB.
 * 4. CETF must print a closed-candle CHoCH or MSS in the same direction (BOS alone never qualifies;
 *    unfinished candles never qualify).
 * 5. The actual CETF confirmation/break candle must occur inside the qualifying HTF PD array.
 *    Earlier CETF interactions or CETF-local PD arrays never qualify.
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
            pd.swingHigh.isFinite() &&
            pd.swingLow.isFinite() &&
            pd.swingLow > 0.0 &&
            pd.swingHigh > pd.swingLow &&
            (pd.swingHigh - pd.swingLow) > 1e-9

    /**
     * Classifies a PD array using its actual [lower, upper] boundaries against the supplied
     * dealing range's 50% equilibrium.
     * - Entire array strictly below eq => DISCOUNT
     * - Entire array strictly above eq => PREMIUM
     * - Straddles eq across both sides => CROSSING_EQUILIBRIUM (rejected)
     * - Centered on or touching exact 50% equilibrium => EQUILIBRIUM (rejected)
     */
    fun classifyPdArrayZone(
        lower: Double,
        upper: Double,
        dealingRange: PremiumDiscountRange?
    ): PdArrayZoneClass? {
        if (!isValidDealingRange(dealingRange)) return null
        val range = dealingRange!!
        if (!lower.isFinite() || !upper.isFinite() || lower <= 0.0 || upper <= 0.0) return null
        val lo = minOf(lower, upper)
        val hi = maxOf(lower, upper)
        val eq = range.equilibrium
        val span = range.swingHigh - range.swingLow
        val eps = maxOf(span * 1e-6, 1e-9)

        return when {
            hi < eq - eps -> PdArrayZoneClass.DISCOUNT
            lo > eq + eps -> PdArrayZoneClass.PREMIUM
            lo < eq - eps && hi > eq + eps -> PdArrayZoneClass.CROSSING_EQUILIBRIUM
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
     * Extracts valid unmitigated/partially mitigated PD arrays strictly from ETF or DTF
     * that satisfy their respective dealing range's Premium/Discount rule.
     */
    fun extractHtfPdArrays(
        direction: MarketBias,
        dtfSmc: SmcAnalysisResult,
        etfSmc: SmcAnalysisResult
    ): List<HtfPdArrayRef> = extractHtfPdArraysWithDiagnostics(direction, dtfSmc, etfSmc).qualifying

    private fun extractHtfPdArraysWithDiagnostics(
        direction: MarketBias,
        dtfSmc: SmcAnalysisResult,
        etfSmc: SmcAnalysisResult
    ): PdExtractionResult {
        if (direction != MarketBias.BULLISH && direction != MarketBias.BEARISH) {
            return PdExtractionResult(emptyList(), emptyList())
        }
        val requiredZone = if (direction == MarketBias.BULLISH) {
            PdArrayZoneClass.DISCOUNT
        } else {
            PdArrayZoneClass.PREMIUM
        }
        val etfRange = etfSmc.premiumDiscount?.takeIf(::isValidDealingRange)
        val dtfRange = dtfSmc.premiumDiscount?.takeIf(::isValidDealingRange)

        val rawCandidates = mutableListOf<HtfPdArrayRef>()

        fun collectRaw(role: TimeframeRole, smc: SmcAnalysisResult, rangeForRole: PremiumDiscountRange?) {
            val zoneCalc: (Double, Double) -> PdArrayZoneClass? = { lo, hi ->
                classifyPdArrayZone(lo, hi, rangeForRole)
            }
            smc.activeOrderBlocks.filter { it.direction == direction }.forEach { ob ->
                val lo = minOf(ob.lower, ob.upper)
                val hi = maxOf(ob.lower, ob.upper)
                rawCandidates += HtfPdArrayRef(
                    id = "${role.code}_${ob.id}",
                    type = PdArrayType.ORDER_BLOCK,
                    sourceRole = role,
                    timeframe = smc.timeframe,
                    direction = direction,
                    lower = lo,
                    upper = hi,
                    timestampMs = ob.timestampMs,
                    mitigation = ob.mitigation,
                    zoneClassification = zoneCalc(lo, hi),
                    etfEquilibrium = rangeForRole?.equilibrium,
                    etfSwingHigh = rangeForRole?.swingHigh,
                    etfSwingLow = rangeForRole?.swingLow
                )
            }
            smc.unmitigatedFvgs.filter { it.direction == direction }.forEach { fvg ->
                val lo = minOf(fvg.lower, fvg.upper)
                val hi = maxOf(fvg.lower, fvg.upper)
                rawCandidates += HtfPdArrayRef(
                    id = "${role.code}_${fvg.id}",
                    type = if (fvg.isInversion) PdArrayType.INVERSION_FVG else PdArrayType.FVG,
                    sourceRole = role,
                    timeframe = smc.timeframe,
                    direction = direction,
                    lower = lo,
                    upper = hi,
                    timestampMs = fvg.timestampMs,
                    mitigation = fvg.mitigation,
                    zoneClassification = zoneCalc(lo, hi),
                    etfEquilibrium = rangeForRole?.equilibrium,
                    etfSwingHigh = rangeForRole?.swingHigh,
                    etfSwingLow = rangeForRole?.swingLow
                )
            }
            smc.activeBreakerBlocks.filter { it.direction == direction }.forEach { bb ->
                val lo = minOf(bb.lower, bb.upper)
                val hi = maxOf(bb.lower, bb.upper)
                rawCandidates += HtfPdArrayRef(
                    id = "${role.code}_${bb.id}",
                    type = PdArrayType.BREAKER_BLOCK,
                    sourceRole = role,
                    timeframe = smc.timeframe,
                    direction = direction,
                    lower = lo,
                    upper = hi,
                    timestampMs = bb.timestampMs,
                    mitigation = bb.mitigation,
                    zoneClassification = zoneCalc(lo, hi),
                    etfEquilibrium = rangeForRole?.equilibrium,
                    etfSwingHigh = rangeForRole?.swingHigh,
                    etfSwingLow = rangeForRole?.swingLow
                )
            }
            smc.activeRejectionBlocks.filter { it.direction == direction }.forEach { rb ->
                val lo = minOf(rb.lower, rb.upper)
                val hi = maxOf(rb.lower, rb.upper)
                rawCandidates += HtfPdArrayRef(
                    id = "${role.code}_${rb.id}",
                    type = PdArrayType.REJECTION_BLOCK,
                    sourceRole = role,
                    timeframe = smc.timeframe,
                    direction = direction,
                    lower = lo,
                    upper = hi,
                    timestampMs = rb.timestampMs,
                    mitigation = rb.mitigation,
                    zoneClassification = zoneCalc(lo, hi),
                    etfEquilibrium = rangeForRole?.equilibrium,
                    etfSwingHigh = rangeForRole?.swingHigh,
                    etfSwingLow = rangeForRole?.swingLow
                )
            }
        }

        // ETF arrays use ONLY ETF's own dealing range (never DTF); DTF arrays use DTF's own dealing range
        collectRaw(TimeframeRole.ETF, etfSmc, etfRange)
        collectRaw(TimeframeRole.DTF, dtfSmc, dtfRange)

        val qualifying = mutableListOf<HtfPdArrayRef>()
        val disqualified = mutableListOf<Pair<HtfPdArrayRef, String>>()

        rawCandidates.filter { it.isHigherTimeframe && it.mitigation != MitigationStatus.MITIGATED }.forEach { pd ->
            when (pd.zoneClassification) {
                requiredZone -> qualifying += pd
                null -> disqualified += pd to "${pd.sourceRole.code} (${pd.timeframe}) ${pd.type.label} rejected: ${pd.sourceRole.code} dealing range missing/invalid."
                PdArrayZoneClass.CROSSING_EQUILIBRIUM -> disqualified += pd to "${pd.sourceRole.code} (${pd.timeframe}) ${pd.type.label} [${FormatUtils.formatPrice(pd.lower, etfSmc.symbol)}–${FormatUtils.formatPrice(pd.upper, etfSmc.symbol)}] crosses 50% equilibrium — rejected."
                PdArrayZoneClass.EQUILIBRIUM -> disqualified += pd to "${pd.sourceRole.code} (${pd.timeframe}) ${pd.type.label} lies on/touches 50% equilibrium — rejected."
                else -> disqualified += pd to "${pd.sourceRole.code} (${pd.timeframe}) ${pd.type.label} is in ${pd.zoneClassification.label}, must be strictly in ${requiredZone.label} for ${direction.label} setups."
            }
        }

        return PdExtractionResult(qualifying = qualifying, disqualified = disqualified)
    }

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
        val chosen = matches.sortedWith(
            compareBy<HtfPdArrayRef>(
                { it.sourceRole != TimeframeRole.ETF }, // prefer ETF-originating PD array
                { abs(c.close - it.midpoint) }
            )
        ).first()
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
            val matches = htfPdArrays.filter { pd ->
                pd.isHigherTimeframe &&
                    pd.timestampMs <= c.closeTimeMs &&
                    c.low <= pd.upper &&
                    c.high >= pd.lower
            }
            if (matches.isNotEmpty()) {
                val chosen = matches.sortedWith(
                    compareBy<HtfPdArrayRef>(
                        { it.sourceRole != TimeframeRole.ETF },
                        { abs(c.close - it.midpoint) }
                    )
                ).first()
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
        val dtfClosed = dtfCandles.filter { it.closed }
        val etfClosed = etfCandles.filter { it.closed }
        val cetfClosed = cetfCandles.filter { it.closed }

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
        spreadGuard: SpreadGuardConfig = SpreadGuardConfig()
    ): SmcSignalSnapshot {
        val cleanSym = symbol.uppercase()
        val fp = buildCandleCloseFingerprint(cleanSym, config, dtfCandles, etfCandles, cetfCandles)

        val dtfBias = dtfSmc.bias
        val etfBias = etfSmc.bias
        val cetfBias = cetfSmc.bias

        val dtfSummary = toTfSummary(TimeframeRole.DTF, config.directionTf.code, dtfSmc)
        val etfSummary = toTfSummary(TimeframeRole.ETF, config.middleTf.code, etfSmc)
        val cetfSummary = toTfSummary(TimeframeRole.CETF, config.entryTf.code, cetfSmc)
        val validEtfPd = etfSmc.premiumDiscount?.takeIf(::isValidDealingRange)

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
                decision = SignalDecision.WAIT,
                summary = "DTF (${dtfBias.label}) and ETF (${etfBias.label}) disagree. Wait for ETF alignment before CETF confirmation.",
                supporting = supporting,
                conflicting = conflicting,
                missing = listOf("${dtfBias.label} alignment on ETF (${config.middleTf.code})"),
                rejectionReasons = listOf(reason)
            )
        }
        supporting += "ETF (${config.middleTf.code}) agrees ${etfBias.label} (${etfSmc.swingSequenceSummary})."

        // Rule 2b: ETF must have its own valid dealing range & 50% equilibrium (never substitute DTF range)
        if (validEtfPd == null) {
            val reason = "ETF (${config.middleTf.code}) dealing range is missing or invalid — cannot calculate 50% equilibrium for Premium/Discount validation."
            missing += reason
            return buildRejectedOrWaitSnapshot(
                symbol = cleanSym,
                config = config,
                nowMs = nowMs,
                fp = fp,
                dtf = dtfSummary,
                etf = etfSummary,
                cetf = cetfSummary,
                etfDealingRange = null,
                decision = SignalDecision.WAIT,
                summary = "DTF & ETF aligned ${dtfBias.label}, but ETF dealing range is missing/invalid for Premium/Discount check.",
                supporting = supporting,
                conflicting = conflicting,
                missing = missing,
                rejectionReasons = listOf(reason)
            )
        }
        val requiredZone = if (dtfBias == MarketBias.BULLISH) PdArrayZoneClass.DISCOUNT else PdArrayZoneClass.PREMIUM
        val zoneDirDesc = if (dtfBias == MarketBias.BULLISH) "below" else "above"
        supporting += "ETF (${config.middleTf.code}) 50% EQ=${FormatUtils.formatPrice(validEtfPd.equilibrium, cleanSym)} (${FormatUtils.formatPrice(validEtfPd.swingLow, cleanSym)}–${FormatUtils.formatPrice(validEtfPd.swingHigh, cleanSym)}); requires ${requiredZone.label} ($zoneDirDesc 50%)."

        // Rule 3: Identify qualifying PD arrays strictly in Discount (BUY) or Premium (SELL)
        val extraction = extractHtfPdArraysWithDiagnostics(dtfBias, dtfSmc, etfSmc)
        val htfPdArrays = extraction.qualifying
        if (htfPdArrays.isEmpty()) {
            val diag = extraction.disqualified.firstOrNull()?.second
            val reason = diag ?: "No unmitigated ${dtfBias.label} ${requiredZone.label} PD array (OB/FVG/IFVG/BB/RB) available on ETF (${config.middleTf.code}) or DTF (${config.directionTf.code})."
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
                decision = SignalDecision.WAIT,
                summary = if (diag != null) {
                    "WAIT: HTF PD array(s) disqualified under ETF ${requiredZone.label} rule ($diag)"
                } else {
                    "DTF & ETF aligned ${dtfBias.label}, but no qualifying ${requiredZone.label} HTF PD array found."
                },
                supporting = supporting,
                conflicting = conflicting,
                missing = if (missing.isEmpty()) listOf("Qualifying ${requiredZone.label} HTF PD array") else missing,
                rejectionReasons = listOf(reason)
            )
        }

        // Rule 4: Locate latest fresh same-direction CETF CHoCH or MSS
        val oppositeBias = if (dtfBias == MarketBias.BULLISH) MarketBias.BEARISH else MarketBias.BULLISH
        val latestIdx = cetfCandles.lastIndex
        val lastOppEvent = cetfSmc.structureEvents.lastOrNull { it.direction == oppositeBias }
        val freshSameDirEvents = cetfSmc.structureEvents.filter { ev ->
            ev.direction == dtfBias &&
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
                "BOS alone on CETF (${config.entryTf.code}) never qualifies as final confirmation — requires closed-candle ${dtfBias.label} CHoCH or MSS inside qualifying ${requiredZone.label} PD array."
            } else null
            val missingMsg = bosRejection
                ?: "Awaiting fresh closed-candle ${dtfBias.label} CHoCH or MSS on CETF (${config.entryTf.code}) inside qualifying ${requiredZone.label} PD array."
            if (bosRejection != null) conflicting += bosRejection
            missing += missingMsg
            val recentTap = findEarlierPdArrayInteraction(htfPdArrays, cetfCandles, latestIdx + 1)
            if (recentTap != null) {
                val p = recentTap.pdArray
                supporting += "CETF touched ${p.sourceRole.code} (${p.timeframe}) ${p.type.label} (${p.zoneClassification?.label ?: requiredZone.label}); awaiting CHoCH/MSS candle inside array."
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
                decision = SignalDecision.WAIT,
                summary = if (bosRejection != null) {
                    "DTF/ETF aligned ${dtfBias.label}. Rejected CETF BOS-only event — waiting for confirmed CHoCH or MSS inside ${requiredZone.label} array."
                } else {
                    "DTF/ETF aligned ${dtfBias.label}. Monitoring CETF (${config.entryTf.code}) for closed-candle CHoCH/MSS inside qualifying ${requiredZone.label} PD array."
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
        val confirmCandle = cetfCandles.getOrNull(confirmChochOrMss.breakCandleIndex)
        val confirmCandleClosed = confirmCandle?.closed == true
        if (!confirmCandleClosed) {
            val reason = "CETF (${config.entryTf.code}) ${confirmChochOrMss.type.label} is on an unclosed candle — unfinished candles never qualify as confirmation."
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

        // Rule 5: The ACTUAL CETF CHoCH/MSS confirmation candle MUST occur inside the qualifying HTF PD array
        val htfInteraction = findHtfPdArrayInteraction(
            htfPdArrays = htfPdArrays,
            cetfClosed = cetfCandles,
            confirmationCandleIndex = confirmChochOrMss.breakCandleIndex
        )

        if (htfInteraction == null) {
            val disqualifiedAtConfirm = findHtfPdArrayInteraction(
                htfPdArrays = extraction.disqualified.map { it.first },
                cetfClosed = cetfCandles,
                confirmationCandleIndex = confirmChochOrMss.breakCandleIndex
            )
            val earlierTap = findEarlierPdArrayInteraction(
                htfPdArrays = htfPdArrays,
                cetfClosed = cetfCandles,
                beforeCandleIndex = confirmChochOrMss.breakCandleIndex
            )
            val reason = when {
                disqualifiedAtConfirm != null -> {
                    val badReason = extraction.disqualified.firstOrNull { it.first.id == disqualifiedAtConfirm.pdArray.id }?.second
                    "CETF ${confirmChochOrMss.type.label} confirmation candle occurred inside disqualified ${disqualifiedAtConfirm.pdArray.sourceRole.code} ${disqualifiedAtConfirm.pdArray.type.label}: ${badReason ?: "violates ${requiredZone.label} rule"}."
                }
                earlierTap != null -> {
                    "CETF ${confirmChochOrMss.type.label} confirmation candle occurred outside qualifying ${earlierTap.pdArray.sourceRole.code} ${earlierTap.pdArray.type.label} (${earlierTap.pdArray.zoneClassification?.label ?: requiredZone.label}); earlier CETF interaction does not substitute."
                }
                else -> {
                    "CETF printed ${confirmChochOrMss.type.label}, but confirmation candle occurred outside any qualifying DTF/ETF ${requiredZone.label} PD array. CETF-local PD arrays alone do not qualify."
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
                decision = SignalDecision.WAIT,
                summary = "Rejected: CETF ${confirmChochOrMss.type.label} confirmation candle did not occur inside a qualifying ${requiredZone.label} HTF PD array.",
                htfPdArrayInteraction = null,
                confirmationEventType = confirmChochOrMss.type,
                confirmationEventTimestampMs = confirmChochOrMss.timestampMs,
                supporting = supporting,
                conflicting = conflicting,
                missing = listOf("CETF ${confirmChochOrMss.type.label} candle inside qualifying ${requiredZone.label} DTF/ETF PD array"),
                rejectionReasons = listOf(reason)
            )
        }

        val tappedPd = htfInteraction.pdArray
        val pdZoneLabel = tappedPd.zoneClassification?.label ?: requiredZone.label
        supporting += "CETF ${confirmChochOrMss.type.label} candle occurred inside ${tappedPd.sourceRole.code} (${tappedPd.timeframe}) ${tappedPd.type.label} [$pdZoneLabel · ${FormatUtils.formatPrice(tappedPd.lower, cleanSym)}–${FormatUtils.formatPrice(tappedPd.upper, cleanSym)}]."
        supporting += "CETF (${config.entryTf.code}) confirmed closed-candle ${dtfBias.label} ${confirmChochOrMss.type.label} @ ${FormatUtils.formatPrice(confirmChochOrMss.levelPrice, cleanSym)}."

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
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = cetfCandles,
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
            confirmationBreakCandleIndex = confirmChochOrMss.breakCandleIndex
        )

        val validatedPlan = plan?.copy(
            calculatedRrTp1 = safety.calculatedRrTp1 ?: plan.calculatedRrTp1,
            calculatedRrTp2 = safety.calculatedRrTp2 ?: plan.calculatedRrTp2
        )

        val explanation = if (safety.approved && validatedPlan != null) {
            "DTF (${config.directionTf.code}) ${dtfBias.label} → ETF (${config.middleTf.code}) ${etfBias.label} · $pdZoneLabel ${tappedPd.sourceRole.code} ${tappedPd.type.label} → " +
                "CETF (${config.entryTf.code}) closed-candle ${confirmChochOrMss.type.label} inside PD array."
        } else {
            "Setup rejected: ${safety.rejectionReasons.firstOrNull() ?: "Failed safety check."}"
        }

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
            }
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
        val etfPdValid = isValidDealingRange(etfDealingRange)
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
                    name = "ETF Premium/Discount Range & Array",
                    passed = etfPdValid && zoneMatched,
                    detail = when {
                        !etfPdValid -> "ETF dealing range missing/invalid"
                        htfPdArrayInteraction == null -> rejectionReasons.firstOrNull { it.contains("equilibrium", true) || it.contains("Discount", true) || it.contains("Premium", true) }
                            ?: "No qualifying ${requiredZone?.label ?: ""} PD array hit on confirmation candle"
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
            lifecycleStatus = SignalLifecycleStatus.REJECTED
        )
    }
}
