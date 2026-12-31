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
import com.example.data.model.StructureEventType
import com.example.data.model.VerificationStatus
import kotlin.math.abs

/**
 * Shared chart price-to-pixel Y coordinate math and geometry self-check.
 * Both the Canvas renderer and verification tests use this exact mapping so
 * EQ 50% and Premium/Discount zones never diverge from calculated prices.
 */
object ChartCoordinateMath {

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

        // 1. No mixing of DTF / ETF / CETF timeframes or candle series
        val smcTfMatches = etfSmc.timeframe.isBlank() || expectedTf.isBlank() ||
            etfSmc.timeframe.equals(expectedTf, ignoreCase = true)
        val rangeTfMatches = range.timeframe.isBlank() || expectedTf.isBlank() ||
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

            // Ground against actual ETF closed candles when supplied
            val closedEtf = etfCandles.filter { it.closed }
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

        val displayedTfOk = displayedRange.timeframe.isBlank() || expectedTf.isBlank() ||
            displayedRange.timeframe.equals(expectedTf, ignoreCase = true)
        val rangeMatchesChart = boundsValid &&
            displayedTfOk &&
            displayedRange.isValidBounds &&
            abs(dispHigh - range.swingHigh) <= tol &&
            abs(dispLow - range.swingLow) <= tol &&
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
        if (!lower.isFinite() || !upper.isFinite() || lower <= 0.0 || upper <= 0.0) return null
        val lo = minOf(lower, upper)
        val hi = maxOf(lower, upper)
        val tol = report.eqTolerance.coerceAtLeast(1e-10)
        return when {
            hi < eq - tol -> PdArrayZoneClass.DISCOUNT
            lo > eq + tol -> PdArrayZoneClass.PREMIUM
            lo < eq - tol && hi > eq + tol -> PdArrayZoneClass.CROSSING_EQUILIBRIUM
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
        if (!lower.isFinite() || !upper.isFinite() || lower <= 0.0 || upper <= 0.0) return false
        if (!rangeLow.isFinite() || !rangeHigh.isFinite() || rangeHigh <= rangeLow) return false
        val lo = minOf(lower, upper)
        val hi = maxOf(lower, upper)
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
