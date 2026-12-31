package com.example.ui.screens

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AddAlert
import androidx.compose.material.icons.outlined.BookmarkAdd
import androidx.compose.material.icons.outlined.Bookmarks
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.FormatUtils
import com.example.core.TimeUtils
import com.example.data.model.JournalTrade
import com.example.data.model.MarketBias
import com.example.data.model.MtfConfig
import com.example.data.model.PriceAlert
import com.example.data.model.SavedAnalysis
import com.example.data.model.SignalDecision
import com.example.data.model.SignalDiagnosticReport
import com.example.data.model.SpreadGuardConfig
import com.example.data.model.VerificationStatus
import com.example.domain.engine.TradeLifecycleEngine
import com.example.ui.components.AutoMonitorStatusCard
import com.example.ui.components.BiasBadge
import com.example.ui.components.CopyablePriceCell
import com.example.ui.components.ErrorStateView
import com.example.ui.components.LiveQuoteSpreadGuardDialog
import com.example.ui.components.LoadingStateView
import com.example.ui.components.MetricCell
import com.example.ui.components.QuickPriceAlertDialog
import com.example.ui.components.SafetyChecklistCard
import com.example.ui.components.SectionHeader
import com.example.ui.components.SignalQuickActionRow
import com.example.ui.components.SignalTimeframeSelectorCard
import com.example.ui.components.SmcSignalHistoryCard
import com.example.ui.components.StatusPill
import com.example.ui.components.TerminalCard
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
import com.example.ui.theme.ObsidianSurface
import com.example.ui.theme.TextOnEmerald
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.TextTertiary
import com.example.ui.theme.VioletAccent
import com.example.ui.viewmodel.MarketUiState

@Composable
fun AnalysisScreen(
    state: MarketUiState,
    tzId: String,
    manualWatchlistCount: Int = 0,
    autoWatchlistCount: Int = 0,
    defaultBalance: Double = 10_000.0,
    defaultRiskPct: Double = 1.0,
    onUpdateMtfConfig: (MtfConfig) -> Unit,
    onRunMtf: () -> Unit,
    onArchiveAnalysis: (SavedAnalysis) -> Unit,
    onAddAlert: (PriceAlert) -> Unit = {},
    onLogSignalToJournal: (JournalTrade) -> Unit = {},
    onOpenSavedAnalyses: () -> Unit = {},
    onInspectSymbol: (String) -> Unit = {},
    onSendToRiskCalc: (symbol: String, direction: MarketBias, entry: Double, sl: Double, tp: Double) -> Unit = { _, _, _, _, _ -> },
    onToggleAutoSmcMonitor: (Boolean) -> Unit = {},
    onScanWatchlistSmc: (force: Boolean) -> Unit = {},
    spreadGuardConfig: SpreadGuardConfig = SpreadGuardConfig(),
    onUpdateSpreadGuard: (SpreadGuardConfig, String?) -> Unit = { _, _ -> }
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    val tabs = listOf("SMC Decision", "Signal History")

    Column(modifier = Modifier.fillMaxSize()) {
        PrimaryTabRow(selectedTabIndex = selectedTab, containerColor = ObsidianSurface) {
            tabs.forEachIndexed { idx, title ->
                Tab(
                    selected = selectedTab == idx,
                    onClick = { selectedTab = idx },
                    text = { Text(title, style = MaterialTheme.typography.labelLarge) },
                    modifier = Modifier.height(48.dp)
                )
            }
        }

        when (selectedTab) {
            0 -> SmcDecisionTab(
                state = state,
                tzId = tzId,
                manualWatchlistCount = manualWatchlistCount,
                autoWatchlistCount = autoWatchlistCount,
                defaultBalance = defaultBalance,
                defaultRiskPct = defaultRiskPct,
                onUpdateMtfConfig = onUpdateMtfConfig,
                onRunMtf = onRunMtf,
                onArchive = onArchiveAnalysis,
                onAddAlert = onAddAlert,
                onLogSignalToJournal = onLogSignalToJournal,
                onOpenSavedAnalyses = onOpenSavedAnalyses,
                onSendToRiskCalc = onSendToRiskCalc,
                onToggleAutoSmcMonitor = onToggleAutoSmcMonitor,
                onScanWatchlistSmc = onScanWatchlistSmc,
                spreadGuardConfig = spreadGuardConfig,
                onUpdateSpreadGuard = onUpdateSpreadGuard
            )
            1 -> SmcHistoryTab(
                state = state,
                tzId = tzId,
                onOpenSavedAnalyses = onOpenSavedAnalyses,
                onInspectSymbol = onInspectSymbol
            )
        }
    }
}

@Composable
private fun SmcDecisionTab(
    state: MarketUiState,
    tzId: String,
    manualWatchlistCount: Int,
    autoWatchlistCount: Int,
    defaultBalance: Double,
    defaultRiskPct: Double,
    onUpdateMtfConfig: (MtfConfig) -> Unit,
    onRunMtf: () -> Unit,
    onArchive: (SavedAnalysis) -> Unit,
    onAddAlert: (PriceAlert) -> Unit,
    onLogSignalToJournal: (JournalTrade) -> Unit,
    onOpenSavedAnalyses: () -> Unit,
    onSendToRiskCalc: (symbol: String, direction: MarketBias, entry: Double, sl: Double, tp: Double) -> Unit,
    onToggleAutoSmcMonitor: (Boolean) -> Unit,
    onScanWatchlistSmc: (force: Boolean) -> Unit,
    spreadGuardConfig: SpreadGuardConfig,
    onUpdateSpreadGuard: (SpreadGuardConfig, String?) -> Unit
) {
    var showAlertDialog by remember { mutableStateOf(false) }
    var showSpreadGuardDialog by remember { mutableStateOf(false) }
    val snap = state.smcSnapshot
    val plan = snap?.toTradePlanOrNull()

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            SignalTimeframeSelectorCard(
                config = state.mtfConfig,
                title = "3-Timeframe Hierarchy: DTF → ETF → CETF (${state.selectedSymbol})",
                onUpdate = onUpdateMtfConfig
            )
        }

        item {
            AutoMonitorStatusCard(
                status = state.autoMonitorStatus,
                manualCount = manualWatchlistCount,
                autoCount = autoWatchlistCount,
                tzId = tzId,
                onToggleEnabled = onToggleAutoSmcMonitor,
                onScanWatchlistNow = { onScanWatchlistSmc(true) }
            )
        }

        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = onRunMtf,
                    enabled = !state.mtfLoading,
                    modifier = Modifier.weight(1f).height(48.dp).testTag("run_mtf_button"),
                    colors = ButtonDefaults.buttonColors(containerColor = EmeraldPrimary, contentColor = TextOnEmerald)
                ) {
                    Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Evaluate ${state.selectedSymbol}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(
                    onClick = onOpenSavedAnalyses,
                    modifier = Modifier.height(48.dp).testTag("open_saved_analyses_button")
                ) {
                    Icon(Icons.Outlined.Bookmarks, contentDescription = "View saved snapshots", tint = VioletAccent)
                }
            }
        }

        when {
            state.mtfLoading -> item { LoadingStateView("Evaluating DTF → ETF → CETF closed candles...") }
            state.mtfError != null -> item { ErrorStateView(state.mtfError, onRetry = onRunMtf) }
            snap != null -> {
                item {
                    val (decColor, decBg) = when {
                        snap.isApprovedSignal && snap.decision == SignalDecision.BUY -> BullishGreen to BullishGreenMuted
                        snap.isApprovedSignal && snap.decision == SignalDecision.SELL -> BearishRed to BearishRedMuted
                        snap.decision.isActionable && !snap.isApprovedSignal -> BearishRed to BearishRedMuted
                        snap.decision == SignalDecision.WAIT -> AmberWarn to AmberContainer
                        else -> CyanInfo to CyanContainer
                    }
                    TerminalCard(borderColor = if (snap.isApprovedSignal) decColor.copy(alpha = 0.6f) else com.example.ui.theme.ObsidianBorder) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Unified SMC Verdict (${snap.symbol})", style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "${snap.dtf.timeframe}→${snap.etf.timeframe}→${snap.cetf.timeframe} · ${TimeUtils.formatTimeOnly(snap.generatedAtMs, tzId)} ${TimeUtils.tzShortLabel(tzId)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TextTertiary
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            val label = if (snap.decision.isActionable && !snap.isApprovedSignal) "${snap.decision.label} · REJ" else snap.decision.label
                            StatusPill(label, decColor, decBg, showDot = snap.isApprovedSignal)
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(snap.summaryExplanation, style = MaterialTheme.typography.bodySmall, color = TextSecondary)

                        snap.htfPdArrayInteraction?.let { inter ->
                            Spacer(Modifier.height(8.dp))
                            val zoneLabel = inter.pdArray.zoneClassification?.label
                            val eqSuffix = snap.etfDealingRange?.let { " · ETF 50% EQ ${FormatUtils.formatPrice(it.equilibrium, snap.symbol)}" }.orEmpty()
                            Text(
                                "HTF PD Array: ${inter.pdArray.sourceRole.shortLabel} ${inter.pdArray.timeframe} ${inter.pdArray.type.label}" +
                                    (zoneLabel?.let { " [$it]" } ?: "") +
                                    " [${FormatUtils.formatPrice(inter.pdArray.lower, snap.symbol)}–${FormatUtils.formatPrice(inter.pdArray.upper, snap.symbol)}]$eqSuffix",
                                style = MaterialTheme.typography.labelSmall,
                                color = CyanInfo
                            )
                        }
                        snap.confirmationEventType?.let { evType ->
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "Confirmation Event: Closed-candle ${evType.label} (${snap.decision.label})",
                                style = MaterialTheme.typography.labelSmall,
                                color = BullishGreen
                            )
                        }

                        if (plan != null) {
                            Spacer(Modifier.height(10.dp))
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                MetricCell("Entry Zone", "${FormatUtils.formatPrice(plan.entryZoneLow, snap.symbol)}–${FormatUtils.formatPrice(plan.entryZoneHigh, snap.symbol)}", Modifier.weight(1.3f))
                                CopyablePriceCell("Entry Mid", FormatUtils.formatPrice(plan.entryMid, snap.symbol), GoldAccent, Modifier.weight(0.9f), copyLabel = "Entry")
                            }
                            Spacer(Modifier.height(8.dp))
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                CopyablePriceCell("Stop Loss (SL)", FormatUtils.formatPrice(plan.stopLoss, snap.symbol), BearishRed, Modifier.weight(1f), copyLabel = "SL")
                                MetricCell("Direction", if (plan.direction == MarketBias.BULLISH) "BUY / LONG" else "SELL / SHORT", if (plan.direction == MarketBias.BULLISH) BullishGreen else BearishRed, Modifier.weight(1f))
                            }
                            Spacer(Modifier.height(8.dp))
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                CopyablePriceCell("TP1 (${FormatUtils.formatRatio(plan.riskRewardTp1)})", FormatUtils.formatPrice(plan.takeProfit1, snap.symbol), CyanInfo, Modifier.weight(1f), copyLabel = "TP1")
                                CopyablePriceCell("TP2 (${FormatUtils.formatRatio(plan.riskRewardTp2)})", FormatUtils.formatPrice(plan.takeProfit2, snap.symbol), BullishGreen, Modifier.weight(1f), copyLabel = "TP2")
                            }
                            val lotBadge = remember(snap.symbol, plan, defaultBalance, defaultRiskPct, state.quotes) {
                                TradeLifecycleEngine.formatLotBadge(snap.symbol, plan, defaultBalance, defaultRiskPct, state.quotes)
                            }
                            if (lotBadge != null) {
                                Spacer(Modifier.height(8.dp))
                                StatusPill("Size: $lotBadge (${defaultRiskPct}%)", EmeraldPrimary, EmeraldContainer)
                            }
                            Spacer(Modifier.height(8.dp))
                            Text(plan.invalidationReason, style = MaterialTheme.typography.bodySmall, color = AmberWarn)
                            Spacer(Modifier.height(10.dp))
                            SignalQuickActionRow(
                                symbol = snap.symbol,
                                plan = plan,
                                onSendToRiskCalc = {
                                    onSendToRiskCalc(snap.symbol, plan.direction, plan.entryMid, plan.stopLoss, plan.takeProfit2)
                                }
                            )
                            Spacer(Modifier.height(8.dp))
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = {
                                        onLogSignalToJournal(
                                            buildJournalTradeFromPlan(
                                                symbol = snap.symbol,
                                                plan = plan,
                                                balance = defaultBalance,
                                                riskPercent = defaultRiskPct,
                                                quotes = state.quotes,
                                                strategyLabel = "LK_FX SMC ${snap.dtf.timeframe}/${snap.etf.timeframe}/${snap.cetf.timeframe}",
                                                entryReason = snap.summaryExplanation,
                                                signalId = "${snap.symbol}_smc_${snap.eventKey.ifBlank { snap.id }}"
                                            )
                                        )
                                    },
                                    modifier = Modifier.weight(1f).height(48.dp).testTag("analysis_log_journal")
                                ) {
                                    Text("Log to Journal", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                OutlinedButton(
                                    onClick = { showAlertDialog = true },
                                    modifier = Modifier.height(48.dp).testTag("analysis_set_alert")
                                ) {
                                    Icon(Icons.Outlined.AddAlert, contentDescription = "Set price alert", tint = GoldAccent)
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            OutlinedButton(
                                onClick = {
                                    onArchive(
                                        SavedAnalysis(
                                            symbol = snap.symbol,
                                            directionTf = snap.dtf.timeframe,
                                            middleTf = snap.etf.timeframe,
                                            entryTf = snap.cetf.timeframe,
                                            bias = snap.dtf.bias.name,
                                            setupStatus = snap.decision.name,
                                            provider = "SMC_ENGINE",
                                            entryPrice = plan.entryMid,
                                            stopLoss = plan.stopLoss,
                                            takeProfit = plan.takeProfit2,
                                            riskReward = plan.riskRewardTp2,
                                            summary = snap.summaryExplanation,
                                            invalidation = plan.invalidationReason
                                        )
                                    )
                                },
                                modifier = Modifier.fillMaxWidth().height(48.dp)
                            ) {
                                Icon(Icons.Outlined.BookmarkAdd, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Save Snapshot")
                            }
                        } else if (snap.rejectionReasons.isNotEmpty()) {
                            Spacer(Modifier.height(8.dp))
                            snap.rejectionReasons.forEach { reason ->
                                Text("• $reason", style = MaterialTheme.typography.bodySmall, color = BearishRed)
                            }
                            if (snap.rejectionReasons.any { it.contains("Spread", ignoreCase = true) || it.contains("Quote", ignoreCase = true) }) {
                                Spacer(Modifier.height(8.dp))
                                OutlinedButton(
                                    onClick = { showSpreadGuardDialog = true },
                                    modifier = Modifier.fillMaxWidth().height(48.dp).testTag("analysis_edit_spread_guard_button")
                                ) {
                                    Icon(Icons.Outlined.Tune, contentDescription = null, modifier = Modifier.size(18.dp), tint = CyanInfo)
                                    Spacer(Modifier.width(6.dp))
                                    Text("Edit Live Quote & Spread Guard")
                                }
                            }
                        }
                    }
                }

                // DTF -> ETF -> CETF breakdown cards
                items(listOf(snap.dtf, snap.etf, snap.cetf)) { tfSum ->
                    TerminalCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "${tfSum.role.shortLabel} (${tfSum.timeframe}) · ${tfSum.swingSequence.ifBlank { "Structure" }}",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold)
                            )
                            BiasBadge(tfSum.bias)
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(tfSum.summary, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                        tfSum.keyEvidence.take(4).forEach { ev ->
                            Text("• $ev", style = MaterialTheme.typography.labelSmall, color = TextTertiary)
                        }
                    }
                }

                // ETF Dealing Range & P/D Diagnostic Audit (Section 10)
                snap.diagnosticReport?.let { diag ->
                    item {
                        EtfDiagnosticAuditCard(diag = diag, tzId = tzId)
                    }
                }

                // Deterministic Signal Safety Checklist
                item {
                    SafetyChecklistCard(
                        validation = snap.safetyValidation,
                        onEditSpreadGuard = { showSpreadGuardDialog = true }
                    )
                }

                // Recent Closed-Candle Structure Events
                state.mtfResult?.let { mtf ->
                    item {
                        SectionHeader("Recent CETF Structure Events", "Closed-candle events from ${mtf.entryAnalysis.timeframe}")
                    }
                    items(mtf.entryAnalysis.structureEvents.takeLast(6).reversed()) { ev ->
                        TerminalCard {
                            Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                                Text(
                                    "${ev.tier.label} ${ev.direction.label} ${ev.type.label}",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = if (ev.direction == MarketBias.BULLISH) BullishGreen else BearishRed
                                )
                                Text(ev.timeframe, style = MonoPriceSmall, color = TextTertiary)
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(ev.explanation, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }

    if (showAlertDialog) {
        QuickPriceAlertDialog(
            symbol = state.selectedSymbol,
            livePrice = state.selectedQuote?.price,
            plan = plan,
            sessionLevels = state.sessionLevelsBySymbol[state.selectedSymbol] ?: state.sessionLevels,
            timeframeCode = state.mtfConfig.entryTf.code,
            onDismiss = { showAlertDialog = false },
            onCreate = {
                onAddAlert(it)
                showAlertDialog = false
            }
        )
    }

    if (showSpreadGuardDialog) {
        val targetSym = snap?.symbol ?: state.selectedSymbol
        LiveQuoteSpreadGuardDialog(
            symbol = targetSym,
            quote = state.quotes[targetSym] ?: state.selectedQuote,
            snapshot = snap,
            config = spreadGuardConfig,
            onSave = { onUpdateSpreadGuard(it, targetSym) },
            onDismiss = { showSpreadGuardDialog = false }
        )
    }
}

@Composable
private fun SmcHistoryTab(
    state: MarketUiState,
    tzId: String,
    onOpenSavedAnalyses: () -> Unit,
    onInspectSymbol: (String) -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            OutlinedButton(
                onClick = onOpenSavedAnalyses,
                modifier = Modifier.fillMaxWidth().height(48.dp)
            ) {
                Icon(Icons.Outlined.Bookmarks, contentDescription = null, tint = VioletAccent)
                Spacer(Modifier.width(8.dp))
                Text("Open Saved SMC Snapshots")
            }
        }
        item {
            SmcSignalHistoryCard(
                history = state.smcHistory,
                tzId = tzId,
                onInspectSymbol = onInspectSymbol
            )
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun EtfDiagnosticAuditCard(
    diag: SignalDiagnosticReport,
    tzId: String
) {
    val rv = diag.rangeVerification
    val (statusCol, statusBg) = when (diag.rangeStatus) {
        VerificationStatus.VERIFIED -> BullishGreen to BullishGreenMuted
        VerificationStatus.INVALID_OR_MISMATCH -> BearishRed to BearishRedMuted
        VerificationStatus.MISSING -> AmberWarn to AmberContainer
    }
    TerminalCard(
        modifier = Modifier.testTag("etf_diagnostic_audit_card"),
        borderColor = statusCol.copy(alpha = 0.45f)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "ETF Dealing Range & EQ 50% Audit",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold)
                )
                Text(
                    "DTF ${diag.dtfTimeframe} (${diag.dtfBias.label}) → ETF ${diag.etfTimeframe} (${diag.etfBias.label}) → CETF ${diag.cetfTimeframe} (${diag.cetfBias.label})",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextTertiary
                )
            }
            Spacer(Modifier.width(8.dp))
            StatusPill(diag.rangeStatus.label, statusCol, statusBg)
        }
        Spacer(Modifier.height(8.dp))
        val sym = diag.symbol
        val highPx = rv.swingHighPrice?.let { FormatUtils.formatPrice(it, sym) } ?: "N/A"
        val lowPx = rv.swingLowPrice?.let { FormatUtils.formatPrice(it, sym) } ?: "N/A"
        val highTs = rv.swingHighTimeMs?.let { TimeUtils.formatDateTime(it, tzId) } ?: "N/A"
        val lowTs = rv.swingLowTimeMs?.let { TimeUtils.formatDateTime(it, tzId) } ?: "N/A"
        Text(
            "• ETF Swing High: $highPx (idx=${rv.swingHighIndex ?: "-"}, confirmed=${rv.swingHighConfirmed}, $highTs)",
            style = MaterialTheme.typography.labelSmall,
            color = TextSecondary
        )
        Text(
            "• ETF Swing Low:  $lowPx (idx=${rv.swingLowIndex ?: "-"}, confirmed=${rv.swingLowConfirmed}, $lowTs)",
            style = MaterialTheme.typography.labelSmall,
            color = TextSecondary
        )
        val calcEq = rv.calculatedEq50?.let { FormatUtils.formatPrice(it, sym) } ?: "N/A"
        val dispEq = rv.displayedEq50?.let { FormatUtils.formatPrice(it, sym) } ?: "N/A"
        val diffTxt = rv.eqDifference?.let { String.format(java.util.Locale.US, "%.8f", it) } ?: "N/A"
        Text(
            "• EQ 50% [${diag.eqStatus.label}]: Calc=$calcEq · Disp=$dispEq · Diff=$diffTxt · ChartSync=${rv.rangeMatchesChart}",
            style = MaterialTheme.typography.labelSmall,
            color = if (diag.eqStatus == VerificationStatus.VERIFIED) BullishGreen else AmberWarn
        )
        if (rv.premiumZoneLow != null && rv.premiumZoneHigh != null && rv.discountZoneLow != null && rv.discountZoneHigh != null) {
            Text(
                "• Zones: Discount [${FormatUtils.formatPrice(rv.discountZoneLow, sym)}–${FormatUtils.formatPrice(rv.discountZoneHigh, sym)}] | Premium [${FormatUtils.formatPrice(rv.premiumZoneLow, sym)}–${FormatUtils.formatPrice(rv.premiumZoneHigh, sym)}]",
                style = MaterialTheme.typography.labelSmall,
                color = CyanInfo
            )
        }
        val arrLabel = diag.candidatePdArrayType ?: "None"
        val arrBounds = if (diag.candidatePdArrayLower != null && diag.candidatePdArrayUpper != null) {
            "[${FormatUtils.formatPrice(diag.candidatePdArrayLower, sym)}–${FormatUtils.formatPrice(diag.candidatePdArrayUpper, sym)}] (${diag.candidatePdArrayZoneClass?.label ?: "Unclassified"})"
        } else ""
        Text(
            "• Candidate PD Array: $arrLabel $arrBounds",
            style = MaterialTheme.typography.labelSmall,
            color = TextSecondary
        )
        val cetfTs = diag.cetfConfirmationTimestampMs?.let { TimeUtils.formatDateTime(it, tzId) } ?: "N/A"
        Text(
            "• CETF Confirm: ${diag.cetfConfirmationType?.label ?: "None"} ($cetfTs) · Inside Array=${diag.cetfInteractedInsideArray}",
            style = MaterialTheme.typography.labelSmall,
            color = if (diag.cetfInteractedInsideArray) BullishGreen else TextTertiary
        )
        if (diag.failureReasons.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            diag.failureReasons.forEach { err ->
                Text("• Issue: $err", style = MaterialTheme.typography.labelSmall, color = BearishRed)
            }
        }
    }
}
