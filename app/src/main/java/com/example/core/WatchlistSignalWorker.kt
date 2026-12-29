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
import com.example.data.model.AssetClass
import com.example.data.model.ProviderType
import com.example.data.model.SetupStatus
import com.example.data.model.SupportedInstruments
import com.example.data.network.MarketDataService
import com.example.domain.engine.MtfEngine
import com.example.domain.engine.SessionEngine
import com.example.domain.engine.SmcEngine
import com.example.domain.engine.TradeLifecycleEngine
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.TimeUnit

/**
 * Periodic Android WorkManager task that monitors the user's Signal Watchlist in the background
 * (every 15 minutes with network connectivity) and fires BUY/SELL + Entry/SL/TP1/TP2 notifications
 * strictly for CONFIRMED setups that pass weekend, spread, news, and R:R safety guards.
 */
class WatchlistSignalWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val prefsStore = PreferencesStore(applicationContext)
        val prefs = prefsStore.preferencesFlow.first()
        val activeGuestAlerts = prefsStore.guestAlertsFlow.first().filter { it.status == "ACTIVE" && it.id.isNotBlank() }
        if (!prefs.notificationsEnabled || (prefs.watchlistSymbols.isEmpty() && activeGuestAlerts.isEmpty())) {
            return Result.success()
        }
        if (!SignalNotificationHelper.hasNotificationPermission(applicationContext)) {
            return Result.success()
        }

        val service = MarketDataService(applicationContext)
        val cfg = prefs.mtfConfig.copy(minRiskReward = prefs.minRiskReward)
        val smcCfg = prefs.smcConfig
        val dedupPrefs = applicationContext.getSharedPreferences(PREF_DEDUP, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val fxClosed = SessionEngine.isFxWeekendClosed(now)
        val quotes = runCatching { service.fetchAllQuotes() }.getOrDefault(emptyMap())
        val calendarEvents = runCatching { service.fetchEconomicCalendar().getOrNull().orEmpty() }
            .getOrDefault(emptyList())

        val semaphore = Semaphore(3)
        val plansToNotify = if (prefs.watchlistSymbols.isNotEmpty()) {
            coroutineScope {
                prefs.watchlistSymbols.map { sym ->
                    async {
                        semaphore.withPermit {
                            val inst = SupportedInstruments.bySymbol(sym)
                            if (inst.provider != ProviderType.BINANCE_PUBLIC &&
                                inst.provider != ProviderType.DERIV_PUBLIC &&
                                inst.provider != ProviderType.OANDA_PROXY
                            ) return@withPermit null

                            // Keep 24/7 crypto & Deriv synthetics active, skip closed FX/metals/indices weekends
                            val is24x7 = inst.assetClass == AssetClass.CRYPTO || inst.assetClass == AssetClass.DERIV
                            if (fxClosed && !is24x7) return@withPermit null

                            val d = service.fetchCandles(inst, cfg.directionTf, 250).getOrNull() ?: return@withPermit null
                            val m = service.fetchCandles(inst, cfg.middleTf, 250).getOrNull() ?: return@withPermit null
                            val e = service.fetchCandles(inst, cfg.entryTf, 250).getOrNull() ?: return@withPermit null

                            val dtfLevels = SessionEngine.computeSessionLevels(d, nowMs = now)
                            val mtfLevels = SessionEngine.computeSessionLevels(m, nowMs = now)
                            val sessionLevels = mtfLevels.copy(
                                previousDayHigh = mtfLevels.previousDayHigh ?: dtfLevels.previousDayHigh,
                                previousDayLow = mtfLevels.previousDayLow ?: dtfLevels.previousDayLow,
                                previousWeekHigh = mtfLevels.previousWeekHigh ?: dtfLevels.previousWeekHigh,
                                previousWeekLow = mtfLevels.previousWeekLow ?: dtfLevels.previousWeekLow
                            )

                            val res = MtfEngine.analyze(
                                symbol = inst.symbol,
                                config = cfg,
                                dtf = SmcEngine.analyze(inst.symbol, cfg.directionTf.code, d, smcCfg, now, sessionLevels),
                                mtf = SmcEngine.analyze(inst.symbol, cfg.middleTf.code, m, smcCfg, now, sessionLevels),
                                etf = SmcEngine.analyze(inst.symbol, cfg.entryTf.code, e, smcCfg, now, sessionLevels),
                                quote = quotes[inst.symbol]
                            )

                            val plan = res.tradePlan ?: return@withPermit null
                            if (res.status != SetupStatus.CONFIRMED) return@withPermit null
                            if (plan.riskReward < cfg.minRiskReward) return@withPermit null
                            if (plan.spreadWarning?.contains("Wide live spread", ignoreCase = true) == true) return@withPermit null
                            val newsWarning = TradeLifecycleEngine.findUpcomingNewsWarning(inst.symbol, calendarEvents, now)
                            if (newsWarning != null && isImminentNews(newsWarning)) return@withPermit null

                            sym to plan
                        }
                    }
                }.awaitAll().filterNotNull()
            }
        } else emptyList()

        for ((sym, plan) in plansToNotify) {
            val fingerprint = "${plan.direction.name}_${FormatUtils.formatPrice(plan.entryMid, sym)}_${FormatUtils.formatPrice(plan.stopLoss, sym)}_${FormatUtils.formatPrice(plan.takeProfit1, sym)}"
            val lastFp = dedupPrefs.getString("fp_$sym", null)
            val lastAt = dedupPrefs.getLong("ts_$sym", 0L)
            if (lastFp == fingerprint || (now - lastAt) < 30 * 60_000L) {
                continue
            }
            dedupPrefs.edit()
                .putString("fp_$sym", fingerprint)
                .putLong("ts_$sym", now)
                .apply()

            SignalNotificationHelper.notifyTradeSignal(
                context = applicationContext,
                symbol = sym,
                statusLabel = "Confirmed ${plan.direction.label} Signal",
                plan = plan
            )
            delay(150L)
        }

        // Evaluate active local price alerts in background as well
        val sessionCache = mutableMapOf<String, com.example.data.model.SessionLevelSet>()
        for (alert in activeGuestAlerts) {
            val quote = quotes[alert.symbol] ?: continue
            val needsSession = alert.condition.uppercase() in setOf("PDH", "PDL", "SESSION_HIGH", "SESSION_LOW")
            val sess = if (needsSession) {
                sessionCache.getOrPut(alert.symbol) {
                    val inst = SupportedInstruments.bySymbol(alert.symbol)
                    val h1 = service.fetchCandles(inst, com.example.data.model.Timeframe.H1, 100).getOrNull().orEmpty()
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

    private fun isImminentNews(warning: String): Boolean {
        if (warning.contains("released", ignoreCase = true)) return true
        val match = Regex("news in (\\d+)m").find(warning) ?: return false
        val minutes = match.groupValues.getOrNull(1)?.toIntOrNull() ?: return false
        return minutes <= 30
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "lkfx_watchlist_background_monitor"
        private const val PREF_DEDUP = "lkfx_worker_signal_dedup"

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
