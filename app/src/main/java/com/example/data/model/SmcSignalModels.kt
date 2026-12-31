package com.example.data.model

/**
 * Strictly three timeframe roles matching the LK_FX top-down SMC strategy.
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

enum class SignalDecision(val label: String) {
    BUY("BUY"),
    SELL("SELL"),
    WAIT("WAIT"),
    NO_TRADE("NO TRADE");

    val isActionable: Boolean get() = this == BUY || this == SELL

    companion object {
        fun fromRaw(raw: String): SignalDecision = when (raw.trim().uppercase()) {
            "BUY", "LONG" -> BUY
            "SELL", "SHORT" -> SELL
            "WAIT" -> WAIT
            else -> NO_TRADE
        }
    }
}

enum class PdArrayType(val label: String) {
    ORDER_BLOCK("OB"),
    FVG("FVG"),
    INVERSION_FVG("IFVG"),
    BREAKER_BLOCK("BB"),
    REJECTION_BLOCK("RB")
}

enum class PdArrayZoneClass(val label: String) {
    DISCOUNT("Discount"),
    PREMIUM("Premium"),
    EQUILIBRIUM("At 50% Equilibrium"),
    CROSSING_EQUILIBRIUM("Crossing 50% Equilibrium")
}

/**
 * Represents a higher-timeframe (DTF or ETF) PD array eligible for CETF interaction.
 * CETF-local PD arrays are NEVER accepted as the qualifying HTF POI.
 */
data class HtfPdArrayRef(
    val id: String,
    val type: PdArrayType,
    val sourceRole: TimeframeRole, // strictly DTF or ETF
    val timeframe: String,
    val direction: MarketBias,
    val lower: Double,
    val upper: Double,
    val timestampMs: Long,
    val mitigation: MitigationStatus,
    val zoneClassification: PdArrayZoneClass? = null,
    val etfEquilibrium: Double? = null,
    val etfSwingHigh: Double? = null,
    val etfSwingLow: Double? = null
) {
    val midpoint: Double get() = (lower + upper) / 2.0
    val isHigherTimeframe: Boolean get() = sourceRole == TimeframeRole.DTF || sourceRole == TimeframeRole.ETF
}

data class PdArrayInteraction(
    val pdArray: HtfPdArrayRef,
    val candleIndex: Int,
    val candleTimestampMs: Long,
    val candleLow: Double,
    val candleHigh: Double,
    val candleClose: Double
)

data class SignalTimeframeSummary(
    val role: TimeframeRole,
    val timeframe: String,
    val bias: MarketBias,
    val swingSequence: String,
    val summary: String,
    val latestEventType: StructureEventType? = null,
    val latestEventDirection: MarketBias? = null,
    val latestEventTimestampMs: Long? = null,
    val keyEvidence: List<String> = emptyList()
)

data class SmcSignalPlan(
    val symbol: String,
    val direction: SignalDecision, // BUY or SELL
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
    val explanation: String,
    val atrBuffer: Double = 0.0,
    val spreadWarning: String? = null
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

enum class SignalLifecycleStatus(val label: String) {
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

enum class VerificationStatus(val label: String) {
    VERIFIED("Verified"),
    INVALID_OR_MISMATCH("Invalid / Mismatch"),
    MISSING("Missing")
}

data class PdDrawGeometryVerification(
    val valid: Boolean,
    val highY: Float,
    val eqY: Float,
    val lowY: Float,
    val eqMidpointErrorPx: Float,
    val detail: String
)

data class EtfRangeVerificationReport(
    val symbol: String,
    val expectedEtfTimeframe: String,
    val actualRangeTimeframe: String,
    val expectedBias: MarketBias,
    val status: VerificationStatus,
    val swingHighPrice: Double? = null,
    val swingHighTimeMs: Long? = null,
    val swingHighIndex: Int? = null,
    val swingHighConfirmed: Boolean = false,
    val swingLowPrice: Double? = null,
    val swingLowTimeMs: Long? = null,
    val swingLowIndex: Int? = null,
    val swingLowConfirmed: Boolean = false,
    val chronologicalOrderValid: Boolean = false,
    val activeLegValid: Boolean = false,
    val invalidated: Boolean = false,
    val timeframeMatchValid: Boolean = false,
    val calculatedRangeHigh: Double? = null,
    val calculatedRangeLow: Double? = null,
    val displayedRangeHigh: Double? = null,
    val displayedRangeLow: Double? = null,
    val calculatedEq50: Double? = null,
    val displayedEq50: Double? = null,
    val eqDifference: Double? = null,
    val eqTolerance: Double = 0.0,
    val eqMathValid: Boolean = false,
    val eqDisplayedMatchValid: Boolean = false,
    val premiumZoneLow: Double? = null,
    val premiumZoneHigh: Double? = null,
    val discountZoneLow: Double? = null,
    val discountZoneHigh: Double? = null,
    val rangeMatchesChart: Boolean = false,
    val drawGeometry: PdDrawGeometryVerification? = null,
    val failureReasons: List<String> = emptyList()
) {
    val isVerified: Boolean get() = status == VerificationStatus.VERIFIED && failureReasons.isEmpty()
}

data class SignalDiagnosticReport(
    val symbol: String,
    val dtfTimeframe: String,
    val dtfBias: MarketBias,
    val etfTimeframe: String,
    val etfBias: MarketBias,
    val cetfTimeframe: String,
    val cetfBias: MarketBias,
    val rangeStatus: VerificationStatus,
    val eqStatus: VerificationStatus,
    val rangeVerification: EtfRangeVerificationReport,
    val candidatePdArrayType: String? = null,
    val candidatePdArrayLower: Double? = null,
    val candidatePdArrayUpper: Double? = null,
    val candidatePdArrayZoneClass: PdArrayZoneClass? = null,
    val cetfConfirmationType: StructureEventType? = null,
    val cetfConfirmationTimestampMs: Long? = null,
    val cetfInteractedInsideArray: Boolean = false,
    val finalDecision: SignalDecision,
    val auditSummary: String,
    val failureReasons: List<String> = emptyList()
)

/**
 * Complete output of the single unified deterministic 3-TF SMC decision engine
 * (DTF -> ETF -> CETF). Used identically across open chart, scanner, foreground service,
 * and background worker.
 */
data class SmcSignalSnapshot(
    val id: String,
    val eventKey: String,
    val symbol: String,
    val generatedAtMs: Long,
    val expiresAtMs: Long,
    val candleFingerprint: String,
    val dtf: SignalTimeframeSummary,
    val etf: SignalTimeframeSummary,
    val cetf: SignalTimeframeSummary,
    val decision: SignalDecision,
    val summaryExplanation: String,
    val htfPdArrayInteraction: PdArrayInteraction? = null,
    val etfDealingRange: PremiumDiscountRange? = null,
    val confirmationEventType: StructureEventType? = null,
    val confirmationEventTimestampMs: Long? = null,
    val supportingEvidence: List<String> = emptyList(),
    val conflictingEvidence: List<String> = emptyList(),
    val missingConfirmations: List<String> = emptyList(),
    val rejectionReasons: List<String> = emptyList(),
    val invalidatingConditions: List<String> = emptyList(),
    val signalPlan: SmcSignalPlan? = null,
    val safetyValidation: SafetyValidationResult,
    val lifecycleStatus: SignalLifecycleStatus = if (safetyValidation.approved && signalPlan != null) {
        SignalLifecycleStatus.WAITING_FOR_ENTRY
    } else {
        SignalLifecycleStatus.REJECTED
    },
    val lastOutcomePrice: Double? = null,
    val lastOutcomeAtMs: Long? = null,
    val etfVerification: EtfRangeVerificationReport? = null,
    val diagnosticReport: SignalDiagnosticReport? = null
) {
    val isApprovedSignal: Boolean
        get() = decision.isActionable && signalPlan != null && safetyValidation.approved

    fun toTradePlanOrNull(): TradePlan? {
        val p = signalPlan?.takeIf { isApprovedSignal } ?: return null
        return TradePlan(
            symbol = symbol,
            direction = if (p.direction == SignalDecision.BUY) MarketBias.BULLISH else MarketBias.BEARISH,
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
            invalidationReason = p.invalidationCondition,
            atrBuffer = p.atrBuffer,
            spreadWarning = p.spreadWarning
        )
    }
}

enum class WatchlistPairScanState(val label: String) {
    IDLE("Idle"),
    SCANNING("Scanning"),
    WAITING_CLOSE("Await Close"),
    WAITING_SETUP("Waiting"),
    APPROVED("Approved"),
    REJECTED("Rejected"),
    SKIPPED("Skipped"),
    ERROR("Error")
}

data class WatchlistPairStatus(
    val symbol: String,
    val state: WatchlistPairScanState = WatchlistPairScanState.IDLE,
    val decision: SignalDecision? = null,
    val detail: String = "",
    val isAutoManaged: Boolean = false,
    val updatedAtMs: Long = 0L
)

data class AutoMonitorStatus(
    val enabled: Boolean = true,
    val marketDataStatus: String = "Connecting",
    val engineStatus: String = "Ready",
    val monitoredSymbols: List<String> = emptyList(),
    val lastAnalysisTimeMs: Long = 0L,
    val detectedSetupsCount: Int = 0,
    val approvedSignalsCount: Int = 0,
    val rejectedSetupsCount: Int = 0,
    val lastError: String? = null,
    val scanningNow: Boolean = false,
    val pairStatuses: Map<String, WatchlistPairStatus> = emptyMap(),
    val lastCompletedScanMs: Long = 0L
)

/**
 * User-editable configuration for the Live Quote & Spread Guard safety check.
 * Allows adjusting spread-to-risk %, quote freshness threshold, blocking enforcement,
 * and per-symbol or default custom spread overrides (e.g., when a feed estimates synthetic spread).
 */
data class SpreadGuardConfig(
    val enabled: Boolean = true,
    val maxSpreadToRiskPct: Double = 25.0,
    val maxQuoteAgeSec: Int = 120,
    val useCustomSpread: Boolean = false,
    val defaultCustomSpread: Double = 0.0,
    val customSpreadBySymbol: Map<String, Double> = emptyMap()
) {
    val effectiveMaxSpreadRatio: Double
        get() = (maxSpreadToRiskPct / 100.0).coerceIn(0.05, 5.0)

    val effectiveMaxQuoteAgeMs: Long
        get() = maxQuoteAgeSec.coerceIn(10, 3600) * 1000L

    fun customSpreadFor(symbol: String): Double? {
        if (!useCustomSpread) return null
        val key = symbol.trim().uppercase()
        val symVal = customSpreadBySymbol[key]?.takeIf { it.isFinite() && it > 0.0 }
        return symVal ?: defaultCustomSpread.takeIf { it.isFinite() && it > 0.0 }
    }

    fun cacheSignature(): String {
        val mapStr = customSpreadBySymbol.entries
            .sortedBy { it.key }
            .joinToString(",") { "${it.key}=${it.value}" }
        return "$enabled|$maxSpreadToRiskPct|$maxQuoteAgeSec|$useCustomSpread|$defaultCustomSpread|$mapStr"
    }
}

