package com.example.core

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.data.model.AiDecision
import com.example.data.model.AiSignalLifecycleStatus
import com.example.data.model.AiSmcAnalysisSnapshot
import com.example.data.model.MarketBias
import com.example.data.model.TradePlan

/**
 * Dispatches real Android system notifications for Watchlist BUY/SELL trade signals
 * (with Entry, SL, TP1, TP2) and triggered price alerts, respecting Android 13+ POST_NOTIFICATIONS.
 */
object SignalNotificationHelper {

    const val CHANNEL_CONFIRMED = "lkfx_chan_confirmed_signals"
    const val CHANNEL_CONFIRMED_NAME = "Confirmed BUY/SELL Signals"
    const val CHANNEL_CONFIRMED_DESC = "High-probability confirmed BUY and SELL trade setups with Entry, SL, TP1, and TP2."

    const val CHANNEL_DEVELOPING = "lkfx_chan_developing_signals"
    const val CHANNEL_DEVELOPING_NAME = "Developing Signals"
    const val CHANNEL_DEVELOPING_DESC = "Early notifications when market structure or prospective trade setups are forming."

    const val CHANNEL_SL_MOVEMENT = "lkfx_chan_sl_movement"
    const val CHANNEL_SL_MOVEMENT_NAME = "SL Movement Signals"
    const val CHANNEL_SL_MOVEMENT_DESC = "Alerts to move Stop Loss to Break-Even (TP1 Hit) or trail protective stop loss."

    const val CHANNEL_ALERTS = "lkfx_chan_price_alerts"
    const val CHANNEL_ALERTS_NAME = "Price Alerts"
    const val CHANNEL_ALERTS_DESC = "Notifications when your custom price target levels are triggered."

    const val CHANNEL_LIFECYCLE = "lkfx_chan_trade_lifecycle"
    const val CHANNEL_LIFECYCLE_NAME = "Trade Lifecycle & Journal"
    const val CHANNEL_LIFECYCLE_DESC = "Trade milestones, TP/SL target updates, and open journal trade tracking."

    const val CHANNEL_SENTINEL = "lkfx_chan_market_monitor"
    const val CHANNEL_SENTINEL_NAME = "Live Market Sentinel (Background)"
    const val CHANNEL_SENTINEL_DESC = "Ongoing background monitor that keeps market analysis running and sends instant notifications when your phone is locked or you switch apps."

    const val EXTRA_NAV_SYMBOL = "extra_nav_symbol"
    const val EXTRA_NAV_TAB = "extra_nav_tab"

    private val LEGACY_CHANNELS = listOf("lkfx_trade_signals", "lkfx_price_alerts", "lkfx_trade_lifecycle")

    fun buildTapIntent(context: Context, symbol: String, requestCode: Int): PendingIntent {
        val tapIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_NAV_SYMBOL, symbol)
            putExtra(EXTRA_NAV_TAB, "CHARTS")
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun hasNotificationPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun openAppNotificationSettings(context: Context) {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
            }
        } else {
            Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = android.net.Uri.fromParts("package", context.packageName, null)
            }
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    private fun safeNotify(context: Context, id: Int, notification: android.app.Notification) {
        if (!hasNotificationPermission(context)) return
        try {
            NotificationManagerCompat.from(context).notify(id, notification)
        } catch (_: SecurityException) {
            // Permission revoked concurrently
        } catch (_: Throwable) {
            // OEM notification service quirk
        }
    }

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                // Clean up old channels so stale names like "Trade Signals & Price Alerts" do not linger in App Info
                for (oldId in LEGACY_CHANNELS) {
                    runCatching { mgr.deleteNotificationChannel(oldId) }
                }

                if (mgr.getNotificationChannel(CHANNEL_CONFIRMED) == null) {
                    val c = NotificationChannel(CHANNEL_CONFIRMED, CHANNEL_CONFIRMED_NAME, NotificationManager.IMPORTANCE_HIGH).apply {
                        description = CHANNEL_CONFIRMED_DESC
                        enableVibration(true)
                    }
                    mgr.createNotificationChannel(c)
                }

                if (mgr.getNotificationChannel(CHANNEL_DEVELOPING) == null) {
                    val c = NotificationChannel(CHANNEL_DEVELOPING, CHANNEL_DEVELOPING_NAME, NotificationManager.IMPORTANCE_HIGH).apply {
                        description = CHANNEL_DEVELOPING_DESC
                        enableVibration(true)
                    }
                    mgr.createNotificationChannel(c)
                }

                if (mgr.getNotificationChannel(CHANNEL_SL_MOVEMENT) == null) {
                    val c = NotificationChannel(CHANNEL_SL_MOVEMENT, CHANNEL_SL_MOVEMENT_NAME, NotificationManager.IMPORTANCE_HIGH).apply {
                        description = CHANNEL_SL_MOVEMENT_DESC
                        enableVibration(true)
                    }
                    mgr.createNotificationChannel(c)
                }

                if (mgr.getNotificationChannel(CHANNEL_ALERTS) == null) {
                    val c = NotificationChannel(CHANNEL_ALERTS, CHANNEL_ALERTS_NAME, NotificationManager.IMPORTANCE_HIGH).apply {
                        description = CHANNEL_ALERTS_DESC
                        enableVibration(true)
                    }
                    mgr.createNotificationChannel(c)
                }

                if (mgr.getNotificationChannel(CHANNEL_LIFECYCLE) == null) {
                    val c = NotificationChannel(CHANNEL_LIFECYCLE, CHANNEL_LIFECYCLE_NAME, NotificationManager.IMPORTANCE_DEFAULT).apply {
                        description = CHANNEL_LIFECYCLE_DESC
                        enableVibration(true)
                    }
                    mgr.createNotificationChannel(c)
                }

                if (mgr.getNotificationChannel(CHANNEL_SENTINEL) == null) {
                    val c = NotificationChannel(CHANNEL_SENTINEL, CHANNEL_SENTINEL_NAME, NotificationManager.IMPORTANCE_LOW).apply {
                        description = CHANNEL_SENTINEL_DESC
                        setShowBadge(false)
                    }
                    mgr.createNotificationChannel(c)
                }
            }
        }
    }

    fun buildSentinelNotification(
        context: Context,
        statusText: String,
        activePairsCount: Int
    ): android.app.Notification {
        ensureChannel(context)
        val pendingIntent = buildTapIntent(context, "", 9001)

        val stopIntent = Intent(context, MarketMonitorService::class.java).apply {
            action = MarketMonitorService.ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            context,
            9002,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(context, CHANNEL_SENTINEL)
            .setSmallIcon(R.drawable.ic_stat_lkfx)
            .setContentTitle("LK_FX Sentinel · Active")
            .setContentText(statusText)
            .setStyle(NotificationCompat.BigTextStyle().bigText("$statusText\nBackground monitoring active for $activePairsCount instrument(s)."))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .addAction(android.R.drawable.ic_media_pause, "Pause", stopPending)
            .build()
    }

    fun notifyTradeSignal(
        context: Context,
        symbol: String,
        statusLabel: String,
        plan: TradePlan
    ) {
        if (!hasNotificationPermission(context)) return
        ensureChannel(context)

        val isBuy = plan.direction == MarketBias.BULLISH
        val sideText = if (isBuy) "BUY / LONG" else "SELL / SHORT"
        val entry = FormatUtils.formatPrice(plan.entryMid, symbol)
        val sl = FormatUtils.formatPrice(plan.stopLoss, symbol)
        val tp1 = FormatUtils.formatPrice(plan.takeProfit1, symbol)
        val tp2 = FormatUtils.formatPrice(plan.takeProfit2, symbol)
        val rr2 = FormatUtils.formatRatio(plan.riskRewardTp2)

        val title = "$symbol · $sideText ($statusLabel)"
        val summary = "Entry: $entry | SL: $sl | TP1: $tp1 | TP2: $tp2"
        val expanded = buildString {
            appendLine("$sideText · ${plan.timeframe} · R:R $rr2")
            appendLine("Entry: $entry (${FormatUtils.formatPrice(plan.entryZoneLow, symbol)}–${FormatUtils.formatPrice(plan.entryZoneHigh, symbol)})")
            appendLine("SL: $sl")
            append("TP1: $tp1 (${FormatUtils.formatRatio(plan.riskRewardTp1)}) · TP2: $tp2 ($rr2)")
        }

        val pending = buildTapIntent(context, symbol, ("sig_$symbol").hashCode())


        val targetChannel = if (statusLabel.contains("Developing", ignoreCase = true)) {
            CHANNEL_DEVELOPING
        } else {
            CHANNEL_CONFIRMED
        }

        val notification = NotificationCompat.Builder(context, targetChannel)
            .setSmallIcon(R.drawable.ic_stat_lkfx)
            .setContentTitle(title)
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(expanded))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()

        safeNotify(context, ("sig_$symbol").hashCode(), notification)
    }

    fun notifyPriceAlert(
        context: Context,
        symbol: String,
        title: String,
        message: String
    ) {
        if (!hasNotificationPermission(context)) return
        ensureChannel(context)

        val pending = buildTapIntent(context, symbol, ("alert_$symbol").hashCode())


        val notification = NotificationCompat.Builder(context, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_stat_lkfx)
            .setContentTitle(title)
            .setContentText(message)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()

        safeNotify(context, ("alert_${symbol}_${title.hashCode()}").hashCode(), notification)
    }

    fun notifyLifecycleEvent(
        context: Context,
        symbol: String,
        milestoneLabel: String,
        livePrice: Double,
        plan: TradePlan
    ) {
        if (!hasNotificationPermission(context)) return
        ensureChannel(context)

        val isBuy = plan.direction == MarketBias.BULLISH
        val side = if (isBuy) "BUY" else "SELL"
        val liveStr = FormatUtils.formatPrice(livePrice, symbol)
        val entryStr = FormatUtils.formatPrice(plan.entryMid, symbol)
        val slStr = FormatUtils.formatPrice(plan.stopLoss, symbol)
        val tp1Str = FormatUtils.formatPrice(plan.takeProfit1, symbol)
        val tp2Str = FormatUtils.formatPrice(plan.takeProfit2, symbol)

        val title = "$symbol $side · $milestoneLabel"
        val message = "Live: $liveStr | Entry: $entryStr | SL: $slStr | TP1: $tp1Str | TP2: $tp2Str"

        val pending = buildTapIntent(context, symbol, ("life_$symbol").hashCode())


        val targetChannel = if (milestoneLabel.contains("SL", ignoreCase = true) || milestoneLabel.contains("Break-Even", ignoreCase = true) || milestoneLabel.contains("BE", ignoreCase = true)) {
            CHANNEL_SL_MOVEMENT
        } else {
            CHANNEL_LIFECYCLE
        }

        val notification = NotificationCompat.Builder(context, targetChannel)
            .setSmallIcon(R.drawable.ic_stat_lkfx)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()

        safeNotify(context, ("life_${symbol}_${milestoneLabel.hashCode()}").hashCode(), notification)
    }

    fun notifyOpenTradeMilestone(
        context: Context,
        tradeId: String,
        symbol: String,
        direction: String,
        milestoneLabel: String,
        livePrice: Double,
        entryPrice: Double,
        stopLoss: Double,
        takeProfit: Double
    ) {
        if (!hasNotificationPermission(context)) return
        ensureChannel(context)

        val liveStr = FormatUtils.formatPrice(livePrice, symbol)
        val entryStr = FormatUtils.formatPrice(entryPrice, symbol)
        val slStr = FormatUtils.formatPrice(stopLoss, symbol)
        val tpStr = FormatUtils.formatPrice(takeProfit, symbol)
        val title = "Journal $symbol $direction · $milestoneLabel"
        val message = "Live: $liveStr | Entry: $entryStr | SL: $slStr | TP: $tpStr"

        val pending = buildTapIntent(context, symbol, ("trade_$tradeId").hashCode())


        val targetChannel = if (milestoneLabel.contains("SL", ignoreCase = true) || milestoneLabel.contains("BE", ignoreCase = true) || milestoneLabel.contains("Break-Even", ignoreCase = true)) {
            CHANNEL_SL_MOVEMENT
        } else {
            CHANNEL_LIFECYCLE
        }

        val notification = NotificationCompat.Builder(context, targetChannel)
            .setSmallIcon(R.drawable.ic_stat_lkfx)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()

        safeNotify(context, ("trade_${tradeId}_${milestoneLabel.hashCode()}").hashCode(), notification)
    }

    internal fun buildAiSignalNotificationText(
        snapshot: AiSmcAnalysisSnapshot,
        tzId: String = TimeUtils.UTC_ID
    ): Triple<String, String, String>? {
        if (!snapshot.isApprovedAiSignal) return null
        val plan = snapshot.signalPlan ?: return null
        val dirText = if (plan.direction == AiDecision.BUY) "BUY" else "SELL"
        val sym = snapshot.symbol
        val entry = FormatUtils.formatPrice(plan.entryMid, sym)
        val sl = FormatUtils.formatPrice(plan.stopLoss, sym)
        val tp1 = FormatUtils.formatPrice(plan.takeProfit1, sym)
        val tp2 = FormatUtils.formatPrice(plan.takeProfit2, sym)
        val rr2 = FormatUtils.formatRatio(plan.calculatedRrTp2)
        val createdStr = TimeUtils.formatDateTime(snapshot.generatedAtMs, tzId)

        val title = "LK_FX — NEW $dirText SIGNAL"
        val shortBody = "$sym $dirText · Entry $entry · SL $sl · TP1 $tp1 · TP2 $tp2 · R:R $rr2"
        val expanded = buildString {
            appendLine("Pair: $sym")
            appendLine("Direction: $dirText")
            appendLine("Entry: $entry")
            appendLine("Stop Loss: $sl")
            appendLine("Take Profit 1: $tp1")
            appendLine("Take Profit 2: $tp2")
            appendLine("Risk-to-Reward: $rr2")
            appendLine("DTF (${snapshot.dtf.timeframe}): ${snapshot.dtf.bias.label}")
            appendLine("ETF (${snapshot.etf.timeframe}): ${snapshot.etf.bias.label}")
            appendLine("CETF (${snapshot.cetf.timeframe}): ${snapshot.cetf.bias.label}")
            appendLine("Reason: ${snapshot.summaryExplanation.ifBlank { "DTF/ETF/CETF aligned SMC confirmation." }.take(220)}")
            append("Created: $createdStr")
        }
        return Triple(title, shortBody, expanded)
    }

    /**
     * Dispatches a notification ONLY for approved Gemini-powered 3-TF SMC signals.
     * Tap opens the chart for that symbol with AI drawings displayed.
     */
    fun notifyAiTradeSignal(
        context: Context,
        snapshot: AiSmcAnalysisSnapshot,
        tzId: String = TimeUtils.UTC_ID
    ) {
        if (!snapshot.isApprovedAiSignal) return
        if (!hasNotificationPermission(context)) return
        val (title, shortBody, expanded) = buildAiSignalNotificationText(snapshot, tzId) ?: return
        ensureChannel(context)

        val pending = buildTapIntent(context, snapshot.symbol, ("ai_sig_${snapshot.id}").hashCode())

        val notification = NotificationCompat.Builder(context, CHANNEL_CONFIRMED)
            .setSmallIcon(R.drawable.ic_stat_lkfx)
            .setContentTitle(title)
            .setContentText(shortBody)
            .setStyle(NotificationCompat.BigTextStyle().bigText(expanded))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()

        safeNotify(context, ("ai_sig_${snapshot.id}").hashCode(), notification)
    }

    fun notifyAiLifecycleUpdate(
        context: Context,
        snapshot: AiSmcAnalysisSnapshot,
        newStatus: AiSignalLifecycleStatus,
        livePrice: Double,
        tzId: String = TimeUtils.UTC_ID
    ) {
        if (!snapshot.isApprovedAiSignal) return
        if (!hasNotificationPermission(context)) return
        val plan = snapshot.signalPlan ?: return
        ensureChannel(context)

        val sym = snapshot.symbol
        val dir = plan.direction.label
        val liveStr = FormatUtils.formatPrice(livePrice, sym)
        val entryStr = FormatUtils.formatPrice(plan.entryMid, sym)
        val slStr = FormatUtils.formatPrice(plan.stopLoss, sym)
        val tp1Str = FormatUtils.formatPrice(plan.takeProfit1, sym)
        val tp2Str = FormatUtils.formatPrice(plan.takeProfit2, sym)
        val timeStr = TimeUtils.formatDateTime(System.currentTimeMillis(), tzId)

        val title = "LK_FX · $sym $dir — ${newStatus.label}"
        val body = "Live: $liveStr | Entry: $entryStr | SL: $slStr | TP1: $tp1Str | TP2: $tp2Str | $timeStr"
        val pending = buildTapIntent(context, sym, ("ai_life_${snapshot.id}_${newStatus.name}").hashCode())

        val targetChannel = when (newStatus) {
            AiSignalLifecycleStatus.SL_REACHED,
            AiSignalLifecycleStatus.BREAKEVEN,
            AiSignalLifecycleStatus.INVALIDATED -> CHANNEL_SL_MOVEMENT
            else -> CHANNEL_LIFECYCLE
        }

        val notification = NotificationCompat.Builder(context, targetChannel)
            .setSmallIcon(R.drawable.ic_stat_lkfx)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()

        safeNotify(context, ("ai_life_${snapshot.id}_${newStatus.name}").hashCode(), notification)
    }
}
