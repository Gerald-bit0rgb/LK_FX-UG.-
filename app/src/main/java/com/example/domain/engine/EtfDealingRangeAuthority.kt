package com.example.domain.engine

import com.example.core.FormatUtils
import com.example.core.TimeUtils
import com.example.data.model.Candle
import com.example.data.model.EtfRangeVerificationReport
import com.example.data.model.HtfPdArrayRef
import com.example.data.model.MarketBias
import com.example.data.model.PdArrayInteraction
import com.example.data.model.PdArrayZoneClass
import com.example.data.model.PdDrawGeometryVerification
import com.example.data.model.PremiumDiscountRange
import com.example.data.model.SignalDecision
import com.example.data.model.SignalDiagnosticReport
import com.example.data.model.SmcAnalysisResult
import com.example.data.model.StructureEvent
import com.example.data.model.StructureEventType
import com.example.data.model.StructureTier
import com.example.data.model.SwingPoint
import com.example.data.model.SwingType
import com.example.data.model.VerificationStatus
import kotlin.math.abs

/**
 * Shared chart price-to-pixel Y coordinate math and geometry self-check.
 * Both the Canvas renderer and verification tests use this exact mapping so
 * EQ 50% and Premium/Discount zones never diverge from calculated prices.
 */
object ChartCoordinateMath {

    data class PriceBounds(val low: Double, val high: Double)

    fun calculateVisiblePriceBounds(
        candleLow: Double,
        candleHigh: Double,
        dealingRange: PremiumDiscountRange?,
        includeDealingRange: Boolean
    ): PriceBounds {
        val visibleLow = if (includeDealingRange && dealingRange?.isValidBounds == true) {
            minOf(candleLow, dealingRange.swingLow)
        } else {
            candleLow
        }
        val visibleHigh = if (includeDealingRange && dealingRange?.isValidBounds == true) {
            maxOf(candleHigh, dealingRange.swingHigh)
        } else {
            candleHigh
        }
        val padding = ((visibleHigh - visibleLow) * 0.08).coerceAtLeast(visibleHigh * 0.0005)
        return PriceBounds(low = visibleLow - padding, high = visibleHigh + padding)
    }

    fun priceToY(
        price: Double,
        chartLo: Double,
        chartSpan: Double,
        topPad: Float,
        chartH: Float
    ): Float {
        if (!price.isFinite() || !chartLo.isFinite() || !chartSpan.isFinite() || chartSpan <= 0.0) {
            return topPad + chartH / 2f
        }
        val chartHi = chartLo + chartSpan
        return topPad + ((chartHi - price) / chartSpan * chartH).toFloat()
    }

    fun verifyPremiumDiscountDrawGeometry(
        rangeHigh: Double,
        rangeLow: Double,
        displayedEq: Double,
        chartLo: Double,
        chartSpan: Double,
        topPad: Float,
        chartH: Float
    ): PdDrawGeometryVerification {
        if (!rangeHigh.isFinite() || !rangeLow.isFinite() || rangeHigh <= rangeLow || !displayedEq.isFinite() || chartSpan <= 0.0 || chartH <= 0f) {
            return PdDrawGeometryVerification(
                valid = false,
                highY = topPad,
                eqY = topPad,
                lowY = topPad,
                eqMidpointErrorPx = Float.MAX_VALUE,
                detail = "Invalid bounds or chart scale for P/D coordinate verification."
            )
        }
        val highY = priceToY(rangeHigh, chartLo, chartSpan, topPad, chartH)
        val eqY = priceToY(displayedEq, chartLo, chartSpan, topPad, chartH)
        val lowY = priceToY(rangeLow, chartLo, chartSpan, topPad, chartH)
        val midpointY = (highY + lowY) / 2f
        val errPx = abs(eqY - midpointY)
        val orderOk = highY < eqY && eqY < lowY
        val midpointOk = errPx <= 1.5f
        val valid = orderOk && midpointOk
        val detail = when {
            !orderOk -> "Inverted P/D pixel coordinates (highY=$highY, eqY=$eqY, lowY=$lowY)."
            !midpointOk -> "EQ 50% line pixel mismatch (${errPx}px off exact midpoint between Range High & Range Low)."
            else -> "Verified pixel coordinates (highY=$highY < eqY=$eqY < lowY=$lowY, err=${errPx}px)."
        }
        return PdDrawGeometryVerification(
            valid = valid,
            highY = highY,
            eqY = eqY,
            lowY = lowY,
            eqMidpointErrorPx = errPx,
            detail = detail
        )
    }
}

/**
 * Single authoritative ETF Dealing Range, EQ 50%, Premium/Discount, and Diagnostic Authority.
 * Consumed identically by CandlestickChart, SmcDecisionEngine, SignalSafetyValidator, and MtfEngine.
 */
object EtfDealingRangeAuthority {

    fun calculateEquilibriumUnrounded(rangeHigh: Double, rangeLow: Double): Double =
        (rangeHigh + rangeLow) / 2.0

    fun normalizeCandles(candles: List<Candle>): List<Candle> =
        candles
            .filter {
                it.open.isFinite() && it.high.isFinite() && it.low.isFinite() && it.close.isFinite() &&
                    it.open > 0.0 && it.low > 0.0 && it.high >= maxOf(it.open, it.close) &&
                    it.low <= minOf(it.open, it.close) && it.close > 0.0 && it.openTimeMs > 0L
            }
            .groupBy { it.openTimeMs }
            .map { (_, sameTimestamp) -> sameTimestamp.lastOrNull { it.closed } ?: sameTimestamp.last() }
            .sortedBy { it.openTimeMs }

    /**
     * Selects the confirmed external swing pair for the most recent structural leg.
     * Event-backed legs select their origin from pivots bounded by the broken swing and break,
     * then select a confirmed endpoint on the active leg. Missing structural evidence returns null.
     */
    fun calculateActiveStructuralRange(
        closedEtfCandles: List<Candle>,
        externalSwings: List<SwingPoint>,
        externalEvents: List<StructureEvent>,
        currentPrice: Double,
        bias: MarketBias,
        timeframe: String
    ): PremiumDiscountRange? {
        if (closedEtfCandles.isEmpty() || bias !in setOf(MarketBias.BULLISH, MarketBias.BEARISH)) return null
        val swings = externalSwings.filter {
            it.confirmed &&
                it.tier == StructureTier.EXTERNAL &&
                it.timeframe.equals(timeframe, ignoreCase = true) &&
                it.index in closedEtfCandles.indices &&
                it.timestampMs == closedEtfCandles[it.index].openTimeMs
        }
        val highs = swings.filter { it.type == SwingType.HIGH }
        val lows = swings.filter { it.type == SwingType.LOW }
        if (highs.isEmpty() || lows.isEmpty()) return null

        val latestEvent = externalEvents
            .filter {
                it.tier == StructureTier.EXTERNAL &&
                    it.timeframe.equals(timeframe, ignoreCase = true)
            }
            .sortedWith(compareBy({ it.breakCandleIndex }, { it.timestampMs }))
            .lastOrNull()
        if (latestEvent != null &&
            (latestEvent.breakCandleIndex !in closedEtfCandles.indices ||
                latestEvent.brokenSwingIndex !in closedEtfCandles.indices)
        ) return null

        val (origin, endpoint) = when (bias) {
            MarketBias.BULLISH -> {
                val originLow = if (latestEvent != null) {
                    if (latestEvent.direction != bias || latestEvent.brokenSwingIndex < 0) return null
                    lows.filter {
                        it.index > latestEvent.brokenSwingIndex &&
                            it.index <= latestEvent.breakCandleIndex
                    }.minByOrNull { it.price } ?: return null
                } else {
                    val latestHigh = highs.lastOrNull() ?: return null
                    val priorHigh = highs.lastOrNull { it.index < latestHigh.index }
                    lows.filter {
                        it.index < latestHigh.index && (priorHigh == null || it.index > priorHigh.index)
                    }.minByOrNull { it.price } ?: return null
                }
                val endpointHigh = if (latestEvent != null) {
                    highs.filter { it.index >= latestEvent.breakCandleIndex }
                        .maxByOrNull { it.price } ?: return null
                } else {
                    latestHighAfter(originLow, highs) ?: return null
                }
                originLow to endpointHigh
            }
            MarketBias.BEARISH -> {
                val originHigh = if (latestEvent != null) {
                    if (latestEvent.direction != bias || latestEvent.brokenSwingIndex < 0) return null
                    highs.filter {
                        it.index > latestEvent.brokenSwingIndex &&
                            it.index < latestEvent.breakCandleIndex
                    }.maxByOrNull { it.price } ?: return null
                } else {
                    val latestLow = lows.lastOrNull() ?: return null
                    val priorLow = lows.lastOrNull { it.index < latestLow.index }
                    highs.filter {
                        it.index < latestLow.index && (priorLow == null || it.index > priorLow.index)
                    }.maxByOrNull { it.price } ?: return null
                }
                val endpointLow = if (latestEvent != null) {
                    lows.filter { it.index > originHigh.index }
                        .minByOrNull { it.price } ?: return null
                } else {
                    latestLowAfter(originHigh, lows) ?: return null
                }
                originHigh to endpointLow
            }
            else -> return null
        }

        val high = if (bias == MarketBias.BULLISH) endpoint else origin
        val low = if (bias == MarketBias.BULLISH) origin else endpoint
        val chronologicalOrderValid = when (bias) {
            MarketBias.BULLISH -> low.index < high.index
            MarketBias.BEARISH -> high.index < low.index
            else -> false
        }
        if (!chronologicalOrderValid || high.price <= low.price) return null
        val invalidated = when (bias) {
            MarketBias.BULLISH -> ((low.index + 1) until closedEtfCandles.size).any {
                closedEtfCandles[it].close < low.price - 1e-9
            }
            MarketBias.BEARISH -> ((high.index + 1) until closedEtfCandles.size).any {
                closedEtfCandles[it].close > high.price + 1e-9
            }
            else -> true
        }
        return PremiumDiscountRange(
            swingHigh = high.price,
            swingLow = low.price,
            highTimeMs = high.timestampMs,
            lowTimeMs = low.timestampMs,
            currentPrice = currentPrice,
            tier = StructureTier.EXTERNAL,
            swingHighIndex = high.index,
            swingLowIndex = low.index,
            highConfirmed = high.confirmed,
            lowConfirmed = low.confirmed,
            timeframe = timeframe,
            biasContext = bias,
            invalidated = invalidated
        )
    }

    private fun latestHighAfter(origin: SwingPoint, highs: List<SwingPoint>): SwingPoint? =
        highs.lastOrNull { it.index > origin.index }

    private fun latestLowAfter(origin: SwingPoint, lows: List<SwingPoint>): SwingPoint? =
        lows.lastOrNull { it.index > origin.index }

    fun eqToleranceFor(symbol: String, referencePrice: Double): Double {
        val ref = abs(referencePrice).coerceAtLeast(1e-6)
        val minTick = SignalSafetyValidator.estimateMinTick(symbol, ref)
        return maxOf(minTick * 0.05, ref * 1e-7, 1e-10)
    }

    fun verifyEtfDealingRange(
        symbol: String,
        expectedEtfTimeframe: String,
        expectedBias: MarketBias,
        etfSmc: SmcAnalysisResult?,
        etfCandles: List<Candle> = emptyList(),
        displayedRangeOverride: PremiumDiscountRange? = null,
        displayedEqOverride: Double? = null,
        chartLo: Double? = null,
        chartSpan: Double? = null,
        topPad: Float? = null,
        chartH: Float? = null
    ): EtfRangeVerificationReport {
        val cleanSym = symbol.trim().uppercase()
        val expectedTf = expectedEtfTimeframe.trim()
        val range = etfSmc?.premiumDiscount
        val actualTf = range?.timeframe?.takeIf { it.isNotBlank() } ?: etfSmc?.timeframe.orEmpty()

        if (etfSmc == null || range == null) {
            return EtfRangeVerificationReport(
                symbol = cleanSym,
                expectedEtfTimeframe = expectedTf,
                actualRangeTimeframe = actualTf,
                expectedBias = expectedBias,
                status = VerificationStatus.MISSING,
                failureReasons = listOf("ETF ($expectedTf) dealing range is missing.")
            )
        }

        val failures = mutableListOf<String>()

        if (!etfSmc.symbol.trim().equals(cleanSym, ignoreCase = true)) {
            failures += "Symbol mismatch: expected ETF $cleanSym, got ${etfSmc.symbol}."
        }

        // 1. No mixing of DTF / ETF / CETF timeframes or candle series
        val smcTfMatches = expectedTf.isNotBlank() &&
            etfSmc.timeframe.equals(expectedTf, ignoreCase = true)
        val rangeTfMatches = expectedTf.isNotBlank() &&
            range.timeframe.equals(expectedTf, ignoreCase = true)
        val timeframeMatchValid = smcTfMatches && rangeTfMatches
        if (!timeframeMatchValid) {
            failures += "Timeframe mismatch: expected ETF $expectedTf, got SMC=${etfSmc.timeframe}, range=${range.timeframe}."
        }

        // 2. Basic numerical range validity
        val boundsValid = range.isValidBounds
        if (!boundsValid) {
            failures += "Invalid ETF dealing range bounds (H=${range.swingHigh}, L=${range.swingLow})."
        }

        // 3. Structural swing confirmation (no unconfirmed swings or arbitrary extremes)
        val highConfirmed = range.highConfirmed
        val lowConfirmed = range.lowConfirmed
        if (!highConfirmed || !lowConfirmed) {
            failures += "ETF dealing range uses unconfirmed swing(s) (highConfirmed=$highConfirmed, lowConfirmed=$lowConfirmed)."
        }

        // 4. Context alignment (do not reuse bullish range for bearish setup or consolidated RANGING range)
        val biasMatchesRange = expectedBias == MarketBias.BULLISH || expectedBias == MarketBias.BEARISH
        val contextOk = biasMatchesRange &&
            (range.biasContext == MarketBias.UNCLEAR || range.biasContext == expectedBias)
        if (!biasMatchesRange) {
            failures += "Cannot establish directional ETF dealing range when bias is ${expectedBias.label}."
        } else if (!contextOk) {
            failures += "ETF dealing range context is ${range.biasContext.label}, expected ${expectedBias.label}."
        }

        val tol = if (boundsValid) eqToleranceFor(cleanSym, (range.swingHigh + range.swingLow) / 2.0) else 1e-9

        // 5. Chronological ordering + candle index/timestamp grounding + invalidation check
        val hasIndexedSwings = range.swingHighIndex >= 0 || range.swingLowIndex >= 0
        var chronologyOk = true
        var activeLegOk = true
        var invalidatedNow = range.invalidated
        val closedEtf = normalizeCandles(etfCandles).filter { it.closed }

        if (hasIndexedSwings) {
            if (range.swingHighIndex < 0 || range.swingLowIndex < 0 || range.swingHighIndex == range.swingLowIndex) {
                chronologyOk = false
                activeLegOk = false
                failures += "ETF dealing range has invalid swing indexes (highIdx=${range.swingHighIndex}, lowIdx=${range.swingLowIndex})."
            } else {
                when (expectedBias) {
                    MarketBias.BULLISH -> {
                        val idxOrder = range.swingLowIndex < range.swingHighIndex
                        val tsOrder = range.lowTimeMs <= 0L || range.highTimeMs <= 0L || range.lowTimeMs < range.highTimeMs
                        chronologyOk = idxOrder && tsOrder
                        if (!chronologyOk) {
                            failures += "Bullish ETF dealing range chronology invalid: swing low (idx=${range.swingLowIndex}) must precede swing high (idx=${range.swingHighIndex})."
                        }
                    }
                    MarketBias.BEARISH -> {
                        val idxOrder = range.swingHighIndex < range.swingLowIndex
                        val tsOrder = range.highTimeMs <= 0L || range.lowTimeMs <= 0L || range.highTimeMs < range.lowTimeMs
                        chronologyOk = idxOrder && tsOrder
                        if (!chronologyOk) {
                            failures += "Bearish ETF dealing range chronology invalid: swing high (idx=${range.swingHighIndex}) must precede swing low (idx=${range.swingLowIndex})."
                        }
                    }
                    else -> {
                        chronologyOk = false
                    }
                }
            }

            val sourceHighExists = etfSmc.externalSwings.any {
                it.type == SwingType.HIGH &&
                    it.tier == StructureTier.EXTERNAL &&
                    it.confirmed &&
                    it.index == range.swingHighIndex &&
                    it.timestampMs == range.highTimeMs &&
                    abs(it.price - range.swingHigh) <= tol &&
                    it.timeframe.equals(expectedTf, ignoreCase = true)
            }
            val sourceLowExists = etfSmc.externalSwings.any {
                it.type == SwingType.LOW &&
                    it.tier == StructureTier.EXTERNAL &&
                    it.confirmed &&
                    it.index == range.swingLowIndex &&
                    it.timestampMs == range.lowTimeMs &&
                    abs(it.price - range.swingLow) <= tol &&
                    it.timeframe.equals(expectedTf, ignoreCase = true)
            }
            if (!sourceHighExists || !sourceLowExists) {
                activeLegOk = false
                failures += "ETF dealing range swing index, price, time, or confirmation is not grounded in confirmed ETF external swings."
            }

            // Ground against actual ETF closed candles when supplied
            if (etfCandles.isNotEmpty() && closedEtf.isEmpty()) {
                activeLegOk = false
                failures += "ETF dealing range cannot be verified without closed ETF candles."
            }
            if (closedEtf.isNotEmpty() && range.swingHighIndex >= 0 && range.swingLowIndex >= 0) {
                if (range.swingHighIndex !in closedEtf.indices || range.swingLowIndex !in closedEtf.indices) {
                    activeLegOk = false
                    failures += "ETF dealing range swing indexes (${range.swingLowIndex}, ${range.swingHighIndex}) exceed closed ETF candle count (${closedEtf.size})."
                } else {
                    val hiCandle = closedEtf[range.swingHighIndex]
                    val loCandle = closedEtf[range.swingLowIndex]
                    val candleTol = maxOf(tol * 2.0, 1e-8)
                    if (abs(hiCandle.high - range.swingHigh) > candleTol) {
                        activeLegOk = false
                        failures += "ETF range high (${FormatUtils.formatPrice(range.swingHigh, cleanSym)}) does not match candle[${range.swingHighIndex}].high (${FormatUtils.formatPrice(hiCandle.high, cleanSym)})."
                    }
                    if (abs(loCandle.low - range.swingLow) > candleTol) {
                        activeLegOk = false
                        failures += "ETF range low (${FormatUtils.formatPrice(range.swingLow, cleanSym)}) does not match candle[${range.swingLowIndex}].low (${FormatUtils.formatPrice(loCandle.low, cleanSym)})."
                    }
                    if (range.highTimeMs > 0L && range.highTimeMs != hiCandle.openTimeMs) {
                        activeLegOk = false
                        failures += "ETF swing high timestamp (${range.highTimeMs}) does not match ETF candle[${range.swingHighIndex}].openTimeMs (${hiCandle.openTimeMs})."
                    }
                    if (range.lowTimeMs > 0L && range.lowTimeMs != loCandle.openTimeMs) {
                        activeLegOk = false
                        failures += "ETF swing low timestamp (${range.lowTimeMs}) does not match ETF candle[${range.swingLowIndex}].openTimeMs (${loCandle.openTimeMs})."
                    }
                    if (closedEtf.isNotEmpty()) {
                        val expectedRange = calculateActiveStructuralRange(
                            closedEtfCandles = closedEtf,
                            externalSwings = etfSmc.externalSwings,
                            externalEvents = etfSmc.structureEvents,
                            currentPrice = etfSmc.currentPrice,
                            bias = expectedBias,
                            timeframe = expectedTf
                        )
                        val swingSelectionMatches = expectedRange != null &&
                            expectedRange.swingHighIndex == range.swingHighIndex &&
                            expectedRange.swingLowIndex == range.swingLowIndex &&
                            abs(expectedRange.swingHigh - range.swingHigh) <= candleTol &&
                            abs(expectedRange.swingLow - range.swingLow) <= candleTol &&
                            expectedRange.highTimeMs == range.highTimeMs &&
                            expectedRange.lowTimeMs == range.lowTimeMs &&
                            expectedRange.biasContext == range.biasContext
                        if (!swingSelectionMatches) {
                            activeLegOk = false
                            failures += "ETF range swing selection does not match the latest confirmed external structural leg."
                        }
                    }
                    // Check invalidation of the active structural leg after origin/peak
                    if (expectedBias == MarketBias.BULLISH) {
                        val brokenLow = ((range.swingLowIndex + 1) until closedEtf.size).any { k ->
                            closedEtf[k].close < range.swingLow - candleTol
                        }
                        if (brokenLow) invalidatedNow = true
                    } else if (expectedBias == MarketBias.BEARISH) {
                        val brokenHigh = ((range.swingHighIndex + 1) until closedEtf.size).any { k ->
                            closedEtf[k].close > range.swingHigh + candleTol
                        }
                        if (brokenHigh) invalidatedNow = true
                    }
                }
            }
        } else {
            // Unindexed synthetic fixture: verify chronological timestamps when distinct and available
            if (range.highTimeMs > 0L && range.lowTimeMs > 0L && range.highTimeMs == range.lowTimeMs) {
                chronologyOk = false
                failures += "ETF dealing range swing high and low have identical timestamps."
            }
        }

        if (invalidatedNow) {
            activeLegOk = false
            failures += "ETF dealing range is invalidated or obsolete (origin structural level broken)."
        }

        // 6. Independent unrounded EQ 50% verification + displayed comparison
        val calcEq = if (boundsValid) calculateEquilibriumUnrounded(range.swingHigh, range.swingLow) else Double.NaN
        val eqMathValid = boundsValid &&
            calcEq.isFinite() &&
            abs(range.equilibrium - calcEq) <= tol &&
            calcEq > range.swingLow &&
            calcEq < range.swingHigh
        if (!eqMathValid) {
            failures += "Independent EQ 50% mathematical check failed (calc=$calcEq, range.equilibrium=${range.equilibrium})."
        }

        val displayedRange = displayedRangeOverride ?: range
        val dispHigh = displayedRange.swingHigh
        val dispLow = displayedRange.swingLow
        val dispEq = displayedEqOverride ?: displayedRange.equilibrium
        val eqDiff = if (calcEq.isFinite() && dispEq.isFinite()) abs(dispEq - calcEq) else Double.NaN

        val displayedTfOk = expectedTf.isNotBlank() &&
            displayedRange.timeframe.equals(expectedTf, ignoreCase = true)
        val rangeMatchesChart = boundsValid &&
            displayedTfOk &&
            displayedRange.isValidBounds &&
            abs(dispHigh - range.swingHigh) <= tol &&
            abs(dispLow - range.swingLow) <= tol &&
            displayedRange.swingHighIndex == range.swingHighIndex &&
            displayedRange.swingLowIndex == range.swingLowIndex &&
            displayedRange.highTimeMs == range.highTimeMs &&
            displayedRange.lowTimeMs == range.lowTimeMs &&
            displayedRange.highConfirmed &&
            displayedRange.lowConfirmed &&
            !displayedRange.invalidated

        if (!rangeMatchesChart) {
            failures += "Chart-displayed ETF range [${FormatUtils.formatPrice(dispLow, cleanSym)}–${FormatUtils.formatPrice(dispHigh, cleanSym)}] disagrees with signal engine ETF range [${FormatUtils.formatPrice(range.swingLow, cleanSym)}–${FormatUtils.formatPrice(range.swingHigh, cleanSym)}]."
        }

        val eqDisplayedMatchValid = eqMathValid && dispEq.isFinite() && eqDiff.isFinite() && eqDiff <= tol
        if (!eqDisplayedMatchValid) {
            failures += "Displayed EQ 50% (${FormatUtils.formatPrice(dispEq, cleanSym)}) disagrees with calculated EQ 50% (${FormatUtils.formatPrice(calcEq, cleanSym)}), diff=$eqDiff > tol=$tol."
        }

        // 7. Optional pixel coordinate verification when chart viewport params are supplied
        val drawGeom = if (chartLo != null && chartSpan != null && topPad != null && chartH != null && boundsValid) {
            ChartCoordinateMath.verifyPremiumDiscountDrawGeometry(
                rangeHigh = dispHigh,
                rangeLow = dispLow,
                displayedEq = dispEq,
                chartLo = chartLo,
                chartSpan = chartSpan,
                topPad = topPad,
                chartH = chartH
            )
        } else null
        if (drawGeom != null && !drawGeom.valid) {
            failures += drawGeom.detail
        }

        val status = if (failures.isEmpty()) VerificationStatus.VERIFIED else VerificationStatus.INVALID_OR_MISMATCH
        return EtfRangeVerificationReport(
            symbol = cleanSym,
            expectedEtfTimeframe = expectedTf,
            actualRangeTimeframe = actualTf,
            expectedBias = expectedBias,
            status = status,
            swingHighPrice = range.swingHigh,
            swingHighTimeMs = range.highTimeMs.takeIf { it > 0L },
            swingHighIndex = range.swingHighIndex.takeIf { it >= 0 },
            swingHighConfirmed = highConfirmed,
            swingLowPrice = range.swingLow,
            swingLowTimeMs = range.lowTimeMs.takeIf { it > 0L },
            swingLowIndex = range.swingLowIndex.takeIf { it >= 0 },
            swingLowConfirmed = lowConfirmed,
            chronologicalOrderValid = chronologyOk,
            activeLegValid = activeLegOk,
            invalidated = invalidatedNow,
            timeframeMatchValid = timeframeMatchValid,
            calculatedRangeHigh = range.swingHigh.takeIf { boundsValid },
            calculatedRangeLow = range.swingLow.takeIf { boundsValid },
            displayedRangeHigh = dispHigh.takeIf { displayedRange.isValidBounds },
            displayedRangeLow = dispLow.takeIf { displayedRange.isValidBounds },
            calculatedEq50 = calcEq.takeIf { calcEq.isFinite() },
            displayedEq50 = dispEq.takeIf { dispEq.isFinite() },
            eqDifference = eqDiff.takeIf { eqDiff.isFinite() },
            eqTolerance = tol,
            eqMathValid = eqMathValid,
            eqDisplayedMatchValid = eqDisplayedMatchValid,
            premiumZoneLow = calcEq.takeIf { boundsValid },
            premiumZoneHigh = range.swingHigh.takeIf { boundsValid },
            discountZoneLow = range.swingLow.takeIf { boundsValid },
            discountZoneHigh = calcEq.takeIf { boundsValid },
            rangeMatchesChart = rangeMatchesChart,
            drawGeometry = drawGeom,
            failureReasons = failures
        )
    }

    /**
     * Classifies a PD array strictly against a verified ETF dealing range and its unrounded EQ 50%.
     * Any unverified range returns null.
     */
    fun classifyPdArray(
        lower: Double,
        upper: Double,
        report: EtfRangeVerificationReport
    ): PdArrayZoneClass? {
        if (!report.isVerified) return null
        val eq = report.calculatedEq50 ?: return null
        return classifyPdArrayBounds(lower, upper, eq, report.eqTolerance)
    }

    fun classifyPdArrayBounds(
        lower: Double,
        upper: Double,
        equilibrium: Double,
        tolerance: Double
    ): PdArrayZoneClass? {
        if (!lower.isFinite() || !upper.isFinite() || lower <= 0.0 ||
            upper <= lower || !equilibrium.isFinite()
        ) return null
        val tol = tolerance.coerceAtLeast(1e-10)
        return when {
            upper < equilibrium - tol -> PdArrayZoneClass.DISCOUNT
            lower > equilibrium + tol -> PdArrayZoneClass.PREMIUM
            lower < equilibrium - tol && upper > equilibrium + tol -> PdArrayZoneClass.CROSSING_EQUILIBRIUM
            else -> PdArrayZoneClass.EQUILIBRIUM
        }
    }

    /**
     * Checks whether a PD array's actual [lower, upper] boundaries lie completely inside the
     * verified active ETF dealing range [rangeLow, rangeHigh]. Arrays formed outside the active
     * dealing range must never qualify for entry signals.
     */
    fun isInsideDealingRange(
        lower: Double,
        upper: Double,
        report: EtfRangeVerificationReport
    ): Boolean {
        if (!report.isVerified) return false
        val rangeLow = report.calculatedRangeLow ?: return false
        val rangeHigh = report.calculatedRangeHigh ?: return false
        if (!lower.isFinite() || !upper.isFinite() || lower <= 0.0 || upper <= lower) return false
        if (!rangeLow.isFinite() || !rangeHigh.isFinite() || rangeHigh <= rangeLow) return false
        val lo = lower
        val hi = upper
        val tol = report.eqTolerance.coerceAtLeast(1e-10)
        return lo >= rangeLow - tol && hi <= rangeHigh + tol
    }

    /**
     * Classifies a single price point against a verified ETF dealing range.
     */
    fun classifyPrice(
        price: Double,
        report: EtfRangeVerificationReport
    ): PdArrayZoneClass? {
        if (!report.isVerified) return null
        val eq = report.calculatedEq50 ?: return null
        if (!price.isFinite() || price <= 0.0) return null
        val tol = report.eqTolerance.coerceAtLeast(1e-10)
        return when {
            price < eq - tol -> PdArrayZoneClass.DISCOUNT
            price > eq + tol -> PdArrayZoneClass.PREMIUM
            else -> PdArrayZoneClass.EQUILIBRIUM
        }
    }

    fun buildDiagnosticReport(
        symbol: String,
        dtfTf: String,
        dtfBias: MarketBias,
        etfTf: String,
        etfBias: MarketBias,
        cetfTf: String,
        cetfBias: MarketBias,
        rangeVerification: EtfRangeVerificationReport,
        candidatePdArray: HtfPdArrayRef?,
        interaction: PdArrayInteraction?,
        confirmationEventType: StructureEventType?,
        confirmationEventTimestampMs: Long?,
        finalDecision: SignalDecision,
        failureReasons: List<String>
    ): SignalDiagnosticReport {
        val cleanSym = symbol.uppercase()
        val eqStatus = when {
            rangeVerification.status == VerificationStatus.MISSING -> VerificationStatus.MISSING
            rangeVerification.eqMathValid && rangeVerification.eqDisplayedMatchValid -> VerificationStatus.VERIFIED
            else -> VerificationStatus.INVALID_OR_MISMATCH
        }
        val interactedInside = interaction != null && candidatePdArray != null &&
            interaction.pdArray.id == candidatePdArray.id

        val summary = buildString {
            appendLine("Symbol: $cleanSym | Decision: ${finalDecision.label}")
            appendLine("DTF ($dtfTf): ${dtfBias.label} | ETF ($etfTf): ${etfBias.label} | CETF ($cetfTf): ${cetfBias.label}")
            val hiStr = rangeVerification.swingHighPrice?.let { FormatUtils.formatPrice(it, cleanSym) } ?: "N/A"
            val loStr = rangeVerification.swingLowPrice?.let { FormatUtils.formatPrice(it, cleanSym) } ?: "N/A"
            val hiIdxStr = rangeVerification.swingHighIndex?.toString() ?: "-"
            val loIdxStr = rangeVerification.swingLowIndex?.toString() ?: "-"
            val hiTsStr = rangeVerification.swingHighTimeMs?.let { TimeUtils.formatDateTime(it) } ?: "N/A"
            val loTsStr = rangeVerification.swingLowTimeMs?.let { TimeUtils.formatDateTime(it) } ?: "N/A"
            appendLine("ETF Swing High: $hiStr (idx=$hiIdxStr, $hiTsStr, confirmed=${rangeVerification.swingHighConfirmed})")
            appendLine("ETF Swing Low:  $loStr (idx=$loIdxStr, $loTsStr, confirmed=${rangeVerification.swingLowConfirmed})")
            val calcEqStr = rangeVerification.calculatedEq50?.let { FormatUtils.formatPrice(it, cleanSym) } ?: "N/A"
            val dispEqStr = rangeVerification.displayedEq50?.let { FormatUtils.formatPrice(it, cleanSym) } ?: "N/A"
            val diffStr = rangeVerification.eqDifference?.let { String.format(java.util.Locale.US, "%.8f", it) } ?: "N/A"
            appendLine("EQ 50%: calc=$calcEqStr | disp=$dispEqStr | diff=$diffStr | Status=${eqStatus.label}")
            appendLine("Dealing Range Status: ${rangeVerification.status.label} | Chart Sync=${rangeVerification.rangeMatchesChart}")
            if (rangeVerification.premiumZoneLow != null && rangeVerification.premiumZoneHigh != null &&
                rangeVerification.discountZoneLow != null && rangeVerification.discountZoneHigh != null
            ) {
                appendLine(
                    "Zones: Premium [${FormatUtils.formatPrice(rangeVerification.premiumZoneLow, cleanSym)}–${FormatUtils.formatPrice(rangeVerification.premiumZoneHigh, cleanSym)}], " +
                        "Discount [${FormatUtils.formatPrice(rangeVerification.discountZoneLow, cleanSym)}–${FormatUtils.formatPrice(rangeVerification.discountZoneHigh, cleanSym)}]"
                )
            }
            if (candidatePdArray != null) {
                appendLine(
                    "Candidate PD Array: ${candidatePdArray.sourceRole.code} ${candidatePdArray.timeframe} ${candidatePdArray.type.label} " +
                        "[${FormatUtils.formatPrice(candidatePdArray.lower, cleanSym)}–${FormatUtils.formatPrice(candidatePdArray.upper, cleanSym)}] -> ${candidatePdArray.zoneClassification?.label ?: "Unclassified"}"
                )
            } else {
                appendLine("Candidate PD Array: None")
            }
            val cetfTs = confirmationEventTimestampMs?.let { TimeUtils.formatDateTime(it) } ?: "N/A"
            appendLine("CETF Confirmation: ${confirmationEventType?.label ?: "None"} ($cetfTs) | Inside Qualifying Array=$interactedInside")
            if (interaction != null) {
                appendLine(
                    "Confirmation Candle: idx=${interaction.candleIndex}, ${TimeUtils.formatDateTime(interaction.candleTimestampMs)}, " +
                        "low=${FormatUtils.formatPrice(interaction.candleLow, cleanSym)}, " +
                        "high=${FormatUtils.formatPrice(interaction.candleHigh, cleanSym)}, " +
                        "close=${FormatUtils.formatPrice(interaction.candleClose, cleanSym)}"
                )
            } else {
                appendLine("Confirmation Candle Interaction: not established")
            }
            if (failureReasons.isNotEmpty()) {
                append("Rejections: ${failureReasons.joinToString(" | ")}")
            } else {
                append("Audit Result: All ETF dealing range, EQ 50%, P/D, and CETF checks PASSED.")
            }
        }

        return SignalDiagnosticReport(
            symbol = cleanSym,
            dtfTimeframe = dtfTf,
            dtfBias = dtfBias,
            etfTimeframe = etfTf,
            etfBias = etfBias,
            cetfTimeframe = cetfTf,
            cetfBias = cetfBias,
            rangeStatus = rangeVerification.status,
            eqStatus = eqStatus,
            rangeVerification = rangeVerification,
            candidatePdArrayType = candidatePdArray?.let { "${it.sourceRole.code} ${it.type.label}" },
            candidatePdArrayLower = candidatePdArray?.lower,
            candidatePdArrayUpper = candidatePdArray?.upper,
            candidatePdArrayZoneClass = candidatePdArray?.zoneClassification,
            cetfConfirmationType = confirmationEventType,
            cetfConfirmationTimestampMs = confirmationEventTimestampMs,
            cetfInteractedInsideArray = interactedInside,
            finalDecision = finalDecision,
            auditSummary = summary,
            failureReasons = failureReasons
        )
    }
}
