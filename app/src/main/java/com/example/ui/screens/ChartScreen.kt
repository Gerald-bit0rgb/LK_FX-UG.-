package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.AddAlert
import androidx.compose.material.icons.outlined.BookmarkAdd
import androidx.compose.material.icons.outlined.Calculate
import androidx.compose.material.icons.outlined.CenterFocusStrong
import androidx.compose.material.icons.outlined.CloseFullscreen
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.OpenInFull
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.FormatUtils
import com.example.core.TimeUtils
import com.example.core.TradeCopyHelper
import com.example.data.local.ChartOverlaySettings
import com.example.data.model.AiChartAnnotation
import com.example.data.model.Candle
import com.example.data.model.DrawingType
import com.example.data.model.FeedStatus
import com.example.data.model.JournalTrade
import com.example.data.model.MarketBias
import com.example.data.model.PriceAlert
import com.example.data.model.SavedDrawing
import com.example.data.model.SessionLevelSet
import com.example.data.model.SmcAnalysisResult
import com.example.data.model.SupportedInstruments
import com.example.data.model.Timeframe
import com.example.data.model.TradePlan
import com.example.domain.engine.TradeLifecycleEngine
import com.example.ui.components.BiasBadge
import com.example.ui.components.CopyablePriceCell
import com.example.ui.components.ErrorStateView
import com.example.ui.components.FeedStatusBadge
import com.example.ui.components.InteractiveCandlestickChart
import com.example.ui.components.LoadingStateView
import com.example.ui.components.QuickPriceAlertDialog
import com.example.ui.components.StatusPill
import com.example.ui.components.buildJournalTradeFromPlan
import com.example.ui.theme.AmberContainer
import com.example.ui.theme.AmberWarn
import com.example.ui.theme.BearishRed
import com.example.ui.theme.BearishRedMuted
import com.example.ui.theme.BullishGreen
import com.example.ui.theme.BullishGreenMuted
import com.example.ui.theme.CyanContainer
import com.example.ui.theme.CyanInfo
import com.example.ui.theme.EmeraldContainer
import com.example.ui.theme.EmeraldPrimary
import com.example.ui.theme.GoldAccent
import com.example.ui.theme.MonoPriceSmall
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianSurface
import com.example.ui.theme.ObsidianSurfaceVariant
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.TextTertiary
import com.example.ui.viewmodel.MarketUiState

enum class DualChartViewMode {
    DUAL,
    DIRECTION_ONLY,
    ENTRY_ONLY
}

@Composable
fun ChartScreen(
    state: MarketUiState,
    tzId: String,
    overlays: ChartOverlaySettings,
    savedDrawings: List<SavedDrawing>,
    watchlistSymbols: Set<String> = emptySet(),
    defaultBalance: Double = 10_000.0,
    defaultRiskPct: Double = 1.0,
    onSelectSymbol: (String) -> Unit,
    onSelectTimeframe: (Timeframe) -> Unit,
    onSelectDirectionTimeframe: (Timeframe) -> Unit = {},
    onSyncChartsToMtf: () -> Unit = {},
    onRefresh: () -> Unit,
    onUpdateOverlays: (ChartOverlaySettings) -> Unit,
    onSaveDrawing: (SavedDrawing) -> Unit,
    onDeleteDrawing: (String) -> Unit,
    onToggleWatchlist: (String) -> Unit = {},
    onAddAlert: (PriceAlert) -> Unit = {},
    onLogSignalToJournal: (JournalTrade) -> Unit = {},
    onSendToRiskCalc: (symbol: String, direction: MarketBias, entry: Double, sl: Double, tp: Double) -> Unit = { _, _, _, _, _ -> }
) {
    var symbolMenuOpen by remember { mutableStateOf(false) }
    var layersOpen by remember { mutableStateOf(false) }
    var drawingsDialogOpen by remember { mutableStateOf(false) }
    var alertDialogOpen by remember { mutableStateOf(false) }
    var magnetEnabled by remember { mutableStateOf(true) }
    var chartResetCounter by remember { mutableIntStateOf(0) }
    var activeTool by remember { mutableStateOf<DrawingType?>(null) }
    var hoveredDirCandle by remember { mutableStateOf<Candle?>(null) }
    var hoveredEntryCandle by remember { mutableStateOf<Candle?>(null) }
    var viewMode by remember { mutableStateOf(DualChartViewMode.DUAL) }
    var signalExpanded by remember { mutableStateOf(false) }
    var selectedAnnotation by remember { mutableStateOf<AiChartAnnotation?>(null) }

    val aiAnnotationsForSymbol = remember(state.aiSmcSnapshotsBySymbol, state.aiSmcSnapshot, state.selectedSymbol) {
        val snap = state.aiSmcSnapshotsBySymbol[state.selectedSymbol.uppercase()]
            ?: state.aiSmcSnapshot?.takeIf { it.symbol.equals(state.selectedSymbol, ignoreCase = true) }
        snap?.allAnnotations.orEmpty()
    }

    val isWatched = state.selectedSymbol in watchlistSymbols
    val mtfMatch = state.mtfResult?.takeIf { it.symbol.equals(state.selectedSymbol, ignoreCase = true) }
    val activePlan = if (mtfMatch != null) mtfMatch.tradePlan else state.chartSignalPlan
    val lotBadge = remember(activePlan, state.selectedSymbol, defaultBalance, defaultRiskPct, state.quotes) {
        activePlan?.let {
            TradeLifecycleEngine.formatLotBadge(state.selectedSymbol, it, defaultBalance, defaultRiskPct, state.quotes)
        }
    }
    val newsWarning = remember(state.selectedSymbol, state.calendarEvents) {
        TradeLifecycleEngine.findUpcomingNewsWarning(state.selectedSymbol, state.calendarEvents)
    }
    val signalBadgeText = when {
        mtfMatch?.tradePlan != null -> "MTF ${mtfMatch.status.label.uppercase()}"
        mtfMatch == null && state.chartSignalPlan != null -> "CHART ${state.selectedTimeframe.code}"
        else -> null
    }

    val dirDrawings = savedDrawings.filter {
        it.symbol.equals(state.selectedSymbol, true) && it.timeframe == state.directionTimeframe.code
    }
    val entryDrawings = savedDrawings.filter {
        it.symbol.equals(state.selectedSymbol, true) && it.timeframe == state.selectedTimeframe.code
    }
    val allActiveDrawings = remember(dirDrawings, entryDrawings) {
        (dirDrawings + entryDrawings).distinctBy { it.id }
    }

    val dirBias = state.directionSmcResult?.bias ?: MarketBias.UNCLEAR
    val entryBias = state.smcResult?.bias ?: MarketBias.UNCLEAR
    val (alignText, alignColor, alignBg) = when {
        (dirBias == MarketBias.BULLISH || dirBias == MarketBias.BEARISH) && dirBias == entryBias ->
            Triple("ALIGNED ${dirBias.label.uppercase()} (${state.directionTimeframe.code}+${state.selectedTimeframe.code})", BullishGreen, BullishGreenMuted)
        (dirBias == MarketBias.BULLISH && entryBias == MarketBias.BEARISH) ||
            (dirBias == MarketBias.BEARISH && entryBias == MarketBias.BULLISH) ->
            Triple("CONFLICT: ${state.directionTimeframe.code} ${dirBias.label} vs ${state.selectedTimeframe.code} ${entryBias.label} (Await CHOCH)", AmberWarn, AmberContainer)
        else ->
            Triple("${state.directionTimeframe.code}: ${dirBias.label} · ${state.selectedTimeframe.code}: ${entryBias.label}", CyanInfo, CyanContainer)
    }

    val handleSaveDrawing: (Timeframe, DrawingType, Double, Long, Double?, Long?) -> Unit = { tf, type, p1, t1, p2, t2 ->
        onSaveDrawing(
            SavedDrawing(
                symbol = state.selectedSymbol,
                timeframe = tf.code,
                drawingType = type.name,
                price1 = p1,
                time1Ms = t1,
                price2 = p2,
                time2Ms = t2,
                colorHex = when (type) {
                    DrawingType.HORIZONTAL_LINE -> 0xFF38BDF8
                    DrawingType.TRENDLINE -> 0xFFF2C94C
                    DrawingType.RECTANGLE -> 0xFF818CF8
                    DrawingType.FIBONACCI -> 0xFFF59E0B
                },
                label = "[${tf.code}] ${type.label} ${FormatUtils.formatPrice(p1, state.selectedSymbol)}"
            )
        )
        activeTool = null
    }

    Column(modifier = Modifier.fillMaxSize().background(ObsidianBg)) {
        // Top Instrument & Action Toolbar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(ObsidianSurface)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Box {
                Surface(
                    onClick = { symbolMenuOpen = true },
                    shape = RoundedCornerShape(10.dp),
                    color = ObsidianSurfaceVariant,
                    modifier = Modifier
                        .height(48.dp)
                        .border(1.dp, ObsidianBorder, RoundedCornerShape(10.dp))
                        .testTag("chart_symbol_picker")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                text = state.selectedSymbol,
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                maxLines = 1
                            )
                            val activeProv = com.example.ui.components.formatActiveProviderLabel(
                                symbol = state.selectedSymbol,
                                defaultProviderName = state.selectedInstrument.provider.displayName,
                                quote = state.selectedQuote
                            ).substringAfter("— ").trim()
                            Text(
                                text = activeProv,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (com.example.ui.components.isLiveProviderHighlight(state.selectedQuote)) BullishGreen else TextTertiary,
                                maxLines = 1
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                        FeedStatusBadge(
                            status = state.selectedQuote?.feedStatus ?: FeedStatus.CONNECTING,
                            wsLive = state.wsConnected || state.directionWsConnected,
                            connectionStatus = state.selectedQuote?.connectionStatus
                        )
                    }
                }
                DropdownMenu(expanded = symbolMenuOpen, onDismissRequest = { symbolMenuOpen = false }) {
                    SupportedInstruments.list.forEach { inst ->
                        val q = state.quotes[inst.symbol]
                        DropdownMenuItem(
                            text = {
                                Text(
                                    com.example.ui.components.formatActiveProviderLabel(
                                        symbol = inst.symbol,
                                        defaultProviderName = inst.provider.displayName,
                                        quote = q
                                    )
                                )
                            },
                            onClick = {
                                symbolMenuOpen = false
                                onSelectSymbol(inst.symbol)
                            }
                        )
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = { onToggleWatchlist(state.selectedSymbol) },
                    modifier = Modifier.testTag("chart_watchlist_toggle")
                ) {
                    Icon(
                        imageVector = if (isWatched) Icons.Filled.Star else Icons.Outlined.StarOutline,
                        contentDescription = if (isWatched) "Remove from signal watchlist" else "Add to signal watchlist",
                        tint = if (isWatched) GoldAccent else TextSecondary
                    )
                }
                Box {
                    IconButton(onClick = { layersOpen = true }, modifier = Modifier.testTag("chart_layers_button")) {
                        Icon(Icons.Outlined.Layers, contentDescription = "SMC Overlay Layers", tint = CyanInfo)
                    }
                    DropdownMenu(expanded = layersOpen, onDismissRequest = { layersOpen = false }) {
                        OverlayToggleItem("AI Drawings (Master)", overlays.showAiAnnotations) { onUpdateOverlays(overlays.copy(showAiAnnotations = it)) }
                        OverlayToggleItem("AI DTF (${state.mtfConfig.directionTf.code})", overlays.showAiDtf) { onUpdateOverlays(overlays.copy(showAiDtf = it)) }
                        OverlayToggleItem("AI ETF (${state.mtfConfig.middleTf.code})", overlays.showAiEtf) { onUpdateOverlays(overlays.copy(showAiEtf = it)) }
                        OverlayToggleItem("AI CETF (${state.mtfConfig.entryTf.code})", overlays.showAiCetf) { onUpdateOverlays(overlays.copy(showAiCetf = it)) }
                        OverlayToggleItem("AI Swings (HH/HL/LH/LL)", overlays.showAiSwings) { onUpdateOverlays(overlays.copy(showAiSwings = it)) }
                        OverlayToggleItem("AI BOS / CHOCH / MSS", overlays.showAiBosChoch) { onUpdateOverlays(overlays.copy(showAiBosChoch = it)) }
                        OverlayToggleItem("AI Liquidity (BSL/SSL/Sweeps)", overlays.showAiLiquidity) { onUpdateOverlays(overlays.copy(showAiLiquidity = it)) }
                        OverlayToggleItem("AI Order Blocks", overlays.showAiOrderBlocks) { onUpdateOverlays(overlays.copy(showAiOrderBlocks = it)) }
                        OverlayToggleItem("AI Fair Value Gaps", overlays.showAiFvgs) { onUpdateOverlays(overlays.copy(showAiFvgs = it)) }
                        OverlayToggleItem("AI Premium / Discount / EQ", overlays.showAiPremiumDiscount) { onUpdateOverlays(overlays.copy(showAiPremiumDiscount = it)) }
                        HorizontalDivider(color = ObsidianBorder)
                        OverlayToggleItem("Volume", overlays.showVolume) { onUpdateOverlays(overlays.copy(showVolume = it)) }
                        OverlayToggleItem("Diagnostic Structure", overlays.showStructure) { onUpdateOverlays(overlays.copy(showStructure = it)) }
                        OverlayToggleItem("Diagnostic Swings", overlays.showSwings) { onUpdateOverlays(overlays.copy(showSwings = it)) }
                        OverlayToggleItem("Diagnostic FVGs", overlays.showFvg) { onUpdateOverlays(overlays.copy(showFvg = it)) }
                        OverlayToggleItem("Diagnostic Order Blocks", overlays.showOrderBlocks) { onUpdateOverlays(overlays.copy(showOrderBlocks = it)) }
                        OverlayToggleItem("Rejection Blocks (RB)", overlays.showRejectionBlocks) { onUpdateOverlays(overlays.copy(showRejectionBlocks = it)) }
                        OverlayToggleItem("Breaker Blocks (BB)", overlays.showBreakerBlocks) { onUpdateOverlays(overlays.copy(showBreakerBlocks = it)) }
                        OverlayToggleItem("Diagnostic Liquidity", overlays.showLiquidity) { onUpdateOverlays(overlays.copy(showLiquidity = it)) }
                        OverlayToggleItem("Diagnostic P/D", overlays.showPremiumDiscount) { onUpdateOverlays(overlays.copy(showPremiumDiscount = it)) }
                        OverlayToggleItem("Session H/L, PDH/PDL & PWH/PWL", overlays.showSessionLevels) { onUpdateOverlays(overlays.copy(showSessionLevels = it)) }
                    }
                }
                IconButton(
                    onClick = { alertDialogOpen = true },
                    modifier = Modifier.testTag("chart_quick_alert_button")
                ) {
                    Icon(Icons.Outlined.AddAlert, contentDescription = "Set price alert", tint = GoldAccent)
                }
                IconButton(
                    onClick = {
                        chartResetCounter++
                        hoveredDirCandle = null
                        hoveredEntryCandle = null
                    },
                    modifier = Modifier.testTag("chart_reset_zoom")
                ) {
                    Icon(Icons.Outlined.CenterFocusStrong, contentDescription = "Reset zoom on both charts", tint = TextSecondary)
                }
                IconButton(onClick = onRefresh, modifier = Modifier.testTag("chart_refresh_button")) {
                    Icon(Icons.Outlined.Refresh, contentDescription = "Refresh both charts", tint = TextSecondary)
                }
            }
        }

        // Dual Chart Mode Switcher & HTF/LTF Alignment Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(ObsidianSurface)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 10.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilterChip(
                selected = viewMode == DualChartViewMode.DUAL,
                onClick = { viewMode = DualChartViewMode.DUAL },
                label = { Text("Dual Live", style = MaterialTheme.typography.labelSmall) },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = EmeraldContainer,
                    selectedLabelColor = EmeraldPrimary
                ),
                modifier = Modifier.height(48.dp).testTag("chart_mode_dual")
            )
            FilterChip(
                selected = viewMode == DualChartViewMode.DIRECTION_ONLY,
                onClick = { viewMode = DualChartViewMode.DIRECTION_ONLY },
                label = { Text("Dir ${state.directionTimeframe.code}", style = MaterialTheme.typography.labelSmall) },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = CyanContainer,
                    selectedLabelColor = CyanInfo
                ),
                modifier = Modifier.height(48.dp).testTag("chart_mode_dir")
            )
            FilterChip(
                selected = viewMode == DualChartViewMode.ENTRY_ONLY,
                onClick = { viewMode = DualChartViewMode.ENTRY_ONLY },
                label = { Text("Entry ${state.selectedTimeframe.code}", style = MaterialTheme.typography.labelSmall) },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = EmeraldContainer,
                    selectedLabelColor = EmeraldPrimary
                ),
                modifier = Modifier.height(48.dp).testTag("chart_mode_entry")
            )
            val alreadySynced = state.directionTimeframe == state.mtfConfig.directionTf &&
                state.selectedTimeframe == state.mtfConfig.entryTf
            FilterChip(
                selected = alreadySynced,
                onClick = onSyncChartsToMtf,
                label = { Text("MTF ${state.mtfConfig.directionTf.code}/${state.mtfConfig.entryTf.code}", style = MaterialTheme.typography.labelSmall) },
                modifier = Modifier.height(48.dp).testTag("chart_sync_mtf")
            )
            StatusPill(text = alignText, color = alignColor, backgroundColor = alignBg)
        }

        // Collapsible Active Signal Strip (keeps maximum vertical room for both live charts)
        if (activePlan != null) {
            val context = LocalContext.current
            val haptic = LocalHapticFeedback.current
            val isBuy = activePlan.direction == MarketBias.BULLISH
            val accent = if (isBuy) BullishGreen else BearishRed
            val bg = if (isBuy) BullishGreenMuted else BearishRedMuted
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ObsidianSurface)
                    .border(1.dp, accent.copy(alpha = 0.45f))
                    .padding(horizontal = 10.dp, vertical = 4.dp)
                    .testTag("chart_signal_banner")
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        StatusPill(
                            text = if (isBuy) "BUY" else "SELL",
                            color = accent,
                            backgroundColor = bg,
                            showDot = true
                        )
                        if (signalBadgeText != null) {
                            StatusPill(
                                text = signalBadgeText,
                                color = CyanInfo,
                                backgroundColor = ObsidianSurfaceVariant
                            )
                        }
                        Text(
                            text = "R:R ${FormatUtils.formatRatio(activePlan.riskRewardTp2)}" +
                                (lotBadge?.let { " · $it" } ?: ""),
                            style = MonoPriceSmall.copy(fontWeight = FontWeight.Bold),
                            color = accent,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                TradeCopyHelper.copyFullSignal(context, state.selectedSymbol, activePlan)
                            },
                            modifier = Modifier.testTag("chart_copy_full_signal")
                        ) {
                            Icon(
                                Icons.Outlined.ContentCopy,
                                contentDescription = "Copy full signal",
                                tint = CyanInfo,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        IconButton(
                            onClick = { signalExpanded = !signalExpanded },
                            modifier = Modifier.testTag("chart_toggle_signal_details")
                        ) {
                            Icon(
                                if (signalExpanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                                contentDescription = if (signalExpanded) "Collapse signal levels" else "Expand signal levels",
                                tint = TextSecondary
                            )
                        }
                    }
                }
                if (signalExpanded) {
                    val warnMsg = newsWarning ?: activePlan.spreadWarning
                    if (warnMsg != null) {
                        Text(
                            text = warnMsg,
                            style = MaterialTheme.typography.labelSmall,
                            color = AmberWarn,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(bottom = 4.dp)
                        )
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        CopyablePriceCell("Entry", FormatUtils.formatPrice(activePlan.entryMid, state.selectedSymbol), GoldAccent, Modifier.weight(1f), tag = "copy_chart_entry")
                        CopyablePriceCell("SL", FormatUtils.formatPrice(activePlan.stopLoss, state.selectedSymbol), BearishRed, Modifier.weight(1f), tag = "copy_chart_sl")
                        CopyablePriceCell("TP1", FormatUtils.formatPrice(activePlan.takeProfit1, state.selectedSymbol), CyanInfo, Modifier.weight(1f), tag = "copy_chart_tp1")
                        CopyablePriceCell("TP2", FormatUtils.formatPrice(activePlan.takeProfit2, state.selectedSymbol), BullishGreen, Modifier.weight(1f), tag = "copy_chart_tp2")
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(
                            onClick = {
                                onLogSignalToJournal(
                                    buildJournalTradeFromPlan(
                                        symbol = state.selectedSymbol,
                                        plan = activePlan,
                                        balance = defaultBalance,
                                        riskPercent = defaultRiskPct,
                                        quotes = state.quotes,
                                        strategyLabel = "LK_FX Dual ${state.directionTimeframe.code}/${state.selectedTimeframe.code}",
                                        entryReason = mtfMatch?.directionAnalysis?.summaryExplanation
                                            ?: state.smcResult?.summaryExplanation.orEmpty(),
                                        signalId = "${state.selectedSymbol}_chart_${state.selectedTimeframe.code}"
                                    )
                                )
                            },
                            modifier = Modifier.testTag("chart_log_journal")
                        ) {
                            Icon(Icons.Outlined.BookmarkAdd, contentDescription = "Send signal to Trading Journal", tint = EmeraldPrimary, modifier = Modifier.size(18.dp))
                        }
                        IconButton(
                            onClick = {
                                onSendToRiskCalc(
                                    state.selectedSymbol,
                                    activePlan.direction,
                                    activePlan.entryMid,
                                    activePlan.stopLoss,
                                    activePlan.takeProfit2
                                )
                            },
                            modifier = Modifier.testTag("chart_send_risk_calc")
                        ) {
                            Icon(Icons.Outlined.Calculate, contentDescription = "Calculate lot size", tint = GoldAccent, modifier = Modifier.size(18.dp))
                        }
                        IconButton(
                            onClick = { TradeCopyHelper.openMetaTrader5(context) },
                            modifier = Modifier.testTag("chart_open_mt5")
                        ) {
                            Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = "Open MetaTrader 5", tint = EmeraldPrimary, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }

        // Main Dual Live Charts Container (Adaptive side-by-side on wide screens, stacked on phones)
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = 2.dp, vertical = 2.dp)
        ) {
            val sideBySide = maxWidth >= 700.dp
            val defaultVis = if (viewMode == DualChartViewMode.DUAL && !sideBySide) 52f else 72f

            val directionPane: @Composable (Modifier) -> Unit = { paneMod ->
                LiveChartPane(
                    roleTitle = "DIRECTION",
                    roleAccent = CyanInfo,
                    symbol = state.selectedSymbol,
                    selectedTf = state.directionTimeframe,
                    supportedTimeframes = state.selectedInstrument.supportedTimeframes.toSet(),
                    candles = state.directionCandles,
                    candlesLoading = state.directionCandlesLoading,
                    candlesError = state.directionCandlesError,
                    smc = state.directionSmcResult,
                    sessionLevels = state.directionSessionLevels,
                    overlays = overlays,
                    savedDrawings = dirDrawings,
                    activeTool = activeTool,
                    hoveredCandle = hoveredDirCandle,
                    wsConnected = state.directionWsConnected,
                    bidPrice = state.selectedQuote?.effectiveBid,
                    spread = null,
                    activeTradePlan = if (viewMode == DualChartViewMode.DIRECTION_ONLY) activePlan else null,
                    tzId = tzId,
                    magnetEnabled = magnetEnabled,
                    resetSignal = chartResetCounter,
                    defaultVisibleCount = defaultVis,
                    isFocused = viewMode == DualChartViewMode.DIRECTION_ONLY,
                    tfPickerTag = "direction_tf_picker",
                    onSelectTimeframe = onSelectDirectionTimeframe,
                    onRefresh = onRefresh,
                    onToggleFocus = {
                        viewMode = if (viewMode == DualChartViewMode.DIRECTION_ONLY) {
                            DualChartViewMode.DUAL
                        } else {
                            DualChartViewMode.DIRECTION_ONLY
                        }
                    },
                    onCrosshairCandle = { hoveredDirCandle = it },
                    onDrawingCreated = { type, p1, t1, p2, t2 ->
                        handleSaveDrawing(state.directionTimeframe, type, p1, t1, p2, t2)
                    },
                    aiAnnotations = aiAnnotationsForSymbol,
                    onAnnotationTapped = { selectedAnnotation = it },
                    modifier = paneMod.testTag("direction_chart_pane")
                )
            }

            val entryPane: @Composable (Modifier) -> Unit = { paneMod ->
                LiveChartPane(
                    roleTitle = "ENTRY",
                    roleAccent = EmeraldPrimary,
                    symbol = state.selectedSymbol,
                    selectedTf = state.selectedTimeframe,
                    supportedTimeframes = state.selectedInstrument.supportedTimeframes.toSet(),
                    candles = state.candles,
                    candlesLoading = state.candlesLoading,
                    candlesError = state.candlesError,
                    smc = state.smcResult,
                    sessionLevels = state.sessionLevels,
                    overlays = overlays,
                    savedDrawings = entryDrawings,
                    activeTool = activeTool,
                    hoveredCandle = hoveredEntryCandle,
                    wsConnected = state.wsConnected,
                    bidPrice = state.selectedQuote?.effectiveBid,
                    spread = state.selectedQuote?.effectiveSpread,
                    activeTradePlan = activePlan,
                    tzId = tzId,
                    magnetEnabled = magnetEnabled,
                    resetSignal = chartResetCounter,
                    defaultVisibleCount = defaultVis,
                    isFocused = viewMode == DualChartViewMode.ENTRY_ONLY,
                    tfPickerTag = "entry_tf_picker",
                    onSelectTimeframe = onSelectTimeframe,
                    onRefresh = onRefresh,
                    onToggleFocus = {
                        viewMode = if (viewMode == DualChartViewMode.ENTRY_ONLY) {
                            DualChartViewMode.DUAL
                        } else {
                            DualChartViewMode.ENTRY_ONLY
                        }
                    },
                    onCrosshairCandle = { hoveredEntryCandle = it },
                    onDrawingCreated = { type, p1, t1, p2, t2 ->
                        handleSaveDrawing(state.selectedTimeframe, type, p1, t1, p2, t2)
                    },
                    aiAnnotations = aiAnnotationsForSymbol,
                    onAnnotationTapped = { selectedAnnotation = it },
                    modifier = paneMod.testTag("entry_chart_pane")
                )
            }

            when (viewMode) {
                DualChartViewMode.DUAL -> {
                    if (sideBySide) {
                        Row(
                            modifier = Modifier.fillMaxSize(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            directionPane(Modifier.fillMaxHeight().weight(1f))
                            entryPane(Modifier.fillMaxHeight().weight(1f))
                        }
                    } else {
                        Column(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            directionPane(Modifier.fillMaxWidth().weight(1f))
                            entryPane(Modifier.fillMaxWidth().weight(1f))
                        }
                    }
                }
                DualChartViewMode.DIRECTION_ONLY -> directionPane(Modifier.fillMaxSize())
                DualChartViewMode.ENTRY_ONLY -> entryPane(Modifier.fillMaxSize())
            }
        }

        // Drawing Toolbar & Active Tool Prompt
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(ObsidianSurface)
                .border(1.dp, ObsidianBorder)
                .padding(horizontal = 10.dp, vertical = 4.dp)
        ) {
            if (activeTool != null) {
                Text(
                    text = if (activeTool == DrawingType.HORIZONTAL_LINE) {
                        "Tap Direction or Entry chart to place line${if (magnetEnabled) " (OHLC Magnet ON)" else ""}."
                    } else {
                        "Tap 2 points on either chart to draw ${activeTool!!.label}${if (magnetEnabled) " (OHLC Magnet ON)" else ""}."
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = GoldAccent,
                    modifier = Modifier.padding(bottom = 2.dp)
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilterChip(
                    selected = magnetEnabled,
                    onClick = { magnetEnabled = !magnetEnabled },
                    label = { Text("Magnet", style = MaterialTheme.typography.labelSmall) },
                    modifier = Modifier.height(48.dp)
                )
                DrawingType.entries.forEach { tool ->
                    val selected = activeTool == tool
                    FilterChip(
                        selected = selected,
                        onClick = { activeTool = if (selected) null else tool },
                        label = { Text(tool.label, style = MaterialTheme.typography.labelSmall) },
                        modifier = Modifier.height(48.dp)
                    )
                }
                if (allActiveDrawings.isNotEmpty()) {
                    TextButton(
                        onClick = { drawingsDialogOpen = true },
                        modifier = Modifier.height(48.dp).testTag("chart_manage_drawings")
                    ) {
                        Text("Drawings (${allActiveDrawings.size})", color = CyanInfo)
                    }
                }
            }
        }
    }

    if (drawingsDialogOpen) {
        AlertDialog(
            onDismissRequest = { drawingsDialogOpen = false },
            title = { Text("Saved Drawings (${state.selectedSymbol})") },
            text = {
                if (allActiveDrawings.isEmpty()) {
                    Text("No saved drawings for ${state.selectedSymbol} (${state.directionTimeframe.code}/${state.selectedTimeframe.code}).")
                } else {
                    LazyColumn(modifier = Modifier.heightIn(max = 300.dp)) {
                        items(allActiveDrawings, key = { it.id }) { d ->
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        "${d.timeframe} · ${d.label.ifBlank { d.drawingType }}",
                                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold)
                                    )
                                    Text(
                                        "P1: ${FormatUtils.formatPrice(d.price1, state.selectedSymbol)}" +
                                            (d.price2?.let { " → P2: ${FormatUtils.formatPrice(it, state.selectedSymbol)}" } ?: ""),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = TextTertiary
                                    )
                                }
                                IconButton(onClick = { onDeleteDrawing(d.id) }) {
                                    Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete drawing", tint = BearishRed)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { drawingsDialogOpen = false }) { Text("Done") }
            }
        )
    }

    if (alertDialogOpen) {
        QuickPriceAlertDialog(
            symbol = state.selectedSymbol,
            livePrice = state.selectedQuote?.price,
            plan = activePlan,
            sessionLevels = state.sessionLevelsBySymbol[state.selectedSymbol] ?: state.sessionLevels,
            timeframeCode = state.selectedTimeframe.code,
            onDismiss = { alertDialogOpen = false },
            onCreate = {
                onAddAlert(it)
                alertDialogOpen = false
            }
        )
    }

    selectedAnnotation?.let { ann ->
        AlertDialog(
            onDismissRequest = { selectedAnnotation = null },
            title = { Text("[${ann.timeframeRole.shortLabel} ${ann.timeframe}] ${ann.label}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Type: ${ann.annotationType.label}", style = MaterialTheme.typography.bodySmall)
                    Text("Direction: ${ann.direction.label}", style = MaterialTheme.typography.bodySmall)
                    Text("Price / Range: ${ann.displayPriceRange}", style = MaterialTheme.typography.bodySmall, color = GoldAccent)
                    Text("Status: ${ann.status.label}", style = MaterialTheme.typography.bodySmall)
                    Text("Confidence: ${ann.confidence}", style = MaterialTheme.typography.bodySmall)
                    if (ann.explanation.isNotBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(ann.explanation, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { selectedAnnotation = null }) { Text("Close") }
            }
        )
    }
}

@Composable
private fun LiveChartPane(
    roleTitle: String,
    roleAccent: Color,
    symbol: String,
    selectedTf: Timeframe,
    supportedTimeframes: Set<Timeframe>,
    candles: List<Candle>,
    candlesLoading: Boolean,
    candlesError: String?,
    smc: SmcAnalysisResult?,
    sessionLevels: SessionLevelSet,
    overlays: ChartOverlaySettings,
    savedDrawings: List<SavedDrawing>,
    activeTool: DrawingType?,
    hoveredCandle: Candle?,
    wsConnected: Boolean,
    bidPrice: Double?,
    spread: Double?,
    activeTradePlan: TradePlan?,
    tzId: String,
    magnetEnabled: Boolean,
    resetSignal: Int,
    defaultVisibleCount: Float,
    isFocused: Boolean,
    tfPickerTag: String,
    onSelectTimeframe: (Timeframe) -> Unit,
    onRefresh: () -> Unit,
    onToggleFocus: () -> Unit,
    onCrosshairCandle: (Candle?) -> Unit,
    onDrawingCreated: (type: DrawingType, p1: Double, t1: Long, p2: Double?, t2: Long?) -> Unit,
    aiAnnotations: List<AiChartAnnotation> = emptyList(),
    onAnnotationTapped: ((AiChartAnnotation) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    var tfMenuOpen by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .background(ObsidianSurface, RoundedCornerShape(10.dp))
            .border(1.dp, ObsidianBorder, RoundedCornerShape(10.dp))
    ) {
        // Pane Header: Role + TF Picker + Live OHLC + Bias + Expand
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(ObsidianSurfaceVariant, RoundedCornerShape(topStart = 10.dp, topEnd = 10.dp))
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .background(if (wsConnected) BullishGreen else AmberWarn, CircleShape)
                )
                Text(
                    text = roleTitle,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = roleAccent
                )
                Box {
                    Surface(
                        onClick = { tfMenuOpen = true },
                        shape = RoundedCornerShape(6.dp),
                        color = ObsidianSurface,
                        modifier = Modifier
                            .height(48.dp)
                            .padding(vertical = 7.dp)
                            .border(1.dp, roleAccent.copy(alpha = 0.45f), RoundedCornerShape(6.dp))
                            .testTag(tfPickerTag)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = selectedTf.code,
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                color = roleAccent
                            )
                            Icon(Icons.Filled.ArrowDropDown, contentDescription = "Change $roleTitle timeframe", tint = roleAccent, modifier = Modifier.size(18.dp))
                        }
                    }
                    DropdownMenu(expanded = tfMenuOpen, onDismissRequest = { tfMenuOpen = false }) {
                        Timeframe.entries.forEach { tf ->
                            val enabled = tf in supportedTimeframes
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = "${tf.code} (${tf.twelveDataInterval})",
                                        fontWeight = if (tf == selectedTf) FontWeight.Bold else FontWeight.Normal,
                                        color = if (tf == selectedTf) roleAccent else if (enabled) MaterialTheme.colorScheme.onSurface else TextTertiary
                                    )
                                },
                                enabled = enabled,
                                onClick = {
                                    tfMenuOpen = false
                                    onSelectTimeframe(tf)
                                }
                            )
                        }
                    }
                }
            }

            val c = hoveredCandle ?: candles.lastOrNull()
            val spreadText = spread?.takeIf { it > 0.0 }?.let { " · Sp:${FormatUtils.formatPrice(it, symbol)}" }.orEmpty()
            if (c != null) {
                Text(
                    text = "O:${FormatUtils.formatPrice(c.open, symbol)} H:${FormatUtils.formatPrice(c.high, symbol)} L:${FormatUtils.formatPrice(c.low, symbol)} C:${FormatUtils.formatPrice(c.close, symbol)}$spreadText",
                    style = MonoPriceSmall,
                    color = TextSecondary,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(horizontal = 6.dp)
                )
            } else {
                Spacer(Modifier.weight(1f))
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                smc?.let { BiasBadge(it.bias) }
                IconButton(onClick = onToggleFocus) {
                    Icon(
                        imageVector = if (isFocused) Icons.Outlined.CloseFullscreen else Icons.Outlined.OpenInFull,
                        contentDescription = if (isFocused) "Return to dual chart view" else "Expand $roleTitle chart",
                        tint = TextSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
        HorizontalDivider(color = ObsidianBorder)

        // Pane Live Candlestick Canvas
        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            when {
                candlesLoading -> LoadingStateView("Loading $symbol ${selectedTf.code}...")
                candlesError != null -> ErrorStateView(
                    message = candlesError,
                    offline = true,
                    onRetry = onRefresh
                )
                else -> InteractiveCandlestickChart(
                    symbol = symbol,
                    candles = candles,
                    smc = smc,
                    sessionLevels = sessionLevels,
                    overlays = overlays,
                    savedDrawings = savedDrawings,
                    activeDrawingTool = activeTool,
                    onDrawingCreated = onDrawingCreated,
                    onCrosshairCandle = onCrosshairCandle,
                    activeTradePlan = activeTradePlan,
                    tzId = tzId,
                    isDailyOrHigher = selectedTf in setOf(Timeframe.D1, Timeframe.W1, Timeframe.MN1),
                    bidPrice = bidPrice,
                    magnetSnap = magnetEnabled,
                    resetSignal = resetSignal,
                    defaultVisibleCount = defaultVisibleCount,
                    timeframeCode = selectedTf.code,
                    aiAnnotations = aiAnnotations,
                    onAnnotationTapped = onAnnotationTapped,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }
}

@Composable
private fun OverlayToggleItem(label: String, checked: Boolean, onToggle: (Boolean) -> Unit) {
    DropdownMenuItem(
        text = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Text(label, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.width(12.dp))
                Switch(checked = checked, onCheckedChange = onToggle)
            }
        },
        onClick = { onToggle(!checked) }
    )
}
