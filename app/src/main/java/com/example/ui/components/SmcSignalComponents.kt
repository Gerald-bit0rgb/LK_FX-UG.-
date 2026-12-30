package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Radar
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.FormatUtils
import com.example.core.TimeUtils
import com.example.data.model.AutoMonitorStatus
import com.example.data.model.MarketQuote
import com.example.data.model.SafetyValidationResult
import com.example.data.model.SignalDecision
import com.example.data.model.SignalLifecycleStatus
import com.example.data.model.SmcSignalSnapshot
import com.example.data.model.SpreadGuardConfig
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
import kotlin.math.abs
import kotlin.math.roundToInt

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
    title: String = "Signal Safety Gates (${validation.checks.size} Rules)",
    onEditSpreadGuard: (() -> Unit)? = null
) {
    TerminalCard(
        borderColor = if (validation.approved) BullishGreen.copy(alpha = 0.45f) else BearishRed.copy(alpha = 0.35f)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(8.dp))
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
                if (onEditSpreadGuard != null && chk.name.contains("Spread Guard", ignoreCase = true)) {
                    IconButton(
                        onClick = onEditSpreadGuard,
                        modifier = Modifier.testTag("safety_edit_spread_guard_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Tune,
                            contentDescription = "Edit Live Quote and Spread Guard",
                            tint = CyanInfo,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
        }
        if (onEditSpreadGuard != null) {
            Spacer(Modifier.height(6.dp))
            OutlinedButton(
                onClick = onEditSpreadGuard,
                modifier = Modifier.fillMaxWidth().height(48.dp).testTag("checklist_edit_spread_guard_button")
            ) {
                Icon(Icons.Outlined.Tune, contentDescription = null, modifier = Modifier.size(18.dp), tint = CyanInfo)
                Spacer(Modifier.width(6.dp))
                Text("Edit Live Quote & Spread Guard")
            }
        }
    }
}

@Composable
fun LiveQuoteSpreadGuardCard(
    activeSymbol: String,
    activeQuote: MarketQuote?,
    activeSnapshot: SmcSignalSnapshot? = null,
    config: SpreadGuardConfig,
    onSave: (SpreadGuardConfig) -> Unit,
    modifier: Modifier = Modifier,
    insideDialog: Boolean = false
) {
    val cleanSym = activeSymbol.trim().uppercase().ifBlank { "EURUSD" }
    val liveFeedSpread = remember(activeQuote) {
        val b = activeQuote?.bid?.takeIf { it.isFinite() && it > 0.0 }
        val a = activeQuote?.ask?.takeIf { it.isFinite() && it > 0.0 }
        when {
            b != null && a != null && a >= b -> a - b
            else -> activeQuote?.spread?.takeIf { it.isFinite() && it > 0.0 }
        }
    }

    var enabled by remember(config, cleanSym) { mutableStateOf(config.enabled) }
    var maxPctFloat by remember(config, cleanSym) {
        mutableFloatStateOf(config.maxSpreadToRiskPct.toFloat().coerceIn(5f, 100f))
    }
    var maxPctText by remember(config, cleanSym) {
        mutableStateOf(
            if (config.maxSpreadToRiskPct % 1.0 == 0.0) config.maxSpreadToRiskPct.toInt().toString()
            else config.maxSpreadToRiskPct.toString()
        )
    }
    var maxAgeText by remember(config, cleanSym) { mutableStateOf(config.maxQuoteAgeSec.toString()) }
    var useCustomSpread by remember(config, cleanSym) { mutableStateOf(config.useCustomSpread) }
    var overridesMap by remember(config, cleanSym) { mutableStateOf(config.customSpreadBySymbol) }
    var symbolSpreadText by remember(config, cleanSym, liveFeedSpread) {
        val initial = config.customSpreadBySymbol[cleanSym]
            ?: config.defaultCustomSpread.takeIf { it > 0.0 }
            ?: liveFeedSpread
        mutableStateOf(initial?.let { formatSpreadInput(it, cleanSym) }.orEmpty())
    }
    var defaultSpreadText by remember(config, cleanSym) {
        mutableStateOf(
            config.defaultCustomSpread.takeIf { it > 0.0 }?.let { formatSpreadInput(it, cleanSym) }.orEmpty()
        )
    }

    val parsedSymSpread = symbolSpreadText.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
    val parsedDefaultSpread = defaultSpreadText.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
    val parsedMaxPct = maxPctText.trim().toDoubleOrNull()?.coerceIn(5.0, 500.0) ?: maxPctFloat.toDouble()
    val parsedMaxAgeSec = maxAgeText.trim().toIntOrNull()?.coerceIn(10, 3600) ?: config.maxQuoteAgeSec

    val nowMs = System.currentTimeMillis()
    val quoteAgeSec = activeQuote?.updatedAtMs?.takeIf { it > 0L }?.let { ((nowMs - it).coerceAtLeast(0L) / 1000L).toInt() }
    val planRiskDist = activeSnapshot?.signalPlan?.let { abs(it.entryMid - it.stopLoss) }?.takeIf { it > 0.0 }
    val effectivePreviewSpread = if (useCustomSpread) {
        parsedSymSpread ?: parsedDefaultSpread
    } else {
        liveFeedSpread
    }
    val previewPct = if (effectivePreviewSpread != null && planRiskDist != null) {
        (effectivePreviewSpread / planRiskDist) * 100.0
    } else null

    val content: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Outlined.Tune, contentDescription = null, tint = CyanInfo, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Column {
                        Text(
                            "Live Quote & Spread Guard",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                        )
                        Text(
                            "Edit live spread override, max spread % of risk, & quote age ($cleanSym)",
                            style = MaterialTheme.typography.labelSmall,
                            color = TextSecondary
                        )
                    }
                }
                Spacer(Modifier.width(6.dp))
                StatusPill(
                    text = if (enabled) "BLOCKING ON" else "ADVISORY ONLY",
                    color = if (enabled) BullishGreen else AmberWarn,
                    backgroundColor = if (enabled) BullishGreenMuted else AmberContainer
                )
            }

            // Live Quote Diagnostics Card
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ObsidianSurfaceVariant.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
                    .border(1.dp, ObsidianBorder, RoundedCornerShape(10.dp))
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    "Live Quote · $cleanSym (${activeQuote?.providerName ?: "No active quote"})",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = CyanInfo
                )
                Text(
                    "Price: ${FormatUtils.formatPrice(activeQuote?.price, cleanSym)} · " +
                        "Bid: ${FormatUtils.formatPrice(activeQuote?.bid, cleanSym)} · " +
                        "Ask: ${FormatUtils.formatPrice(activeQuote?.ask, cleanSym)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
                Text(
                    "Feed Spread: ${liveFeedSpread?.let { FormatUtils.formatPrice(it, cleanSym) } ?: "Unavailable"} · " +
                        "Quote Age: ${quoteAgeSec?.let { "${it}s (limit ${parsedMaxAgeSec}s)" } ?: "Unavailable"}",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextTertiary
                )
                if (planRiskDist != null) {
                    val ratioColor = when {
                        previewPct == null -> AmberWarn
                        previewPct <= parsedMaxPct -> BullishGreen
                        !enabled -> AmberWarn
                        else -> BearishRed
                    }
                    val statusWord = when {
                        previewPct == null -> "NEEDS SPREAD"
                        previewPct <= parsedMaxPct -> "WOULD PASS"
                        !enabled -> "WARN ONLY"
                        else -> "WOULD REJECT"
                    }
                    val pctDisplay = previewPct?.let { "${it.roundToInt()}%" } ?: "—"
                    Text(
                        "Preview vs SL Risk (${FormatUtils.formatPrice(planRiskDist, cleanSym)}): " +
                            "${effectivePreviewSpread?.let { FormatUtils.formatPrice(it, cleanSym) } ?: "—"} = $pctDisplay (limit ${parsedMaxPct.toInt()}%) · $statusWord",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = ratioColor
                    )
                }
            }

            // Enforce Guard Switch
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Enforce Spread & Quote Guard", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold))
                    Text(
                        "When off, wide spreads stay visible as warnings instead of blocking signals.",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary
                    )
                }
                Spacer(Modifier.width(8.dp))
                Switch(
                    checked = enabled,
                    onCheckedChange = { enabled = it },
                    modifier = Modifier.testTag("spread_guard_enabled_switch")
                )
            }

            // Max Spread % of Risk
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "Max Spread % of SL Risk (${parsedMaxPct.toInt()}%)",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold)
                )
                Slider(
                    value = maxPctFloat.coerceIn(5f, 100f),
                    onValueChange = {
                        val stepped = (it / 5f).roundToInt() * 5f
                        maxPctFloat = stepped.coerceIn(5f, 100f)
                        maxPctText = maxPctFloat.toInt().toString()
                    },
                    valueRange = 5f..100f,
                    modifier = Modifier.testTag("spread_guard_max_pct_slider")
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf(15, 25, 50, 75, 100).forEach { pctPreset ->
                            FilterChip(
                                selected = parsedMaxPct.roundToInt() == pctPreset,
                                onClick = {
                                    maxPctFloat = pctPreset.toFloat()
                                    maxPctText = pctPreset.toString()
                                },
                                label = { Text("${pctPreset}%") },
                                modifier = Modifier.height(48.dp)
                            )
                        }
                    }
                    OutlinedTextField(
                        value = maxPctText,
                        onValueChange = { v ->
                            maxPctText = v
                            v.toFloatOrNull()?.let { f -> maxPctFloat = f.coerceIn(5f, 100f) }
                        },
                        label = { Text("%") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true,
                        modifier = Modifier.width(84.dp).testTag("spread_guard_max_pct_input")
                    )
                }
            }

            // Custom Spread Override Toggle + Inputs
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Custom Spread Override", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold))
                    Text(
                        "Replace feed/estimated spread (e.g. set 0.00005 for tight ECN broker spread on $cleanSym).",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary
                    )
                }
                Spacer(Modifier.width(8.dp))
                Switch(
                    checked = useCustomSpread,
                    onCheckedChange = { checked ->
                        useCustomSpread = checked
                        if (checked && symbolSpreadText.isBlank() && liveFeedSpread != null) {
                            symbolSpreadText = formatSpreadInput(liveFeedSpread, cleanSym)
                        }
                    },
                    modifier = Modifier.testTag("spread_guard_custom_toggle")
                )
            }

            if (useCustomSpread) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = symbolSpreadText,
                        onValueChange = { symbolSpreadText = it },
                        label = { Text("$cleanSym Spread") },
                        placeholder = { Text(liveFeedSpread?.let { formatSpreadInput(it, cleanSym) } ?: "0.00008") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true,
                        modifier = Modifier.weight(1f).testTag("spread_guard_symbol_spread_input")
                    )
                    OutlinedTextField(
                        value = defaultSpreadText,
                        onValueChange = { defaultSpreadText = it },
                        label = { Text("Fallback Spread") },
                        placeholder = { Text("Optional") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true,
                        modifier = Modifier.weight(1f).testTag("spread_guard_default_spread_input")
                    )
                }
                if (overridesMap.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        overridesMap.entries.sortedBy { it.key }.forEach { (sym, valSpread) ->
                            FilterChip(
                                selected = sym == cleanSym,
                                onClick = {
                                    overridesMap = overridesMap - sym
                                    if (sym == cleanSym) symbolSpreadText = ""
                                },
                                label = { Text("$sym: ${formatSpreadInput(valSpread, sym)}") },
                                trailingIcon = {
                                    Icon(
                                        Icons.Outlined.Close,
                                        contentDescription = "Remove $sym custom spread",
                                        modifier = Modifier.size(16.dp)
                                    )
                                },
                                modifier = Modifier.height(48.dp)
                            )
                        }
                    }
                }
            }

            // Max Live Quote Age
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "Max Live Quote Age (${parsedMaxAgeSec}s)",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold)
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf(30, 120, 300, 600).forEach { agePreset ->
                            FilterChip(
                                selected = parsedMaxAgeSec == agePreset,
                                onClick = { maxAgeText = agePreset.toString() },
                                label = { Text("${agePreset}s") },
                                modifier = Modifier.height(48.dp)
                            )
                        }
                    }
                    OutlinedTextField(
                        value = maxAgeText,
                        onValueChange = { maxAgeText = it },
                        label = { Text("Sec") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.width(84.dp).testTag("spread_guard_max_age_input")
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        val defaults = SpreadGuardConfig()
                        enabled = defaults.enabled
                        maxPctFloat = defaults.maxSpreadToRiskPct.toFloat()
                        maxPctText = defaults.maxSpreadToRiskPct.toInt().toString()
                        maxAgeText = defaults.maxQuoteAgeSec.toString()
                        useCustomSpread = defaults.useCustomSpread
                        overridesMap = defaults.customSpreadBySymbol
                        symbolSpreadText = ""
                        defaultSpreadText = ""
                        onSave(defaults)
                    },
                    modifier = Modifier.weight(0.9f).height(48.dp).testTag("spread_guard_reset_button")
                ) {
                    Icon(Icons.Outlined.RestartAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Reset")
                }
                Button(
                    onClick = {
                        val updatedMap = overridesMap.toMutableMap()
                        if (parsedSymSpread != null) {
                            updatedMap[cleanSym] = parsedSymSpread
                        } else {
                            updatedMap.remove(cleanSym)
                        }
                        val nextCfg = SpreadGuardConfig(
                            enabled = enabled,
                            maxSpreadToRiskPct = parsedMaxPct,
                            maxQuoteAgeSec = parsedMaxAgeSec,
                            useCustomSpread = useCustomSpread,
                            defaultCustomSpread = parsedDefaultSpread ?: 0.0,
                            customSpreadBySymbol = updatedMap
                        )
                        onSave(nextCfg)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = EmeraldPrimary, contentColor = TextOnEmerald),
                    modifier = Modifier.weight(1.4f).height(48.dp).testTag("spread_guard_save_button")
                ) {
                    Text("Save & Re-evaluate")
                }
            }
        }
    }

    if (insideDialog) {
        Column(modifier = modifier.fillMaxWidth()) { content() }
    } else {
        TerminalCard(modifier = modifier, borderColor = CyanInfo.copy(alpha = 0.4f)) {
            content()
        }
    }
}

@Composable
fun LiveQuoteSpreadGuardDialog(
    symbol: String,
    quote: MarketQuote?,
    snapshot: SmcSignalSnapshot? = null,
    config: SpreadGuardConfig,
    onSave: (SpreadGuardConfig) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = null,
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                LiveQuoteSpreadGuardCard(
                    activeSymbol = symbol,
                    activeQuote = quote,
                    activeSnapshot = snapshot,
                    config = config,
                    onSave = {
                        onSave(it)
                        onDismiss()
                    },
                    insideDialog = true
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}

private fun formatSpreadInput(spread: Double, symbol: String): String {
    val raw = FormatUtils.formatPrice(spread, symbol)
    return if (raw == "—") spread.toString() else raw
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
