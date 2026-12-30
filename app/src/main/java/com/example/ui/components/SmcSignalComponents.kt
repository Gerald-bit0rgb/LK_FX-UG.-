package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Radar
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.FormatUtils
import com.example.core.TimeUtils
import com.example.data.model.AutoMonitorStatus
import com.example.data.model.SafetyValidationResult
import com.example.data.model.SignalDecision
import com.example.data.model.SignalLifecycleStatus
import com.example.data.model.SmcSignalSnapshot
import com.example.data.model.WatchlistPairScanState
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
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianSurfaceVariant
import com.example.ui.theme.TextOnEmerald
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.TextTertiary

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AutoMonitorStatusCard(
    status: AutoMonitorStatus,
    manualCount: Int,
    autoCount: Int,
    tzId: String,
    onToggleEnabled: (Boolean) -> Unit,
    onScanWatchlistNow: () -> Unit
) {
    val totalPairs = status.monitoredSymbols.size
    TerminalCard(borderColor = if (status.enabled) EmeraldPrimary.copy(alpha = 0.45f) else ObsidianBorder) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "Automatic 3-TF SMC Monitor",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    "Deterministic DTF → ETF → CETF engine evaluates closed candles. Background timing depends on Android battery rules (instant M1 alerts cannot be guaranteed in Doze).",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary
                )
            }
            Spacer(Modifier.width(10.dp))
            Switch(
                checked = status.enabled,
                onCheckedChange = onToggleEnabled,
                modifier = Modifier.testTag("auto_smc_monitor_toggle")
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MetricCell("MARKET DATA", status.marketDataStatus, CyanInfo, Modifier.weight(1f))
            MetricCell("SMC ENGINE", status.engineStatus, EmeraldPrimary, Modifier.weight(1f))
        }
        Spacer(Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricCell("MANUAL", "$manualCount", Color.White, Modifier.weight(1f))
            MetricCell("AUTO", "$autoCount", CyanInfo, Modifier.weight(1f))
            MetricCell("DETECTED", "${status.detectedSetupsCount}", AmberWarn, Modifier.weight(1f))
            MetricCell("APPROVED", "${status.approvedSignalsCount}", BullishGreen, Modifier.weight(1f))
            MetricCell("REJECTED", "${status.rejectedSetupsCount}", BearishRed, Modifier.weight(1f))
        }
        Spacer(Modifier.height(10.dp))
        Button(
            onClick = onScanWatchlistNow,
            enabled = !status.scanningNow && totalPairs > 0,
            modifier = Modifier.fillMaxWidth().height(48.dp).testTag("scan_watchlist_smc_button"),
            colors = ButtonDefaults.buttonColors(containerColor = EmeraldPrimary, contentColor = TextOnEmerald)
        ) {
            if (status.scanningNow) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), color = TextOnEmerald, strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text("Evaluating $totalPairs Watchlist Pair(s)...")
            } else {
                Icon(Icons.Outlined.Radar, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Scan Watchlist Now ($totalPairs pairs)")
            }
        }
        if (status.pairStatuses.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                status.pairStatuses.values.sortedBy { it.symbol }.forEach { ps ->
                    val (fg, bg) = when (ps.state) {
                        WatchlistPairScanState.APPROVED -> BullishGreen to BullishGreenMuted
                        WatchlistPairScanState.REJECTED,
                        WatchlistPairScanState.ERROR -> BearishRed to BearishRedMuted
                        WatchlistPairScanState.SCANNING -> CyanInfo to CyanContainer
                        WatchlistPairScanState.WAITING_CLOSE,
                        WatchlistPairScanState.WAITING_SETUP -> AmberWarn to AmberContainer
                        else -> TextSecondary to ObsidianSurfaceVariant
                    }
                    val roleTag = if (ps.isAutoManaged) "A" else "M"
                    StatusPill(
                        text = "${ps.symbol} [$roleTag] · ${ps.state.label}",
                        color = fg,
                        backgroundColor = bg
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        val lastRun = if (status.lastAnalysisTimeMs > 0L) {
            "${TimeUtils.formatDateTime(status.lastAnalysisTimeMs, tzId)} ${TimeUtils.tzShortLabel(tzId)}"
        } else "Waiting for first evaluation"
        Text("Last Scan: $lastRun", style = MaterialTheme.typography.labelSmall, color = TextTertiary)
        status.lastError?.takeIf { it.isNotBlank() }?.let { err ->
            Spacer(Modifier.height(4.dp))
            Text("Last Notice: $err", style = MaterialTheme.typography.labelSmall, color = BearishRed)
        }
    }
}

@Composable
fun SafetyChecklistCard(
    validation: SafetyValidationResult,
    title: String = "Signal Safety Gates (12 Rules)"
) {
    TerminalCard(
        borderColor = if (validation.approved) BullishGreen.copy(alpha = 0.45f) else BearishRed.copy(alpha = 0.35f)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            StatusPill(
                text = if (validation.approved) "ALL BLOCKING PASSED" else "${validation.rejectionReasons.size} REJECTED",
                color = if (validation.approved) BullishGreen else BearishRed,
                backgroundColor = if (validation.approved) BullishGreenMuted else BearishRedMuted
            )
        }
        Spacer(Modifier.height(8.dp))
        validation.checks.forEach { chk ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalAlignment = Alignment.Top
            ) {
                Icon(
                    imageVector = if (chk.passed) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline,
                    contentDescription = if (chk.passed) "Passed" else "Failed",
                    tint = if (chk.passed) BullishGreen else if (chk.blocking) BearishRed else AmberWarn,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        chk.name + if (!chk.blocking) " (info)" else "",
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(chk.detail, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                }
            }
        }
    }
}

@Composable
fun SmcSignalHistoryCard(
    history: List<SmcSignalSnapshot>,
    tzId: String,
    onInspectSymbol: (String) -> Unit = {}
) {
    TerminalCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.History, contentDescription = null, tint = CyanInfo, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("SMC Signal History (${history.size})", style = MaterialTheme.typography.titleMedium)
        }
        Spacer(Modifier.height(8.dp))
        if (history.isEmpty()) {
            Text(
                "No 3-TF SMC evaluations recorded yet. Run a scan or wait for the next closed candle.",
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary
            )
        } else {
            history.take(15).forEachIndexed { idx, snap ->
                if (idx > 0) HorizontalDivider(color = ObsidianBorder, modifier = Modifier.padding(vertical = 6.dp))
                val (decColor, decBg) = when {
                    snap.isApprovedSignal && snap.decision == SignalDecision.BUY -> BullishGreen to BullishGreenMuted
                    snap.isApprovedSignal && snap.decision == SignalDecision.SELL -> BearishRed to BearishRedMuted
                    snap.decision == SignalDecision.WAIT -> AmberWarn to AmberContainer
                    else -> TextSecondary to ObsidianSurfaceVariant
                }
                val (lifeColor, lifeBg) = when (snap.lifecycleStatus) {
                    SignalLifecycleStatus.TP1_REACHED, SignalLifecycleStatus.TP2_REACHED -> BullishGreen to BullishGreenMuted
                    SignalLifecycleStatus.SL_REACHED, SignalLifecycleStatus.INVALIDATED -> BearishRed to BearishRedMuted
                    SignalLifecycleStatus.ENTRY_REACHED, SignalLifecycleStatus.BREAKEVEN -> CyanInfo to CyanContainer
                    else -> TextSecondary to ObsidianSurfaceVariant
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(ObsidianSurfaceVariant.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
                        .border(1.dp, ObsidianBorder, RoundedCornerShape(8.dp))
                        .padding(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "${snap.symbol} · ${snap.decision.label}",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                color = decColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                "${snap.dtf.timeframe}/${snap.etf.timeframe}/${snap.cetf.timeframe} · ${TimeUtils.formatDateTime(snap.generatedAtMs, tzId)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextTertiary
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                        StatusPill(snap.lifecycleStatus.label.uppercase(), lifeColor, lifeBg)
                    }
                    snap.signalPlan?.let { p ->
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "E:${FormatUtils.formatPrice(p.entryMid, snap.symbol)}  SL:${FormatUtils.formatPrice(p.stopLoss, snap.symbol)}  TP1:${FormatUtils.formatPrice(p.takeProfit1, snap.symbol)}  TP2:${FormatUtils.formatPrice(p.takeProfit2, snap.symbol)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = TextSecondary
                        )
                    }
                    if (!snap.isApprovedSignal) {
                        val reason = snap.rejectionReasons.firstOrNull()
                            ?: snap.missingConfirmations.firstOrNull()
                            ?: snap.summaryExplanation
                        if (reason.isNotBlank()) {
                            Spacer(Modifier.height(3.dp))
                            Text(
                                reason,
                                style = MaterialTheme.typography.labelSmall,
                                color = TextTertiary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}
