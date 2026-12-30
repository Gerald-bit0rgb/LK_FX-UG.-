package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.TrendingDown
import androidx.compose.material.icons.automirrored.filled.TrendingFlat
import androidx.compose.material.icons.automirrored.filled.TrendingUp
import androidx.compose.material.icons.outlined.Calculate
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.FormatUtils
import com.example.core.TradeCopyHelper
import com.example.data.model.FeedStatus
import com.example.data.model.JournalTrade
import com.example.data.model.MarketBias
import com.example.data.model.MarketQuote
import com.example.data.model.PriceAlert
import com.example.data.model.SetupStatus
import com.example.data.model.TradePlan
import com.example.domain.engine.TradeLifecycleEngine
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
import com.example.ui.theme.MonoPriceSmall
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianSurface
import com.example.ui.theme.ObsidianSurfaceVariant
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.TextTertiary
import kotlinx.coroutines.delay

@Composable
fun TerminalCard(
    modifier: Modifier = Modifier,
    borderColor: Color = ObsidianBorder,
    containerColor: Color = ObsidianSurface,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    if (onClick != null) {
        Surface(
            onClick = onClick,
            modifier = modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            color = containerColor,
            border = BorderStroke(1.dp, borderColor)
        ) {
            Column(modifier = Modifier.padding(16.dp), content = content)
        }
    } else {
        Surface(
            modifier = modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            color = containerColor,
            border = BorderStroke(1.dp, borderColor)
        ) {
            Column(modifier = Modifier.padding(16.dp), content = content)
        }
    }
}

@Composable
fun StatusPill(
    text: String,
    color: Color,
    backgroundColor: Color,
    showDot: Boolean = false
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50.dp))
            .background(backgroundColor)
            .border(1.dp, color.copy(alpha = 0.35f), RoundedCornerShape(50.dp))
            .padding(horizontal = 9.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (showDot) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(color)
            )
            Spacer(Modifier.width(5.dp))
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
            color = color,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun ConnectionStatusBadge(
    status: com.example.data.marketdata.ConnectionStatus,
    wsLive: Boolean = false
) {
    val (label, fg, bg, dot) = when (status) {
        com.example.data.marketdata.ConnectionStatus.LIVE ->
            QuadBadge(if (wsLive) "LIVE WS" else "LIVE", BullishGreen, BullishGreenMuted, true)
        com.example.data.marketdata.ConnectionStatus.BACKUP_PROVIDER ->
            QuadBadge(if (wsLive) "LIVE WS" else "LIVE", BullishGreen, BullishGreenMuted, true)
        com.example.data.marketdata.ConnectionStatus.RECONNECTING ->
            QuadBadge("RECONNECTING", CyanInfo, CyanContainer, false)
        com.example.data.marketdata.ConnectionStatus.DELAYED ->
            QuadBadge("DELAYED", AmberWarn, AmberContainer, false)
        com.example.data.marketdata.ConnectionStatus.DISCONNECTED ->
            QuadBadge("DISCONNECTED", BearishRed, BearishRedMuted, false)
    }
    StatusPill(text = label, color = fg, backgroundColor = bg, showDot = dot)
}

private data class QuadBadge(val label: String, val fg: Color, val bg: Color, val dot: Boolean)

@Composable
fun FeedStatusBadge(
    status: FeedStatus,
    wsLive: Boolean = false,
    connectionStatus: com.example.data.marketdata.ConnectionStatus? = null
) {
    if (connectionStatus != null) {
        ConnectionStatusBadge(connectionStatus, wsLive = wsLive)
        return
    }
    val (label, fg, bg) = when {
        status == FeedStatus.LIVE && wsLive -> Triple("LIVE WS", BullishGreen, BullishGreenMuted)
        status == FeedStatus.LIVE -> Triple("LIVE", BullishGreen, BullishGreenMuted)
        status == FeedStatus.DELAYED -> Triple("DELAYED", CyanInfo, CyanContainer)
        status == FeedStatus.CACHED -> Triple("DELAYED", AmberWarn, AmberContainer)
        status == FeedStatus.CONNECTING -> Triple("RECONNECTING", AmberWarn, AmberContainer)
        status == FeedStatus.UNAVAILABLE -> Triple("DISCONNECTED", TextSecondary, ObsidianSurfaceVariant)
        else -> Triple("DISCONNECTED", BearishRed, BearishRedMuted)
    }
    StatusPill(text = label, color = fg, backgroundColor = bg, showDot = status == FeedStatus.LIVE)
}

/**
 * Returns true when a quote is live from Deriv (primary or failover) or Binance,
 * so UI labels highlight "DERIV LIVE" / "BINANCE LIVE" in green.
 */
fun isLiveProviderHighlight(quote: MarketQuote?): Boolean {
    if (quote == null || quote.price == null || quote.feedStatus != FeedStatus.LIVE) return false
    return quote.providerId == com.example.data.marketdata.ProviderId.DERIV ||
        quote.providerId == com.example.data.marketdata.ProviderId.BINANCE ||
        quote.providerName.contains("Deriv", ignoreCase = true) ||
        quote.providerName.contains("Binance", ignoreCase = true)
}

/**
 * Formats an instrument's active provider string clearly, e.g.:
 * "EURUSD — OANDA", "EURUSD — DERIV LIVE", "V75 — DERIV LIVE", "BTCUSDT — BINANCE LIVE"
 */
fun formatActiveProviderLabel(
    symbol: String,
    defaultProviderName: String,
    quote: MarketQuote?
): String {
    val active = when {
        quote == null -> defaultProviderName
        quote.providerId == com.example.data.marketdata.ProviderId.NONE && quote.price == null -> "DISCONNECTED"
        quote.price != null && quote.feedStatus == FeedStatus.LIVE &&
            (quote.providerId == com.example.data.marketdata.ProviderId.DERIV ||
                quote.providerName.contains("Deriv", ignoreCase = true)) -> "DERIV LIVE"
        quote.price != null && quote.feedStatus == FeedStatus.LIVE &&
            (quote.providerId == com.example.data.marketdata.ProviderId.BINANCE ||
                quote.providerName.contains("Binance", ignoreCase = true)) -> "BINANCE LIVE"
        quote.isBackupProvider && quote.providerId != com.example.data.marketdata.ProviderId.NONE ->
            if (quote.feedStatus == FeedStatus.LIVE) "${quote.providerId.label} LIVE" else quote.providerId.label
        quote.providerId != com.example.data.marketdata.ProviderId.NONE -> quote.providerId.label
        else -> quote.providerName.ifBlank { defaultProviderName }
    }
    return "$symbol — $active"
}

@Composable
fun BiasBadge(bias: MarketBias) {
    val (fg, bg, icon) = when (bias) {
        MarketBias.BULLISH -> Triple(BullishGreen, BullishGreenMuted, Icons.AutoMirrored.Filled.TrendingUp)
        MarketBias.BEARISH -> Triple(BearishRed, BearishRedMuted, Icons.AutoMirrored.Filled.TrendingDown)
        MarketBias.RANGING -> Triple(AmberWarn, AmberContainer, Icons.AutoMirrored.Filled.TrendingFlat)
        MarketBias.UNCLEAR -> Triple(TextSecondary, ObsidianSurfaceVariant, Icons.AutoMirrored.Filled.TrendingFlat)
    }
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .border(1.dp, fg.copy(alpha = 0.3f), RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = bias.label, tint = fg, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(4.dp))
        Text(
            text = bias.label.uppercase(),
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
            color = fg
        )
    }
}

@Composable
fun SetupStatusBadge(status: SetupStatus) {
    val (fg, bg) = when (status) {
        SetupStatus.CONFIRMED -> BullishGreen to BullishGreenMuted
        SetupStatus.DEVELOPING -> CyanInfo to CyanContainer
        SetupStatus.WAITING -> AmberWarn to AmberContainer
        SetupStatus.INVALIDATED -> BearishRed to BearishRedMuted
        SetupStatus.NO_TRADE -> TextSecondary to ObsidianSurfaceVariant
    }
    StatusPill(text = status.label.uppercase(), color = fg, backgroundColor = bg, showDot = status == SetupStatus.CONFIRMED)
}

@Composable
fun MetricCell(
    label: String,
    value: String,
    modifier: Modifier
) {
    MetricCell(
        label = label,
        value = value,
        valueColor = MaterialTheme.colorScheme.onSurface,
        modifier = modifier
    )
}

@Composable
fun MetricCell(
    label: String,
    value: String,
    valueColor: Color = MaterialTheme.colorScheme.onSurface,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        Text(
            text = label.uppercase(),
            style = MaterialTheme.typography.labelSmall,
            color = TextTertiary,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(3.dp))
        Text(
            text = value,
            style = MonoPriceSmall.copy(fontWeight = FontWeight.SemiBold),
            color = valueColor,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun CopyablePriceCell(
    label: String,
    value: String,
    valueColor: Color = MaterialTheme.colorScheme.onSurface,
    modifier: Modifier = Modifier,
    copyLabel: String = label,
    tag: String? = null
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    var copied by remember(value) { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1400)
            copied = false
        }
    }

    Surface(
        onClick = {
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            TradeCopyHelper.copyPrice(context, copyLabel, value)
            copied = true
        },
        shape = RoundedCornerShape(8.dp),
        color = if (copied) BullishGreenMuted else ObsidianSurfaceVariant,
        border = BorderStroke(1.dp, if (copied) BullishGreen.copy(alpha = 0.6f) else valueColor.copy(alpha = 0.28f)),
        modifier = modifier
            .heightIn(min = 48.dp)
            .let { if (tag != null) it.testTag(tag) else it }
    ) {
        Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (copied) "COPIED" else label.uppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (copied) BullishGreen else TextTertiary,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(3.dp))
                Icon(
                    imageVector = if (copied) Icons.Outlined.Check else Icons.Outlined.ContentCopy,
                    contentDescription = "Copy $copyLabel",
                    tint = if (copied) BullishGreen else valueColor.copy(alpha = 0.85f),
                    modifier = Modifier.size(12.dp)
                )
            }
            Spacer(Modifier.height(2.dp))
            Text(
                text = value,
                style = MonoPriceSmall.copy(fontWeight = FontWeight.SemiBold),
                color = valueColor,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun SignalQuickActionRow(
    symbol: String,
    plan: TradePlan,
    modifier: Modifier = Modifier,
    onSendToRiskCalc: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    var copiedAll by remember(symbol, plan.entryMid) { mutableStateOf(false) }

    LaunchedEffect(copiedAll) {
        if (copiedAll) {
            delay(1600)
            copiedAll = false
        }
    }

    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        OutlinedButton(
            onClick = {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                TradeCopyHelper.copyFullSignal(context, symbol, plan)
                copiedAll = true
            },
            modifier = Modifier
                .weight(1f)
                .height(48.dp)
                .testTag("copy_full_signal_button"),
            shape = RoundedCornerShape(10.dp)
        ) {
            Icon(
                imageVector = if (copiedAll) Icons.Outlined.Check else Icons.Outlined.ContentCopy,
                contentDescription = null,
                tint = if (copiedAll) BullishGreen else CyanInfo,
                modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = if (copiedAll) "Copied Signal" else "Copy Signal",
                color = if (copiedAll) BullishGreen else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (onSendToRiskCalc != null) {
            OutlinedButton(
                onClick = onSendToRiskCalc,
                modifier = Modifier
                    .height(48.dp)
                    .testTag("send_to_risk_calc_button"),
                shape = RoundedCornerShape(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Calculate,
                    contentDescription = "Calculate Lot Size",
                    tint = GoldAccent,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
        OutlinedButton(
            onClick = { TradeCopyHelper.openMetaTrader5(context) },
            modifier = Modifier
                .weight(0.85f)
                .height(48.dp)
                .testTag("open_mt5_button"),
            shape = RoundedCornerShape(10.dp)
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                contentDescription = null,
                tint = EmeraldPrimary,
                modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text("Open MT5", maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
fun SectionHeader(title: String, subtitle: String? = null, trailing: (@Composable () -> Unit)? = null) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
            }
        }
        if (trailing != null) {
            Spacer(Modifier.width(10.dp))
            trailing()
        }
    }
}

@Composable
fun EmptyStateView(
    icon: ImageVector = Icons.Outlined.Inbox,
    title: String,
    message: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(icon, contentDescription = null, tint = TextTertiary, modifier = Modifier.size(40.dp))
        Spacer(Modifier.height(10.dp))
        Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center)
        Spacer(Modifier.height(6.dp))
        Text(message, style = MaterialTheme.typography.bodyMedium, color = TextSecondary, textAlign = TextAlign.Center)
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.height(14.dp))
            Button(
                onClick = onAction,
                colors = ButtonDefaults.buttonColors(containerColor = EmeraldPrimary)
            ) {
                Text(actionLabel)
            }
        }
    }
}

@Composable
fun ErrorStateView(
    message: String,
    onRetry: (() -> Unit)? = null,
    offline: Boolean = false
) {
    EmptyStateView(
        icon = if (offline) Icons.Outlined.CloudOff else Icons.Outlined.ErrorOutline,
        title = if (offline) "Feed Unavailable" else "Something went wrong",
        message = message,
        actionLabel = if (onRetry != null) "Retry" else null,
        onAction = onRetry
    )
}

@Composable
fun LoadingStateView(label: String = "Loading live data...") {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        CircularProgressIndicator(color = EmeraldPrimary, strokeWidth = 2.5.dp, modifier = Modifier.size(28.dp))
        Spacer(Modifier.height(10.dp))
        Text(label, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
    }
}

fun buildJournalTradeFromPlan(
    symbol: String,
    plan: TradePlan,
    balance: Double,
    riskPercent: Double,
    quotes: Map<String, MarketQuote>,
    strategyLabel: String,
    entryReason: String,
    signalId: String
): JournalTrade {
    val autoSize = TradeLifecycleEngine.calculateRecommendedSize(
        symbol = symbol,
        plan = plan,
        balance = balance,
        riskPercent = riskPercent,
        quotes = quotes
    ) ?: 0.0
    return JournalTrade(
        symbol = symbol,
        direction = if (plan.direction == MarketBias.BULLISH) "LONG" else "SHORT",
        status = "OPEN",
        entryPrice = plan.entryMid,
        stopLoss = plan.stopLoss,
        takeProfit = plan.takeProfit2,
        positionSize = autoSize,
        riskPercent = riskPercent,
        plannedRr = plan.riskRewardTp2,
        timeframe = plan.timeframe,
        strategy = strategyLabel,
        setupNotes = "TP1: ${FormatUtils.formatPrice(plan.takeProfit1, symbol)} (${FormatUtils.formatRatio(plan.riskRewardTp1)}) | TP2: ${FormatUtils.formatPrice(plan.takeProfit2, symbol)} (${FormatUtils.formatRatio(plan.riskRewardTp2)}) | ${plan.evidence.joinToString("; ")}",
        entryReason = entryReason,
        signalId = signalId
    )
}

@Composable
fun QuickPriceAlertDialog(
    symbol: String,
    livePrice: Double?,
    plan: TradePlan?,
    timeframeCode: String,
    sessionLevels: com.example.data.model.SessionLevelSet? = null,
    onDismiss: () -> Unit,
    onCreate: (PriceAlert) -> Unit
) {
    val defaultTarget = plan?.entryMid ?: livePrice ?: 0.0
    var targetText by remember(symbol, defaultTarget) {
        mutableStateOf(if (defaultTarget > 0.0) FormatUtils.formatPrice(defaultTarget, symbol) else "")
    }
    var condition by remember(symbol, defaultTarget, livePrice) {
        val cond = if (livePrice != null && defaultTarget > 0.0 && defaultTarget < livePrice) {
            "CROSS_BELOW"
        } else "CROSS_ABOVE"
        mutableStateOf(cond)
    }
    var note by remember(symbol, plan) {
        mutableStateOf(if (plan != null) "${if (plan.direction == MarketBias.BULLISH) "BUY" else "SELL"} setup level" else "")
    }
    val isDynamicCondition = condition in setOf("PDH", "PDL", "SESSION_HIGH", "SESSION_LOW")

    fun selectPreset(price: Double, label: String, condOverride: String? = null) {
        targetText = FormatUtils.formatPrice(price, symbol)
        condition = condOverride ?: if (livePrice != null && price < livePrice) "CROSS_BELOW" else "CROSS_ABOVE"
        note = "$symbol $label"
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Quick Price Alert · $symbol") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (livePrice != null) {
                    Text(
                        "Live Price: ${FormatUtils.formatPrice(livePrice, symbol)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary
                    )
                }
                if (plan != null || sessionLevels?.previousDayHigh != null || sessionLevels?.previousDayLow != null) {
                    Text("Tap a level preset:", style = MaterialTheme.typography.labelSmall, color = TextTertiary)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (plan != null) {
                            OutlinedButton(onClick = { selectPreset(plan.entryMid, "Entry") }, modifier = Modifier.height(48.dp)) {
                                Text("Entry")
                            }
                            OutlinedButton(onClick = { selectPreset(plan.stopLoss, "Stop Loss") }, modifier = Modifier.height(48.dp)) {
                                Text("SL")
                            }
                            OutlinedButton(onClick = { selectPreset(plan.takeProfit1, "TP1") }, modifier = Modifier.height(48.dp)) {
                                Text("TP1")
                            }
                            OutlinedButton(onClick = { selectPreset(plan.takeProfit2, "TP2") }, modifier = Modifier.height(48.dp)) {
                                Text("TP2")
                            }
                        }
                        sessionLevels?.previousDayHigh?.let { pdh ->
                            OutlinedButton(onClick = { selectPreset(pdh, "PDH Sweep", "PDH") }, modifier = Modifier.height(48.dp)) {
                                Text("PDH")
                            }
                        }
                        sessionLevels?.previousDayLow?.let { pdl ->
                            OutlinedButton(onClick = { selectPreset(pdl, "PDL Sweep", "PDL") }, modifier = Modifier.height(48.dp)) {
                                Text("PDL")
                            }
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        "CROSS_ABOVE" to "Above",
                        "CROSS_BELOW" to "Below",
                        "PCT_MOVE" to "% Move",
                        "PDH" to "PDH",
                        "PDL" to "PDL",
                        "SESSION_HIGH" to "Sess H",
                        "SESSION_LOW" to "Sess L"
                    ).forEach { (code, label) ->
                        FilterChip(
                            selected = condition == code,
                            onClick = {
                                condition = code
                                if (code == "PCT_MOVE") targetText = "1.5"
                            },
                            label = { Text(label) },
                            modifier = Modifier.height(48.dp)
                        )
                    }
                }
                OutlinedTextField(
                    value = targetText,
                    onValueChange = { targetText = it },
                    label = {
                        Text(
                            when (condition) {
                                "PCT_MOVE" -> "24h Move (%)"
                                "PDH", "PDL", "SESSION_HIGH", "SESSION_LOW" -> "Level (auto-tracks if blank)"
                                else -> "Target Price"
                            }
                        )
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it },
                    label = { Text("Note (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val parsed = targetText.replace(",", "").toDoubleOrNull()
                    val target = when {
                        isDynamicCondition -> parsed ?: 0.0
                        parsed != null && parsed > 0.0 -> parsed
                        else -> return@Button
                    }
                    onCreate(
                        PriceAlert(
                            symbol = symbol,
                            condition = condition,
                            targetValue = target,
                            timeframe = timeframeCode,
                            note = note
                        )
                    )
                }
            ) { Text("Set Alert") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

private val SIGNAL_TF_PRESETS = listOf(
    "H4-M15-M1" to com.example.data.model.MtfConfig(
        directionTf = com.example.data.model.Timeframe.H4,
        middleTf = com.example.data.model.Timeframe.M15,
        entryTf = com.example.data.model.Timeframe.M1
    ),
    "H4-H1-M15" to com.example.data.model.MtfConfig(
        directionTf = com.example.data.model.Timeframe.H4,
        middleTf = com.example.data.model.Timeframe.H1,
        entryTf = com.example.data.model.Timeframe.M15
    ),
    "D1-H4-H1" to com.example.data.model.MtfConfig(
        directionTf = com.example.data.model.Timeframe.D1,
        middleTf = com.example.data.model.Timeframe.H4,
        entryTf = com.example.data.model.Timeframe.H1
    ),
    "H1-M15-M5" to com.example.data.model.MtfConfig(
        directionTf = com.example.data.model.Timeframe.H1,
        middleTf = com.example.data.model.Timeframe.M15,
        entryTf = com.example.data.model.Timeframe.M5
    )
)

@Composable
fun SignalTimeframeSelectorCard(
    config: com.example.data.model.MtfConfig,
    title: String = "3-TF SMC Timeframe Hierarchy",
    subtitle: String = "Used for DTF → ETF → CETF decisions, Entry/SL/TP plans, watchlist scanning & alerts",
    onUpdate: (com.example.data.model.MtfConfig) -> Unit
) {
    val valid = config.directionTf.rank > config.middleTf.rank && config.middleTf.rank > config.entryTf.rank
    TerminalCard {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(2.dp))
        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SIGNAL_TF_PRESETS.forEach { (label, preset) ->
                val selected = config.directionTf == preset.directionTf &&
                    config.middleTf == preset.middleTf &&
                    config.entryTf == preset.entryTf
                FilterChip(
                    selected = selected,
                    onClick = { onUpdate(config.copy(directionTf = preset.directionTf, middleTf = preset.middleTf, entryTf = preset.entryTf)) },
                    label = { Text(label) },
                    modifier = Modifier.height(48.dp).testTag("tf_preset_${label.lowercase()}")
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SignalTfDropdown("Direction (DTF)", config.directionTf, Modifier.weight(1f)) {
                onUpdate(config.copy(directionTf = it))
            }
            SignalTfDropdown("Entry (ETF)", config.middleTf, Modifier.weight(1f)) {
                onUpdate(config.copy(middleTf = it))
            }
            SignalTfDropdown("Confirm (CETF)", config.entryTf, Modifier.weight(1f)) {
                onUpdate(config.copy(entryTf = it))
            }
        }
        if (!valid) {
            Spacer(Modifier.height(6.dp))
            Text(
                "Hierarchy must be strictly decreasing: DTF > ETF > CETF (e.g. H4 → M15 → M1).",
                style = MaterialTheme.typography.bodySmall,
                color = BearishRed
            )
        }
    }
}

@Composable
private fun SignalTfDropdown(
    label: String,
    value: com.example.data.model.Timeframe,
    modifier: Modifier = Modifier,
    onSelect: (com.example.data.model.Timeframe) -> Unit
) {
    var open by remember { mutableStateOf(false) }
    Column(modifier = modifier) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = TextTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
            Box(contentAlignment = Alignment.Center) {
                Text(value.code, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold))
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            com.example.data.model.Timeframe.entries.forEach { tf ->
                DropdownMenuItem(text = { Text(tf.code) }, onClick = { open = false; onSelect(tf) })
            }
        }
    }
}
