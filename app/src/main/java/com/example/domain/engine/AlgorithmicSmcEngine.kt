package com.example.domain.engine

import com.example.core.FormatUtils
import com.example.data.model.AiAnnotationStatus
import com.example.data.model.AiAnnotationType
import com.example.data.model.AiChartAnnotation
import com.example.data.model.AiDecision
import com.example.data.model.AiSignalLifecycleStatus
import com.example.data.model.AiSignalPlan
import com.example.data.model.AiSmcAnalysisSnapshot
import com.example.data.model.AiTimeframeAnalysis
import com.example.data.model.Candle
import com.example.data.model.MarketBias
import com.example.data.model.MarketQuote
import com.example.data.model.MtfConfig
import com.example.data.model.SafetyCheckItem
import com.example.data.model.SafetyValidationResult
import com.example.data.model.SmcAnalysisResult
import com.example.data.model.StructureEventType
import com.example.data.model.SwingType
import com.example.data.model.TimeframeRole
import kotlin.math.abs
import kotlin.math.max

/**
 * Hardcoded Algorithmic SMC Engine that runs locally on closed candles.
 *
 * 1. Open Chart Analysis:
 *    Computes pure Smart Money Concepts (Swings, BOS/CHOCH, Order Blocks, FVGs, Liquidity)
 *    and on-chart drawings without requiring any API keys. Never produces Entry/SL/TP levels on the chart.
 *
 * 2. Watchlist Signal Confirmation:
 *    Monitors pairs across DTF -> ETF -> CETF. When CETF confirms in direction of DTF/ETF,
 *    produces a high-probability trade signal with Entry, SL, TP1, and TP2.
 *
 * 3. Pair Screener Alignment:
 *    Identifies pairs where Direction Timeframe and Entry Timeframe share the exact same bias.
 */
object AlgorithmicSmcEngine {

    /**
     * Checks if DTF and ETF share the same directional market bias.
     */
    fun isDtfEtfAligned(dtfBias: MarketBias, etfBias: MarketBias): Boolean {
        return (dtfBias == MarketBias.BULLISH && etfBias == MarketBias.BULLISH) ||
            (dtfBias == MarketBias.BEARISH && etfBias == MarketBias.BEARISH)
    }

    /**
     * Open Chart Analysis: Pure SMC structure and on-chart annotations.
     * Strictly NO Entry / SL / TP (as requested).
     */
    fun analyzeOpenChart(
        symbol: String,
        config: MtfConfig,
        dtfCandles: List<Candle>,
        etfCandles: List<Candle>,
        cetfCandles: List<Candle>,
        quote: MarketQuote? = null,
        nowMs: Long = System.currentTimeMillis()
    ): AiSmcAnalysisSnapshot {
        val dtfClosed = dtfCandles.filter { it.closed }.ifEmpty { dtfCandles.dropLast(1) }
        val etfClosed = etfCandles.filter { it.closed }.ifEmpty { etfCandles.dropLast(1) }
        val cetfClosed = cetfCandles.filter { it.closed }.ifEmpty { cetfCandles.dropLast(1) }

        val dtfSmc = SmcEngine.analyze(symbol, config.directionTf.code, dtfClosed, nowMs = nowMs)
        val etfSmc = SmcEngine.analyze(symbol, config.middleTf.code, etfClosed, nowMs = nowMs)
        val cetfSmc = SmcEngine.analyze(symbol, config.entryTf.code, cetfClosed, nowMs = nowMs)

        val dtfBias = dtfSmc.bias
        val etfBias = etfSmc.bias
        val cetfBias = cetfSmc.bias

        val decision = when {
            dtfBias == MarketBias.BULLISH && etfBias == MarketBias.BULLISH && cetfBias == MarketBias.BULLISH -> AiDecision.BUY
            dtfBias == MarketBias.BEARISH && etfBias == MarketBias.BEARISH && cetfBias == MarketBias.BEARISH -> AiDecision.SELL
            dtfBias == MarketBias.BULLISH && etfBias == MarketBias.BULLISH -> AiDecision.WAIT
            dtfBias == MarketBias.BEARISH && etfBias == MarketBias.BEARISH -> AiDecision.WAIT
            else -> AiDecision.WAIT
        }

        val dtfAnnotations = buildAnnotations(TimeframeRole.DTF, config.directionTf.code, dtfSmc, dtfClosed)
        val etfAnnotations = buildAnnotations(TimeframeRole.ETF, config.middleTf.code, etfSmc, etfClosed)
        val cetfAnnotations = buildAnnotations(TimeframeRole.CETF, config.entryTf.code, cetfSmc, cetfClosed)

        val summary = when {
            decision == AiDecision.BUY -> "Bullish SMC structure aligned across DTF (${config.directionTf.code}), ETF (${config.middleTf.code}), and CETF (${config.entryTf.code})."
            decision == AiDecision.SELL -> "Bearish SMC structure aligned across DTF (${config.directionTf.code}), ETF (${config.middleTf.code}), and CETF (${config.entryTf.code})."
            dtfBias == MarketBias.BULLISH && etfBias == MarketBias.BULLISH -> "DTF & ETF Bullish aligned. Awaiting CETF (${config.entryTf.code}) bullish confirmation."
            dtfBias == MarketBias.BEARISH && etfBias == MarketBias.BEARISH -> "DTF & ETF Bearish aligned. Awaiting CETF (${config.entryTf.code}) bearish confirmation."
            dtfBias == MarketBias.BEARISH && etfBias == MarketBias.BULLISH -> "Conflicting market structure: DTF (${config.directionTf.code}) is Bearish but ETF (${config.middleTf.code}) is Bullish. Per strict SMC rules, wait for alignment."
            dtfBias == MarketBias.BULLISH && etfBias == MarketBias.BEARISH -> "Conflicting market structure: DTF (${config.directionTf.code}) is Bullish but ETF (${config.middleTf.code}) is Bearish. Per strict SMC rules, wait for alignment."
            else -> "Market structure is developing. Awaiting multi-timeframe directional clarity."
        }

        val safetyResult = SafetyValidationResult(
            approved = false, // Open chart snapshots never execute trades
            checks = listOf(
                SafetyCheckItem("DTF SMC Structure", true, "Bias: ${dtfBias.label} (${dtfSmc.swingSequenceSummary})"),
                SafetyCheckItem("ETF Setup Alignment", isDtfEtfAligned(dtfBias, etfBias), "ETF: ${etfBias.label}"),
                SafetyCheckItem("CETF Confirmation", cetfBias == dtfBias, "CETF: ${cetfBias.label}"),
                SafetyCheckItem("Chart Display Mode", true, "SMC annotations active without Entry/SL/TP")
            ),
            rejectionReasons = listOf("Open Chart analysis displays SMC structure only. Confirmed trade signals belong to Watchlist AI."),
            calculatedRrTp1 = null,
            calculatedRrTp2 = null
        )

        return AiSmcAnalysisSnapshot(
            id = "algo_chart_${System.currentTimeMillis()}",
            symbol = symbol.uppercase(),
            generatedAtMs = nowMs,
            expiresAtMs = nowMs + 4 * 3600_000L,
            candleFingerprint = "algo_fp_${System.currentTimeMillis()}",
            isAiGenerated = false,
            providerLabel = "Open Chart Algorithmic SMC Engine",
            modelName = "Algorithmic SMC",
            dtf = AiTimeframeAnalysis(TimeframeRole.DTF, config.directionTf.code, dtfBias, dtfSmc.summaryExplanation, listOf(dtfSmc.swingSequenceSummary), dtfAnnotations),
            etf = AiTimeframeAnalysis(TimeframeRole.ETF, config.middleTf.code, etfBias, etfSmc.summaryExplanation, listOf(etfSmc.swingSequenceSummary), etfAnnotations),
            cetf = AiTimeframeAnalysis(TimeframeRole.CETF, config.entryTf.code, cetfBias, cetfSmc.summaryExplanation, listOf(cetfSmc.swingSequenceSummary), cetfAnnotations),
            decision = decision,
            confidence = if (decision.isActionable) "High" else "Moderate",
            summaryExplanation = summary,
            supportingEvidence = listOf("DTF ${dtfBias.label}: ${dtfSmc.swingSequenceSummary}", "ETF ${etfBias.label}: ${etfSmc.swingSequenceSummary}"),
            conflictingEvidence = if (!isDtfEtfAligned(dtfBias, etfBias)) listOf("DTF and ETF biases conflict") else emptyList(),
            missingConfirmations = if (!decision.isActionable) listOf("Awaiting 3-TF structural alignment") else emptyList(),
            invalidatingConditions = listOf("Opposite BOS or swing breach"),
            signalPlan = null, // Strictly NO Entry/SL/TP on chart
            safetyValidation = safetyResult,
            lifecycleStatus = AiSignalLifecycleStatus.WAITING_FOR_ENTRY,
            drawingsGeneratedByKey2 = true
        )
    }

    /**
     * Watchlist Signal Confirmation Engine.
     * Evaluates watched pairs for confirmed CETF triggers with Entry, SL, TP1, and TP2.
     */
    fun analyzeWatchlistConfirmation(
        symbol: String,
        config: MtfConfig,
        dtfCandles: List<Candle>,
        etfCandles: List<Candle>,
        cetfCandles: List<Candle>,
        quote: MarketQuote? = null,
        nowMs: Long = System.currentTimeMillis()
    ): AiSmcAnalysisSnapshot {
        val dtfClosed = dtfCandles.filter { it.closed }.ifEmpty { dtfCandles.dropLast(1) }
        val etfClosed = etfCandles.filter { it.closed }.ifEmpty { etfCandles.dropLast(1) }
        val cetfClosed = cetfCandles.filter { it.closed }.ifEmpty { cetfCandles.dropLast(1) }

        val dtfSmc = SmcEngine.analyze(symbol, config.directionTf.code, dtfClosed, nowMs = nowMs)
        val etfSmc = SmcEngine.analyze(symbol, config.middleTf.code, etfClosed, nowMs = nowMs)
        val cetfSmc = SmcEngine.analyze(symbol, config.entryTf.code, cetfClosed, nowMs = nowMs)

        val dtfBias = dtfSmc.bias
        val etfBias = etfSmc.bias
        val cetfBias = cetfSmc.bias

        val dtfEtfAligned = isDtfEtfAligned(dtfBias, etfBias)
        val cetfConfirmed = when {
            dtfBias == MarketBias.BULLISH -> cetfBias == MarketBias.BULLISH || cetfSmc.latestChoch?.direction == MarketBias.BULLISH || cetfSmc.latestBos?.direction == MarketBias.BULLISH
            dtfBias == MarketBias.BEARISH -> cetfBias == MarketBias.BEARISH || cetfSmc.latestChoch?.direction == MarketBias.BEARISH || cetfSmc.latestBos?.direction == MarketBias.BEARISH
            else -> false
        }

        val decision = when {
            dtfEtfAligned && cetfConfirmed && dtfBias == MarketBias.BULLISH -> AiDecision.BUY
            dtfEtfAligned && cetfConfirmed && dtfBias == MarketBias.BEARISH -> AiDecision.SELL
            dtfEtfAligned -> AiDecision.WAIT
            else -> AiDecision.WAIT
        }

        val dtfAnnotations = buildAnnotations(TimeframeRole.DTF, config.directionTf.code, dtfSmc, dtfClosed)
        val etfAnnotations = buildAnnotations(TimeframeRole.ETF, config.middleTf.code, etfSmc, etfClosed)
        val cetfAnnotations = buildAnnotations(TimeframeRole.CETF, config.entryTf.code, cetfSmc, cetfClosed)

        val currentPrice = quote?.price ?: cetfClosed.lastOrNull()?.close ?: 1.0

        val tradePlan: AiSignalPlan? = if (decision.isActionable) {
            val isBuy = decision == AiDecision.BUY
            val atr = max(cetfSmc.atrValue, currentPrice * 0.0012)
            val entryMid = currentPrice
            val swingLevel = if (isBuy) {
                cetfSmc.externalSwings.filter { it.type == SwingType.LOW }.lastOrNull()?.price
                    ?: cetfSmc.orderBlocks.filter { it.direction == MarketBias.BULLISH }.lastOrNull()?.lower
                    ?: (entryMid - atr * 1.5)
            } else {
                cetfSmc.externalSwings.filter { it.type == SwingType.HIGH }.lastOrNull()?.price
                    ?: cetfSmc.orderBlocks.filter { it.direction == MarketBias.BEARISH }.lastOrNull()?.upper
                    ?: (entryMid + atr * 1.5)
            }

            val rawRisk = abs(entryMid - swingLevel)
            val risk = max(rawRisk, atr * 1.2)
            val sl = if (isBuy) entryMid - risk else entryMid + risk
            val tp1 = if (isBuy) entryMid + (risk * 2.0) else entryMid - (risk * 2.0)
            val tp2 = if (isBuy) entryMid + (risk * 3.5) else entryMid - (risk * 3.5)

            AiSignalPlan(
                symbol = symbol.uppercase(),
                direction = decision,
                entryLow = if (isBuy) entryMid - (atr * 0.25) else entryMid,
                entryHigh = if (isBuy) entryMid else entryMid + (atr * 0.25),
                entryMid = entryMid,
                stopLoss = sl,
                takeProfit1 = tp1,
                takeProfit2 = tp2,
                calculatedRrTp1 = 2.0,
                calculatedRrTp2 = 3.5,
                invalidationCondition = if (isBuy) {
                    "Candle close below ${FormatUtils.formatPrice(sl, symbol)}"
                } else {
                    "Candle close above ${FormatUtils.formatPrice(sl, symbol)}"
                },
                supportingEvidence = listOf(
                    "DTF (${config.directionTf.code}) ${dtfBias.label} trend confirmed",
                    "ETF (${config.middleTf.code}) ${etfBias.label} setup aligned",
                    "CETF (${config.entryTf.code}) ${decision.label} confirmation trigger"
                ),
                conflictingEvidence = emptyList(),
                missingConfirmations = emptyList(),
                confidence = "High",
                explanation = "Confirmed ${decision.label} setup: DTF (${config.directionTf.code}) and ETF (${config.middleTf.code}) aligned, confirmed by CETF (${config.entryTf.code})."
            )
        } else null

        val hasDiagnosticCandidate = decision.isActionable && tradePlan != null
        // A deterministic setup is never an approved AI trade. Gemini must make
        // the decision before the signal can enter the approved lifecycle.
        val safetyResult = SafetyValidationResult(
            approved = false,
            checks = listOf(
                SafetyCheckItem("Gemini AI authorization", false, "Algorithmic fallback is diagnostic-only and cannot authorize trade alerts."),
                SafetyCheckItem("DTF Directional Bias", true, "${config.directionTf.code}: ${dtfBias.label}"),
                SafetyCheckItem("ETF Bias Alignment", dtfEtfAligned, "${config.middleTf.code}: ${etfBias.label}"),
                SafetyCheckItem("CETF Confirmation", cetfConfirmed, "${config.entryTf.code}: ${cetfBias.label}"),
                SafetyCheckItem("Risk-to-Reward Ratio", hasDiagnosticCandidate, "Diagnostic estimate only; not an approved trade plan.")
            ),
            rejectionReasons = listOf(
                "Gemini AI analysis unavailable; deterministic fallback is diagnostic-only and cannot authorize a trade alert."
            ),
            calculatedRrTp1 = tradePlan?.calculatedRrTp1,
            calculatedRrTp2 = tradePlan?.calculatedRrTp2
        )

        return AiSmcAnalysisSnapshot(
            id = "watch_algo_${System.currentTimeMillis()}",
            symbol = symbol.uppercase(),
            generatedAtMs = nowMs,
            expiresAtMs = nowMs + 4 * 3600_000L,
            candleFingerprint = "watch_algo_${System.currentTimeMillis()}",
            // This is deterministic fallback analysis, not Gemini output.
            // It may be displayed for diagnostics but must never authorize an AI alert.
            isAiGenerated = false,
            providerLabel = "Watchlist Algorithmic Diagnostic",
            modelName = "Algorithmic SMC (diagnostic only)",
            dtf = AiTimeframeAnalysis(TimeframeRole.DTF, config.directionTf.code, dtfBias, dtfSmc.summaryExplanation, listOf(dtfSmc.swingSequenceSummary), dtfAnnotations),
            etf = AiTimeframeAnalysis(TimeframeRole.ETF, config.middleTf.code, etfBias, etfSmc.summaryExplanation, listOf(etfSmc.swingSequenceSummary), etfAnnotations),
            cetf = AiTimeframeAnalysis(TimeframeRole.CETF, config.entryTf.code, cetfBias, cetfSmc.summaryExplanation, listOf(cetfSmc.swingSequenceSummary), cetfAnnotations),
            decision = decision,
            confidence = if (hasDiagnosticCandidate) "Diagnostic only" else "Low",
            summaryExplanation = if (hasDiagnosticCandidate) {
                "Algorithmic diagnostic candidate for $symbol: DTF ${dtfBias.label} -> ETF ${etfBias.label} -> CETF confirmation. Gemini AI approval is still required; no trade alert is authorized."
            } else if (dtfEtfAligned) {
                "DTF and ETF aligned (${dtfBias.label}). Monitoring CETF (${config.entryTf.code}); Gemini AI approval is still required."
            } else {
                "Conflicting timeframes: DTF is ${dtfBias.label} while ETF is ${etfBias.label}. Gemini AI approval is still required."
            },
            supportingEvidence = listOf("DTF structure: ${dtfSmc.swingSequenceSummary}", "ETF structure: ${etfSmc.swingSequenceSummary}"),
            conflictingEvidence = if (!dtfEtfAligned) listOf("DTF (${dtfBias.label}) conflicts with ETF (${etfBias.label})") else emptyList(),
            missingConfirmations = if (hasDiagnosticCandidate) listOf("Gemini AI authorization") else listOf("CETF confirmation trigger", "Gemini AI authorization"),
            invalidatingConditions = tradePlan?.invalidationCondition?.let { listOf(it) } ?: listOf("Structure break against direction"),
            signalPlan = tradePlan,
            safetyValidation = safetyResult,
            lifecycleStatus = AiSignalLifecycleStatus.REJECTED,
            drawingsGeneratedByKey2 = false
        )
    }

    /**
     * Legacy wrapper for 3-timeframe analysis.
     */
    fun analyzeThreeTimeframes(
        symbol: String,
        config: MtfConfig,
        dtfCandles: List<Candle>,
        etfCandles: List<Candle>,
        cetfCandles: List<Candle>,
        nowMs: Long = System.currentTimeMillis()
    ): AiSmcAnalysisSnapshot {
        return analyzeOpenChart(symbol, config, dtfCandles, etfCandles, cetfCandles, null, nowMs)
    }

    private fun buildAnnotations(role: TimeframeRole, tfCode: String, smc: SmcAnalysisResult, candles: List<Candle>): List<AiChartAnnotation> {
        val list = mutableListOf<AiChartAnnotation>()
        val lastTimestamp = candles.lastOrNull()?.openTimeMs ?: System.currentTimeMillis()

        smc.externalSwings.takeLast(6).forEach { sw ->
            list += AiChartAnnotation(
                id = "${role.name}_sw_${sw.timestampMs}",
                symbol = smc.symbol,
                timeframeRole = role,
                timeframe = tfCode,
                annotationType = if (sw.type == SwingType.HIGH) AiAnnotationType.SWING_HIGH else AiAnnotationType.SWING_LOW,
                direction = if (sw.type == SwingType.HIGH) MarketBias.BEARISH else MarketBias.BULLISH,
                price = sw.price,
                startTimestampMs = sw.timestampMs,
                endTimestampMs = sw.timestampMs,
                status = AiAnnotationStatus.ACTIVE,
                label = sw.label?.short ?: if (sw.type == SwingType.HIGH) "SH" else "SL",
                explanation = "Confirmed ${sw.type.name} swing point."
            )
        }

        smc.structureEvents.takeLast(4).forEach { ev ->
            list += AiChartAnnotation(
                id = "${role.name}_ev_${ev.timestampMs}",
                symbol = smc.symbol,
                timeframeRole = role,
                timeframe = tfCode,
                annotationType = when (ev.type) {
                    StructureEventType.BOS -> AiAnnotationType.BOS
                    StructureEventType.CHOCH -> AiAnnotationType.CHOCH
                    StructureEventType.MSS -> AiAnnotationType.MSS
                },
                direction = ev.direction,
                price = ev.levelPrice,
                startTimestampMs = ev.timestampMs,
                endTimestampMs = lastTimestamp,
                status = AiAnnotationStatus.ACTIVE,
                label = ev.type.name,
                explanation = ev.explanation
            )
        }

        smc.orderBlocks.takeLast(3).forEach { ob ->
            list += AiChartAnnotation(
                id = "${role.name}_ob_${ob.timestampMs}",
                symbol = smc.symbol,
                timeframeRole = role,
                timeframe = tfCode,
                annotationType = AiAnnotationType.ORDER_BLOCK,
                direction = ob.direction,
                priceLow = ob.lower,
                priceHigh = ob.upper,
                startTimestampMs = ob.timestampMs,
                endTimestampMs = lastTimestamp,
                status = AiAnnotationStatus.ACTIVE,
                label = if (ob.direction == MarketBias.BULLISH) "Bull OB" else "Bear OB",
                explanation = "Active Order Block POI"
            )
        }

        smc.fvgs.takeLast(3).forEach { fvg ->
            list += AiChartAnnotation(
                id = "${role.name}_fvg_${fvg.timestampMs}",
                symbol = smc.symbol,
                timeframeRole = role,
                timeframe = tfCode,
                annotationType = AiAnnotationType.FVG,
                direction = fvg.direction,
                priceLow = fvg.lower,
                priceHigh = fvg.upper,
                startTimestampMs = fvg.timestampMs,
                endTimestampMs = lastTimestamp,
                status = AiAnnotationStatus.ACTIVE,
                label = if (fvg.direction == MarketBias.BULLISH) "Bull FVG" else "Bear FVG",
                explanation = "Fair Value Gap imbalance"
            )
        }

        smc.premiumDiscount?.let { pd ->
            list += AiChartAnnotation(
                id = "${role.name}_eq_${smc.symbol}",
                symbol = smc.symbol,
                timeframeRole = role,
                timeframe = tfCode,
                annotationType = AiAnnotationType.EQUILIBRIUM,
                direction = MarketBias.UNCLEAR,
                price = pd.equilibrium,
                startTimestampMs = candles.firstOrNull()?.openTimeMs ?: lastTimestamp,
                endTimestampMs = lastTimestamp,
                status = AiAnnotationStatus.ACTIVE,
                label = "EQ 50%",
                explanation = "Equilibrium dealing range"
            )
        }

        return list
    }
}
