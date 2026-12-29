package com.example.core

import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.data.firebase.LkFxRepository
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
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Continuous Background Foreground Service for LK_FX.
 *
 * Runs when the screen is locked or when switching between apps to guarantee:
 * 1. Live market quote streaming & evaluation across Watchlist pairs.
 * 2. Real-time Smart Money Concepts (BOS, CHOCH, FVG, Order Blocks) multi-timeframe analysis.
 * 3. Immediate instant notifications for confirmed BUY/SELL trade signals (Entry, SL, TP1, TP2).
 * 4. Real-time Price Alert triggers (Crossing Above, Crossing Below, PDH, PDL, Session Levels).
 * 5. Open Journal Trade lifecycle milestones (SL to Break-Even, TP1 Hit, TP2 Hit, Stop Loss Hit).
 *
 * Adheres strictly to Android 14+ Foreground Service policies using FOREGROUND_SERVICE_TYPE_DATA_SYNC.
 */
class MarketMonitorService : Service() {

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.IO + serviceJob)
    private var monitorLoopJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        _isRunning.value = true
        SignalNotificationHelper.ensureChannel(this)

        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
        wakeLock = powerManager?.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "LKFX:MarketMonitorWakeLock"
        )?.apply {
            setReferenceCounted(false)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        // Initialize foreground notification immediately to satisfy Android OS requirements
        val initialNotif = SignalNotificationHelper.buildSentinelNotification(
            context = this,
            statusText = "Sentinel active · Initializing market scanner…",
            activePairsCount = 0
        )

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    initialNotif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIFICATION_ID, initialNotif)
            }
        } catch (e: Exception) {
            // Fallback for edge cases
            runCatching { startForeground(NOTIFICATION_ID, initialNotif) }
        }

        startMonitoringLoop()

        return START_STICKY
    }

    private fun startMonitoringLoop() {
        if (monitorLoopJob?.isActive == true) return

        monitorLoopJob = serviceScope.launch {
            val prefsStore = PreferencesStore(applicationContext)
            val marketService = MarketDataService(applicationContext)
            val dedupPrefs = applicationContext.getSharedPreferences(PREF_DEDUP, Context.MODE_PRIVATE)
            val notifManager = NotificationManagerCompat.from(this@MarketMonitorService)

            while (isActive) {
                try {
                    // Acquire wake lock for cycle duration with safety timeout
                    wakeLock?.acquire(12_000L)

                    val prefs = prefsStore.preferencesFlow.first()
                    if (!prefs.notificationsEnabled || !prefs.backgroundMonitorEnabled) {
                        _lastStatus.value = "Monitoring paused via Settings"
                        updateForegroundNotification(notifManager, "Monitoring paused in Settings", 0)
                        delay(15_000L)
                        continue
                    }

                    val guestAlerts = prefsStore.guestAlertsFlow.first().filter { it.status == "ACTIVE" }
                    val guestTrades = prefsStore.guestTradesFlow.first().filter { it.status == "OPEN" }

                    // Also load cloud alerts and trades if logged in
                    val cloudAlerts = if (Firebase.auth.currentUser != null) {
                        runCatching {
                            LkFxRepository(applicationContext).observeAlerts().first().filter { it.status == "ACTIVE" }
                        }.getOrDefault(emptyList())
                    } else emptyList()

                    val cloudTrades = if (Firebase.auth.currentUser != null) {
                        runCatching {
                            LkFxRepository(applicationContext).observeTrades().first().filter { it.status == "OPEN" }
                        }.getOrDefault(emptyList())
                    } else emptyList()

                    val allActiveAlerts = (guestAlerts + cloudAlerts).distinctBy { it.id.ifBlank { "${it.symbol}_${it.targetValue}" } }
                    val allOpenTrades = (guestTrades + cloudTrades).distinctBy { it.id.ifBlank { "${it.symbol}_${it.entryPrice}" } }

                    val watchedSymbols = prefs.watchlistSymbols
                    val totalTargetSymbols = (watchedSymbols + allActiveAlerts.map { it.symbol } + allOpenTrades.map { it.symbol }).distinct()

                    if (totalTargetSymbols.isEmpty()) {
                        val status = "Idle · Add pairs to Watchlist or create Price Alerts"
                        _lastStatus.value = status
                        _lastTimestamp.value = System.currentTimeMillis()
                        updateForegroundNotification(notifManager, status, 0)
                        delay(20_000L)
                        continue
                    }

                    // 1. Fetch live quotes for monitored universe
                    val now = System.currentTimeMillis()
                    val quotes = runCatching { marketService.fetchAllQuotes() }.getOrDefault(emptyMap())
                    val calendarEvents = runCatching { marketService.fetchEconomicCalendar().getOrNull().orEmpty() }.getOrDefault(emptyList())

                    // 2. Evaluate active price alerts
                    val sessionCache = mutableMapOf<String, com.example.data.model.SessionLevelSet>()
                    for (alert in allActiveAlerts) {
                        val quote = quotes[alert.symbol] ?: continue
                        val needsSession = alert.condition.uppercase() in setOf("PDH", "PDL", "SESSION_HIGH", "SESSION_LOW")
                        val sess = if (needsSession) {
                            sessionCache.getOrPut(alert.symbol) {
                                val inst = SupportedInstruments.bySymbol(alert.symbol)
                                val h1 = marketService.fetchCandles(inst, com.example.data.model.Timeframe.H1, 100).getOrNull().orEmpty()
                                SessionEngine.computeSessionLevels(h1, nowMs = now)
                            }
                        } else null

                        val eval = TradeLifecycleEngine.evaluatePriceAlert(alert, quote, sess) ?: continue
                        
                        // Mark alert triggered locally or in Firestore
                        if (alert.id.startsWith("local_")) {
                            prefsStore.updateGuestAlert(
                                alert.id,
                                mapOf("status" to "TRIGGERED", "lastTriggeredAtMs" to now, "triggerPrice" to eval.livePrice)
                            )
                        } else if (Firebase.auth.currentUser != null && alert.id.isNotBlank()) {
                            runCatching {
                                LkFxRepository(applicationContext).updateAlert(
                                    alert.id,
                                    mapOf("status" to "TRIGGERED", "lastTriggeredAtMs" to now, "triggerPrice" to eval.livePrice)
                                )
                            }
                        }

                        SignalNotificationHelper.notifyPriceAlert(
                            context = applicationContext,
                            symbol = alert.symbol,
                            title = eval.title,
                            message = eval.message
                        )
                        delay(120L)
                    }

                    // 3. Evaluate open journal trades (TP hit, SL hit, +1R milestone)
                    for (trade in allOpenTrades) {
                        val quote = quotes[trade.symbol] ?: continue
                        val eval = TradeLifecycleEngine.evaluateOpenTrade(trade, quotes)
                        val milestone = eval.milestoneLabel
                        if (milestone != null) {
                            val milestoneKey = when {
                                milestone.startsWith("TP") -> "TP"
                                milestone.startsWith("SL") -> "SL"
                                milestone.contains("BE safe") -> "BE"
                                else -> milestone
                            }
                            val dedupKey = "tr_${trade.id}_$milestoneKey"
                            val lastSent = dedupPrefs.getLong(dedupKey, 0L)
                            // Notify once per milestone or at most once every 6 hours
                            if (now - lastSent > 6 * 3600_000L) {
                                val livePrice = eval.livePrice ?: quote.price ?: continue
                                dedupPrefs.edit().putLong(dedupKey, now).apply()
                                SignalNotificationHelper.notifyOpenTradeMilestone(
                                    context = applicationContext,
                                    tradeId = trade.id,
                                    symbol = trade.symbol,
                                    direction = trade.direction,
                                    milestoneLabel = milestone,
                                    livePrice = livePrice,
                                    entryPrice = trade.entryPrice,
                                    stopLoss = trade.stopLoss,
                                    takeProfit = trade.takeProfit
                                )
                                delay(120L)
                            }
                        }
                    }

                    // 4. Multi-Timeframe SMC / ICT Analysis across Watchlist
                    val fxClosed = SessionEngine.isFxWeekendClosed(now)
                    val cfg = prefs.mtfConfig.copy(minRiskReward = prefs.minRiskReward)
                    val smcCfg = prefs.smcConfig

                    val semaphore = Semaphore(2)
                    val confirmedPlans = if (watchedSymbols.isNotEmpty()) {
                        coroutineScope {
                            watchedSymbols.map { sym ->
                                async {
                                    semaphore.withPermit {
                                        val inst = SupportedInstruments.bySymbol(sym)
                                        if (inst.provider != ProviderType.BINANCE_PUBLIC &&
                                            inst.provider != ProviderType.DERIV_PUBLIC &&
                                            inst.provider != ProviderType.OANDA_PROXY
                                        ) return@withPermit null

                                        val is24x7 = inst.assetClass == AssetClass.CRYPTO || inst.assetClass == AssetClass.DERIV
                                        if (fxClosed && !is24x7) return@withPermit null

                                        val d = marketService.fetchCandles(inst, cfg.directionTf, 250).getOrNull() ?: return@withPermit null
                                        val m = marketService.fetchCandles(inst, cfg.middleTf, 250).getOrNull() ?: return@withPermit null
                                        val e = marketService.fetchCandles(inst, cfg.entryTf, 250).getOrNull() ?: return@withPermit null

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

                    for ((sym, plan) in confirmedPlans) {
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

                    val timeStr = TimeUtils.formatTimeOnly(now, prefs.timezoneId)
                    val statusText = "Active · Watching ${watchedSymbols.size} pairs & ${allActiveAlerts.size} alerts (Checked $timeStr)"
                    _lastStatus.value = statusText
                    _lastTimestamp.value = now
                    updateForegroundNotification(notifManager, statusText, totalTargetSymbols.size)

                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    _lastStatus.value = "Market sync retry: ${e.message?.take(50)}"
                } finally {
                    runCatching {
                        if (wakeLock?.isHeld == true) wakeLock?.release()
                    }
                }

                // Poll every 25 seconds for fast response on lockscreen
                delay(CYCLE_INTERVAL_MS)
            }
        }
    }

    private fun isImminentNews(warning: String): Boolean {
        if (warning.contains("released", ignoreCase = true)) return true
        val match = Regex("news in (\\d+)m").find(warning) ?: return false
        val minutes = match.groupValues.getOrNull(1)?.toIntOrNull() ?: return false
        return minutes <= 30
    }

    private fun updateForegroundNotification(
        mgr: NotificationManagerCompat,
        statusText: String,
        pairsCount: Int
    ) {
        if (!SignalNotificationHelper.hasNotificationPermission(this)) return
        val notif = SignalNotificationHelper.buildSentinelNotification(this, statusText, pairsCount)
        runCatching {
            mgr.notify(NOTIFICATION_ID, notif)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        _isRunning.value = false
        _lastStatus.value = "Sentinel stopped"
        serviceJob.cancel()
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
    }

    companion object {
        const val NOTIFICATION_ID = 9182
        const val ACTION_START = "com.example.core.action.START_MONITOR"
        const val ACTION_STOP = "com.example.core.action.STOP_MONITOR"
        private const val PREF_DEDUP = "lkfx_service_signal_dedup"
        private const val CYCLE_INTERVAL_MS = 25_000L

        private val _isRunning = MutableStateFlow(false)
        val isRunning = _isRunning.asStateFlow()

        private val _lastStatus = MutableStateFlow("Ready")
        val lastStatus = _lastStatus.asStateFlow()

        private val _lastTimestamp = MutableStateFlow(0L)
        val lastTimestamp = _lastTimestamp.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, MarketMonitorService::class.java).apply {
                action = ACTION_START
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                // In some background restrictions, startService is attempted
                runCatching { context.startService(intent) }
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, MarketMonitorService::class.java).apply {
                action = ACTION_STOP
            }
            context.stopService(intent)
            _isRunning.value = false
        }

        fun isBatteryOptimizationIgnored(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                powerManager?.isIgnoringBatteryOptimizations(context.packageName) ?: false
            } else {
                true
            }
        }

        @SuppressLint("BatteryLife")
        fun requestIgnoreBatteryOptimizations(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:${context.packageName}")
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                runCatching { context.startActivity(intent) }
            }
        }
    }
}
