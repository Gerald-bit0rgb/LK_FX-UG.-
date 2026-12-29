package com.example.ui.components

import android.graphics.Paint
import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import com.example.core.FormatUtils
import com.example.data.local.ChartOverlaySettings
import com.example.data.model.AiAnnotationCategory
import com.example.data.model.AiAnnotationStatus
import com.example.data.model.AiAnnotationType
import com.example.data.model.AiChartAnnotation
import com.example.data.model.MarketBias
import com.example.data.model.TimeframeRole
import com.example.ui.theme.AmberWarn
import com.example.ui.theme.BearishRed
import com.example.ui.theme.BullishGreen
import com.example.ui.theme.ChartFvgBear
import com.example.ui.theme.ChartFvgBull
import com.example.ui.theme.CyanInfo
import com.example.ui.theme.GoldAccent
import com.example.ui.theme.VioletAi
import kotlin.math.abs

/**
 * Filters AI SMC chart annotations strictly according to independent DTF/ETF/CETF
 * and category visibility toggles.
 */
fun filterAiAnnotations(
    annotations: List<AiChartAnnotation>,
    overlays: ChartOverlaySettings
): List<AiChartAnnotation> {
    if (!overlays.showAiAnnotations) return emptyList()
    return annotations.filter { ann ->
        val tfOk = when (ann.timeframeRole) {
            TimeframeRole.DTF -> overlays.showAiDtf
            TimeframeRole.ETF -> overlays.showAiEtf
            TimeframeRole.CETF -> overlays.showAiCetf
        }
        val catOk = when (ann.annotationType.category) {
            AiAnnotationCategory.SWINGS -> overlays.showAiSwings
            AiAnnotationCategory.BOS_CHOCH -> overlays.showAiBosChoch
            AiAnnotationCategory.LIQUIDITY -> overlays.showAiLiquidity
            AiAnnotationCategory.ORDER_BLOCKS -> overlays.showAiOrderBlocks
            AiAnnotationCategory.FVGS -> overlays.showAiFvgs
            AiAnnotationCategory.PREMIUM_DISCOUNT -> overlays.showAiPremiumDiscount
        }
        tfOk && catOk
    }
}

private fun roleBadgeColor(role: TimeframeRole): Color = when (role) {
    TimeframeRole.DTF -> GoldAccent
    TimeframeRole.ETF -> CyanInfo
    TimeframeRole.CETF -> VioletAi
}

private fun rolePrefix(ann: AiChartAnnotation): String = "${ann.timeframeRole.shortLabel} ${ann.timeframe}"

/**
 * Draws grounded AI-generated SMC annotations onto the existing Canvas chart
 * with timeframe identity tags, exact Premium/Discount/Equilibrium colors,
 * mitigated/invalidated dimming, and non-overlapping pill badges.
 */
fun DrawScope.drawAiAnnotationsOverlay(
    symbol: String,
    annotations: List<AiChartAnnotation>,
    chartW: Float,
    topPad: Float,
    chartH: Float,
    priceToY: (Double) -> Float,
    timeToX: (Long) -> Float,
    dashEffect: PathEffect,
    labelPaint: Paint
) {
    if (annotations.isEmpty() || chartW <= 16f || chartH <= 16f) return

    val pillBgPaint = Paint().apply {
        color = android.graphics.Color.parseColor("#D80B1118")
        isAntiAlias = true
    }
    val textBounds = Rect()
    val placedLabelYs = mutableListOf<Pair<Float, Float>>() // (x, y)

    fun isLabelClear(x: Float, y: Float): Boolean =
        placedLabelYs.none { (px, py) -> abs(px - x) < 95f && abs(py - y) < 24f }

    fun drawPillLabel(text: String, x: Float, y: Float, colorArgb: Int, alphaScale: Float = 1f) {
        if (text.isBlank()) return
        val prevColor = labelPaint.color
        val prevAlpha = labelPaint.alpha
        labelPaint.getTextBounds(text, 0, text.length, textBounds)
        val pw = textBounds.width() + 14f
        val ph = 24f
        val clampedX = x.coerceIn(4f, (chartW - pw - 4f).coerceAtLeast(4f))
        val clampedY = y.coerceIn(topPad + ph, (topPad + chartH - 4f).coerceAtLeast(topPad + ph))
        pillBgPaint.alpha = (216 * alphaScale).toInt().coerceIn(80, 225)
        drawContext.canvas.nativeCanvas.drawRoundRect(
            clampedX,
            clampedY - ph + 4f,
            clampedX + pw,
            clampedY + 4f,
            6f,
            6f,
            pillBgPaint
        )
        labelPaint.color = colorArgb
        labelPaint.alpha = (255 * alphaScale).toInt().coerceIn(100, 255)
        drawContext.canvas.nativeCanvas.drawText(text, clampedX + 7f, clampedY - 2f, labelPaint)
        labelPaint.color = prevColor
        labelPaint.alpha = prevAlpha
        placedLabelYs += clampedX to clampedY
    }

    // 1. Dealing Range Zones first (Premium = RED, Discount = GREEN)
    annotations.filter {
        it.annotationType == AiAnnotationType.PREMIUM_ZONE || it.annotationType == AiAnnotationType.DISCOUNT_ZONE
    }.forEach { ann ->
        val lo = ann.effectiveLow ?: return@forEach
        val hi = ann.effectiveHigh ?: return@forEach
        val rawTop = priceToY(hi).coerceIn(topPad, topPad + chartH)
        val rawBot = priceToY(lo).coerceIn(topPad, topPad + chartH)
        val yTop = minOf(rawTop, rawBot)
        val yBot = maxOf(rawTop, rawBot)
        val h = yBot - yTop
        if (h < 2f) return@forEach
        val isPremium = ann.annotationType == AiAnnotationType.PREMIUM_ZONE
        val baseColor = if (isPremium) BearishRed else BullishGreen
        drawRect(baseColor.copy(alpha = 0.085f), Offset(0f, yTop), Size(chartW, h))
        val lbl = "[${rolePrefix(ann)}] ${if (isPremium) "PREMIUM" else "DISCOUNT"}"
        val ly = if (isPremium) yTop + 26f else yBot - 8f
        if (isLabelClear(8f, ly)) {
            drawPillLabel(lbl, 8f, ly, baseColor.toArgb(), 0.9f)
        }
    }

    // 2. Order Blocks & Fair Value Gaps
    annotations.filter {
        it.annotationType == AiAnnotationType.ORDER_BLOCK || it.annotationType == AiAnnotationType.FVG
    }.forEach { ann ->
        val lo = ann.effectiveLow ?: return@forEach
        val hi = ann.effectiveHigh ?: return@forEach
        val rawX1 = timeToX(ann.startTimestampMs)
        if (rawX1 >= chartW) return@forEach
        val x1 = rawX1.coerceIn(0f, (chartW - 1f).coerceAtLeast(0f))
        val rawX2 = ann.endTimestampMs?.let { timeToX(it) } ?: chartW
        val x2 = rawX2.coerceAtLeast(x1 + 18f).coerceAtMost(chartW)
        if (x2 <= x1) return@forEach
        val rawY1 = priceToY(hi)
        val rawY2 = priceToY(lo)
        val rawYTop = minOf(rawY1, rawY2)
        val rawYBot = maxOf(rawY1, rawY2)
        if (rawYBot < topPad || rawYTop > topPad + chartH) return@forEach

        val yTop = rawYTop.coerceAtLeast(topPad)
        val yBot = rawYBot.coerceAtMost(topPad + chartH)
        val boxH = (yBot - yTop).coerceAtLeast(3f)
        val isBull = ann.direction == MarketBias.BULLISH
        val isFvg = ann.annotationType == AiAnnotationType.FVG
        val inactive = ann.status == AiAnnotationStatus.MITIGATED ||
            ann.status == AiAnnotationStatus.INVALIDATED ||
            ann.status == AiAnnotationStatus.BROKEN

        val zoneColor = when {
            isFvg && isBull -> ChartFvgBull
            isFvg -> ChartFvgBear
            isBull -> CyanInfo
            else -> VioletAi
        }
        val fillAlpha = when {
            inactive -> 0.06f
            isFvg -> 0.16f
            else -> 0.22f
        }
        val strokeAlpha = if (inactive) 0.42f else 0.85f
        val strokeW = when (ann.timeframeRole) {
            TimeframeRole.DTF -> 2.0f
            TimeframeRole.ETF -> 1.5f
            TimeframeRole.CETF -> 1.2f
        }
        val useDashed = isFvg || inactive

        drawRect(zoneColor.copy(alpha = fillAlpha), Offset(x1, yTop), Size(x2 - x1, boxH))
        drawRect(
            zoneColor.copy(alpha = strokeAlpha),
            Offset(x1, yTop),
            Size(x2 - x1, boxH),
            style = Stroke(width = strokeW, pathEffect = if (useDashed) dashEffect else null)
        )
        val statusSuffix = if (ann.status != AiAnnotationStatus.ACTIVE) " · ${ann.status.label}" else ""
        val txt = "[${rolePrefix(ann)}] ${ann.label}$statusSuffix"
        val ly = if (boxH >= 26f) yTop + 22f else yTop - 4f
        if (isLabelClear(x1 + 4f, ly)) {
            drawPillLabel(txt, x1 + 4f, ly, zoneColor.toArgb(), if (inactive) 0.65f else 1f)
        }
    }

    // 3. Equilibrium (50% Yellow/Orange), Liquidity Lines, BOS, CHOCH, MSS
    annotations.filter { it.annotationType.isHorizontalLine }.forEach { ann ->
        val p = ann.price ?: ann.effectiveLow ?: return@forEach
        val y = priceToY(p)
        if (y !in topPad..(topPad + chartH)) return@forEach
        val rawX1 = timeToX(ann.startTimestampMs).coerceIn(0f, (chartW - 24f).coerceAtLeast(0f))
        val rawX2 = (ann.endTimestampMs?.let { timeToX(it) } ?: chartW)
            .coerceAtLeast((rawX1 + 20f).coerceAtMost(chartW))
            .coerceAtMost(chartW)
        val inactive = ann.status != AiAnnotationStatus.ACTIVE
        val alpha = if (inactive) 0.45f else 0.9f

        val col = when (ann.annotationType) {
            AiAnnotationType.EQUILIBRIUM -> AmberWarn
            AiAnnotationType.BOS, AiAnnotationType.CHOCH, AiAnnotationType.MSS ->
                if (ann.direction == MarketBias.BULLISH) BullishGreen else BearishRed
            else -> roleBadgeColor(ann.timeframeRole)
        }
        val strokeW = if (ann.annotationType == AiAnnotationType.EQUILIBRIUM) 1.9f else 1.5f
        val lineEffect = when {
            ann.annotationType == AiAnnotationType.EQUILIBRIUM -> dashEffect
            ann.annotationType == AiAnnotationType.CHOCH || ann.annotationType == AiAnnotationType.MSS -> dashEffect
            inactive -> dashEffect
            else -> null
        }
        drawLine(col.copy(alpha = alpha), Offset(rawX1, y), Offset(rawX2, y), strokeWidth = strokeW, pathEffect = lineEffect)

        val statusSuffix = if (ann.status != AiAnnotationStatus.ACTIVE) " (${ann.status.label})" else ""
        val txt = "[${rolePrefix(ann)}] ${ann.label} ${FormatUtils.formatPrice(p, symbol)}$statusSuffix"
        val ly = (y - 6f).coerceAtLeast(topPad + 24f)
        val lx = if (ann.annotationType == AiAnnotationType.EQUILIBRIUM) 8f else rawX1 + 4f
        if (isLabelClear(lx, ly)) {
            drawPillLabel(txt, lx, ly, col.toArgb(), if (inactive) 0.7f else 1f)
        }
    }

    // 4. Liquidity Sweep Markers
    annotations.filter { it.annotationType == AiAnnotationType.LIQUIDITY_SWEEP }.forEach { ann ->
        val p = ann.price ?: ann.effectiveHigh ?: return@forEach
        val x = timeToX(ann.startTimestampMs)
        val y = priceToY(p)
        if (x !in 0f..chartW || y !in topPad..(topPad + chartH)) return@forEach
        val col = if (ann.direction == MarketBias.BULLISH) BullishGreen else BearishRed
        drawCircle(GoldAccent, radius = 9f, center = Offset(x, y))
        drawCircle(col, radius = 5f, center = Offset(x, y))
        val ly = if (ann.direction == MarketBias.BULLISH) y + 26f else y - 8f
        if (isLabelClear(x - 16f, ly)) {
            drawPillLabel("[${rolePrefix(ann)}] SWEEP", x - 16f, ly, GoldAccent.toArgb(), 1f)
        }
    }

    // 5. Swing High / Low / HH / HL / LH / LL Markers
    annotations.filter { it.annotationType.category == AiAnnotationCategory.SWINGS }.forEach { ann ->
        val p = ann.price ?: return@forEach
        val x = timeToX(ann.startTimestampMs)
        val y = priceToY(p)
        if (x !in 0f..chartW || y !in topPad..(topPad + chartH)) return@forEach
        val isHigh = ann.annotationType == AiAnnotationType.SWING_HIGH ||
            ann.annotationType == AiAnnotationType.HH ||
            ann.annotationType == AiAnnotationType.LH
        val col = if (isHigh) BullishGreen else BearishRed
        drawCircle(col, radius = 4.5f, center = Offset(x, y))
        val ly = if (isHigh) y - 8f else y + 24f
        if (isLabelClear(x - 18f, ly)) {
            drawPillLabel("[${ann.timeframeRole.shortLabel}] ${ann.label}", x - 18f, ly, col.toArgb(), 0.95f)
        }
    }
}

/**
 * Hit-tests a tap coordinate against visible AI annotations so the user can inspect
 * exact prices, timeframe role, status, confidence, and AI explanation.
 */
fun findTappedAiAnnotation(
    tapX: Float,
    tapY: Float,
    annotations: List<AiChartAnnotation>,
    chartW: Float,
    topPad: Float,
    chartH: Float,
    priceToY: (Double) -> Float,
    timeToX: (Long) -> Float
): AiChartAnnotation? {
    // Prefer specific point/line/OB/FVG annotations before wide Premium/Discount background zones
    val ordered = annotations.sortedBy { ann ->
        when {
            ann.annotationType == AiAnnotationType.LIQUIDITY_SWEEP -> 0
            ann.annotationType.category == AiAnnotationCategory.SWINGS -> 1
            ann.annotationType.isHorizontalLine && ann.annotationType != AiAnnotationType.EQUILIBRIUM -> 2
            ann.annotationType == AiAnnotationType.ORDER_BLOCK || ann.annotationType == AiAnnotationType.FVG -> 3
            ann.annotationType == AiAnnotationType.EQUILIBRIUM -> 4
            else -> 5
        }
    }

    for (ann in ordered) {
        when {
            ann.annotationType == AiAnnotationType.ORDER_BLOCK ||
                ann.annotationType == AiAnnotationType.FVG ||
                ann.annotationType == AiAnnotationType.PREMIUM_ZONE ||
                ann.annotationType == AiAnnotationType.DISCOUNT_ZONE -> {
                val lo = ann.effectiveLow ?: continue
                val hi = ann.effectiveHigh ?: continue
                val rY1 = priceToY(hi).coerceIn(topPad, topPad + chartH)
                val rY2 = priceToY(lo).coerceIn(topPad, topPad + chartH)
                val yTop = minOf(rY1, rY2)
                val yBot = maxOf(rY1, rY2)
                val x1 = if (ann.annotationType == AiAnnotationType.PREMIUM_ZONE || ann.annotationType == AiAnnotationType.DISCOUNT_ZONE) {
                    0f
                } else timeToX(ann.startTimestampMs).coerceIn(0f, chartW)
                val x2 = if (ann.annotationType == AiAnnotationType.PREMIUM_ZONE || ann.annotationType == AiAnnotationType.DISCOUNT_ZONE) {
                    chartW
                } else (ann.endTimestampMs?.let { timeToX(it) } ?: chartW).coerceIn(x1, chartW)
                if (tapX in x1..x2 && tapY in (yTop - 8f)..(yBot + 8f)) return ann
            }
            ann.annotationType.isHorizontalLine -> {
                val p = ann.price ?: ann.effectiveLow ?: continue
                val y = priceToY(p)
                if (abs(tapY - y) <= 22f && tapX in 0f..chartW) return ann
            }
            else -> {
                val p = ann.price ?: continue
                val x = timeToX(ann.startTimestampMs)
                val y = priceToY(p)
                if (abs(tapX - x) <= 32f && abs(tapY - y) <= 32f) return ann
            }
        }
    }
    return null
}
