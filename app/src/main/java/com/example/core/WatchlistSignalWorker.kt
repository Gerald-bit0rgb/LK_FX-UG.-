package com.example.core

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.data.ai.AiCircuitBreaker
import com.example.data.ai.GeminiSmcEngine
import com.example.data.ai.GeminiDirectClient
import com.example.data.ai.GeminiJobRole
import com.example.data.ai.GeminiKeyStore
import com.example.data.ai.OpenAiKeyStore
import com.example.data.ai.WatchlistProviderRecycling
import com.example.data.local.AiSignalStore
import com.example.data.local.PreferencesStore
import com.example.data.model.AssetClass
import com.example.data.model.ProviderType
import com.example.data.model.SupportedInstruments
import com.example.data.network.MarketDataService
import com.example.domain.engine.AiSafetyValidator
import com.example.domain.engine.MtfEngine
import com.example.domain.engine.SessionEngine
import com.example.domain.engine.SmcEngine
import com.example.domain.engine.TradeLifecycleEngine
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit

/**
 * Periodic Android WorkManager task that runs the Keyless Gemini Watchlist Scanner in the background
 * (every 15 minutes with network connectivity) and evaluates guest price alerts.
 * Watchlist BUY/SELL + Entry/SL/TP1/TP2 phone notifications are emitted exclusively when Gemini AI
 * approves the 3-TF SMC setup and [AiSafetyValidator] passes all blocking rules.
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
        val now = System.currentTimeMillis()
        val fxClosed = SessionEngine.isFxWeekendClosed(now)
        val userScopeId = runCatching { Firebase.auth.currentUser?.uid?.takeIf { it.isNotBlank() } }.getOrNull() ?: "guest"
        val aiStore = AiSignalStore(applicationContext, userScopeId)
        val quoteSymbols = (prefs.watchlistSymbols + activeGuestAlerts.map { it.symbol } +
            aiStore.loadHistory().filter { it.isApprovedAiSignal }.map { it.symbol }).distinct()
        val quotes = runCatching { service.fetchQuotesForSymbols(quoteSymbols) }.getOrDefault(emptyMap())
        val calendarEvents = runCatching { service.fetchEconomicCalendar().getOrNull().orEmpty() }
            .getOrDefault(emptyList())

        // 1. Evaluate lifecycle transitions on existing approved AI watchlist signals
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

        // 2. Keyless Watchlist Gemini AI Scanner (closed DTF/ETF/CETF candles)
        if (prefs.autoAiMonitorEnabled && prefs.watchlistSymbols.isNotEmpty() && MtfEngine.isValidHierarchy(cfg)) {
            if (getAppCheckStatus().mode == AppCheckMode.UNINITIALIZED) {
                configureAppCheck(applicationContext, null)
            }
            run {
                val geminiSmcEngine = GeminiSmcEngine()
                val geminiDirectClient = GeminiDirectClient()
                val geminiKeyStore = GeminiKeyStore(applicationContext)
                val openAiKeyStore = OpenAiKeyStore(applicationContext)
                val openAiClient = GeminiDirectClient()
                val backupKeys = listOf(GeminiJobRole.CHART_ANALYSIS, GeminiJobRole.CHART_DRAWINGS)
                for (sym in prefs.watchlistSymbols) {
                    val inst = SupportedInstruments.bySymbol(sym)
                    if (inst.provider != ProviderType.BINANCE_PUBLIC &&
                        inst.provider != ProviderType.DERIV_PUBLIC &&
                        inst.provider != ProviderType.OANDA_PROXY
                    ) continue

                    val is24x7 = inst.assetClass == AssetClass.CRYPTO || inst.assetClass == AssetClass.DERIV
                    if (fxClosed && !is24x7) continue

                    val d = service.fetchCandles(inst, cfg.directionTf, 160).getOrNull() ?: continue
                    val m = service.fetchCandles(inst, cfg.middleTf, 160).getOrNull() ?: continue
                    val e = service.fetchCandles(inst, cfg.entryTf, 160).getOrNull() ?: continue

                    val dClosed = d.filter { it.closed }.ifEmpty { d.dropLast(1) }
                    val mClosed = m.filter { it.closed }.ifEmpty { m.dropLast(1) }
                    val eClosed = e.filter { it.closed }.ifEmpty { e.dropLast(1) }
                    val candleFp = GeminiSmcEngine.buildCandleCloseFingerprint(inst.symbol, cfg, dClosed, mClosed, eClosed)
                    if (aiStore.getLastCandleFingerprint(inst.symbol) == candleFp) continue

                    val newsWarning = TradeLifecycleEngine.findUpcomingNewsWarning(inst.symbol, calendarEvents, now)
                    if (newsWarning != null && isImminentNews(newsWarning)) continue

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
                        val primaryResult = geminiSmcEngine.analyzeThreeTimeframes(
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
                        primaryResult.onFailure { WatchlistProviderRecycling.recordFailure("firebase_gemini", it) }
                        val candidate = primaryResult.getOrNull()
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
                    // Sequentially fail over to user-configured Key #1 and Key #2 when the
                    // keyless primary is in cooldown or otherwise unavailable.
                    for ((backupIndex, role) in backupKeys.withIndex()) {
                        if (snapshot != null) break
                        val providerId = "gemini_api_${backupIndex + 1}"
                        if (!WatchlistProviderRecycling.manager.canAttempt(providerId, now)) continue
                        val backup = geminiKeyStore.load(role) ?: continue
                        val backupResult = geminiDirectClient.analyzeWatchlistSignal(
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
                        val backupAnalysis = backupResult.getOrNull()
                        if (backupAnalysis == null) {
                            backupResult.exceptionOrNull()?.let { WatchlistProviderRecycling.recordFailure(providerId, it) }
                            continue
                        }
                        val drawings = geminiDirectClient.generateChartDrawings(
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
                    // Final provider in the same full-workflow watchlist recycling chain.
                    if (snapshot == null) {
                        val openAi = openAiKeyStore.load()
                        if (openAi != null && WatchlistProviderRecycling.manager.canAttempt("openai_watchlist", now)) {
                            val openAiResult = openAiClient.analyzeWatchlistSignalWithOpenAi(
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
                            openAiResult.onSuccess { WatchlistProviderRecycling.manager.recordSuccess("openai_watchlist") }
                                .onFailure { WatchlistProviderRecycling.recordFailure("openai_watchlist", it) }
                            snapshot = openAiResult.getOrNull()
                        }
                    }

                    if (snapshot != null) {
                        // Only persist a completed AI analysis. If every provider fails,
                        // leave the candle fingerprint untouched so the next run can retry.
                        aiStore.setLastCandleFingerprint(inst.symbol, candleFp)
                        aiStore.saveSnapshot(snapshot)
                        val plan = snapshot.signalPlan
                        if (snapshot.isApprovedAiSignal && plan != null) {
                            val sigFp = AiSafetyValidator.buildSignalFingerprint(
                                inst.symbol, plan.direction, plan.entryMid, plan.stopLoss, plan.takeProfit1
                            )
                            aiStore.addApprovedFingerprint(sigFp)
                            if (aiStore.markSignalNotificationSent(sigFp)) {
                                SignalNotificationHelper.notifyAiTradeSignal(
                                    context = applicationContext,
                                    snapshot = snapshot,
                                    tzId = prefs.timezoneId
                                )
                            }
                        }
                    }
                    delay(450L)
                }
            }
        }

        // 3. Evaluate active local price alerts in background as well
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
