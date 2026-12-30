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
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.AddAlert
import androidx.compose.material.icons.outlined.CenterFocusStrong
import androidx.compose.material.icons.outlined.CloseFullscreen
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
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.FormatUtils
import com.example.data.local.ChartOverlaySettings
import com.example.data.model.AiChartAnnotation
import com.example.data.model.AiDecision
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
import com.example.ui.components.BiasBadge
import com.example.ui.components.ErrorStateView
import com.example.ui.components.FeedStatusBadge
import com.example.ui.components.InteractiveCandlestickChart
import com.example.ui.components.TradingViewLightweightChart
import com.example.ui.components.LoadingStateView
import com.example.ui.components.QuickPriceAlertDialog
import com.example.ui.components.StatusPill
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
    onSendToRiskCalc: (symbol: String, direction: MarketBias, entry: Double, sl: Double, tp: Double) -> Unit = { _, _, _, _, _ -> },
    onChartOpened: (String) -> Unit = {},
    onRunOpenChartAi: (symbol: String, force: Boolean) -> Unit = { _, _ -> }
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
    // Keep the reliable native renderer as the default. Lightweight Charts currently loads a remote JS bundle and can be blank offline/on restricted mobile networks.
    var useTradingViewChart by remember { mutableStateOf(false) }
    var aiStripExpanded by remember { mutableStateOf(false) }
    var selectedAnnotation by remember { mutableStateOf<AiChartAnnotation?>(null) }

    // Automatically trigger independent Open Chart Gemini 3-TF analysis on opening any pair or changing 3-TF hierarchy
    LaunchedEffect(state.selectedSymbol, state.mtfConfig.directionTf, state.mtfConfig.middleTf, state.mtfConfig.entryTf) {
        onChartOpened(state.selectedSymbol)
    }

    val openChartAiSnap = remember(state.openChartSnapshotsBySymbol, state.aiSmcSnapshot, state.selectedSymbol) {
        state.openChartSnapshotsBySymbol[state.selectedSymbol.uppercase()]
            ?: state.aiSmcSnapshot?.takeIf {
                it.symbol.equals(state.selectedSymbol, ignoreCase = true) && it.isOpenChartKey1Snapshot
            }
    }
    val hasDrawingsKey = state.chartDrawingsKeyState.configured
    val hasKey2Drawings = hasDrawingsKey && (openChartAiSnap?.drawingsGeneratedByKey2 == true)
    val aiAnnotationsForSymbol = remember(openChartAiSnap, hasKey2Drawings) {
        if (hasKey2Drawings) openChartAiSnap?.allAnnotations.orEmpty() else emptyList()
    }

    val isWatched = state.selectedSymbol in watchlistSymbols

    val dirDrawings = savedDrawings.filter {
        it.symbol.equals(state.selectedSymbol, true) && it.timeframe == state.directionTimeframe.code
    }
    val entryDrawings = savedDrawings.filter {
        it.symbol.equals(state.selectedSymbol, true) && it.timeframe == state.selectedTimeframe.code
    }
    val allActiveDrawings = remember(dirDrawings, entryDrawings) {
        (dirDrawings + entryDrawings).distinctBy { it.id }
    }

    val (alignText, alignColor, alignBg) = when {
        openChartAiSnap != null -> {
            val (sideColor, sideBg) = when (openChartAiSnap.decision) {
                AiDecision.BUY -> BullishGreen to BullishGreenMuted
                AiDecision.SELL -> BearishRed to BearishRedMuted
                AiDecision.WAIT -> AmberWarn to AmberContainer
                AiDecision.NO_TRADE -> CyanInfo to CyanContainer
            }
            Triple(
                "SMC ${openChartAiSnap.decision.label}: ${openChartAiSnap.dtf.timeframe} ${openChartAiSnap.dtf.bias.label} · ${openChartAiSnap.etf.timeframe} ${openChartAiSnap.etf.bias.label} · ${openChartAiSnap.cetf.timeframe} ${openChartAiSnap.cetf.bias.label}",
                sideColor,
                sideBg
            )
        }
        else -> {
            Triple("Key #1 AI: ${state.openChartAiStatus}", CyanInfo, CyanContainer)
        }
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

        // Compact, collapsible Open Chart AI SMC Analysis Strip (independent from Watchlist Scanner)
        val isOpenChartAiBusy = state.aiSmcRunning && state.openChartAiSymbol.equals(state.selectedSymbol, ignoreCase = true)
        val aiErr = state.aiSmcError?.takeIf { state.openChartAiSymbol.equals(state.selectedSymbol, ignoreCase = true) }
        val aiDecision = openChartAiSnap?.decision
        val aiAccent = when (aiDecision) {
            com.example.data.model.AiDecision.BUY -> BullishGreen
            com.example.data.model.AiDecision.SELL -> BearishRed
            com.example.data.model.AiDecision.WAIT -> AmberWarn
            com.example.data.model.AiDecision.NO_TRADE -> CyanInfo
            null -> if (!aiErr.isNullOrBlank()) BearishRed else com.example.ui.theme.VioletAi
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(ObsidianSurface)
                .border(1.dp, aiAccent.copy(alpha = 0.35f))
                .padding(horizontal = 10.dp, vertical = 2.dp)
                .testTag("chart_open_ai_strip")
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (isOpenChartAiBusy) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = aiAccent)
                    } else {
                        Icon(
                            if (!aiErr.isNullOrBlank() && openChartAiSnap == null) Icons.Outlined.ErrorOutline else Icons.Outlined.AutoAwesome,
                            contentDescription = "Open Chart AI Analysis",
                            tint = aiAccent,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    Text(
                        text = when {
                            isOpenChartAiBusy -> "SMC ${state.selectedSymbol}: ${state.openChartAiStatus}"
                            openChartAiSnap != null ->
                                "SMC Engine: ${openChartAiSnap.decision.label} · ${openChartAiSnap.dtf.timeframe}/${openChartAiSnap.etf.timeframe}/${openChartAiSnap.cetf.timeframe} · ${openChartAiSnap.allAnnotations.size} marks"
                            !aiErr.isNullOrBlank() -> "SMC unavailable: $aiErr"
                            else -> "SMC: ${state.openChartAiStatus}"
                        },
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = aiAccent,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (openChartAiSnap != null) {
                        StatusPill(
                            text = "NO ENTRY/SL/TP",
                            color = CyanInfo,
                            backgroundColor = CyanContainer
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = { onRunOpenChartAi(state.selectedSymbol, true) },
                        enabled = !isOpenChartAiBusy,
                        modifier = Modifier.testTag("chart_ai_refresh_button")
                    ) {
                        Icon(
                            Icons.Outlined.Refresh,
                            contentDescription = "Run Open Chart Analysis (Key #1) and Drawings (Key #2) for ${state.selectedSymbol}",
                            tint = aiAccent,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    IconButton(
                        onClick = { aiStripExpanded = !aiStripExpanded },
                        modifier = Modifier.testTag("chart_ai_toggle_details")
                    ) {
                        Icon(
                            if (aiStripExpanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                            contentDescription = if (aiStripExpanded) "Collapse AI analysis details" else "Expand AI analysis details",
                            tint = TextSecondary
                        )
                    }
                }
            }
            if (aiStripExpanded) {
                if (!aiErr.isNullOrBlank()) {
                    Text(
                        text = aiErr,
                        style = MaterialTheme.typography.labelSmall,
                        color = BearishRed,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(bottom = 4.dp)
                    )
                }
                val drawErr = state.openChartDrawingsError?.takeIf { state.openChartAiSymbol.equals(state.selectedSymbol, ignoreCase = true) }
                if (!drawErr.isNullOrBlank()) {
                    Text(
                        text = drawErr,
                        style = MaterialTheme.typography.labelSmall,
                        color = AmberWarn,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(bottom = 4.dp)
                    )
                } else if (state.openChartDrawingsOmittedCount > 0 && state.openChartAiSymbol.equals(state.selectedSymbol, ignoreCase = true)) {
                    Text(
                        text = "Key #2 omitted ${state.openChartDrawingsOmittedCount} annotation(s) that could not be mapped to actual candle coordinates.",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextTertiary,
                        modifier = Modifier.padding(bottom = 2.dp)
                    )
                }
                openChartAiSnap?.let { snap ->
                    Text(
                        text = "DTF ${snap.dtf.timeframe}: ${snap.dtf.bias.label} · ETF ${snap.etf.timeframe}: ${snap.etf.bias.label} · CETF ${snap.cetf.timeframe}: ${snap.cetf.bias.label}",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary,
                        modifier = Modifier.padding(bottom = 2.dp)
                    )
                    if (snap.summaryExplanation.isNotBlank()) {
                        Text(
                            text = snap.summaryExplanation,
                            style = MaterialTheme.typography.labelSmall,
                            color = TextTertiary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(bottom = 2.dp)
                        )
                    }
                    Text(
                        text = "SMC Engine plots pure market structure and on-chart drawings. Confirmed Entry/SL/TP signals come exclusively from Watchlist AI.",
                        style = MaterialTheme.typography.labelSmall,
                        color = CyanInfo,
                        modifier = Modifier.padding(bottom = 4.dp)
                    )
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
                    useTradingViewChart = useTradingViewChart,
                    onToggleChartStyle = { useTradingViewChart = !useTradingViewChart },
                    onAnnotationTapped = { selectedAnnotation = it },
                    aiPaneBias = openChartAiSnap?.let { snap ->
                        when (state.directionTimeframe.code) {
                            snap.dtf.timeframe -> snap.dtf.bias
                            snap.etf.timeframe -> snap.etf.bias
                            snap.cetf.timeframe -> snap.cetf.bias
                            else -> snap.dtf.bias
                        }
                    },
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
                    useTradingViewChart = useTradingViewChart,
                    onToggleChartStyle = { useTradingViewChart = !useTradingViewChart },
                    onAnnotationTapped = { selectedAnnotation = it },
                    aiPaneBias = openChartAiSnap?.let { snap ->
                        when (state.selectedTimeframe.code) {
                            snap.dtf.timeframe -> snap.dtf.bias
                            snap.etf.timeframe -> snap.etf.bias
                            snap.cetf.timeframe -> snap.cetf.bias
                            else -> snap.cetf.bias
                        }
                    },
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
            plan = null,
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
    aiPaneBias: MarketBias? = null,
    useTradingViewChart: Boolean = false,
    onToggleChartStyle: () -> Unit = {},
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
                TextButton(onClick = onToggleChartStyle) {
                    Text(if (useTradingViewChart && activeTool == null) "TV" else "Native", style = MaterialTheme.typography.labelSmall, color = CyanInfo)
                }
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
                aiPaneBias?.let { BiasBadge(it) }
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
                else -> if (useTradingViewChart && activeTool == null) {
                    TradingViewLightweightChart(
                        symbol = symbol,
                        timeframeCode = selectedTf.code,
                        candles = candles,
                        annotations = aiAnnotations,
                        overlays = overlays,
                        savedDrawings = savedDrawings,
                        bidPrice = bidPrice,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    InteractiveCandlestickChart(
                        symbol = symbol,
                        candles = candles,
                        smc = smc,
                        sessionLevels = sessionLevels,
                        overlays = overlays,
                        savedDrawings = savedDrawings,
                        activeDrawingTool = activeTool,
                        onDrawingCreated = onDrawingCreated,
                        onCrosshairCandle = onCrosshairCandle,
                        activeTradePlan = null,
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
