package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.outlined.AddAlert
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.BookmarkAdd
import androidx.compose.material.icons.outlined.Bookmarks
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.CompareArrows
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.FormatUtils
import com.example.core.TimeUtils
import com.example.data.model.AiAnalysisReport
import com.example.data.model.JournalTrade
import com.example.data.model.MarketBias
import com.example.data.model.MtfConfig
import com.example.data.model.PriceAlert
import com.example.data.model.SavedAnalysis
import com.example.data.model.Timeframe
import com.example.domain.engine.TradeLifecycleEngine
import com.example.ui.components.BiasBadge
import com.example.ui.components.CopyablePriceCell
import com.example.ui.components.ErrorStateView
import com.example.ui.components.LoadingStateView
import com.example.ui.components.MetricCell
import com.example.ui.components.QuickPriceAlertDialog
import com.example.ui.components.SectionHeader
import com.example.ui.components.SetupStatusBadge
import com.example.ui.components.SignalQuickActionRow
import com.example.ui.components.StatusPill
import com.example.ui.components.TerminalCard
import com.example.ui.components.buildJournalTradeFromPlan
import com.example.ui.theme.AmberContainer
import com.example.ui.theme.AmberWarn
import com.example.ui.theme.BearishRed
import com.example.ui.theme.BullishGreen
import com.example.ui.theme.CyanContainer
import com.example.ui.theme.CyanInfo
import com.example.ui.theme.EmeraldContainer
import com.example.ui.theme.EmeraldPrimary
import com.example.ui.theme.GoldAccent
import com.example.ui.theme.MonoPriceSmall
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianSurface
import com.example.ui.theme.ObsidianSurfaceVariant
import com.example.ui.theme.TextOnEmerald
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.TextTertiary
import com.example.ui.theme.VioletAi
import com.example.ui.theme.VioletContainer
import com.example.ui.viewmodel.MarketUiState

@Composable
fun AnalysisScreen(
    state: MarketUiState,
    tzId: String,
    defaultBalance: Double = 10_000.0,
    defaultRiskPct: Double = 1.0,
    onUpdateMtfConfig: (MtfConfig) -> Unit,
    onRunMtf: () -> Unit,
    onRunAi: (compareAll: Boolean) -> Unit,
    onSendChat: (String) -> Unit,
    onArchiveAnalysis: (SavedAnalysis) -> Unit,
    onAddAlert: (PriceAlert) -> Unit = {},
    onLogSignalToJournal: (JournalTrade) -> Unit = {},
    onOpenSavedAnalyses: () -> Unit = {},
    onSendToRiskCalc: (symbol: String, direction: MarketBias, entry: Double, sl: Double, tp: Double) -> Unit = { _, _, _, _, _ -> },
    onRunAiSmc: (force: Boolean) -> Unit = {},
    onToggleAutoAiMonitor: (Boolean) -> Unit = {},
    onScanWatchlistAi: (force: Boolean) -> Unit = {}
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    val tabs = listOf("AI SMC", "AI Reports", "Chart Q&A")

    Column(modifier = Modifier.fillMaxSize()) {
        TabRow(selectedTabIndex = selectedTab, containerColor = ObsidianSurface) {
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
            0 -> MtfTab(
                state = state,
                tzId = tzId,
                defaultBalance = defaultBalance,
                defaultRiskPct = defaultRiskPct,
                onUpdateMtfConfig = onUpdateMtfConfig,
                onRunMtf = onRunMtf,
                onArchive = onArchiveAnalysis,
                onAddAlert = onAddAlert,
                onLogSignalToJournal = onLogSignalToJournal,
                onOpenSavedAnalyses = onOpenSavedAnalyses,
                onSendToRiskCalc = onSendToRiskCalc,
                onRunAiSmc = onRunAiSmc,
                onToggleAutoAiMonitor = onToggleAutoAiMonitor,
                onScanWatchlistAi = onScanWatchlistAi
            )
            1 -> AiReportsTab(state, onRunAi, onArchiveAnalysis, onOpenSavedAnalyses)
            2 -> ChartChatTab(state, onSendChat)
        }
    }
}

@Composable
private fun MtfTab(
    state: MarketUiState,
    tzId: String,
    defaultBalance: Double,
    defaultRiskPct: Double,
    onUpdateMtfConfig: (MtfConfig) -> Unit,
    onRunMtf: () -> Unit,
    onArchive: (SavedAnalysis) -> Unit,
    onAddAlert: (PriceAlert) -> Unit,
    onLogSignalToJournal: (JournalTrade) -> Unit,
    onOpenSavedAnalyses: () -> Unit,
    onSendToRiskCalc: (symbol: String, direction: MarketBias, entry: Double, sl: Double, tp: Double) -> Unit,
    onRunAiSmc: (force: Boolean) -> Unit,
    onToggleAutoAiMonitor: (Boolean) -> Unit,
    onScanWatchlistAi: (force: Boolean) -> Unit
) {
    var showAlertDialog by remember { mutableStateOf(false) }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                com.example.ui.components.SignalTimeframeSelectorCard(
                    config = state.mtfConfig,
                    title = "3-Timeframe Hierarchy: DTF → ETF → CETF (${state.selectedSymbol})",
                    onUpdate = onUpdateMtfConfig
                )
            }
        }
        item {
            com.example.ui.components.AiSmcPrimaryCard(
                symbol = state.selectedSymbol,
                snapshot = state.openChartSnapshotsBySymbol[state.selectedSymbol.uppercase()]
                    ?: state.aiSmcSnapshot?.takeIf {
                        it.symbol.equals(state.selectedSymbol, ignoreCase = true) && it.isOpenChartKey1Snapshot
                    },
                running = state.aiSmcRunning,
                error = state.aiSmcError,
                tzId = tzId,
                drawingsError = state.openChartDrawingsError?.takeIf { state.openChartAiSymbol.equals(state.selectedSymbol, ignoreCase = true) },
                omittedAnnotationsCount = if (state.openChartAiSymbol.equals(state.selectedSymbol, ignoreCase = true)) state.openChartDrawingsOmittedCount else 0,
                onRunAiSmc = onRunAiSmc
            )
        }
        item {
            com.example.ui.components.AutoMonitorStatusCard(
                status = state.autoMonitorStatus,
                tzId = tzId,
                onToggleEnabled = onToggleAutoAiMonitor,
                onScanWatchlistNow = { onScanWatchlistAi(true) }
            )
        }
        item {
            com.example.ui.components.AiSignalHistoryCard(
                history = state.aiSmcHistory,
                tzId = tzId
            )
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = onRunMtf,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("run_mtf_button")
                ) {
                    Text("Run Diagnostic Comparison", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(
                    onClick = onOpenSavedAnalyses,
                    modifier = Modifier.height(48.dp).testTag("open_saved_analyses_button")
                ) {
                    Icon(Icons.Outlined.Bookmarks, contentDescription = "View saved analyses", tint = VioletAi)
                }
            }
        }

        when {
            state.mtfLoading -> item { LoadingStateView("Synchronizing 3 timeframes...") }
            state.mtfError != null -> item { ErrorStateView(state.mtfError, onRetry = onRunMtf) }
            state.mtfResult != null -> {
                val mtf = state.mtfResult
                item {
                    TerminalCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text("Diagnostic Verdict (Reference Only)", style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "Deterministic SmcEngine check · ${TimeUtils.formatTimeOnly(mtf.generatedAtMs, tzId)} ${TimeUtils.tzShortLabel(tzId)} (AI above is primary)",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TextTertiary
                                )
                            }
                            SetupStatusBadge(mtf.status)
                        }
                        Spacer(Modifier.height(10.dp))
                        mtf.tradePlan?.let { plan ->
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                MetricCell("Entry Zone", "${FormatUtils.formatPrice(plan.entryZoneLow, state.selectedSymbol)}–${FormatUtils.formatPrice(plan.entryZoneHigh, state.selectedSymbol)}", Modifier.weight(1.3f))
                                CopyablePriceCell("Entry Mid", FormatUtils.formatPrice(plan.entryMid, state.selectedSymbol), GoldAccent, Modifier.weight(0.9f), copyLabel = "Entry")
                            }
                            Spacer(Modifier.height(8.dp))
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                CopyablePriceCell("Stop Loss (SL)", FormatUtils.formatPrice(plan.stopLoss, state.selectedSymbol), BearishRed, Modifier.weight(1f), copyLabel = "SL")
                                MetricCell("Direction", if (plan.direction.name == "BULLISH") "BUY / LONG" else "SELL / SHORT", if (plan.direction.name == "BULLISH") BullishGreen else BearishRed, Modifier.weight(1f))
                            }
                            Spacer(Modifier.height(8.dp))
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                CopyablePriceCell("TP1 (${FormatUtils.formatRatio(plan.riskRewardTp1)})", FormatUtils.formatPrice(plan.takeProfit1, state.selectedSymbol), CyanInfo, Modifier.weight(1f), copyLabel = "TP1")
                                CopyablePriceCell("TP2 (${FormatUtils.formatRatio(plan.riskRewardTp2)})", FormatUtils.formatPrice(plan.takeProfit2, state.selectedSymbol), BullishGreen, Modifier.weight(1f), copyLabel = "TP2")
                            }
                            Spacer(Modifier.height(8.dp))
                            val lotBadge = remember(state.selectedSymbol, plan, defaultBalance, defaultRiskPct, state.quotes) {
                                TradeLifecycleEngine.formatLotBadge(state.selectedSymbol, plan, defaultBalance, defaultRiskPct, state.quotes)
                            }
                            val newsWarn = remember(state.selectedSymbol, state.calendarEvents) {
                                TradeLifecycleEngine.findUpcomingNewsWarning(state.selectedSymbol, state.calendarEvents)
                            }
                            if (lotBadge != null || newsWarn != null || plan.spreadWarning != null) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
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
                            Text(plan.invalidationReason, style = MaterialTheme.typography.bodySmall, color = AmberWarn)
                            Spacer(Modifier.height(10.dp))
                            SignalQuickActionRow(
                                symbol = state.selectedSymbol,
                                plan = plan,
                                onSendToRiskCalc = {
                                    onSendToRiskCalc(state.selectedSymbol, plan.direction, plan.entryMid, plan.stopLoss, plan.takeProfit2)
                                }
                            )
                            Spacer(Modifier.height(8.dp))
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = {
                                        onLogSignalToJournal(
                                            buildJournalTradeFromPlan(
                                                symbol = state.selectedSymbol,
                                                plan = plan,
                                                balance = defaultBalance,
                                                riskPercent = defaultRiskPct,
                                                quotes = state.quotes,
                                                strategyLabel = "LK_FX MTF ${mtf.config.directionTf.code}/${mtf.config.middleTf.code}/${mtf.config.entryTf.code}",
                                                entryReason = mtf.directionAnalysis.summaryExplanation,
                                                signalId = "${state.selectedSymbol}_${mtf.generatedAtMs}"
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
                                            symbol = state.selectedSymbol,
                                            directionTf = mtf.config.directionTf.code,
                                            middleTf = mtf.config.middleTf.code,
                                            entryTf = mtf.config.entryTf.code,
                                            bias = mtf.directionAnalysis.bias.name,
                                            setupStatus = mtf.status.name,
                                            provider = "SMC_ENGINE",
                                            entryPrice = plan.entryMid,
                                            stopLoss = plan.stopLoss,
                                            takeProfit = plan.takeProfit,
                                            riskReward = plan.riskReward,
                                            summary = mtf.directionAnalysis.summaryExplanation,
                                            invalidation = plan.invalidationReason
                                        )
                                    )
                                },
                                modifier = Modifier.fillMaxWidth().height(48.dp)
                            ) {
                                Icon(Icons.Outlined.BookmarkAdd, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Save Setup Snapshot")
                            }
                        } ?: Text(
                            "No chart-grounded trade plan meets required rules (${mtf.status.label}).",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                    }
                }

                // Alignment cards per timeframe
                items(mtf.roleSummaries) { role ->
                    TerminalCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("${role.roleLabel} · ${role.timeframe.code}", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold))
                            BiasBadge(role.bias)
                        }
                        Spacer(Modifier.height(6.dp))
                        role.keyPoints.forEach {
                            Text("• $it", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                        }
                    }
                }

                // Setup validation checklist
                item {
                    TerminalCard {
                        Text("Validation Rules Checklist", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(8.dp))
                        mtf.validationChecks.forEach { chk ->
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                verticalAlignment = Alignment.Top
                            ) {
                                Icon(
                                    imageVector = if (chk.passed) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline,
                                    contentDescription = if (chk.passed) "Passed" else "Failed",
                                    tint = if (chk.passed) BullishGreen else if (chk.required) BearishRed else AmberWarn,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(8.dp))
                                Column {
                                    Text(chk.title + if (!chk.required) " (optional)" else "", style = MaterialTheme.typography.titleSmall)
                                    Text(chk.detail, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                                }
                            }
                        }
                    }
                }

                // Both scenarios
                item {
                    TerminalCard {
                        Text("Dual Scenarios", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(6.dp))
                        Text("Bullish Scenario", style = MaterialTheme.typography.labelLarge, color = BullishGreen)
                        Text(mtf.bullishScenario, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                        Spacer(Modifier.height(8.dp))
                        Text("Bearish Scenario", style = MaterialTheme.typography.labelLarge, color = BearishRed)
                        Text(mtf.bearishScenario, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                    }
                }

                // Event Explanations
                item {
                    SectionHeader("Deterministic Structure Events", "Source-of-truth events from closed candles")
                }
                items(mtf.entryAnalysis.structureEvents.takeLast(6).reversed()) { ev ->
                    TerminalCard {
                        Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                            Text("${ev.tier.label} ${ev.direction.label} ${ev.type.label}", style = MaterialTheme.typography.titleSmall, color = if (ev.direction.name == "BULLISH") BullishGreen else BearishRed)
                            Text(ev.timeframe, style = MonoPriceSmall, color = TextTertiary)
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(ev.explanation, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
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
            plan = state.mtfResult?.tradePlan,
            sessionLevels = state.sessionLevelsBySymbol[state.selectedSymbol] ?: state.sessionLevels,
            timeframeCode = state.mtfConfig.entryTf.code,
            onDismiss = { showAlertDialog = false },
            onCreate = {
                onAddAlert(it)
                showAlertDialog = false
            }
        )
    }
}

@Composable
private fun AiReportsTab(
    state: MarketUiState,
    onRunAi: (compareAll: Boolean) -> Unit,
    onArchive: (SavedAnalysis) -> Unit,
    onOpenSavedAnalyses: () -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            TerminalCard {
                Text("Multi-AI Analysis Engine", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(4.dp))
                Text(
                    "Google Gemini (Firebase AI Logic) interprets verified SMC/ICT evidence without inventing prices. Configure optional Tauric slots under More → AI Providers.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = { onRunAi(false) },
                        enabled = !state.aiRunning,
                        contentPadding = PaddingValues(horizontal = 10.dp),
                        modifier = Modifier.weight(1f).height(48.dp).testTag("run_gemini_analysis"),
                        colors = ButtonDefaults.buttonColors(containerColor = EmeraldPrimary, contentColor = TextOnEmerald)
                    ) {
                        Icon(Icons.Outlined.AutoAwesome, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Analyze (Gemini)", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(
                        onClick = { onRunAi(true) },
                        enabled = !state.aiRunning,
                        contentPadding = PaddingValues(horizontal = 10.dp),
                        modifier = Modifier.weight(1f).height(48.dp).testTag("compare_all_ai")
                    ) {
                        Icon(Icons.Outlined.CompareArrows, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Compare All", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onOpenSavedAnalyses,
                    modifier = Modifier.fillMaxWidth().height(48.dp)
                ) {
                    Icon(Icons.Outlined.Bookmarks, contentDescription = null, tint = VioletAi, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("View Archived AI Reports & Snapshots")
                }
            }
        }

        if (state.aiRunning) {
            item { LoadingStateView("Running structured AI interpretation...") }
        }
        if (state.aiError != null) {
            item { ErrorStateView(state.aiError, onRetry = { onRunAi(false) }) }
        }
        val showResultErrorsInline = !(state.aiError != null && state.aiResults.size == 1 && !state.aiResults.first().success)
        items(state.aiResults) { run ->
            if (!run.success || run.report == null) {
                if (showResultErrorsInline) {
                    TerminalCard(borderColor = BearishRed.copy(alpha = 0.4f)) {
                        Text("${run.slot.displayName} — Error", style = MaterialTheme.typography.titleSmall, color = BearishRed)
                        Text(run.error ?: "Provider failed.", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                    }
                }
            } else {
                AiReportCard(run.report) {
                    val mtf = state.mtfResult
                    onArchive(
                        SavedAnalysis(
                            symbol = state.selectedSymbol,
                            directionTf = mtf?.config?.directionTf?.code ?: "H4",
                            middleTf = mtf?.config?.middleTf?.code ?: "H1",
                            entryTf = mtf?.config?.entryTf?.code ?: "M15",
                            bias = run.report.marketDirection,
                            setupStatus = run.report.tradeDirection,
                            provider = run.report.providerName,
                            summary = run.report.explanation,
                            invalidation = run.report.invalidatingConditions.joinToString("; ")
                        )
                    )
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun AiReportCard(report: AiAnalysisReport, onSave: () -> Unit) {
    TerminalCard(borderColor = if (report.disagreesWithEngine) AmberWarn.copy(alpha = 0.6f) else VioletAi.copy(alpha = 0.4f)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(report.providerName, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(2.dp))
                Text("${report.modelName} · ${report.executionTimeMs}ms", style = MaterialTheme.typography.labelSmall, color = TextTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(8.dp))
            StatusPill(report.marketDirection, VioletAi, VioletContainer)
        }
        if (report.disagreesWithEngine) {
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(AmberContainer, RoundedCornerShape(8.dp))
                    .padding(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Outlined.WarningAmber, contentDescription = null, tint = AmberWarn, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text(report.engineComparisonNote, style = MaterialTheme.typography.bodySmall, color = AmberWarn)
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(report.explanation, style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(12.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricCell("Stance", report.tradeDirection, Modifier.weight(1f))
            CopyablePriceCell("Entry", report.entryRegion, GoldAccent, Modifier.weight(1f))
            MetricCell("R:R", report.riskReward, CyanInfo, Modifier.weight(0.7f))
        }
        Spacer(Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CopyablePriceCell("Stop Loss", report.stopLoss, BearishRed, Modifier.weight(1f), copyLabel = "SL")
            CopyablePriceCell("TP1", report.takeProfit1, CyanInfo, Modifier.weight(1f))
            CopyablePriceCell("TP2", report.takeProfit2, BullishGreen, Modifier.weight(1f))
        }
        Spacer(Modifier.height(10.dp))
        Text("Confidence: ${report.confidenceAssessment}", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
        if (report.htfContext.isNotBlank() || report.mtfContext.isNotBlank() || report.etfContext.isNotBlank()) {
            Spacer(Modifier.height(10.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ObsidianSurfaceVariant, RoundedCornerShape(10.dp))
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (report.htfContext.isNotBlank()) {
                    Text("DTF (Direction): ${report.htfContext}", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                }
                if (report.mtfContext.isNotBlank()) {
                    Text("ETF (Entry): ${report.mtfContext}", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                }
                if (report.etfContext.isNotBlank()) {
                    Text("CETF (Confirm): ${report.etfContext}", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                }
                if (report.keyLiquidity.isNotBlank()) {
                    Text("Liquidity: ${report.keyLiquidity}", style = MaterialTheme.typography.bodySmall, color = CyanInfo)
                }
                if (report.relevantPois.isNotBlank()) {
                    Text("POIs (OB/FVG): ${report.relevantPois}", style = MaterialTheme.typography.bodySmall, color = GoldAccent)
                }
            }
        }
        if (report.supportingEvidence.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Text("Supporting Evidence", style = MaterialTheme.typography.labelLarge, color = BullishGreen)
            Spacer(Modifier.height(4.dp))
            report.supportingEvidence.forEach {
                Text("• $it", style = MaterialTheme.typography.bodySmall, color = TextSecondary, modifier = Modifier.padding(bottom = 3.dp))
            }
        }
        if (report.conflictingEvidence.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text("Conflicting Evidence", style = MaterialTheme.typography.labelLarge, color = AmberWarn)
            Spacer(Modifier.height(4.dp))
            report.conflictingEvidence.forEach {
                Text("• $it", style = MaterialTheme.typography.bodySmall, color = TextSecondary, modifier = Modifier.padding(bottom = 3.dp))
            }
        }
        if (report.missingConfirmations.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text("Missing Confirmations", style = MaterialTheme.typography.labelLarge, color = AmberWarn)
            Spacer(Modifier.height(4.dp))
            report.missingConfirmations.forEach {
                Text("• $it", style = MaterialTheme.typography.bodySmall, color = TextSecondary, modifier = Modifier.padding(bottom = 3.dp))
            }
        }
        if (report.invalidatingConditions.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text("Invalidation", style = MaterialTheme.typography.labelLarge, color = BearishRed)
            Spacer(Modifier.height(4.dp))
            report.invalidatingConditions.forEach {
                Text("• $it", style = MaterialTheme.typography.bodySmall, color = TextSecondary, modifier = Modifier.padding(bottom = 3.dp))
            }
        }
        Spacer(Modifier.height(12.dp))
        OutlinedButton(onClick = onSave, modifier = Modifier.fillMaxWidth().height(48.dp)) {
            Icon(Icons.Outlined.BookmarkAdd, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("Archive AI Report")
        }
    }
}

@Composable
private fun ChartChatTab(
    state: MarketUiState,
    onSendChat: (String) -> Unit
) {
    var input by remember { mutableStateOf("") }
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Text(
            "Grounded in ${state.selectedSymbol} (${state.selectedTimeframe.code}) live engine evidence.",
            style = MaterialTheme.typography.labelSmall,
            color = TextTertiary,
            modifier = Modifier.padding(bottom = 10.dp)
        )
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (state.chatMessages.isEmpty()) {
                item {
                    TerminalCard {
                        Text("Ask Gemini about the current chart", style = MaterialTheme.typography.titleSmall)
                        Spacer(Modifier.height(4.dp))
                        listOf(
                            "Break down DTF → ETF → CETF alignment and HH/HL swings",
                            "Do we have a confirmed CHOCH/MSS or should I wait?",
                            "Where are BSL/SSL draws and best OB/FVG entry?",
                            "Check invalidation, killzone session, and news risk"
                        ).forEach { prompt ->
                            OutlinedButton(
                                onClick = { onSendChat(prompt) },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                modifier = Modifier.fillMaxWidth().padding(top = 6.dp).heightIn(min = 48.dp)
                            ) {
                                Text(
                                    text = prompt,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 2,
                                    textAlign = TextAlign.Start,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }
                }
            }
            items(state.chatMessages, key = { it.id }) { msg ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (msg.fromUser) CyanContainer else ObsidianSurface,
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, if (msg.fromUser) CyanInfo.copy(alpha = 0.4f) else ObsidianBorder, RoundedCornerShape(12.dp))
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            if (msg.fromUser) "You" else msg.providerLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (msg.fromUser) CyanInfo else VioletAi
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(msg.text, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                placeholder = { Text("Ask about BOS, FVG, liquidity...") },
                modifier = Modifier.weight(1f).testTag("ai_chat_input"),
                maxLines = 3
            )
            Spacer(Modifier.width(8.dp))
            IconButton(
                onClick = {
                    onSendChat(input)
                    input = ""
                },
                enabled = !state.chatStreaming && input.isNotBlank(),
                modifier = Modifier
                    .size(48.dp)
                    .background(EmeraldPrimary, RoundedCornerShape(12.dp))
                    .testTag("ai_chat_send")
            ) {
                if (state.chatStreaming) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), color = TextOnEmerald, strokeWidth = 2.dp)
                } else {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send question", tint = TextOnEmerald)
                }
            }
        }
    }
}

@Composable
private fun TfDropdown(label: String, value: Timeframe, modifier: Modifier, onSelect: (Timeframe) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column(modifier = modifier) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = TextTertiary)
        Spacer(Modifier.height(4.dp))
        Surface(
            onClick = { open = true },
            shape = RoundedCornerShape(10.dp),
            color = ObsidianSurfaceVariant,
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .border(1.dp, ObsidianBorder, RoundedCornerShape(10.dp))
        ) {
            Row(modifier = Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                Text(value.code, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold))
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            Timeframe.entries.forEach { tf ->
                DropdownMenuItem(text = { Text(tf.code) }, onClick = { open = false; onSelect(tf) })
            }
        }
    }
}
