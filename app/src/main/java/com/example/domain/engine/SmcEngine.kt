package com.example.domain.engine

import com.example.core.FormatUtils
import com.example.data.model.BreakMethod
import com.example.data.model.Candle
import com.example.data.model.DisplacementEvent
import com.example.data.model.FvgZone
import com.example.data.model.LiquidityLevel
import com.example.data.model.LiquiditySide
import com.example.data.model.LiquiditySweep
import com.example.data.model.MarketBias
import com.example.data.model.MitigationStatus
import com.example.data.model.OrderBlock
import com.example.data.model.PremiumDiscountRange
import com.example.data.model.SessionLevelSet
import com.example.data.model.SmcAnalysisResult
import com.example.data.model.SmcConfig
import com.example.data.model.StructureEvent
import com.example.data.model.StructureEventType
import com.example.data.model.StructureLabel
import com.example.data.model.StructureTier
import com.example.data.model.SwingPoint
import com.example.data.model.SwingType
import kotlin.math.abs

/**
 * Deterministic Smart Money Concepts (SMC) & Inner Circle Trader (ICT) analysis engine.
 * - Clean-room Kotlin implementation of dual-tier (external & internal) market structure concepts
 *   inspired by the LuxAlgo "Smart Money Concepts [LUX]" methodology (licensed CC BY-NC-SA 4.0).
 *   No Pine Script source code is copied verbatim; calculations are written from scratch in Kotlin.
 * - Uses only closed candles for confirmed historical structure to prevent repainting / look-ahead bias.
 * - Keeps internal and external swings strictly separated (deduplicating identical external levels).
 * - Computes Strong/Weak trailing High & Low labels (visual context only; signal safety strictly
 *   uses confirmed external swing boundaries).
 * - Fixes Pine Script's minor parenthesis typo in internal confluence and copy-paste alert messages.
 */
object SmcEngine {

    fun analyze(
        symbol: String,
        timeframe: String,
        allCandles: List<Candle>,
        config: SmcConfig = SmcConfig(),
        nowMs: Long = System.currentTimeMillis(),
        sessionLevels: SessionLevelSet? = null
    ): SmcAnalysisResult {
        val sorted = allCandles
            .filter { it.open > 0 && it.high >= it.low && it.close > 0 && it.openTimeMs > 0 }
            .distinctBy { it.openTimeMs }
            .sortedBy { it.openTimeMs }

        if (sorted.size < 10) {
            val latest = sorted.lastOrNull()
            return SmcAnalysisResult(
                symbol = symbol,
                timeframe = timeframe,
                analyzedAtMs = nowMs,
                lastCandleTimeMs = latest?.openTimeMs ?: 0L,
                currentPrice = latest?.close ?: 0.0,
                bias = MarketBias.UNCLEAR,
                externalSwings = emptyList(),
                internalSwings = emptyList(),
                structureEvents = emptyList(),
                fvgs = emptyList(),
                orderBlocks = emptyList(),
                liquidityLevels = emptyList(),
                sweeps = emptyList(),
                premiumDiscount = null,
                displacements = emptyList(),
                consolidation = false,
                summaryExplanation = "Insufficient closed candle history (${sorted.size} candles) to evaluate $timeframe structure reliably.",
                lastClosedCandleIndex = (sorted.size - 1).coerceAtLeast(0)
            )
        }

        // Separate closed candles for confirmed structure evaluation
        val closedCandles = sorted.filter { it.closed }.ifEmpty { sorted.dropLast(1) }
        val currentPrice = sorted.last().close

        val externalSwings = classifySwings(
            detectSwings(closedCandles, config.externalLeftBars, config.externalRightBars, StructureTier.EXTERNAL, timeframe)
        )
        val internalSwings = classifySwings(
            detectSwings(closedCandles, config.internalLeftBars, config.internalRightBars, StructureTier.INTERNAL, timeframe)
        )

        val atrSeries = computeAtr(closedCandles, period = 14)
        val displacements = detectDisplacement(closedCandles, atrSeries, config.displacementAtrMultiple)
        val fvgs = detectFvgs(closedCandles, symbol, timeframe, config.minFvgPct, atrSeries)

        val structureEvents = detectStructureEvents(
            candles = closedCandles,
            swings = externalSwings,
            tier = StructureTier.EXTERNAL,
            rightBars = config.externalRightBars,
            symbol = symbol,
            timeframe = timeframe,
            method = config.breakMethod,
            displacements = displacements,
            fvgs = fvgs
        ) + detectStructureEvents(
            candles = closedCandles,
            swings = internalSwings,
            tier = StructureTier.INTERNAL,
            rightBars = config.internalRightBars,
            symbol = symbol,
            timeframe = timeframe,
            method = config.breakMethod,
            displacements = displacements,
            fvgs = fvgs,
            excludedExternalPrices = externalSwings.filter { it.confirmed }.map { it.price },
            symbolTolRef = closedCandles.lastOrNull()?.close ?: 1.0
        )

        val sortedEvents = structureEvents.sortedWith(compareBy({ it.timestampMs }, { it.tier.ordinal }))
        val orderBlocks = detectOrderBlocks(closedCandles, sortedEvents, timeframe, externalSwings, atrSeries)
        val rejectionBlocks = detectRejectionBlocks(closedCandles, timeframe, atrSeries, externalSwings)
        val breakerBlocks = detectBreakerBlocks(closedCandles, orderBlocks, sortedEvents, timeframe)
        val liquidityLevels = detectLiquidityLevels(
            candles = closedCandles,
            swings = externalSwings,
            tolerancePct = config.equalLevelTolerancePct,
            symbol = symbol,
            atrValue = atrSeries.lastOrNull() ?: 0.0,
            sessionLevels = sessionLevels
        )
        val sweeps = detectLiquiditySweeps(closedCandles, liquidityLevels, config.sweepMethod, symbol, timeframe)

        val extEvents = sortedEvents.filter { it.tier == StructureTier.EXTERNAL }
        val consolidation = detectConsolidation(closedCandles, extEvents, atrSeries)
        val bias = determineBias(extEvents, externalSwings, consolidation)

        val premiumDiscount = computeActiveDealingRange(closedCandles, externalSwings, extEvents, currentPrice, bias, timeframe)
        val strongWeakLevels = computeStrongWeakLevels(closedCandles, externalSwings, bias, timeframe)

        val summary = buildSummaryExplanation(symbol, timeframe, bias, sortedEvents, fvgs, orderBlocks, sweeps, premiumDiscount, consolidation)

        return SmcAnalysisResult(
            symbol = symbol,
            timeframe = timeframe,
            analyzedAtMs = nowMs,
            lastCandleTimeMs = sorted.last().openTimeMs,
            currentPrice = currentPrice,
            bias = bias,
            externalSwings = externalSwings,
            internalSwings = internalSwings,
            structureEvents = sortedEvents,
            fvgs = fvgs,
            orderBlocks = orderBlocks,
            rejectionBlocks = rejectionBlocks,
            breakerBlocks = breakerBlocks,
            liquidityLevels = liquidityLevels,
            sweeps = sweeps,
            premiumDiscount = premiumDiscount,
            displacements = displacements,
            consolidation = consolidation,
            summaryExplanation = summary,
            atrValue = atrSeries.lastOrNull() ?: 0.0,
            lastClosedCandleIndex = closedCandles.lastIndex.coerceAtLeast(0),
            strongWeakLevels = strongWeakLevels
        )
    }

    fun detectSwings(
        candles: List<Candle>,
        leftBars: Int,
        rightBars: Int,
        tier: StructureTier,
        timeframe: String
    ): List<SwingPoint> {
        val result = mutableListOf<SwingPoint>()
        if (candles.size < leftBars + 1) return result

        for (i in leftBars until candles.size) {
            val candidate = candles[i]
            val confirmed = (i + rightBars) < candles.size
            val endRight = minOf(candles.size - 1, i + rightBars)

            var isSwingHigh = true
            var isSwingLow = true

            for (j in (i - leftBars) until i) {
                if (candles[j].high >= candidate.high) isSwingHigh = false
                if (candles[j].low <= candidate.low) isSwingLow = false
            }
            for (j in (i + 1)..endRight) {
                if (candles[j].high > candidate.high) isSwingHigh = false
                if (candles[j].low < candidate.low) isSwingLow = false
            }

            // Only emit developing swings for the last rightBars window if strictly dominant
            if (isSwingHigh && (confirmed || i >= candles.size - rightBars)) {
                result.add(
                    SwingPoint(
                        index = i,
                        timestampMs = candidate.openTimeMs,
                        price = candidate.high,
                        type = SwingType.HIGH,
                        tier = tier,
                        confirmed = confirmed,
                        timeframe = timeframe
                    )
                )
            }
            if (isSwingLow && (confirmed || i >= candles.size - rightBars)) {
                result.add(
                    SwingPoint(
                        index = i,
                        timestampMs = candidate.openTimeMs,
                        price = candidate.low,
                        type = SwingType.LOW,
                        tier = tier,
                        confirmed = confirmed,
                        timeframe = timeframe
                    )
                )
            }
        }
        return result
    }

    private fun classifySwings(raw: List<SwingPoint>): List<SwingPoint> {
        var prevHigh: Double? = null
        var prevLow: Double? = null
        return raw.map { pt ->
            when (pt.type) {
                SwingType.HIGH -> {
                    val label = prevHigh?.let { if (pt.price >= it) StructureLabel.HH else StructureLabel.LH }
                    if (pt.confirmed) prevHigh = pt.price
                    pt.copy(label = label)
                }
                SwingType.LOW -> {
                    val label = prevLow?.let { if (pt.price >= it) StructureLabel.HL else StructureLabel.LL }
                    if (pt.confirmed) prevLow = pt.price
                    pt.copy(label = label)
                }
            }
        }
    }

    fun computeAtr(candles: List<Candle>, period: Int = 14): List<Double> {
        if (candles.isEmpty()) return emptyList()
        val tr = MutableList(candles.size) { 0.0 }
        tr[0] = candles[0].totalRange
        for (i in 1 until candles.size) {
            val prevClose = candles[i - 1].close
            val c = candles[i]
            tr[i] = maxOf(
                c.high - c.low,
                abs(c.high - prevClose),
                abs(c.low - prevClose)
            )
        }
        val atr = MutableList(candles.size) { tr[0] }
        for (i in candles.indices) {
            val start = (i - period + 1).coerceAtLeast(0)
            val slice = tr.subList(start, i + 1)
            atr[i] = slice.average()
        }
        return atr
    }

    fun detectDisplacement(
        candles: List<Candle>,
        atr: List<Double>,
        minAtrMultiple: Double
    ): List<DisplacementEvent> {
        val out = mutableListOf<DisplacementEvent>()
        for (i in 1 until candles.size) {
            val c = candles[i]
            val currentAtr = atr.getOrElse(i) { c.totalRange }.coerceAtLeast(1e-9)
            val bodyRatio = if (c.totalRange > 0) c.bodySize / c.totalRange else 0.0
            val atrMult = c.bodySize / currentAtr
            if (bodyRatio >= 0.65 && atrMult >= minAtrMultiple) {
                out.add(
                    DisplacementEvent(
                        candleIndex = i,
                        timestampMs = c.openTimeMs,
                        direction = if (c.bullish) MarketBias.BULLISH else MarketBias.BEARISH,
                        bodyRatio = bodyRatio,
                        atrMultiple = atrMult
                    )
                )
            }
        }
        return out
    }

    fun detectFvgs(
        candles: List<Candle>,
        symbol: String,
        timeframe: String,
        minGapPct: Double,
        atrSeries: List<Double> = emptyList()
    ): List<FvgZone> {
        val out = mutableListOf<FvgZone>()
        for (i in 2 until candles.size) {
            val c1 = candles[i - 2]
            val c2 = candles[i - 1]
            val c3 = candles[i]
            val localAtr = atrSeries.getOrNull(i - 1)?.takeIf { it > 0.0 } ?: 0.0

            // Bullish FVG: c1.high < c3.low
            if (c1.high < c3.low && c2.close > c1.high) {
                val gap = c3.low - c1.high
                val gapPct = (gap / c2.close) * 100.0
                val atrOk = localAtr <= 0.0 || gap >= localAtr * 0.12
                if (gapPct >= minGapPct && atrOk) {
                    val (status, pct) = evaluateFvgMitigation(candles, i + 1, c3.low, c1.high, true)
                    out.add(
                        FvgZone(
                            id = "FVG_B_${symbol}_${timeframe}_${c2.openTimeMs}",
                            direction = MarketBias.BULLISH,
                            formationIndex = i - 1,
                            timestampMs = c2.openTimeMs,
                            timeframe = timeframe,
                            upper = c3.low,
                            lower = c1.high,
                            mitigation = status,
                            mitigationPercent = pct
                        )
                    )
                    // Track Inversion FVG (IFVG) if a candle decisively closed below the bullish gap
                    val invIdx = (i + 1 until candles.size).firstOrNull { candles[it].close < c1.high }
                    if (invIdx != null) {
                        val (invStatus, invPct) = evaluateFvgMitigation(candles, invIdx + 1, c3.low, c1.high, false)
                        if (invStatus != MitigationStatus.MITIGATED) {
                            out.add(
                                FvgZone(
                                    id = "IFVG_S_${symbol}_${timeframe}_${c2.openTimeMs}",
                                    direction = MarketBias.BEARISH,
                                    formationIndex = invIdx,
                                    timestampMs = candles[invIdx].openTimeMs,
                                    timeframe = timeframe,
                                    upper = c3.low,
                                    lower = c1.high,
                                    mitigation = invStatus,
                                    mitigationPercent = invPct,
                                    isInversion = true
                                )
                            )
                        }
                    }
                }
            }
            // Bearish FVG: c1.low > c3.high
            if (c1.low > c3.high && c2.close < c1.low) {
                val gap = c1.low - c3.high
                val gapPct = (gap / c2.close) * 100.0
                val atrOk = localAtr <= 0.0 || gap >= localAtr * 0.12
                if (gapPct >= minGapPct && atrOk) {
                    val (status, pct) = evaluateFvgMitigation(candles, i + 1, c1.low, c3.high, false)
                    out.add(
                        FvgZone(
                            id = "FVG_S_${symbol}_${timeframe}_${c2.openTimeMs}",
                            direction = MarketBias.BEARISH,
                            formationIndex = i - 1,
                            timestampMs = c2.openTimeMs,
                            timeframe = timeframe,
                            upper = c1.low,
                            lower = c3.high,
                            mitigation = status,
                            mitigationPercent = pct
                        )
                    )
                    // Track Inversion FVG (IFVG) if a candle decisively closed above the bearish gap
                    val invIdx = (i + 1 until candles.size).firstOrNull { candles[it].close > c1.low }
                    if (invIdx != null) {
                        val (invStatus, invPct) = evaluateFvgMitigation(candles, invIdx + 1, c1.low, c3.high, true)
                        if (invStatus != MitigationStatus.MITIGATED) {
                            out.add(
                                FvgZone(
                                    id = "IFVG_B_${symbol}_${timeframe}_${c2.openTimeMs}",
                                    direction = MarketBias.BULLISH,
                                    formationIndex = invIdx,
                                    timestampMs = candles[invIdx].openTimeMs,
                                    timeframe = timeframe,
                                    upper = c1.low,
                                    lower = c3.high,
                                    mitigation = invStatus,
                                    mitigationPercent = invPct,
                                    isInversion = true
                                )
                            )
                        }
                    }
                }
            }
        }
        return out
    }

    private fun evaluateFvgMitigation(
        candles: List<Candle>,
        startIndex: Int,
        upper: Double,
        lower: Double,
        bullish: Boolean
    ): Pair<MitigationStatus, Double> {
        val span = (upper - lower).coerceAtLeast(1e-9)
        var maxFill = 0.0
        for (j in startIndex until candles.size) {
            val c = candles[j]
            val fill = if (bullish) {
                when {
                    c.low <= lower -> 100.0
                    c.low < upper -> ((upper - c.low) / span) * 100.0
                    else -> 0.0
                }
            } else {
                when {
                    c.high >= upper -> 100.0
                    c.high > lower -> ((c.high - lower) / span) * 100.0
                    else -> 0.0
                }
            }
            if (fill > maxFill) maxFill = fill
            if (maxFill >= 100.0) return MitigationStatus.MITIGATED to 100.0
        }
        return when {
            maxFill >= 98.0 -> MitigationStatus.MITIGATED to 100.0
            maxFill > 0.0 -> MitigationStatus.PARTIAL to maxFill
            else -> MitigationStatus.UNMITIGATED to 0.0
        }
    }

    private fun detectStructureEvents(
        candles: List<Candle>,
        swings: List<SwingPoint>,
        tier: StructureTier,
        rightBars: Int,
        symbol: String,
        timeframe: String,
        method: BreakMethod,
        displacements: List<DisplacementEvent>,
        fvgs: List<FvgZone>,
        excludedExternalPrices: List<Double> = emptyList(),
        symbolTolRef: Double = 1.0
    ): List<StructureEvent> {
        val confirmed = swings.filter { it.confirmed }
        if (confirmed.size < 2) return emptyList()

        val events = mutableListOf<StructureEvent>()
        var trend: MarketBias = MarketBias.UNCLEAR
        var activeHigh: SwingPoint? = null
        var activeLow: SwingPoint? = null
        val brokenHighIds = mutableSetOf<Int>()
        val brokenLowIds = mutableSetOf<Int>()
        val displacementIndices = displacements.map { it.candleIndex }.toSet()
        val dedupeEps = if (excludedExternalPrices.isNotEmpty()) {
            maxOf(SignalSafetyValidator.estimateMinTick(symbol, symbolTolRef) * 0.5, symbolTolRef * 1e-6)
        } else 0.0

        fun isDuplicateExternal(price: Double): Boolean =
            tier == StructureTier.INTERNAL &&
                excludedExternalPrices.any { abs(it - price) <= dedupeEps }

        var swingPtr = 0
        for (i in candles.indices) {
            while (swingPtr < confirmed.size && (confirmed[swingPtr].index + rightBars) <= i) {
                val s = confirmed[swingPtr]
                // Zero look-ahead: swing becomes structurally actionable only after its right confirmation bars close
                if (s.type == SwingType.HIGH && !isDuplicateExternal(s.price)) {
                    val curH = activeHigh
                    if (curH == null || curH.index in brokenHighIds || trend == MarketBias.BEARISH || s.price >= curH.price) {
                        activeHigh = s
                    }
                }
                if (s.type == SwingType.LOW && !isDuplicateExternal(s.price)) {
                    val curL = activeLow
                    if (curL == null || curL.index in brokenLowIds || trend == MarketBias.BULLISH || s.price <= curL.price) {
                        activeLow = s
                    }
                }
                swingPtr++
            }

            val c = candles[i]
            val bullRef = activeHigh
            if (bullRef != null && bullRef.index !in brokenHighIds) {
                val broken = if (method == BreakMethod.CANDLE_CLOSE) c.close > bullRef.price else c.high > bullRef.price
                if (broken) {
                    brokenHighIds.add(bullRef.index)
                    val isReversal = trend == MarketBias.BEARISH
                    val hasDisp = i in displacementIndices || (i - 1) in displacementIndices
                    val hasFvg = fvgs.any { it.direction == MarketBias.BULLISH && it.formationIndex in (i - 2)..(i + 1) }
                    val evType = when {
                        isReversal && hasDisp -> StructureEventType.MSS
                        isReversal -> StructureEventType.CHOCH
                        else -> StructureEventType.BOS
                    }
                    val priceStr = FormatUtils.formatPrice(bullRef.price, symbol)
                    val methodWord = if (method == BreakMethod.CANDLE_CLOSE) "closed above" else "wicked above"
                    val explanation = "${tier.label} bullish ${evType.label} detected because a candle $methodWord the confirmed swing high at $priceStr" +
                        (if (hasDisp) " with displacement" else "") +
                        (if (hasFvg) " supported by a bullish FVG." else ".")
                    events.add(
                        StructureEvent(
                            id = "${tier.name}_${evType.name}_B_${c.openTimeMs}",
                            type = evType,
                            direction = MarketBias.BULLISH,
                            tier = tier,
                            levelPrice = bullRef.price,
                            breakPrice = if (method == BreakMethod.CANDLE_CLOSE) c.close else c.high,
                            breakCandleIndex = i,
                            brokenSwingIndex = bullRef.index,
                            timestampMs = c.openTimeMs,
                            timeframe = timeframe,
                            method = method,
                            hasDisplacement = hasDisp,
                            supportedByFvg = hasFvg,
                            explanation = explanation
                        )
                    )
                    trend = MarketBias.BULLISH
                }
            }

            val bearRef = activeLow
            if (bearRef != null && bearRef.index !in brokenLowIds) {
                val broken = if (method == BreakMethod.CANDLE_CLOSE) c.close < bearRef.price else c.low < bearRef.price
                if (broken) {
                    brokenLowIds.add(bearRef.index)
                    val isReversal = trend == MarketBias.BULLISH
                    val hasDisp = i in displacementIndices || (i - 1) in displacementIndices
                    val hasFvg = fvgs.any { it.direction == MarketBias.BEARISH && it.formationIndex in (i - 2)..(i + 1) }
                    val evType = when {
                        isReversal && hasDisp -> StructureEventType.MSS
                        isReversal -> StructureEventType.CHOCH
                        else -> StructureEventType.BOS
                    }
                    val priceStr = FormatUtils.formatPrice(bearRef.price, symbol)
                    val methodWord = if (method == BreakMethod.CANDLE_CLOSE) "closed below" else "wicked below"
                    val explanation = "${tier.label} bearish ${evType.label} detected because a candle $methodWord the confirmed swing low at $priceStr" +
                        (if (hasDisp) " with displacement" else "") +
                        (if (hasFvg) " supported by a bearish FVG." else ".")
                    events.add(
                        StructureEvent(
                            id = "${tier.name}_${evType.name}_S_${c.openTimeMs}",
                            type = evType,
                            direction = MarketBias.BEARISH,
                            tier = tier,
                            levelPrice = bearRef.price,
                            breakPrice = if (method == BreakMethod.CANDLE_CLOSE) c.close else c.low,
                            breakCandleIndex = i,
                            brokenSwingIndex = bearRef.index,
                            timestampMs = c.openTimeMs,
                            timeframe = timeframe,
                            method = method,
                            hasDisplacement = hasDisp,
                            supportedByFvg = hasFvg,
                            explanation = explanation
                        )
                    )
                    trend = MarketBias.BEARISH
                }
            }
        }
        return events
    }

    private fun detectOrderBlocks(
        candles: List<Candle>,
        events: List<StructureEvent>,
        timeframe: String,
        externalSwings: List<SwingPoint>,
        atrSeries: List<Double> = emptyList()
    ): List<OrderBlock> {
        val out = mutableListOf<OrderBlock>()
        val relevantBreaks = events.filter { it.tier == StructureTier.EXTERNAL && (it.hasDisplacement || it.supportedByFvg) }
        val cumulativeMeanRange = if (candles.isNotEmpty()) {
            candles.map { it.totalRange }.average().coerceAtLeast(1e-9)
        } else 0.0

        for (ev in relevantBreaks) {
            val volThreshold = maxOf(
                atrSeries.getOrNull(ev.breakCandleIndex)?.takeIf { it > 0.0 } ?: cumulativeMeanRange,
                cumulativeMeanRange
            ) * 2.0
            val legStart = ev.brokenSwingIndex.coerceIn(0, (ev.breakCandleIndex - 1).coerceAtLeast(0))
            val legEnd = (ev.breakCandleIndex - 1).coerceAtLeast(legStart)
            // Filter out outlier news-spike bars (LuxAlgo-style volatility filter)
            val eligibleLegIndices = (legStart..legEnd).filter { idx ->
                val range = candles[idx].totalRange
                volThreshold <= 0.0 || range <= volThreshold
            }

            // Primary: extreme candle in the impulse leg (lowest low for bullish OB, highest high for bearish OB)
            var originIdx = if (eligibleLegIndices.isNotEmpty()) {
                if (ev.direction == MarketBias.BULLISH) {
                    eligibleLegIndices.minByOrNull { candles[it].low } ?: -1
                } else {
                    eligibleLegIndices.maxByOrNull { candles[it].high } ?: -1
                }
            } else -1

            // Fallback: last opposite-colored candle immediately preceding the break (max 10 bars back)
            if (originIdx < 0) {
                val lookbackStart = (ev.breakCandleIndex - 10).coerceAtLeast(0)
                if (ev.direction == MarketBias.BULLISH) {
                    for (j in (ev.breakCandleIndex - 1) downTo lookbackStart) {
                        if (!candles[j].bullish) {
                            originIdx = j
                            break
                        }
                    }
                } else {
                    for (j in (ev.breakCandleIndex - 1) downTo lookbackStart) {
                        if (candles[j].bullish) {
                            originIdx = j
                            break
                        }
                    }
                }
            }
            if (originIdx >= 0) {
                val origin = candles[originIdx]
                var mitigated = MitigationStatus.UNMITIGATED
                var tapCount = 0
                var inZone = false
                for (k in (ev.breakCandleIndex + 1) until candles.size) {
                    val c = candles[k]
                    if (ev.direction == MarketBias.BULLISH) {
                        if (c.close < origin.low) { mitigated = MitigationStatus.MITIGATED; break }
                        val touches = c.low <= origin.high
                        if (touches && !inZone) {
                            tapCount++
                            mitigated = MitigationStatus.PARTIAL
                        }
                        inZone = touches
                    } else {
                        if (c.close > origin.high) { mitigated = MitigationStatus.MITIGATED; break }
                        val touches = c.high >= origin.low
                        if (touches && !inZone) {
                            tapCount++
                            mitigated = MitigationStatus.PARTIAL
                        }
                        inZone = touches
                    }
                }
                // Exhausted OBs tapped 3+ times without expansion are treated as mitigated/weakened
                if (tapCount >= 3 && mitigated == MitigationStatus.PARTIAL) {
                    mitigated = MitigationStatus.MITIGATED
                }
                val priorWindowStart = (originIdx - 2).coerceAtLeast(0)
                val sweptLiquidity = if (ev.direction == MarketBias.BULLISH) {
                    val minLow = candles.subList(priorWindowStart, originIdx + 1).minOf { it.low }
                    externalSwings.any { it.confirmed && it.type == SwingType.LOW && it.index < priorWindowStart && minLow < it.price }
                } else {
                    val maxHigh = candles.subList(priorWindowStart, originIdx + 1).maxOf { it.high }
                    externalSwings.any { it.confirmed && it.type == SwingType.HIGH && it.index < priorWindowStart && maxHigh > it.price }
                }
                out.add(
                    OrderBlock(
                        id = "OB_${ev.direction.name}_${origin.openTimeMs}",
                        direction = ev.direction,
                        originIndex = originIdx,
                        timestampMs = origin.openTimeMs,
                        timeframe = timeframe,
                        upper = origin.high,
                        lower = origin.low,
                        relatedBreakId = ev.id,
                        relatedBreakLabel = "${ev.direction.label} ${ev.type.label}",
                        mitigation = mitigated,
                        tapCount = tapCount,
                        sweptLiquidity = sweptLiquidity
                    )
                )
            }
        }
        return out.distinctBy { it.originIndex }
    }

    private fun detectLiquidityLevels(
        candles: List<Candle>,
        swings: List<SwingPoint>,
        tolerancePct: Double,
        symbol: String,
        atrValue: Double = 0.0,
        sessionLevels: SessionLevelSet? = null
    ): List<LiquidityLevel> {
        val confirmed = swings.filter { it.confirmed }
        val highs = confirmed.filter { it.type == SwingType.HIGH }
        val lows = confirmed.filter { it.type == SwingType.LOW }
        val out = mutableListOf<LiquidityLevel>()
        val latestTs = candles.lastOrNull()?.openTimeMs ?: 0L

        fun levelsEqual(a: Double, b: Double): Boolean {
            if (atrValue > 0.0) {
                return abs(a - b) <= atrValue * 0.20
            }
            return (abs(a - b) / a.coerceAtLeast(1e-9) * 100.0) <= tolerancePct
        }

        // Equal highs (BSL)
        val usedHighs = mutableSetOf<Int>()
        for (i in highs.indices) {
            if (i in usedHighs) continue
            val group = mutableListOf(highs[i])
            for (j in i + 1 until highs.size) {
                if (j in usedHighs) continue
                if (levelsEqual(highs[i].price, highs[j].price)) {
                    group.add(highs[j])
                    usedHighs.add(j)
                }
            }
            val avg = group.map { it.price }.average()
            val lastIdx = group.maxOf { it.index }
            val swept = candles.drop(lastIdx + 1).any { it.high > avg }
            if (group.size >= 2) {
                out.add(
                    LiquidityLevel(
                        id = "EQH_${symbol}_${group.last().timestampMs}",
                        side = LiquiditySide.BUY_SIDE,
                        price = avg,
                        label = "EQH (${group.size}x BSL)",
                        timestampMs = group.last().timestampMs,
                        equalCount = group.size,
                        swept = swept
                    )
                )
            }
        }
        highs.takeLast(3).forEach { h ->
            val swept = candles.drop(h.index + 1).any { it.high > h.price }
            out.add(
                LiquidityLevel(
                    id = "BSL_${symbol}_${h.timestampMs}",
                    side = LiquiditySide.BUY_SIDE,
                    price = h.price,
                    label = "Swing High BSL",
                    timestampMs = h.timestampMs,
                    equalCount = 1,
                    swept = swept
                )
            )
        }

        // Equal lows (SSL)
        val usedLows = mutableSetOf<Int>()
        for (i in lows.indices) {
            if (i in usedLows) continue
            val group = mutableListOf(lows[i])
            for (j in i + 1 until lows.size) {
                if (j in usedLows) continue
                if (levelsEqual(lows[i].price, lows[j].price)) {
                    group.add(lows[j])
                    usedLows.add(j)
                }
            }
            val avg = group.map { it.price }.average()
            val lastIdx = group.maxOf { it.index }
            val swept = candles.drop(lastIdx + 1).any { it.low < avg }
            if (group.size >= 2) {
                out.add(
                    LiquidityLevel(
                        id = "EQL_${symbol}_${group.last().timestampMs}",
                        side = LiquiditySide.SELL_SIDE,
                        price = avg,
                        label = "EQL (${group.size}x SSL)",
                        timestampMs = group.last().timestampMs,
                        equalCount = group.size,
                        swept = swept
                    )
                )
            }
        }
        lows.takeLast(3).forEach { l ->
            val swept = candles.drop(l.index + 1).any { it.low < l.price }
            out.add(
                LiquidityLevel(
                    id = "SSL_${symbol}_${l.timestampMs}",
                    side = LiquiditySide.SELL_SIDE,
                    price = l.price,
                    label = "Swing Low SSL",
                    timestampMs = l.timestampMs,
                    equalCount = 1,
                    swept = swept
                )
            )
        }

        // Wire institutional session & HTF reference liquidity (PDH/PDL/PWH/PWL/Asian/London)
        if (sessionLevels != null && latestTs > 0L) {
            val refTs = (candles.size - 15).coerceAtLeast(0).let { candles[it].openTimeMs }
            val lastPrice = candles.last().close
            fun addSessionLevel(id: String, side: LiquiditySide, price: Double?, label: String) {
                if (price == null || price <= 0.0) return
                val swept = if (side == LiquiditySide.BUY_SIDE) {
                    candles.takeLast(12).any { it.high > price } && lastPrice < price
                } else {
                    candles.takeLast(12).any { it.low < price } && lastPrice > price
                }
                out.add(
                    LiquidityLevel(
                        id = "${id}_$symbol",
                        side = side,
                        price = price,
                        label = label,
                        timestampMs = refTs,
                        equalCount = 1,
                        swept = swept
                    )
                )
            }
            addSessionLevel("PDH", LiquiditySide.BUY_SIDE, sessionLevels.previousDayHigh, "PDH (BSL)")
            addSessionLevel("PDL", LiquiditySide.SELL_SIDE, sessionLevels.previousDayLow, "PDL (SSL)")
            addSessionLevel("PWH", LiquiditySide.BUY_SIDE, sessionLevels.previousWeekHigh, "PWH (BSL)")
            addSessionLevel("PWL", LiquiditySide.SELL_SIDE, sessionLevels.previousWeekLow, "PWL (SSL)")
            addSessionLevel("ASH", LiquiditySide.BUY_SIDE, sessionLevels.asianHigh, "Asian High (BSL)")
            addSessionLevel("ASL", LiquiditySide.SELL_SIDE, sessionLevels.asianLow, "Asian Low (SSL)")
            addSessionLevel("LDH", LiquiditySide.BUY_SIDE, sessionLevels.londonHigh, "London High (BSL)")
            addSessionLevel("LDL", LiquiditySide.SELL_SIDE, sessionLevels.londonLow, "London Low (SSL)")
        }

        return out.sortedByDescending { it.timestampMs }
    }

    private fun detectLiquiditySweeps(
        candles: List<Candle>,
        levels: List<LiquidityLevel>,
        method: BreakMethod,
        symbol: String,
        timeframe: String
    ): List<LiquiditySweep> {
        val out = mutableListOf<LiquiditySweep>()
        val recentStart = (candles.size - 40).coerceAtLeast(0)
        for (lvl in levels) {
            for (i in recentStart until candles.size) {
                val c = candles[i]
                if (c.openTimeMs <= lvl.timestampMs) continue
                if (lvl.side == LiquiditySide.SELL_SIDE) {
                    val tookLow = c.low < lvl.price
                    val reclaimed = if (method == BreakMethod.CANDLE_CLOSE) c.close > lvl.price else c.close >= lvl.price
                    if (tookLow && reclaimed) {
                        out.add(
                            LiquiditySweep(
                                id = "SWEEP_SSL_${lvl.id}_${c.openTimeMs}",
                                levelLabel = lvl.label,
                                levelPrice = lvl.price,
                                sweepExtreme = c.low,
                                direction = MarketBias.BULLISH,
                                candleIndex = i,
                                timestampMs = c.openTimeMs,
                                reclaimed = true,
                                method = method,
                                explanation = "Sell-side liquidity sweep of ${lvl.label} (${FormatUtils.formatPrice(lvl.price, symbol)}) on $timeframe; price dipped to ${FormatUtils.formatPrice(c.low, symbol)} and reclaimed above."
                            )
                        )
                        break
                    }
                } else {
                    val tookHigh = c.high > lvl.price
                    val reclaimed = if (method == BreakMethod.CANDLE_CLOSE) c.close < lvl.price else c.close <= lvl.price
                    if (tookHigh && reclaimed) {
                        out.add(
                            LiquiditySweep(
                                id = "SWEEP_BSL_${lvl.id}_${c.openTimeMs}",
                                levelLabel = lvl.label,
                                levelPrice = lvl.price,
                                sweepExtreme = c.high,
                                direction = MarketBias.BEARISH,
                                candleIndex = i,
                                timestampMs = c.openTimeMs,
                                reclaimed = true,
                                method = method,
                                explanation = "Buy-side liquidity sweep of ${lvl.label} (${FormatUtils.formatPrice(lvl.price, symbol)}) on $timeframe; price spiked to ${FormatUtils.formatPrice(c.high, symbol)} and rejected below."
                            )
                        )
                        break
                    }
                }
            }
        }
        return out.sortedBy { it.timestampMs }
    }

    private fun detectConsolidation(
        candles: List<Candle>,
        externalEvents: List<StructureEvent>,
        atr: List<Double>
    ): Boolean {
        if (candles.size < 20) return false
        val recent = candles.takeLast(14)
        val rangeHigh = recent.maxOf { it.high }
        val rangeLow = recent.minOf { it.low }
        val avgAtr = atr.takeLast(14).average().coerceAtLeast(1e-9)
        val rangeInAtr = (rangeHigh - rangeLow) / avgAtr
        val recentBreak = externalEvents.any { it.breakCandleIndex >= candles.size - 12 }
        return !recentBreak && rangeInAtr < 4.0
    }

    private fun determineBias(
        externalEvents: List<StructureEvent>,
        externalSwings: List<SwingPoint>,
        consolidation: Boolean
    ): MarketBias {
        if (consolidation) return MarketBias.RANGING
        val lastEvent = externalEvents.lastOrNull()
        if (lastEvent != null) return lastEvent.direction
        val highs = externalSwings.filter { it.type == SwingType.HIGH && it.confirmed }.takeLast(2)
        val lows = externalSwings.filter { it.type == SwingType.LOW && it.confirmed }.takeLast(2)
        if (highs.size == 2 && lows.size == 2) {
            if (highs[1].price > highs[0].price && lows[1].price > lows[0].price) return MarketBias.BULLISH
            if (highs[1].price < highs[0].price && lows[1].price < lows[0].price) return MarketBias.BEARISH
        }
        return MarketBias.UNCLEAR
    }

    private fun buildSummaryExplanation(
        symbol: String,
        timeframe: String,
        bias: MarketBias,
        events: List<StructureEvent>,
        fvgs: List<FvgZone>,
        obs: List<OrderBlock>,
        sweeps: List<LiquiditySweep>,
        pd: PremiumDiscountRange?,
        consolidation: Boolean
    ): String {
        val lastExt = events.lastOrNull { it.tier == StructureTier.EXTERNAL }
        val unmitFvg = fvgs.count { it.mitigation != MitigationStatus.MITIGATED }
        val activeOb = obs.count { it.mitigation != MitigationStatus.MITIGATED }
        val pdText = pd?.let { "${it.zoneLabel} (${String.format(java.util.Locale.US, "%.0f%%", it.rangePercent)} of external range)" } ?: "Range undefined"
        return buildString {
            append("$symbol [$timeframe] shows ${bias.label.uppercase()} external structure")
            if (consolidation) append(" (tight consolidation detected — avoid forcing directional bias)")
            append(". ")
            if (lastExt != null) {
                append("Latest break: ${lastExt.direction.label} ${lastExt.type.label} at ${FormatUtils.formatPrice(lastExt.levelPrice, symbol)}. ")
            }
            append("Position: $pdText. Active zones: $unmitFvg FVG(s), $activeOb OB(s), ${sweeps.size} recent sweep(s).")
        }
    }

    /**
     * Computes LuxAlgo-style trailing Strong / Weak High & Low levels for chart context.
     * - Bearish trend: trailing High is Strong High (protected), trailing Low is Weak Low (target).
     * - Bullish trend: trailing Low is Strong Low (protected), trailing High is Weak High (target).
     * NOTE: These trailing extremes are strictly visual chart context; signal validation and
     * EQ 50% calculations ALWAYS use confirmed external swing boundaries from [computeActiveDealingRange].
     */
    private fun computeStrongWeakLevels(
        closedCandles: List<Candle>,
        externalSwings: List<SwingPoint>,
        bias: MarketBias,
        timeframe: String
    ): List<com.example.data.model.StrongWeakLevel> {
        if (closedCandles.isEmpty() || (bias != MarketBias.BULLISH && bias != MarketBias.BEARISH)) return emptyList()
        val lastHigh = externalSwings.lastOrNull { it.type == SwingType.HIGH && it.confirmed }
        val lastLow = externalSwings.lastOrNull { it.type == SwingType.LOW && it.confirmed }
        val out = mutableListOf<com.example.data.model.StrongWeakLevel>()

        if (lastHigh != null) {
            var trailHigh = lastHigh.price
            var trailTs = lastHigh.timestampMs
            for (k in (lastHigh.index + 1) until closedCandles.size) {
                if (closedCandles[k].high > trailHigh) {
                    trailHigh = closedCandles[k].high
                    trailTs = closedCandles[k].openTimeMs
                }
            }
            out += com.example.data.model.StrongWeakLevel(
                price = trailHigh,
                timestampMs = trailTs,
                isHigh = true,
                isStrong = bias == MarketBias.BEARISH,
                timeframe = timeframe
            )
        }
        if (lastLow != null) {
            var trailLow = lastLow.price
            var trailTs = lastLow.timestampMs
            for (k in (lastLow.index + 1) until closedCandles.size) {
                if (closedCandles[k].low < trailLow) {
                    trailLow = closedCandles[k].low
                    trailTs = closedCandles[k].openTimeMs
                }
            }
            out += com.example.data.model.StrongWeakLevel(
                price = trailLow,
                timestampMs = trailTs,
                isHigh = false,
                isStrong = bias == MarketBias.BULLISH,
                timeframe = timeframe
            )
        }
        return out
    }

    /**
     * Identifies the active confirmed external structural dealing range belonging to the SAME
     * directional leg (origin -> endpoint). Uses the latest confirmed external BOS/CHoCH/MSS
     * event rather than global min/max across the entire candle buffer so obsolete swings
     * cannot distort EQ 50% or Premium/Discount classification.
     * Falls back to the most recent confirmed structural pair when no break event has printed yet.
     */
    private fun computeActiveDealingRange(
        closedCandles: List<Candle>,
        externalSwings: List<SwingPoint>,
        extEvents: List<StructureEvent>,
        currentPrice: Double,
        bias: MarketBias,
        timeframe: String
    ): PremiumDiscountRange? {
        if (bias != MarketBias.BULLISH && bias != MarketBias.BEARISH) return null
        if (closedCandles.isEmpty()) return null

        val confirmedHighs = externalSwings.filter { it.type == SwingType.HIGH && it.confirmed }
        val confirmedLows = externalSwings.filter { it.type == SwingType.LOW && it.confirmed }
        if (confirmedHighs.isEmpty() || confirmedLows.isEmpty()) return null

        if (bias == MarketBias.BULLISH) {
            val lastBullBreak = extEvents.lastOrNull { it.direction == MarketBias.BULLISH }
            var originLow: SwingPoint? = null
            var endpointHigh: SwingPoint? = null

            if (lastBullBreak != null) {
                // Origin low initiated the leg that broke the prior external swing high
                originLow = confirmedLows
                    .filter { it.index in (lastBullBreak.brokenSwingIndex + 1)..lastBullBreak.breakCandleIndex }
                    .minByOrNull { it.price }
                    ?: confirmedLows.lastOrNull { it.index < lastBullBreak.breakCandleIndex }

                // Endpoint high is the confirmed external high completed on/after the break candle
                if (originLow != null) {
                    endpointHigh = confirmedHighs
                        .filter { it.index >= lastBullBreak.breakCandleIndex }
                        .maxByOrNull { it.price }
                        ?: confirmedHighs.lastOrNull { it.index > originLow!!.index }
                }
            }

            // Fallback: most recent valid confirmed bullish leg (Low -> subsequent High)
            if (originLow == null || endpointHigh == null || originLow.index >= endpointHigh.index) {
                val lastH = confirmedHighs.lastOrNull()
                val prevL = lastH?.let { h -> confirmedLows.lastOrNull { it.index < h.index } }
                if (lastH != null && prevL != null && lastH.price > prevL.price) {
                    originLow = prevL
                    endpointHigh = lastH
                } else {
                    // Try scanning backwards for the latest structurally valid pair (low < high, chronological)
                    for (h in confirmedHighs.asReversed()) {
                        val l = confirmedLows.filter { it.index < h.index && it.price < h.price }.lastOrNull()
                        if (l != null) {
                            originLow = l
                            endpointHigh = h
                            break
                        }
                    }
                }
            }

            val o = originLow ?: return null
            val e = endpointHigh ?: return null
            if (o.index >= e.index || e.price <= o.price) return null

            val brokenOrigin = ((o.index + 1) until closedCandles.size).any { k ->
                closedCandles[k].close < o.price - 1e-9
            }
            return PremiumDiscountRange(
                swingHigh = e.price,
                swingLow = o.price,
                highTimeMs = e.timestampMs,
                lowTimeMs = o.timestampMs,
                currentPrice = currentPrice,
                tier = StructureTier.EXTERNAL,
                swingHighIndex = e.index,
                swingLowIndex = o.index,
                highConfirmed = e.confirmed,
                lowConfirmed = o.confirmed,
                timeframe = timeframe,
                biasContext = MarketBias.BULLISH,
                invalidated = brokenOrigin
            )
        } else {
            val lastBearBreak = extEvents.lastOrNull { it.direction == MarketBias.BEARISH }
            var originHigh: SwingPoint? = null
            var endpointLow: SwingPoint? = null

            if (lastBearBreak != null) {
                // Origin high initiated the leg that broke the prior external swing low
                originHigh = confirmedHighs
                    .filter { it.index in (lastBearBreak.brokenSwingIndex + 1)..lastBearBreak.breakCandleIndex }
                    .maxByOrNull { it.price }
                    ?: confirmedHighs.lastOrNull { it.index < lastBearBreak.breakCandleIndex }

                // Endpoint low is the confirmed external low completed on/after the break candle
                if (originHigh != null) {
                    endpointLow = confirmedLows
                        .filter { it.index >= lastBearBreak.breakCandleIndex }
                        .minByOrNull { it.price }
                        ?: confirmedLows.lastOrNull { it.index > originHigh!!.index }
                }
            }

            // Fallback: most recent valid confirmed bearish leg (High -> subsequent Low)
            if (originHigh == null || endpointLow == null || originHigh.index >= endpointLow.index) {
                val lastL = confirmedLows.lastOrNull()
                val prevH = lastL?.let { l -> confirmedHighs.lastOrNull { it.index < l.index } }
                if (lastL != null && prevH != null && prevH.price > lastL.price) {
                    originHigh = prevH
                    endpointLow = lastL
                } else {
                    for (l in confirmedLows.asReversed()) {
                        val h = confirmedHighs.filter { it.index < l.index && it.price > l.price }.lastOrNull()
                        if (h != null) {
                            originHigh = h
                            endpointLow = l
                            break
                        }
                    }
                }
            }

            val o = originHigh ?: return null
            val e = endpointLow ?: return null
            if (o.index >= e.index || o.price <= e.price) return null

            val brokenOrigin = ((o.index + 1) until closedCandles.size).any { k ->
                closedCandles[k].close > o.price + 1e-9
            }
            return PremiumDiscountRange(
                swingHigh = o.price,
                swingLow = e.price,
                highTimeMs = o.timestampMs,
                lowTimeMs = e.timestampMs,
                currentPrice = currentPrice,
                tier = StructureTier.EXTERNAL,
                swingHighIndex = o.index,
                swingLowIndex = e.index,
                highConfirmed = o.confirmed,
                lowConfirmed = e.confirmed,
                timeframe = timeframe,
                biasContext = MarketBias.BEARISH,
                invalidated = brokenOrigin
            )
        }
    }

    private fun detectRejectionBlocks(
        candles: List<Candle>,
        timeframe: String,
        atrSeries: List<Double> = emptyList(),
        externalSwings: List<SwingPoint> = emptyList()
    ): List<com.example.data.model.RejectionBlock> {
        val out = mutableListOf<com.example.data.model.RejectionBlock>()
        val swingHighIdx = externalSwings.filter { it.confirmed && it.type == SwingType.HIGH }.map { it.index }.toSet()
        val swingLowIdx = externalSwings.filter { it.confirmed && it.type == SwingType.LOW }.map { it.index }.toSet()
        for (i in 2 until candles.size) {
            val c = candles[i]
            val range = c.totalRange
            if (range <= 0) continue
            val localAtr = atrSeries.getOrNull(i) ?: range
            if (localAtr > 0.0 && range < localAtr * 0.70) continue

            val upperWick = c.high - maxOf(c.open, c.close)
            val lowerWick = minOf(c.open, c.close) - c.low
            val atSwingHigh = (i - 1..i + 1).any { it in swingHighIdx } || c.high > maxOf(candles[i - 1].high, candles[i - 2].high)
            val atSwingLow = (i - 1..i + 1).any { it in swingLowIdx } || c.low < minOf(candles[i - 1].low, candles[i - 2].low)

            if (upperWick / range >= 0.55 && atSwingHigh) {
                val rbUpper = c.high
                val rbLower = maxOf(c.open, c.close)
                var mitigation = MitigationStatus.UNMITIGATED
                for (k in (i + 1) until candles.size) {
                    val next = candles[k]
                    if (next.close > rbUpper) { mitigation = MitigationStatus.MITIGATED; break }
                    if (next.high >= rbLower) mitigation = MitigationStatus.PARTIAL
                }
                if (mitigation != MitigationStatus.MITIGATED) {
                    out.add(
                        com.example.data.model.RejectionBlock(
                            id = "RB_B_${c.openTimeMs}",
                            direction = MarketBias.BEARISH,
                            originIndex = i,
                            timestampMs = c.openTimeMs,
                            timeframe = timeframe,
                            upper = rbUpper,
                            lower = rbLower,
                            wickRatio = upperWick / range,
                            mitigation = mitigation
                        )
                    )
                }
            } else if (lowerWick / range >= 0.55 && atSwingLow) {
                val rbUpper = minOf(c.open, c.close)
                val rbLower = c.low
                var mitigation = MitigationStatus.UNMITIGATED
                for (k in (i + 1) until candles.size) {
                    val next = candles[k]
                    if (next.close < rbLower) { mitigation = MitigationStatus.MITIGATED; break }
                    if (next.low <= rbUpper) mitigation = MitigationStatus.PARTIAL
                }
                if (mitigation != MitigationStatus.MITIGATED) {
                    out.add(
                        com.example.data.model.RejectionBlock(
                            id = "RB_U_${c.openTimeMs}",
                            direction = MarketBias.BULLISH,
                            originIndex = i,
                            timestampMs = c.openTimeMs,
                            timeframe = timeframe,
                            upper = rbUpper,
                            lower = rbLower,
                            wickRatio = lowerWick / range,
                            mitigation = mitigation
                        )
                    )
                }
            }
        }
        return out.takeLast(6)
    }

    private fun detectBreakerBlocks(
        candles: List<Candle>,
        orderBlocks: List<OrderBlock>,
        events: List<StructureEvent>,
        timeframe: String
    ): List<com.example.data.model.BreakerBlock> {
        val out = mutableListOf<com.example.data.model.BreakerBlock>()
        for (ob in orderBlocks) {
            if (ob.mitigation != MitigationStatus.MITIGATED) continue
            val flippedDir = if (ob.direction == MarketBias.BULLISH) MarketBias.BEARISH else MarketBias.BULLISH
            // Real institutional Breaker requires an opposite displacement break (CHOCH/MSS/BOS) through the failed OB
            val failBreak = events.firstOrNull { ev ->
                ev.direction == flippedDir &&
                    ev.hasDisplacement &&
                    ev.breakCandleIndex > ob.originIndex &&
                    ((flippedDir == MarketBias.BEARISH && ev.breakPrice < ob.lower) ||
                        (flippedDir == MarketBias.BULLISH && ev.breakPrice > ob.upper))
            } ?: continue

            var mitigation = MitigationStatus.UNMITIGATED
            for (k in (failBreak.breakCandleIndex + 1) until candles.size) {
                val c = candles[k]
                if (flippedDir == MarketBias.BULLISH) {
                    if (c.close < ob.lower) { mitigation = MitigationStatus.MITIGATED; break }
                    if (c.low <= ob.upper) mitigation = MitigationStatus.PARTIAL
                } else {
                    if (c.close > ob.upper) { mitigation = MitigationStatus.MITIGATED; break }
                    if (c.high >= ob.lower) mitigation = MitigationStatus.PARTIAL
                }
            }
            out.add(
                com.example.data.model.BreakerBlock(
                    id = "BB_${ob.id}",
                    direction = flippedDir,
                    originIndex = ob.originIndex,
                    timestampMs = ob.timestampMs,
                    timeframe = timeframe,
                    upper = ob.upper,
                    lower = ob.lower,
                    mitigation = mitigation,
                    sweptBeforeBreak = ob.sweptLiquidity
                )
            )
        }
        return out.takeLast(8)
    }
}
