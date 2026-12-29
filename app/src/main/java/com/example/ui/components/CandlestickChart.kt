package com.example.ui.components

import android.graphics.Paint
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import com.example.core.FormatUtils
import com.example.core.TimeUtils
import com.example.data.local.ChartOverlaySettings
import com.example.data.model.AiChartAnnotation
import com.example.data.model.Candle
import com.example.data.model.DrawingType
import com.example.data.model.MarketBias
import com.example.data.model.MitigationStatus
import com.example.data.model.SavedDrawing
import com.example.data.model.SessionLevelSet
import com.example.data.model.SmcAnalysisResult
import com.example.data.model.StructureEvent
import com.example.data.model.StructureEventType
import com.example.data.model.StructureTier
import com.example.data.model.SwingPoint
import com.example.data.model.SwingType
import com.example.data.model.TradePlan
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
import com.example.ui.theme.VioletAi

/**
 * Interactive native Compose Canvas Candlestick Chart supporting:
 * - Pinch zoom & horizontal pan
 * - Tap crosshair readout
 * - Volume histogram
 * - Deterministic SMC/ICT overlays (BOS/CHOCH/MSS, FVGs with mitigation, Order Blocks, Equal Highs/Lows, P/D equilibrium, Session levels)
 * - Persistent user drawings (Horizontal Line, Trendline, Rectangle, Fibonacci retracement with 0..100% + golden zone)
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
    tzId: String = TimeUtils.DEFAULT_TIMEZONE_ID,
    isDailyOrHigher: Boolean = false,
    bidPrice: Double? = null,
    magnetSnap: Boolean = false,
    resetSignal: Int = 0,
    defaultVisibleCount: Float = 72f,
    timeframeCode: String = "",
    aiAnnotations: List<AiChartAnnotation> = emptyList(),
    onAnnotationTapped: ((AiChartAnnotation) -> Unit)? = null
) {
    LaunchedEffect(symbol, timeframeCode) {
        onCrosshairCandle(null)
    }
    var visibleCount by remember(symbol, timeframeCode, resetSignal, defaultVisibleCount, candles.isNotEmpty()) {
        mutableFloatStateOf(defaultVisibleCount)
    }
    var scrollOffset by remember(symbol, timeframeCode, resetSignal) { mutableFloatStateOf(0f) }
    var crosshairIndex by remember(symbol, timeframeCode, resetSignal) { mutableStateOf<Int?>(null) }
    var pendingAnchor by remember(symbol, timeframeCode, candles.firstOrNull()?.openTimeMs, activeDrawingTool) {
        mutableStateOf<Pair<Double, Long>?>(null)
    }
    val indexByTime = remember(candles) {
        candles.mapIndexed { idx, c -> c.openTimeMs to idx }.toMap()
    }
    val candleStepMs = remember(candles) {
        if (candles.size < 2) 3_600_000L
        else candles.zipWithNext { a, b -> b.openTimeMs - a.openTimeMs }
            .filter { it > 0L }
            .minOrNull() ?: 3_600_000L
    }

    val fibLevels = listOf(0.0, 0.236, 0.382, 0.5, 0.618, 0.705, 0.786, 1.0)

    Box(
        modifier = modifier
            .background(ObsidianBg)
            .pointerInput(candles, activeDrawingTool) {
                detectTransformGestures { _, pan, zoom, _ ->
                    if (zoom != 1f) {
                        visibleCount = (visibleCount / zoom).coerceIn(22f, candles.size.toFloat().coerceAtLeast(22f))
                    }
                    if (pan.x != 0f && candles.isNotEmpty()) {
                        val chartW = (size.width - 140f).coerceAtLeast(100f)
                        val pxPerCandle = chartW / visibleCount
                        val maxScroll = (candles.size - visibleCount).coerceAtLeast(0f)
                        scrollOffset = (scrollOffset + pan.x / pxPerCandle).coerceIn(0f, maxScroll)
                    }
                }
            }
            .pointerInput(candles, activeDrawingTool, visibleCount, scrollOffset, magnetSnap, aiAnnotations, overlays) {
                detectTapGestures { offset ->
                    if (candles.isEmpty()) return@detectTapGestures
                    val rightAxisW = 140f
                    val chartW = (size.width - rightAxisW).coerceAtLeast(100f)
                    val topPad = 24f
                    val volReserve = if (overlays.showVolume) size.height * 0.14f else 0f
                    val chartH = (size.height - topPad - volReserve - 28f).coerceAtLeast(80f)

                    val vis = visibleCount.toInt().coerceIn(1, candles.size)
                    val endIdx = (candles.size - scrollOffset.toInt()).coerceIn(vis, candles.size)
                    val startIdx = (endIdx - vis).coerceAtLeast(0)
                    val slice = candles.subList(startIdx, endIdx)
                    val minP = slice.minOf { it.low }
                    val maxP = slice.maxOf { it.high }
                    val pad = ((maxP - minP) * 0.08).coerceAtLeast(maxP * 0.0005)
                    val lo = minP - pad
                    val hi = maxP + pad
                    val span = (hi - lo).coerceAtLeast(1e-9)

                    val localIdx = ((offset.x / chartW) * slice.size).toInt().coerceIn(0, slice.lastIndex)
                    val absIdx = startIdx + localIdx
                    val candle = candles[absIdx]
                    val rawTappedPrice = hi - ((offset.y - topPad) / chartH).coerceIn(0f, 1f) * (hi - lo)
                    val tappedPrice = if (magnetSnap && activeDrawingTool != null) {
                        listOf(candle.high, candle.low, candle.open, candle.close)
                            .minByOrNull { kotlin.math.abs(it - rawTappedPrice) } ?: rawTappedPrice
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
                        val visibleAi = filterAiAnnotations(aiAnnotations, overlays)
                        if (onAnnotationTapped != null && visibleAi.isNotEmpty()) {
                            val tapPriceToY: (Double) -> Float = { p -> topPad + ((hi - p) / span * chartH).toFloat() }
                            val tapTimeToX: (Long) -> Float = { ts ->
                                val exactIdx = indexByTime[ts] ?: candles.indexOfFirst { it.openTimeMs >= ts }
                                val fIdx = when {
                                    exactIdx >= 0 -> exactIdx.toFloat()
                                    ts < candles.first().openTimeMs -> (ts - candles.first().openTimeMs).toFloat() / candleStepMs.toFloat()
                                    else -> candles.lastIndex + (ts - candles.last().openTimeMs).toFloat() / candleStepMs.toFloat()
                                }
                                ((fIdx - startIdx) + 0.5f) * (chartW / slice.size)
                            }
                            val hit = findTappedAiAnnotation(
                                tapX = offset.x,
                                tapY = offset.y,
                                annotations = visibleAi,
                                chartW = chartW,
                                topPad = topPad,
                                chartH = chartH,
                                priceToY = tapPriceToY,
                                timeToX = tapTimeToX
                            )
                            if (hit != null) {
                                onAnnotationTapped(hit)
                                return@detectTapGestures
                            }
                        }
                        crosshairIndex = if (crosshairIndex == absIdx) null else absIdx
                        onCrosshairCandle(crosshairIndex?.let { candles.getOrNull(it) })
                    }
                }
            }
            .pointerInput(candles, activeDrawingTool) {
                if (activeDrawingTool == null) {
                    detectHorizontalDragGestures { _, dragAmount ->
                        if (candles.isNotEmpty()) {
                            val chartW = (size.width - 140f).coerceAtLeast(100f)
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

            val rightAxisW = 140f
            val chartW = (size.width - rightAxisW).coerceAtLeast(100f)
            val topPad = 24f
            val bottomPad = 28f
            val volHeight = if (overlays.showVolume) size.height * 0.14f else 0f
            val chartH = (size.height - topPad - bottomPad - volHeight).coerceAtLeast(80f)

            val vis = visibleCount.toInt().coerceIn(1, candles.size)
            val endIdx = (candles.size - scrollOffset.toInt()).coerceIn(vis, candles.size)
            val startIdx = (endIdx - vis).coerceAtLeast(0)
            val slice = candles.subList(startIdx, endIdx)

            val minRaw = slice.minOf { it.low }
            val maxRaw = slice.maxOf { it.high }
            val pad = ((maxRaw - minRaw) * 0.08).coerceAtLeast(maxRaw * 0.0005)
            val lo = minRaw - pad
            val hi = maxRaw + pad
            val span = (hi - lo).coerceAtLeast(1e-9)

            fun priceToY(p: Double): Float = topPad + ((hi - p) / span * chartH).toFloat()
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
            fun zoneStartX(ts: Long, fallbackIdx: Int): Float {
                return timeToX(ts)
            }

            val candleStep = chartW / slice.size
            val bodyWidth = (candleStep * 0.64f).coerceIn(2f, 20f)
            val dashEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f)
            val labelPaint = Paint().apply {
                color = android.graphics.Color.parseColor("#94A3B8")
                textSize = if (size.height < 420f) 20f else 24f
                isAntiAlias = true
                typeface = android.graphics.Typeface.MONOSPACE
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
                    y + 8f,
                    labelPaint
                )
            }

            // Clip all SMC overlays, candles, drawings, and signal overlays strictly inside the chart plot area
            clipRect(left = 0f, top = topPad, right = chartW, bottom = topPad + chartH) {
                // Premium / Discount Overlay
                if (overlays.showPremiumDiscount && smc?.premiumDiscount != null) {
                    val pd = smc.premiumDiscount
                    val rawHighY = priceToY(pd.swingHigh)
                    val rawLowY = priceToY(pd.swingLow)
                    val eqY = priceToY(pd.equilibrium)
                    val highY = rawHighY.coerceIn(topPad, topPad + chartH)
                    val lowY = rawLowY.coerceIn(topPad, topPad + chartH)
                    val eqClamped = eqY.coerceIn(topPad, topPad + chartH)
                    if (eqClamped > highY) {
                        drawRect(VioletAi.copy(alpha = 0.045f), Offset(0f, highY), Size(chartW, eqClamped - highY))
                    }
                    if (lowY > eqClamped) {
                        drawRect(CyanInfo.copy(alpha = 0.045f), Offset(0f, eqClamped), Size(chartW, lowY - eqClamped))
                    }
                    if (rawHighY in topPad..(topPad + chartH)) {
                        drawLine(VioletAi.copy(alpha = 0.35f), Offset(0f, rawHighY), Offset(chartW, rawHighY), strokeWidth = 1f, pathEffect = dashEffect)
                    }
                    if (rawLowY in topPad..(topPad + chartH)) {
                        drawLine(CyanInfo.copy(alpha = 0.35f), Offset(0f, rawLowY), Offset(chartW, rawLowY), strokeWidth = 1f, pathEffect = dashEffect)
                    }
                    if (eqY in topPad..(topPad + chartH)) {
                        drawLine(AmberWarn.copy(alpha = 0.6f), Offset(0f, eqY), Offset(chartW, eqY), strokeWidth = 1.5f, pathEffect = dashEffect)
                        labelPaint.color = AmberWarn.toArgb()
                        drawContext.canvas.nativeCanvas.drawText("EQ 50%", 10f, (eqY - 6f).coerceAtLeast(topPad + 16f), labelPaint)
                        labelPaint.color = TextSecondary.toArgb()
                    }
                }

                // Helper to draw clean clipped rectangular SMC POIs (FVG, OB, RB, BB)
                fun drawZoneBox(
                    ts: Long,
                    fallbackIdx: Int,
                    upper: Double,
                    lower: Double,
                    color: Color,
                    fillAlpha: Float,
                    strokeWidth: Float,
                    dashed: Boolean,
                    labelText: String,
                    midlinePrice: Double? = null
                ) {
                    val rawX1 = zoneStartX(ts, fallbackIdx)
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
                        color.copy(alpha = 0.65f),
                        Offset(x1, yTop),
                        Size(boxW, boxH),
                        style = Stroke(width = strokeWidth, pathEffect = if (dashed) dashEffect else null)
                    )
                    if (midlinePrice != null && boxH >= 10f) {
                        val ceY = priceToY(midlinePrice).coerceIn(yTop, yBot)
                        drawLine(color.copy(alpha = 0.7f), Offset(x1, ceY), Offset(x1 + boxW, ceY), strokeWidth = 1f, pathEffect = dashEffect)
                    }
                    labelPaint.color = color.toArgb()
                    val textY = if (boxH >= 24f) yTop + 20f else (yTop - 5f).coerceAtLeast(topPad + 18f)
                    val textX = (x1 + 6f).coerceAtMost(chartW - 90f)
                    drawContext.canvas.nativeCanvas.drawText(labelText, textX, textY, labelPaint)
                    labelPaint.color = TextSecondary.toArgb()
                }

                // Fair Value Gaps (FVG / Inversion IFVG) + 50% Consequent Encroachment midline
                if (overlays.showFvg && smc != null) {
                    smc.fvgs
                        .filter { it.mitigation != MitigationStatus.MITIGATED }
                        .takeLast(6)
                        .forEach { fvg ->
                            val c = if (fvg.direction == MarketBias.BULLISH) ChartFvgBull else ChartFvgBear
                            val alpha = if (fvg.isInversion) 0.16f else if (fvg.mitigation == MitigationStatus.PARTIAL) 0.12f else 0.22f
                            val tagPrefix = if (fvg.isInversion) "IFVG" else "FVG"
                            drawZoneBox(
                                ts = fvg.timestampMs,
                                fallbackIdx = fvg.formationIndex,
                                upper = fvg.upper,
                                lower = fvg.lower,
                                color = c,
                                fillAlpha = alpha,
                                strokeWidth = if (fvg.isInversion) 1.4f else 1f,
                                dashed = fvg.isInversion,
                                labelText = "$tagPrefix (${fvg.mitigation.label})",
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
                            val c = if (ob.direction == MarketBias.BULLISH) CyanInfo else VioletAi
                            drawZoneBox(
                                ts = ob.timestampMs,
                                fallbackIdx = ob.originIndex,
                                upper = ob.upper,
                                lower = ob.lower,
                                color = c,
                                fillAlpha = 0.18f,
                                strokeWidth = 1.2f,
                                dashed = false,
                                labelText = "OB (${ob.direction.label})"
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
                            drawZoneBox(
                                ts = rb.timestampMs,
                                fallbackIdx = rb.originIndex,
                                upper = rb.upper,
                                lower = rb.lower,
                                color = c,
                                fillAlpha = 0.15f,
                                strokeWidth = 1.1f,
                                dashed = false,
                                labelText = "RB (${rb.direction.label})"
                            )
                        }
                }

                // Breaker Blocks (BB)
                if (overlays.showBreakerBlocks && smc != null) {
                    smc.breakerBlocks
                        .filter { it.mitigation != MitigationStatus.MITIGATED }
                        .takeLast(3)
                        .forEach { bb ->
                            drawZoneBox(
                                ts = bb.timestampMs,
                                fallbackIdx = bb.originIndex,
                                upper = bb.upper,
                                lower = bb.lower,
                                color = GoldAccent,
                                fillAlpha = 0.18f,
                                strokeWidth = 1.2f,
                                dashed = true,
                                labelText = "BB (${bb.direction.label})"
                            )
                        }
                }

                // Swing Structure Labels (HH, HL, LH, LL) and/or Raw Swing High/Low markers
                if ((overlays.showStructure || overlays.showSwings) && smc != null) {
                    val allSwings = smc.externalSwings.filter { it.confirmed }
                    allSwings.forEach { sw ->
                        val x = zoneStartX(sw.timestampMs, sw.index)
                        val y = priceToY(sw.price)
                        if (x in 0f..chartW && y in topPad..(topPad + chartH)) {
                            val lbl = if (overlays.showStructure) {
                                sw.label?.short ?: if (sw.type == SwingType.HIGH) "H" else "L"
                            } else {
                                if (sw.type == SwingType.HIGH) "H ${FormatUtils.formatPrice(sw.price, symbol)}"
                                else "L ${FormatUtils.formatPrice(sw.price, symbol)}"
                            }
                            val col = if (sw.type == SwingType.HIGH) BullishGreen else BearishRed
                            drawCircle(col, radius = if (overlays.showSwings) 5f else 4f, center = Offset(x, y))
                            labelPaint.color = col.toArgb()
                            val textY = if (sw.type == SwingType.HIGH) {
                                (y - 10f).coerceAtLeast(topPad + 18f)
                            } else {
                                (y + 22f).coerceAtMost(topPad + chartH - 4f)
                            }
                            val textX = (x - 12f).coerceIn(4f, (chartW - 56f).coerceAtLeast(4f))
                            drawContext.canvas.nativeCanvas.drawText(lbl, textX, textY, labelPaint)
                            if (overlays.showSwings && overlays.showStructure) {
                                val priceY = if (sw.type == SwingType.HIGH) {
                                    (textY - 18f).coerceAtLeast(topPad + 16f)
                                } else {
                                    (textY + 18f).coerceAtMost(topPad + chartH - 2f)
                                }
                                drawContext.canvas.nativeCanvas.drawText(
                                    FormatUtils.formatPrice(sw.price, symbol),
                                    textX,
                                    priceY,
                                    labelPaint
                                )
                            }
                            labelPaint.color = TextSecondary.toArgb()
                        }
                    }
                }

                // Liquidity Pools (EQH/EQL + structural swings; skip session tags when Session Levels layer draws them)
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

                    (eqPools.take(4) + swingFallback + sessionInLiq.take(4))
                        .distinctBy { it.id }
                        .forEach { lvl ->
                            val y = priceToY(lvl.price)
                            if (y !in topPad..(topPad + chartH)) return@forEach
                            val color = if (lvl.side.name == "BUY_SIDE") GoldAccent else CyanInfo
                            drawLine(color.copy(alpha = if (lvl.swept) 0.3f else 0.75f), Offset(0f, y), Offset(chartW, y), strokeWidth = 1.3f, pathEffect = dashEffect)
                            labelPaint.color = if (lvl.side.name == "BUY_SIDE") android.graphics.Color.parseColor("#F2C94C") else android.graphics.Color.parseColor("#38BDF8")
                            drawContext.canvas.nativeCanvas.drawText(
                                if (lvl.swept) "${lvl.label} (swept)" else lvl.label,
                                8f,
                                (y - 5f).coerceAtLeast(topPad + 16f),
                                labelPaint
                            )
                            labelPaint.color = android.graphics.Color.parseColor("#94A3B8")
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
                        drawLine(col.copy(alpha = 0.55f), Offset(0f, y), Offset(chartW, y), strokeWidth = 1.1f, pathEffect = dashEffect)
                        labelPaint.color = col.toArgb()
                        drawContext.canvas.nativeCanvas.drawText(
                            tag,
                            (chartW - 92f).coerceAtLeast(8f),
                            (y - 4f).coerceAtLeast(topPad + 16f),
                            labelPaint
                        )
                        labelPaint.color = android.graphics.Color.parseColor("#94A3B8")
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

                // Structure Events (BOS / CHOCH / MSS) — distinct blue/orange palette
                if (overlays.showStructure && smc != null) {
                    val candidateEvents = smc.structureEvents
                        .filter { it.tier == StructureTier.EXTERNAL }
                        .reversed()
                    val distinctEvents = mutableListOf<StructureEvent>()
                    for (ev in candidateEvents) {
                        val y = priceToY(ev.levelPrice)
                        val alreadyHasCloseEvent = distinctEvents.any { existing ->
                            existing.brokenSwingIndex == ev.brokenSwingIndex ||
                                kotlin.math.abs(existing.levelPrice - ev.levelPrice) / ev.levelPrice < 0.0008 ||
                                kotlin.math.abs(priceToY(existing.levelPrice) - y) < 22f
                        }
                        if (!alreadyHasCloseEvent) {
                            distinctEvents.add(ev)
                        }
                        if (distinctEvents.size >= 5) break
                    }

                    val textBounds = android.graphics.Rect()
                    distinctEvents.forEach { ev ->
                        val brokenSwing = (smc.externalSwings + smc.internalSwings).firstOrNull { it.index == ev.brokenSwingIndex }
                        val swingTs = brokenSwing?.timestampMs ?: ev.timestampMs
                        val rawX1 = timeToX(swingTs)
                        val rawX2 = timeToX(ev.timestampMs)
                        val x1 = rawX1.coerceAtMost(chartW)
                        val x2 = rawX2.coerceAtMost(chartW + 200f)
                        val y = priceToY(ev.levelPrice)
                        if (y !in topPad..(topPad + chartH)) return@forEach
                        val col = if (ev.direction == MarketBias.BULLISH) ChartStructBull else ChartStructBear
                        val tag = if (ev.type == StructureEventType.MSS) "MSS" else ev.type.label

                        drawLine(col, Offset(x1.coerceAtLeast(0f), y), Offset(x2.coerceAtMost(chartW), y), strokeWidth = 2.2f)
                        labelPaint.color = col.toArgb()
                        labelPaint.getTextBounds(tag, 0, tag.length, textBounds)
                        val tw = textBounds.width().toFloat()
                        val th = textBounds.height().toFloat()
                        val tx = ((x1 + x2) / 2f - tw / 2f).coerceIn(8f, (chartW - tw - 16f).coerceAtLeast(8f))
                        val ty = (y - 8f).coerceAtLeast(topPad + th + 4f)

                        drawRoundRect(
                            color = ObsidianBg,
                            topLeft = Offset(tx - 6f, ty - th - 3f),
                            size = Size(tw + 12f, th + 8f),
                            cornerRadius = androidx.compose.ui.geometry.CornerRadius(4f, 4f)
                        )
                        drawRoundRect(
                            color = col.copy(alpha = 0.7f),
                            topLeft = Offset(tx - 6f, ty - th - 3f),
                            size = Size(tw + 12f, th + 8f),
                            cornerRadius = androidx.compose.ui.geometry.CornerRadius(4f, 4f),
                            style = Stroke(width = 1f)
                        )
                        drawContext.canvas.nativeCanvas.drawText(
                            tag,
                            tx,
                            ty,
                            labelPaint
                        )
                        labelPaint.color = TextSecondary.toArgb()
                    }
                }

                // Grounded AI-generated 3-TF SMC Annotations (DTF / ETF / CETF)
                val visibleAiAnnotations = filterAiAnnotations(aiAnnotations, overlays)
                if (visibleAiAnnotations.isNotEmpty()) {
                    drawAiAnnotationsOverlay(
                        symbol = symbol,
                        annotations = visibleAiAnnotations,
                        chartW = chartW,
                        topPad = topPad,
                        chartH = chartH,
                        priceToY = ::priceToY,
                        timeToX = ::timeToX,
                        dashEffect = dashEffect,
                        labelPaint = labelPaint
                    )
                }

                // User Saved Drawings (always visually distinct from candle green/red)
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
                            if (maxOf(x1, x2) < 0f && minOf(x1, x2) < 0f && maxOf(y1, y2) < topPad) return@forEach
                            val fibStartX = minOf(x1, x2).coerceIn(0f, (chartW - 48f).coerceAtLeast(0f))
                            // Diagonal anchor leg showing swing origin -> impulse end
                            if (x1 in -chartW..(chartW * 2f) || x2 in -chartW..(chartW * 2f)) {
                                drawLine(GoldAccent.copy(alpha = 0.55f), Offset(x1, y1), Offset(x2, y2), strokeWidth = 1.4f, pathEffect = dashEffect)
                            }
                            fibLevels.forEach { lvl ->
                                val ratio = if (d.reversed) 1.0 - lvl else lvl
                                // Anchor 0.0% at impulse end (p2) and 100.0% at origin (price1)
                                val price = p2 - (p2 - d.price1) * ratio
                                val y = priceToY(price)
                                if (y !in topPad..(topPad + chartH)) return@forEach
                                val fibCol = when {
                                    lvl in 0.618..0.786 -> GoldAccent
                                    lvl > 0.5 -> VioletAi
                                    lvl < 0.5 -> CyanInfo
                                    else -> AmberWarn
                                }
                                drawLine(fibCol.copy(alpha = 0.8f), Offset(fibStartX, y), Offset(chartW, y), strokeWidth = 1.4f, pathEffect = dashEffect)
                                labelPaint.color = fibCol.toArgb()
                                drawContext.canvas.nativeCanvas.drawText(
                                    "${String.format(java.util.Locale.US, "%.1f%%", lvl * 100)} (${FormatUtils.formatPrice(price, symbol)})",
                                    (fibStartX + 4f).coerceAtMost(chartW - 120f),
                                    (y - 4f).coerceAtLeast(topPad + 16f),
                                    labelPaint
                                )
                            }
                            labelPaint.color = TextSecondary.toArgb()
                        }
                    }
                }

                // Active Signal Levels (Entry, SL, TP1, TP2) + Shaded R:R Zone
                activeTradePlan?.let { plan ->
                    val yEntry = priceToY(plan.entryMid).coerceIn(topPad, topPad + chartH)
                    val ySl = priceToY(plan.stopLoss).coerceIn(topPad, topPad + chartH)
                    val yTp2 = priceToY(plan.takeProfit2).coerceIn(topPad, topPad + chartH)
                    val riskTop = minOf(yEntry, ySl)
                    val riskH = (maxOf(yEntry, ySl) - riskTop)
                    if (riskH > 2f) {
                        drawRect(ChartSignalSl.copy(alpha = 0.08f), Offset(0f, riskTop), Size(chartW, riskH))
                    }
                    val rewardTop = minOf(yEntry, yTp2)
                    val rewardH = (maxOf(yEntry, yTp2) - rewardTop)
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
                    val textBounds = android.graphics.Rect()
                    signalLevels.forEachIndexed { idx, (tag, px, colors) ->
                        val y = priceToY(px)
                        val formatted = "$tag ${FormatUtils.formatPrice(px, symbol)}"
                        labelPaint.color = colors.second
                        labelPaint.getTextBounds(formatted, 0, formatted.length, textBounds)
                        val pillW = textBounds.width() + 18f
                        val pillH = 28f
                        if (y in topPad..(topPad + chartH)) {
                            drawLine(
                                colors.first.copy(alpha = 0.92f),
                                Offset(0f, y),
                                Offset(chartW, y),
                                strokeWidth = 2.2f,
                                pathEffect = dashEffect
                            )
                            val pillTop = (y - pillH - 2f).coerceIn(topPad, (topPad + chartH - pillH).coerceAtLeast(topPad))
                            drawContext.canvas.nativeCanvas.drawRoundRect(
                                8f,
                                pillTop,
                                8f + pillW,
                                pillTop + pillH,
                                8f,
                                8f,
                                pillBgPaint
                            )
                            drawContext.canvas.nativeCanvas.drawText(formatted, 16f, pillTop + 20f, labelPaint)
                        } else {
                            val arrowTag = if (y < topPad) "▲ $formatted" else "▼ $formatted"
                            labelPaint.getTextBounds(arrowTag, 0, arrowTag.length, textBounds)
                            val edgeW = textBounds.width() + 18f
                            val edgeTop = if (y < topPad) topPad + 4f + idx * 30f else topPad + chartH - pillH - 4f - idx * 30f
                            if (edgeTop in topPad..(topPad + chartH - pillH)) {
                                drawContext.canvas.nativeCanvas.drawRoundRect(
                                    8f,
                                    edgeTop,
                                    8f + edgeW,
                                    edgeTop + pillH,
                                    8f,
                                    8f,
                                    pillBgPaint
                                )
                                drawContext.canvas.nativeCanvas.drawText(arrowTag, 16f, edgeTop + 20f, labelPaint)
                            }
                        }
                    }
                    labelPaint.color = android.graphics.Color.parseColor("#94A3B8")
                }
            }

            // Volume histogram (drawn inside lower volume band below chartH)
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

            // Live Bid line (if distinct from last price)
            bidPrice?.let { b ->
                val by = priceToY(b)
                if (by in topPad..(topPad + chartH) && kotlin.math.abs(b - slice.last().close) > 1e-8) {
                    drawLine(CyanInfo.copy(alpha = 0.55f), Offset(0f, by), Offset(chartW, by), strokeWidth = 1f, pathEffect = dashEffect)
                }
            }

            // Live last price line
            val lastPrice = slice.last().close
            val lastY = priceToY(lastPrice).coerceIn(topPad, topPad + chartH)
            val liveCol = if (slice.last().bullish) BullishGreen else BearishRed
            drawLine(liveCol.copy(alpha = 0.8f), Offset(0f, lastY), Offset(chartW, lastY), strokeWidth = 1.4f, pathEffect = dashEffect)
            drawRect(liveCol, Offset(chartW + 2f, lastY - 16f), Size(rightAxisW - 6f, 32f))
            labelPaint.color = android.graphics.Color.parseColor("#022016")
            drawContext.canvas.nativeCanvas.drawText(FormatUtils.formatPrice(lastPrice, symbol), chartW + 8f, lastY + 8f, labelPaint)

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

            // Crosshair
            crosshairIndex?.takeIf { it in startIdx until endIdx }?.let { absIdx ->
                val x = absIdxToX(absIdx)
                val y = priceToY(candles[absIdx].close)
                drawLine(Color.White.copy(alpha = 0.45f), Offset(x, topPad), Offset(x, size.height - bottomPad), strokeWidth = 1f, pathEffect = dashEffect)
                drawLine(Color.White.copy(alpha = 0.45f), Offset(0f, y), Offset(chartW, y), strokeWidth = 1f, pathEffect = dashEffect)
            }
        }
    }
}
