package com.example.data.model

/**
 * Strictly three timeframe roles matching the existing LK_FX top-down SMC strategy.
 * No fourth, middle, or dealer timeframe is permitted.
 */
enum class TimeframeRole(val code: String, val displayName: String, val shortLabel: String) {
    DTF("DTF", "Direction Timeframe", "DTF"),
    ETF("ETF", "Entry Timeframe", "ETF"),
    CETF("CETF", "Confirmation Entry Timeframe", "CETF");

    companion object {
        fun fromCode(raw: String): TimeframeRole = when (raw.trim().uppercase()) {
            "DTF", "DIRECTION", "HTF" -> DTF
            "ETF", "ENTRY", "MTF" -> ETF
            "CETF", "CONFIRM", "CONFIRMATION", "LTF" -> CETF
            else -> ETF
        }
    }
}

enum class AiDecision(val label: String) {
    BUY("BUY"),
    SELL("SELL"),
    WAIT("WAIT"),
    NO_TRADE("NO TRADE");

    val isActionable: Boolean get() = this == BUY || this == SELL

    companion object {
        fun fromRaw(raw: String): AiDecision = when (raw.trim().uppercase()) {
            "BUY", "LONG" -> BUY
            "SELL", "SHORT" -> SELL
            "WAIT" -> WAIT
            else -> NO_TRADE
        }
    }
}

enum class AiAnnotationCategory {
    SWINGS,
    BOS_CHOCH,
    LIQUIDITY,
    ORDER_BLOCKS,
    FVGS,
    PREMIUM_DISCOUNT
}

enum class AiAnnotationType(val label: String, val category: AiAnnotationCategory) {
    SWING_HIGH("Swing High", AiAnnotationCategory.SWINGS),
    SWING_LOW("Swing Low", AiAnnotationCategory.SWINGS),
    HH("HH", AiAnnotationCategory.SWINGS),
    HL("HL", AiAnnotationCategory.SWINGS),
    LH("LH", AiAnnotationCategory.SWINGS),
    LL("LL", AiAnnotationCategory.SWINGS),
    BOS("BOS", AiAnnotationCategory.BOS_CHOCH),
    CHOCH("CHOCH", AiAnnotationCategory.BOS_CHOCH),
    MSS("MSS", AiAnnotationCategory.BOS_CHOCH),
    BSL("BSL", AiAnnotationCategory.LIQUIDITY),
    SSL("SSL", AiAnnotationCategory.LIQUIDITY),
    EQH("EQH", AiAnnotationCategory.LIQUIDITY),
    EQL("EQL", AiAnnotationCategory.LIQUIDITY),
    LIQUIDITY_POOL("LIQ Pool", AiAnnotationCategory.LIQUIDITY),
    LIQUIDITY_SWEEP("Sweep", AiAnnotationCategory.LIQUIDITY),
    ORDER_BLOCK("OB", AiAnnotationCategory.ORDER_BLOCKS),
    FVG("FVG", AiAnnotationCategory.FVGS),
    PREMIUM_ZONE("Premium", AiAnnotationCategory.PREMIUM_DISCOUNT),
    DISCOUNT_ZONE("Discount", AiAnnotationCategory.PREMIUM_DISCOUNT),
    EQUILIBRIUM("EQ 50%", AiAnnotationCategory.PREMIUM_DISCOUNT);

    val isZone: Boolean
        get() = this == ORDER_BLOCK || this == FVG || this == PREMIUM_ZONE || this == DISCOUNT_ZONE

    val isHorizontalLine: Boolean
        get() = this == BSL || this == SSL || this == EQH || this == EQL ||
            this == LIQUIDITY_POOL || this == EQUILIBRIUM || this == BOS || this == CHOCH || this == MSS

    companion object {
        fun fromRaw(raw: String): AiAnnotationType = when (raw.trim().uppercase().replace("-", "_").replace(" ", "_")) {
            "SWING_HIGH", "HIGH" -> SWING_HIGH
            "SWING_LOW", "LOW" -> SWING_LOW
            "HH" -> HH
            "HL" -> HL
            "LH" -> LH
            "LL" -> LL
            "BOS", "BULLISH_BOS", "BEARISH_BOS" -> BOS
            "CHOCH", "BULLISH_CHOCH", "BEARISH_CHOCH" -> CHOCH
            "MSS", "BULLISH_MSS", "BEARISH_MSS" -> MSS
            "BSL", "BUY_SIDE_LIQUIDITY", "BUY_SIDE" -> BSL
            "SSL", "SELL_SIDE_LIQUIDITY", "SELL_SIDE" -> SSL
            "EQH", "EQUAL_HIGHS" -> EQH
            "EQL", "EQUAL_LOWS" -> EQL
            "LIQUIDITY_POOL", "LIQ_POOL", "POOL" -> LIQUIDITY_POOL
            "LIQUIDITY_SWEEP", "SWEEP" -> LIQUIDITY_SWEEP
            "OB", "ORDER_BLOCK", "BULLISH_OB", "BEARISH_OB" -> ORDER_BLOCK
            "FVG", "FAIR_VALUE_GAP", "BULLISH_FVG", "BEARISH_FVG", "IFVG" -> FVG
            "PREMIUM", "PREMIUM_ZONE" -> PREMIUM_ZONE
            "DISCOUNT", "DISCOUNT_ZONE" -> DISCOUNT_ZONE
            "EQ", "EQUILIBRIUM", "EQ_50" -> EQUILIBRIUM
            else -> LIQUIDITY_POOL
        }
    }
}

enum class AiAnnotationStatus(val label: String) {
    ACTIVE("Active"),
    MITIGATED("Mitigated"),
    INVALIDATED("Invalidated"),
    BROKEN("Broken");

    companion object {
        fun fromRaw(raw: String): AiAnnotationStatus = when (raw.trim().uppercase()) {
            "MITIGATED" -> MITIGATED
            "INVALIDATED" -> INVALIDATED
            "BROKEN" -> BROKEN
            else -> ACTIVE
        }
    }
}

data class AiChartAnnotation(
    val id: String,
    val symbol: String,
    val timeframeRole: TimeframeRole,
    val timeframe: String,
    val annotationType: AiAnnotationType,
    val direction: MarketBias,
    val price: Double? = null,
    val priceLow: Double? = null,
    val priceHigh: Double? = null,
    val startTimestampMs: Long,
    val endTimestampMs: Long? = null,
    val status: AiAnnotationStatus = AiAnnotationStatus.ACTIVE,
    val label: String,
    val explanation: String,
    val confidence: String = "Moderate"
) {
    val displayPriceRange: String
        get() = when {
            priceLow != null && priceHigh != null && priceHigh > priceLow -> "$priceLow – $priceHigh"
            price != null -> price.toString()
            else -> "N/A"
        }

    val effectiveLow: Double?
        get() = when {
            priceLow != null && priceHigh != null -> minOf(priceLow, priceHigh)
            else -> price
        }

    val effectiveHigh: Double?
        get() = when {
            priceLow != null && priceHigh != null -> maxOf(priceLow, priceHigh)
            else -> price
        }
}

data class AiTimeframeAnalysis(
    val role: TimeframeRole,
    val timeframe: String,
    val bias: MarketBias,
    val structureSummary: String,
    val keyEvidence: List<String>,
    val annotations: List<AiChartAnnotation>
)

data class AiSignalPlan(
    val symbol: String,
    val direction: AiDecision, // BUY or SELL
    val entryLow: Double,
    val entryHigh: Double,
    val entryMid: Double,
    val stopLoss: Double,
    val takeProfit1: Double,
    val takeProfit2: Double,
    val calculatedRrTp1: Double,
    val calculatedRrTp2: Double,
    val invalidationCondition: String,
    val supportingEvidence: List<String>,
    val conflictingEvidence: List<String>,
    val missingConfirmations: List<String>,
    val confidence: String,
    val explanation: String
)

data class SafetyCheckItem(
    val name: String,
    val passed: Boolean,
    val detail: String,
    val blocking: Boolean = true
)

data class SafetyValidationResult(
    val approved: Boolean,
    val checks: List<SafetyCheckItem>,
    val rejectionReasons: List<String>,
    val calculatedRrTp1: Double? = null,
    val calculatedRrTp2: Double? = null
)

enum class AiSignalLifecycleStatus(val label: String) {
    WAITING_FOR_ENTRY("Waiting for Entry"),
    ENTRY_REACHED("Entry Reached"),
    TP1_REACHED("TP1 Reached"),
    BREAKEVEN("Breakeven"),
    TP2_REACHED("TP2 Reached"),
    SL_REACHED("Stop Loss Hit"),
    EXPIRED("Expired"),
    INVALIDATED("Invalidated"),
    REJECTED("Rejected")
}

data class EngineComparison(
    val deterministicBias: MarketBias,
    val deterministicStatus: SetupStatus,
    val agreesWithAi: Boolean,
    val note: String
)

data class AiSmcAnalysisSnapshot(
    val id: String,
    val symbol: String,
    val generatedAtMs: Long,
    val expiresAtMs: Long,
    val candleFingerprint: String,
    val isAiGenerated: Boolean,
    val providerLabel: String,
    val modelName: String,
    val dtf: AiTimeframeAnalysis,
    val etf: AiTimeframeAnalysis,
    val cetf: AiTimeframeAnalysis,
    val decision: AiDecision,
    val confidence: String,
    val summaryExplanation: String,
    val supportingEvidence: List<String>,
    val conflictingEvidence: List<String>,
    val missingConfirmations: List<String>,
    val invalidatingConditions: List<String>,
    val signalPlan: AiSignalPlan?,
    val safetyValidation: SafetyValidationResult,
    val comparison: EngineComparison? = null,
    val lifecycleStatus: AiSignalLifecycleStatus = if (safetyValidation.approved && signalPlan != null) {
        AiSignalLifecycleStatus.WAITING_FOR_ENTRY
    } else {
        AiSignalLifecycleStatus.REJECTED
    },
    val lastOutcomePrice: Double? = null,
    val lastOutcomeAtMs: Long? = null,
    val drawingsGeneratedByKey2: Boolean = false
) {
    val allAnnotations: List<AiChartAnnotation>
        get() = dtf.annotations + etf.annotations + cetf.annotations

    val isApprovedAiSignal: Boolean
        get() = isAiGenerated && !isOpenChartSnapshot &&
            decision.isActionable && signalPlan != null && safetyValidation.approved

    val isOpenChartKey1Snapshot: Boolean
        get() = providerLabel.startsWith("Custom Gemini Key #1") || providerLabel.startsWith("Open Chart", ignoreCase = true)

    val isOpenChartSnapshot: Boolean
        get() = isOpenChartKey1Snapshot || providerLabel.contains("Open Chart", ignoreCase = true)

    fun toTradePlanOrNull(): TradePlan? {
        if (isOpenChartSnapshot) return null
        val p = signalPlan?.takeIf { isApprovedAiSignal } ?: return null
        return TradePlan(
            symbol = symbol,
            direction = if (p.direction == AiDecision.BUY) MarketBias.BULLISH else MarketBias.BEARISH,
            entryZoneLow = p.entryLow,
            entryZoneHigh = p.entryHigh,
            entryMid = p.entryMid,
            stopLoss = p.stopLoss,
            takeProfit = p.takeProfit2,
            takeProfit1 = p.takeProfit1,
            takeProfit2 = p.takeProfit2,
            riskReward = p.calculatedRrTp2,
            riskRewardTp1 = p.calculatedRrTp1,
            riskRewardTp2 = p.calculatedRrTp2,
            invalidationLevel = p.stopLoss,
            timeframe = "${dtf.timeframe}/${etf.timeframe}/${cetf.timeframe}",
            evidence = p.supportingEvidence,
            invalidationReason = p.invalidationCondition
        )
    }
}

enum class WatchlistPairScanState(val label: String) {
    IDLE("Idle"),
    SCANNING("Scanning"),
    WAITING_CLOSE("Await Close"),
    ANALYZED("Analyzed"),
    APPROVED("Approved"),
    SKIPPED("Skipped"),
    ERROR("Error"),
    COOLDOWN("Cooldown")
}

data class WatchlistPairAiStatus(
    val symbol: String,
    val state: WatchlistPairScanState = WatchlistPairScanState.IDLE,
    val decision: AiDecision? = null,
    val detail: String = "",
    val updatedAtMs: Long = 0L
)

data class AutoMonitorStatus(
    val enabled: Boolean = true,
    val marketDataStatus: String = "Connecting",
    val geminiStatus: String = "Ready",
    val monitoredSymbols: List<String> = emptyList(),
    val lastAnalysisTimeMs: Long = 0L,
    val detectedSetupsCount: Int = 0,
    val approvedSignalsCount: Int = 0,
    val rejectedSetupsCount: Int = 0,
    val lastError: String? = null,
    val scanningNow: Boolean = false,
    val pairStatuses: Map<String, WatchlistPairAiStatus> = emptyMap(),
    val cooldownRemainingSec: Long = 0L,
    val lastCompletedScanMs: Long = 0L
)
