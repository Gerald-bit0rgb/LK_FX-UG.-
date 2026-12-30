package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.core.FormatUtils
import com.example.core.TimeUtils
import com.example.data.model.AiDecision
import com.example.data.model.AiSignalLifecycleStatus
import com.example.data.model.AiSmcAnalysisSnapshot
import com.example.data.model.AiTimeframeAnalysis
import com.example.data.model.AutoMonitorStatus
import com.example.data.model.MarketBias
import com.example.data.model.WatchlistPairScanState
import com.example.ui.theme.AmberContainer
import com.example.ui.theme.AmberWarn
import com.example.ui.theme.BearishRed
import com.example.ui.theme.BearishRedMuted
import com.example.ui.theme.BullishGreen
import com.example.ui.theme.BullishGreenMuted
import com.example.ui.theme.CyanContainer
import com.example.ui.theme.CyanInfo
import com.example.ui.theme.EmeraldPrimary
import com.example.ui.theme.GoldAccent
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianSurfaceVariant
import com.example.ui.theme.TextOnEmerald
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.TextTertiary
import com.example.ui.theme.VioletAi
import com.example.ui.theme.VioletContainer

@Composable
fun AiSmcPrimaryCard(
    symbol: String,
    snapshot: AiSmcAnalysisSnapshot?,
    running: Boolean,
    error: String?,
    tzId: String,
    drawingsError: String? = null,
    omittedAnnotationsCount: Int = 0,
    onRunAiSmc: (force: Boolean) -> Unit
) {
    val activeSnap = snapshot?.takeIf { it.symbol.equals(symbol, ignoreCase = true) }

    TerminalCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Outlined.AutoAwesome, contentDescription = "Open Chart SMC Engine", tint = VioletAi)
                Column {
                    Text(
                        "Coded SMC Chart Engine",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold)
                    )
                    Text(
                        if (activeSnap != null) "${activeSnap.modelName} · ${TimeUtils.formatTimeOnly(activeSnap.generatedAtMs, tzId)}"
                        else "DTF → ETF → CETF · Deterministic SMC Structure & Drawings",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextTertiary
                    )
                }
            }
            if (activeSnap != null) {
                val (decColor, decBg) = decisionColors(activeSnap.decision)
                StatusPill(text = activeSnap.decision.label, color = decColor, backgroundColor = decBg, showDot = true)
            }
        }

        Spacer(Modifier.height(10.dp))

        Button(
            onClick = { onRunAiSmc(true) },
            enabled = !running,
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .testTag("run_ai_smc_button"),
            colors = ButtonDefaults.buttonColors(containerColor = EmeraldPrimary, contentColor = TextOnEmerald)
        ) {
            if (running) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = TextOnEmerald)
                Spacer(Modifier.width(8.dp))
                Text("Analyzing DTF / ETF / CETF with Gemini…")
            } else {
                Icon(Icons.Outlined.AutoAwesome, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Analyze $symbol (AI SMC Primary)")
            }
        }

        if (!error.isNullOrBlank()) {
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(BearishRedMuted, RoundedCornerShape(8.dp))
                    .border(1.dp, BearishRed.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                    .padding(10.dp),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(Icons.Outlined.ErrorOutline, contentDescription = "Gemini Key #1 Unavailable", tint = BearishRed)
                Column {
                    Text(
                        "Open Chart AI unavailable — signal NOT AI approved",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                        color = BearishRed
                    )
                    Text(error, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                }
            }
        }

        if (!drawingsError.isNullOrBlank()) {
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(AmberContainer, RoundedCornerShape(8.dp))
                    .border(1.dp, AmberWarn.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                    .padding(10.dp),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(Icons.Outlined.WarningAmber, contentDescription = "Chart Drawings Warning", tint = AmberWarn)
                Text(drawingsError, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            }
        } else if (omittedAnnotationsCount > 0) {
            Spacer(Modifier.height(6.dp))
            Text(
                "Key #2 omitted $omittedAnnotationsCount annotation(s) that could not be mapped to actual candle coordinates.",
                style = MaterialTheme.typography.labelSmall,
                color = TextTertiary
            )
        }

        if (activeSnap != null) {
            Spacer(Modifier.height(10.dp))

            // 3-Timeframe Breakdown (Strictly DTF, ETF, CETF)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                TfAnalysisRow(activeSnap.dtf)
                TfAnalysisRow(activeSnap.etf)
                TfAnalysisRow(activeSnap.cetf)
            }

            Spacer(Modifier.height(10.dp))

            // Open Chart AI Scope Summary (Key #1 SMC Analysis + Key #2 Chart Drawings; never issues Entry/SL/TP)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(CyanContainer.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
                    .border(1.dp, CyanInfo.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(
                        Icons.Outlined.Shield,
                        contentDescription = null,
                        tint = CyanInfo,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = "OPEN CHART SMC SCOPE",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = CyanInfo
                    )
                }
                Text(
                    "• Coded SMC engine analyzes DTF/ETF/CETF structure locally and draws candle-grounded BOS/CHoCH, liquidity, OB, FVG, and Premium/Discount zones.",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary
                )
                Text(
                    "• Plots ${activeSnap.allAnnotations.size} grounded SMC annotation(s) directly on the chart without Entry/SL/TP chart lines.",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary
                )
                Text(
                    "• Confirmed BUY/SELL Entry, SL, TP1 & TP2 signals are issued exclusively by Watchlist AI below.",
                    style = MaterialTheme.typography.labelSmall,
                    color = CyanInfo
                )
            }

            if (activeSnap.summaryExplanation.isNotBlank()) {
                Spacer(Modifier.height(10.dp))
                Text(activeSnap.summaryExplanation, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            }

            EvidenceBulletBlock("Supporting Evidence", activeSnap.supportingEvidence, BullishGreen)
            EvidenceBulletBlock("Conflicting Evidence", activeSnap.conflictingEvidence, AmberWarn)
            EvidenceBulletBlock("Missing Confirmations", activeSnap.missingConfirmations, CyanInfo)
            EvidenceBulletBlock("Invalidation Conditions", activeSnap.invalidatingConditions, BearishRed)

            // Diagnostic Comparison vs legacy SmcEngine/MtfEngine
            activeSnap.comparison?.let { cmp ->
                Spacer(Modifier.height(8.dp))
                HorizontalDivider(color = ObsidianBorder)
                Spacer(Modifier.height(6.dp))
                Text(
                    "Diagnostic Comparison: ${cmp.note}",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (cmp.agreesWithAi) TextTertiary else AmberWarn
                )
            }
        }
    }
}

@Composable
private fun TfAnalysisRow(tf: AiTimeframeAnalysis) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(ObsidianSurfaceVariant, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "${tf.role.shortLabel} (${tf.timeframe}) · ${tf.annotations.size} marks",
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold)
            )
            BiasBadge(tf.bias)
        }
        if (tf.structureSummary.isNotBlank()) {
            Spacer(Modifier.height(2.dp))
            Text(tf.structureSummary, style = MaterialTheme.typography.labelSmall, color = TextSecondary)
        }
    }
}

@Composable
private fun EvidenceBulletBlock(title: String, items: List<String>, accent: androidx.compose.ui.graphics.Color) {
    if (items.isEmpty()) return
    Spacer(Modifier.height(6.dp))
    Text(title, style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold), color = accent)
    items.take(4).forEach { line ->
        Text("• $line", style = MaterialTheme.typography.labelSmall, color = TextSecondary)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AutoMonitorStatusCard(
    status: AutoMonitorStatus,
    tzId: String,
    onToggleEnabled: (Boolean) -> Unit,
    onScanWatchlistNow: () -> Unit = {}
) {
    TerminalCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "Watchlist AI Scanner (Keyless Firebase AI)",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold)
                )
                Text(
                    "Scans every active watchlist pair on closed DTF/ETF/CETF candles without needing an API key.",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextTertiary
                )
            }
            Switch(
                checked = status.enabled,
                onCheckedChange = onToggleEnabled,
                modifier = Modifier.testTag("auto_ai_monitor_switch")
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricCell("Market Data", status.marketDataStatus, CyanInfo, Modifier.weight(1f))
            MetricCell(
                "Watchlist AI",
                status.geminiStatus,
                if ("Unavailable" in status.geminiStatus || "Paused" in status.geminiStatus) BearishRed else VioletAi,
                Modifier.weight(1f)
            )
        }
        Spacer(Modifier.height(6.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricCell("Detected", status.detectedSetupsCount.toString(), GoldAccent, Modifier.weight(1f))
            MetricCell("Approved", status.approvedSignalsCount.toString(), BullishGreen, Modifier.weight(1f))
            MetricCell("Rejected", status.rejectedSetupsCount.toString(), BearishRed, Modifier.weight(1f))
        }
        Spacer(Modifier.height(8.dp))
        Button(
            onClick = onScanWatchlistNow,
            enabled = !status.scanningNow,
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .testTag("scan_watchlist_ai_button"),
            colors = ButtonDefaults.buttonColors(containerColor = VioletContainer, contentColor = VioletAi)
        ) {
            if (status.scanningNow) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = VioletAi)
                Spacer(Modifier.width(8.dp))
                Text("Scanning ${status.monitoredSymbols.size} Watchlist Pairs…")
            } else {
                Icon(Icons.Outlined.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text("Scan Watchlist Now (${status.monitoredSymbols.size} pairs)")
            }
        }
        if (status.cooldownRemainingSec > 0L) {
            Spacer(Modifier.height(6.dp))
            Text(
                "Cooldown active (${status.cooldownRemainingSec}s) before next auto-retry. Tap Scan Watchlist Now to retry.",
                style = MaterialTheme.typography.labelSmall,
                color = AmberWarn
            )
        }
        if (status.pairStatuses.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                status.monitoredSymbols.forEach { sym ->
                    val ps = status.pairStatuses[sym]
                    val (pillColor, pillBg) = when (ps?.state) {
                        WatchlistPairScanState.APPROVED -> BullishGreen to BullishGreenMuted
                        WatchlistPairScanState.ANALYZED -> CyanInfo to CyanContainer
                        WatchlistPairScanState.SCANNING -> VioletAi to VioletContainer
                        WatchlistPairScanState.ERROR, WatchlistPairScanState.COOLDOWN -> BearishRed to BearishRedMuted
                        WatchlistPairScanState.SKIPPED -> AmberWarn to AmberContainer
                        else -> TextSecondary to ObsidianSurfaceVariant
                    }
                    val suffix = when {
                        ps?.decision != null -> ps.decision.label
                        ps != null -> ps.state.label
                        else -> "Queued"
                    }
                    StatusPill(text = "$sym · $suffix", color = pillColor, backgroundColor = pillBg)
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        val lastRunStr = if (status.lastAnalysisTimeMs > 0L) TimeUtils.formatDateTime(status.lastAnalysisTimeMs, tzId) else "Waiting candle close"
        Text(
            "Last AI Run: $lastRunStr · Runs across screen lock & app switch (force-stop requires backend FCM).",
            style = MaterialTheme.typography.labelSmall,
            color = TextSecondary
        )
        status.lastError?.takeIf { it.isNotBlank() }?.let { err ->
            Text("Last Error: $err", style = MaterialTheme.typography.labelSmall, color = BearishRed)
        }
    }
}

@Composable
fun AiSignalHistoryCard(
    history: List<AiSmcAnalysisSnapshot>,
    tzId: String
) {
    var inspected by remember { mutableStateOf<AiSmcAnalysisSnapshot?>(null) }

    TerminalCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(Icons.Outlined.History, contentDescription = "AI Signal History", tint = CyanInfo, modifier = Modifier.size(18.dp))
            Text("AI Signal History (${history.size})", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold))
        }
        Spacer(Modifier.height(8.dp))
        if (history.isEmpty()) {
            Text(
                "No Gemini 3-TF SMC analyses recorded yet. Run Analyze above or wait for the next candle close.",
                style = MaterialTheme.typography.bodySmall,
                color = TextTertiary
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                history.take(12).forEach { snap ->
                    val (decColor, decBg) = decisionColors(snap.decision)
                    val lcColor = when (snap.lifecycleStatus) {
                        AiSignalLifecycleStatus.TP1_REACHED,
                        AiSignalLifecycleStatus.TP2_REACHED -> BullishGreen
                        AiSignalLifecycleStatus.SL_REACHED,
                        AiSignalLifecycleStatus.INVALIDATED,
                        AiSignalLifecycleStatus.REJECTED -> BearishRed
                        else -> GoldAccent
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(ObsidianSurfaceVariant, RoundedCornerShape(8.dp))
                            .clickable { inspected = snap }
                            .padding(10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "${snap.symbol} · ${snap.decision.label} · ${snap.lifecycleStatus.label}",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = lcColor
                            )
                            Text(
                                "${snap.dtf.timeframe}/${snap.etf.timeframe}/${snap.cetf.timeframe} · ${TimeUtils.formatDateTime(snap.generatedAtMs, tzId)}" +
                                    (snap.lastOutcomePrice?.let { " · Out ${FormatUtils.formatPrice(it, snap.symbol)}" } ?: ""),
                                style = MaterialTheme.typography.labelSmall,
                                color = TextTertiary
                            )
                        }
                        StatusPill(
                            text = when {
                                snap.isApprovedAiSignal -> "APPROVED"
                                !snap.isAiGenerated -> "DIAGNOSTIC"
                                else -> "NO EXEC"
                            },
                            color = decColor,
                            backgroundColor = decBg
                        )
                    }
                }
            }
        }
    }

    inspected?.let { snap ->
        AlertDialog(
            onDismissRequest = { inspected = null },
            title = {
                Text(
                    text = if (snap.isAiGenerated) {
                        "${snap.symbol} · ${snap.decision.label} (${snap.lifecycleStatus.label})"
                    } else {
                        "${snap.symbol} · Diagnostic Only"
                    },
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                )
            },
            text = {
                LazyColumn(
                    modifier = Modifier.heightIn(max = 380.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            StatusPill(
                                text = when {
                                    snap.safetyValidation.approved && snap.isAiGenerated -> "Safety Validation: APPROVED"
                                    !snap.isAiGenerated -> "Diagnostic Only · Not AI Approved"
                                    else -> "Safety Validation: REJECTED"
                                },
                                color = if (snap.isApprovedAiSignal) BullishGreen else BearishRed,
                                backgroundColor = if (snap.isApprovedAiSignal) BullishGreenMuted else BearishRedMuted
                            )
                            Text(
                                "Provider: ${snap.providerLabel} (${snap.modelName})\n" +
                                    "Timeframes: DTF ${snap.dtf.timeframe} (${snap.dtf.bias.label}) → ETF ${snap.etf.timeframe} (${snap.etf.bias.label}) → CETF ${snap.cetf.timeframe} (${snap.cetf.bias.label})",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary
                            )
                        }
                    }
                    if (snap.isAiGenerated) {
                        snap.signalPlan?.let { p ->
                            item {
                                Text(
                                    "Entry: ${FormatUtils.formatPrice(p.entryMid, snap.symbol)}\n" +
                                        "SL: ${FormatUtils.formatPrice(p.stopLoss, snap.symbol)}\n" +
                                        "TP1: ${FormatUtils.formatPrice(p.takeProfit1, snap.symbol)} (${FormatUtils.formatRatio(p.calculatedRrTp1)})\n" +
                                        "TP2: ${FormatUtils.formatPrice(p.takeProfit2, snap.symbol)} (${FormatUtils.formatRatio(p.calculatedRrTp2)})",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = GoldAccent
                                )
                            }
                        }
                    }
                    if (snap.summaryExplanation.isNotBlank()) {
                        item { Text(snap.summaryExplanation, style = MaterialTheme.typography.bodySmall, color = TextSecondary) }
                    }
                    items(snap.safetyValidation.checks) { chk ->
                        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(
                                if (chk.passed) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline,
                                contentDescription = null,
                                tint = if (chk.passed) BullishGreen else BearishRed,
                                modifier = Modifier.size(16.dp)
                            )
                            Text("${chk.name}: ${chk.detail}", style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { inspected = null }) { Text("Close") }
            }
        )
    }
}

private fun decisionColors(decision: AiDecision) = when (decision) {
    AiDecision.BUY -> BullishGreen to BullishGreenMuted
    AiDecision.SELL -> BearishRed to BearishRedMuted
    AiDecision.WAIT -> AmberWarn to AmberContainer
    AiDecision.NO_TRADE -> CyanInfo to CyanContainer
}
