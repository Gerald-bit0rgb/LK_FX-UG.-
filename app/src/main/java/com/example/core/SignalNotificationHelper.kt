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
import com.example.data.model.MarketBias
import com.example.data.model.SignalDecision
import com.example.data.model.SignalLifecycleStatus
import com.example.data.model.SmcSignalSnapshot
import com.example.data.model.TradePlan

/**
 * Dispatches Android system notifications for approved deterministic 3-TF SMC signals,
 * lifecycle updates, open journal milestones, and triggered price alerts.
 */
object SignalNotificationHelper {

    const val CHANNEL_CONFIRMED = "lkfx_chan_confirmed_signals"
    const val CHANNEL_CONFIRMED_NAME = "Confirmed BUY/SELL Signals"
    const val CHANNEL_CONFIRMED_DESC = "Approved 3-TF SMC BUY and SELL confirmations with Entry, SL, TP1, and TP2."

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
    const val CHANNEL_SENTINEL_DESC = "Foreground monitor tracking DTF→ETF→CETF candle closes for approved SMC confirmations."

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

    /**
     * Checks whether the given notification channel is permitted to display alerts on Android 8+
     * (including Android 9 / API 28). Returns true on pre-Oreo devices where channels do not exist.
     */
    fun isChannelEnabled(context: Context, channelId: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        return runCatching {
            val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return@runCatching false
            val channel = mgr.getNotificationChannel(channelId) ?: return@runCatching true
            channel.importance != NotificationManager.IMPORTANCE_NONE
        }.getOrDefault(false)
    }

    /**
     * Dispatches a notification to the Android system and returns TRUE only when the dispatch
     * succeeds without disabled permissions, muted channels, or system exceptions.
     */
    private fun safeNotify(
        context: Context,
        id: Int,
        channelId: String,
        notification: android.app.Notification
    ): Boolean {
        if (!hasNotificationPermission(context)) return false
        val mgrCompat = NotificationManagerCompat.from(context)
        if (!mgrCompat.areNotificationsEnabled()) return false
        if (!isChannelEnabled(context, channelId)) return false
        return try {
            mgrCompat.notify(id, notification)
            true
        } catch (_: SecurityException) {
            false
        } catch (_: Throwable) {
            false
        }
    }

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                for (oldId in LEGACY_CHANNELS) {
                    runCatching { mgr.deleteNotificationChannel(oldId) }
                }

                if (mgr.getNotificationChannel(CHANNEL_CONFIRMED) == null) {
                    mgr.createNotificationChannel(
                        NotificationChannel(CHANNEL_CONFIRMED, CHANNEL_CONFIRMED_NAME, NotificationManager.IMPORTANCE_HIGH).apply {
                            description = CHANNEL_CONFIRMED_DESC
                            enableVibration(true)
                            enableLights(true)
                            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
                        }
                    )
                }
                if (mgr.getNotificationChannel(CHANNEL_DEVELOPING) == null) {
                    mgr.createNotificationChannel(
                        NotificationChannel(CHANNEL_DEVELOPING, CHANNEL_DEVELOPING_NAME, NotificationManager.IMPORTANCE_HIGH).apply {
                            description = CHANNEL_DEVELOPING_DESC
                            enableVibration(true)
                            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
                        }
                    )
                }
                if (mgr.getNotificationChannel(CHANNEL_SL_MOVEMENT) == null) {
                    mgr.createNotificationChannel(
                        NotificationChannel(CHANNEL_SL_MOVEMENT, CHANNEL_SL_MOVEMENT_NAME, NotificationManager.IMPORTANCE_HIGH).apply {
                            description = CHANNEL_SL_MOVEMENT_DESC
                            enableVibration(true)
                            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
                        }
                    )
                }
                if (mgr.getNotificationChannel(CHANNEL_ALERTS) == null) {
                    mgr.createNotificationChannel(
                        NotificationChannel(CHANNEL_ALERTS, CHANNEL_ALERTS_NAME, NotificationManager.IMPORTANCE_HIGH).apply {
                            description = CHANNEL_ALERTS_DESC
                            enableVibration(true)
                            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
                        }
                    )
                }
                if (mgr.getNotificationChannel(CHANNEL_LIFECYCLE) == null) {
                    mgr.createNotificationChannel(
                        NotificationChannel(CHANNEL_LIFECYCLE, CHANNEL_LIFECYCLE_NAME, NotificationManager.IMPORTANCE_DEFAULT).apply {
                            description = CHANNEL_LIFECYCLE_DESC
                            enableVibration(true)
                            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
                        }
                    )
                }
                if (mgr.getNotificationChannel(CHANNEL_SENTINEL) == null) {
                    mgr.createNotificationChannel(
                        NotificationChannel(CHANNEL_SENTINEL, CHANNEL_SENTINEL_NAME, NotificationManager.IMPORTANCE_LOW).apply {
                            description = CHANNEL_SENTINEL_DESC
                            setShowBadge(false)
                        }
                    )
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
            .setContentTitle("LK_FX SMC Sentinel · Active")
            .setContentText(statusText)
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    "$statusText\nMonitoring $activePairsCount watchlist instrument(s) on closed DTF→ETF→CETF candles. Timing depends on Android battery optimization and network availability."
                )
            )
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
    ): Boolean {
        if (!hasNotificationPermission(context)) return false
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
        val targetChannel = if (statusLabel.contains("Developing", ignoreCase = true)) CHANNEL_DEVELOPING else CHANNEL_CONFIRMED

        val notification = NotificationCompat.Builder(context, targetChannel)
            .setSmallIcon(R.drawable.ic_stat_lkfx)
            .setContentTitle(title)
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(expanded))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()

        return safeNotify(context, ("sig_$symbol").hashCode(), targetChannel, notification)
    }

    fun notifyPriceAlert(
        context: Context,
        symbol: String,
        title: String,
        message: String
    ): Boolean {
        if (!hasNotificationPermission(context)) return false
        ensureChannel(context)
        val pending = buildTapIntent(context, symbol, ("alert_$symbol").hashCode())
        val notification = NotificationCompat.Builder(context, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_stat_lkfx)
            .setContentTitle(title)
            .setContentText(message)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()

        return safeNotify(context, ("alert_${symbol}_${title.hashCode()}").hashCode(), CHANNEL_ALERTS, notification)
    }

    fun notifyLifecycleEvent(
        context: Context,
        symbol: String,
        milestoneLabel: String,
        livePrice: Double,
        plan: TradePlan
    ): Boolean {
        if (!hasNotificationPermission(context)) return false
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
        val targetChannel = if (
            milestoneLabel.contains("SL", ignoreCase = true) ||
            milestoneLabel.contains("Break-Even", ignoreCase = true) ||
            milestoneLabel.contains("BE", ignoreCase = true)
        ) CHANNEL_SL_MOVEMENT else CHANNEL_LIFECYCLE

        val notification = NotificationCompat.Builder(context, targetChannel)
            .setSmallIcon(R.drawable.ic_stat_lkfx)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()

        return safeNotify(context, ("life_${symbol}_${milestoneLabel.hashCode()}").hashCode(), targetChannel, notification)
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
    ): Boolean {
        if (!hasNotificationPermission(context)) return false
        ensureChannel(context)
        val liveStr = FormatUtils.formatPrice(livePrice, symbol)
        val entryStr = FormatUtils.formatPrice(entryPrice, symbol)
        val slStr = FormatUtils.formatPrice(stopLoss, symbol)
        val tpStr = FormatUtils.formatPrice(takeProfit, symbol)
        val title = "Journal $symbol $direction · $milestoneLabel"
        val message = "Live: $liveStr | Entry: $entryStr | SL: $slStr | TP: $tpStr"
        val pending = buildTapIntent(context, symbol, ("trade_$tradeId").hashCode())
        val targetChannel = if (
            milestoneLabel.contains("SL", ignoreCase = true) ||
            milestoneLabel.contains("BE", ignoreCase = true) ||
            milestoneLabel.contains("Break-Even", ignoreCase = true)
        ) CHANNEL_SL_MOVEMENT else CHANNEL_LIFECYCLE

        val notification = NotificationCompat.Builder(context, targetChannel)
            .setSmallIcon(R.drawable.ic_stat_lkfx)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()

        return safeNotify(context, ("trade_${tradeId}_${milestoneLabel.hashCode()}").hashCode(), targetChannel, notification)
    }

    fun buildSmcSignalNotificationText(
        snapshot: SmcSignalSnapshot,
        tzId: String = TimeUtils.UTC_ID
    ): Triple<String, String, String>? {
        if (!snapshot.isApprovedSignal) return null
        val plan = snapshot.signalPlan ?: return null
        val dirText = if (plan.direction == SignalDecision.BUY) "BUY" else "SELL"
        val sym = snapshot.symbol
        val entry = FormatUtils.formatPrice(plan.entryMid, sym)
        val sl = FormatUtils.formatPrice(plan.stopLoss, sym)
        val tp1 = FormatUtils.formatPrice(plan.takeProfit1, sym)
        val tp2 = FormatUtils.formatPrice(plan.takeProfit2, sym)
        val rr2 = FormatUtils.formatRatio(plan.calculatedRrTp2)
        val createdStr = TimeUtils.formatDateTime(snapshot.generatedAtMs, tzId)

        val pdZoneText = snapshot.htfPdArrayInteraction?.pdArray?.let { pd ->
            val zone = pd.zoneClassification?.label ?: if (plan.direction == SignalDecision.BUY) "Discount" else "Premium"
            "${pd.sourceRole.shortLabel} ${pd.timeframe} ${pd.type.label} $zone"
        }
        val title = "LK_FX — $sym $dirText CONFIRMED"
        val shortBody = "Entry $entry · SL $sl · TP1 $tp1 · TP2 $tp2 · ${pdZoneText ?: "${snapshot.dtf.timeframe}→${snapshot.etf.timeframe}→${snapshot.cetf.timeframe}"}"
        val expanded = buildString {
            appendLine("Pair: $sym · Direction: $dirText")
            appendLine("Entry: $entry | SL: $sl | TP1: $tp1 | TP2: $tp2")
            appendLine("Risk-to-Reward: $rr2")
            appendLine("DTF: ${snapshot.dtf.timeframe} ${snapshot.dtf.bias.label} → ETF: ${snapshot.etf.timeframe} ${snapshot.etf.bias.label} → CETF: ${snapshot.cetf.timeframe}")
            snapshot.etfDealingRange?.let { range ->
                appendLine(
                    "ETF external dealing range: H ${FormatUtils.formatPrice(range.swingHigh, sym)} · " +
                        "L ${FormatUtils.formatPrice(range.swingLow, sym)} · EQ 50% ${FormatUtils.formatPrice(range.equilibrium, sym)}"
                )
            }
            snapshot.htfPdArrayInteraction?.let { inter ->
                val zone = inter.pdArray.zoneClassification?.label ?: if (plan.direction == SignalDecision.BUY) "Discount" else "Premium"
                appendLine(
                    "ETF PD array: ${inter.pdArray.type.label} $zone · " +
                        "${FormatUtils.formatPrice(inter.pdArray.lower, sym)}–${FormatUtils.formatPrice(inter.pdArray.upper, sym)}"
                )
                appendLine("ETF-array interaction: ${TimeUtils.formatDateTime(inter.candleTimestampMs, tzId)}")
            }
            snapshot.confirmationEventType?.let { evType ->
                appendLine(
                    "CETF confirmation: Closed-candle external ${evType.label} " +
                        "(${snapshot.decision.label}) after ETF-array interaction · " +
                        TimeUtils.formatDateTime(snapshot.confirmationEventTimestampMs ?: snapshot.generatedAtMs, tzId)
                )
            }
            appendLine("Reasoning: ${snapshot.summaryExplanation.ifBlank { "DTF/ETF aligned HTF PD-array reaction with closed-candle CETF confirmation." }.take(280)}")
            append("Detected: $createdStr")
        }
        return Triple(title, shortBody, expanded)
    }

    /**
     * Dispatches a notification ONLY for approved deterministic 3-TF SMC signals.
     */
    fun notifySmcTradeSignal(
        context: Context,
        snapshot: SmcSignalSnapshot,
        tzId: String = TimeUtils.UTC_ID
    ): Boolean {
        if (!snapshot.isApprovedSignal) return false
        if (!hasNotificationPermission(context)) return false
        val (title, shortBody, expanded) = buildSmcSignalNotificationText(snapshot, tzId) ?: return false
        ensureChannel(context)

        val pending = buildTapIntent(context, snapshot.symbol, ("smc_sig_${snapshot.eventKey}").hashCode())

        val notification = NotificationCompat.Builder(context, CHANNEL_CONFIRMED)
            .setSmallIcon(R.drawable.ic_stat_lkfx)
            .setContentTitle(title)
            .setContentText(shortBody)
            .setStyle(NotificationCompat.BigTextStyle().bigText(expanded))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()

        return safeNotify(context, ("smc_sig_${snapshot.eventKey}").hashCode(), CHANNEL_CONFIRMED, notification)
    }

    /**
     * Sends a clearly marked test notification preview so the user can confirm
     * phone delivery, sound, vibration, and Entry/SL/TP formatting.
     */
    fun notifyTestSignalPreview(
        context: Context,
        tzId: String = TimeUtils.UTC_ID
    ): Boolean {
        if (!hasNotificationPermission(context)) return false
        ensureChannel(context)
        val nowStr = TimeUtils.formatDateTime(System.currentTimeMillis(), tzId)
        val pending = buildTapIntent(context, "EURUSD", 99401)
        val title = "LK_FX [TEST] — Signal Alert Check"
        val shortBody = "Entry 1.08120 · SL 1.07850 · TP1 1.08525 · TP2 1.08930"
        val expanded = buildString {
            appendLine("This is a TEST notification preview (not a live trade signal).")
            appendLine("When a real 3-TF SMC signal confirms, you will receive:")
            appendLine("Entry: [price] | SL: [price] | TP1: [price] | TP2: [price]")
            append("Checked: $nowStr")
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_CONFIRMED)
            .setSmallIcon(R.drawable.ic_stat_lkfx)
            .setContentTitle(title)
            .setContentText(shortBody)
            .setStyle(NotificationCompat.BigTextStyle().bigText(expanded))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()

        return safeNotify(context, 99401, CHANNEL_CONFIRMED, notification)
    }

    fun notifySmcLifecycleUpdate(
        context: Context,
        snapshot: SmcSignalSnapshot,
        newStatus: SignalLifecycleStatus,
        livePrice: Double,
        tzId: String = TimeUtils.UTC_ID
    ): Boolean {
        if (!snapshot.isApprovedSignal) return false
        if (!hasNotificationPermission(context)) return false
        val plan = snapshot.signalPlan ?: return false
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
        val pending = buildTapIntent(context, sym, ("smc_life_${snapshot.id}_${newStatus.name}").hashCode())

        val targetChannel = when (newStatus) {
            SignalLifecycleStatus.SL_REACHED,
            SignalLifecycleStatus.BREAKEVEN,
            SignalLifecycleStatus.INVALIDATED -> CHANNEL_SL_MOVEMENT
            else -> CHANNEL_LIFECYCLE
        }

        val notification = NotificationCompat.Builder(context, targetChannel)
            .setSmallIcon(R.drawable.ic_stat_lkfx)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()

        return safeNotify(context, ("smc_life_${snapshot.id}_${newStatus.name}").hashCode(), targetChannel, notification)
    }

    fun notifyMonitorPaused(context: Context, reason: String): Boolean {
        if (!hasNotificationPermission(context)) return false
        ensureChannel(context)
        val pending = buildTapIntent(context, "", 99402)
        val notification = NotificationCompat.Builder(context, CHANNEL_LIFECYCLE)
            .setSmallIcon(R.drawable.ic_stat_lkfx)
            .setContentTitle("LK_FX Sentinel Paused")
            .setContentText("Background scan paused ($reason). Tap to resume monitoring.")
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()

        return safeNotify(context, 99402, CHANNEL_LIFECYCLE, notification)
    }
}
