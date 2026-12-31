package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.AddAlert
import androidx.compose.material.icons.outlined.CenterFocusStrong
import androidx.compose.material.icons.outlined.CropSquare
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FormatAlignLeft
import androidx.compose.material.icons.outlined.GpsFixed
import androidx.compose.material.icons.outlined.HorizontalRule
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.ShowChart
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.core.FormatUtils
import com.example.data.local.ChartOverlaySettings
import com.example.data.model.Candle
import com.example.data.model.DrawingType
import com.example.data.model.FeedStatus
import com.example.data.model.JournalTrade
import com.example.data.model.MarketBias
import com.example.data.model.PriceAlert
import com.example.data.model.SavedDrawing
import com.example.data.model.SupportedInstruments
import com.example.data.model.Timeframe
import com.example.ui.components.BiasBadge
import com.example.ui.components.ErrorStateView
import com.example.ui.components.FeedStatusBadge
import com.example.ui.components.InteractiveCandlestickChart
import com.example.ui.components.LoadingStateView
import com.example.ui.components.QuickPriceAlertDialog
import com.example.ui.components.StatusPill
import com.example.ui.components.formatActiveProviderLabel
import com.example.ui.components.isLiveProviderHighlight
import com.example.ui.theme.AmberContainer
import com.example.ui.theme.AmberWarn
import com.example.ui.theme.BearishRed
import com.example.ui.theme.BearishRedMuted
import com.example.ui.theme.BullishGreen
import com.example.ui.theme.BullishGreenMuted
import com.example.ui.theme.ChartDrawBox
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
import com.example.ui.theme.VioletAccent
import com.example.ui.theme.VioletContainer
import com.example.ui.viewmodel.MarketUiState

enum class ChartViewRole {
    DIRECTION,
    ENTRY,
    CONFIRMATION
}

@Composable
fun ChartScreen(
    state: MarketUiState,
    tzId: String,
    overlays: ChartOverlaySettings,
    savedDrawings: List<SavedDrawing>,
    manualWatchlistSymbols: Set<String> = emptySet(),
    autoWatchlistSymbols: Set<String> = emptySet(),
    defaultBalance: Double = 10_000.0,
    defaultRiskPct: Double = 1.0,
    onSelectSymbol: (String) -> Unit,
    onSelectTimeframe: (Timeframe) -> Unit,
    onSelectDirectionTimeframe: (Timeframe) -> Unit = {},
    onSelectCetfView: () -> Unit = {},
    onSyncChartsToMtf: () -> Unit = {},
    onRefresh: () -> Unit,
    onUpdateOverlays: (ChartOverlaySettings) -> Unit,
    onSaveDrawing: (SavedDrawing) -> Unit,
    onDeleteDrawing: (String) -> Unit,
    onToggleWatchlist: (String) -> Unit = {},
    onAddAlert: (PriceAlert) -> Unit = {},
    onLogSignalToJournal: (JournalTrade) -> Unit = {},
    onSendToRiskCalc: (symbol: String, direction: MarketBias, entry: Double, sl: Double, tp: Double) -> Unit = { _, _, _, _, _ -> },
) {
    var symbolMenuOpen by remember { mutableStateOf(false) }
    var tfMenuOpen by remember { mutableStateOf(false) }
    var layersOpen by remember { mutableStateOf(false) }
    var drawingsDialogOpen by remember { mutableStateOf(false) }
    var alertDialogOpen by remember { mutableStateOf(false) }
    var magnetEnabled by remember { mutableStateOf(true) }
    var chartResetCounter by remember { mutableIntStateOf(0) }
    var activeTool by remember { mutableStateOf<DrawingType?>(null) }
    var hoveredCandle by remember { mutableStateOf<Candle?>(null) }
    var activeRole by remember { mutableStateOf(ChartViewRole.ENTRY) }

    val isManualWatched = state.selectedSymbol in manualWatchlistSymbols
    val isAutoWatched = state.selectedSymbol in autoWatchlistSymbols

    val cetfTf = state.mtfConfig.entryTf.takeIf { it in state.selectedInstrument.supportedTimeframes } ?: state.selectedTimeframe
    val activeTf = when (activeRole) {
        ChartViewRole.DIRECTION -> state.directionTimeframe
        ChartViewRole.ENTRY -> state.selectedTimeframe
        ChartViewRole.CONFIRMATION -> cetfTf
    }
    val activeCandles = when (activeRole) {
        ChartViewRole.DIRECTION -> state.directionCandles
        ChartViewRole.ENTRY -> state.candles
        ChartViewRole.CONFIRMATION -> state.cetfCandles
    }
    val activeLoading = when (activeRole) {
        ChartViewRole.DIRECTION -> state.directionCandlesLoading
        ChartViewRole.ENTRY -> state.candlesLoading
        ChartViewRole.CONFIRMATION -> state.cetfCandlesLoading
    }
    val activeError = when (activeRole) {
        ChartViewRole.DIRECTION -> state.directionCandlesError
        ChartViewRole.ENTRY -> state.candlesError
        ChartViewRole.CONFIRMATION -> state.cetfCandlesError
    }
    val activeSmc = when (activeRole) {
        ChartViewRole.DIRECTION -> state.directionSmcResult
        ChartViewRole.ENTRY -> state.smcResult
        ChartViewRole.CONFIRMATION -> state.cetfSmcResult
    }
    val activeSessionLevels = when (activeRole) {
        ChartViewRole.DIRECTION -> state.directionSessionLevels
        ChartViewRole.ENTRY, ChartViewRole.CONFIRMATION -> state.sessionLevels
    }
    val activeWsConnected = when (activeRole) {
        ChartViewRole.DIRECTION -> state.directionWsConnected
        ChartViewRole.ENTRY -> state.wsConnected
        ChartViewRole.CONFIRMATION -> false
    }
    val activeRoleAccent = when (activeRole) {
        ChartViewRole.DIRECTION -> CyanInfo
        ChartViewRole.ENTRY -> EmeraldPrimary
        ChartViewRole.CONFIRMATION -> VioletAccent
    }
    val activeRoleLabel = when (activeRole) {
        ChartViewRole.DIRECTION -> "DTF"
        ChartViewRole.ENTRY -> "ETF"
        ChartViewRole.CONFIRMATION -> "CETF"
    }

    val activeDrawings = remember(savedDrawings, state.selectedSymbol, activeTf) {
        savedDrawings.filter {
            it.symbol.equals(state.selectedSymbol, true) && it.timeframe == activeTf.code
        }
    }
    val allSymbolDrawings = remember(savedDrawings, state.selectedSymbol, state.directionTimeframe, state.selectedTimeframe, cetfTf) {
        savedDrawings.filter {
            it.symbol.equals(state.selectedSymbol, true) &&
                (it.timeframe == state.directionTimeframe.code || it.timeframe == state.selectedTimeframe.code || it.timeframe == cetfTf.code)
        }.distinctBy { it.id }
    }

    val activeBias = activeSmc?.bias ?: MarketBias.UNCLEAR
    val dtfBias = state.directionSmcResult?.bias ?: MarketBias.UNCLEAR
    val etfBias = state.smcResult?.bias ?: MarketBias.UNCLEAR
    val activeSpread = if (activeRole == ChartViewRole.ENTRY) state.selectedQuote?.effectiveSpread else null
    val activeSnapshot = state.smcSnapshotsBySymbol[state.selectedSymbol.uppercase()]
    val activePlan = activeSnapshot?.toTradePlanOrNull()

    val handleSaveDrawing: (DrawingType, Double, Long, Double?, Long?) -> Unit = { type, p1, t1, p2, t2 ->
        onSaveDrawing(
            SavedDrawing(
                symbol = state.selectedSymbol,
                timeframe = activeTf.code,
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
                label = "[${activeTf.code}] ${type.label}"
            )
        )
        activeTool = null
    }

    Column(modifier = Modifier.fillMaxSize().background(ObsidianBg)) {
        // Compact Top Instrument & Action Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(ObsidianSurface)
                .padding(horizontal = 8.dp, vertical = 4.dp),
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
                            val activeProv = formatActiveProviderLabel(
                                symbol = state.selectedSymbol,
                                defaultProviderName = state.selectedInstrument.provider.displayName,
                                quote = state.selectedQuote
                            ).substringAfter("— ").trim()
                            Text(
                                text = activeProv,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isLiveProviderHighlight(state.selectedQuote)) BullishGreen else TextTertiary,
                                maxLines = 1
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                        FeedStatusBadge(
                            status = state.selectedQuote?.feedStatus ?: FeedStatus.CONNECTING,
                            wsLive = activeWsConnected,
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
                                    formatActiveProviderLabel(
                                        symbol = inst.symbol,
                                        defaultProviderName = inst.provider.displayName,
                                        quote = q
                                    )
                                )
                            },
                            onClick = {
                                symbolMenuOpen = false
                                hoveredCandle = null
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
                        imageVector = if (isManualWatched) Icons.Filled.Star else Icons.Outlined.StarOutline,
                        contentDescription = if (isManualWatched) "Remove from manual watchlist" else "Pin to manual watchlist",
                        tint = when {
                            isManualWatched -> GoldAccent
                            isAutoWatched -> CyanInfo
                            else -> TextSecondary
                        }
                    )
                }
                Box {
                    IconButton(onClick = { layersOpen = true }, modifier = Modifier.testTag("chart_layers_button")) {
                        Icon(Icons.Outlined.Layers, contentDescription = "SMC Overlay Layers", tint = CyanInfo)
                    }
                    DropdownMenu(expanded = layersOpen, onDismissRequest = { layersOpen = false }) {
                        OverlayToggleItem("Volume", overlays.showVolume) { onUpdateOverlays(overlays.copy(showVolume = it)) }
                        HorizontalDivider(color = ObsidianBorder)
                        OverlayToggleItem("Structure (BOS / CHoCH / MSS)", overlays.showStructure) { onUpdateOverlays(overlays.copy(showStructure = it)) }
                        OverlayToggleItem("Swing Labels (HH / HL / LH / LL)", overlays.showSwings) { onUpdateOverlays(overlays.copy(showSwings = it)) }
                        OverlayToggleItem("FVG & IFVG", overlays.showFvg) { onUpdateOverlays(overlays.copy(showFvg = it)) }
                        OverlayToggleItem("Order Blocks (OB)", overlays.showOrderBlocks) { onUpdateOverlays(overlays.copy(showOrderBlocks = it)) }
                        OverlayToggleItem("Rejection Blocks (RB)", overlays.showRejectionBlocks) { onUpdateOverlays(overlays.copy(showRejectionBlocks = it)) }
                        OverlayToggleItem("Breaker Blocks (BB)", overlays.showBreakerBlocks) { onUpdateOverlays(overlays.copy(showBreakerBlocks = it)) }
                        OverlayToggleItem("Liquidity & Sweeps", overlays.showLiquidity) { onUpdateOverlays(overlays.copy(showLiquidity = it)) }
                        OverlayToggleItem("Premium / Discount / EQ", overlays.showPremiumDiscount) { onUpdateOverlays(overlays.copy(showPremiumDiscount = it)) }
                        OverlayToggleItem("Session H/L, PDH/PDL, PWH/PWL", overlays.showSessionLevels) { onUpdateOverlays(overlays.copy(showSessionLevels = it)) }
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
                        hoveredCandle = null
                    },
                    modifier = Modifier.testTag("chart_reset_zoom")
                ) {
                    Icon(Icons.Outlined.CenterFocusStrong, contentDescription = "Reset zoom to ~100 candles", tint = TextSecondary)
                }
                IconButton(onClick = onRefresh, modifier = Modifier.testTag("chart_refresh_button")) {
                    Icon(Icons.Outlined.Refresh, contentDescription = "Refresh chart", tint = TextSecondary)
                }
            }
        }

        // Separate Full-Screen Direction (DTF) & Entry (ETF) Chart Selectors + TF Picker
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(ObsidianSurface)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilterChip(
                selected = activeRole == ChartViewRole.DIRECTION,
                onClick = {
                    activeRole = ChartViewRole.DIRECTION
                    hoveredCandle = null
                },
                label = {
                    Text(
                        "Direction (DTF) · ${state.directionTimeframe.code}",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold)
                    )
                },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = CyanContainer,
                    selectedLabelColor = CyanInfo
                ),
                modifier = Modifier.height(48.dp).testTag("chart_mode_dir")
            )
            FilterChip(
                selected = activeRole == ChartViewRole.ENTRY,
                onClick = {
                    activeRole = ChartViewRole.ENTRY
                    hoveredCandle = null
                },
                label = {
                    Text(
                        "Entry (ETF) · ${state.selectedTimeframe.code}",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold)
                    )
                },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = EmeraldContainer,
                    selectedLabelColor = EmeraldPrimary
                ),
                modifier = Modifier.height(48.dp).testTag("chart_mode_entry")
            )
            FilterChip(
                selected = activeRole == ChartViewRole.CONFIRMATION,
                onClick = {
                    activeRole = ChartViewRole.CONFIRMATION
                    hoveredCandle = null
                    onSelectCetfView()
                },
                label = {
                    Text(
                        "Confirm (CETF) · ${cetfTf.code}",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold)
                    )
                },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = VioletContainer,
                    selectedLabelColor = VioletAccent
                ),
                modifier = Modifier.height(48.dp).testTag("chart_mode_cetf")
            )
            if (activeRole != ChartViewRole.CONFIRMATION) Box {
                Surface(
                    onClick = { tfMenuOpen = true },
                    shape = RoundedCornerShape(8.dp),
                    color = ObsidianSurfaceVariant,
                    modifier = Modifier
                        .height(48.dp)
                        .border(1.dp, activeRoleAccent.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                        .testTag(if (activeRole == ChartViewRole.DIRECTION) "direction_tf_picker" else "entry_tf_picker")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "$activeRoleLabel TF: ${activeTf.code}",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = activeRoleAccent
                        )
                        Icon(Icons.Filled.ArrowDropDown, contentDescription = "Change $activeRoleLabel timeframe", tint = activeRoleAccent, modifier = Modifier.size(18.dp))
                    }
                }
                DropdownMenu(expanded = tfMenuOpen, onDismissRequest = { tfMenuOpen = false }) {
                    val supported = state.selectedInstrument.supportedTimeframes.toSet()
                    Timeframe.entries.forEach { tf ->
                        val enabled = tf in supported
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = "${tf.code} (${tf.twelveDataInterval})",
                                    fontWeight = if (tf == activeTf) FontWeight.Bold else FontWeight.Normal,
                                    color = if (tf == activeTf) activeRoleAccent else if (enabled) MaterialTheme.colorScheme.onSurface else TextTertiary
                                )
                            },
                            enabled = enabled,
                            onClick = {
                                tfMenuOpen = false
                                hoveredCandle = null
                                if (activeRole == ChartViewRole.DIRECTION) onSelectDirectionTimeframe(tf)
                                else onSelectTimeframe(tf)
                            }
                        )
                    }
                }
            }
            val alreadySynced = state.directionTimeframe == state.mtfConfig.directionTf &&
                state.selectedTimeframe == state.mtfConfig.middleTf
            FilterChip(
                selected = alreadySynced,
                onClick = onSyncChartsToMtf,
                label = {
                    Text(
                        "Sync ${state.mtfConfig.directionTf.code}/${state.mtfConfig.middleTf.code}",
                        style = MaterialTheme.typography.labelSmall
                    )
                },
                modifier = Modifier.height(48.dp).testTag("chart_sync_mtf")
            )
            val aligned = dtfBias == etfBias && (dtfBias == MarketBias.BULLISH || dtfBias == MarketBias.BEARISH)
            StatusPill(
                text = if (aligned) "DTF/ETF ${dtfBias.label.uppercase()}" else "DTF ${dtfBias.label} · ETF ${etfBias.label}",
                color = when {
                    aligned && dtfBias == MarketBias.BULLISH -> BullishGreen
                    aligned && dtfBias == MarketBias.BEARISH -> BearishRed
                    else -> AmberWarn
                },
                backgroundColor = when {
                    aligned && dtfBias == MarketBias.BULLISH -> BullishGreenMuted
                    aligned && dtfBias == MarketBias.BEARISH -> BearishRedMuted
                    else -> AmberContainer
                }
            )
        }

        // Compact OHLC Readout & Bias Strip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(ObsidianSurfaceVariant)
                .padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .background(if (activeWsConnected) BullishGreen else AmberWarn, CircleShape)
                )
                Spacer(Modifier.width(6.dp))
                val c = hoveredCandle ?: activeCandles.lastOrNull()
                val spreadText = activeSpread?.takeIf { it > 0.0 }?.let { " · Sp:${FormatUtils.formatPrice(it, state.selectedSymbol)}" }.orEmpty()
                Text(
                    text = if (c != null) {
                        "O:${FormatUtils.formatPrice(c.open, state.selectedSymbol)} H:${FormatUtils.formatPrice(c.high, state.selectedSymbol)} L:${FormatUtils.formatPrice(c.low, state.selectedSymbol)} C:${FormatUtils.formatPrice(c.close, state.selectedSymbol)}$spreadText"
                    } else {
                        "$activeRoleLabel ${activeTf.code} · Awaiting candles"
                    },
                    style = MonoPriceSmall,
                    color = TextSecondary,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.width(6.dp))
            BiasBadge(activeBias)
        }
        HorizontalDivider(color = ObsidianBorder)

        // Active Drawing Tool Prompt (only visible when placing a drawing)
        if (activeTool != null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(AmberContainer)
                    .padding(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Text(
                    text = if (activeTool == DrawingType.HORIZONTAL_LINE) {
                        "Tap chart to place Horizontal Line${if (magnetEnabled) " (OHLC Magnet ON)" else ""}"
                    } else {
                        "Tap 2 points on chart to draw ${activeTool!!.label}${if (magnetEnabled) " (OHLC Magnet ON)" else ""}"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = GoldAccent
                )
            }
        }

        // Full-Screen Single Chart Area + RIGHT-Side Vertical Drawing Toolbar Rail
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .testTag(if (activeRole == ChartViewRole.DIRECTION) "direction_chart_pane" else "entry_chart_pane")
            ) {
                when {
                    activeLoading -> LoadingStateView("Loading ${state.selectedSymbol} ${activeTf.code}...")
                    activeError != null -> ErrorStateView(
                        message = activeError,
                        offline = true,
                        onRetry = onRefresh
                    )
                    else -> {
                        val chartEtfRange = when (activeRole) {
                            ChartViewRole.DIRECTION -> null
                            ChartViewRole.ENTRY -> if (state.selectedTimeframe == state.mtfConfig.middleTf) {
                                activeSnapshot?.etfDealingRange?.takeIf {
                                    it.timeframe.isBlank() || it.timeframe.equals(state.selectedTimeframe.code, ignoreCase = true)
                                } ?: state.smcResult?.premiumDiscount
                            } else {
                                state.smcResult?.premiumDiscount
                            }
                            ChartViewRole.CONFIRMATION -> activeSnapshot?.etfDealingRange
                                ?: if (state.selectedTimeframe == state.mtfConfig.middleTf) state.smcResult?.premiumDiscount else null
                        }
                        val chartEtfCode = when (activeRole) {
                            ChartViewRole.ENTRY -> state.selectedTimeframe.code
                            else -> state.mtfConfig.middleTf.code
                        }
                        InteractiveCandlestickChart(
                            symbol = state.selectedSymbol,
                            candles = activeCandles,
                            smc = activeSmc,
                            sessionLevels = activeSessionLevels,
                            overlays = overlays,
                            savedDrawings = activeDrawings,
                            activeDrawingTool = activeTool,
                            onDrawingCreated = handleSaveDrawing,
                            onCrosshairCandle = { hoveredCandle = it },
                            activeTradePlan = activePlan,
                            signalSnapshot = activeSnapshot,
                            etfDealingRange = chartEtfRange,
                            dtfBiasContext = dtfBias,
                            dtfTimeframeCode = state.directionTimeframe.code,
                            etfTimeframeCode = chartEtfCode,
                            isCetfView = activeRole == ChartViewRole.CONFIRMATION,
                            isDirectionView = activeRole == ChartViewRole.DIRECTION,
                            tzId = tzId,
                            isDailyOrHigher = activeTf in setOf(Timeframe.D1, Timeframe.W1, Timeframe.MN1),
                            bidPrice = state.selectedQuote?.effectiveBid,
                            magnetSnap = magnetEnabled,
                            resetSignal = chartResetCounter,
                            defaultVisibleCount = 100f,
                            timeframeCode = activeTf.code,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
            }

            // RIGHT-Side Vertical Drawing Tools Toolbar (TradingView-style, 48.dp+ touch targets)
            Column(
                modifier = Modifier
                    .width(52.dp)
                    .fillMaxHeight()
                    .background(ObsidianSurface)
                    .border(width = 1.dp, color = ObsidianBorder)
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 4.dp)
                    .testTag("chart_right_drawing_toolbar"),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                DrawingRailButton(
                    icon = Icons.Outlined.GpsFixed,
                    label = "MAG",
                    selected = magnetEnabled,
                    accent = GoldAccent,
                    contentDescription = "Toggle OHLC magnet snap",
                    tag = "tool_magnet",
                    onClick = { magnetEnabled = !magnetEnabled }
                )
                HorizontalDivider(color = ObsidianBorder, modifier = Modifier.padding(horizontal = 6.dp))
                DrawingRailButton(
                    icon = Icons.Outlined.HorizontalRule,
                    label = "H-Line",
                    selected = activeTool == DrawingType.HORIZONTAL_LINE,
                    accent = CyanInfo,
                    contentDescription = "Horizontal line tool",
                    tag = "tool_hline",
                    onClick = {
                        activeTool = if (activeTool == DrawingType.HORIZONTAL_LINE) null else DrawingType.HORIZONTAL_LINE
                    }
                )
                DrawingRailButton(
                    icon = Icons.Outlined.ShowChart,
                    label = "Trend",
                    selected = activeTool == DrawingType.TRENDLINE,
                    accent = GoldAccent,
                    contentDescription = "Trendline tool",
                    tag = "tool_trendline",
                    onClick = {
                        activeTool = if (activeTool == DrawingType.TRENDLINE) null else DrawingType.TRENDLINE
                    }
                )
                DrawingRailButton(
                    icon = Icons.Outlined.CropSquare,
                    label = "Zone",
                    selected = activeTool == DrawingType.RECTANGLE,
                    accent = ChartDrawBox,
                    contentDescription = "Rectangle zone tool",
                    tag = "tool_rectangle",
                    onClick = {
                        activeTool = if (activeTool == DrawingType.RECTANGLE) null else DrawingType.RECTANGLE
                    }
                )
                DrawingRailButton(
                    icon = Icons.Outlined.FormatAlignLeft,
                    label = "Fib",
                    selected = activeTool == DrawingType.FIBONACCI,
                    accent = AmberWarn,
                    contentDescription = "Fibonacci retracement tool",
                    tag = "tool_fibonacci",
                    onClick = {
                        activeTool = if (activeTool == DrawingType.FIBONACCI) null else DrawingType.FIBONACCI
                    }
                )
                if (allSymbolDrawings.isNotEmpty()) {
                    HorizontalDivider(color = ObsidianBorder, modifier = Modifier.padding(horizontal = 6.dp))
                    DrawingRailButton(
                        icon = Icons.Outlined.Edit,
                        label = "${allSymbolDrawings.size}",
                        selected = drawingsDialogOpen,
                        accent = EmeraldPrimary,
                        contentDescription = "Manage saved drawings",
                        tag = "chart_manage_drawings",
                        onClick = { drawingsDialogOpen = true }
                    )
                }
            }
        }
    }

    if (drawingsDialogOpen) {
        AlertDialog(
            onDismissRequest = { drawingsDialogOpen = false },
            title = { Text("Saved Drawings (${state.selectedSymbol})") },
            text = {
                if (allSymbolDrawings.isEmpty()) {
                    Text("No saved drawings for ${state.selectedSymbol} (${state.directionTimeframe.code}/${state.selectedTimeframe.code}).")
                } else {
                    LazyColumn(modifier = Modifier.heightIn(max = 300.dp)) {
                        items(allSymbolDrawings, key = { it.id }) { d ->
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
            timeframeCode = activeTf.code,
            onDismiss = { alertDialogOpen = false },
            onCreate = {
                onAddAlert(it)
                alertDialogOpen = false
            }
        )
    }
}

@Composable
private fun DrawingRailButton(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    accent: Color,
    contentDescription: String,
    tag: String,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(8.dp),
        color = if (selected) accent.copy(alpha = 0.2f) else Color.Transparent,
        modifier = Modifier
            .size(width = 48.dp, height = 52.dp)
            .border(
                width = if (selected) 1.dp else 0.dp,
                color = if (selected) accent.copy(alpha = 0.65f) else Color.Transparent,
                shape = RoundedCornerShape(8.dp)
            )
            .testTag(tag)
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(vertical = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = if (selected) accent else TextSecondary,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = label,
                fontSize = 9.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                color = if (selected) accent else TextTertiary,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun OverlayToggleItem(label: String, checked: Boolean, onToggle: (Boolean) -> Unit) {
    DropdownMenuItem(
        text = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(label, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.width(12.dp))
                Switch(checked = checked, onCheckedChange = onToggle)
            }
        },
        onClick = { onToggle(!checked) }
    )
}
