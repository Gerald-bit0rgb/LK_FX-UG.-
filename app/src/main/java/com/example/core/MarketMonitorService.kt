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
import com.example.data.ai.AiCircuitBreaker
import com.example.data.ai.GeminiSmcEngine
import com.example.data.ai.GeminiDirectClient
import com.example.data.ai.GeminiJobRole
import com.example.data.ai.GeminiKeyStore
import com.example.data.ai.OpenAiKeyStore
import com.example.data.ai.WatchlistProviderRecycling
import com.example.data.firebase.LkFxRepository
import com.example.data.local.AiSignalStore
import com.example.data.local.PreferencesStore
import com.example.data.model.AssetClass
import com.example.data.model.ProviderType
import com.example.data.model.SupportedInstruments
import com.example.data.network.MarketDataService
import com.example.domain.engine.AiSafetyValidator
import com.example.domain.engine.AlgorithmicSmcEngine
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Continuous Background Foreground Service for LK_FX.
 *
 * Runs when the screen is locked, switching between screens, or switching between apps to maintain:
 * 1. Live market quote polling & evaluation across ALL Watchlist pairs.
 * 2. Gemini 3-TF (DTF -> ETF -> CETF) closed-candle AI Watchlist Scanner (deduplicated & paced).
 * 3. Instant notifications for approved BUY/SELL AI trade signals (Entry, SL, TP1, TP2, R:R, reason, time).
 * 4. Real-time Price Alert triggers (Crossing Above, Crossing Below, PDH, PDL, Session Levels).
 * 5. Approved AI signal & open Journal Trade lifecycle milestones.
 *
 * Scope note: Survives screen lock, navigation, and app switching while the Android process remains alive.
 * Surviving an OS force-stop / explicit kill requires a dedicated cloud backend worker + FCM push notifications.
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
        if (intent == null || intent.action == ACTION_STOP) {
            _isRunning.value = false
            stopSelf()
            return START_NOT_STICKY
        }

        // Initialize foreground notification immediately to satisfy Android OS requirements
        val initialNotif = SignalNotificationHelper.buildSentinelNotification(
            context = this,
            statusText = "Sentinel active · Initializing market scanner…",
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

        // START_NOT_STICKY prevents Android 12-16+ from crashing with
        // ForegroundServiceStartNotAllowedException on silent background restarts.
        return START_NOT_STICKY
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
        stopSelf()
    }

    private fun currentFirebaseUid(): String? =
        runCatching { Firebase.auth.currentUser?.uid?.takeIf { it.isNotBlank() } }.getOrNull()

    private fun startMonitoringLoop() {
        if (monitorLoopJob?.isActive == true) return

        monitorLoopJob = serviceScope.launch {
            val prefsStore = PreferencesStore(applicationContext)
            val marketService = MarketDataService(applicationContext)
            val geminiSmcEngine = GeminiSmcEngine()
            val dedupPrefs = applicationContext.getSharedPreferences(PREF_DEDUP, Context.MODE_PRIVATE)
            val notifManager = NotificationManagerCompat.from(this@MarketMonitorService)

            while (isActive) {
                try {
                    val prefs = prefsStore.preferencesFlow.first()
                    if (!prefs.notificationsEnabled || !prefs.backgroundMonitorEnabled) {
                        _lastStatus.value = "Monitoring paused via Settings"
                        updateForegroundNotification(notifManager, "Monitoring paused in Settings", 0)
                        delay(15_000L)
                        continue
                    }

                    // Keep the CPU awake during an active monitoring pass and its polling interval.
                    // The bounded timeout is a safety net if a network/AI call hangs; finally releases it sooner.
                    runCatching {
                        if (wakeLock?.isHeld != true) wakeLock?.acquire(120_000L)
                    }

                    val guestAlerts = prefsStore.guestAlertsFlow.first().filter { it.status == "ACTIVE" }
                    val guestTrades = prefsStore.guestTradesFlow.first().filter { it.status == "OPEN" }

                    // Also load cloud alerts and trades if logged in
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

                    // Automatic pair discovery: DTF/ETF alignment only adds candidates.
                    // CETF remains the AI entry-confirmation stage, not an auto-add gate.
                    val discoveryNow = System.currentTimeMillis()
                    val lastDiscovery = dedupPrefs.getLong(KEY_LAST_AUTO_DISCOVERY_MS, 0L)
                    if (discoveryNow - lastDiscovery >= AUTO_DISCOVERY_INTERVAL_MS) {
                        try {
                            val aligned = discoverAlignedPairs(marketService, prefs, discoveryNow)
                            if (aligned.isNotEmpty()) {
                                val mergedWatchlist = prefsStore.preferencesFlow.first().watchlistSymbols + aligned
                                prefsStore.updateWatchlistSymbols(mergedWatchlist)
                                Log.i(TAG, "Auto-discovery added ${(mergedWatchlist - prefs.watchlistSymbols).size} aligned pair(s)")
                            } else {
                                Log.i(TAG, "Auto-discovery completed: no new DTF/ETF-aligned pairs")
                            }
                            dedupPrefs.edit().putLong(KEY_LAST_AUTO_DISCOVERY_MS, System.currentTimeMillis()).apply()
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (scanError: Exception) {
                            Log.w(TAG, "Automatic DTF/ETF discovery failed: ${scanError.message}", scanError)
                        }
                    }

                    // Re-read persisted preferences so newly discovered pairs enter the AI scan in this cycle.
                    val watchedSymbols = prefsStore.preferencesFlow.first().watchlistSymbols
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
                    val quotes = runCatching { marketService.fetchQuotesForSymbols(totalTargetSymbols) }.getOrDefault(emptyMap())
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

                    // 4. Primary Gemini 3-TF AI SMC Monitoring (Strictly candle-close deduplicated)
                    val userScopeId = activeUid ?: "guest"
                    val aiStore = AiSignalStore(applicationContext, userScopeId)

                    // 4a. Evaluate lifecycle transitions for existing approved AI signals against live quotes
                    for (snap in aiStore.loadHistory()) {
                        if (!snap.isApprovedAiSignal) continue
                        val livePrice = quotes[snap.symbol]?.price ?: continue
                        val nextStatus = AiSafetyValidator.evaluateLifecycleTransition(snap, livePrice, now) ?: continue
                        aiStore.updateLifecycle(snap.id, nextStatus, livePrice, now)
                        if (aiStore.markLifecycleNotificationSent(snap.id, nextStatus)) {
                            SignalNotificationHelper.notifyAiLifecycleUpdate(
                                context = applicationContext,
                                snapshot = snap,
                                newStatus = nextStatus,
                                livePrice = livePrice,
                                tzId = prefs.timezoneId
                            )
                            delay(120L)
                        }
                    }

                    // 4b. Run Gemini 3-TF Watchlist Scanner sequentially with cooldown & error isolation
                    var aiStatusSummary = "AI Auto OFF"
                    if (prefs.autoAiMonitorEnabled && watchedSymbols.isNotEmpty()) {
                        if (getAppCheckStatus().mode == AppCheckMode.UNINITIALIZED) {
                            configureAppCheck(applicationContext, null)
                        }
                        val activeCooldown = AiCircuitBreaker.activeCooldown(now)
                        val backupKeyStore = GeminiKeyStore(applicationContext)
                        val openAiKeyStore = OpenAiKeyStore(applicationContext)
                        val directGeminiClient = GeminiDirectClient()
                        val backupRoles = listOf(GeminiJobRole.CHART_ANALYSIS, GeminiJobRole.CHART_DRAWINGS)
                        val hasBackupKey = backupRoles.any { backupKeyStore.hasKey(it) } || openAiKeyStore.load() != null
                        if (activeCooldown != null && !hasBackupKey) {
                            val remSec = ((activeCooldown.untilMs - now) / 1000L).coerceAtLeast(1L)
                            aiStatusSummary = if (activeCooldown.isAppCheckError) {
                                "AI paused · App Check (${remSec}s)"
                            } else {
                                "AI paused · Rate limit (${remSec}s)"
                            }
                        } else {
                            val fxClosed = SessionEngine.isFxWeekendClosed(now)
                            val cfg = prefs.mtfConfig.copy(minRiskReward = prefs.minRiskReward)
                            val smcCfg = prefs.smcConfig
                            var analyzedCount = 0
                            var approvedCount = 0
                            var errorCount = 0
                            var trippedCooldown = false

                            for (sym in watchedSymbols) {
                                if (!isActive) break
                                try {
                                    val inst = SupportedInstruments.bySymbol(sym)
                                    if (inst.provider != ProviderType.BINANCE_PUBLIC &&
                                        inst.provider != ProviderType.DERIV_PUBLIC &&
                                        inst.provider != ProviderType.OANDA_PROXY
                                    ) continue

                                    val is24x7 = inst.assetClass == AssetClass.CRYPTO || inst.assetClass == AssetClass.DERIV
                                    if (fxClosed && !is24x7) continue

                                    val d = marketService.fetchCandles(inst, cfg.directionTf, 160).getOrNull() ?: continue
                                    val m = marketService.fetchCandles(inst, cfg.middleTf, 160).getOrNull() ?: continue
                                    val e = marketService.fetchCandles(inst, cfg.entryTf, 160).getOrNull() ?: continue

                                    val dClosed = d.filter { it.closed }.ifEmpty { d.dropLast(1) }
                                    val mClosed = m.filter { it.closed }.ifEmpty { m.dropLast(1) }
                                    val eClosed = e.filter { it.closed }.ifEmpty { e.dropLast(1) }
                                    val candleFp = GeminiSmcEngine.buildCandleCloseFingerprint(inst.symbol, cfg, dClosed, mClosed, eClosed)
                                    if (aiStore.getLastCandleFingerprint(inst.symbol) == candleFp) continue

                                    val newsWarning = TradeLifecycleEngine.findUpcomingNewsWarning(inst.symbol, calendarEvents, now)
                                    if (newsWarning != null && isImminentNews(newsWarning)) continue

                                    // Legacy SmcEngine/MtfEngine is diagnostic comparison ONLY
                                    val dtfLevels = SessionEngine.computeSessionLevels(d, nowMs = now)
                                    val mtfLevels = SessionEngine.computeSessionLevels(m, nowMs = now)
                                    val sessionLevels = mtfLevels.copy(
                                        previousDayHigh = mtfLevels.previousDayHigh ?: dtfLevels.previousDayHigh,
                                        previousDayLow = mtfLevels.previousDayLow ?: dtfLevels.previousDayLow,
                                        previousWeekHigh = mtfLevels.previousWeekHigh ?: dtfLevels.previousWeekHigh,
                                        previousWeekLow = mtfLevels.previousWeekLow ?: dtfLevels.previousWeekLow
                                    )
                                    val legacyDiag = runCatching {
                                        MtfEngine.analyze(
                                            symbol = inst.symbol,
                                            config = cfg,
                                            dtf = SmcEngine.analyze(inst.symbol, cfg.directionTf.code, d, smcCfg, now, sessionLevels),
                                            mtf = SmcEngine.analyze(inst.symbol, cfg.middleTf.code, m, smcCfg, now, sessionLevels),
                                            etf = SmcEngine.analyze(inst.symbol, cfg.entryTf.code, e, smcCfg, now, sessionLevels),
                                            quote = quotes[inst.symbol]
                                        )
                                    }.getOrNull()

                                    var snapshot = if (WatchlistProviderRecycling.manager.canAttempt("firebase_gemini", now)) {
                                        val primaryRes = geminiSmcEngine.analyzeThreeTimeframes(
                                            symbol = inst.symbol,
                                            config = cfg,
                                            dtfCandles = d,
                                            etfCandles = m,
                                            cetfCandles = e,
                                            quote = quotes[inst.symbol],
                                            calendarEvents = calendarEvents,
                                            recentApprovedFingerprints = aiStore.getRecentApprovedFingerprints(),
                                            deterministicComparison = legacyDiag,
                                            nowMs = now
                                        )
                                        primaryRes.onFailure { WatchlistProviderRecycling.recordFailure("firebase_gemini", it) }
                                        val candidate = primaryRes.getOrNull()
                                        if (candidate != null && WatchlistProviderRecycling.isUsable(candidate)) {
                                            WatchlistProviderRecycling.manager.recordSuccess("firebase_gemini")
                                            candidate
                                        } else {
                                            if (candidate != null) WatchlistProviderRecycling.recordFailure(
                                                "firebase_gemini",
                                                IllegalStateException("Firebase Gemini candidate failed final SMC safety validation.")
                                            )
                                            null
                                        }
                                    } else null
                                    // User-configured Key #1 and Key #2 are sequential backups
                                    // for this same Gemini SMC scanner, never separate job roles.
                                    for ((backupIndex, role) in backupRoles.withIndex()) {
                                        if (snapshot != null) break
                                        val providerId = "gemini_api_${backupIndex + 1}"
                                        if (!WatchlistProviderRecycling.manager.canAttempt(providerId, now)) continue
                                        val backup = backupKeyStore.load(role) ?: continue
                                        val backupRes = directGeminiClient.analyzeWatchlistSignal(
                                            apiKey = backup.apiKey,
                                            modelId = backup.modelId,
                                            symbol = inst.symbol,
                                            config = cfg,
                                            dtfCandles = d,
                                            etfCandles = m,
                                            cetfCandles = e,
                                            quote = quotes[inst.symbol],
                                            calendarEvents = calendarEvents,
                                            recentApprovedFingerprints = aiStore.getRecentApprovedFingerprints(),
                                            deterministicComparison = legacyDiag,
                                            nowMs = now
                                        )
                                        val backupAnalysis = backupRes.getOrNull()
                                        if (backupAnalysis == null) {
                                            backupRes.exceptionOrNull()?.let { WatchlistProviderRecycling.recordFailure(providerId, it) }
                                            continue
                                        }
                                        val drawings = directGeminiClient.generateChartDrawings(
                                            apiKey = backup.apiKey,
                                            modelId = backup.modelId,
                                            analysisSnapshot = backupAnalysis,
                                            dtfCandles = d,
                                            etfCandles = m,
                                            cetfCandles = e
                                        ).getOrNull()
                                        val candidate = if (drawings != null) {
                                            GeminiDirectClient.mergeAndValidateDrawingsIntoSnapshot(
                                                original = backupAnalysis,
                                                drawings = drawings,
                                                config = cfg,
                                                dtfCandles = d,
                                                etfCandles = m,
                                                cetfCandles = e,
                                                quote = quotes[inst.symbol],
                                                recentApprovedFingerprints = aiStore.getRecentApprovedFingerprints(),
                                                nowMs = now
                                            ).copy(providerLabel = "AI Watchlist · Gemini Backup #${backupIndex + 1}")
                                        } else {
                                            backupAnalysis.copy(
                                                providerLabel = "AI Watchlist · Gemini Backup #${backupIndex + 1}",
                                                drawingsGeneratedByKey2 = false
                                            )
                                        }
                                        if (!WatchlistProviderRecycling.isUsable(candidate)) {
                                            WatchlistProviderRecycling.recordFailure(
                                                providerId,
                                                IllegalStateException("Gemini backup candidate failed final SMC safety validation.")
                                            )
                                            continue
                                        }
                                        snapshot = candidate
                                        WatchlistProviderRecycling.manager.recordSuccess(providerId)
                                    }

                                    // Final provider in the ordered failover chain: OpenAI Backup #3.
                                    if (snapshot == null) {
                                        val openAi = openAiKeyStore.load()
                                        if (openAi != null && WatchlistProviderRecycling.manager.canAttempt("openai_watchlist", now)) {
                                            val openAiRes = directGeminiClient.analyzeWatchlistSignalWithOpenAi(
                                                apiKey = openAi.apiKey,
                                                modelId = openAi.modelId,
                                                symbol = inst.symbol,
                                                config = cfg,
                                                dtfCandles = d,
                                                etfCandles = m,
                                                cetfCandles = e,
                                                quote = quotes[inst.symbol],
                                                calendarEvents = calendarEvents,
                                                recentApprovedFingerprints = aiStore.getRecentApprovedFingerprints(),
                                                deterministicComparison = legacyDiag,
                                                nowMs = now
                                            )
                                            openAiRes.onSuccess { WatchlistProviderRecycling.manager.recordSuccess("openai_watchlist") }
                                                .onFailure { WatchlistProviderRecycling.recordFailure("openai_watchlist", it) }
                                            snapshot = openAiRes.getOrNull()
                                        }
                                    }

                                    if (snapshot != null) {
                                        analyzedCount++
                                        aiStore.setLastCandleFingerprint(inst.symbol, candleFp)
                                        aiStore.saveSnapshot(snapshot)
                                        val plan = snapshot.signalPlan
                                        if (snapshot.isApprovedAiSignal && plan != null) {
                                            val sigFp = AiSafetyValidator.buildSignalFingerprint(
                                                inst.symbol, plan.direction, plan.entryMid, plan.stopLoss, plan.takeProfit1
                                            )
                                            aiStore.addApprovedFingerprint(sigFp)
                                            if (aiStore.markSignalNotificationSent(sigFp)) {
                                                approvedCount++
                                                SignalNotificationHelper.notifyAiTradeSignal(
                                                    context = applicationContext,
                                                    snapshot = snapshot,
                                                    tzId = prefs.timezoneId
                                                )
                                            }
                                        }
                                    } else {
                                        errorCount++
                                        if (AiCircuitBreaker.activeCooldown() != null && !hasBackupKey) {
                                            trippedCooldown = true
                                        }
                                    }
                                    if (trippedCooldown) break
                                    // Gentle pacing between watchlist pairs to protect App Check & Gemini quota
                                    delay(450L)
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (pairErr: Exception) {
                                    // Independent per-pair isolation: never stop scanning other watchlist pairs
                                    errorCount++
                                    Log.w(TAG, "Watchlist pair $sym scan error: ${pairErr.message}")
                                }
                            }

                            aiStatusSummary = when {
                                trippedCooldown -> "AI paused (cooldown active)"
                                errorCount > 0 && analyzedCount == 0 -> "AI unavailable ($errorCount err)"
                                analyzedCount > 0 -> "AI checked $analyzedCount ($approvedCount new)"
                                else -> "AI waiting next candle close"
                            }
                        }
                    }

                    val timeStr = TimeUtils.formatTimeOnly(now, prefs.timezoneId)
                    val statusText = "$aiStatusSummary · ${watchedSymbols.size} pairs, ${allActiveAlerts.size} alerts ($timeStr)"
                    _lastStatus.value = statusText
                    _lastTimestamp.value = now
                    updateForegroundNotification(notifManager, statusText, totalTargetSymbols.size)

                    // Keep the bounded wake lock through the normal 25-second polling wait.
                    delay(CYCLE_INTERVAL_MS)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    _lastStatus.value = "Market sync retry: ${e.message?.take(50)}"
                    // Back off after unexpected cycle errors instead of entering a tight retry loop.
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
        prefs: com.example.data.local.AppPreferences,
        nowMs: Long
    ): Set<String> = coroutineScope {
        val cfg = prefs.mtfConfig
        val semaphore = Semaphore(4)
        SupportedInstruments.scannerSymbols.map { inst ->
            async {
                semaphore.withPermit {
                    try {
                        val dtf = marketService.fetchCandles(inst, cfg.directionTf, 160).getOrNull()
                            ?: return@withPermit null
                        val etf = marketService.fetchCandles(inst, cfg.middleTf, 160).getOrNull()
                            ?: return@withPermit null
                        val dtfClosed = dtf.filter { it.closed }.ifEmpty { dtf.dropLast(1) }
                        val etfClosed = etf.filter { it.closed }.ifEmpty { etf.dropLast(1) }
                        if (dtfClosed.size < 40 || etfClosed.size < 40) return@withPermit null

                        val levels = SessionEngine.computeSessionLevels(dtf, nowMs = nowMs)
                        val dtfSmc = SmcEngine.analyze(
                            inst.symbol, cfg.directionTf.code, dtfClosed, prefs.smcConfig, nowMs, levels
                        )
                        val etfSmc = SmcEngine.analyze(
                            inst.symbol, cfg.middleTf.code, etfClosed, prefs.smcConfig, nowMs, levels
                        )
                        if (AlgorithmicSmcEngine.isDtfEtfAligned(dtfSmc.bias, etfSmc.bias)) inst.symbol else null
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
