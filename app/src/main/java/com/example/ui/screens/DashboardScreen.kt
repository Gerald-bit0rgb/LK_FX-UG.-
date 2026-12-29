package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.CandlestickChart
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.FormatUtils
import com.example.core.TimeUtils
import com.example.data.model.AiDecision
import com.example.data.model.AssetClass
import com.example.data.model.FeedStatus
import com.example.data.model.MarketBias
import com.example.data.model.MarketQuote
import com.example.data.model.SupportedInstruments
import com.example.domain.engine.PerformanceSummary
import com.example.domain.engine.SessionEngine
import com.example.domain.engine.TradeLifecycleEngine
import com.example.ui.components.BiasBadge
import com.example.ui.components.CopyablePriceCell
import com.example.ui.components.FeedStatusBadge
import com.example.ui.components.MetricCell
import com.example.ui.components.SectionHeader
import com.example.ui.components.SignalQuickActionRow
import com.example.ui.components.StatusPill
import com.example.ui.components.TerminalCard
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
import com.example.ui.theme.MonoPriceLarge
import com.example.ui.theme.MonoPriceMedium
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianSurface
import com.example.ui.theme.ObsidianSurfaceVariant
import com.example.ui.theme.TextOnEmerald
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.TextTertiary
import com.example.ui.theme.VioletAi
import com.example.ui.viewmodel.MarketUiState

@Composable
fun DashboardScreen(
    state: MarketUiState,
    tzId: String,
    performance: PerformanceSummary,
    activeAlertsCount: Int,
    unreadNotifsCount: Int,
    watchlistSymbols: Set<String> = emptySet(),
    defaultBalance: Double = 10_000.0,
    defaultRiskPct: Double = 1.0,
    openFloatingPnl: Double? = null,
    dailyLossLimitReached: Boolean = false,
    onSelectSymbol: (String) -> Unit,
    onToggleWatchlist: (String) -> Unit = {},
    onRefresh: () -> Unit,
    onOpenChart: () -> Unit,
    onOpenAnalysis: () -> Unit,
    onOpenAlerts: () -> Unit,
    onOpenJournal: () -> Unit,
    onSendToRiskCalc: (symbol: String, direction: MarketBias, entry: Double, sl: Double, tp: Double) -> Unit = { _, _, _, _, _ -> }
) {
    val quote = state.selectedQuote
    val smc = state.smcResult
    val mtf = state.mtfResult
    val overlaps = SessionEngine.activeOverlaps(state.sessions)
    var selectedFilter by remember { mutableStateOf<AssetClass?>(null) }
    var searchQuery by remember { mutableStateOf("") }
    val filteredInstruments = remember(selectedFilter, searchQuery) {
        val q = searchQuery.trim()
        SupportedInstruments.list.filter { inst ->
            val catOk = selectedFilter == null || inst.assetClass == selectedFilter
            val qOk = q.isEmpty() ||
                inst.symbol.contains(q, ignoreCase = true) ||
                inst.displayName.contains(q, ignoreCase = true)
            catOk && qOk
        }
    }
    val openChartAiSnap = remember(state.openChartSnapshotsBySymbol, state.aiSmcSnapshot, state.selectedSymbol) {
        state.openChartSnapshotsBySymbol[state.selectedSymbol.uppercase()]
            ?: state.aiSmcSnapshot?.takeIf {
                it.symbol.equals(state.selectedSymbol, ignoreCase = true) && it.isOpenChartKey1Snapshot
            }
    }
    val watchlistAiForSelected = remember(state.aiSmcSnapshotsBySymbol, state.selectedSymbol) {
        state.aiSmcSnapshotsBySymbol[state.selectedSymbol.uppercase()]
    }
    val approvedWatchAiSetups = remember(state.aiSmcSnapshotsBySymbol, watchlistSymbols) {
        watchlistSymbols.sorted().mapNotNull { sym ->
            val snap = state.aiSmcSnapshotsBySymbol[sym.uppercase()]
            if (snap != null && snap.isApprovedAiSignal && snap.toTradePlanOrNull() != null) sym to snap else null
        }
    }
    val monitoringWatchAiSetups = remember(state.aiSmcSnapshotsBySymbol, watchlistSymbols) {
        watchlistSymbols.sorted().mapNotNull { sym ->
            val snap = state.aiSmcSnapshotsBySymbol[sym.uppercase()]
            if (snap != null && !snap.isApprovedAiSignal) sym to snap else null
        }
    }

    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(15_000L)
            nowMs = System.currentTimeMillis()
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Header Bar
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("LK_FX", style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onBackground)
                        Spacer(Modifier.width(8.dp))
                        StatusPill("TERMINAL", EmeraldPrimary, EmeraldContainer, showDot = true)
                    }
                    Text(
                        text = "Timezone: ${TimeUtils.tzShortLabel(tzId)} · ${TimeUtils.formatTimeOnly(nowMs, tzId)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = onOpenAlerts,
                        modifier = Modifier.testTag("dashboard_alerts_button")
                    ) {
                        Icon(
                            Icons.Outlined.NotificationsActive,
                            contentDescription = "Alerts and Notifications",
                            tint = if (unreadNotifsCount > 0) GoldAccent else TextSecondary
                        )
                    }
                    IconButton(
                        onClick = onRefresh,
                        modifier = Modifier.testTag("dashboard_refresh_button")
                    ) {
                        Icon(Icons.Outlined.Refresh, contentDescription = "Refresh markets", tint = TextSecondary)
                    }
                }
            }
        }

        if (dailyLossLimitReached) {
            item(key = "home_daily_loss_breaker") {
                TerminalCard(borderColor = BearishRed, onClick = onOpenJournal) {
                    Text("Daily Max Loss Circuit Breaker Active (≥3%)", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold), color = BearishRed)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Realized drawdown today reached ≥3% of balance. Stand aside until next NY 17:00 rollover.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )
                }
            }
        }

        // Active Trading Session Banner
        item {
            val activeSessions = state.sessions.filter { it.active }
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (overlaps.isNotEmpty()) EmeraldContainer else ObsidianSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, if (overlaps.isNotEmpty()) EmeraldPrimary.copy(alpha = 0.4f) else ObsidianBorder, RoundedCornerShape(12.dp))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Icon(
                            Icons.Outlined.Schedule,
                            contentDescription = null,
                            tint = if (overlaps.isNotEmpty()) EmeraldPrimary else GoldAccent,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text(
                                text = when {
                                    overlaps.isNotEmpty() -> overlaps.first()
                                    activeSessions.isNotEmpty() -> "${activeSessions.joinToString(" · ") { it.name }} Active"
                                    else -> "Major FX Sessions Closed (Weekend/Off-hours)"
                                },
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "DST-adjusted sessions displayed in ${TimeUtils.tzShortLabel(tzId)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextSecondary
                            )
                        }
                    }
                }
            }
        }

        // Selected Instrument Hero Card
        item {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(
                        Brush.linearGradient(
                            listOf(Color(0xFF0E1B24), Color(0xFF0D1420), Color(0xFF101926))
                        )
                    )
                    .border(1.dp, ObsidianBorder, RoundedCornerShape(18.dp))
                    .padding(16.dp)
            ) {
                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = com.example.ui.components.formatActiveProviderLabel(
                                    symbol = state.selectedSymbol,
                                    defaultProviderName = state.selectedInstrument.provider.displayName,
                                    quote = quote
                                ),
                                style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = buildString {
                                    append(state.selectedInstrument.displayName)
                                    append(" · ${state.selectedTimeframe.code}")
                                    quote?.providerSymbol?.let { append(" · $it") }
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        FeedStatusBadge(
                            status = quote?.feedStatus ?: FeedStatus.CONNECTING,
                            wsLive = state.wsConnected,
                            connectionStatus = quote?.connectionStatus
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    Row(
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = FormatUtils.formatPrice(quote?.price, state.selectedSymbol),
                            style = MonoPriceLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        val pct = quote?.changePercent24h
                        val pctColor = when {
                            pct == null -> TextTertiary
                            pct >= 0 -> BullishGreen
                            else -> BearishRed
                        }
                        Text(
                            text = FormatUtils.formatPercent(pct),
                            style = MonoPriceMedium,
                            color = pctColor
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        MetricCell("Bid", FormatUtils.formatPrice(quote?.effectiveBid, state.selectedSymbol), Modifier.weight(1f))
                        MetricCell("Ask", FormatUtils.formatPrice(quote?.effectiveAsk, state.selectedSymbol), Modifier.weight(1f))
                        MetricCell("Spread", FormatUtils.formatPrice(quote?.effectiveSpread, state.selectedSymbol), Modifier.weight(1f))
                        MetricCell("24h Vol", FormatUtils.formatVolume(quote?.volume24h), Modifier.weight(1f))
                    }
                    quote?.statusDetail?.let {
                        Spacer(Modifier.height(8.dp))
                        Text(it, style = MaterialTheme.typography.labelSmall, color = AmberWarn)
                    }
                    Spacer(Modifier.height(14.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = onOpenChart,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("dashboard_open_chart"),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = EmeraldPrimary, contentColor = TextOnEmerald)
                        ) {
                            Icon(Icons.Outlined.CandlestickChart, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Open Chart")
                        }
                        OutlinedButton(
                            onClick = onOpenAnalysis,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("dashboard_run_ai"),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Outlined.AutoAwesome, contentDescription = null, tint = CyanInfo, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("AI Analysis", color = CyanInfo)
                        }
                    }
                }
            }
        }

        // Market Structure Overview
        item {
            TerminalCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "Market Structure Telemetry (${state.selectedTimeframe.code})",
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            if (openChartAiSnap != null) "AI DTF: ${openChartAiSnap.dtf.bias.label} · Chart AI verdict below"
                            else "Raw candle structure · Open Chart AI holds signal authority",
                            style = MaterialTheme.typography.labelSmall,
                            color = TextTertiary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    (openChartAiSnap?.dtf?.bias ?: smc?.bias)?.let { BiasBadge(it) }
                }
                Spacer(Modifier.height(10.dp))
                if (smc == null) {
                    Text(
                        state.candlesError ?: "Select a live instrument to compute SMC/ICT structure.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )
                } else {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetricCell(
                            "Latest BOS",
                            smc.latestBos?.let { FormatUtils.formatPrice(it.levelPrice, state.selectedSymbol) } ?: "None",
                            smc.latestBos?.let { if (it.direction.name == "BULLISH") BullishGreen else BearishRed } ?: TextSecondary,
                            Modifier.weight(1f)
                        )
                        MetricCell(
                            "Latest CHOCH",
                            smc.latestChoch?.let { FormatUtils.formatPrice(it.levelPrice, state.selectedSymbol) } ?: "None",
                            smc.latestChoch?.let { if (it.direction.name == "BULLISH") BullishGreen else BearishRed } ?: TextSecondary,
                            Modifier.weight(1f)
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetricCell(
                            "Swing High",
                            smc.lastConfirmedSwingHigh?.let { FormatUtils.formatPrice(it.price, state.selectedSymbol) } ?: "N/A",
                            Modifier.weight(1f)
                        )
                        MetricCell(
                            "Swing Low",
                            smc.lastConfirmedSwingLow?.let { FormatUtils.formatPrice(it.price, state.selectedSymbol) } ?: "N/A",
                            Modifier.weight(1f)
                        )
                        MetricCell(
                            "P/D Zone",
                            smc.premiumDiscount?.let { "${it.zoneLabel} (${it.rangePercent.toInt()}%)" } ?: "N/A",
                            smc.premiumDiscount?.let { if (it.zoneLabel == "Discount") BullishGreen else if (it.zoneLabel == "Premium") BearishRed else AmberWarn } ?: TextSecondary,
                            Modifier.weight(1f)
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(smc.summaryExplanation, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                }
            }
        }

        // Authoritative Gemini AI Signal Overview Card (synced with ChartScreen)
        item {
            val primaryAiSnap = openChartAiSnap ?: watchlistAiForSelected
            val isKey1Source = openChartAiSnap != null
            val aiDecision = primaryAiSnap?.decision
            val (decColor, decBg) = when (aiDecision) {
                AiDecision.BUY -> BullishGreen to BullishGreenMuted
                AiDecision.SELL -> BearishRed to BearishRedMuted
                AiDecision.WAIT -> AmberWarn to AmberContainer
                AiDecision.NO_TRADE -> CyanInfo to CyanContainer
                null -> VioletAi to CyanContainer
            }
            TerminalCard(onClick = onOpenAnalysis) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Outlined.AutoAwesome, contentDescription = null, tint = VioletAi, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text(
                                if (isKey1Source) "Open Chart AI (Key #1)" else if (primaryAiSnap != null) "Watchlist AI (Keyless)" else "Gemini AI Signal Status",
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                "Hierarchy ${state.mtfConfig.directionTf.code}→${state.mtfConfig.middleTf.code}→${state.mtfConfig.entryTf.code}",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextTertiary
                            )
                        }
                    }
                    if (aiDecision != null) {
                        Spacer(Modifier.width(8.dp))
                        StatusPill(text = aiDecision.label, color = decColor, backgroundColor = decBg, showDot = true)
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = when {
                        primaryAiSnap != null ->
                            "DTF ${primaryAiSnap.dtf.bias.label} · ETF ${primaryAiSnap.etf.bias.label} · CETF ${primaryAiSnap.cetf.bias.label} — ${primaryAiSnap.summaryExplanation.ifBlank { primaryAiSnap.decision.label }}"
                        state.openChartAiSymbol.equals(state.selectedSymbol, ignoreCase = true) && !state.aiSmcError.isNullOrBlank() ->
                            "Open Chart AI (Key #1): ${state.aiSmcError}"
                        else ->
                            "Open Chart (${state.selectedSymbol}) to run Key #1 AI, or scan watchlist with Keyless Gemini."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
                val activeSignalPlan = if (isKey1Source) null else primaryAiSnap?.toTradePlanOrNull()
                if (isKey1Source) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Key #1 SMC Analysis only (no Entry/SL/TP). Confirmed Entry/SL/TP signals come exclusively from Watchlist AI.",
                        style = MaterialTheme.typography.labelSmall,
                        color = CyanInfo
                    )
                }
                activeSignalPlan?.let { plan ->
                    Spacer(Modifier.height(10.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        CopyablePriceCell(
                            if (plan.direction.name == "BULLISH") "BUY Entry" else "SELL Entry",
                            FormatUtils.formatPrice(plan.entryMid, state.selectedSymbol),
                            GoldAccent,
                            Modifier.weight(1f),
                            copyLabel = "Entry"
                        )
                        CopyablePriceCell(
                            "SL",
                            FormatUtils.formatPrice(plan.stopLoss, state.selectedSymbol),
                            BearishRed,
                            Modifier.weight(1f)
                        )
                        CopyablePriceCell(
                            "TP1",
                            FormatUtils.formatPrice(plan.takeProfit1, state.selectedSymbol),
                            CyanInfo,
                            Modifier.weight(1f)
                        )
                        CopyablePriceCell(
                            "TP2",
                            FormatUtils.formatPrice(plan.takeProfit2, state.selectedSymbol),
                            BullishGreen,
                            Modifier.weight(1f)
                        )
                    }
                    val lotBadge = remember(state.selectedSymbol, plan, defaultBalance, defaultRiskPct, state.quotes) {
                        TradeLifecycleEngine.formatLotBadge(state.selectedSymbol, plan, defaultBalance, defaultRiskPct, state.quotes)
                    }
                    val newsWarn = remember(state.selectedSymbol, state.calendarEvents) {
                        TradeLifecycleEngine.findUpcomingNewsWarning(state.selectedSymbol, state.calendarEvents)
                    }
                    if (lotBadge != null || newsWarn != null || plan.spreadWarning != null) {
                        Spacer(Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (lotBadge != null) {
                                StatusPill(
                                    text = "Size: $lotBadge (${defaultRiskPct}%)",
                                    color = EmeraldPrimary,
                                    backgroundColor = EmeraldContainer
                                )
                            }
                            val warn = newsWarn ?: plan.spreadWarning
                            if (warn != null) {
                                Text(
                                    text = warn,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = AmberWarn,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    SignalQuickActionRow(
                        symbol = state.selectedSymbol,
                        plan = plan,
                        onSendToRiskCalc = {
                            onSendToRiskCalc(state.selectedSymbol, plan.direction, plan.entryMid, plan.stopLoss, plan.takeProfit2)
                        }
                    )
                }
            }
        }

        // Trading Activity Snapshot
        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TerminalCard(modifier = Modifier.weight(1f), onClick = onOpenJournal) {
                    Text("JOURNAL", style = MaterialTheme.typography.labelSmall, color = TextTertiary, maxLines = 1)
                    Spacer(Modifier.height(4.dp))
                    Text("${performance.totalTrades}", style = MonoPriceMedium, color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = performance.winRate?.let { "WR ${String.format(java.util.Locale.US, "%.0f%%", it)}" } ?: "0 closed",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                TerminalCard(modifier = Modifier.weight(1f), onClick = onOpenJournal) {
                    Text(if (openFloatingPnl != null) "LIVE / NET P&L" else "NET P&L", style = MaterialTheme.typography.labelSmall, color = TextTertiary, maxLines = 1)
                    Spacer(Modifier.height(4.dp))
                    val displayPnl = openFloatingPnl ?: performance.netPnl
                    Text(
                        if (performance.closedTrades == 0 && openFloatingPnl == null) "$0.00" else FormatUtils.formatCurrency(displayPnl),
                        style = MonoPriceMedium,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        color = when {
                            displayPnl > 0 -> BullishGreen
                            displayPnl < 0 -> BearishRed
                            else -> MaterialTheme.colorScheme.onSurface
                        }
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        if (openFloatingPnl != null) "${performance.openTrades} open (live)" else "${performance.openTrades} open",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (openFloatingPnl != null) CyanInfo else TextSecondary,
                        maxLines = 1
                    )
                }
                TerminalCard(modifier = Modifier.weight(1f), onClick = onOpenAlerts) {
                    Text("ALERTS", style = MaterialTheme.typography.labelSmall, color = TextTertiary, maxLines = 1)
                    Spacer(Modifier.height(4.dp))
                    Text("$activeAlertsCount", style = MonoPriceMedium, color = GoldAccent, maxLines = 1)
                    Spacer(Modifier.height(2.dp))
                    Text("$unreadNotifsCount unread", style = MaterialTheme.typography.bodySmall, color = TextSecondary, maxLines = 1)
                }
            }
        }

        if (approvedWatchAiSetups.isNotEmpty()) {
            item(key = "home_watchlist_confirmed") {
                TerminalCard(borderColor = EmeraldPrimary.copy(alpha = 0.65f)) {
                    Text("AI Watchlist Signals (${approvedWatchAiSetups.size})", style = MaterialTheme.typography.titleSmall, color = EmeraldPrimary)
                    Spacer(Modifier.height(6.dp))
                    approvedWatchAiSetups.take(4).forEach { (sym, snap) ->
                        val plan = snap.toTradePlanOrNull() ?: return@forEach
                        val isLong = plan.direction == MarketBias.BULLISH
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onSelectSymbol(sym)
                                    onOpenChart()
                                }
                                .padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "$sym · ${if (isLong) "BUY" else "SELL"} (${snap.lifecycleStatus.label})",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                color = if (isLong) BullishGreen else BearishRed
                            )
                            Text(
                                "E:${FormatUtils.formatPrice(plan.entryMid, sym)} TP1:${FormatUtils.formatPrice(plan.takeProfit1, sym)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextSecondary
                            )
                        }
                    }
                }
            }
        }

        if (monitoringWatchAiSetups.isNotEmpty()) {
            item(key = "home_watchlist_developing") {
                TerminalCard(borderColor = AmberWarn.copy(alpha = 0.45f)) {
                    Text("Watchlist AI Monitoring (${monitoringWatchAiSetups.size})", style = MaterialTheme.typography.titleSmall, color = AmberWarn)
                    Spacer(Modifier.height(6.dp))
                    monitoringWatchAiSetups.take(3).forEach { (sym, snap) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onSelectSymbol(sym)
                                    onOpenChart()
                                }
                                .padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "$sym · ${snap.decision.label}",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                color = if (snap.decision == AiDecision.WAIT) AmberWarn else CyanInfo
                            )
                            Text(
                                "DTF:${snap.dtf.bias.label} ETF:${snap.etf.bias.label} CETF:${snap.cetf.bias.label}",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextSecondary
                            )
                        }
                    }
                }
            }
        }

        // Multi-Provider Routing Status Strip
        if (state.providerStatuses.isNotEmpty()) {
            item(key = "provider_health_strip") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    state.providerStatuses.forEach { (pid, st) ->
                        val (fg, bg) = when (st) {
                            com.example.data.marketdata.ConnectionStatus.LIVE,
                            com.example.data.marketdata.ConnectionStatus.BACKUP_PROVIDER -> BullishGreen to EmeraldContainer
                            com.example.data.marketdata.ConnectionStatus.RECONNECTING -> CyanInfo to ObsidianSurfaceVariant
                            com.example.data.marketdata.ConnectionStatus.DELAYED -> AmberWarn to AmberContainer
                            com.example.data.marketdata.ConnectionStatus.DISCONNECTED -> BearishRed to ObsidianSurfaceVariant
                        }
                        val note = if (pid == com.example.data.marketdata.ProviderId.OANDA && !state.backendConfigured) {
                            "OANDA: NOT SET"
                        } else if (st == com.example.data.marketdata.ConnectionStatus.BACKUP_PROVIDER) {
                            "${pid.label}: LIVE"
                        } else {
                            "${pid.label}: ${st.badgeLabel}"
                        }
                        StatusPill(
                            text = note,
                            color = fg,
                            backgroundColor = bg,
                            showDot = st == com.example.data.marketdata.ConnectionStatus.LIVE ||
                                st == com.example.data.marketdata.ConnectionStatus.BACKUP_PROVIDER
                        )
                    }
                }
            }
        }

        // Watchlist Header
        item {
            SectionHeader(
                title = "Live Markets & References",
                subtitle = "OANDA primary (FX/Metals/Indices) · Deriv primary (Synthetics) & backup"
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text("Search symbol or name (e.g. BTC, V75, EURUSD, Gold)") },
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                trailingIcon = if (searchQuery.isNotEmpty()) {
                    {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(Icons.Outlined.Close, contentDescription = "Clear search")
                        }
                    }
                } else null,
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("home_market_search")
            )
        }

        // Quick horizontal crypto chips
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SupportedInstruments.liveSymbols.forEach { inst ->
                    val selected = inst.symbol == state.selectedSymbol
                    val q = state.quotes[inst.symbol]
                    Surface(
                        onClick = { onSelectSymbol(inst.symbol) },
                        shape = RoundedCornerShape(10.dp),
                        color = if (selected) EmeraldContainer else ObsidianSurface,
                        modifier = Modifier
                            .height(48.dp)
                            .border(1.dp, if (selected) EmeraldPrimary else ObsidianBorder, RoundedCornerShape(10.dp))
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(inst.symbol, style = MaterialTheme.typography.labelLarge, color = if (selected) EmeraldPrimary else MaterialTheme.colorScheme.onSurface)
                            Spacer(Modifier.width(6.dp))
                            Text(
                                FormatUtils.formatPercent(q?.changePercent24h),
                                style = MaterialTheme.typography.labelSmall,
                                color = if ((q?.changePercent24h ?: 0.0) >= 0) BullishGreen else BearishRed
                            )
                        }
                    }
                }
            }
        }

        // Asset class filter chips (All / Deriv / Forex / Crypto / Metals / Indices)
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = selectedFilter == null,
                    onClick = { selectedFilter = null },
                    label = { Text("All (${SupportedInstruments.list.size})") },
                    modifier = Modifier.height(48.dp),
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = EmeraldContainer,
                        selectedLabelColor = EmeraldPrimary
                    )
                )
                listOf(AssetClass.DERIV, AssetClass.FOREX, AssetClass.CRYPTO, AssetClass.METALS, AssetClass.INDICES).forEach { cat ->
                    val count = SupportedInstruments.list.count { it.assetClass == cat }
                    FilterChip(
                        selected = selectedFilter == cat,
                        onClick = { selectedFilter = if (selectedFilter == cat) null else cat },
                        label = { Text("${cat.label} ($count)") },
                        modifier = Modifier.height(48.dp),
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = EmeraldContainer,
                            selectedLabelColor = EmeraldPrimary
                        )
                    )
                }
            }
        }

        // Full market table grouped honestly
        items(filteredInstruments, key = { it.symbol }) { inst ->
            val q: MarketQuote? = state.quotes[inst.symbol]
            val selected = inst.symbol == state.selectedSymbol
            val isWatched = inst.symbol in watchlistSymbols
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (selected) EmeraldContainer.copy(alpha = 0.5f) else ObsidianSurface)
                    .border(1.dp, if (selected) EmeraldPrimary.copy(alpha = 0.5f) else ObsidianBorder, RoundedCornerShape(12.dp))
                    .clickable { onSelectSymbol(inst.symbol) }
                    .padding(start = 14.dp, top = 12.dp, bottom = 12.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(inst.symbol, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold))
                        Spacer(Modifier.width(8.dp))
                        val pillColor = when (inst.assetClass) {
                            AssetClass.METALS -> GoldAccent
                            AssetClass.DERIV -> CyanInfo
                            AssetClass.FOREX -> EmeraldPrimary
                            else -> TextSecondary
                        }
                        StatusPill(inst.assetClass.label, pillColor, ObsidianSurfaceVariant)
                    }
                    Spacer(Modifier.height(4.dp))
                    val activeProviderText = com.example.ui.components.formatActiveProviderLabel(
                        symbol = inst.symbol,
                        defaultProviderName = inst.provider.displayName,
                        quote = q
                    )
                    val liveHighlight = com.example.ui.components.isLiveProviderHighlight(q)
                    Text(
                        text = if (q?.feedStatus == FeedStatus.ERROR && !q.statusDetail.isNullOrBlank()) {
                            q.statusDetail
                        } else {
                            activeProviderText + (q?.providerSymbol?.let { " ($it)" } ?: "")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = when {
                            liveHighlight -> BullishGreen
                            q?.feedStatus == FeedStatus.ERROR -> AmberWarn
                            q?.feedStatus == FeedStatus.DELAYED -> AmberWarn
                            else -> TextTertiary
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.width(8.dp))
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        text = if (q?.price != null) FormatUtils.formatPrice(q.price, inst.symbol) else "N/A",
                        style = MonoPriceMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(Modifier.height(4.dp))
                    FeedStatusBadge(
                        status = q?.feedStatus ?: FeedStatus.UNAVAILABLE,
                        connectionStatus = q?.connectionStatus
                    )
                }
                IconButton(onClick = { onToggleWatchlist(inst.symbol) }) {
                    Icon(
                        imageVector = if (isWatched) Icons.Filled.Star else Icons.Outlined.StarOutline,
                        contentDescription = if (isWatched) "Remove ${inst.symbol} from watchlist" else "Watch ${inst.symbol} for signals",
                        tint = if (isWatched) GoldAccent else TextTertiary
                    )
                }
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}
