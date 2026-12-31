package com.example.domain.engine

import com.example.core.FormatUtils
import com.example.data.model.EtfRangeVerificationReport
import com.example.data.model.FeedStatus
import com.example.data.model.MarketBias
import com.example.data.model.MarketQuote
import com.example.data.model.MitigationStatus
import com.example.data.model.MtfAnalysisResult
import com.example.data.model.MtfConfig
import com.example.data.model.PdArrayZoneClass
import com.example.data.model.SetupStatus
import com.example.data.model.SmcAnalysisResult
import com.example.data.model.SpreadGuardConfig
import com.example.data.model.StructureEventType
import com.example.data.model.StructureTier
import com.example.data.model.TimeframeRoleSummary
import com.example.data.model.TradePlan
import com.example.data.model.ValidationCheck

/**
 * Institutional Multi-Timeframe SMC engine enforcing strict top-down alignment:
 *   Direction TF (DTF) -> Entry TF (ETF) -> Confirmation Entry TF (CETF)
 * e.g. H4 -> M15 -> M1.
 *
 * Core rule:
 * - Never emit a trade plan when ETF or CETF is printing opposite structure (e.g. LH/LL
 *   against a bullish HH/HL DTF) unless a confirmed CHOCH/MSS has shifted that timeframe
 *   back into the DTF direction after the counter-trend break.
 */
object MtfEngine {

    fun isValidHierarchy(config: MtfConfig): Boolean =
        config.directionTf.rank > config.middleTf.rank && config.middleTf.rank > config.entryTf.rank

    private data class TfAlignment(
        val aligned: Boolean,
        val opposite: Boolean,
        val shiftedByChoch: Boolean,
        val reason: String
    )

    private fun evaluateTimeframeAlignment(
        tfCode: String,
        analysis: SmcAnalysisResult,
        targetBias: MarketBias,
        requireChochOrBosEvent: Boolean
    ): TfAlignment {
        if (targetBias != MarketBias.BULLISH && targetBias != MarketBias.BEARISH) {
            return TfAlignment(false, false, false, "$tfCode awaiting directional DTF")
        }
        val oppositeBias = if (targetBias == MarketBias.BULLISH) MarketBias.BEARISH else MarketBias.BULLISH
        val expectedSeq = if (targetBias == MarketBias.BULLISH) "HH/HL" else "LH/LL"
        val oppositeSeq = if (targetBias == MarketBias.BULLISH) "LH/LL" else "HH/HL"

        val extEvents = analysis.structureEvents.filter { it.tier == StructureTier.EXTERNAL }
        val relevantEvents = if (requireChochOrBosEvent) analysis.structureEvents else extEvents

        val maxChochAgeBars = 30
        val latestCandleIdx = maxOf(
            analysis.lastClosedCandleIndex,
            analysis.structureEvents.maxOfOrNull { it.breakCandleIndex } ?: 0
        )
        val lastOppositeEvent = relevantEvents.lastOrNull { it.direction == oppositeBias }
        val lastAlignedChochOrMss = relevantEvents.lastOrNull {
            val freshEnough = !requireChochOrBosEvent || (latestCandleIdx - it.breakCandleIndex) <= maxChochAgeBars
            freshEnough &&
                it.direction == targetBias &&
                (it.type == StructureEventType.CHOCH || it.type == StructureEventType.MSS) &&
                (lastOppositeEvent == null || it.timestampMs >= lastOppositeEvent.timestampMs)
        }
        val lastAlignedBos = extEvents.lastOrNull {
            val freshEnough = !requireChochOrBosEvent || (latestCandleIdx - it.breakCandleIndex) <= maxChochAgeBars
            freshEnough &&
                it.direction == targetBias &&
                it.type == StructureEventType.BOS &&
                (lastOppositeEvent == null || it.timestampMs >= lastOppositeEvent.timestampMs)
        }

        val seqBias = analysis.swingSequenceBias
        val extBias = analysis.bias
        val seqText = analysis.swingSequenceSummary

        val swingsOpposite = seqBias == oppositeBias || (extBias == oppositeBias && lastAlignedChochOrMss == null)

        // If this timeframe was printing opposite structure, ONLY a subsequent fresh CHOCH/MSS flips it back
        if (lastAlignedChochOrMss != null) {
            val dispNote = if (lastAlignedChochOrMss.hasDisplacement) " with displacement" else ""
            return TfAlignment(
                aligned = true,
                opposite = false,
                shiftedByChoch = true,
                reason = "$tfCode printed fresh ${targetBias.label} ${lastAlignedChochOrMss.type.label}$dispNote (swings: $seqText)"
            )
        }

        if (swingsOpposite) {
            val requiredChoch = "${targetBias.label} CHOCH/MSS"
            return TfAlignment(
                aligned = false,
                opposite = true,
                shiftedByChoch = false,
                reason = "$tfCode is ${oppositeBias.label} ($oppositeSeq: $seqText) — opposite DTF. Wait for $requiredChoch first."
            )
        }

        val swingsAligned = seqBias == targetBias || extBias == targetBias
        if (requireChochOrBosEvent) {
            val conf = lastAlignedChochOrMss ?: lastAlignedBos
            return if (conf != null && swingsAligned) {
                TfAlignment(
                    aligned = true,
                    opposite = false,
                    shiftedByChoch = conf.type == StructureEventType.CHOCH || conf.type == StructureEventType.MSS,
                    reason = "$tfCode confirmed fresh ${conf.tier.label} ${conf.direction.label} ${conf.type.label} (${expectedSeq}: $seqText)"
                )
            } else {
                TfAlignment(
                    aligned = false,
                    opposite = false,
                    shiftedByChoch = false,
                    reason = "Awaiting fresh ${targetBias.label} CHOCH/MSS/BOS matching $expectedSeq on $tfCode (current: $seqText)"
                )
            }
        }

        return if (swingsAligned && lastOppositeEvent == null || (swingsAligned && lastAlignedBos != null)) {
            TfAlignment(
                aligned = true,
                opposite = false,
                shiftedByChoch = false,
                reason = "$tfCode aligned ${targetBias.label} ($expectedSeq: $seqText)"
            )
        } else if (swingsAligned) {
            // External swings agree with DTF, yet a recent opposite break occurred without a fresh CHOCH/MSS
            TfAlignment(
                aligned = false,
                opposite = true,
                shiftedByChoch = false,
                reason = "$tfCode had a recent ${oppositeBias.label} break without a ${targetBias.label} CHOCH/MSS yet (swings: $seqText)"
            )
        } else {
            TfAlignment(
                aligned = false,
                opposite = false,
                shiftedByChoch = false,
                reason = "$tfCode is ${extBias.label} (no $expectedSeq alignment yet; swings: $seqText)"
            )
        }
    }

    fun analyze(
        symbol: String,
        config: MtfConfig,
        dtf: SmcAnalysisResult,
        mtf: SmcAnalysisResult,
        etf: SmcAnalysisResult,
        nowMs: Long = System.currentTimeMillis(),
        quote: MarketQuote? = null,
        spreadGuard: SpreadGuardConfig = SpreadGuardConfig()
    ): MtfAnalysisResult {
        val primaryBias = dtf.bias
        val directional = primaryBias == MarketBias.BULLISH || primaryBias == MarketBias.BEARISH
        val dtfSeqLabel = if (primaryBias == MarketBias.BULLISH) "HH/HL" else if (primaryBias == MarketBias.BEARISH) "LH/LL" else "Ranging"

        val etfAlign = evaluateTimeframeAlignment(
            tfCode = config.middleTf.code,
            analysis = mtf,
            targetBias = primaryBias,
            requireChochOrBosEvent = false
        )
        val cetfAlign = evaluateTimeframeAlignment(
            tfCode = config.entryTf.code,
            analysis = etf,
            targetBias = primaryBias,
            requireChochOrBosEvent = true
        )

        val roleSummaries = listOf(
            TimeframeRoleSummary(
                roleLabel = "Direction (DTF)",
                timeframe = config.directionTf,
                bias = dtf.bias,
                alignedWithDirection = directional,
                keyPoints = buildList {
                    add("Structure: ${dtf.bias.label} ($dtfSeqLabel) · Swings: ${dtf.swingSequenceSummary}")
                    dtf.latestBos?.let { add("Latest BOS: ${it.direction.label} @ ${FormatUtils.formatPrice(it.levelPrice, symbol)}") }
                    dtf.latestChoch?.let { add("Latest CHOCH: ${it.direction.label} @ ${FormatUtils.formatPrice(it.levelPrice, symbol)}") }
                    dtf.premiumDiscount?.let { add("Dealing Range: ${it.zoneLabel} (${it.rangePercent.toInt()}%)") }
                }
            ),
            TimeframeRoleSummary(
                roleLabel = "Entry (ETF)",
                timeframe = config.middleTf,
                bias = mtf.bias,
                alignedWithDirection = etfAlign.aligned,
                keyPoints = buildList {
                    add(etfAlign.reason)
                    add("Unmitigated FVGs: ${mtf.unmitigatedFvgs.size} · Active OBs: ${mtf.activeOrderBlocks.size}")
                    mtf.sweeps.lastOrNull()?.let { add("Recent Sweep: ${it.direction.label} (${it.levelLabel})") }
                }
            ),
            TimeframeRoleSummary(
                roleLabel = "Confirm (CETF)",
                timeframe = config.entryTf,
                bias = etf.bias,
                alignedWithDirection = cetfAlign.aligned,
                keyPoints = buildList {
                    add(cetfAlign.reason)
                    etf.structureEvents.lastOrNull()?.let { add("Last Event: ${it.tier.label} ${it.direction.label} ${it.type.label} @ ${FormatUtils.formatPrice(it.levelPrice, symbol)}") }
                    add("Recent Displacements: ${etf.displacements.takeLast(3).size}")
                }
            )
        )

        val checks = mutableListOf<ValidationCheck>()
        // 1. Valid TF hierarchy: DTF > ETF > CETF
        val hierarchyOk = isValidHierarchy(config)
        checks += ValidationCheck(
            "Timeframe hierarchy (DTF > ETF > CETF)",
            hierarchyOk,
            "${config.directionTf.code} > ${config.middleTf.code} > ${config.entryTf.code}",
            required = true
        )

        // 2. DTF directional bias (HH/HL or LH/LL)
        checks += ValidationCheck(
            "DTF swing bias ($dtfSeqLabel)",
            directional,
            if (directional) "${config.directionTf.code} is ${primaryBias.label} (${dtf.swingSequenceSummary})"
            else "${config.directionTf.code} is ${primaryBias.label} — no forced directional bias",
            required = true
        )

        // 3. ETF (middleTf) strict alignment OR confirmed CHOCH/MSS into DTF direction
        checks += ValidationCheck(
            "ETF alignment (${config.middleTf.code})",
            etfAlign.aligned,
            etfAlign.reason,
            required = true
        )

        // 4. CETF (entryTf) confirmation — aligned HH/HL or LH/LL or fresh CHOCH/MSS shifting into DTF
        checks += ValidationCheck(
            "CETF CHOCH/MSS confirm (${config.entryTf.code})",
            cetfAlign.aligned,
            cetfAlign.reason,
            required = config.requireEtfConfirmation
        )

        // 5. Strict ETF Premium / Discount alignment (never use DTF dealing range; buy < 50% Discount, sell > 50% Premium; exact 50% excluded)
        val etfReport = EtfDealingRangeAuthority.verifyEtfDealingRange(
            symbol = symbol,
            expectedEtfTimeframe = config.middleTf.code,
            expectedBias = primaryBias,
            etfSmc = mtf
        )
        val pd = mtf.premiumDiscount
        val priceZone = EtfDealingRangeAuthority.classifyPrice(mtf.currentPrice, etfReport)
        val pdAligned = etfReport.isVerified && when (primaryBias) {
            MarketBias.BULLISH -> priceZone == PdArrayZoneClass.DISCOUNT
            MarketBias.BEARISH -> priceZone == PdArrayZoneClass.PREMIUM
            else -> false
        }
        val oteNote = if (pd != null && pd.isInOteFor(primaryBias)) " · ${pd.oteLabel}" else ""
        checks += ValidationCheck(
            "ETF Premium / Discount zone",
            pdAligned,
            when {
                !etfReport.isVerified -> etfReport.failureReasons.firstOrNull()
                    ?: "No valid ETF (${config.middleTf.code}) dealing range"
                pd != null -> "ETF (${config.middleTf.code}) in ${priceZone?.label ?: pd.zoneLabel} (${pd.rangePercent.toInt()}%, EQ ${FormatUtils.formatPrice(etfReport.calculatedEq50 ?: pd.equilibrium, symbol)})$oteNote"
                else -> "No valid ETF (${config.middleTf.code}) dealing range"
            },
            required = config.requirePdAlignment
        )

        // 6. ETF Liquidity sweep (bonus institutional confluence)
        val etfSweepOk = mtf.sweeps.any { it.direction == primaryBias }
        checks += ValidationCheck(
            "ETF liquidity sweep",
            etfSweepOk,
            if (etfSweepOk) "Matching ${primaryBias.label} sweep detected on ${config.middleTf.code}"
            else "No ${primaryBias.label.lowercase()} sweep confirmed on ${config.middleTf.code}",
            required = config.requireMtfSweep
        )

        // Trade Plan calculation from REAL chart levels only when DTF, ETF, and CETF are NOT conflicting
        val conflictBlocked = etfAlign.opposite || cetfAlign.opposite || !etfAlign.aligned || (config.requireEtfConfirmation && !cetfAlign.aligned)
        val plan = if (directional && !conflictBlocked) {
            buildTradePlan(symbol, primaryBias, config, dtf, mtf, etf, quote, spreadGuard, etfReport)
        } else null
        val rrOk = plan != null && plan.riskReward >= config.minRiskReward
        checks += ValidationCheck(
            "Minimum R:R (${FormatUtils.formatRatio(config.minRiskReward)})",
            rrOk,
            when {
                conflictBlocked -> "Blocked until ETF/CETF align via CHOCH/MSS with ${config.directionTf.code}"
                plan != null -> "Calculated ${FormatUtils.formatRatio(plan.riskReward)} from chart levels"
                else -> "No valid SL/TP chart structure"
            },
            required = true
        )

        // Check invalidation against latest price
        val invalidated = plan != null && when (primaryBias) {
            MarketBias.BULLISH -> etf.currentPrice <= plan.invalidationLevel
            MarketBias.BEARISH -> etf.currentPrice >= plan.invalidationLevel
            else -> false
        }

        val requiredFailed = checks.filter { it.required && !it.passed }
        val status = when {
            !directional || !hierarchyOk -> SetupStatus.NO_TRADE
            invalidated -> SetupStatus.INVALIDATED
            etfAlign.opposite || cetfAlign.opposite -> SetupStatus.WAITING
            !etfAlign.aligned -> SetupStatus.WAITING
            config.requireEtfConfirmation && !cetfAlign.aligned -> SetupStatus.WAITING
            requiredFailed.isEmpty() && plan != null -> SetupStatus.CONFIRMED
            plan != null && requiredFailed.size <= 2 -> SetupStatus.DEVELOPING
            else -> SetupStatus.WAITING
        }

        val missing = requiredFailed.map { "${it.title}: ${it.detail}" }

        val bullTarget = (dtf.lastConfirmedSwingHigh?.price ?: mtf.lastConfirmedSwingHigh?.price)
            ?.let { FormatUtils.formatPrice(it, symbol) } ?: "nearest external high"
        val bearTarget = (dtf.lastConfirmedSwingLow?.price ?: mtf.lastConfirmedSwingLow?.price)
            ?.let { FormatUtils.formatPrice(it, symbol) } ?: "nearest external low"

        val bullScenario = "Bullish entry requires DTF (${config.directionTf.code}) HH/HL, ETF (${config.middleTf.code}) bullish or printing bullish CHOCH, and CETF (${config.entryTf.code}) bullish CHOCH/MSS holding protected low to target BSL at $bullTarget."
        val bearScenario = "Bearish entry requires DTF (${config.directionTf.code}) LH/LL, ETF (${config.middleTf.code}) bearish or printing bearish CHOCH, and CETF (${config.entryTf.code}) bearish CHOCH/MSS from premium supply/OB to target SSL at $bearTarget."

        return MtfAnalysisResult(
            symbol = symbol,
            config = config,
            directionAnalysis = dtf,
            middleAnalysis = mtf,
            entryAnalysis = etf,
            roleSummaries = roleSummaries,
            validationChecks = checks,
            status = status,
            tradePlan = if (status == SetupStatus.CONFIRMED || status == SetupStatus.DEVELOPING) plan else null,
            bullishScenario = bullScenario,
            bearishScenario = bearScenario,
            missingConditions = missing,
            generatedAtMs = nowMs
        )
    }

    fun calculateRiskReward(direction: MarketBias, entry: Double, stopLoss: Double, takeProfit: Double): Double? {
        if (entry <= 0 || stopLoss <= 0 || takeProfit <= 0) return null
        return when (direction) {
            MarketBias.BULLISH -> {
                val risk = entry - stopLoss
                val reward = takeProfit - entry
                if (risk > 0 && reward > 0) reward / risk else null
            }
            MarketBias.BEARISH -> {
                val risk = stopLoss - entry
                val reward = entry - takeProfit
                if (risk > 0 && reward > 0) reward / risk else null
            }
            else -> null
        }
    }

    /**
     * Computes a chart-grounded trade plan directly from the active chart timeframe's SMC analysis
     * using the user's real minimum R:R setting.
     */
    fun buildChartTradePlan(
        symbol: String,
        smc: SmcAnalysisResult,
        quote: MarketQuote? = null,
        minRiskReward: Double = 2.0,
        spreadGuard: SpreadGuardConfig = SpreadGuardConfig()
    ): TradePlan? {
        if (smc.bias != MarketBias.BULLISH && smc.bias != MarketBias.BEARISH) return null
        return buildTradePlan(
            symbol = symbol,
            bias = smc.bias,
            config = MtfConfig(minRiskReward = minRiskReward),
            dtf = smc,
            mtf = smc,
            etf = smc,
            quote = quote,
            spreadGuard = spreadGuard
        )?.copy(timeframe = smc.timeframe)
    }

    private fun computeVolatilityBuffer(
        symbol: String,
        etf: SmcAnalysisResult,
        mtf: SmcAnalysisResult,
        entryMid: Double,
        quote: MarketQuote?,
        spreadGuard: SpreadGuardConfig
    ): Double {
        val atr = etf.atrValue.takeIf { it > 0.0 } ?: mtf.atrValue
        val atrBuf = if (atr > 0.0) {
            (atr * 0.35).coerceIn(entryMid * 0.0002, entryMid * 0.015)
        } else {
            entryMid * 0.0012
        }
        val customSpread = spreadGuard.customSpreadFor(symbol)
        val spreadBuf = (customSpread ?: quote?.spread ?: 0.0).coerceAtLeast(0.0) * 1.25
        return maxOf(atrBuf, spreadBuf)
    }

    private fun evaluateSpreadWarning(
        symbol: String,
        risk: Double,
        quote: MarketQuote?,
        spreadGuard: SpreadGuardConfig
    ): String? {
        val customSpread = spreadGuard.customSpreadFor(symbol)
        if (customSpread == null) {
            if (quote == null) return null
            if (quote.feedStatus == FeedStatus.DELAYED) {
                return "Market closed or delayed reference quote — verify live broker spread before entry."
            }
        }
        val spread = customSpread ?: quote?.spread
        if (spread == null) {
            return if (quote?.isBackupProvider == true) {
                "Backup live feed (bid/ask spread omitted) — verify broker spread before entry."
            } else null
        }
        val maxRatio = spreadGuard.effectiveMaxSpreadRatio
        val maxPct = (maxRatio * 100.0).toInt()
        if (spread > 0.0 && risk > 0.0 && spread > risk * maxRatio) {
            val pct = (spread / risk * 100.0).toInt()
            val prefix = if (customSpread != null) "Custom spread" else "Wide live spread"
            return "$prefix (${FormatUtils.formatPrice(spread, symbol)}, ~$pct% of stop distance; limit $maxPct%)."
        }
        return null
    }

    private fun buildTradePlan(
        symbol: String,
        bias: MarketBias,
        config: MtfConfig,
        dtf: SmcAnalysisResult,
        mtf: SmcAnalysisResult,
        etf: SmcAnalysisResult,
        quote: MarketQuote? = null,
        spreadGuard: SpreadGuardConfig = SpreadGuardConfig(),
        etfVerificationOverride: EtfRangeVerificationReport? = null
    ): TradePlan? {
        val currentPrice = etf.currentPrice
        if (currentPrice <= 0.0) return null

        val isSingleChartPlan = dtf === mtf && mtf === etf
        val etfReport = etfVerificationOverride ?: EtfDealingRangeAuthority.verifyEtfDealingRange(
            symbol = symbol,
            expectedEtfTimeframe = if (isSingleChartPlan) mtf.timeframe else config.middleTf.code,
            expectedBias = bias,
            etfSmc = mtf
        )
        if (!isSingleChartPlan && config.requirePdAlignment && !etfReport.isVerified) {
            return null
        }
        val requiredZone = if (bias == MarketBias.BULLISH) PdArrayZoneClass.DISCOUNT else PdArrayZoneClass.PREMIUM
        val enforceEtfPdOnPois = !isSingleChartPlan && etfReport.isVerified

        val evidence = mutableListOf<String>()
        if (bias == MarketBias.BULLISH) {
            // Prefer nearest valid Bullish POI (ETF POIs strictly in verified Discount when verified)
            val rawFvgs = if (enforceEtfPdOnPois) {
                mtf.unmitigatedFvgs
            } else {
                mtf.unmitigatedFvgs + etf.unmitigatedFvgs
            }
            val candidateFvgs = rawFvgs
                .filter {
                    it.direction == MarketBias.BULLISH &&
                        it.lower <= currentPrice &&
                        (!enforceEtfPdOnPois || EtfDealingRangeAuthority.classifyPdArray(it.lower, it.upper, etfReport) == requiredZone)
                }
                .sortedWith(compareBy({ it.isInversion }, { kotlin.math.abs(currentPrice - it.midpoint) }))
            val rawObs = if (enforceEtfPdOnPois) {
                mtf.activeOrderBlocks
            } else {
                mtf.activeOrderBlocks + etf.activeOrderBlocks
            }
            val candidateObs = rawObs
                .filter {
                    it.direction == MarketBias.BULLISH &&
                        it.lower <= currentPrice &&
                        (!enforceEtfPdOnPois || EtfDealingRangeAuthority.classifyPdArray(it.lower, it.upper, etfReport) == requiredZone)
                }
                .sortedWith(compareBy({ !it.sweptLiquidity }, { it.tapCount }, { kotlin.math.abs(currentPrice - it.upper) }))
            val poiFvg = candidateFvgs.firstOrNull()
            val poiOb = candidateObs.firstOrNull()
            if (enforceEtfPdOnPois && poiOb == null && poiFvg == null) return null

            val rawLow = poiOb?.lower ?: poiFvg?.lower ?: etf.lastConfirmedSwingLow?.price ?: return null
            val rawHigh = poiOb?.upper ?: poiFvg?.upper ?: currentPrice
            val entryLow = minOf(rawLow, rawHigh)
            val entryHigh = maxOf(rawLow, rawHigh)
            // Use 50% Consequent Encroachment for wide FVGs / midpoint for OBs
            val entryMid = if (poiOb == null && poiFvg != null) poiFvg.consequentEncroachment else (entryLow + entryHigh) / 2.0

            val buffer = computeVolatilityBuffer(symbol, etf, mtf, entryMid, quote, spreadGuard)
            val swingStop = etf.lastConfirmedSwingLow?.price ?: mtf.lastConfirmedSwingLow?.price ?: entryLow
            val stopLoss = (minOf(swingStop, entryLow) - buffer).coerceAtLeast(entryMid * 0.02)
            val risk = (entryMid - stopLoss).takeIf { it > 0.0 } ?: return null
            val spreadWarn = evaluateSpreadWarning(symbol, risk, quote, spreadGuard)

            val structuralHighs = buildList {
                dtf.lastConfirmedSwingHigh?.price?.let(::add)
                mtf.lastConfirmedSwingHigh?.price?.let(::add)
                etf.lastConfirmedSwingHigh?.price?.let(::add)
                dtf.externalSwings.filter { it.type == com.example.data.model.SwingType.HIGH }.forEach { add(it.price) }
                mtf.externalSwings.filter { it.type == com.example.data.model.SwingType.HIGH }.forEach { add(it.price) }
                etf.externalSwings.filter { it.type == com.example.data.model.SwingType.HIGH }.forEach { add(it.price) }
                (dtf.liquidityLevels + mtf.liquidityLevels)
                    .filter { it.side.name == "BUY_SIDE" && !it.swept }
                    .forEach { add(it.price) }
            }.filter { it > entryMid + risk * 0.5 }.distinct().sorted()

            val minRrTarget = entryMid + risk * maxOf(1.5, config.minRiskReward)
            val dtfHighTarget = dtf.lastConfirmedSwingHigh?.price?.takeIf { it >= minRrTarget }
            val tp2 = dtfHighTarget
                ?: structuralHighs.lastOrNull { it >= minRrTarget }
                ?: (entryMid + risk * maxOf(3.0, config.minRiskReward + 0.5))
            val tp1Candidate = structuralHighs.firstOrNull { it >= entryMid + risk * 0.75 && it < tp2 * 0.9985 }
            val tp1 = tp1Candidate ?: if (structuralHighs.none { it < tp2 * 0.9985 }) {
                (entryMid + risk * 1.5).coerceAtMost(entryMid + (tp2 - entryMid) * 0.6)
            } else {
                entryMid + (tp2 - entryMid) * 0.5
            }

            val rr1 = calculateRiskReward(MarketBias.BULLISH, entryMid, stopLoss, tp1) ?: 0.0
            val rr2 = calculateRiskReward(MarketBias.BULLISH, entryMid, stopLoss, tp2) ?: return null
            if (poiOb != null) evidence += "Bullish OB (${poiOb.timeframe}) ${FormatUtils.formatPrice(poiOb.lower, symbol)}–${FormatUtils.formatPrice(poiOb.upper, symbol)}"
            if (poiFvg != null) evidence += "Unmitigated Bullish FVG (${poiFvg.timeframe}) midpoint ${FormatUtils.formatPrice(poiFvg.midpoint, symbol)}"
            etf.structureEvents.lastOrNull { it.direction == MarketBias.BULLISH && it.tier == StructureTier.EXTERNAL }?.let {
                evidence += "${it.type.label} on ${it.timeframe} @ ${FormatUtils.formatPrice(it.levelPrice, symbol)}"
            }
            if (etf.atrValue > 0.0) {
                evidence += "ATR SL buffer: ${FormatUtils.formatPrice(buffer, symbol)}"
            }
            if (structuralHighs.isEmpty()) {
                evidence += "Breakout extension 1.5R / 3.0R"
            }
            evidence += "TP1 ${FormatUtils.formatPrice(tp1, symbol)} (${FormatUtils.formatRatio(rr1)}) · TP2 ${FormatUtils.formatPrice(tp2, symbol)} (${FormatUtils.formatRatio(rr2)})"

            return TradePlan(
                symbol = symbol,
                direction = MarketBias.BULLISH,
                entryZoneLow = entryLow,
                entryZoneHigh = entryHigh,
                entryMid = entryMid,
                stopLoss = stopLoss,
                takeProfit = tp2,
                takeProfit1 = tp1,
                takeProfit2 = tp2,
                riskReward = rr2,
                riskRewardTp1 = rr1,
                riskRewardTp2 = rr2,
                invalidationLevel = stopLoss,
                timeframe = config.entryTf.code,
                evidence = evidence,
                invalidationReason = "Candle close below protected swing low (${FormatUtils.formatPrice(stopLoss, symbol)}) invalidates bullish thesis.",
                atrBuffer = buffer,
                spreadWarning = spreadWarn
            )
        } else {
            val rawFvgs = if (enforceEtfPdOnPois) {
                mtf.unmitigatedFvgs
            } else {
                mtf.unmitigatedFvgs + etf.unmitigatedFvgs
            }
            val candidateFvgs = rawFvgs
                .filter {
                    it.direction == MarketBias.BEARISH &&
                        it.upper >= currentPrice &&
                        (!enforceEtfPdOnPois || EtfDealingRangeAuthority.classifyPdArray(it.lower, it.upper, etfReport) == requiredZone)
                }
                .sortedWith(compareBy({ it.isInversion }, { kotlin.math.abs(it.midpoint - currentPrice) }))
            val rawObs = if (enforceEtfPdOnPois) {
                mtf.activeOrderBlocks
            } else {
                mtf.activeOrderBlocks + etf.activeOrderBlocks
            }
            val candidateObs = rawObs
                .filter {
                    it.direction == MarketBias.BEARISH &&
                        it.upper >= currentPrice &&
                        (!enforceEtfPdOnPois || EtfDealingRangeAuthority.classifyPdArray(it.lower, it.upper, etfReport) == requiredZone)
                }
                .sortedWith(compareBy({ !it.sweptLiquidity }, { it.tapCount }, { kotlin.math.abs(it.lower - currentPrice) }))
            val poiFvg = candidateFvgs.firstOrNull()
            val poiOb = candidateObs.firstOrNull()
            if (enforceEtfPdOnPois && poiOb == null && poiFvg == null) return null

            val rawHigh = poiOb?.upper ?: poiFvg?.upper ?: etf.lastConfirmedSwingHigh?.price ?: return null
            val rawLow = poiOb?.lower ?: poiFvg?.lower ?: currentPrice
            val entryLow = minOf(rawLow, rawHigh)
            val entryHigh = maxOf(rawLow, rawHigh)
            val entryMid = if (poiOb == null && poiFvg != null) poiFvg.consequentEncroachment else (entryLow + entryHigh) / 2.0

            val buffer = computeVolatilityBuffer(symbol, etf, mtf, entryMid, quote, spreadGuard)
            val swingStop = etf.lastConfirmedSwingHigh?.price ?: mtf.lastConfirmedSwingHigh?.price ?: entryHigh
            val stopLoss = maxOf(swingStop, entryHigh) + buffer
            val risk = (stopLoss - entryMid).takeIf { it > 0.0 } ?: return null
            val spreadWarn = evaluateSpreadWarning(symbol, risk, quote, spreadGuard)

            val structuralLows = buildList {
                dtf.lastConfirmedSwingLow?.price?.let(::add)
                mtf.lastConfirmedSwingLow?.price?.let(::add)
                etf.lastConfirmedSwingLow?.price?.let(::add)
                dtf.externalSwings.filter { it.type == com.example.data.model.SwingType.LOW }.forEach { add(it.price) }
                mtf.externalSwings.filter { it.type == com.example.data.model.SwingType.LOW }.forEach { add(it.price) }
                etf.externalSwings.filter { it.type == com.example.data.model.SwingType.LOW }.forEach { add(it.price) }
                (dtf.liquidityLevels + mtf.liquidityLevels)
                    .filter { it.side.name == "SELL_SIDE" && !it.swept }
                    .forEach { add(it.price) }
            }.filter { it > 0.0 && it < entryMid - risk * 0.5 }.distinct().sortedDescending()

            val maxTp2Floor = (entryMid * 0.05).coerceAtLeast(1e-6)
            val minRrTarget = entryMid - risk * maxOf(1.5, config.minRiskReward)
            val dtfLowTarget = dtf.lastConfirmedSwingLow?.price?.takeIf { it > 0.0 && it <= minRrTarget }
            val tp2 = (dtfLowTarget
                ?: structuralLows.lastOrNull { it > 0.0 && it <= minRrTarget }
                ?: (entryMid - risk * maxOf(3.0, config.minRiskReward + 0.5)).coerceAtLeast(maxTp2Floor))
            val tp1Candidate = structuralLows.firstOrNull { it <= entryMid - risk * 0.75 && it > tp2 * 1.0015 }
            val tp1 = tp1Candidate ?: if (structuralLows.none { it > tp2 * 1.0015 }) {
                (entryMid - risk * 1.5).coerceAtLeast(entryMid - (entryMid - tp2) * 0.6)
            } else {
                entryMid - (entryMid - tp2) * 0.5
            }

            val rr1 = calculateRiskReward(MarketBias.BEARISH, entryMid, stopLoss, tp1) ?: 0.0
            val rr2 = calculateRiskReward(MarketBias.BEARISH, entryMid, stopLoss, tp2) ?: return null
            if (poiOb != null) evidence += "Bearish OB (${poiOb.timeframe}) ${FormatUtils.formatPrice(poiOb.lower, symbol)}–${FormatUtils.formatPrice(poiOb.upper, symbol)}"
            if (poiFvg != null) evidence += "Unmitigated Bearish FVG (${poiFvg.timeframe}) midpoint ${FormatUtils.formatPrice(poiFvg.midpoint, symbol)}"
            etf.structureEvents.lastOrNull { it.direction == MarketBias.BEARISH && it.tier == StructureTier.EXTERNAL }?.let {
                evidence += "${it.type.label} on ${it.timeframe} @ ${FormatUtils.formatPrice(it.levelPrice, symbol)}"
            }
            if (etf.atrValue > 0.0) {
                evidence += "ATR SL buffer: ${FormatUtils.formatPrice(buffer, symbol)}"
            }
            if (structuralLows.isEmpty()) {
                evidence += "Breakout extension 1.5R / 3.0R"
            }
            evidence += "TP1 ${FormatUtils.formatPrice(tp1, symbol)} (${FormatUtils.formatRatio(rr1)}) · TP2 ${FormatUtils.formatPrice(tp2, symbol)} (${FormatUtils.formatRatio(rr2)})"

            return TradePlan(
                symbol = symbol,
                direction = MarketBias.BEARISH,
                entryZoneLow = entryLow,
                entryZoneHigh = entryHigh,
                entryMid = entryMid,
                stopLoss = stopLoss,
                takeProfit = tp2,
                takeProfit1 = tp1,
                takeProfit2 = tp2,
                riskReward = rr2,
                riskRewardTp1 = rr1,
                riskRewardTp2 = rr2,
                invalidationLevel = stopLoss,
                timeframe = config.entryTf.code,
                evidence = evidence,
                invalidationReason = "Candle close above protected swing high (${FormatUtils.formatPrice(stopLoss, symbol)}) invalidates bearish thesis.",
                atrBuffer = buffer,
                spreadWarning = spreadWarn
            )
        }
    }
}
