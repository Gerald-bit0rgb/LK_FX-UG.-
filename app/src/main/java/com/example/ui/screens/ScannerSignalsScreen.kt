package com.example.ui.screens

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.Radar
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.FormatUtils
import com.example.core.SignalNotificationHelper
import com.example.data.model.AssetClass
import com.example.data.model.JournalTrade
import com.example.data.model.MarketBias
import com.example.data.model.MarketQuote
import com.example.data.model.MtfConfig
import com.example.data.model.ProviderType
import com.example.data.model.SetupStatus
import com.example.data.model.SignalDecision
import com.example.data.model.SpreadGuardConfig
import com.example.data.model.SupportedInstruments
import com.example.data.model.TradePlan
import com.example.data.model.WatchlistPairScanState
import com.example.data.network.EconomicEvent
import com.example.domain.engine.TradeLifecycleEngine
import com.example.ui.components.BiasBadge
import com.example.ui.components.CopyablePriceCell
import com.example.ui.components.EmptyStateView
import com.example.ui.components.LiveQuoteSpreadGuardDialog
import com.example.ui.components.LoadingStateView
import com.example.ui.components.SectionHeader
import com.example.ui.components.SetupStatusBadge
import com.example.ui.components.SignalQuickActionRow
import com.example.ui.components.SignalTimeframeSelectorCard
import com.example.ui.components.StatusPill
import com.example.ui.components.TerminalCard
import com.example.ui.components.formatActiveProviderLabel
import com.example.ui.components.isLiveProviderHighlight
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
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.TextOnEmerald
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.TextTertiary
import com.example.ui.viewmodel.MarketUiState

@Composable
fun ScannerSignalsScreen(
    state: MarketUiState,
    manualWatchlistSymbols: Set<String> = emptySet(),
    autoWatchlistSymbols: Set<String> = emptySet(),
    defaultBalance: Double = 10_000.0,
    defaultRiskPct: Double = 1.0,
    onRunScan: () -> Unit,
    onCheckWatchlist: () -> Unit = {},
    onToggleWatchlist: (String) -> Unit = {},
    onInspectSymbol: (String) -> Unit,
    onLogSignalToJournal: (JournalTrade) -> Unit,
    onUpdateMtfConfig: (MtfConfig) -> Unit = {},
    onSendToRiskCalc: (symbol: String, direction: MarketBias, entry: Double, sl: Double, tp: Double) -> Unit = { _, _, _, _, _ -> },
    spreadGuardConfig: SpreadGuardConfig = SpreadGuardConfig(),
    onUpdateSpreadGuard: (SpreadGuardConfig, String?) -> Unit = { _, _ -> }
) {
    val context = LocalContext.current
    var statusFilter by remember { mutableStateOf<SetupStatus?>(null) }
    var classFilter by remember { mutableStateOf<AssetClass?>(null) }
    var searchQuery by remember { mutableStateOf("") }
    var showAddPairDialog by remember { mutableStateOf(false) }
    var spreadGuardDialogSymbol by remember { mutableStateOf<String?>(null) }
    var hasNotifPerm by remember { mutableStateOf(SignalNotificationHelper.hasNotificationPermission(context)) }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasNotifPerm = granted
    }
    val combinedWatchlist = remember(manualWatchlistSymbols, autoWatchlistSymbols) {
        (manualWatchlistSymbols + autoWatchlistSymbols).sorted()
    }
    val filtered = remember(state.scannerRows, statusFilter, classFilter, searchQuery) {
        val q = searchQuery.trim()
        state.scannerRows.filter { row ->
            (statusFilter == null || row.mtf.status == statusFilter) &&
                (classFilter == null || row.instrument.assetClass == classFilter) &&
                (q.isEmpty() || row.instrument.symbol.contains(q, ignoreCase = true) ||
                    row.instrument.displayName.contains(q, ignoreCase = true))
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "signal_watchlist_header") {
            SectionHeader(
                title = "SMC Signal Watchlist (${combinedWatchlist.size})",
                subtitle = "${manualWatchlistSymbols.size} manual (protected) · ${autoWatchlistSymbols.size} auto-managed by scanner · unified DTF→ETF→CETF engine",
                trailing = {
                    OutlinedButton(
                        onClick = { showAddPairDialog = true },
                        modifier = Modifier.height(48.dp).testTag("add_watchlist_pair_button")
                    ) {
                        Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Add Pair")
                    }
                }
            )
        }

        if (!hasNotifPerm && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            item(key = "notif_perm_banner") {
                TerminalCard(borderColor = AmberWarn.copy(alpha = 0.5f)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Enable Phone Notifications", style = MaterialTheme.typography.titleSmall, color = AmberWarn)
                            Spacer(Modifier.height(2.dp))
                            Text(
                                "Allow notifications so confirmed CETF CHoCH/MSS setups alert you with Entry, SL, TP1, and TP2.",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Button(
                            onClick = { permLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
                            modifier = Modifier.height(48.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = EmeraldPrimary, contentColor = TextOnEmerald)
                        ) {
                            Icon(Icons.Outlined.NotificationsActive, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Allow")
                        }
                    }
                }
            }
        }

        if (combinedWatchlist.isEmpty()) {
            item(key = "watchlist_empty") {
                TerminalCard {
                    Text("Your SMC Watchlist is empty", style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Tap Add Pair to protect manual picks, or run the Market Screener below to automatically add DTF+ETF aligned instruments.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )
                }
            }
        } else {
            item(key = "watchlist_check_now") {
                val busy = state.watchlistChecking || state.autoMonitorStatus.scanningNow
                val progressText = if (busy) {
                    state.autoMonitorStatus.engineStatus.takeIf { it.startsWith("Scanning") }
                        ?: "Scanning Watchlist..."
                } else {
                    "Evaluate Watchlist (${combinedWatchlist.size})"
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onCheckWatchlist,
                        enabled = !busy,
                        modifier = Modifier.weight(1f).height(48.dp).testTag("check_watchlist_button")
                    ) {
                        Icon(Icons.Outlined.NotificationsActive, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(progressText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(
                        onClick = { spreadGuardDialogSymbol = state.selectedSymbol },
                        modifier = Modifier.height(48.dp).testTag("watchlist_spread_guard_button")
                    ) {
                        Icon(Icons.Outlined.Tune, contentDescription = "Spread Guard settings", modifier = Modifier.size(18.dp), tint = CyanInfo)
                        Spacer(Modifier.width(4.dp))
                        Text("Spread")
                    }
                }
            }

            items(combinedWatchlist, key = { "watch_$it" }) { sym ->
                val isManual = sym in manualWatchlistSymbols
                val isAuto = sym in autoWatchlistSymbols
                val inst = SupportedInstruments.bySymbol(sym)
                val q = state.quotes[sym]
                val snap = state.smcSnapshotsBySymbol[sym.uppercase()]
                val pairScan = state.autoMonitorStatus.pairStatuses[sym.uppercase()]
                    ?: state.autoMonitorStatus.pairStatuses[sym]
                val plan = snap?.toTradePlanOrNull()
                val pairHasError = pairScan?.state == WatchlistPairScanState.ERROR
                val border = when {
                    plan?.direction == MarketBias.BULLISH -> BullishGreen.copy(alpha = 0.55f)
                    plan?.direction == MarketBias.BEARISH -> BearishRed.copy(alpha = 0.55f)
                    pairHasError -> BearishRed.copy(alpha = 0.45f)
                    else -> ObsidianBorder
                }
                TerminalCard(borderColor = border, onClick = { onInspectSymbol(sym) }) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = if (isManual) Icons.Filled.Star else Icons.Outlined.Radar,
                                    contentDescription = if (isManual) "Manual watchlist pair" else "Auto-managed scanner pair",
                                    tint = if (isManual) GoldAccent else CyanInfo,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(sym, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold))
                                StatusPill(
                                    text = if (isManual) "MANUAL" else "AUTO",
                                    color = if (isManual) GoldAccent else CyanInfo,
                                    backgroundColor = if (isManual) AmberContainer else CyanContainer
                                )
                            }
                            Text(
                                "Live: ${FormatUtils.formatPrice(q?.price, sym)} · " +
                                    formatActiveProviderLabel(sym, inst.provider.displayName, q).substringAfter("— ").trim(),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (isLiveProviderHighlight(q)) BullishGreen else TextTertiary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        when {
                            pairHasError && pairScan != null -> {
                                StatusPill(text = pairScan.state.label, color = BearishRed, backgroundColor = BearishRedMuted)
                            }
                            snap != null -> {
                                val (pillLabel, decFg, decBg) = when {
                                    snap.isApprovedSignal && snap.decision == SignalDecision.BUY ->
                                        Triple("BUY", BullishGreen, BullishGreenMuted)
                                    snap.isApprovedSignal && snap.decision == SignalDecision.SELL ->
                                        Triple("SELL", BearishRed, BearishRedMuted)
                                    snap.decision.isActionable && !snap.isApprovedSignal ->
                                        Triple("${snap.decision.label} · REJ", BearishRed, BearishRedMuted)
                                    snap.decision == SignalDecision.WAIT ->
                                        Triple("WAIT", AmberWarn, AmberContainer)
                                    else ->
                                        Triple(snap.decision.label, CyanInfo, CyanContainer)
                                }
                                StatusPill(text = pillLabel, color = decFg, backgroundColor = decBg, showDot = snap.isApprovedSignal)
                            }
                            pairScan != null -> {
                                StatusPill(text = pairScan.state.label, color = AmberWarn, backgroundColor = AmberContainer)
                            }
                        }
                        if (isManual) {
                            IconButton(onClick = { onToggleWatchlist(sym) }) {
                                Icon(Icons.Outlined.Close, contentDescription = "Remove manual $sym from watchlist", tint = TextTertiary)
                            }
                        }
                    }

                    if (snap != null) {
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            BiasBadge(snap.dtf.bias)
                            if (plan != null) SignalDirectionPill(plan.direction)
                            Text(
                                "ETF: ${snap.etf.bias.label} · CETF: ${snap.cetf.bias.label}",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextSecondary
                            )
                        }
                        snap.htfPdArrayInteraction?.let { inter ->
                            Spacer(Modifier.height(4.dp))
                            val zoneTag = inter.pdArray.zoneClassification?.label?.let { " · $it" }.orEmpty()
                            Text(
                                "HTF PD Array: ${inter.pdArray.sourceRole.shortLabel} ${inter.pdArray.timeframe} ${inter.pdArray.type.label}$zoneTag" +
                                    (snap.confirmationEventType?.let { " · CETF ${it.label}" } ?: ""),
                                style = MaterialTheme.typography.labelSmall,
                                color = CyanInfo
                            )
                        }
                        if (pairHasError && pairScan != null) {
                            Spacer(Modifier.height(6.dp))
                            Text(pairScan.detail, style = MaterialTheme.typography.bodySmall, color = TextSecondary, maxLines = 2)
                        } else if (plan != null) {
                            Spacer(Modifier.height(10.dp))
                            SignalPlanGrid(
                                symbol = sym,
                                plan = plan,
                                strategyLabel = "LK_FX SMC ${snap.dtf.timeframe}/${snap.etf.timeframe}/${snap.cetf.timeframe}",
                                entryReason = snap.summaryExplanation,
                                signalId = "${sym}_smc_${snap.eventKey.ifBlank { snap.id }}",
                                quotes = state.quotes,
                                calendarEvents = state.calendarEvents,
                                defaultBalance = defaultBalance,
                                defaultRiskPct = defaultRiskPct,
                                onLogSignalToJournal = onLogSignalToJournal,
                                onSendToRiskCalc = onSendToRiskCalc
                            )
                        } else {
                            Spacer(Modifier.height(6.dp))
                            val reason = snap.rejectionReasons.firstOrNull()
                                ?: snap.missingConfirmations.firstOrNull()
                                ?: snap.summaryExplanation
                            Text(
                                reason.ifBlank { "Awaiting aligned DTF/ETF HTF PD-array reaction and closed-candle CETF CHoCH/MSS." },
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary
                            )
                            if (snap.rejectionReasons.any { it.contains("Spread", ignoreCase = true) || it.contains("Quote", ignoreCase = true) }) {
                                Spacer(Modifier.height(8.dp))
                                OutlinedButton(
                                    onClick = { spreadGuardDialogSymbol = sym },
                                    modifier = Modifier.fillMaxWidth().height(48.dp).testTag("edit_spread_guard_${sym.lowercase()}")
                                ) {
                                    Icon(Icons.Outlined.Tune, contentDescription = null, modifier = Modifier.size(18.dp), tint = CyanInfo)
                                    Spacer(Modifier.width(6.dp))
                                    Text("Edit Spread Guard ($sym)")
                                }
                            }
                        }
                    } else {
                        Spacer(Modifier.height(4.dp))
                        val detailText = when {
                            pairHasError && pairScan != null -> pairScan.detail
                            !pairScan?.detail.isNullOrBlank() -> pairScan!!.detail
                            isAuto -> "Added automatically (DTF & ETF aligned). Tap Evaluate Watchlist to run full 3-TF check."
                            else -> "Tap Evaluate Watchlist or wait for the next closed candle."
                        }
                        Text(
                            detailText,
                            style = MaterialTheme.typography.bodySmall,
                            color = TextTertiary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        item {
            HorizontalDivider(color = ObsidianBorder)
            Spacer(Modifier.height(4.dp))
            SectionHeader(
                title = "SMC Market Screener",
                subtitle = "Scans available instruments for DTF & ETF alignment (${state.mtfConfig.directionTf.code} == ${state.mtfConfig.middleTf.code}). Adds aligned pairs to AUTO watchlist and removes misaligned AUTO pairs (manual picks are never deleted)."
            )
            Spacer(Modifier.height(10.dp))
            SignalTimeframeSelectorCard(
                config = state.mtfConfig,
                onUpdate = onUpdateMtfConfig
            )
            Spacer(Modifier.height(10.dp))
            Button(
                onClick = onRunScan,
                enabled = !state.scannerLoading,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("run_scanner_button"),
                colors = ButtonDefaults.buttonColors(containerColor = EmeraldPrimary, contentColor = TextOnEmerald)
            ) {
                Icon(Icons.Outlined.Refresh, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(if (state.scannerLoading) "Scanning Instruments..." else "Scan Markets & Sync Auto Watchlist")
            }
        }

        item {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text("Filter scanned pairs (e.g. XAU, EUR, BTC, V75)...") },
                singleLine = true,
                trailingIcon = if (searchQuery.isNotEmpty()) {
                    {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(Icons.Outlined.Close, contentDescription = "Clear search")
                        }
                    }
                } else null,
                modifier = Modifier.fillMaxWidth().testTag("scanner_search_input")
            )
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilterChip(
                    selected = classFilter == null,
                    onClick = { classFilter = null },
                    label = { Text("All Markets") },
                    modifier = Modifier.height(48.dp)
                )
                AssetClass.entries.forEach { ac ->
                    FilterChip(
                        selected = classFilter == ac,
                        onClick = { classFilter = if (classFilter == ac) null else ac },
                        label = { Text(ac.label) },
                        modifier = Modifier.height(48.dp)
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilterChip(
                    selected = statusFilter == null,
                    onClick = { statusFilter = null },
                    label = { Text("All (${state.scannerRows.size})") },
                    modifier = Modifier.height(48.dp)
                )
                SetupStatus.entries.forEach { st ->
                    val count = state.scannerRows.count { it.mtf.status == st }
                    FilterChip(
                        selected = statusFilter == st,
                        onClick = { statusFilter = if (statusFilter == st) null else st },
                        label = { Text("${st.label} ($count)") },
                        modifier = Modifier.height(48.dp)
                    )
                }
            }
        }

        when {
            state.scannerLoading -> item { LoadingStateView("Running unified 3-TF SMC engine across live instruments...") }
            filtered.isEmpty() -> item {
                EmptyStateView(
                    icon = Icons.Outlined.Radar,
                    title = if (state.scannerRows.isEmpty()) "No scan executed yet" else "No matching setups",
                    message = "Tap Scan Markets to find DTF+ETF aligned instruments across Deriv, OANDA Forex/Metals/Indices, and Binance Crypto.",
                    actionLabel = "Run Scan",
                    onAction = onRunScan
                )
            }
            else -> items(filtered, key = { it.instrument.symbol }) { row ->
                val mtf = row.mtf
                val snap = state.smcSnapshotsBySymbol[row.instrument.symbol.uppercase()]
                val plan = snap?.toTradePlanOrNull()
                val isManual = row.instrument.symbol in manualWatchlistSymbols
                val isAuto = row.instrument.symbol in autoWatchlistSymbols
                TerminalCard(onClick = { onInspectSymbol(row.instrument.symbol) }) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(row.instrument.symbol, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold))
                                if (isManual) {
                                    StatusPill("MANUAL", GoldAccent, AmberContainer)
                                } else if (isAuto) {
                                    StatusPill("AUTO", CyanInfo, CyanContainer)
                                }
                            }
                            Spacer(Modifier.height(2.dp))
                            Text(
                                "Price: ${FormatUtils.formatPrice(row.quote?.price, row.instrument.symbol)} · " +
                                    formatActiveProviderLabel(row.instrument.symbol, row.instrument.provider.displayName, row.quote).substringAfter("— ").trim(),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (isLiveProviderHighlight(row.quote)) BullishGreen else TextTertiary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        IconButton(onClick = { onToggleWatchlist(row.instrument.symbol) }) {
                            Icon(
                                imageVector = if (isManual) Icons.Filled.Star else Icons.Outlined.StarOutline,
                                contentDescription = if (isManual) "Remove from manual watchlist" else "Pin to manual watchlist",
                                tint = if (isManual) GoldAccent else TextSecondary
                            )
                        }
                        SetupStatusBadge(mtf.status)
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        BiasBadge(mtf.directionAnalysis.bias)
                        if (plan != null) SignalDirectionPill(plan.direction)
                        Text(
                            "ETF: ${mtf.middleAnalysis.bias.label} · CETF: ${mtf.entryAnalysis.bias.label}",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (plan != null) {
                        Spacer(Modifier.height(10.dp))
                        SignalPlanGrid(
                            symbol = row.instrument.symbol,
                            plan = plan,
                            strategyLabel = "SMC ${snap.dtf.timeframe}/${snap.etf.timeframe}/${snap.cetf.timeframe}",
                            entryReason = snap.summaryExplanation,
                            signalId = "${row.instrument.symbol}_smc_${snap.eventKey.ifBlank { snap.id }}",
                            quotes = state.quotes,
                            calendarEvents = state.calendarEvents,
                            defaultBalance = defaultBalance,
                            defaultRiskPct = defaultRiskPct,
                            onLogSignalToJournal = onLogSignalToJournal,
                            onSendToRiskCalc = onSendToRiskCalc
                        )
                    } else {
                        val reason = snap?.rejectionReasons?.firstOrNull()
                            ?: snap?.missingConfirmations?.firstOrNull()
                            ?: mtf.missingConditions.firstOrNull()
                        if (!reason.isNullOrBlank()) {
                            Spacer(Modifier.height(8.dp))
                            Text(reason, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                            if (reason.contains("Spread", ignoreCase = true) || reason.contains("Quote", ignoreCase = true)) {
                                Spacer(Modifier.height(8.dp))
                                OutlinedButton(
                                    onClick = { spreadGuardDialogSymbol = row.instrument.symbol },
                                    modifier = Modifier.fillMaxWidth().height(48.dp)
                                ) {
                                    Icon(Icons.Outlined.Tune, contentDescription = null, modifier = Modifier.size(18.dp), tint = CyanInfo)
                                    Spacer(Modifier.width(6.dp))
                                    Text("Edit Spread Guard (${row.instrument.symbol})")
                                }
                            }
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }

    if (showAddPairDialog) {
        AddWatchlistPairDialog(
            manualWatchlistSymbols = manualWatchlistSymbols,
            onToggle = { sym ->
                val adding = sym !in manualWatchlistSymbols
                onToggleWatchlist(sym)
                if (adding && !hasNotifPerm && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    permLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            },
            onDismiss = { showAddPairDialog = false }
        )
    }

    spreadGuardDialogSymbol?.let { sym ->
        val clean = sym.uppercase()
        LiveQuoteSpreadGuardDialog(
            symbol = clean,
            quote = state.quotes[clean] ?: state.quotes[sym],
            snapshot = state.smcSnapshotsBySymbol[clean],
            config = spreadGuardConfig,
            onSave = { onUpdateSpreadGuard(it, clean) },
            onDismiss = { spreadGuardDialogSymbol = null }
        )
    }
}

@Composable
private fun AddWatchlistPairDialog(
    manualWatchlistSymbols: Set<String>,
    onToggle: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var query by remember { mutableStateOf("") }
    val signalCapable = remember {
        SupportedInstruments.list.filter {
            it.provider == ProviderType.BINANCE_PUBLIC ||
                it.provider == ProviderType.DERIV_PUBLIC ||
                it.provider == ProviderType.OANDA_PROXY
        }
    }
    val matches = remember(query, signalCapable) {
        val q = query.trim()
        if (q.isEmpty()) signalCapable
        else signalCapable.filter {
            it.symbol.contains(q, ignoreCase = true) ||
                it.displayName.contains(q, ignoreCase = true) ||
                it.assetClass.label.contains(q, ignoreCase = true)
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Manual Watchlist Pairs") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Manually pinned pairs are never removed by the automatic market scanner.",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary
                )
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("Search BTC, V75, EURUSD...") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                    items(matches, key = { it.symbol }) { inst ->
                        val added = inst.symbol in manualWatchlistSymbols
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onToggle(inst.symbol) }
                                .padding(vertical = 10.dp, horizontal = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(inst.symbol, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold))
                                Text(
                                    "${inst.displayName} · ${inst.assetClass.label}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TextTertiary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Icon(
                                imageVector = if (added) Icons.Filled.Star else Icons.Outlined.StarOutline,
                                contentDescription = if (added) "Remove" else "Add",
                                tint = if (added) GoldAccent else TextSecondary
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Done") }
        }
    )
}

@Composable
private fun SignalDirectionPill(direction: MarketBias) {
    val isLong = direction == MarketBias.BULLISH
    StatusPill(
        text = if (isLong) "BUY / LONG" else "SELL / SHORT",
        color = if (isLong) BullishGreen else BearishRed,
        backgroundColor = if (isLong) BullishGreenMuted else BearishRedMuted
    )
}

@Composable
private fun SignalPlanGrid(
    symbol: String,
    plan: TradePlan,
    strategyLabel: String,
    entryReason: String,
    signalId: String,
    quotes: Map<String, MarketQuote>,
    calendarEvents: List<EconomicEvent>,
    defaultBalance: Double,
    defaultRiskPct: Double,
    onLogSignalToJournal: (JournalTrade) -> Unit,
    onSendToRiskCalc: (symbol: String, direction: MarketBias, entry: Double, sl: Double, tp: Double) -> Unit
) {
    val entryZone = "${FormatUtils.formatPrice(plan.entryZoneLow, symbol)}–${FormatUtils.formatPrice(plan.entryZoneHigh, symbol)}"
    val lotBadge = remember(symbol, plan, defaultBalance, defaultRiskPct, quotes) {
        TradeLifecycleEngine.formatLotBadge(symbol, plan, defaultBalance, defaultRiskPct, quotes)
    }
    val newsWarn = remember(symbol, calendarEvents) {
        TradeLifecycleEngine.findUpcomingNewsWarning(symbol, calendarEvents)
    }
    if (lotBadge != null || newsWarn != null || plan.spreadWarning != null) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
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
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        CopyablePriceCell("Entry", FormatUtils.formatPrice(plan.entryMid, symbol), GoldAccent, Modifier.weight(1f))
        CopyablePriceCell("Stop Loss (SL)", FormatUtils.formatPrice(plan.stopLoss, symbol), BearishRed, Modifier.weight(1f), copyLabel = "SL")
    }
    Spacer(Modifier.height(8.dp))
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        CopyablePriceCell("TP1 (${FormatUtils.formatRatio(plan.riskRewardTp1)})", FormatUtils.formatPrice(plan.takeProfit1, symbol), CyanInfo, Modifier.weight(1f), copyLabel = "TP1")
        CopyablePriceCell("TP2 (${FormatUtils.formatRatio(plan.riskRewardTp2)})", FormatUtils.formatPrice(plan.takeProfit2, symbol), BullishGreen, Modifier.weight(1f), copyLabel = "TP2")
    }
    Spacer(Modifier.height(6.dp))
    Text(
        text = "Tap any price to copy · Zone: $entryZone · ${plan.evidence.firstOrNull() ?: ""}",
        style = MaterialTheme.typography.labelSmall,
        color = TextTertiary,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis
    )
    Spacer(Modifier.height(10.dp))
    SignalQuickActionRow(
        symbol = symbol,
        plan = plan,
        onSendToRiskCalc = {
            onSendToRiskCalc(symbol, plan.direction, plan.entryMid, plan.stopLoss, plan.takeProfit2)
        }
    )
    Spacer(Modifier.height(8.dp))
    OutlinedButton(
        onClick = {
            val autoSize = TradeLifecycleEngine.calculateRecommendedSize(
                symbol = symbol,
                plan = plan,
                balance = defaultBalance,
                riskPercent = defaultRiskPct,
                quotes = quotes
            ) ?: 0.0
            onLogSignalToJournal(
                JournalTrade(
                    symbol = symbol,
                    direction = if (plan.direction == MarketBias.BULLISH) "LONG" else "SHORT",
                    status = "OPEN",
                    entryPrice = plan.entryMid,
                    stopLoss = plan.stopLoss,
                    takeProfit = plan.takeProfit2,
                    positionSize = autoSize,
                    riskPercent = defaultRiskPct,
                    plannedRr = plan.riskRewardTp2,
                    timeframe = plan.timeframe,
                    strategy = strategyLabel,
                    setupNotes = "TP1: ${FormatUtils.formatPrice(plan.takeProfit1, symbol)} (${FormatUtils.formatRatio(plan.riskRewardTp1)}) | TP2: ${FormatUtils.formatPrice(plan.takeProfit2, symbol)} (${FormatUtils.formatRatio(plan.riskRewardTp2)}) | ${plan.evidence.joinToString("; ")}",
                    entryReason = entryReason,
                    signalId = signalId
                )
            )
        },
        modifier = Modifier.fillMaxWidth().height(48.dp)
    ) {
        Text("Send Signal to Trading Journal", maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
