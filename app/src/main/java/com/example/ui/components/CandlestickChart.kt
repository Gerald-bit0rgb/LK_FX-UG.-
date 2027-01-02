package com.example.ui.components

import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import com.example.core.FormatUtils
import com.example.core.TimeUtils
import com.example.data.local.ChartOverlaySettings
import com.example.data.model.Candle
import com.example.data.model.DrawingType
import com.example.data.model.LiquiditySide
import com.example.data.model.MarketBias
import com.example.data.model.MitigationStatus
import com.example.data.model.PdArrayZoneClass
import com.example.data.model.PremiumDiscountRange
import com.example.data.model.SavedDrawing
import com.example.data.model.SessionLevelSet
import com.example.data.model.SignalDecision
import com.example.data.model.SmcAnalysisResult
import com.example.data.model.SmcSignalSnapshot
import com.example.data.model.StructureEvent
import com.example.data.model.StructureEventType
import com.example.data.model.StructureTier
import com.example.data.model.SwingType
import com.example.data.model.TradePlan
import com.example.data.model.VerificationStatus
import com.example.domain.engine.ChartCoordinateMath
import com.example.domain.engine.EtfDealingRangeAuthority
import com.example.ui.theme.AmberWarn
import com.example.ui.theme.BearishRed
import com.example.ui.theme.BullishGreen
import com.example.ui.theme.ChartDrawBox
import com.example.ui.theme.ChartFvgBear
import com.example.ui.theme.ChartFvgBull
import com.example.ui.theme.ChartSignalSl
import com.example.ui.theme.ChartSignalTp2
import com.example.ui.theme.ChartStructBear
import com.example.ui.theme.ChartStructBull
import com.example.ui.theme.CyanInfo
import com.example.ui.theme.GoldAccent
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.ObsidianBorderSubtle
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.VioletAccent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlin.math.abs

/**
 * Interactive native Compose Canvas Candlestick Chart supporting:
 * - Default ~100 visible candles with pinch zoom out & horizontal pan
 * - Tap crosshair readout with full OHLC & price axis
 * - Volume histogram
 * - Deterministic SMC/ICT overlays:
 *   HH/HL/LH/LL (pure structural labels with NO numerical price beside them),
 *   Confirmed external BOS/CHoCH/MSS, FVG/IFVG, OB, BB, RB,
 *   EQH/EQL liquidity pools & liquidity sweeps, Premium/Discount/Equilibrium, Session H/L
 * - Collision-avoiding label placement for crisp readability
 * - Persistent user drawings (Horizontal Line, Trendline, Rectangle, Fibonacci retracement)
 */
@Composable
fun InteractiveCandlestickChart(
    symbol: String,
    candles: List<Candle>,
    smc: SmcAnalysisResult?,
    sessionLevels: SessionLevelSet,
    overlays: ChartOverlaySettings,
    savedDrawings: List<SavedDrawing>,
    activeDrawingTool: DrawingType?,
    onDrawingCreated: (type: DrawingType, price1: Double, time1: Long, price2: Double?, time2: Long?) -> Unit,
    onCrosshairCandle: (Candle?) -> Unit,
    modifier: Modifier = Modifier,
    activeTradePlan: TradePlan? = null,
    signalSnapshot: SmcSignalSnapshot? = null,
    etfDealingRange: PremiumDiscountRange? = null,
    dtfBiasContext: MarketBias? = null,
    dtfTimeframeCode: String = "",
    etfTimeframeCode: String = "",
    isCetfView: Boolean = false,
    isDirectionView: Boolean = false,
    tzId: String = TimeUtils.DEFAULT_TIMEZONE_ID,
    isDailyOrHigher: Boolean = false,
    bidPrice: Double? = null,
    magnetSnap: Boolean = false,
    resetSignal: Int = 0,
    defaultVisibleCount: Float = 100f,
    timeframeCode: String = ""
) {
    LaunchedEffect(symbol, timeframeCode) {
        onCrosshairCandle(null)
    }
    var visibleCount by remember(symbol, timeframeCode, resetSignal, defaultVisibleCount, candles.isNotEmpty()) {
        mutableFloatStateOf(
            if (candles.isNotEmpty()) defaultVisibleCount.coerceAtMost(candles.size.toFloat().coerceAtLeast(22f))
            else defaultVisibleCount
        )
    }
    var scrollOffset by remember(symbol, timeframeCode, resetSignal) { mutableFloatStateOf(0f) }
    var crosshairIndex by remember(symbol, timeframeCode, resetSignal) { mutableStateOf<Int?>(null) }
    var pendingAnchor by remember(symbol, timeframeCode, candles.firstOrNull()?.openTimeMs, activeDrawingTool) {
        mutableStateOf<Pair<Double, Long>?>(null)
    }
    val indexByTime = remember(candles) {
        candles.mapIndexed { idx, c -> c.openTimeMs to idx }.toMap()
    }
    val activePdRange = when {
        isDirectionView -> smc?.premiumDiscount
        isCetfView -> signalSnapshot?.etfDealingRange ?: etfDealingRange
        else -> etfDealingRange ?: smc?.premiumDiscount
    }
    val candleStepMs = remember(candles) {
        if (candles.size < 2) 3_600_000L
        else candles.zipWithNext { a, b -> b.openTimeMs - a.openTimeMs }
            .filter { it > 0L }
            .minOrNull() ?: 3_600_000L
    }

    val fibLevels = remember { listOf(0.0, 0.236, 0.382, 0.5, 0.618, 0.705, 0.786, 1.0) }
    val density = LocalDensity.current
    val rightAxisW = with(density) { 64.dp.toPx() }.coerceAtLeast(120f)
    val topPadPx = with(density) { 10.dp.toPx() }
    val bottomPadPx = with(density) { 16.dp.toPx() }

    Box(
        modifier = modifier
            .background(ObsidianBg)
            .pointerInput(candles, activeDrawingTool, rightAxisW) {
                detectTransformGestures { _, pan, zoom, _ ->
                    if (zoom != 1f) {
                        visibleCount = (visibleCount / zoom).coerceIn(22f, candles.size.toFloat().coerceAtLeast(22f))
                    }
                    if (pan.x != 0f && candles.isNotEmpty()) {
                        val chartW = (size.width - rightAxisW).coerceAtLeast(100f)
                        val pxPerCandle = chartW / visibleCount
                        val maxScroll = (candles.size - visibleCount).coerceAtLeast(0f)
                        scrollOffset = (scrollOffset + pan.x / pxPerCandle).coerceIn(0f, maxScroll)
                    }
                }
            }
            .pointerInput(candles, activeDrawingTool, visibleCount, scrollOffset, magnetSnap, overlays, activePdRange, rightAxisW, topPadPx, bottomPadPx) {
                detectTapGestures { offset ->
                    if (candles.isEmpty()) return@detectTapGestures
                    val chartW = (size.width - rightAxisW).coerceAtLeast(100f)
                    val topPad = topPadPx
                    val volReserve = if (overlays.showVolume) size.height * 0.12f else 0f
                    val chartH = (size.height - topPad - volReserve - bottomPadPx).coerceAtLeast(80f)

                    val vis = visibleCount.toInt().coerceIn(1, candles.size)
                    val endIdx = (candles.size - scrollOffset.toInt()).coerceIn(vis, candles.size)
                    val startIdx = (endIdx - vis).coerceAtLeast(0)
                    val slice = candles.subList(startIdx, endIdx)
                    val minP = slice.minOf { it.low }
                    val maxP = slice.maxOf { it.high }
                    val priceBounds = ChartCoordinateMath.calculateVisiblePriceBounds(
                        candleLow = minP,
                        candleHigh = maxP,
                        dealingRange = activePdRange,
                        includeDealingRange = overlays.showPremiumDiscount
                    )
                    val lo = priceBounds.low
                    val hi = priceBounds.high

                    val localIdx = ((offset.x / chartW) * slice.size).toInt().coerceIn(0, slice.lastIndex)
                    val absIdx = startIdx + localIdx
                    val candle = candles[absIdx]
                    val rawTappedPrice = hi - ((offset.y - topPad) / chartH).coerceIn(0f, 1f) * (hi - lo)
                    val tappedPrice = if (magnetSnap && activeDrawingTool != null) {
                        listOf(candle.high, candle.low, candle.open, candle.close)
                            .minByOrNull { abs(it - rawTappedPrice) } ?: rawTappedPrice
                    } else {
                        rawTappedPrice
                    }

                    if (activeDrawingTool != null) {
                        when (activeDrawingTool) {
                            DrawingType.HORIZONTAL_LINE -> {
                                onDrawingCreated(DrawingType.HORIZONTAL_LINE, tappedPrice, candle.openTimeMs, null, null)
                                pendingAnchor = null
                            }
                            DrawingType.TRENDLINE, DrawingType.RECTANGLE, DrawingType.FIBONACCI -> {
                                val first = pendingAnchor
                                if (first == null) {
                                    pendingAnchor = tappedPrice to candle.openTimeMs
                                } else {
                                    onDrawingCreated(activeDrawingTool, first.first, first.second, tappedPrice, candle.openTimeMs)
                                    pendingAnchor = null
                                }
                            }
                        }
                    } else {
                        crosshairIndex = if (crosshairIndex == absIdx) null else absIdx
                        onCrosshairCandle(crosshairIndex?.let { candles.getOrNull(it) })
                    }
                }
            }
            .pointerInput(candles, activeDrawingTool, rightAxisW) {
                if (activeDrawingTool == null) {
                    detectHorizontalDragGestures { _, dragAmount ->
                        if (candles.isNotEmpty()) {
                            val chartW = (size.width - rightAxisW).coerceAtLeast(100f)
                            val pxPerCandle = chartW / visibleCount
                            val maxScroll = (candles.size - visibleCount).coerceAtLeast(0f)
                            scrollOffset = (scrollOffset + dragAmount / pxPerCandle).coerceIn(0f, maxScroll)
                        }
                    }
                }
            }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            if (candles.isEmpty()) return@Canvas

            val chartW = (size.width - rightAxisW).coerceAtLeast(100f)
            val topPad = topPadPx
            val bottomPad = bottomPadPx
            val volHeight = if (overlays.showVolume) size.height * 0.12f else 0f
            val chartH = (size.height - topPad - bottomPad - volHeight).coerceAtLeast(80f)

            val vis = visibleCount.toInt().coerceIn(1, candles.size)
            val endIdx = (candles.size - scrollOffset.toInt()).coerceIn(vis, candles.size)
            val startIdx = (endIdx - vis).coerceAtLeast(0)
            val slice = candles.subList(startIdx, endIdx)

            val minRaw = slice.minOf { it.low }
            val maxRaw = slice.maxOf { it.high }
            val priceBounds = ChartCoordinateMath.calculateVisiblePriceBounds(
                candleLow = minRaw,
                candleHigh = maxRaw,
                dealingRange = activePdRange,
                includeDealingRange = overlays.showPremiumDiscount
            )
            val lo = priceBounds.low
            val hi = priceBounds.high
            val span = (hi - lo).coerceAtLeast(1e-9)

            fun priceToY(p: Double): Float = ChartCoordinateMath.priceToY(p, lo, span, topPad, chartH)
            fun absIdxToX(idx: Float): Float = ((idx - startIdx) + 0.5f) * (chartW / slice.size)
            fun absIdxToX(idx: Int): Float = absIdxToX(idx.toFloat())
            fun timeToX(ts: Long): Float {
                indexByTime[ts]?.let { exact -> return absIdxToX(exact) }
                val exactIdx = candles.indexOfFirst { it.openTimeMs >= ts }
                return when {
                    exactIdx == 0 && ts < candles.first().openTimeMs -> {
                        val deltaCandles = (ts - candles.first().openTimeMs).toFloat() / candleStepMs.toFloat()
                        absIdxToX(deltaCandles)
                    }
                    exactIdx >= 0 -> absIdxToX(exactIdx)
                    else -> {
                        val lastIdx = candles.lastIndex
                        val deltaCandles = (ts - candles[lastIdx].openTimeMs).toFloat() / candleStepMs.toFloat()
                        absIdxToX(lastIdx + deltaCandles)
                    }
                }
            }

            val candleStep = chartW / slice.size
            val bodyWidth = (candleStep * 0.64f).coerceIn(2f, 20f)
            val dashEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f)
            val fineDashEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 5f), 0f)
            val labelPaint = Paint().apply {
                color = android.graphics.Color.parseColor("#94A3B8")
                textSize = if (size.height < 420f) 19f else 22f
                isAntiAlias = true
                typeface = android.graphics.Typeface.MONOSPACE
            }
            val smallPaint = Paint().apply {
                color = android.graphics.Color.parseColor("#94A3B8")
                textSize = if (size.height < 420f) 17f else 19f
                isAntiAlias = true
                typeface = android.graphics.Typeface.MONOSPACE
            }
            val textBounds = Rect()
            val placedLabels = mutableListOf<RectF>()

            fun tryReserveLabel(left: Float, top: Float, width: Float, height: Float, padPx: Float = 4f): Boolean {
                val candidate = RectF(left - padPx, top - padPx, left + width + padPx, top + height + padPx)
                if (placedLabels.any { RectF.intersects(it, candidate) }) return false
                placedLabels.add(candidate)
                return true
            }

            // Grid + Price axis labels
            val gridSteps = 5
            for (g in 0..gridSteps) {
                val p = lo + (span * g / gridSteps)
                val y = priceToY(p)
                drawLine(ObsidianBorderSubtle, Offset(0f, y), Offset(chartW, y), strokeWidth = 1f)
                drawContext.canvas.nativeCanvas.drawText(
                    FormatUtils.formatPrice(p, symbol),
                    chartW + 10f,
                    y + 7f,
                    labelPaint
                )
            }

            clipRect(left = 0f, top = topPad, right = chartW, bottom = topPad + chartH) {
                // DTF Directional Bias badge pinned cleanly at top-left
                val resolvedDtfBias = signalSnapshot?.dtf?.bias ?: dtfBiasContext
                if (resolvedDtfBias != null) {
                    val dtfTfLabel = signalSnapshot?.dtf?.timeframe?.ifBlank { dtfTimeframeCode } ?: dtfTimeframeCode
                    val biasTag = "DTF${if (dtfTfLabel.isNotBlank()) " $dtfTfLabel" else ""}: ${resolvedDtfBias.label.uppercase()}"
                    val biasCol = when (resolvedDtfBias) {
                        MarketBias.BULLISH -> BullishGreen
                        MarketBias.BEARISH -> BearishRed
                        else -> AmberWarn
                    }
                    smallPaint.color = biasCol.toArgb()
                    smallPaint.getTextBounds(biasTag, 0, biasTag.length, textBounds)
                    val tw = textBounds.width().toFloat()
                    val th = textBounds.height().toFloat()
                    val bx = 8f
                    val by = topPad + 6f
                    if (tryReserveLabel(bx, by, tw + 14f, th + 10f, padPx = 2f)) {
                        drawRoundRect(
                            color = ObsidianBg.copy(alpha = 0.86f),
                            topLeft = Offset(bx, by),
                            size = Size(tw + 14f, th + 10f),
                            cornerRadius = CornerRadius(5f, 5f)
                        )
                        drawRoundRect(
                            color = biasCol.copy(alpha = 0.7f),
                            topLeft = Offset(bx, by),
                            size = Size(tw + 14f, th + 10f),
                            cornerRadius = CornerRadius(5f, 5f),
                            style = Stroke(width = 1.2f)
                        )
                        drawContext.canvas.nativeCanvas.drawText(biasTag, bx + 7f, by + th + 3f, smallPaint)
                    }
                    smallPaint.color = TextSecondary.toArgb()
                }

                // ETF (or DTF when on DTF chart) Dealing Range / 50% Equilibrium / Premium & Discount Zones
                val pdScopePrefix = when {
                    isDirectionView -> "DTF"
                    isCetfView && etfTimeframeCode.isNotBlank() -> "ETF $etfTimeframeCode"
                    timeframeCode.isNotBlank() && timeframeCode.equals(etfTimeframeCode, ignoreCase = true) -> "ETF $etfTimeframeCode"
                    timeframeCode.isNotBlank() -> timeframeCode
                    else -> "Chart"
                }
                if (overlays.showPremiumDiscount && activePdRange != null && activePdRange.isValidBounds) {
                    val pd = activePdRange
                    val calcEq = EtfDealingRangeAuthority.calculateEquilibriumUnrounded(pd.swingHigh, pd.swingLow)
                    val eqTol = EtfDealingRangeAuthority.eqToleranceFor(symbol, calcEq)
                    val eqMatches = abs(pd.equilibrium - calcEq) <= eqTol
                    val geomCheck = ChartCoordinateMath.verifyPremiumDiscountDrawGeometry(
                        rangeHigh = pd.swingHigh,
                        rangeLow = pd.swingLow,
                        displayedEq = calcEq,
                        chartLo = lo,
                        chartSpan = span,
                        topPad = topPad,
                        chartH = chartH
                    )
                    val isEtfView = !isDirectionView && !isCetfView &&
                        timeframeCode.equals(etfTimeframeCode, ignoreCase = true)
                    val etfVerification = when {
                        isDirectionView -> null
                        isCetfView -> signalSnapshot?.etfVerification
                        isEtfView -> signalSnapshot?.etfVerification ?: EtfDealingRangeAuthority.verifyEtfDealingRange(
                            symbol = symbol,
                            expectedEtfTimeframe = etfTimeframeCode,
                            expectedBias = pd.biasContext,
                            etfSmc = smc,
                            etfCandles = candles,
                            displayedRangeOverride = pd,
                            displayedEqOverride = calcEq
                        )
                        else -> null
                    }
                    val isEngineVerified = if (isDirectionView) {
                        pd.highConfirmed && pd.lowConfirmed && !pd.invalidated && eqMatches && geomCheck.valid
                    } else {
                        etfVerification?.let { verification ->
                            verification.isVerified &&
                                verification.calculatedRangeHigh?.let { abs(it - pd.swingHigh) <= eqTol } == true &&
                                verification.calculatedRangeLow?.let { abs(it - pd.swingLow) <= eqTol } == true &&
                                verification.calculatedEq50?.let { abs(it - calcEq) <= eqTol } == true &&
                                pd.highConfirmed && pd.lowConfirmed && !pd.invalidated && eqMatches && geomCheck.valid
                        } == true
                    }

                    val originTs = listOf(pd.lowTimeMs, pd.highTimeMs).filter { it > 0L }.minOrNull() ?: 0L
                    val rangeStartX = if (originTs > 0L) timeToX(originTs).coerceIn(0f, chartW * 0.85f) else 0f
                    val rangeWidth = (chartW - rangeStartX).coerceAtLeast(24f)

                    val rawHighY = priceToY(pd.swingHigh)
                    val rawLowY = priceToY(pd.swingLow)
                    val eqY = priceToY(calcEq)
                    val highY = rawHighY.coerceIn(topPad, topPad + chartH)
                    val lowY = rawLowY.coerceIn(topPad, topPad + chartH)
                    val eqClamped = eqY.coerceIn(topPad, topPad + chartH)

                    val premColor = if (isEngineVerified) VioletAccent else AmberWarn
                    val discColor = if (isEngineVerified) CyanInfo else AmberWarn
                    val eqColor = if (isEngineVerified) AmberWarn else BearishRed
                    val bandAlpha = if (isEngineVerified) 0.14f else 0.08f

                    if (eqClamped > highY) {
                        drawRect(premColor.copy(alpha = bandAlpha), Offset(rangeStartX, highY), Size(rangeWidth, eqClamped - highY))
                        if (eqClamped - highY > 24f) {
                            val premTag = if (isEngineVerified) "$pdScopePrefix PREMIUM" else "$pdScopePrefix PREMIUM (UNVERIFIED)"
                            smallPaint.color = premColor.copy(alpha = 0.88f).toArgb()
                            smallPaint.getTextBounds(premTag, 0, premTag.length, textBounds)
                            val ty = (highY + textBounds.height() + 8f).coerceAtMost(eqClamped - 6f)
                            val tx = (rangeStartX + 8f).coerceIn(6f, (chartW - textBounds.width() - 8f).coerceAtLeast(6f))
                            if (tryReserveLabel(tx, ty - textBounds.height(), textBounds.width().toFloat(), textBounds.height().toFloat(), padPx = 2f)) {
                                drawContext.canvas.nativeCanvas.drawText(premTag, tx, ty, smallPaint)
                            }
                        }
                    }
                    if (lowY > eqClamped) {
                        drawRect(discColor.copy(alpha = bandAlpha), Offset(rangeStartX, eqClamped), Size(rangeWidth, lowY - eqClamped))
                        if (lowY - eqClamped > 24f) {
                            val discTag = if (isEngineVerified) "$pdScopePrefix DISCOUNT" else "$pdScopePrefix DISCOUNT (UNVERIFIED)"
                            smallPaint.color = discColor.copy(alpha = 0.88f).toArgb()
                            smallPaint.getTextBounds(discTag, 0, discTag.length, textBounds)
                            val ty = (lowY - 8f).coerceAtLeast(eqClamped + textBounds.height() + 6f)
                            val tx = (rangeStartX + 8f).coerceIn(6f, (chartW - textBounds.width() - 8f).coerceAtLeast(6f))
                            if (tryReserveLabel(tx, ty - textBounds.height(), textBounds.width().toFloat(), textBounds.height().toFloat(), padPx = 2f)) {
                                drawContext.canvas.nativeCanvas.drawText(discTag, tx, ty, smallPaint)
                            }
                        }
                    }
                    if (rawHighY in topPad..(topPad + chartH)) {
                        drawLine(premColor.copy(alpha = 0.58f), Offset(rangeStartX, rawHighY), Offset(chartW, rawHighY), strokeWidth = 1.3f, pathEffect = dashEffect)
                    }
                    if (rawLowY in topPad..(topPad + chartH)) {
                        drawLine(discColor.copy(alpha = 0.58f), Offset(rangeStartX, rawLowY), Offset(chartW, rawLowY), strokeWidth = 1.3f, pathEffect = dashEffect)
                    }
                    if (eqY in topPad..(topPad + chartH)) {
                        drawLine(eqColor.copy(alpha = 0.82f), Offset(rangeStartX, eqY), Offset(chartW, eqY), strokeWidth = 1.6f, pathEffect = dashEffect)
                        val eqTag = if (isEngineVerified) {
                            "$pdScopePrefix EQ 50% ${FormatUtils.formatPrice(calcEq, symbol)}"
                        } else {
                            "$pdScopePrefix EQ 50% ${FormatUtils.formatPrice(calcEq, symbol)} (UNVERIFIED)"
                        }
                        smallPaint.color = eqColor.toArgb()
                        smallPaint.getTextBounds(eqTag, 0, eqTag.length, textBounds)
                        val ty = (eqY - 6f).coerceAtLeast(topPad + textBounds.height() + 4f)
                        val tx = (rangeStartX + 8f).coerceIn(6f, (chartW - textBounds.width() - 8f).coerceAtLeast(6f))
                        if (tryReserveLabel(tx, ty - textBounds.height(), textBounds.width().toFloat(), textBounds.height().toFloat(), padPx = 2f)) {
                            drawContext.canvas.nativeCanvas.drawText(eqTag, tx, ty, smallPaint)
                        }
                    } else {
                        val eqEdgeTag = if (eqY < topPad) {
                            "▲ $pdScopePrefix EQ 50% ${FormatUtils.formatPrice(calcEq, symbol)} (Below EQ · Discount)"
                        } else {
                            "▼ $pdScopePrefix EQ 50% ${FormatUtils.formatPrice(calcEq, symbol)} (Above EQ · Premium)"
                        }
                        smallPaint.color = eqColor.toArgb()
                        smallPaint.getTextBounds(eqEdgeTag, 0, eqEdgeTag.length, textBounds)
                        val ey = if (eqY < topPad) topPad + textBounds.height() + 28f else topPad + chartH - 8f
                        if (tryReserveLabel(10f, ey - textBounds.height(), textBounds.width().toFloat(), textBounds.height().toFloat(), padPx = 2f)) {
                            drawContext.canvas.nativeCanvas.drawText(eqEdgeTag, 10f, ey, smallPaint)
                        }
                    }
                    if (!isEngineVerified && !isDirectionView) {
                        val warnTag = if (pd.invalidated) "$pdScopePrefix RANGE INVALIDATED" else "$pdScopePrefix P/D UNVERIFIED"
                        smallPaint.color = BearishRed.toArgb()
                        smallPaint.getTextBounds(warnTag, 0, warnTag.length, textBounds)
                        val wy = topPad + textBounds.height() + 30f
                        if (tryReserveLabel(8f, wy - textBounds.height(), textBounds.width().toFloat(), textBounds.height().toFloat(), padPx = 2f)) {
                            drawContext.canvas.nativeCanvas.drawText(warnTag, 8f, wy, smallPaint)
                        }
                    }
                    smallPaint.color = TextSecondary.toArgb()
                }

                // Confirmed external Strong / Weak High & Low pivots
                if ((overlays.showPremiumDiscount || overlays.showSwings) && smc != null && smc.strongWeakLevels.isNotEmpty()) {
                    smc.strongWeakLevels.forEach { lvl ->
                        val y = priceToY(lvl.price)
                        if (y !in topPad..(topPad + chartH)) return@forEach
                        val x1 = timeToX(lvl.timestampMs).coerceIn(0f, (chartW - 60f).coerceAtLeast(0f))
                        val col = if (lvl.isHigh) BearishRed else BullishGreen
                        drawLine(
                            color = col.copy(alpha = if (lvl.isStrong) 0.72f else 0.48f),
                            start = Offset(x1, y),
                            end = Offset(chartW, y),
                            strokeWidth = if (lvl.isStrong) 1.5f else 1.1f,
                            pathEffect = fineDashEffect
                        )
                        smallPaint.color = col.copy(alpha = 0.92f).toArgb()
                        smallPaint.getTextBounds(lvl.label, 0, lvl.label.length, textBounds)
                        val tw = textBounds.width().toFloat()
                        val th = textBounds.height().toFloat()
                        val tx = (chartW - tw - 8f).coerceAtLeast(8f)
                        val ty = if (lvl.isHigh) (y - 4f).coerceAtLeast(topPad + th + 2f) else (y + th + 6f).coerceAtMost(topPad + chartH - 3f)
                        if (tryReserveLabel(tx, ty - th, tw, th, padPx = 2f)) {
                            drawContext.canvas.nativeCanvas.drawText(lvl.label, tx, ty, smallPaint)
                        }
                        smallPaint.color = TextSecondary.toArgb()
                    }
                }

                // Helper to draw clean clipped rectangular SMC POIs (FVG, IFVG, OB, RB, BB)
                fun drawZoneBox(
                    ts: Long,
                    upper: Double,
                    lower: Double,
                    color: Color,
                    fillAlpha: Float,
                    strokeWidth: Float,
                    dashed: Boolean,
                    labelText: String,
                    midlinePrice: Double? = null
                ) {
                    val rawX1 = timeToX(ts)
                    if (rawX1 >= chartW) return
                    val x1 = rawX1.coerceAtLeast(0f)
                    val boxW = (chartW - x1).coerceAtLeast(10f)

                    val rawYTop = priceToY(upper)
                    val rawYBot = priceToY(lower)
                    if (rawYBot < topPad || rawYTop > topPad + chartH) return

                    val yTop = rawYTop.coerceAtLeast(topPad)
                    val yBot = rawYBot.coerceAtMost(topPad + chartH)
                    val boxH = yBot - yTop
                    if (boxH < 2f) return

                    drawRect(color.copy(alpha = fillAlpha), Offset(x1, yTop), Size(boxW, boxH))
                    drawRect(
                        color.copy(alpha = 0.68f),
                        Offset(x1, yTop),
                        Size(boxW, boxH),
                        style = Stroke(width = strokeWidth, pathEffect = if (dashed) dashEffect else null)
                    )
                    if (midlinePrice != null && boxH >= 10f) {
                        val ceY = priceToY(midlinePrice).coerceIn(yTop, yBot)
                        drawLine(color.copy(alpha = 0.6f), Offset(x1, ceY), Offset(x1 + boxW, ceY), strokeWidth = 1f, pathEffect = fineDashEffect)
                    }
                    smallPaint.color = color.toArgb()
                    smallPaint.getTextBounds(labelText, 0, labelText.length, textBounds)
                    val tw = textBounds.width().toFloat()
                    val th = textBounds.height().toFloat()
                    val textY = if (boxH >= th + 8f) yTop + th + 4f else (yTop - 4f).coerceAtLeast(topPad + th + 2f)
                    val textX = (x1 + 6f).coerceIn(4f, (chartW - tw - 8f).coerceAtLeast(4f))
                    if (tryReserveLabel(textX, textY - th, tw, th, padPx = 2f)) {
                        drawContext.canvas.nativeCanvas.drawText(labelText, textX, textY, smallPaint)
                    }
                    smallPaint.color = TextSecondary.toArgb()
                }

                // Fair Value Gaps (FVG / Inversion IFVG)
                if (overlays.showFvg && smc != null) {
                    smc.fvgs
                        .filter { it.mitigation != MitigationStatus.MITIGATED }
                        .takeLast(6)
                        .forEach { fvg ->
                            val c = if (fvg.direction == MarketBias.BULLISH) ChartFvgBull else ChartFvgBear
                            val alpha = if (fvg.isInversion) 0.16f else if (fvg.mitigation == MitigationStatus.PARTIAL) 0.12f else 0.22f
                            val direction = if (fvg.direction == MarketBias.BULLISH) "Bullish" else "Bearish"
                            val tagPrefix = if (fvg.isInversion) "IFVG" else "FVG"
                            drawZoneBox(
                                ts = fvg.timestampMs,
                                upper = fvg.upper,
                                lower = fvg.lower,
                                color = c,
                                fillAlpha = alpha,
                                strokeWidth = if (fvg.isInversion) 1.4f else 1f,
                                dashed = fvg.isInversion,
                                labelText = "$direction $tagPrefix",
                                midlinePrice = fvg.consequentEncroachment
                            )
                        }
                }

                // Order Blocks (OB)
                if (overlays.showOrderBlocks && smc != null) {
                    smc.orderBlocks
                        .filter { it.mitigation != MitigationStatus.MITIGATED }
                        .takeLast(4)
                        .forEach { ob ->
                            val c = if (ob.direction == MarketBias.BULLISH) CyanInfo else VioletAccent
                            val side = if (ob.direction == MarketBias.BULLISH) "Bullish" else "Bearish"
                            drawZoneBox(
                                ts = ob.timestampMs,
                                upper = ob.upper,
                                lower = ob.lower,
                                color = c,
                                fillAlpha = 0.18f,
                                strokeWidth = 1.2f,
                                dashed = false,
                                labelText = "$side OB"
                            )
                        }
                }

                // Rejection Blocks (RB)
                if (overlays.showRejectionBlocks && smc != null) {
                    smc.rejectionBlocks
                        .filter { it.mitigation != MitigationStatus.MITIGATED }
                        .takeLast(3)
                        .forEach { rb ->
                            val c = if (rb.direction == MarketBias.BULLISH) BullishGreen else BearishRed
                            val side = if (rb.direction == MarketBias.BULLISH) "Bullish" else "Bearish"
                            drawZoneBox(
                                ts = rb.timestampMs,
                                upper = rb.upper,
                                lower = rb.lower,
                                color = c,
                                fillAlpha = 0.15f,
                                strokeWidth = 1.1f,
                                dashed = false,
                                labelText = "$side RB"
                            )
                        }
                }

                // Breaker Blocks (BB)
                if (overlays.showBreakerBlocks && smc != null) {
                    smc.breakerBlocks
                        .filter { it.mitigation != MitigationStatus.MITIGATED }
                        .takeLast(3)
                        .forEach { bb ->
                            val side = if (bb.direction == MarketBias.BULLISH) "Bullish" else "Bearish"
                            drawZoneBox(
                                ts = bb.timestampMs,
                                upper = bb.upper,
                                lower = bb.lower,
                                color = GoldAccent,
                                fillAlpha = 0.18f,
                                strokeWidth = 1.2f,
                                dashed = true,
                                labelText = "$side BB"
                            )
                        }
                }

                // Liquidity Pools (EQH/EQL + structural pools)
                if (overlays.showLiquidity && smc != null) {
                    val eqPools = smc.liquidityLevels.filter { it.equalCount >= 2 && !it.label.startsWith("Swing ") }
                    val sessionInLiq = if (overlays.showSessionLevels) {
                        emptyList()
                    } else {
                        smc.liquidityLevels.filter {
                            it.label.contains("PDH") || it.label.contains("PDL") ||
                                it.label.contains("PWH") || it.label.contains("PWL") ||
                                it.label.contains("Asian") || it.label.contains("London")
                        }
                    }
                    val swingFallback = if (eqPools.size < 2) {
                        smc.liquidityLevels.filter { it.label.startsWith("Swing ") && !it.swept }.take(2)
                    } else emptyList()

                    (eqPools.take(4) + swingFallback + sessionInLiq.take(3))
                        .distinctBy { it.id }
                        .forEach { lvl ->
                            val y = priceToY(lvl.price)
                            if (y !in topPad..(topPad + chartH)) return@forEach
                            val color = if (lvl.side == LiquiditySide.BUY_SIDE) GoldAccent else CyanInfo
                            drawLine(color.copy(alpha = if (lvl.swept) 0.28f else 0.7f), Offset(0f, y), Offset(chartW, y), strokeWidth = 1.2f, pathEffect = dashEffect)
                            val tag = if (lvl.swept) "${lvl.label} swept" else lvl.label
                            smallPaint.color = color.toArgb()
                            smallPaint.getTextBounds(tag, 0, tag.length, textBounds)
                            val tw = textBounds.width().toFloat()
                            val th = textBounds.height().toFloat()
                            val ty = (y - 4f).coerceAtLeast(topPad + th + 2f)
                            if (tryReserveLabel(8f, ty - th, tw, th, padPx = 2f)) {
                                drawContext.canvas.nativeCanvas.drawText(tag, 8f, ty, smallPaint)
                            }
                            smallPaint.color = TextSecondary.toArgb()
                        }
                }

                // Session High/Low, PDH/PDL & PWH/PWL Levels
                if (overlays.showSessionLevels) {
                    listOf(
                        "PWH" to sessionLevels.previousWeekHigh,
                        "PWL" to sessionLevels.previousWeekLow,
                        "PDH" to sessionLevels.previousDayHigh,
                        "PDL" to sessionLevels.previousDayLow,
                        "LON H" to sessionLevels.londonHigh,
                        "LON L" to sessionLevels.londonLow,
                        "ASIA H" to sessionLevels.asianHigh,
                        "ASIA L" to sessionLevels.asianLow
                    ).forEach { (tag, px) ->
                        if (px == null) return@forEach
                        val y = priceToY(px)
                        if (y !in topPad..(topPad + chartH)) return@forEach
                        val col = if (tag.startsWith("PW")) CyanInfo else AmberWarn
                        drawLine(col.copy(alpha = 0.5f), Offset(0f, y), Offset(chartW, y), strokeWidth = 1f, pathEffect = fineDashEffect)
                        smallPaint.color = col.toArgb()
                        smallPaint.getTextBounds(tag, 0, tag.length, textBounds)
                        val tw = textBounds.width().toFloat()
                        val th = textBounds.height().toFloat()
                        val tx = (chartW - tw - 10f).coerceAtLeast(8f)
                        val ty = (y - 4f).coerceAtLeast(topPad + th + 2f)
                        if (tryReserveLabel(tx, ty - th, tw, th, padPx = 2f)) {
                            drawContext.canvas.nativeCanvas.drawText(tag, tx, ty, smallPaint)
                        }
                        smallPaint.color = TextSecondary.toArgb()
                    }
                }

                // Candlesticks
                slice.forEachIndexed { i, c ->
                    val x = (i + 0.5f) * candleStep
                    val col = if (c.bullish) BullishGreen else BearishRed
                    val yHigh = priceToY(c.high)
                    val yLow = priceToY(c.low)
                    val yTop = priceToY(c.bodyTop)
                    val yBot = priceToY(c.bodyBottom)
                    val bHeight = (yBot - yTop).coerceAtLeast(2f)

                    drawLine(col, Offset(x, yHigh), Offset(x, yLow), strokeWidth = 1.6f)
                    drawRect(col, Offset(x - bodyWidth / 2f, yTop), Size(bodyWidth, bHeight))
                }

                // Swing Structure Markers & Labels ONLY — strictly NO numerical prices beside HH/HL/LH/LL/H/L
                if ((overlays.showStructure || overlays.showSwings) && smc != null) {
                    val allSwings = smc.externalSwings.filter { it.confirmed }
                    allSwings.forEach { sw ->
                        val x = timeToX(sw.timestampMs)
                        val y = priceToY(sw.price)
                        if (x in 0f..chartW && y in topPad..(topPad + chartH)) {
                            val lbl = if (overlays.showStructure) {
                                sw.label?.let { "External ${it.short}" }
                                    ?: if (sw.type == SwingType.HIGH) "External High" else "External Low"
                            } else {
                                if (sw.type == SwingType.HIGH) "External High" else "External Low"
                            }
                            val col = if (sw.type == SwingType.HIGH) BullishGreen else BearishRed
                            drawCircle(col, radius = if (overlays.showSwings) 4.5f else 3.5f, center = Offset(x, y))
                            labelPaint.color = col.toArgb()
                            labelPaint.getTextBounds(lbl, 0, lbl.length, textBounds)
                            val tw = textBounds.width().toFloat()
                            val th = textBounds.height().toFloat()
                            val textX = (x - tw / 2f).coerceIn(4f, (chartW - tw - 6f).coerceAtLeast(4f))
                            val textY = if (sw.type == SwingType.HIGH) {
                                (y - 9f).coerceAtLeast(topPad + th + 3f)
                            } else {
                                (y + th + 10f).coerceAtMost(topPad + chartH - 4f)
                            }
                            if (tryReserveLabel(textX, textY - th, tw, th, padPx = 4f)) {
                                drawContext.canvas.nativeCanvas.drawText(lbl, textX, textY, labelPaint)
                            }
                            labelPaint.color = TextSecondary.toArgb()
                        }
                    }
                }

                // Liquidity Sweep markers (arrow + compact SWEEP badge)
                if (overlays.showLiquidity && smc != null) {
                    smc.sweeps.takeLast(5).forEach { sweep ->
                        val x = timeToX(sweep.timestampMs)
                        val y = priceToY(sweep.sweepExtreme)
                        if (x in 4f..(chartW - 4f) && y in topPad..(topPad + chartH)) {
                            val isBullishSweep = sweep.direction == MarketBias.BULLISH
                            val col = if (isBullishSweep) CyanInfo else GoldAccent
                            val tipY = if (isBullishSweep) y + 5f else y - 5f
                            val arrowDir = if (isBullishSweep) 1f else -1f
                            val arrowPath = Path().apply {
                                moveTo(x, tipY)
                                lineTo(x - 6f, tipY + arrowDir * 9f)
                                lineTo(x + 6f, tipY + arrowDir * 9f)
                                close()
                            }
                            drawPath(arrowPath, col)
                            val tag = if (isBullishSweep) "SWP+" else "SWP-"
                            smallPaint.color = col.toArgb()
                            smallPaint.getTextBounds(tag, 0, tag.length, textBounds)
                            val tw = textBounds.width().toFloat()
                            val th = textBounds.height().toFloat()
                            val tx = (x - tw / 2f).coerceIn(4f, (chartW - tw - 6f).coerceAtLeast(4f))
                            val ty = if (isBullishSweep) {
                                (tipY + 11f + th).coerceAtMost(topPad + chartH - 3f)
                            } else {
                                (tipY - 11f).coerceAtLeast(topPad + th + 3f)
                            }
                            if (tryReserveLabel(tx, ty - th, tw, th, padPx = 3f)) {
                                drawContext.canvas.nativeCanvas.drawText(tag, tx, ty, smallPaint)
                            }
                            smallPaint.color = TextSecondary.toArgb()
                        }
                    }
                }

                // Confirmed external structure only
                if (overlays.showStructure && smc != null) {
                    val drawStructureList = { events: List<StructureEvent> ->
                        events.forEach { ev ->
                            val brokenSwing = smc.externalSwings
                                .firstOrNull { it.confirmed && it.index == ev.brokenSwingIndex }
                            val swingTs = brokenSwing?.timestampMs ?: ev.timestampMs
                            val x1 = timeToX(swingTs).coerceIn(0f, chartW)
                            val x2 = timeToX(ev.timestampMs).coerceIn(0f, chartW)
                            if (x2 < 4f && x1 < 4f) return@forEach
                            val y = priceToY(ev.levelPrice)
                            if (y !in topPad..(topPad + chartH)) return@forEach
                            val col = if (ev.direction == MarketBias.BULLISH) ChartStructBull else ChartStructBear
                            val direction = if (ev.direction == MarketBias.BULLISH) "Bullish" else "Bearish"
                            val eventName = when (ev.type) {
                                StructureEventType.BOS -> "BOS"
                                StructureEventType.CHOCH -> "CHoCH"
                                StructureEventType.MSS -> "MSS"
                            }
                            val tag = "External $direction $eventName"

                            drawLine(
                                color = col.copy(alpha = 0.95f),
                                start = Offset(minOf(x1, x2), y),
                                end = Offset(maxOf(x1, x2).coerceAtLeast(minOf(x1, x2) + 18f), y),
                                strokeWidth = 2.2f
                            )

                            labelPaint.color = col.toArgb()
                            labelPaint.getTextBounds(tag, 0, tag.length, textBounds)
                            val tw = textBounds.width().toFloat()
                            val th = textBounds.height().toFloat()
                            val tx = ((x1 + x2) / 2f - tw / 2f).coerceIn(6f, (chartW - tw - 12f).coerceAtLeast(6f))
                            val ty = (y - 7f).coerceAtLeast(topPad + th + 4f)

                            if (tryReserveLabel(tx - 5f, ty - th - 2f, tw + 10f, th + 6f, padPx = 2f)) {
                                drawRoundRect(
                                    color = ObsidianBg.copy(alpha = 0.92f),
                                    topLeft = Offset(tx - 5f, ty - th - 2f),
                                    size = Size(tw + 10f, th + 6f),
                                    cornerRadius = CornerRadius(4f, 4f)
                                )
                                drawRoundRect(
                                    color = col.copy(alpha = 0.75f),
                                    topLeft = Offset(tx - 5f, ty - th - 2f),
                                    size = Size(tw + 10f, th + 6f),
                                    cornerRadius = CornerRadius(4f, 4f),
                                    style = Stroke(width = 1f)
                                )
                                drawContext.canvas.nativeCanvas.drawText(tag, tx, ty, labelPaint)
                            }
                            labelPaint.color = TextSecondary.toArgb()
                        }
                    }

                    val extDistinct = mutableListOf<StructureEvent>()
                    for (ev in smc.structureEvents.filter {
                        it.tier == StructureTier.EXTERNAL &&
                            smc.externalSwings.any { sw -> sw.confirmed && sw.index == it.brokenSwingIndex }
                    }.reversed()) {
                        val y = priceToY(ev.levelPrice)
                        val clash = extDistinct.any { existing ->
                            existing.brokenSwingIndex == ev.brokenSwingIndex ||
                                abs(existing.levelPrice - ev.levelPrice) / ev.levelPrice.coerceAtLeast(1e-9) < 0.0008 ||
                                abs(priceToY(existing.levelPrice) - y) < 24f
                        }
                        if (!clash) extDistinct.add(ev)
                        if (extDistinct.size >= 6) break
                    }
                    drawStructureList(extDistinct)
                }

                // User Saved Drawings
                savedDrawings.forEach { d ->
                    val color = if (d.drawingType == DrawingType.RECTANGLE.name && d.colorHex == 0xFF00E59BL) {
                        ChartDrawBox
                    } else {
                        Color(d.colorHex)
                    }
                    when (d.drawingType) {
                        DrawingType.HORIZONTAL_LINE.name -> {
                            val y = priceToY(d.price1)
                            if (y in topPad..(topPad + chartH)) {
                                drawLine(color, Offset(0f, y), Offset(chartW, y), strokeWidth = 2.2f)
                                labelPaint.color = color.toArgb()
                                drawContext.canvas.nativeCanvas.drawText(
                                    d.label.ifBlank { FormatUtils.formatPrice(d.price1, symbol) },
                                    12f,
                                    (y - 6f).coerceAtLeast(topPad + 16f),
                                    labelPaint
                                )
                                labelPaint.color = TextSecondary.toArgb()
                            }
                        }
                        DrawingType.TRENDLINE.name -> {
                            val p2 = d.price2 ?: return@forEach
                            val t2 = d.time2Ms ?: return@forEach
                            val x1 = timeToX(d.time1Ms)
                            val x2 = timeToX(t2)
                            if ((x1 < 0f && x2 < 0f) || (x1 > chartW && x2 > chartW)) return@forEach
                            val y1 = priceToY(d.price1)
                            val y2 = priceToY(p2)
                            if ((y1 < topPad && y2 < topPad) || (y1 > topPad + chartH && y2 > topPad + chartH)) return@forEach
                            drawLine(color, Offset(x1, y1), Offset(x2, y2), strokeWidth = 2.4f)
                        }
                        DrawingType.RECTANGLE.name -> {
                            val p2 = d.price2 ?: return@forEach
                            val t2 = d.time2Ms ?: return@forEach
                            val x1 = minOf(timeToX(d.time1Ms), timeToX(t2))
                            val x2 = maxOf(timeToX(d.time1Ms), timeToX(t2))
                            if (x2 < 0f || x1 > chartW) return@forEach
                            val rawY1 = minOf(priceToY(d.price1), priceToY(p2))
                            val rawY2 = maxOf(priceToY(d.price1), priceToY(p2))
                            if (rawY2 < topPad || rawY1 > topPad + chartH) return@forEach
                            val cx1 = x1.coerceIn(0f, chartW)
                            val cx2 = x2.coerceIn(0f, chartW)
                            val cy1 = rawY1.coerceIn(topPad, topPad + chartH)
                            val cy2 = rawY2.coerceIn(topPad, topPad + chartH)
                            drawRect(color.copy(alpha = 0.14f), Offset(cx1, cy1), Size((cx2 - cx1).coerceAtLeast(8f), (cy2 - cy1).coerceAtLeast(4f)))
                            drawRect(color, Offset(cx1, cy1), Size((cx2 - cx1).coerceAtLeast(8f), (cy2 - cy1).coerceAtLeast(4f)), style = Stroke(1.6f))
                        }
                        DrawingType.FIBONACCI.name -> {
                            val p2 = d.price2 ?: return@forEach
                            val t2 = d.time2Ms ?: d.time1Ms
                            val x1 = timeToX(d.time1Ms)
                            val x2 = timeToX(t2)
                            val y1 = priceToY(d.price1)
                            val y2 = priceToY(p2)
                            if (maxOf(x1, x2) < 0f && maxOf(y1, y2) < topPad) return@forEach
                            val fibStartX = minOf(x1, x2).coerceIn(0f, (chartW - 48f).coerceAtLeast(0f))
                            if (x1 in -chartW..(chartW * 2f) || x2 in -chartW..(chartW * 2f)) {
                                drawLine(GoldAccent.copy(alpha = 0.55f), Offset(x1, y1), Offset(x2, y2), strokeWidth = 1.4f, pathEffect = dashEffect)
                            }
                            fibLevels.forEach { lvl ->
                                val ratio = if (d.reversed) 1.0 - lvl else lvl
                                val price = p2 - (p2 - d.price1) * ratio
                                val y = priceToY(price)
                                if (y !in topPad..(topPad + chartH)) return@forEach
                                val fibCol = when {
                                    lvl in 0.618..0.786 -> GoldAccent
                                    lvl > 0.5 -> VioletAccent
                                    lvl < 0.5 -> CyanInfo
                                    else -> AmberWarn
                                }
                                drawLine(fibCol.copy(alpha = 0.8f), Offset(fibStartX, y), Offset(chartW, y), strokeWidth = 1.4f, pathEffect = dashEffect)
                                smallPaint.color = fibCol.toArgb()
                                drawContext.canvas.nativeCanvas.drawText(
                                    "${String.format(java.util.Locale.US, "%.1f%%", lvl * 100)} (${FormatUtils.formatPrice(price, symbol)})",
                                    (fibStartX + 4f).coerceAtMost((chartW - 120f).coerceAtLeast(4f)),
                                    (y - 4f).coerceAtLeast(topPad + 16f),
                                    smallPaint
                                )
                            }
                            smallPaint.color = TextSecondary.toArgb()
                        }
                    }
                }

                // Qualifying HTF PD Array Highlight & Zone Label
                signalSnapshot?.htfPdArrayInteraction?.pdArray?.let { htfPd ->
                    val rawX1 = if (htfPd.timestampMs < slice.first().openTimeMs) 0f else timeToX(htfPd.timestampMs)
                    if (rawX1 < chartW) {
                        val x1 = rawX1.coerceAtLeast(0f)
                        val rawYTop = priceToY(htfPd.upper)
                        val rawYBot = priceToY(htfPd.lower)
                        if (rawYBot >= topPad && rawYTop <= topPad + chartH) {
                            val yTop = rawYTop.coerceAtLeast(topPad)
                            val yBot = rawYBot.coerceAtMost(topPad + chartH)
                            val boxH = (yBot - yTop).coerceAtLeast(4f)
                            val isQualifiedZone = when (signalSnapshot.decision) {
                                SignalDecision.BUY -> htfPd.zoneClassification == PdArrayZoneClass.DISCOUNT
                                SignalDecision.SELL -> htfPd.zoneClassification == PdArrayZoneClass.PREMIUM
                                else -> htfPd.zoneClassification == PdArrayZoneClass.DISCOUNT || htfPd.zoneClassification == PdArrayZoneClass.PREMIUM
                            }
                            val htfColor = when {
                                !isQualifiedZone -> AmberWarn
                                htfPd.direction == MarketBias.BULLISH -> BullishGreen
                                else -> BearishRed
                            }
                            drawRect(htfColor.copy(alpha = 0.14f), Offset(x1, yTop), Size((chartW - x1).coerceAtLeast(16f), boxH))
                            drawRect(
                                htfColor.copy(alpha = 0.9f),
                                Offset(x1, yTop),
                                Size((chartW - x1).coerceAtLeast(16f), boxH),
                                style = Stroke(width = 2.0f)
                            )
                            val zoneShort = htfPd.zoneClassification?.label ?: ""
                            val tag = "${htfPd.sourceRole.shortLabel} ${htfPd.timeframe} ${htfPd.type.label}" +
                                if (zoneShort.isNotBlank()) " · $zoneShort" else ""
                            smallPaint.color = htfColor.toArgb()
                            smallPaint.getTextBounds(tag, 0, tag.length, textBounds)
                            val tw = textBounds.width().toFloat()
                            val th = textBounds.height().toFloat()
                            val tx = (x1 + 8f).coerceIn(6f, (chartW - tw - 12f).coerceAtLeast(6f))
                            val ty = if (boxH >= th + 10f) yTop + th + 6f else (yTop - 6f).coerceAtLeast(topPad + th + 4f)
                            if (tryReserveLabel(tx - 4f, ty - th - 2f, tw + 8f, th + 6f, padPx = 2f)) {
                                drawRoundRect(
                                    color = ObsidianBg.copy(alpha = 0.85f),
                                    topLeft = Offset(tx - 4f, ty - th - 2f),
                                    size = Size(tw + 8f, th + 6f),
                                    cornerRadius = CornerRadius(4f, 4f)
                                )
                                drawContext.canvas.nativeCanvas.drawText(tag, tx, ty, smallPaint)
                            }
                            smallPaint.color = TextSecondary.toArgb()
                        }
                    }
                }

                // CETF CHoCH / MSS Confirmation Candle Highlight
                val confirmTs = signalSnapshot?.confirmationEventTimestampMs
                val confirmEvType = signalSnapshot?.confirmationEventType
                if (isCetfView && confirmTs != null && confirmEvType != null) {
                    val confirmAbsIdx = candles.indexOfFirst { c ->
                        confirmTs in c.openTimeMs..c.closeTimeMs || abs(c.openTimeMs - confirmTs) < candleStepMs
                    }
                    if (confirmAbsIdx in startIdx until endIdx) {
                        val c = candles[confirmAbsIdx]
                        val cx = absIdxToX(confirmAbsIdx)
                        val cyTop = priceToY(c.high).coerceIn(topPad, topPad + chartH)
                        val cyBot = priceToY(c.low).coerceIn(topPad, topPad + chartH)
                        val markCol = when {
                            !signalSnapshot.isApprovedSignal -> AmberWarn
                            signalSnapshot.decision == SignalDecision.BUY -> BullishGreen
                            else -> BearishRed
                        }
                        val boxW = (candleStep * 0.92f).coerceAtLeast(10f)
                        drawRect(
                            markCol.copy(alpha = 0.16f),
                            Offset(cx - boxW / 2f, (cyTop - 4f).coerceAtLeast(topPad)),
                            Size(boxW, (cyBot - cyTop + 8f).coerceAtLeast(12f))
                        )
                        drawRect(
                            markCol.copy(alpha = 0.9f),
                            Offset(cx - boxW / 2f, (cyTop - 4f).coerceAtLeast(topPad)),
                            Size(boxW, (cyBot - cyTop + 8f).coerceAtLeast(12f)),
                            style = Stroke(width = 1.6f)
                        )
                        val tag = if (signalSnapshot.isApprovedSignal) {
                            "CETF ${confirmEvType.label} ✓"
                        } else {
                            "CETF ${confirmEvType.label}"
                        }
                        smallPaint.color = markCol.toArgb()
                        smallPaint.getTextBounds(tag, 0, tag.length, textBounds)
                        val tw = textBounds.width().toFloat()
                        val th = textBounds.height().toFloat()
                        val tx = (cx - tw / 2f).coerceIn(6f, (chartW - tw - 10f).coerceAtLeast(6f))
                        val ty = if (signalSnapshot.decision == SignalDecision.SELL) {
                            (cyTop - 10f).coerceAtLeast(topPad + th + 4f)
                        } else {
                            (cyBot + th + 12f).coerceAtMost(topPad + chartH - 4f)
                        }
                        if (tryReserveLabel(tx - 4f, ty - th - 2f, tw + 8f, th + 6f, padPx = 2f)) {
                            drawRoundRect(
                                color = ObsidianBg.copy(alpha = 0.9f),
                                topLeft = Offset(tx - 4f, ty - th - 2f),
                                size = Size(tw + 8f, th + 6f),
                                cornerRadius = CornerRadius(4f, 4f)
                            )
                            drawContext.canvas.nativeCanvas.drawText(tag, tx, ty, smallPaint)
                        }
                        smallPaint.color = TextSecondary.toArgb()
                    }
                }

                // Active Signal Levels (Entry Zone + Mid, SL, TP1, TP2) + Shaded R:R Zone
                activeTradePlan?.let { plan ->
                    val yEntry = priceToY(plan.entryMid).coerceIn(topPad, topPad + chartH)
                    val yEntryLow = priceToY(plan.entryZoneLow).coerceIn(topPad, topPad + chartH)
                    val yEntryHigh = priceToY(plan.entryZoneHigh).coerceIn(topPad, topPad + chartH)
                    val ezTop = minOf(yEntryLow, yEntryHigh)
                    val ezH = abs(yEntryLow - yEntryHigh)
                    if (ezH >= 2f) {
                        drawRect(GoldAccent.copy(alpha = 0.10f), Offset(0f, ezTop), Size(chartW, ezH))
                    }
                    val ySl = priceToY(plan.stopLoss).coerceIn(topPad, topPad + chartH)
                    val yTp2 = priceToY(plan.takeProfit2).coerceIn(topPad, topPad + chartH)
                    val riskTop = minOf(yEntry, ySl)
                    val riskH = maxOf(yEntry, ySl) - riskTop
                    if (riskH > 2f) {
                        drawRect(ChartSignalSl.copy(alpha = 0.08f), Offset(0f, riskTop), Size(chartW, riskH))
                    }
                    val rewardTop = minOf(yEntry, yTp2)
                    val rewardH = maxOf(yEntry, yTp2) - rewardTop
                    if (rewardH > 2f) {
                        drawRect(ChartSignalTp2.copy(alpha = 0.07f), Offset(0f, rewardTop), Size(chartW, rewardH))
                    }

                    val sidePrefix = if (plan.direction == MarketBias.BULLISH) "BUY" else "SELL"
                    val signalLevels = listOf(
                        Triple("$sidePrefix ENTRY", plan.entryMid, GoldAccent to GoldAccent.toArgb()),
                        Triple("SL", plan.stopLoss, ChartSignalSl to ChartSignalSl.toArgb()),
                        Triple("TP1", plan.takeProfit1, CyanInfo to CyanInfo.toArgb()),
                        Triple("TP2", plan.takeProfit2, ChartSignalTp2 to ChartSignalTp2.toArgb())
                    )
                    val pillBgPaint = Paint().apply {
                        color = android.graphics.Color.parseColor("#CC0B1118")
                        isAntiAlias = true
                    }
                    signalLevels.forEachIndexed { idx, (tag, px, colors) ->
                        val y = priceToY(px)
                        val formatted = "$tag ${FormatUtils.formatPrice(px, symbol)}"
                        labelPaint.color = colors.second
                        labelPaint.getTextBounds(formatted, 0, formatted.length, textBounds)
                        val pillW = textBounds.width() + 16f
                        val pillH = 26f
                        if (y in topPad..(topPad + chartH)) {
                            drawLine(
                                colors.first.copy(alpha = 0.92f),
                                Offset(0f, y),
                                Offset(chartW, y),
                                strokeWidth = 2f,
                                pathEffect = dashEffect
                            )
                            val pillTop = (y - pillH - 2f).coerceIn(topPad, (topPad + chartH - pillH).coerceAtLeast(topPad))
                            drawContext.canvas.nativeCanvas.drawRoundRect(8f, pillTop, 8f + pillW, pillTop + pillH, 6f, 6f, pillBgPaint)
                            drawContext.canvas.nativeCanvas.drawText(formatted, 16f, pillTop + 19f, labelPaint)
                        } else {
                            val arrowTag = if (y < topPad) "▲ $formatted" else "▼ $formatted"
                            labelPaint.getTextBounds(arrowTag, 0, arrowTag.length, textBounds)
                            val edgeW = textBounds.width() + 16f
                            val edgeTop = if (y < topPad) topPad + 4f + idx * 28f else topPad + chartH - pillH - 4f - idx * 28f
                            if (edgeTop in topPad..(topPad + chartH - pillH)) {
                                drawContext.canvas.nativeCanvas.drawRoundRect(8f, edgeTop, 8f + edgeW, edgeTop + pillH, 6f, 6f, pillBgPaint)
                                drawContext.canvas.nativeCanvas.drawText(arrowTag, 16f, edgeTop + 19f, labelPaint)
                            }
                        }
                    }
                    labelPaint.color = TextSecondary.toArgb()
                }
            }

            // Volume histogram
            if (overlays.showVolume) {
                val maxVol = slice.maxOf { it.volume }.coerceAtLeast(1e-9)
                val volBase = size.height - bottomPad
                slice.forEachIndexed { i, c ->
                    val x = (i + 0.5f) * candleStep
                    val vh = ((c.volume / maxVol) * volHeight * 0.85f).toFloat()
                    val col = if (c.bullish) BullishGreen.copy(alpha = 0.25f) else BearishRed.copy(alpha = 0.25f)
                    drawRect(col, Offset(x - bodyWidth / 2f, volBase - vh), Size(bodyWidth, vh))
                }
            }

            // Live Bid line
            bidPrice?.let { b ->
                val by = priceToY(b)
                if (by in topPad..(topPad + chartH) && abs(b - slice.last().close) > 1e-8) {
                    drawLine(CyanInfo.copy(alpha = 0.55f), Offset(0f, by), Offset(chartW, by), strokeWidth = 1f, pathEffect = dashEffect)
                }
            }

            // Live last price line + axis pill
            val lastPrice = slice.last().close
            val lastY = priceToY(lastPrice).coerceIn(topPad, topPad + chartH)
            val liveCol = if (slice.last().bullish) BullishGreen else BearishRed
            drawLine(liveCol.copy(alpha = 0.8f), Offset(0f, lastY), Offset(chartW, lastY), strokeWidth = 1.4f, pathEffect = dashEffect)
            drawRect(liveCol, Offset(chartW + 2f, lastY - 15f), Size(rightAxisW - 6f, 30f))
            labelPaint.color = android.graphics.Color.parseColor("#022016")
            drawContext.canvas.nativeCanvas.drawText(FormatUtils.formatPrice(lastPrice, symbol), chartW + 8f, lastY + 7f, labelPaint)

            // Bottom time axis labels
            val axisY = size.height - 6f
            drawLine(ObsidianBorderSubtle, Offset(0f, size.height - bottomPad), Offset(chartW, size.height - bottomPad), strokeWidth = 1f)
            labelPaint.color = TextSecondary.toArgb()
            val timeSlots = 4
            for (slot in 0..timeSlots) {
                val localIdx = ((slice.lastIndex * slot) / timeSlots).coerceIn(0, slice.lastIndex)
                val ts = slice[localIdx].openTimeMs
                val x = ((localIdx + 0.5f) * candleStep).coerceIn(6f, (chartW - 68f).coerceAtLeast(6f))
                val txt = if (isDailyOrHigher) TimeUtils.formatShortDate(ts, tzId) else TimeUtils.formatTimeOnly(ts, tzId)
                drawContext.canvas.nativeCanvas.drawText(txt, x, axisY, labelPaint)
            }

            // Pending 2-point drawing anchor
            pendingAnchor?.let { (p, t) ->
                drawCircle(GoldAccent, radius = 8f, center = Offset(timeToX(t).coerceIn(0f, chartW), priceToY(p)))
            }

            // Crosshair with price pill
            crosshairIndex?.takeIf { it in startIdx until endIdx }?.let { absIdx ->
                val x = absIdxToX(absIdx)
                val p = candles[absIdx].close
                val y = priceToY(p)
                drawLine(Color.White.copy(alpha = 0.45f), Offset(x, topPad), Offset(x, size.height - bottomPad), strokeWidth = 1f, pathEffect = dashEffect)
                drawLine(Color.White.copy(alpha = 0.45f), Offset(0f, y), Offset(chartW, y), strokeWidth = 1f, pathEffect = dashEffect)
                drawRect(Color(0xFF1E293B), Offset(chartW + 2f, y - 14f), Size(rightAxisW - 6f, 28f))
                labelPaint.color = android.graphics.Color.WHITE
                drawContext.canvas.nativeCanvas.drawText(FormatUtils.formatPrice(p, symbol), chartW + 8f, y + 7f, labelPaint)
            }
        }
    }
}
