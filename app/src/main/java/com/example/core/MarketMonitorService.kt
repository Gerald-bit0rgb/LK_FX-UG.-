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
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.data.firebase.LkFxRepository
import com.example.data.local.AppPreferences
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
 * Continuous foreground monitoring service for LK_FX powered exclusively by the
 * deterministic 3-TF SMC decision engine ([SmcDecisionEngine]).
 *
 * Responsibilities:
 * 1. Scans supported instruments for DTF + ETF alignment; adds aligned pairs to
 *    scanner-managed `autoWatchlistSymbols` and removes misaligned pairs from
 *    `autoWatchlistSymbols` ONLY (never touches user-added `manualWatchlistSymbols`).
 * 2. Evaluates effective watchlist (`manual + auto`) on closed DTF/ETF/CETF candles.
 * 3. Sends exactly one Android notification per distinct qualifying CETF CHoCH/MSS event.
 * 4. Evaluates approved signal lifecycle transitions, price alerts, and open journal trades.
 *
 * Note: Background cadence depends on Android battery optimization and network availability.
 * M1 alerts cannot be guaranteed instantaneously if OS Doze or OEM throttling pauses execution.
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
            _isRunning.value = false
            stopSelf()
            return START_NOT_STICKY
        }

        val initialNotif = SignalNotificationHelper.buildSentinelNotification(
            context = this,
            statusText = "SMC Sentinel active · Initializing scanner…",
            activePairsCount = 0
        )

        val fgStarted = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    initialNotif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIFICATION_ID, initialNotif)
            }
            true
        } catch (e: Throwable) {
            Log.e(TAG, "Unable to promote MarketMonitorService to foreground", e)
            false
        }

        if (!fgStarted) {
            _isRunning.value = false
            _lastStatus.value = "Background monitor unavailable"
            stopSelf()
            return START_NOT_STICKY
        }

        _isRunning.value = true
        startMonitoringLoop()
        return START_STICKY
    }

    override fun onTimeout(startId: Int) {
        handleForegroundTimeout("timeout")
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        handleForegroundTimeout("dataSync timeout ($fgsType)")
    }

    private fun handleForegroundTimeout(reason: String) {
        Log.w(TAG, "MarketMonitorService stopped due to OS $reason")
        monitorLoopJob?.cancel()
        _isRunning.value = false
        _lastStatus.value = "Sentinel paused (system limit)"
        SignalNotificationHelper.notifyMonitorPaused(applicationContext, reason)
        stopSelf()
    }

    private fun currentFirebaseUid(): String? =
        runCatching { Firebase.auth.currentUser?.uid?.takeIf { it.isNotBlank() } }.getOrNull()

    private fun startMonitoringLoop() {
        if (monitorLoopJob?.isActive == true) return

        monitorLoopJob = serviceScope.launch {
            val prefsStore = PreferencesStore(applicationContext)
            val marketService = com.example.LkFxApplication.marketDataService(applicationContext)
            val dedupPrefs = applicationContext.getSharedPreferences(PREF_DEDUP, Context.MODE_PRIVATE)
            val notifManager = NotificationManagerCompat.from(this@MarketMonitorService)

            while (isActive) {
                try {
                    prefsStore.migrateWatchlistSplitIfNeeded()
                    val prefs = prefsStore.preferencesFlow.first()
                    if (!prefs.notificationsEnabled || !prefs.backgroundMonitorEnabled) {
                        _lastStatus.value = "Monitoring paused via Settings"
                        updateForegroundNotification(notifManager, "Monitoring paused in Settings", 0)
                        delay(15_000L)
                        continue
                    }

                    runCatching {
                        if (wakeLock?.isHeld != true) wakeLock?.acquire(120_000L)
                    }

                    val guestAlerts = prefsStore.guestAlertsFlow.first().filter { it.status == "ACTIVE" }
                    val guestTrades = prefsStore.guestTradesFlow.first().filter { it.status == "OPEN" }

                    val activeUid = currentFirebaseUid()
                    val cloudAlerts = if (activeUid != null) {
                        runCatching {
                            LkFxRepository(applicationContext).observeAlerts().first().filter { it.status == "ACTIVE" }
                        }.getOrDefault(emptyList())
                    } else emptyList()

                    val cloudTrades = if (activeUid != null) {
                        runCatching {
                            LkFxRepository(applicationContext).observeTrades().first().filter { it.status == "OPEN" }
                        }.getOrDefault(emptyList())
                    } else emptyList()

                    val allActiveAlerts = (guestAlerts + cloudAlerts).distinctBy { it.id.ifBlank { "${it.symbol}_${it.targetValue}" } }
                    val allOpenTrades = (guestTrades + cloudTrades).distinctBy { it.id.ifBlank { "${it.symbol}_${it.entryPrice}" } }

                    // Automatic pair discovery: adds aligned pairs to autoWatchlist and removes misaligned auto pairs.
                    // Never touches user-added manualWatchlistSymbols.
                    val discoveryNow = System.currentTimeMillis()
                    val lastDiscovery = dedupPrefs.getLong(KEY_LAST_AUTO_DISCOVERY_MS, 0L)
                    if (prefs.autoSmcMonitorEnabled && discoveryNow - lastDiscovery >= AUTO_DISCOVERY_INTERVAL_MS) {
                        try {
                            val aligned = discoverAlignedPairs(marketService, prefs, discoveryNow)
                            prefsStore.updateAutoWatchlistSymbols(aligned)
                            dedupPrefs.edit().putLong(KEY_LAST_AUTO_DISCOVERY_MS, System.currentTimeMillis()).apply()
                            Log.i(TAG, "Auto-discovery updated auto watchlist: ${aligned.size} aligned pair(s)")
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (scanError: Exception) {
                            Log.w(TAG, "Automatic DTF/ETF discovery failed: ${scanError.message}", scanError)
                        }
                    }

                    val latestPrefs = prefsStore.preferencesFlow.first()
                    val watchedSymbols = latestPrefs.watchlistSymbols
                    val totalTargetSymbols = (watchedSymbols + allActiveAlerts.map { it.symbol } + allOpenTrades.map { it.symbol }).distinct()

                    if (totalTargetSymbols.isEmpty()) {
                        val status = "Idle · Waiting for DTF/ETF alignment or manual pairs"
                        _lastStatus.value = status
                        _lastTimestamp.value = System.currentTimeMillis()
                        updateForegroundNotification(notifManager, status, 0)
                        delay(20_000L)
                        continue
                    }

                    val now = System.currentTimeMillis()
                    val quotes = runCatching { marketService.fetchQuotesForSymbols(totalTargetSymbols) }.getOrDefault(emptyMap())

                    // 1. Evaluate active price alerts
                    val sessionCache = mutableMapOf<String, SessionLevelSet>()
                    for (alert in allActiveAlerts) {
                        val quote = quotes[alert.symbol] ?: continue
                        val needsSession = alert.condition.uppercase() in setOf("PDH", "PDL", "SESSION_HIGH", "SESSION_LOW")
                        val sess = if (needsSession) {
                            sessionCache.getOrPut(alert.symbol) {
                                val inst = SupportedInstruments.bySymbol(alert.symbol)
                                val h1 = marketService.fetchCandles(inst, Timeframe.H1, 100).getOrNull().orEmpty()
                                SessionEngine.computeSessionLevels(h1, nowMs = now)
                            }
                        } else null

                        val eval = TradeLifecycleEngine.evaluatePriceAlert(alert, quote, sess) ?: continue
                        if (alert.id.startsWith("local_")) {
                            prefsStore.updateGuestAlert(
                                alert.id,
                                mapOf("status" to "TRIGGERED", "lastTriggeredAtMs" to now, "triggerPrice" to eval.livePrice)
                            )
                        } else if (activeUid != null && alert.id.isNotBlank()) {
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

                    // 2. Evaluate open journal trades
                    for (trade in allOpenTrades) {
                        val quote = quotes[trade.symbol] ?: continue
                        val eval = TradeLifecycleEngine.evaluateOpenTrade(trade, quotes)
                        val milestone = eval.milestoneLabel ?: continue
                        val milestoneKey = when {
                            milestone.startsWith("TP") -> "TP"
                            milestone.startsWith("SL") -> "SL"
                            milestone.contains("BE safe") -> "BE"
                            else -> milestone
                        }
                        val dedupKey = "tr_${trade.id}_$milestoneKey"
                        val lastSent = dedupPrefs.getLong(dedupKey, 0L)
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

                    // 3. Deterministic 3-TF SMC Watchlist Evaluation
                    val userScopeId = activeUid ?: "guest"
                    val signalStore = SignalStore(applicationContext, userScopeId)
                    for (pendingSignal in signalStore.loadPendingSignalNotifications(now)) {
                        val posted = SignalNotificationHelper.notifySmcTradeSignal(
                            context = applicationContext,
                            snapshot = pendingSignal,
                            tzId = latestPrefs.timezoneId
                        )
                        signalStore.recordNotificationOutcome(
                            pendingSignal.eventKey,
                            posted,
                            if (posted) null else "Notification blocked or channel muted"
                        )
                        if (posted) signalStore.markSignalNotificationSent(pendingSignal.eventKey)
                    }

                    // 3a. Evaluate lifecycle transitions for existing approved signals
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
                                tzId = latestPrefs.timezoneId
                            )
                            if (posted) {
                                signalStore.markLifecycleNotificationSent(snap.id, nextStatus)
                                delay(120L)
                            }
                        }
                    }

                    // 3b. Scan effective watchlist pairs on closed DTF -> ETF -> CETF candles with bounded concurrency
                    var scanSummary = "SMC Auto OFF"
                    if (latestPrefs.autoSmcMonitorEnabled && watchedSymbols.isNotEmpty()) {
                        val fxClosed = SessionEngine.isFxWeekendClosed(now)
                        val cfg = latestPrefs.mtfConfig.copy(minRiskReward = latestPrefs.minRiskReward)
                        val smcCfg = latestPrefs.smcConfig
                        val checkedCounter = java.util.concurrent.atomic.AtomicInteger(0)
                        val approvedCounter = java.util.concurrent.atomic.AtomicInteger(0)

                        if (SmcDecisionEngine.isValidHierarchy(cfg)) {
                            val scanSem = Semaphore(3)
                            coroutineScope {
                                watchedSymbols.map { sym ->
                                    async {
                                        scanSem.withPermit {
                                            if (!isActive) return@withPermit
                                            try {
                                                val inst = SupportedInstruments.bySymbol(sym)
                                                if (inst.provider != ProviderType.BINANCE_PUBLIC &&
                                                    inst.provider != ProviderType.DERIV_PUBLIC &&
                                                    inst.provider != ProviderType.OANDA_PROXY
                                                ) return@withPermit

                                                val is24x7 = inst.assetClass == AssetClass.CRYPTO || inst.assetClass == AssetClass.DERIV
                                                if (fxClosed && !is24x7) return@withPermit

                                                val d = marketService.fetchCandles(inst, cfg.directionTf, 250).getOrNull() ?: return@withPermit
                                                val m = marketService.fetchCandles(inst, cfg.middleTf, 250).getOrNull() ?: return@withPermit
                                                val e = marketService.fetchCandles(inst, cfg.entryTf, 250).getOrNull() ?: return@withPermit

                                                val dClosed = d.filter { it.closed }.ifEmpty { d.dropLast(1) }
                                                val mClosed = m.filter { it.closed }.ifEmpty { m.dropLast(1) }
                                                val eClosed = e.filter { it.closed }.ifEmpty { e.dropLast(1) }
                                                val candleFp = SmcDecisionEngine.buildCandleCloseFingerprint(inst.symbol, cfg, dClosed, mClosed, eClosed)
                                                val scanKey = "$candleFp|sg:${latestPrefs.spreadGuard.cacheSignature()}"
                                                if (signalStore.getLastCandleFingerprint(inst.symbol) == scanKey) return@withPermit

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
                                                    spreadGuard = latestPrefs.spreadGuard
                                                )

                                                checkedCounter.incrementAndGet()
                                                signalStore.setLastCandleFingerprint(inst.symbol, scanKey)
                                                signalStore.saveSnapshot(snapshot)

                                                if (snapshot.isApprovedSignal && snapshot.eventKey.isNotBlank()) {
                                                    signalStore.addApprovedEventKey(snapshot.eventKey)
                                                    if (!signalStore.hasSentSignalNotification(snapshot.eventKey)) {
                                                        val posted = SignalNotificationHelper.notifySmcTradeSignal(
                                                            context = applicationContext,
                                                            snapshot = snapshot,
                                                            tzId = latestPrefs.timezoneId
                                                        )
                                                        val failReason = if (posted) null else "Notification blocked or channel muted"
                                                        signalStore.recordNotificationOutcome(snapshot.eventKey, posted, failReason)
                                                        if (posted && signalStore.markSignalNotificationSent(snapshot.eventKey)) {
                                                            approvedCounter.incrementAndGet()
                                                        }
                                                    }
                                                }
                                            } catch (ce: CancellationException) {
                                                throw ce
                                            } catch (pairErr: Exception) {
                                                Log.w(TAG, "Watchlist pair $sym scan error: ${pairErr.message}")
                                            }
                                        }
                                    }
                                }.awaitAll()
                            }
                        }

                        val checkedCount = checkedCounter.get()
                        val approvedCount = approvedCounter.get()
                        scanSummary = when {
                            checkedCount > 0 -> "SMC checked $checkedCount ($approvedCount new)"
                            else -> "SMC waiting next close"
                        }
                    }

                    val timeStr = TimeUtils.formatTimeOnly(now, latestPrefs.timezoneId)
                    val statusText = "$scanSummary · ${watchedSymbols.size} pairs, ${allActiveAlerts.size} alerts ($timeStr)"
                    _lastStatus.value = statusText
                    _lastTimestamp.value = now
                    updateForegroundNotification(notifManager, statusText, totalTargetSymbols.size)

                    delay(CYCLE_INTERVAL_MS)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    _lastStatus.value = "Market sync retry: ${e.message?.take(50)}"
                    delay(CYCLE_INTERVAL_MS)
                } finally {
                    runCatching {
                        if (wakeLock?.isHeld == true) wakeLock?.release()
                    }
                }
            }
        }
    }

    private suspend fun discoverAlignedPairs(
        marketService: MarketDataService,
        prefs: AppPreferences,
        nowMs: Long
    ): Set<String> = coroutineScope {
        val cfg = prefs.mtfConfig
        val semaphore = Semaphore(4)
        SupportedInstruments.scannerSymbols.map { inst ->
            async {
                semaphore.withPermit {
                    try {
                        val dtf = marketService.fetchCandles(inst, cfg.directionTf, 250).getOrNull()
                            ?: return@withPermit null
                        val etf = marketService.fetchCandles(inst, cfg.middleTf, 250).getOrNull()
                            ?: return@withPermit null
                        val dtfClosed = dtf.filter { it.closed }.ifEmpty { dtf.dropLast(1) }
                        val etfClosed = etf.filter { it.closed }.ifEmpty { etf.dropLast(1) }
                        if (dtfClosed.size < 40 || etfClosed.size < 40) return@withPermit null

                        val levels = SessionEngine.computeSessionLevels(dtf, nowMs = nowMs)
                        val dtfSmc = SmcEngine.analyze(inst.symbol, cfg.directionTf.code, dtfClosed, prefs.smcConfig, nowMs, levels)
                        val etfSmc = SmcEngine.analyze(inst.symbol, cfg.middleTf.code, etfClosed, prefs.smcConfig, nowMs, levels)
                        if (SmcDecisionEngine.isDtfEtfAligned(dtfSmc.bias, etfSmc.bias)) inst.symbol else null
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (pairError: Exception) {
                        Log.w(TAG, "Auto-discovery skipped ${inst.symbol}: ${pairError.message}")
                        null
                    }
                }
            }
        }.awaitAll().filterNotNull().toSet()
    }

    private fun updateForegroundNotification(
        mgr: NotificationManagerCompat,
        statusText: String,
        pairsCount: Int
    ) {
        if (!SignalNotificationHelper.hasNotificationPermission(this)) return
        val notif = SignalNotificationHelper.buildSentinelNotification(this, statusText, pairsCount)
        try {
            mgr.notify(NOTIFICATION_ID, notif)
        } catch (se: SecurityException) {
            Log.w(TAG, "Notification permission revoked during update: ${se.message}")
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to update sentinel notification: ${t.message}")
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
        private const val TAG = "MarketMonitorService"
        const val NOTIFICATION_ID = 9182
        const val ACTION_START = "com.example.core.action.START_MONITOR"
        const val ACTION_STOP = "com.example.core.action.STOP_MONITOR"
        private const val PREF_DEDUP = "lkfx_service_signal_dedup"
        private const val CYCLE_INTERVAL_MS = 25_000L
        private const val AUTO_DISCOVERY_INTERVAL_MS = 5 * 60_000L
        private const val KEY_LAST_AUTO_DISCOVERY_MS = "last_auto_discovery_scan_ms"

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
                Log.w(TAG, "Deferred starting MarketMonitorService: ${e.message}")
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, MarketMonitorService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.stopService(intent) }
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
