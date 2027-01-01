package com.example.data.model

enum class MarketBias(val label: String) {
    BULLISH("Bullish"),
    BEARISH("Bearish"),
    RANGING("Ranging"),
    UNCLEAR("Unclear")
}

enum class SwingType {
    HIGH,
    LOW
}

enum class StructureLabel(val short: String) {
    HH("HH"),
    HL("HL"),
    LH("LH"),
    LL("LL")
}

enum class BreakMethod(val label: String) {
    CANDLE_CLOSE("Candle Close"),
    WICK("Wick Break")
}

enum class StructureTier(val label: String) {
    INTERNAL("Internal"),
    EXTERNAL("External")
}

enum class StructureEventType(val label: String) {
    BOS("BOS"),
    CHOCH("CHOCH"),
    MSS("MSS")
}

enum class MitigationStatus(val label: String) {
    UNMITIGATED("Unmitigated"),
    PARTIAL("Partial"),
    MITIGATED("Mitigated")
}

enum class LiquiditySide(val label: String) {
    BUY_SIDE("BSL"),
    SELL_SIDE("SSL")
}

data class SwingPoint(
    val index: Int,
    val timestampMs: Long,
    val price: Double,
    val type: SwingType,
    val tier: StructureTier,
    val confirmed: Boolean,
    val label: StructureLabel? = null,
    val timeframe: String
)

data class StructureEvent(
    val id: String,
    val type: StructureEventType,
    val direction: MarketBias,
    val tier: StructureTier,
    val levelPrice: Double,
    val breakPrice: Double,
    val breakCandleIndex: Int,
    val brokenSwingIndex: Int,
    val timestampMs: Long,
    val timeframe: String,
    val method: BreakMethod,
    val hasDisplacement: Boolean = false,
    val supportedByFvg: Boolean = false,
    val explanation: String
)

data class FvgZone(
    val id: String,
    val direction: MarketBias,
    val formationIndex: Int,
    val timestampMs: Long,
    val timeframe: String,
    val upper: Double,
    val lower: Double,
    val mitigation: MitigationStatus,
    val mitigationPercent: Double,
    val isInversion: Boolean = false
) {
    val midpoint: Double get() = (upper + lower) / 2.0
    val consequentEncroachment: Double get() = midpoint
    val gapSize: Double get() = (upper - lower).coerceAtLeast(0.0)
}

data class OrderBlock(
    val id: String,
    val direction: MarketBias,
    val originIndex: Int,
    val timestampMs: Long,
    val timeframe: String,
    val upper: Double,
    val lower: Double,
    val relatedBreakId: String,
    val relatedBreakLabel: String,
    val mitigation: MitigationStatus,
    val tapCount: Int = 0,
    val sweptLiquidity: Boolean = false
)

data class RejectionBlock(
    val id: String,
    val direction: MarketBias,
    val originIndex: Int,
    val timestampMs: Long,
    val timeframe: String,
    val upper: Double,
    val lower: Double,
    val wickRatio: Double,
    val mitigation: MitigationStatus
)

data class BreakerBlock(
    val id: String,
    val direction: MarketBias,
    val originIndex: Int,
    val timestampMs: Long,
    val timeframe: String,
    val upper: Double,
    val lower: Double,
    val mitigation: MitigationStatus,
    val sweptBeforeBreak: Boolean = false
)

data class LiquidityLevel(
    val id: String,
    val side: LiquiditySide,
    val price: Double,
    val label: String,
    val timestampMs: Long,
    val equalCount: Int = 1,
    val swept: Boolean = false
)

data class LiquiditySweep(
    val id: String,
    val levelLabel: String,
    val levelPrice: Double,
    val sweepExtreme: Double,
    val direction: MarketBias, // BULLISH sweep = swept SSL then reclaimed up
    val candleIndex: Int,
    val timestampMs: Long,
    val reclaimed: Boolean,
    val method: BreakMethod,
    val explanation: String
)

data class PremiumDiscountRange(
    val swingHigh: Double,
    val swingLow: Double,
    val highTimeMs: Long,
    val lowTimeMs: Long,
    val currentPrice: Double,
    val tier: StructureTier,
    val swingHighIndex: Int = -1,
    val swingLowIndex: Int = -1,
    val highConfirmed: Boolean = true,
    val lowConfirmed: Boolean = true,
    val timeframe: String = "",
    val biasContext: MarketBias = MarketBias.UNCLEAR,
    val invalidated: Boolean = false
) {
    val isValidBounds: Boolean
        get() = swingHigh.isFinite() &&
            swingLow.isFinite() &&
            swingLow > 0.0 &&
            swingHigh > swingLow &&
            (swingHigh - swingLow) > 1e-9

    val equilibrium: Double get() = (swingHigh + swingLow) / 2.0
    val verifiedEquilibrium: Double get() = equilibrium

    val rawRangePercent: Double
        get() {
            val span = swingHigh - swingLow
            if (!span.isFinite() || span <= 1e-9 || !currentPrice.isFinite()) return 50.0
            return (currentPrice - swingLow) / span * 100.0
        }

    val rangePercent: Double
        get() = rawRangePercent.coerceIn(0.0, 100.0)

    val zoneLabel: String
        get() = when {
            rawRangePercent > 50.0 -> "Premium"
            rawRangePercent < 50.0 -> "Discount"
            else -> "Equilibrium"
        }

    /** True when price sits in the institutional Optimal Trade Entry pocket (61.8%–79% retracement) for the given directional bias. */
    fun isInOteFor(bias: MarketBias): Boolean = when (bias) {
        MarketBias.BULLISH -> rawRangePercent in 21.0..38.2
        MarketBias.BEARISH -> rawRangePercent in 61.8..79.0
        else -> false
    }
    val oteLabel: String?
        get() = when {
            rawRangePercent in 21.0..38.2 -> "Bullish OTE (61.8%–79% retrace)"
            rawRangePercent in 61.8..79.0 -> "Bearish OTE (61.8%–79% retrace)"
            else -> null
        }
}

data class DisplacementEvent(
    val candleIndex: Int,
    val timestampMs: Long,
    val direction: MarketBias,
    val bodyRatio: Double,
    val atrMultiple: Double
)

data class SmcConfig(
    val externalLeftBars: Int = 4,
    val externalRightBars: Int = 4,
    val internalLeftBars: Int = 2,
    val internalRightBars: Int = 2,
    val breakMethod: BreakMethod = BreakMethod.CANDLE_CLOSE,
    val sweepMethod: BreakMethod = BreakMethod.CANDLE_CLOSE,
    val equalLevelTolerancePct: Double = 0.08,
    val minFvgPct: Double = 0.02,
    val displacementAtrMultiple: Double = 1.4
)

data class StrongWeakLevel(
    val price: Double,
    val timestampMs: Long,
    val isHigh: Boolean,
    val isStrong: Boolean,
    val timeframe: String
) {
    val label: String
        get() = when {
            isHigh && isStrong -> "External Strong High"
            isHigh && !isStrong -> "External Weak High"
            !isHigh && isStrong -> "External Strong Low"
            else -> "External Weak Low"
        }
}

data class SmcAnalysisResult(
    val symbol: String,
    val timeframe: String,
    val analyzedAtMs: Long,
    val lastCandleTimeMs: Long,
    val currentPrice: Double,
    val bias: MarketBias,
    val externalSwings: List<SwingPoint>,
    val internalSwings: List<SwingPoint>,
    val structureEvents: List<StructureEvent>,
    val fvgs: List<FvgZone>,
    val orderBlocks: List<OrderBlock>,
    val rejectionBlocks: List<RejectionBlock> = emptyList(),
    val breakerBlocks: List<BreakerBlock> = emptyList(),
    val liquidityLevels: List<LiquidityLevel>,
    val sweeps: List<LiquiditySweep>,
    val premiumDiscount: PremiumDiscountRange?,
    val displacements: List<DisplacementEvent>,
    val consolidation: Boolean,
    val summaryExplanation: String,
    val atrValue: Double = 0.0,
    val lastClosedCandleIndex: Int = 0,
    val strongWeakLevels: List<StrongWeakLevel> = emptyList()
) {
    val latestBos: StructureEvent? get() = structureEvents.lastOrNull {
        it.tier == StructureTier.EXTERNAL && it.type == StructureEventType.BOS
    }
    val latestChoch: StructureEvent? get() = structureEvents.lastOrNull {
        it.tier == StructureTier.EXTERNAL && it.type == StructureEventType.CHOCH
    }
    val latestMss: StructureEvent? get() = structureEvents.lastOrNull {
        it.tier == StructureTier.EXTERNAL && it.type == StructureEventType.MSS
    }
    val lastConfirmedSwingHigh: SwingPoint? get() = externalSwings.lastOrNull { it.type == SwingType.HIGH && it.confirmed }
    val lastConfirmedSwingLow: SwingPoint? get() = externalSwings.lastOrNull { it.type == SwingType.LOW && it.confirmed }
    val unmitigatedFvgs: List<FvgZone> get() = fvgs.filter { it.mitigation != MitigationStatus.MITIGATED }
    val activeOrderBlocks: List<OrderBlock> get() = orderBlocks.filter { it.mitigation != MitigationStatus.MITIGATED }
    val activeRejectionBlocks: List<RejectionBlock> get() = rejectionBlocks.filter { it.mitigation != MitigationStatus.MITIGATED }
    val activeBreakerBlocks: List<BreakerBlock> get() = breakerBlocks.filter { it.mitigation != MitigationStatus.MITIGATED }

    /**
     * Most recent confirmed external swings with HH/HL/LH/LL labels, oldest to newest.
     */
    val recentLabeledSwings: List<SwingPoint>
        get() = externalSwings.filter { it.confirmed && it.label != null }.takeLast(4)

    /**
     * Human-readable swing sequence string, e.g. "HL → HH → HL → HH" or "LH → LL".
     */
    val swingSequenceSummary: String
        get() = if (recentLabeledSwings.isEmpty()) "No confirmed HH/HL/LH/LL sequence"
        else recentLabeledSwings.joinToString(" → ") { it.label!!.short }

    /**
     * Bias strictly derived from the latest confirmed external swing high & low labels:
     * HH + HL => BULLISH, LH + LL => BEARISH, otherwise RANGING/UNCLEAR.
     */
    val swingSequenceBias: MarketBias
        get() {
            val lastHigh = externalSwings.lastOrNull { it.confirmed && it.type == SwingType.HIGH && it.label != null }?.label
            val lastLow = externalSwings.lastOrNull { it.confirmed && it.type == SwingType.LOW && it.label != null }?.label
            return when {
                lastHigh == StructureLabel.HH && lastLow == StructureLabel.HL -> MarketBias.BULLISH
                lastHigh == StructureLabel.LH && lastLow == StructureLabel.LL -> MarketBias.BEARISH
                lastHigh == StructureLabel.HH && lastLow == StructureLabel.LL -> MarketBias.RANGING
                lastHigh == StructureLabel.LH && lastLow == StructureLabel.HL -> MarketBias.RANGING
                else -> MarketBias.UNCLEAR
            }
        }
}

data class SessionLevelSet(
    val asianHigh: Double? = null,
    val asianLow: Double? = null,
    val londonHigh: Double? = null,
    val londonLow: Double? = null,
    val newYorkHigh: Double? = null,
    val newYorkLow: Double? = null,
    val previousDayHigh: Double? = null,
    val previousDayLow: Double? = null,
    val previousWeekHigh: Double? = null,
    val previousWeekLow: Double? = null
)
