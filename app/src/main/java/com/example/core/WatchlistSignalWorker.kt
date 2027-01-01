package com.example.core

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.data.local.PreferencesStore
import com.example.data.local.SignalStore
import com.example.data.model.AssetClass
import com.example.data.model.ProviderType
import com.example.data.model.SessionLevelSet
import com.example.data.model.SupportedInstruments
import com.example.data.model.Timeframe
import com.example.data.network.MarketDataService
import com.example.domain.engine.SessionEngine
import com.example.domain.engine.SignalSafetyValidator
import com.example.domain.engine.SmcDecisionEngine
import com.example.domain.engine.TradeLifecycleEngine
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit

/**
 * Periodic Android WorkManager fallback task (minimum 15-minute OS interval) that runs the
 * deterministic 3-TF SMC engine across the effective watchlist (`manual + auto`) and evaluates
 * guest price alerts. Note: OS scheduling cannot guarantee instant M1 alerts.
 */
class WatchlistSignalWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val prefsStore = PreferencesStore(applicationContext)
        prefsStore.migrateWatchlistSplitIfNeeded()
        val prefs = prefsStore.preferencesFlow.first()
        val activeGuestAlerts = prefsStore.guestAlertsFlow.first().filter { it.status == "ACTIVE" && it.id.isNotBlank() }
        if (!prefs.notificationsEnabled) {
            return Result.success()
        }
        if (!SignalNotificationHelper.hasNotificationPermission(applicationContext)) {
            return Result.success()
        }

        val service = com.example.LkFxApplication.marketDataService(applicationContext)
        val cfg = prefs.mtfConfig.copy(minRiskReward = prefs.minRiskReward)
        val smcCfg = prefs.smcConfig
        val now = System.currentTimeMillis()
        val fxClosed = SessionEngine.isFxWeekendClosed(now)
        val userScopeId = runCatching { Firebase.auth.currentUser?.uid?.takeIf { it.isNotBlank() } }.getOrNull() ?: "guest"
        val signalStore = SignalStore(applicationContext, userScopeId)
        for (pendingSignal in signalStore.loadPendingSignalNotifications(now)) {
            val posted = SignalNotificationHelper.notifySmcTradeSignal(
                context = applicationContext,
                snapshot = pendingSignal,
                tzId = prefs.timezoneId
            )
            signalStore.recordNotificationOutcome(
                pendingSignal.eventKey,
                posted,
                if (posted) null else "Notification blocked or channel muted"
            )
            if (posted) signalStore.markSignalNotificationSent(pendingSignal.eventKey)
        }
        if (prefs.watchlistSymbols.isEmpty() && activeGuestAlerts.isEmpty()) return Result.success()
        val quoteSymbols = (prefs.watchlistSymbols + activeGuestAlerts.map { it.symbol } +
            signalStore.loadHistory().filter { it.isApprovedSignal }.map { it.symbol }).distinct()
        val quotes = runCatching { service.fetchQuotesForSymbols(quoteSymbols) }.getOrDefault(emptyMap())

        // 1. Evaluate lifecycle transitions on existing approved signals
        for (snap in signalStore.loadHistory()) {
            if (!snap.isApprovedSignal) continue
            val livePrice = quotes[snap.symbol]?.price ?: continue
            val nextStatus = SignalSafetyValidator.evaluateLifecycleTransition(snap, livePrice, now) ?: continue
            signalStore.updateLifecycle(snap.id, nextStatus, livePrice, now)
            if (!signalStore.hasSentLifecycleNotification(snap.id, nextStatus)) {
                val posted = SignalNotificationHelper.notifySmcLifecycleUpdate(
                    context = applicationContext,
                    snapshot = snap,
                    newStatus = nextStatus,
                    livePrice = livePrice,
                    tzId = prefs.timezoneId
                )
                if (posted) {
                    signalStore.markLifecycleNotificationSent(snap.id, nextStatus)
                    delay(120L)
                }
            }
        }

        // 2. Deterministic 3-TF SMC Watchlist Evaluation
        if (prefs.autoSmcMonitorEnabled && prefs.watchlistSymbols.isNotEmpty() && SmcDecisionEngine.isValidHierarchy(cfg)) {
            for (sym in prefs.watchlistSymbols) {
                val inst = SupportedInstruments.bySymbol(sym)
                if (inst.provider != ProviderType.BINANCE_PUBLIC &&
                    inst.provider != ProviderType.DERIV_PUBLIC &&
                    inst.provider != ProviderType.OANDA_PROXY
                ) continue

                val is24x7 = inst.assetClass == AssetClass.CRYPTO || inst.assetClass == AssetClass.DERIV
                if (fxClosed && !is24x7) continue

                val d = service.fetchCandles(inst, cfg.directionTf, 250).getOrNull() ?: continue
                val m = service.fetchCandles(inst, cfg.middleTf, 250).getOrNull() ?: continue
                val e = service.fetchCandles(inst, cfg.entryTf, 250).getOrNull() ?: continue

                val dClosed = d.filter { it.closed }.ifEmpty { d.dropLast(1) }
                val mClosed = m.filter { it.closed }.ifEmpty { m.dropLast(1) }
                val eClosed = e.filter { it.closed }.ifEmpty { e.dropLast(1) }
                val candleFp = SmcDecisionEngine.buildCandleCloseFingerprint(inst.symbol, cfg, dClosed, mClosed, eClosed)
                val scanKey = "$candleFp|sg:${prefs.spreadGuard.cacheSignature()}"
                if (signalStore.getLastCandleFingerprint(inst.symbol) == scanKey) continue

                val snapshot = SmcDecisionEngine.evaluate(
                    symbol = inst.symbol,
                    config = cfg,
                    smcConfig = smcCfg,
                    dtfCandles = d,
                    etfCandles = m,
                    cetfCandles = e,
                    quote = quotes[inst.symbol],
                    recentApprovedEventKeys = signalStore.getRecentApprovedEventKeys(),
                    nowMs = now,
                    spreadGuard = prefs.spreadGuard
                )

                signalStore.setLastCandleFingerprint(inst.symbol, scanKey)
                signalStore.saveSnapshot(snapshot)

                if (snapshot.isApprovedSignal && snapshot.eventKey.isNotBlank()) {
                    signalStore.addApprovedEventKey(snapshot.eventKey)
                    if (!signalStore.hasSentSignalNotification(snapshot.eventKey)) {
                        val posted = SignalNotificationHelper.notifySmcTradeSignal(
                            context = applicationContext,
                            snapshot = snapshot,
                            tzId = prefs.timezoneId
                        )
                        val failReason = if (posted) null else "Notification blocked or channel muted"
                        signalStore.recordNotificationOutcome(snapshot.eventKey, posted, failReason)
                        if (posted) {
                            signalStore.markSignalNotificationSent(snapshot.eventKey)
                        }
                    }
                }
                delay(150L)
            }
        }

        // 3. Evaluate active local price alerts
        val sessionCache = mutableMapOf<String, SessionLevelSet>()
        for (alert in activeGuestAlerts) {
            val quote = quotes[alert.symbol] ?: continue
            val needsSession = alert.condition.uppercase() in setOf("PDH", "PDL", "SESSION_HIGH", "SESSION_LOW")
            val sess = if (needsSession) {
                sessionCache.getOrPut(alert.symbol) {
                    val inst = SupportedInstruments.bySymbol(alert.symbol)
                    val h1 = service.fetchCandles(inst, Timeframe.H1, 100).getOrNull().orEmpty()
                    SessionEngine.computeSessionLevels(h1, nowMs = now)
                }
            } else null
            val eval = TradeLifecycleEngine.evaluatePriceAlert(alert, quote, sess) ?: continue
            prefsStore.updateGuestAlert(
                alert.id,
                mapOf("status" to "TRIGGERED", "lastTriggeredAtMs" to now, "triggerPrice" to eval.livePrice)
            )
            SignalNotificationHelper.notifyPriceAlert(
                context = applicationContext,
                symbol = alert.symbol,
                title = eval.title,
                message = eval.message
            )
            delay(120L)
        }
        return Result.success()
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "lkfx_watchlist_background_monitor"

        fun syncSchedule(
            context: Context,
            enabled: Boolean,
            hasWatchlist: Boolean,
            hasActiveAlerts: Boolean = false
        ) {
            runCatching {
                val wm = WorkManager.getInstance(context.applicationContext)
                if (!enabled || (!hasWatchlist && !hasActiveAlerts)) {
                    wm.cancelUniqueWork(UNIQUE_WORK_NAME)
                    return@runCatching
                }
                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
                val request = PeriodicWorkRequestBuilder<WatchlistSignalWorker>(15, TimeUnit.MINUTES)
                    .setConstraints(constraints)
                    .build()
                wm.enqueueUniquePeriodicWork(
                    UNIQUE_WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request
                )
            }
        }
    }
}
