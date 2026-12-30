package com.example.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.ai.AiOrchestrator
import com.example.data.ai.CustomGeminiUiState
import com.example.data.ai.CustomGeminiConfig
import com.example.data.ai.GeminiDirectClient
import com.example.data.ai.GeminiJobRole
import com.example.data.ai.GeminiKeyStore
import com.example.data.ai.GeminiSmcEngine
import com.example.domain.engine.AlgorithmicSmcEngine
import com.example.data.ai.SecretRedactor
import com.example.data.local.AiSignalStore
import com.example.data.local.AppPreferences
import com.example.data.local.ChartOverlaySettings
import com.example.data.local.PreferencesStore
import com.example.data.model.AiChatMessage
import com.example.data.model.AiProviderConfig
import com.example.data.model.AiProviderRunResult
import com.example.data.model.AiProviderSlot
import com.example.data.model.AiSignalLifecycleStatus
import com.example.data.model.AiSmcAnalysisSnapshot
import com.example.data.model.AssetClass
import com.example.data.model.AutoMonitorStatus
import com.example.data.model.BreakMethod
import com.example.data.model.Candle
import com.example.data.model.FeedStatus
import com.example.data.model.Instrument
import com.example.data.model.MarketQuote
import com.example.data.model.MtfAnalysisResult
import com.example.data.model.MtfConfig
import com.example.data.model.ProviderType
import com.example.data.model.SavedDrawing
import com.example.data.model.SessionLevelSet
import com.example.core.FormatUtils
import com.example.data.model.SetupStatus
import com.example.data.model.SmcAnalysisResult
import com.example.data.model.SmcConfig
import com.example.data.model.SupportedInstruments
import com.example.data.model.Timeframe
import com.example.data.model.TradePlan
import com.example.data.network.EconomicEvent
import com.example.data.network.MarketDataService
import com.example.data.network.NewsArticle
import com.example.domain.engine.AiSafetyValidator
import com.example.domain.engine.KillzoneStatus
import com.example.domain.engine.LifecycleNotificationEvent
import com.example.domain.engine.MtfEngine
import com.example.domain.engine.SessionEngine
import com.example.domain.engine.SignalMilestone
import com.example.domain.engine.SmcEngine
import com.example.domain.engine.TradeLifecycleEngine
import com.example.domain.engine.TradingSessionStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

data class ScannerRow(
    val instrument: Instrument,
    val quote: MarketQuote?,
    val mtf: MtfAnalysisResult
)

data class SignalAlertEvent(
    val symbol: String,
    val status: SetupStatus,
    val plan: TradePlan
)

data class AiLifecycleAlertEvent(
    val snapshot: AiSmcAnalysisSnapshot,
    val newStatus: AiSignalLifecycleStatus,
    val livePrice: Double
)

object DualChartTickUpdater {
    fun applyTickToCandles(
        candles: List<Candle>,
        price: Double,
        tickTimeMs: Long,
        timeframe: Timeframe
    ): Pair<List<Candle>, Boolean> {
        if (candles.isEmpty()) return emptyList<Candle>() to false
        val stepMs = timeframe.minutes.toLong().coerceAtLeast(1L) * 60_000L
        val updated = candles.toMutableList()
        val last = updated.last()
        val bucketStart = (tickTimeMs / stepMs) * stepMs
        var rolledNewCandle = false
        if (bucketStart <= last.openTimeMs) {
            updated[updated.lastIndex] = last.copy(
                high = maxOf(last.high, price),
                low = minOf(last.low, price),
                close = price
            )
        } else {
            rolledNewCandle = true
            updated[updated.lastIndex] = last.copy(closed = true)
            updated += Candle(
                openTimeMs = bucketStart,
                closeTimeMs = bucketStart + stepMs - 1L,
                open = price,
                high = price,
                low = price,
                close = price,
                volume = 0.0,
                closed = false
            )
        }
        return updated.takeLast(200) to rolledNewCandle
    }

    fun applyLiveCandleUpdate(
        candles: List<Candle>,
        live: Candle
    ): Pair<List<Candle>, Boolean> {
        val updated = candles.toMutableList()
        val prevLast = updated.lastOrNull()
        val rolledNewCandle = prevLast != null && live.openTimeMs > prevLast.openTimeMs
        if (rolledNewCandle && prevLast != null) {
            updated[updated.lastIndex] = prevLast.copy(closed = true)
        }
        val idx = updated.indexOfLast { it.openTimeMs == live.openTimeMs }
        if (idx >= 0) updated[idx] = live else updated.add(live)
        return updated.takeLast(200) to (live.closed || rolledNewCandle)
    }
}

data class MarketUiState(
    val selectedSymbol: String = "BTCUSDT",
    val selectedTimeframe: Timeframe = Timeframe.M15,
    val directionTimeframe: Timeframe = Timeframe.H4,
    val quotes: Map<String, MarketQuote> = emptyMap(),
    val quotesLoading: Boolean = true,
    val quotesError: String? = null,
    val candles: List<Candle> = emptyList(),
    val candlesLoading: Boolean = false,
    val candlesError: String? = null,
    val smcResult: SmcAnalysisResult? = null,
    val chartSignalPlan: TradePlan? = null,
    val sessionLevels: SessionLevelSet = SessionLevelSet(),
    val directionCandles: List<Candle> = emptyList(),
    val directionCandlesLoading: Boolean = false,
    val directionCandlesError: String? = null,
    val directionSmcResult: SmcAnalysisResult? = null,
    val directionSessionLevels: SessionLevelSet = SessionLevelSet(),
    val sessions: List<TradingSessionStatus> = SessionEngine.evaluateSessions(),
    val killzones: List<KillzoneStatus> = SessionEngine.evaluateKillzones(),
    val fxWeekendClosed: Boolean = SessionEngine.isFxWeekendClosed(),
    val mtfConfig: MtfConfig = MtfConfig(),
    val mtfResult: MtfAnalysisResult? = null,
    val mtfLoading: Boolean = false,
    val mtfError: String? = null,
    val scannerRows: List<ScannerRow> = emptyList(),
    val scannerLoading: Boolean = false,
    val watchlistSignals: Map<String, MtfAnalysisResult> = emptyMap(),
    val watchlistChecking: Boolean = false,
    val aiRunning: Boolean = false,
    val aiResults: List<AiProviderRunResult> = emptyList(),
    val aiError: String? = null,
    val chatMessages: List<AiChatMessage> = emptyList(),
    val chatStreaming: Boolean = false,
    val news: List<NewsArticle> = emptyList(),
    val newsLoading: Boolean = false,
    val newsError: String? = null,
    val calendarEvents: List<EconomicEvent> = emptyList(),
    val calendarLoading: Boolean = false,
    val calendarError: String? = null,
    val lastQuoteRefreshMs: Long = 0L,
    val wsConnected: Boolean = false,
    val directionWsConnected: Boolean = false,
    val backendConfigured: Boolean = false,
    val oandaDirectConfigured: Boolean = false,
    val oandaEnvironment: String = "practice",
    val oandaMaskedAccount: String = "",
    val oandaMaskedToken: String = "",
    val oandaTesting: Boolean = false,
    val oandaStatusMessage: String? = null,
    val oandaError: String? = null,
    val providerStatuses: List<Pair<com.example.data.marketdata.ProviderId, com.example.data.marketdata.ConnectionStatus>> = emptyList(),
    val sessionApiKeys: Map<AiProviderSlot, String> = emptyMap(),
    val sessionLevelsBySymbol: Map<String, SessionLevelSet> = emptyMap(),
    // Gemini provider chain: keyless Firebase AI Logic Main Gemini first,
    // then encrypted Backup #1 and Backup #2 as sequential full-workflow replacements.
    // The legacy state property names below are retained for saved-settings compatibility.
    val chartAnalysisKeyState: CustomGeminiUiState = CustomGeminiUiState(GeminiJobRole.CHART_ANALYSIS),
    val chartDrawingsKeyState: CustomGeminiUiState = CustomGeminiUiState(GeminiJobRole.CHART_DRAWINGS),
    val aiSmcSnapshot: AiSmcAnalysisSnapshot? = null,
    val aiSmcSnapshotsBySymbol: Map<String, AiSmcAnalysisSnapshot> = emptyMap(),
    val openChartSnapshotsBySymbol: Map<String, AiSmcAnalysisSnapshot> = emptyMap(),
    val aiSmcHistory: List<AiSmcAnalysisSnapshot> = emptyList(),
    val aiSmcRunning: Boolean = false,
    val aiSmcError: String? = null,
    val openChartDrawingsError: String? = null,
    val openChartDrawingsOmittedCount: Int = 0,
    val openChartAiSymbol: String? = null,
    val openChartAiStatus: String = "Idle",
    val autoMonitorStatus: AutoMonitorStatus = AutoMonitorStatus()
) {
    val selectedInstrument: Instrument get() = SupportedInstruments.bySymbol(selectedSymbol)
    val selectedQuote: MarketQuote? get() = quotes[selectedSymbol]
}

class TradingViewModel(
    private val preferencesStore: PreferencesStore,
    appContext: android.content.Context? = null
) : ViewModel() {

    private val appCtx = appContext?.applicationContext
    private val marketService = MarketDataService(appContext)
    private val aiOrchestrator = AiOrchestrator()
    private val geminiSmcEngine = GeminiSmcEngine() // Main keyless Firebase AI Logic SMC engine
    private val geminiKeyStore: GeminiKeyStore? = appCtx?.let { GeminiKeyStore(it) }
    private val geminiDirectClient = GeminiDirectClient()
    private var aiSignalStore: AiSignalStore? = appCtx?.let { AiSignalStore(it, "guest") }
    private var currentUserScopeId: String = "guest"
    private val lifecyclePrefs = appContext?.applicationContext?.getSharedPreferences(
        "lkfx_vm_lifecycle_state",
        android.content.Context.MODE_PRIVATE
    )

    private val _state = MutableStateFlow(MarketUiState())
    val state: StateFlow<MarketUiState> = _state.asStateFlow()

    val preferences: StateFlow<AppPreferences> = preferencesStore.preferencesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), AppPreferences())

    val aiConfigs: StateFlow<List<AiProviderConfig>> = preferencesStore.aiConfigsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyList())

    val guestDrawings: StateFlow<List<SavedDrawing>> = preferencesStore.guestDrawingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyList())

    val guestTrades: StateFlow<List<com.example.data.model.JournalTrade>> = preferencesStore.guestTradesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyList())

    val guestAlerts: StateFlow<List<com.example.data.model.PriceAlert>> = preferencesStore.guestAlertsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyList())

    val guestAnalyses: StateFlow<List<com.example.data.model.SavedAnalysis>> = preferencesStore.guestAnalysesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyList())

    private val _signalEvents = MutableSharedFlow<SignalAlertEvent>(extraBufferCapacity = 16)
    val signalEvents: SharedFlow<SignalAlertEvent> = _signalEvents.asSharedFlow()

    private val _lifecycleEvents = MutableSharedFlow<LifecycleNotificationEvent>(extraBufferCapacity = 16)
    val lifecycleEvents: SharedFlow<LifecycleNotificationEvent> = _lifecycleEvents.asSharedFlow()

    private val _aiSignalEvents = MutableSharedFlow<AiSmcAnalysisSnapshot>(extraBufferCapacity = 16)
    val aiSignalEvents: SharedFlow<AiSmcAnalysisSnapshot> = _aiSignalEvents.asSharedFlow()

    private val _aiLifecycleEvents = MutableSharedFlow<AiLifecycleAlertEvent>(extraBufferCapacity = 16)
    val aiLifecycleEvents: SharedFlow<AiLifecycleAlertEvent> = _aiLifecycleEvents.asSharedFlow()

    // Key -> (fingerprint, lastNotifiedMs) to prevent duplicate alerts across sessions
    private val notifiedSignals = mutableMapOf<String, Pair<String, Long>>()
    private val notifiedMilestones = mutableSetOf<String>()
    private val filledFingerprints = mutableSetOf<String>()
    private val tp1HitFingerprints = mutableSetOf<String>()
    private val triggeredGuestAlertIds = mutableSetOf<String>()
    private val aiCandleFingerprints = mutableMapOf<String, String>()
    private val openChartCandleFingerprints = mutableMapOf<String, String>()
    private var watchlistJob: Job? = null
    // Two strictly independent AI analysis jobs:
    // 1. openChartAiJob -> currently open pair on ChartScreen / AnalysisScreen
    // 2. watchlistAiScanJob -> independent scan of EVERY active watchlist pair
    private var openChartAiJob: Job? = null
    private var watchlistAiScanJob: Job? = null

    private var wsJob: Job? = null
    private var dirWsJob: Job? = null
    private var oandaStreamJob: Job? = null
    private var lastSmcConfig: SmcConfig = SmcConfig()

    private fun loadPersistedLifecycleState() {
        val sp = lifecyclePrefs ?: return
        sp.getStringSet("filled_fps", emptySet())?.let { filledFingerprints.addAll(it) }
        sp.getStringSet("tp1_fps", emptySet())?.let { tp1HitFingerprints.addAll(it) }
        sp.getStringSet("notified_milestones", emptySet())?.let { notifiedMilestones.addAll(it) }
        val rawSig = sp.getString("notified_signals_json", null)
        if (!rawSig.isNullOrBlank()) {
            runCatching {
                val obj = org.json.JSONObject(rawSig)
                obj.keys().forEach { sym ->
                    val entry = obj.optJSONObject(sym) ?: return@forEach
                    val fp = entry.optString("fp")
                    val ts = entry.optLong("ts", 0L)
                    if (fp.isNotBlank() && ts > 0L) notifiedSignals[sym] = fp to ts
                }
            }
        }
    }

    private fun persistLifecycleState() {
        val sp = lifecyclePrefs ?: return
        val sigJson = org.json.JSONObject().apply {
            notifiedSignals.entries.toList().takeLast(60).forEach { (sym, pair) ->
                put(sym, org.json.JSONObject().put("fp", pair.first).put("ts", pair.second))
            }
        }.toString()
        sp.edit()
            .putStringSet("filled_fps", filledFingerprints.toList().takeLast(120).toSet())
            .putStringSet("tp1_fps", tp1HitFingerprints.toList().takeLast(120).toSet())
            .putStringSet("notified_milestones", notifiedMilestones.toList().takeLast(120).toSet())
            .putString("notified_signals_json", sigJson)
            .apply()
    }

    init {
        loadPersistedLifecycleState()
        viewModelScope.launch {
            runCatching { preferencesStore.ensureAiOnlyChartOverlayDefaults() }
            val savedPrefs = runCatching { preferencesStore.preferencesFlow.first() }.getOrNull()
            if (savedPrefs != null) {
                lastSmcConfig = savedPrefs.smcConfig
                val restoredInst = SupportedInstruments.bySymbol(savedPrefs.defaultSymbol)
                _state.update { st ->
                    val entryCandidate = savedPrefs.mtfConfig.entryTf
                    val dirCandidate = savedPrefs.mtfConfig.directionTf
                    val entryTf = if (entryCandidate in restoredInst.supportedTimeframes) {
                        entryCandidate
                    } else {
                        restoredInst.supportedTimeframes.firstOrNull() ?: Timeframe.M15
                    }
                    val dirTf = if (dirCandidate in restoredInst.supportedTimeframes) {
                        dirCandidate
                    } else {
                        restoredInst.supportedTimeframes.lastOrNull() ?: Timeframe.H4
                    }
                    st.copy(
                        selectedSymbol = restoredInst.symbol,
                        selectedTimeframe = entryTf,
                        directionTimeframe = dirTf,
                        mtfConfig = savedPrefs.mtfConfig,
                        autoMonitorStatus = st.autoMonitorStatus.copy(
                            enabled = savedPrefs.autoAiMonitorEnabled,
                            monitoredSymbols = savedPrefs.watchlistSymbols.ifEmpty { setOf(restoredInst.symbol) }.toList()
                        )
                    )
                }
            }
            reloadAiStoreState()
            syncOandaCredentialState()
            syncCustomGeminiKeyStates()
            if (marketService.oandaProxyClient.isConfigured()) {
                marketService.clientWsManager.start(listOf(_state.value.selectedSymbol))
                viewModelScope.launch {
                    marketService.clientWsManager.quoteUpdates.collect { nq ->
                        val mq = com.example.data.marketdata.PriceNormalizer.toMarketQuote(nq)
                        _state.update { st ->
                            st.copy(
                                quotes = st.quotes + (mq.symbol to mq),
                                providerStatuses = marketService.providerRouter.providerSummary()
                            )
                        }
                    }
                }
            }
            refreshQuotes()
            loadSelectedChart()
            runMtfAnalysis()
            startTickerAndSessionLoop()
            fetchNews()
            fetchEconomicCalendar()
        }
    }

    private fun startTickerAndSessionLoop() {
        viewModelScope.launch {
            refreshQuotes(silent = false)
            delay(2_000L)
            if (preferences.value.autoAiMonitorEnabled && preferences.value.watchlistSymbols.isNotEmpty()) {
                runWatchlistAiScan(force = false)
            }
            var tick = 0
            while (isActive) {
                delay(10_000L)
                tick++
                _state.update {
                    it.copy(
                        sessions = SessionEngine.evaluateSessions(),
                        killzones = SessionEngine.evaluateKillzones(),
                        fxWeekendClosed = SessionEngine.isFxWeekendClosed()
                    )
                }
                refreshQuotes(silent = true)
                val cdRem = com.example.data.ai.AiCircuitBreaker.remainingCooldownMs() / 1000L
                if (cdRem != _state.value.autoMonitorStatus.cooldownRemainingSec) {
                    _state.update { it.copy(autoMonitorStatus = it.autoMonitorStatus.copy(cooldownRemainingSec = cdRem)) }
                }
                if (tick % 3 == 0) {
                    if (preferences.value.autoAiMonitorEnabled && preferences.value.watchlistSymbols.isNotEmpty()) {
                        runWatchlistAiScan(force = false)
                    }
                }
            }
        }
    }

    fun refreshQuotes(silent: Boolean = false) {
        viewModelScope.launch {
            if (!silent) _state.update { it.copy(quotesLoading = true, quotesError = null) }
            try {
                val quotes = marketService.fetchAllQuotes()
                _state.update {
                    val feedLabel = if (quotes.isNotEmpty()) "Live (${quotes.size} feeds)" else "No quotes"
                    it.copy(
                        quotes = quotes,
                        quotesLoading = false,
                        quotesError = null,
                        lastQuoteRefreshMs = System.currentTimeMillis(),
                        backendConfigured = marketService.providerRouter.isOandaConfigured(),
                        providerStatuses = marketService.providerRouter.providerSummary(),
                        autoMonitorStatus = it.autoMonitorStatus.copy(
                            marketDataStatus = feedLabel,
                            monitoredSymbols = preferences.value.watchlistSymbols.ifEmpty { setOf(it.selectedSymbol) }.toList()
                        )
                    )
                }
                evaluateLifecycles(quotes)
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        quotesLoading = false,
                        quotesError = e.localizedMessage ?: "Failed to refresh market quotes."
                    )
                }
            }
        }
    }

    fun selectInstrument(symbol: String) {
        val inst = SupportedInstruments.bySymbol(symbol)
        val validEntryTf = if (_state.value.selectedTimeframe in inst.supportedTimeframes) {
            _state.value.selectedTimeframe
        } else {
            inst.supportedTimeframes.firstOrNull() ?: Timeframe.M15
        }
        val validDirTf = if (_state.value.directionTimeframe in inst.supportedTimeframes) {
            _state.value.directionTimeframe
        } else {
            inst.supportedTimeframes.lastOrNull() ?: Timeframe.H4
        }
        oandaStreamJob?.cancel()
        _state.update {
            it.copy(
                selectedSymbol = inst.symbol,
                selectedTimeframe = validEntryTf,
                directionTimeframe = validDirTf,
                aiResults = emptyList(),
                aiError = null,
                aiSmcSnapshot = it.openChartSnapshotsBySymbol[inst.symbol.uppercase()],
                aiSmcError = null,
                openChartDrawingsError = null,
                openChartDrawingsOmittedCount = 0
            )
        }
        viewModelScope.launch { preferencesStore.setDefaultSymbol(inst.symbol) }
        if (marketService.oandaProxyClient.isConfigured()) {
            marketService.clientWsManager.subscribe(inst.symbol)
        }
        loadSelectedChart(force = true)
        runMtfAnalysis()
    }

    fun selectTimeframe(timeframe: Timeframe) {
        _state.update { it.copy(selectedTimeframe = timeframe) }
        loadEntryChart(force = true)
    }

    fun selectDirectionTimeframe(timeframe: Timeframe) {
        _state.update { it.copy(directionTimeframe = timeframe) }
        loadDirectionChart(force = true)
    }

    fun syncChartTimeframesWithMtf() {
        val inst = _state.value.selectedInstrument
        val cfg = _state.value.mtfConfig
        val dirTf = if (cfg.directionTf in inst.supportedTimeframes) cfg.directionTf else _state.value.directionTimeframe
        val entryTf = if (cfg.entryTf in inst.supportedTimeframes) cfg.entryTf else _state.value.selectedTimeframe
        _state.update { it.copy(directionTimeframe = dirTf, selectedTimeframe = entryTf) }
        loadSelectedChart(force = true)
    }

    fun loadSelectedChart(force: Boolean = false) {
        loadDirectionChart(force)
        loadEntryChart(force)
    }

    fun loadDirectionChart(force: Boolean = false) {
        val inst = _state.value.selectedInstrument
        val tf = _state.value.directionTimeframe
        dirWsJob?.cancel()
        _state.update {
            it.copy(
                directionCandlesLoading = true,
                directionCandlesError = null,
                directionWsConnected = false
            )
        }

        viewModelScope.launch {
            val res = marketService.fetchCandles(inst, tf, limit = 250, forceRefresh = force)
            res.onSuccess { candles ->
                val rawDirSess = SessionEngine.computeSessionLevels(candles)
                val mergedForSymbol = mergeTwoSessionLevels(rawDirSess, _state.value.sessionLevels)
                val smc = SmcEngine.analyze(inst.symbol, tf.code, candles, lastSmcConfig, sessionLevels = mergedForSymbol)
                _state.update {
                    if (it.selectedSymbol != inst.symbol || it.directionTimeframe != tf) return@update it
                    val combined = mergeTwoSessionLevels(rawDirSess, it.sessionLevels)
                    val refreshedEntrySmc = if (it.candles.isNotEmpty()) {
                        SmcEngine.analyze(inst.symbol, it.selectedTimeframe.code, it.candles, lastSmcConfig, sessionLevels = combined)
                    } else it.smcResult
                    it.copy(
                        directionCandles = candles,
                        directionCandlesLoading = false,
                        directionCandlesError = null,
                        directionSmcResult = smc,
                        directionSessionLevels = combined,
                        smcResult = refreshedEntrySmc,
                        sessionLevels = combined,
                        sessionLevelsBySymbol = it.sessionLevelsBySymbol + (inst.symbol to combined)
                    )
                }
                startDirectionStream(inst, tf)
            }.onFailure { err ->
                _state.update {
                    if (it.selectedSymbol != inst.symbol || it.directionTimeframe != tf) return@update it
                    it.copy(
                        directionCandles = emptyList(),
                        directionCandlesLoading = false,
                        directionCandlesError = err.localizedMessage ?: "Unable to load direction candles for ${inst.symbol}.",
                        directionSmcResult = null
                    )
                }
            }
        }
    }

    fun loadEntryChart(force: Boolean = false) {
        val inst = _state.value.selectedInstrument
        val tf = _state.value.selectedTimeframe
        wsJob?.cancel()
        _state.update { it.copy(candlesLoading = true, candlesError = null, wsConnected = false) }

        viewModelScope.launch {
            val res = marketService.fetchCandles(inst, tf, limit = 250, forceRefresh = force)
            res.onSuccess { candles ->
                val rawEntrySess = SessionEngine.computeSessionLevels(candles)
                val mergedSess = mergeTwoSessionLevels(_state.value.directionSessionLevels, rawEntrySess)
                val smc = SmcEngine.analyze(inst.symbol, tf.code, candles, lastSmcConfig, sessionLevels = mergedSess)
                val chartPlan = MtfEngine.buildChartTradePlan(
                    symbol = inst.symbol,
                    smc = smc,
                    quote = _state.value.quotes[inst.symbol],
                    minRiskReward = preferences.value.minRiskReward
                )
                _state.update {
                    if (it.selectedSymbol != inst.symbol || it.selectedTimeframe != tf) return@update it
                    val finalMerged = mergeTwoSessionLevels(it.directionSessionLevels, rawEntrySess)
                    it.copy(
                        candles = candles,
                        candlesLoading = false,
                        candlesError = null,
                        smcResult = smc,
                        chartSignalPlan = chartPlan,
                        sessionLevels = finalMerged,
                        sessionLevelsBySymbol = it.sessionLevelsBySymbol + (inst.symbol to finalMerged)
                    )
                }
                startLiveWebSocket(inst, tf)
            }.onFailure { err ->
                _state.update {
                    if (it.selectedSymbol != inst.symbol || it.selectedTimeframe != tf) return@update it
                    it.copy(
                        candles = emptyList(),
                        candlesLoading = false,
                        candlesError = err.localizedMessage ?: "Unable to load candles for ${inst.symbol}.",
                        smcResult = null,
                        chartSignalPlan = null
                    )
                }
            }
        }
    }

    private fun mergeTwoSessionLevels(dirLevels: SessionLevelSet, entryLevels: SessionLevelSet): SessionLevelSet {
        return entryLevels.copy(
            previousDayHigh = entryLevels.previousDayHigh ?: dirLevels.previousDayHigh,
            previousDayLow = entryLevels.previousDayLow ?: dirLevels.previousDayLow,
            previousWeekHigh = entryLevels.previousWeekHigh ?: dirLevels.previousWeekHigh,
            previousWeekLow = entryLevels.previousWeekLow ?: dirLevels.previousWeekLow,
            asianHigh = entryLevels.asianHigh ?: dirLevels.asianHigh,
            asianLow = entryLevels.asianLow ?: dirLevels.asianLow,
            londonHigh = entryLevels.londonHigh ?: dirLevels.londonHigh,
            londonLow = entryLevels.londonLow ?: dirLevels.londonLow,
            newYorkHigh = entryLevels.newYorkHigh ?: dirLevels.newYorkHigh,
            newYorkLow = entryLevels.newYorkLow ?: dirLevels.newYorkLow
        )
    }

    private fun ensureOandaDualStream(inst: Instrument) {
        if (oandaStreamJob?.isActive == true && _state.value.selectedSymbol == inst.symbol) return
        oandaStreamJob?.cancel()
        dirWsJob?.cancel()
        wsJob?.cancel()
        oandaStreamJob = viewModelScope.launch {
            marketService.oandaDirectClient.streamLivePrice(inst).collect { nq ->
                val px = nq.mid ?: return@collect
                val mq = com.example.data.marketdata.PriceNormalizer.toMarketQuote(nq)
                var oandaDidRoll = false
                var oandaClosedCandle: Candle? = null
                _state.update { st ->
                    if (st.selectedSymbol != inst.symbol) return@update st

                    // 1. Bucket ticks for both Entry & Direction timeframes
                    val (entryUpdated, entryRolled) = DualChartTickUpdater.applyTickToCandles(
                        st.candles, px, nq.timestampMs, st.selectedTimeframe
                    )
                    if (entryRolled) {
                        oandaDidRoll = true
                        oandaClosedCandle = entryUpdated.dropLast(1).lastOrNull()
                    }
                    val (dirUpdated, dirRolled) = DualChartTickUpdater.applyTickToCandles(
                        st.directionCandles, px, nq.timestampMs, st.directionTimeframe
                    )
                    val entryRecompute = entryUpdated.isNotEmpty() &&
                        (entryRolled || st.smcResult == null || st.chartSignalPlan == null)
                    val dirRecompute = dirUpdated.isNotEmpty() && (dirRolled || st.directionSmcResult == null)

                    val rawEntrySess = if (entryRecompute) SessionEngine.computeSessionLevels(entryUpdated) else st.sessionLevels
                    val rawDirSess = if (dirRecompute) SessionEngine.computeSessionLevels(dirUpdated) else st.directionSessionLevels
                    val combinedSess = mergeTwoSessionLevels(rawDirSess, rawEntrySess)

                    val entrySmc = if (entryRecompute) {
                        SmcEngine.analyze(inst.symbol, st.selectedTimeframe.code, entryUpdated, lastSmcConfig, sessionLevels = combinedSess)
                    } else st.smcResult
                    val entryPlan = if (entrySmc != null && entryRecompute) {
                        MtfEngine.buildChartTradePlan(
                            symbol = inst.symbol,
                            smc = entrySmc,
                            quote = mq,
                            minRiskReward = preferences.value.minRiskReward
                        )
                    } else st.chartSignalPlan
                    val dirSmc = if (dirRecompute) {
                        SmcEngine.analyze(inst.symbol, st.directionTimeframe.code, dirUpdated, lastSmcConfig, sessionLevels = combinedSess)
                    } else st.directionSmcResult

                    st.copy(
                        candles = entryUpdated,
                        smcResult = entrySmc,
                        chartSignalPlan = entryPlan,
                        sessionLevels = combinedSess,
                        wsConnected = entryUpdated.isNotEmpty(),
                        directionCandles = dirUpdated,
                        directionSmcResult = dirSmc,
                        directionSessionLevels = combinedSess,
                        directionWsConnected = dirUpdated.isNotEmpty(),
                        quotes = st.quotes + (inst.symbol to mq),
                        sessionLevelsBySymbol = st.sessionLevelsBySymbol + (inst.symbol to combinedSess)
                    )
                }
                evaluateLifecycles(_state.value.quotes)
                if (oandaDidRoll) {
                    refreshActiveAnnotationsOnCandleClose(inst.symbol, oandaClosedCandle)
                    if (preferences.value.autoAiMonitorEnabled) {
                        runAiSmcAnalysis(force = false, symbol = inst.symbol)
                    }
                }
            }
        }
    }

    private fun startDirectionStream(inst: Instrument, tf: Timeframe) {
        if (inst.provider != ProviderType.BINANCE_PUBLIC &&
            inst.provider != ProviderType.DERIV_PUBLIC &&
            inst.provider != ProviderType.OANDA_PROXY
        ) return
        if (inst.provider == ProviderType.OANDA_PROXY && marketService.oandaDirectClient.isConfigured()) {
            ensureOandaDualStream(inst)
            return
        }
        oandaStreamJob?.cancel()
        dirWsJob?.cancel()
        dirWsJob = viewModelScope.launch {
            marketService.streamLiveCandle(inst, tf).collect { live ->
                _state.update { st ->
                    if (st.selectedSymbol != inst.symbol || st.directionTimeframe != tf) return@update st
                    val (trimmed, recompute) = DualChartTickUpdater.applyLiveCandleUpdate(st.directionCandles, live)
                    val rawDirSess = if (recompute || st.directionSmcResult == null) {
                        SessionEngine.computeSessionLevels(trimmed)
                    } else st.directionSessionLevels
                    val combinedSess = mergeTwoSessionLevels(rawDirSess, st.sessionLevels)
                    val newSmc = if (recompute || st.directionSmcResult == null) {
                        SmcEngine.analyze(inst.symbol, tf.code, trimmed, lastSmcConfig, sessionLevels = combinedSess)
                    } else st.directionSmcResult
                    st.copy(
                        directionCandles = trimmed,
                        directionSmcResult = newSmc,
                        directionSessionLevels = combinedSess,
                        directionWsConnected = true,
                        sessionLevelsBySymbol = st.sessionLevelsBySymbol + (inst.symbol to combinedSess)
                    )
                }
            }
        }
    }

    private fun startLiveWebSocket(inst: Instrument, tf: Timeframe) {
        if (inst.provider != ProviderType.BINANCE_PUBLIC &&
            inst.provider != ProviderType.DERIV_PUBLIC &&
            inst.provider != ProviderType.OANDA_PROXY
        ) return
        if (inst.provider == ProviderType.OANDA_PROXY && marketService.oandaDirectClient.isConfigured()) {
            ensureOandaDualStream(inst)
            return
        }
        oandaStreamJob?.cancel()
        wsJob?.cancel()
        wsJob = viewModelScope.launch {
            marketService.streamLiveCandle(inst, tf).collect { live ->
                _state.update { st ->
                    if (st.selectedSymbol != inst.symbol || st.selectedTimeframe != tf) return@update st
                    val (trimmed, recompute) = DualChartTickUpdater.applyLiveCandleUpdate(st.candles, live)
                    val existing = st.quotes[inst.symbol]
                    val liveQuote = existing?.copy(
                        price = live.close,
                        feedStatus = FeedStatus.LIVE,
                        updatedAtMs = System.currentTimeMillis(),
                        connectionStatus = if (existing.isBackupProvider) {
                            com.example.data.marketdata.ConnectionStatus.BACKUP_PROVIDER
                        } else {
                            com.example.data.marketdata.ConnectionStatus.LIVE
                        },
                        freshness = com.example.data.marketdata.DataFreshness.REALTIME
                    )
                    val quotes = if (liveQuote != null) st.quotes + (inst.symbol to liveQuote) else st.quotes
                    val rawEntrySess = if (recompute || st.smcResult == null) {
                        SessionEngine.computeSessionLevels(trimmed)
                    } else st.sessionLevels
                    val combinedSess = mergeTwoSessionLevels(st.directionSessionLevels, rawEntrySess)
                    val newSmc = if (recompute || st.smcResult == null) {
                        SmcEngine.analyze(inst.symbol, tf.code, trimmed, lastSmcConfig, sessionLevels = combinedSess)
                    } else st.smcResult
                    val newChartPlan = if (newSmc != null && (recompute || st.chartSignalPlan == null)) {
                        MtfEngine.buildChartTradePlan(
                            symbol = inst.symbol,
                            smc = newSmc,
                            quote = liveQuote ?: st.quotes[inst.symbol],
                            minRiskReward = preferences.value.minRiskReward
                        )
                    } else st.chartSignalPlan
                    st.copy(
                        candles = trimmed,
                        quotes = quotes,
                        smcResult = newSmc,
                        chartSignalPlan = newChartPlan,
                        sessionLevels = combinedSess,
                        sessionLevelsBySymbol = st.sessionLevelsBySymbol + (inst.symbol to combinedSess),
                        wsConnected = true
                    )
                }
                evaluateLifecycles(_state.value.quotes)
                if (live.closed) {
                    refreshActiveAnnotationsOnCandleClose(inst.symbol, live)
                    if (preferences.value.autoAiMonitorEnabled) {
                        runAiSmcAnalysis(force = false, symbol = inst.symbol)
                    }
                }
            }
        }
    }

    fun updateMtfConfig(config: MtfConfig) {
        _state.update {
            it.copy(
                mtfConfig = config,
                mtfError = if (MtfEngine.isValidHierarchy(config)) null else "Timeframes must be ordered strictly: DTF > ETF > CETF."
            )
        }
        if (MtfEngine.isValidHierarchy(config)) {
            viewModelScope.launch { preferencesStore.updateMtfConfig(config) }
            runMtfAnalysis()
            if (preferences.value.watchlistSymbols.isNotEmpty()) {
                checkWatchlistSignals(silent = true)
            }
        }
    }

    fun runMtfAnalysis() {
        val inst = _state.value.selectedInstrument
        val cfg = _state.value.mtfConfig
        if (inst.provider != ProviderType.BINANCE_PUBLIC &&
            inst.provider != ProviderType.OANDA_PROXY &&
            inst.provider != ProviderType.DERIV_PUBLIC
        ) {
            _state.update {
                it.copy(
                    mtfLoading = false,
                    mtfResult = null,
                    mtfError = "${inst.symbol} uses ${inst.provider.displayName} (intraday candles required for multi-timeframe SMC analysis)."
                )
            }
            return
        }
        if (!MtfEngine.isValidHierarchy(cfg)) {
            _state.update { it.copy(mtfError = "Select DTF > ETF > CETF in descending order.") }
            return
        }

        viewModelScope.launch {
            _state.update { it.copy(mtfLoading = true, mtfError = null) }
            val dtfRes = marketService.fetchCandles(inst, cfg.directionTf, limit = 250)
            val mtfRes = marketService.fetchCandles(inst, cfg.middleTf, limit = 250)
            val etfRes = marketService.fetchCandles(inst, cfg.entryTf, limit = 250)

            val err = dtfRes.exceptionOrNull() ?: mtfRes.exceptionOrNull() ?: etfRes.exceptionOrNull()
            if (err != null) {
                _state.update { it.copy(mtfLoading = false, mtfError = err.localizedMessage ?: "Failed to load multi-timeframe candles.") }
                return@launch
            }
            val now = System.currentTimeMillis()
            val dtfCandles = dtfRes.getOrThrow()
            val mtfCandles = mtfRes.getOrThrow()
            val etfCandles = etfRes.getOrThrow()
            val sessionLevels = mergeSessionLevels(dtfCandles, mtfCandles, now)
            val dtfSmc = SmcEngine.analyze(inst.symbol, cfg.directionTf.code, dtfCandles, lastSmcConfig, now, sessionLevels)
            val mtfSmc = SmcEngine.analyze(inst.symbol, cfg.middleTf.code, mtfCandles, lastSmcConfig, now, sessionLevels)
            val etfSmc = SmcEngine.analyze(inst.symbol, cfg.entryTf.code, etfCandles, lastSmcConfig, now, sessionLevels)
            val result = MtfEngine.analyze(inst.symbol, cfg, dtfSmc, mtfSmc, etfSmc, quote = _state.value.quotes[inst.symbol])
            _state.update {
                val updatedWatch = if (inst.symbol in preferences.value.watchlistSymbols) {
                    it.watchlistSignals + (inst.symbol to result)
                } else it.watchlistSignals
                it.copy(
                    mtfLoading = false,
                    mtfResult = result,
                    mtfError = null,
                    watchlistSignals = updatedWatch,
                    sessionLevelsBySymbol = it.sessionLevelsBySymbol + (inst.symbol to sessionLevels)
                )
            }
        }
    }

    fun toggleWatchlist(symbol: String) {
        viewModelScope.launch {
            val clean = symbol.trim().uppercase()
            val added = preferencesStore.toggleWatchlistSymbol(clean)
            if (added) {
                if (preferences.value.autoAiMonitorEnabled) {
                    runWatchlistAiScan(force = false)
                }
            } else {
                _state.update { it.copy(watchlistSignals = it.watchlistSignals - clean) }
                notifiedSignals.remove(clean)
                persistLifecycleState()
            }
        }
    }

    fun checkWatchlistSignals(silent: Boolean = false, onlySymbol: String? = null) {
        val watched = preferences.value.watchlistSymbols
        if (watched.isEmpty()) {
            _state.update { it.copy(watchlistSignals = emptyMap(), watchlistChecking = false) }
            return
        }
        val targets = if (onlySymbol != null) listOf(onlySymbol) else watched.toList()
        if (onlySymbol == null && watchlistJob?.isActive == true) return
        val job = viewModelScope.launch {
            if (!silent) _state.update { it.copy(watchlistChecking = true) }
            val cfg = _state.value.mtfConfig
            val quotesSnap = _state.value.quotes
            val semaphore = Semaphore(3)
            val checkedResults = coroutineScope {
                targets.map { sym ->
                    async {
                        semaphore.withPermit {
                            val inst = SupportedInstruments.bySymbol(sym)
                            if (inst.provider != ProviderType.BINANCE_PUBLIC &&
                                inst.provider != ProviderType.DERIV_PUBLIC &&
                                inst.provider != ProviderType.OANDA_PROXY
                            ) return@withPermit null
                            val d = marketService.fetchCandles(inst, cfg.directionTf, 220).getOrNull() ?: return@withPermit null
                            val m = marketService.fetchCandles(inst, cfg.middleTf, 220).getOrNull() ?: return@withPermit null
                            val e = marketService.fetchCandles(inst, cfg.entryTf, 220).getOrNull() ?: return@withPermit null
                            val now = System.currentTimeMillis()
                            val sessionLevels = mergeSessionLevels(d, m, now)
                            val res = MtfEngine.analyze(
                                inst.symbol,
                                cfg,
                                SmcEngine.analyze(inst.symbol, cfg.directionTf.code, d, lastSmcConfig, now, sessionLevels),
                                SmcEngine.analyze(inst.symbol, cfg.middleTf.code, m, lastSmcConfig, now, sessionLevels),
                                SmcEngine.analyze(inst.symbol, cfg.entryTf.code, e, lastSmcConfig, now, sessionLevels),
                                quote = quotesSnap[inst.symbol]
                            )
                            Triple(inst.symbol, sessionLevels, res)
                        }
                    }
                }.awaitAll().filterNotNull()
            }
            val updatedMap = _state.value.watchlistSignals.filterKeys { it in watched }.toMutableMap()
            val updatedSessions = _state.value.sessionLevelsBySymbol.toMutableMap()
            checkedResults.forEach { (sym, sess, res) ->
                updatedSessions[sym] = sess
                updatedMap[sym] = res
            }
            _state.update {
                it.copy(
                    watchlistSignals = updatedMap,
                    watchlistChecking = false,
                    sessionLevelsBySymbol = updatedSessions
                )
            }
        }
        if (onlySymbol == null) watchlistJob = job
    }

    private fun mergeSessionLevels(dtfCandles: List<Candle>, mtfCandles: List<Candle>, nowMs: Long): SessionLevelSet {
        val dtfLevels = SessionEngine.computeSessionLevels(dtfCandles, nowMs = nowMs)
        val mtfLevels = SessionEngine.computeSessionLevels(mtfCandles, nowMs = nowMs)
        return mtfLevels.copy(
            previousDayHigh = mtfLevels.previousDayHigh ?: dtfLevels.previousDayHigh,
            previousDayLow = mtfLevels.previousDayLow ?: dtfLevels.previousDayLow,
            previousWeekHigh = mtfLevels.previousWeekHigh ?: dtfLevels.previousWeekHigh,
            previousWeekLow = mtfLevels.previousWeekLow ?: dtfLevels.previousWeekLow
        )
    }

    private fun isImminentNews(warning: String): Boolean {
        if (warning.contains("released", ignoreCase = true)) return true
        val match = Regex("news in (\\d+)m").find(warning) ?: return false
        val minutes = match.groupValues.getOrNull(1)?.toIntOrNull() ?: return false
        return minutes <= 30
    }

    private fun maybeNotifyIfWatched(result: MtfAnalysisResult) {
        if (result.symbol !in preferences.value.watchlistSymbols) return
        if (!preferences.value.notificationsEnabled) return
        val plan = result.tradePlan ?: return
        if (result.status != SetupStatus.CONFIRMED) return

        val now = System.currentTimeMillis()
        val inst = SupportedInstruments.bySymbol(result.symbol)
        val is24x7 = inst.assetClass == AssetClass.CRYPTO || inst.assetClass == AssetClass.DERIV
        if (SessionEngine.isFxWeekendClosed(now) && !is24x7) return
        if (plan.riskReward < preferences.value.minRiskReward) return
        if (plan.spreadWarning?.contains("Wide live spread", ignoreCase = true) == true) return
        val newsWarn = TradeLifecycleEngine.findUpcomingNewsWarning(result.symbol, _state.value.calendarEvents, now)
        if (newsWarn != null && isImminentNews(newsWarn)) return

        val fingerprint = "${plan.direction.name}_${FormatUtils.formatPrice(plan.entryMid, result.symbol)}_${FormatUtils.formatPrice(plan.stopLoss, result.symbol)}_${FormatUtils.formatPrice(plan.takeProfit1, result.symbol)}"
        val prev = notifiedSignals[result.symbol]
        if (prev != null && (prev.first == fingerprint || now - prev.second < 30 * 60_000L)) {
            return
        }
        notifiedSignals[result.symbol] = fingerprint to now
        persistLifecycleState()
        _signalEvents.tryEmit(SignalAlertEvent(result.symbol, result.status, plan))
    }

    fun runMarketScanner(autoSendAlignedToWatchlist: Boolean = true) {
        viewModelScope.launch {
            _state.update { it.copy(scannerLoading = true) }
            try {
                val cfg = _state.value.mtfConfig
                val watched = preferencesStore.preferencesFlow.first().watchlistSymbols
                val quotesSnapshot = _state.value.quotes
                val semaphore = Semaphore(4)
                val scanErrors = java.util.concurrent.atomic.AtomicInteger(0)
                val alignedSymbols = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

                val scanned = coroutineScope {
                    SupportedInstruments.scannerSymbols.map { inst ->
                        async {
                            semaphore.withPermit {
                                val d = marketService.fetchCandles(inst, cfg.directionTf, 160).getOrNull()
                                val m = marketService.fetchCandles(inst, cfg.middleTf, 160).getOrNull()
                                if (d == null || m == null) {
                                    scanErrors.incrementAndGet()
                                    return@withPermit null
                                }
                                val now = System.currentTimeMillis()
                                val sessionLevels = mergeSessionLevels(d, m, now)
                                val dClosed = d.filter { it.closed }.ifEmpty { d.dropLast(1) }
                                val mClosed = m.filter { it.closed }.ifEmpty { m.dropLast(1) }
                                val dtfSmc = SmcEngine.analyze(inst.symbol, cfg.directionTf.code, dClosed, lastSmcConfig, now, sessionLevels)
                                val etfSmc = SmcEngine.analyze(inst.symbol, cfg.middleTf.code, mClosed, lastSmcConfig, now, sessionLevels)

                                // DTF/ETF alignment is sufficient for discovery. CETF is only for the AI entry check.
                                if (AlgorithmicSmcEngine.isDtfEtfAligned(dtfSmc.bias, etfSmc.bias)) {
                                    alignedSymbols.add(inst.symbol)
                                }

                                val e = marketService.fetchCandles(inst, cfg.entryTf, 160).getOrNull()
                                if (e == null) {
                                    scanErrors.incrementAndGet()
                                    return@withPermit null
                                }
                                val eClosed = e.filter { it.closed }.ifEmpty { e.dropLast(1) }
                                val cetfSmc = SmcEngine.analyze(inst.symbol, cfg.entryTf.code, eClosed, lastSmcConfig, now, sessionLevels)
                                val res = MtfEngine.analyze(
                                    inst.symbol, cfg, dtfSmc, etfSmc, cetfSmc,
                                    quote = quotesSnapshot[inst.symbol]
                                )
                                Triple(ScannerRow(inst, quotesSnapshot[inst.symbol], res), sessionLevels, res)
                            }
                        }
                    }.awaitAll().filterNotNull()
                }
                val rows = scanned.map { it.first }
                val watchMap = _state.value.watchlistSignals.toMutableMap()
                val updatedSessions = _state.value.sessionLevelsBySymbol.toMutableMap()
                scanned.forEach { (_, sess, res) ->
                    updatedSessions[res.symbol] = sess
                    if (res.symbol in watched) watchMap[res.symbol] = res
                }

                var finalWatchlist = watched
                if (autoSendAlignedToWatchlist && alignedSymbols.isNotEmpty()) {
                    finalWatchlist = watched + alignedSymbols
                    preferencesStore.updateWatchlistSymbols(finalWatchlist)
                }

                val sorted = rows.sortedWith(
                    compareBy<ScannerRow>(
                        { it.mtf.tradePlan == null },
                        {
                            when (it.mtf.status) {
                                SetupStatus.CONFIRMED -> 0
                                SetupStatus.DEVELOPING -> 1
                                SetupStatus.WAITING -> 2
                                SetupStatus.INVALIDATED -> 3
                                SetupStatus.NO_TRADE -> 4
                            }
                        }
                    )
                )
                _state.update {
                    it.copy(
                        scannerRows = sorted,
                        watchlistSignals = watchMap,
                        sessionLevelsBySymbol = updatedSessions,
                        scannerLoading = false
                    )
                }

                // Always hand off the persisted watchlist to AI, including pairs added on earlier scans.
                if (autoSendAlignedToWatchlist && finalWatchlist.isNotEmpty()) {
                    runWatchlistAiScan(force = true, symbolsOverride = finalWatchlist)
                }
                if (scanErrors.get() > 0) {
                    _state.update { it.copy(mtfError = "Scanner partially completed: ${scanErrors.get()} pair(s) had missing timeframe data.") }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                _state.update { it.copy(mtfError = "Market scanner failed: ${e.message ?: "unknown error"}") }
            } finally {
                _state.update { it.copy(scannerLoading = false) }
            }
        }
    }

    fun runAiAnalysis(compareAll: Boolean = false) {
        val mtf = _state.value.mtfResult
        if (mtf == null) {
            _state.update { it.copy(aiError = "Run Multi-Timeframe analysis on a live instrument first.") }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(aiRunning = true, aiError = null, aiResults = emptyList()) }
            val results = mutableListOf<AiProviderRunResult>()
            val liveQuote = _state.value.quotes[_state.value.selectedSymbol]
            val newsEvents = _state.value.calendarEvents
            val gemini = aiOrchestrator.analyzeWithGemini(mtf, quote = liveQuote, calendarEvents = newsEvents)
            results += gemini

            if (compareAll) {
                val configs = aiConfigs.value.filter { it.slot != AiProviderSlot.GEMINI && it.enabled }
                val keys = _state.value.sessionApiKeys
                configs.forEach { cfg ->
                    val key = keys[cfg.slot].orEmpty()
                    if (key.isNotBlank()) {
                        results += aiOrchestrator.analyzeWithTauric(cfg, key, mtf, quote = liveQuote, calendarEvents = newsEvents)
                    } else {
                        results += AiProviderRunResult(
                            slot = cfg.slot,
                            success = false,
                            error = "Session API key not entered for ${cfg.slot.displayName}."
                        )
                    }
                }
            }

            _state.update {
                it.copy(
                    aiRunning = false,
                    aiResults = results,
                    aiError = if (results.none { r -> r.success }) results.firstOrNull()?.error else null
                )
            }
        }
    }

    fun sendChatMessage(question: String) {
        val smc = _state.value.smcResult ?: return
        val trimmed = question.trim()
        if (trimmed.isEmpty() || _state.value.chatStreaming) return
        val now = System.currentTimeMillis()
        val userMsg = AiChatMessage("u_$now", fromUser = true, text = trimmed, timestampMs = now)
        val placeholderId = "m_$now"
        val modelMsg = AiChatMessage(placeholderId, fromUser = false, text = "Analyzing chart evidence...", timestampMs = now)
        val priorHistory = _state.value.chatMessages.map { it.fromUser to it.text }

        _state.update {
            it.copy(
                chatMessages = it.chatMessages + userMsg + modelMsg,
                chatStreaming = true
            )
        }

        viewModelScope.launch {
            val res = aiOrchestrator.askChartQuestion(
                question = trimmed,
                smcContext = smc,
                mtfContext = _state.value.mtfResult,
                history = priorHistory,
                quote = _state.value.quotes[_state.value.selectedSymbol],
                calendarEvents = _state.value.calendarEvents,
                directionSmcContext = _state.value.directionSmcResult,
                onStreamChunk = { partial ->
                    _state.update { st ->
                        st.copy(chatMessages = st.chatMessages.map {
                            if (it.id == placeholderId) it.copy(text = partial) else it
                        })
                    }
                }
            )
            res.onFailure { err ->
                _state.update { st ->
                    st.copy(
                        chatMessages = st.chatMessages.map {
                            if (it.id == placeholderId) it.copy(text = "Error: ${err.localizedMessage ?: "Failed to query Gemini"}") else it
                        },
                        chatStreaming = false
                    )
                }
            }.onSuccess { finalText ->
                _state.update { st ->
                    st.copy(
                        chatMessages = st.chatMessages.map {
                            if (it.id == placeholderId) it.copy(text = finalText) else it
                        },
                        chatStreaming = false
                    )
                }
            }
        }
    }

    private fun evaluateLifecycles(quotes: Map<String, MarketQuote>) {
        if (!preferences.value.notificationsEnabled) return
        val watched = preferences.value.watchlistSymbols
        if (watched.isEmpty()) return

        _state.value.watchlistSignals.forEach { (sym, mtf) ->
            if (sym !in watched) return@forEach
            val plan = mtf.tradePlan ?: return@forEach
            val live = quotes[sym]?.price ?: return@forEach
            val baseFp = "${sym}_${plan.direction.name}_${FormatUtils.formatPrice(plan.entryMid, sym)}"
            val isFilled = baseFp in filledFingerprints
            val tp1Done = baseFp in tp1HitFingerprints
            val milestone = TradeLifecycleEngine.evaluateStatefulMilestone(
                plan = plan,
                livePrice = live,
                entryFilled = isFilled,
                tp1AlreadyHit = tp1Done
            ) ?: return@forEach
            var changed = false
            when (milestone) {
                SignalMilestone.ENTRY_TRIGGERED -> changed = filledFingerprints.add(baseFp)
                SignalMilestone.TP1_HIT -> changed = tp1HitFingerprints.add(baseFp)
                else -> Unit
            }
            if (filledFingerprints.size > 200) filledFingerprints.clear()
            if (tp1HitFingerprints.size > 200) tp1HitFingerprints.clear()
            val fp = "${baseFp}_${milestone.name}"
            if (notifiedMilestones.add(fp)) {
                if (notifiedMilestones.size > 200) notifiedMilestones.clear()
                persistLifecycleState()
                _lifecycleEvents.tryEmit(LifecycleNotificationEvent(sym, milestone, live, plan))
            } else if (changed) {
                persistLifecycleState()
            }
        }

        // Also track lifecycle transitions for approved AI-generated 3-TF SMC signals (Watchlist + Open Chart Key #1)
        val now = System.currentTimeMillis()
        val store = aiSignalStore
        val historySnapshot = store?.loadHistory()?.ifEmpty { _state.value.aiSmcHistory } ?: _state.value.aiSmcHistory
        var updatedHistory = historySnapshot
        var anyHistoryUpdated = false
        if (historySnapshot.isNotEmpty()) {
            updatedHistory = historySnapshot.map { snap ->
                if (!snap.isApprovedAiSignal) return@map snap
                val live = quotes[snap.symbol]?.price ?: return@map snap
                val next = AiSafetyValidator.evaluateLifecycleTransition(snap, live, now) ?: return@map snap
                anyHistoryUpdated = true
                store?.updateLifecycle(snap.id, next, live, now)
                val shouldNotify = store?.markLifecycleNotificationSent(snap.id, next) ?: true
                if (shouldNotify) {
                    _aiLifecycleEvents.tryEmit(AiLifecycleAlertEvent(snap, next, live))
                }
                snap.copy(lifecycleStatus = next, lastOutcomePrice = live, lastOutcomeAtMs = now)
            }
        }

        if (anyHistoryUpdated) {
            val updatedMap = updatedHistory.groupBy { it.symbol.uppercase() }
                .mapValues { it.value.maxBy { s -> s.generatedAtMs } }
            _state.update { st ->
                st.copy(
                    aiSmcHistory = updatedHistory,
                    aiSmcSnapshotsBySymbol = updatedMap
                )
            }
        }
    }

    fun setUserScope(uid: String?) {
        val clean = uid?.takeIf { it.isNotBlank() } ?: "guest"
        if (clean == currentUserScopeId && aiSignalStore != null) return
        currentUserScopeId = clean
        aiSignalStore = appCtx?.let { AiSignalStore(it, clean) }
        reloadAiStoreState()
    }

    private fun reloadAiStoreState() {
        val store = aiSignalStore ?: return
        val history = store.loadHistory()
        val latestBySym = store.loadLatestBySymbol()
        val openLatestBySym = store.loadLatestOpenChartBySymbol()
        // Preserve candle-grounded drawings regardless of which provider generated them.
        // The legacy drawingsGeneratedByKey2 flag is retained for stored-data compatibility only.
        val sanitizedOpenLatest = openLatestBySym
        val approvedCount = history.count { it.isApprovedAiSignal }
        val rejectedCount = history.count { it.decision.isActionable && !it.safetyValidation.approved }
        _state.update { st ->
            st.copy(
                aiSmcHistory = history,
                aiSmcSnapshotsBySymbol = latestBySym,
                openChartSnapshotsBySymbol = sanitizedOpenLatest,
                aiSmcSnapshot = sanitizedOpenLatest[st.selectedSymbol.uppercase()],
                autoMonitorStatus = st.autoMonitorStatus.copy(
                    detectedSetupsCount = history.count { it.decision.isActionable },
                    approvedSignalsCount = approvedCount,
                    rejectedSetupsCount = rejectedCount
                )
            )
        }
    }

    private fun refreshActiveAnnotationsOnCandleClose(symbol: String, closedCandle: Candle?) {
        val c = closedCandle ?: return
        val key = symbol.uppercase()
        val refreshList: (List<com.example.data.model.AiChartAnnotation>) -> List<com.example.data.model.AiChartAnnotation> = { list ->
            list.map { AiSafetyValidator.refreshAnnotationStatus(it, c.close, c.high, c.low) }
        }
        _state.value.openChartSnapshotsBySymbol[key]?.let { openSnap ->
            if (openSnap.allAnnotations.isNotEmpty()) {
                val updatedOpen = openSnap.copy(
                    dtf = openSnap.dtf.copy(annotations = refreshList(openSnap.dtf.annotations)),
                    etf = openSnap.etf.copy(annotations = refreshList(openSnap.etf.annotations)),
                    cetf = openSnap.cetf.copy(annotations = refreshList(openSnap.cetf.annotations))
                )
                if (updatedOpen != openSnap) {
                    aiSignalStore?.saveOpenChartSnapshot(updatedOpen)
                    _state.update { st ->
                        st.copy(
                            openChartSnapshotsBySymbol = st.openChartSnapshotsBySymbol + (key to updatedOpen),
                            aiSmcSnapshot = if (st.selectedSymbol.uppercase() == key) updatedOpen else st.aiSmcSnapshot
                        )
                    }
                }
            }
        }
        val snap = _state.value.aiSmcSnapshotsBySymbol[key] ?: return
        val updatedSnap = snap.copy(
            dtf = snap.dtf.copy(annotations = refreshList(snap.dtf.annotations)),
            etf = snap.etf.copy(annotations = refreshList(snap.etf.annotations)),
            cetf = snap.cetf.copy(annotations = refreshList(snap.cetf.annotations))
        )
        if (updatedSnap != snap) {
            aiSignalStore?.saveSnapshot(updatedSnap)
            _state.update { st ->
                val newMap = st.aiSmcSnapshotsBySymbol + (key to updatedSnap)
                val newHist = st.aiSmcHistory.map { if (it.id == updatedSnap.id) updatedSnap else it }
                st.copy(
                    aiSmcSnapshotsBySymbol = newMap,
                    aiSmcHistory = newHist
                )
            }
        }
    }

    /**
     * Automatically triggered whenever the user opens a trading pair's chart on [ChartScreen]
     * or switches pairs while viewing the chart. Deduplicated via closed-candle fingerprint
     * and completely independent from [runWatchlistAiScan].
     */
    fun onChartOpened(symbol: String) {
        val clean = symbol.trim().uppercase()
        if (clean.isBlank()) return
        runOpenChartAiAnalysis(symbol = clean, force = false)
    }

    /**
     * Runs the PRIMARY Gemini-powered three-timeframe SMC engine (DTF -> ETF -> CETF)
     * for the currently open chart (or explicit symbol).
     * Never blocks or cancels the independent watchlist scanner.
     */
    fun runAiSmcAnalysis(force: Boolean = false, symbol: String? = null) {
        runOpenChartAiAnalysis(symbol = symbol ?: _state.value.selectedSymbol, force = force)
    }

    fun runOpenChartAiAnalysis(symbol: String, force: Boolean = false) {
        val targetSym = symbol.trim().uppercase()
        val inst = SupportedInstruments.bySymbol(targetSym)
        val cfg = _state.value.mtfConfig.copy(minRiskReward = preferences.value.minRiskReward)
        if (!MtfEngine.isValidHierarchy(cfg)) {
            _state.update {
                it.copy(
                    aiSmcError = "Timeframes must be ordered strictly: DTF > ETF > CETF.",
                    openChartAiSymbol = targetSym,
                    openChartAiStatus = "Invalid TF hierarchy"
                )
            }
            return
        }
        if (inst.provider != ProviderType.BINANCE_PUBLIC &&
            inst.provider != ProviderType.OANDA_PROXY &&
            inst.provider != ProviderType.DERIV_PUBLIC
        ) {
            _state.update {
                it.copy(
                    aiSmcError = "${inst.symbol} requires intraday candles for 3-TF AI SMC analysis.",
                    openChartAiSymbol = targetSym,
                    openChartAiStatus = "Unsupported feed"
                )
            }
            return
        }

        if (!force && openChartAiJob?.isActive == true && _state.value.openChartAiSymbol == targetSym) return
        if (force && _state.value.openChartAiSymbol == targetSym) openChartAiJob?.cancel()

        openChartAiJob = viewModelScope.launch {
            _state.update {
                it.copy(
                    aiSmcRunning = true,
                    aiSmcError = null,
                    openChartDrawingsError = null,
                    openChartDrawingsOmittedCount = 0,
                    openChartAiSymbol = targetSym,
                    openChartAiStatus = "Analyzing $targetSym with SMC Engine…"
                )
            }

            val dtfRes = marketService.fetchCandles(inst, cfg.directionTf, limit = 160)
            val etfRes = marketService.fetchCandles(inst, cfg.middleTf, limit = 160)
            val cetfRes = marketService.fetchCandles(inst, cfg.entryTf, limit = 160)
            val fetchErr = dtfRes.exceptionOrNull() ?: etfRes.exceptionOrNull() ?: cetfRes.exceptionOrNull()
            if (fetchErr != null) {
                _state.update {
                    it.copy(
                        aiSmcRunning = false,
                        aiSmcError = fetchErr.localizedMessage ?: "Failed to load DTF/ETF/CETF candles.",
                        openChartAiStatus = "Candle feed error"
                    )
                }
                return@launch
            }

            val dtfCandles = dtfRes.getOrThrow()
            val etfCandles = etfRes.getOrThrow()
            val cetfCandles = cetfRes.getOrThrow()
            val dtfClosed = dtfCandles.filter { it.closed }.ifEmpty { dtfCandles.dropLast(1) }
            val etfClosed = etfCandles.filter { it.closed }.ifEmpty { etfCandles.dropLast(1) }
            val cetfClosed = cetfCandles.filter { it.closed }.ifEmpty { cetfCandles.dropLast(1) }

            val fp = GeminiSmcEngine.buildCandleCloseFingerprint(inst.symbol, cfg, dtfClosed, etfClosed, cetfClosed)
            val lastOpenFp = openChartCandleFingerprints[inst.symbol] ?: aiSignalStore?.getLastOpenChartCandleFingerprint(inst.symbol)
            val cachedOpenSnap = _state.value.openChartSnapshotsBySymbol[targetSym]
                ?: aiSignalStore?.loadLatestOpenChartBySymbol()?.get(targetSym)

            val cacheUsesGeminiPrimaryFlow = cachedOpenSnap?.providerLabel?.startsWith("Open Chart · ") == true
            val needsFreshAnalysis = force || lastOpenFp != fp || cachedOpenSnap == null || !cacheUsesGeminiPrimaryFlow
            var analysisSnap: AiSmcAnalysisSnapshot = if (!needsFreshAnalysis) {
                cachedOpenSnap!!
            } else {
                val now = System.currentTimeMillis()
                val recentFps = aiSignalStore?.getRecentApprovedFingerprints().orEmpty()
                val primaryResult = geminiSmcEngine.analyzeThreeTimeframes(
                    symbol = inst.symbol,
                    config = cfg,
                    dtfCandles = dtfCandles,
                    etfCandles = etfCandles,
                    cetfCandles = cetfCandles,
                    quote = _state.value.quotes[inst.symbol],
                    calendarEvents = _state.value.calendarEvents,
                    recentApprovedFingerprints = recentFps,
                    nowMs = now
                )
                var selected: AiSmcAnalysisSnapshot? = primaryResult.getOrNull()
                var providerStatus = "Main Gemini"
                var drawingsError: String? = null

                // User-provided keys are sequential backups for the SAME SMC engine.
                val backups = listOf(
                    GeminiJobRole.CHART_ANALYSIS to "Gemini Backup #1",
                    GeminiJobRole.CHART_DRAWINGS to "Gemini Backup #2"
                )
                for ((role, label) in backups) {
                    if (selected != null) break
                    val backup = geminiKeyStore?.load(role) ?: continue
                    if (backup.apiKey.isBlank()) continue
                    val backupResult = geminiDirectClient.analyzeOpenChart(
                        apiKey = backup.apiKey,
                        modelId = backup.modelId,
                        symbol = inst.symbol,
                        config = cfg,
                        dtfCandles = dtfCandles,
                        etfCandles = etfCandles,
                        cetfCandles = cetfCandles,
                        quote = _state.value.quotes[inst.symbol],
                        calendarEvents = _state.value.calendarEvents,
                        recentApprovedFingerprints = recentFps,
                        nowMs = now
                    )
                    val backupSnapshot = backupResult.getOrNull() ?: continue
                    // A backup is successful only when the same key completes BOTH analysis and drawings.
                    val drawingResult = geminiDirectClient.generateChartDrawings(
                        apiKey = backup.apiKey,
                        modelId = backup.modelId,
                        analysisSnapshot = backupSnapshot.copy(providerLabel = "Open Chart · $label"),
                        dtfCandles = dtfCandles,
                        etfCandles = etfCandles,
                        cetfCandles = cetfCandles
                    )
                    val drawings = drawingResult.getOrNull()
                    if (drawings == null) {
                        drawingsError = SecretRedactor.sanitize(
                            drawingResult.exceptionOrNull()?.localizedMessage
                                ?: "$label failed to generate grounded chart drawings.",
                            backup.apiKey
                        )
                        // Continue to the next backup; do not lock the workflow to an analysis-only provider.
                        continue
                    }
                    selected = GeminiDirectClient.mergeDrawingsIntoSnapshot(
                        backupSnapshot.copy(providerLabel = "Open Chart · $label"),
                        drawings
                    )
                    providerStatus = label
                    break
                }

                val resolved = selected ?: run {
                    val primaryError = primaryResult.exceptionOrNull()?.localizedMessage
                        ?: "Main Gemini and configured backup keys are unavailable."
                    val safeError = SecretRedactor.sanitize(primaryError)
                    _state.update {
                        it.copy(
                            aiSmcRunning = false,
                            aiSmcError = safeError,
                            openChartAiStatus = "Gemini unavailable"
                        )
                    }
                    return@launch
                }
                openChartCandleFingerprints[inst.symbol] = fp
                aiSignalStore?.setLastOpenChartCandleFingerprint(inst.symbol, fp)
                resolved.copy(providerLabel = "Open Chart · $providerStatus")
            }

            val drawingsError = if (analysisSnap.allAnnotations.isEmpty()) {
                "No grounded SMC annotations were returned. The chart will not display invented levels."
            } else null
            aiSignalStore?.saveOpenChartSnapshot(analysisSnap)
            val statusText = "${analysisSnap.providerLabel} · ${analysisSnap.decision.label} (${analysisSnap.allAnnotations.size} SMC marks)"
            val newHistory = aiSignalStore?.loadHistory() ?: _state.value.aiSmcHistory
            _state.update { st ->
                val newOpenMap = st.openChartSnapshotsBySymbol + (targetSym to analysisSnap)
                st.copy(
                    aiSmcRunning = false,
                    aiSmcError = null,
                    openChartDrawingsError = drawingsError,
                    openChartDrawingsOmittedCount = 0,
                    openChartAiStatus = statusText,
                    aiSmcSnapshot = if (st.selectedSymbol.uppercase() == targetSym) analysisSnap else st.aiSmcSnapshot,
                    openChartSnapshotsBySymbol = newOpenMap,
                    aiSmcHistory = newHistory
                )
            }
        }
    }

    /**
     * Independent Automatic AI Watchlist Scanner.
     * Scans EVERY active pair in the user's watchlist sequentially on closed DTF/ETF/CETF candles.
     * Never blocks or cancels [openChartAiJob], never silently substitutes deterministic signals.
     */
    fun runWatchlistAiScan(force: Boolean = false, symbolsOverride: Set<String>? = null) {
        val watched = (symbolsOverride ?: preferences.value.watchlistSymbols).toList()
        if (watched.isEmpty()) {
            _state.update {
                it.copy(
                    autoMonitorStatus = it.autoMonitorStatus.copy(
                        scanningNow = false,
                        monitoredSymbols = emptyList(),
                        geminiStatus = "Add watchlist pairs",
                        pairStatuses = emptyMap()
                    )
                )
            }
            return
        }
        val cfg = _state.value.mtfConfig.copy(minRiskReward = preferences.value.minRiskReward)
        if (!MtfEngine.isValidHierarchy(cfg)) {
            _state.update {
                it.copy(
                    autoMonitorStatus = it.autoMonitorStatus.copy(
                        scanningNow = false,
                        lastError = "Timeframes must be ordered strictly: DTF > ETF > CETF."
                    )
                )
            }
            return
        }
        if (!force && watchlistAiScanJob?.isActive == true) return
        if (force) {
            watchlistAiScanJob?.cancel()
            com.example.data.ai.AiCircuitBreaker.clear()
        } else {
            val activeCd = com.example.data.ai.AiCircuitBreaker.activeCooldown()
            if (activeCd != null) {
                val remSec = ((activeCd.untilMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(1L)
                _state.update { st ->
                    st.copy(
                        autoMonitorStatus = st.autoMonitorStatus.copy(
                            scanningNow = false,
                            cooldownRemainingSec = remSec,
                            geminiStatus = when {
                                activeCd.isAppCheckError -> "App Check cooldown (${remSec}s)"
                                "quota" in activeCd.reason.lowercase() || "429" in activeCd.reason.lowercase() || "rate limit" in activeCd.reason.lowercase() -> "Rate-limit cooldown (${remSec}s)"
                                else -> "Transport cooldown (${remSec}s)"
                            },
                            lastError = activeCd.reason,
                            pairStatuses = watched.associateWith { sym ->
                                com.example.data.model.WatchlistPairAiStatus(
                                    symbol = sym,
                                    state = com.example.data.model.WatchlistPairScanState.COOLDOWN,
                                    detail = "Retry in ${remSec}s",
                                    updatedAtMs = System.currentTimeMillis()
                                )
                            }
                        )
                    )
                }
                return
            }
        }

        watchlistAiScanJob = viewModelScope.launch {
            val nowStart = System.currentTimeMillis()
            val pairMap = _state.value.autoMonitorStatus.pairStatuses.filterKeys { it in watched }.toMutableMap()
            watched.forEach { sym ->
                pairMap.putIfAbsent(
                    sym,
                    com.example.data.model.WatchlistPairAiStatus(
                        symbol = sym,
                        state = com.example.data.model.WatchlistPairScanState.IDLE,
                        detail = "Queued",
                        updatedAtMs = nowStart
                    )
                )
            }
            _state.update { st ->
                st.copy(
                    autoMonitorStatus = st.autoMonitorStatus.copy(
                        scanningNow = true,
                        monitoredSymbols = watched,
                        geminiStatus = "Scanning ${watched.size} pairs…",
                        pairStatuses = pairMap.toMap()
                    )
                )
            }

            var analyzedCount = 0
            var approvedCount = 0
            var errorCount = 0
            var lastErr: String? = null
            var trippedCooldown = false
            val fxClosed = SessionEngine.isFxWeekendClosed(nowStart)

            for ((index, sym) in watched.withIndex()) {
                if (!isActive) break
                val cd = com.example.data.ai.AiCircuitBreaker.activeCooldown()
                val inst = SupportedInstruments.bySymbol(sym)
                val is24x7 = inst.assetClass == AssetClass.CRYPTO || inst.assetClass == AssetClass.DERIV
                if (fxClosed && !is24x7) {
                    pairMap[sym] = com.example.data.model.WatchlistPairAiStatus(
                        symbol = sym,
                        state = com.example.data.model.WatchlistPairScanState.SKIPPED,
                        detail = "FX weekend closed",
                        updatedAtMs = System.currentTimeMillis()
                    )
                    continue
                }

                pairMap[sym] = com.example.data.model.WatchlistPairAiStatus(
                    symbol = sym,
                    state = com.example.data.model.WatchlistPairScanState.SCANNING,
                    detail = "Checking ${cfg.directionTf.code}/${cfg.middleTf.code}/${cfg.entryTf.code}",
                    updatedAtMs = System.currentTimeMillis()
                )
                _state.update { st ->
                    st.copy(autoMonitorStatus = st.autoMonitorStatus.copy(pairStatuses = pairMap.toMap()))
                }

                val outcome = try {
                    executeThreeTfAiForSymbol(
                        sym = sym,
                        cfg = cfg,
                        force = force,
                        ignoreCooldown = force && index == 0
                    )
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (pairErr: Exception) {
                    AiSingleOutcome.Failure(pairErr.localizedMessage ?: "Pair scan error")
                }

                val nowItem = System.currentTimeMillis()
                when (outcome) {
                    is AiSingleOutcome.Skipped -> {
                        pairMap[sym] = com.example.data.model.WatchlistPairAiStatus(
                            symbol = sym,
                            state = if ("closed" in outcome.reason.lowercase() || "unchanged" in outcome.reason.lowercase()) {
                                com.example.data.model.WatchlistPairScanState.WAITING_CLOSE
                            } else {
                                com.example.data.model.WatchlistPairScanState.SKIPPED
                            },
                            decision = _state.value.aiSmcSnapshotsBySymbol[sym.uppercase()]?.decision,
                            detail = outcome.reason,
                            updatedAtMs = nowItem
                        )
                    }
                    is AiSingleOutcome.Success -> {
                        analyzedCount++
                        val snap = outcome.snapshot
                        if (snap.isApprovedAiSignal) approvedCount++
                        pairMap[sym] = com.example.data.model.WatchlistPairAiStatus(
                            symbol = sym,
                            state = if (snap.isApprovedAiSignal) {
                                com.example.data.model.WatchlistPairScanState.APPROVED
                            } else {
                                com.example.data.model.WatchlistPairScanState.ANALYZED
                            },
                            decision = snap.decision,
                            detail = if (snap.isApprovedAiSignal) "Approved ${snap.decision.label}" else snap.decision.label,
                            updatedAtMs = nowItem
                        )
                        val newHistory = aiSignalStore?.loadHistory() ?: _state.value.aiSmcHistory
                        val newMap = newHistory.groupBy { it.symbol.uppercase() }
                            .mapValues { it.value.maxBy { s -> s.generatedAtMs } }
                        _state.update { st ->
                            st.copy(
                                aiSmcHistory = newHistory,
                                aiSmcSnapshotsBySymbol = newMap
                            )
                        }
                    }
                    is AiSingleOutcome.Failure -> {
                        errorCount++
                        lastErr = outcome.message
                        val isCdNow = com.example.data.ai.AiCircuitBreaker.activeCooldown() != null
                        if (isCdNow) trippedCooldown = true
                        pairMap[sym] = com.example.data.model.WatchlistPairAiStatus(
                            symbol = sym,
                            state = if (isCdNow) {
                                com.example.data.model.WatchlistPairScanState.COOLDOWN
                            } else {
                                com.example.data.model.WatchlistPairScanState.ERROR
                            },
                            detail = outcome.message.take(60),
                            updatedAtMs = nowItem
                        )
                    }
                }
                if (!trippedCooldown && index < watched.lastIndex) {
                    delay(450L)
                }
            }

            val doneMs = System.currentTimeMillis()
            val cdRem = com.example.data.ai.AiCircuitBreaker.remainingCooldownMs(doneMs) / 1000L
            val hist = aiSignalStore?.loadHistory() ?: _state.value.aiSmcHistory
            val statusLabel = when {
                trippedCooldown || cdRem > 0L -> "Paused · Cooldown (${cdRem}s)"
                errorCount > 0 && analyzedCount == 0 -> "Unavailable (not AI approved)"
                analyzedCount > 0 -> "Scanned $analyzedCount (${approvedCount} new)"
                else -> "Up to date (awaiting close)"
            }
            _state.update { st ->
                st.copy(
                    autoMonitorStatus = st.autoMonitorStatus.copy(
                        scanningNow = false,
                        monitoredSymbols = watched,
                        geminiStatus = statusLabel,
                        lastAnalysisTimeMs = if (analyzedCount > 0) doneMs else st.autoMonitorStatus.lastAnalysisTimeMs,
                        lastCompletedScanMs = doneMs,
                        cooldownRemainingSec = cdRem,
                        detectedSetupsCount = hist.count { it.decision.isActionable },
                        approvedSignalsCount = hist.count { it.isApprovedAiSignal },
                        rejectedSetupsCount = hist.count { it.decision.isActionable && !it.safetyValidation.approved },
                        lastError = lastErr ?: if (analyzedCount > 0) null else st.autoMonitorStatus.lastError,
                        pairStatuses = pairMap.toMap()
                    )
                )
            }
        }
    }

    private sealed class AiSingleOutcome {
        data class Skipped(val reason: String) : AiSingleOutcome()
        data class Success(val snapshot: AiSmcAnalysisSnapshot) : AiSingleOutcome()
        data class Failure(val message: String) : AiSingleOutcome()
    }

    private suspend fun executeThreeTfAiForSymbol(
        sym: String,
        cfg: MtfConfig,
        force: Boolean,
        ignoreCooldown: Boolean
    ): AiSingleOutcome {
        val inst = SupportedInstruments.bySymbol(sym)
        if (inst.provider != ProviderType.BINANCE_PUBLIC &&
            inst.provider != ProviderType.OANDA_PROXY &&
            inst.provider != ProviderType.DERIV_PUBLIC
        ) {
            return AiSingleOutcome.Skipped("Unsupported intraday feed")
        }

        val dtfRes = marketService.fetchCandles(inst, cfg.directionTf, limit = 160)
        val etfRes = marketService.fetchCandles(inst, cfg.middleTf, limit = 160)
        val cetfRes = marketService.fetchCandles(inst, cfg.entryTf, limit = 160)
        val fetchErr = dtfRes.exceptionOrNull() ?: etfRes.exceptionOrNull() ?: cetfRes.exceptionOrNull()
        if (fetchErr != null) {
            return AiSingleOutcome.Failure(fetchErr.localizedMessage ?: "Failed to load DTF/ETF/CETF candles.")
        }

        val dtfCandles = dtfRes.getOrThrow()
        val etfCandles = etfRes.getOrThrow()
        val cetfCandles = cetfRes.getOrThrow()
        val dtfClosed = dtfCandles.filter { it.closed }.ifEmpty { dtfCandles.dropLast(1) }
        val etfClosed = etfCandles.filter { it.closed }.ifEmpty { etfCandles.dropLast(1) }
        val cetfClosed = cetfCandles.filter { it.closed }.ifEmpty { cetfCandles.dropLast(1) }

        val fp = GeminiSmcEngine.buildCandleCloseFingerprint(inst.symbol, cfg, dtfClosed, etfClosed, cetfClosed)
        val lastFp = aiCandleFingerprints[inst.symbol] ?: aiSignalStore?.getLastCandleFingerprint(inst.symbol)
        if (!force && lastFp == fp) {
            return AiSingleOutcome.Skipped("Up to date (candle unchanged)")
        }

        val now = System.currentTimeMillis()
        val sessionLevels = mergeSessionLevels(dtfCandles, etfCandles, now)
        // Diagnostic-only legacy comparison — never has decision authority
        val legacyDiag = runCatching {
            MtfEngine.analyze(
                inst.symbol,
                cfg,
                SmcEngine.analyze(inst.symbol, cfg.directionTf.code, dtfCandles, lastSmcConfig, now, sessionLevels),
                SmcEngine.analyze(inst.symbol, cfg.middleTf.code, etfCandles, lastSmcConfig, now, sessionLevels),
                SmcEngine.analyze(inst.symbol, cfg.entryTf.code, cetfCandles, lastSmcConfig, now, sessionLevels),
                quote = _state.value.quotes[inst.symbol]
            )
        }.getOrNull()

        val recentFps = aiSignalStore?.getRecentApprovedFingerprints().orEmpty()
        val key1 = geminiKeyStore?.load(GeminiJobRole.CHART_ANALYSIS)
        val key2 = geminiKeyStore?.load(GeminiJobRole.CHART_DRAWINGS)

        var snapshot: AiSmcAnalysisSnapshot? = null

        // Tier 1: Try Keyless Firebase AI Logic if not in cooldown
        val activeCd = com.example.data.ai.AiCircuitBreaker.activeCooldown(now)
        if (activeCd == null || ignoreCooldown) {
            val primaryRes = geminiSmcEngine.analyzeThreeTimeframes(
                symbol = inst.symbol,
                config = cfg,
                dtfCandles = dtfCandles,
                etfCandles = etfCandles,
                cetfCandles = cetfCandles,
                quote = _state.value.quotes[inst.symbol],
                calendarEvents = _state.value.calendarEvents,
                recentApprovedFingerprints = recentFps,
                deterministicComparison = legacyDiag,
                nowMs = now,
                ignoreCooldown = ignoreCooldown
            )
            snapshot = primaryRes.getOrNull()
        }

        var selectedBackup: CustomGeminiConfig? = null
        var selectedBackupLabel: String? = null

        // Each backup must complete analysis AND candle-grounded drawings before it is accepted.
        // If either stage fails, the next key takes over the entire workflow.
        val backupCandidates = listOfNotNull(
            key1?.takeIf { it.apiKey.isNotBlank() }?.let { it to "Gemini Backup #1" },
            key2?.takeIf { it.apiKey.isNotBlank() }?.let { it to "Gemini Backup #2" }
        )
        if (snapshot == null) {
            for ((backup, label) in backupCandidates) {
                val analysisResult = geminiDirectClient.analyzeWatchlistSignal(
                    apiKey = backup.apiKey,
                    modelId = backup.modelId,
                    symbol = inst.symbol,
                    config = cfg,
                    dtfCandles = dtfCandles,
                    etfCandles = etfCandles,
                    cetfCandles = cetfCandles,
                    quote = _state.value.quotes[inst.symbol],
                    calendarEvents = _state.value.calendarEvents,
                    recentApprovedFingerprints = recentFps,
                    deterministicComparison = legacyDiag,
                    nowMs = now
                )
                val backupAnalysis = analysisResult.getOrNull() ?: continue
                val drawingResult = geminiDirectClient.generateChartDrawings(
                    apiKey = backup.apiKey,
                    modelId = backup.modelId,
                    analysisSnapshot = backupAnalysis,
                    dtfCandles = dtfCandles,
                    etfCandles = etfCandles,
                    cetfCandles = cetfCandles
                )
                val drawings = drawingResult.getOrNull() ?: continue
                snapshot = GeminiDirectClient.mergeDrawingsIntoSnapshot(backupAnalysis, drawings)
                    .copy(providerLabel = "Automatic Scanner · $label")
                selectedBackup = backup
                selectedBackupLabel = label
                break
            }
        }

        // If every Gemini provider fails, retain only a diagnostic WAIT/NO-TRADE result.
        // It cannot authorize a signal or replace the Gemini analysis engine.
        val finalSnap = snapshot ?: AlgorithmicSmcEngine.analyzeWatchlistConfirmation(
            symbol = inst.symbol,
            config = cfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = cetfCandles,
            quote = _state.value.quotes[inst.symbol],
            nowMs = now
        )

        // Algorithmic fallback is diagnostic only. Do not mark its candle as
        // analyzed by Gemini, so the next scan can retry the AI providers.
        if (finalSnap.isAiGenerated) {
            aiCandleFingerprints[inst.symbol] = fp
            aiSignalStore?.setLastCandleFingerprint(inst.symbol, fp)
        }
        aiSignalStore?.saveSnapshot(finalSnap)
        val plan = finalSnap.signalPlan
        if (finalSnap.isApprovedAiSignal && plan != null) {
            val sigFp = AiSafetyValidator.buildSignalFingerprint(
                finalSnap.symbol, plan.direction, plan.entryMid, plan.stopLoss, plan.takeProfit1
            )
            aiSignalStore?.addApprovedFingerprint(sigFp)
            val shouldNotify = aiSignalStore?.markSignalNotificationSent(sigFp) ?: true
            if (shouldNotify && preferences.value.notificationsEnabled) {
                _aiSignalEvents.tryEmit(finalSnap)
            }
        }
        return AiSingleOutcome.Success(finalSnap)
    }

    fun fetchNews(forceRefresh: Boolean = false) {
        viewModelScope.launch {
            _state.update { it.copy(newsLoading = true, newsError = null) }
            val res = marketService.fetchPublicMacroNews(forceRefresh)
            res.onSuccess { articles ->
                _state.update { it.copy(news = articles, newsLoading = false) }
            }.onFailure { err ->
                _state.update {
                    it.copy(
                        newsLoading = false,
                        newsError = "Public macro feed unreachable: ${err.localizedMessage ?: "offline"}"
                    )
                }
            }
        }
    }

    fun fetchEconomicCalendar(forceRefresh: Boolean = false) {
        viewModelScope.launch {
            _state.update { it.copy(calendarLoading = true, calendarError = null) }
            val res = marketService.fetchEconomicCalendar(forceRefresh)
            res.onSuccess { events ->
                _state.update { it.copy(calendarEvents = events, calendarLoading = false) }
            }.onFailure { err ->
                _state.update {
                    it.copy(
                        calendarLoading = false,
                        calendarError = "Economic calendar unreachable: ${err.localizedMessage ?: "offline"}"
                    )
                }
            }
        }
    }

    fun updateOverlays(overlays: ChartOverlaySettings) {
        viewModelScope.launch { preferencesStore.updateOverlays(overlays) }
    }

    fun updateSmcConfig(extBars: Int, intBars: Int, method: BreakMethod) {
        lastSmcConfig = SmcConfig(
            externalLeftBars = extBars,
            externalRightBars = extBars,
            internalLeftBars = intBars,
            internalRightBars = intBars,
            breakMethod = method
        )
        viewModelScope.launch { preferencesStore.updateSmcConfig(extBars, intBars, method) }
        val candles = _state.value.candles
        val dirCandles = _state.value.directionCandles
        val sym = _state.value.selectedSymbol
        val quote = _state.value.quotes[sym]

        val rawEntrySess = if (candles.isNotEmpty()) SessionEngine.computeSessionLevels(candles) else _state.value.sessionLevels
        val rawDirSess = if (dirCandles.isNotEmpty()) SessionEngine.computeSessionLevels(dirCandles) else _state.value.directionSessionLevels
        val combinedSess = mergeTwoSessionLevels(rawDirSess, rawEntrySess)

        val entrySmc = if (candles.isNotEmpty()) {
            SmcEngine.analyze(sym, _state.value.selectedTimeframe.code, candles, lastSmcConfig, sessionLevels = combinedSess)
        } else _state.value.smcResult
        val chartPlan = if (entrySmc != null) {
            MtfEngine.buildChartTradePlan(
                symbol = sym,
                smc = entrySmc,
                quote = quote,
                minRiskReward = preferences.value.minRiskReward
            )
        } else _state.value.chartSignalPlan

        val dirSmc = if (dirCandles.isNotEmpty()) {
            SmcEngine.analyze(sym, _state.value.directionTimeframe.code, dirCandles, lastSmcConfig, sessionLevels = combinedSess)
        } else _state.value.directionSmcResult

        _state.update {
            it.copy(
                smcResult = entrySmc,
                chartSignalPlan = chartPlan,
                sessionLevels = combinedSess,
                directionSmcResult = dirSmc,
                directionSessionLevels = combinedSess,
                sessionLevelsBySymbol = it.sessionLevelsBySymbol + (sym to combinedSess)
            )
        }
    }

    fun updateTimezone(tzId: String) {
        viewModelScope.launch { preferencesStore.setTimezone(tzId) }
    }

    fun updateRiskDefaults(balance: Double, riskPct: Double, minRr: Double) {
        val clampedMinRr = minRr.coerceIn(0.5, 20.0)
        viewModelScope.launch { preferencesStore.setRiskDefaults(balance, riskPct, clampedMinRr) }
        val cur = _state.value
        val updatedPlan = cur.smcResult?.let { entrySmc ->
            MtfEngine.buildChartTradePlan(
                symbol = cur.selectedSymbol,
                smc = entrySmc,
                quote = cur.quotes[cur.selectedSymbol],
                minRiskReward = clampedMinRr
            )
        }
        _state.update {
            it.copy(
                mtfConfig = it.mtfConfig.copy(minRiskReward = clampedMinRr),
                chartSignalPlan = updatedPlan
            )
        }
        if (cur.candles.isNotEmpty() || cur.mtfResult != null) {
            runMtfAnalysis()
        }
    }

    fun updateNotificationsEnabled(enabled: Boolean) {
        viewModelScope.launch { preferencesStore.setNotificationsEnabled(enabled) }
    }

    fun updateBackgroundMonitorEnabled(enabled: Boolean) {
        viewModelScope.launch { preferencesStore.setBackgroundMonitorEnabled(enabled) }
    }

    fun updateAutoAiMonitorEnabled(enabled: Boolean) {
        viewModelScope.launch { preferencesStore.setAutoAiMonitorEnabled(enabled) }
        _state.update { it.copy(autoMonitorStatus = it.autoMonitorStatus.copy(enabled = enabled)) }
    }

    fun saveTauricProvider(slot: AiProviderSlot, baseUrl: String, modelId: String, sessionKey: String, enabled: Boolean) {
        viewModelScope.launch {
            preferencesStore.saveTauricEndpoint(slot, baseUrl, modelId, enabled)
        }
        _state.update {
            it.copy(sessionApiKeys = it.sessionApiKeys + (slot to sessionKey.trim()))
        }
    }

    fun saveGuestDrawing(drawing: SavedDrawing) {
        viewModelScope.launch { preferencesStore.saveGuestDrawing(drawing) }
    }

    fun deleteGuestDrawing(drawingId: String) {
        viewModelScope.launch { preferencesStore.deleteGuestDrawing(drawingId) }
    }

    fun saveGuestTrade(trade: com.example.data.model.JournalTrade) {
        viewModelScope.launch { preferencesStore.saveGuestTrade(trade) }
    }

    fun updateGuestTrade(tradeId: String, updates: Map<String, Any?>) {
        viewModelScope.launch { preferencesStore.updateGuestTrade(tradeId, updates) }
    }

    fun deleteGuestTrade(tradeId: String) {
        viewModelScope.launch { preferencesStore.deleteGuestTrade(tradeId) }
    }

    fun saveGuestAlert(alert: com.example.data.model.PriceAlert) {
        viewModelScope.launch { preferencesStore.saveGuestAlert(alert) }
    }

    fun toggleGuestAlert(alert: com.example.data.model.PriceAlert) {
        val next = if (alert.status == "ACTIVE") "PAUSED" else "ACTIVE"
        if (next == "ACTIVE") triggeredGuestAlertIds.remove(alert.id)
        viewModelScope.launch { preferencesStore.updateGuestAlert(alert.id, mapOf("status" to next)) }
    }

    fun deleteGuestAlert(alertId: String) {
        triggeredGuestAlertIds.remove(alertId)
        viewModelScope.launch { preferencesStore.deleteGuestAlert(alertId) }
    }

    fun saveGuestAnalysis(analysis: com.example.data.model.SavedAnalysis) {
        viewModelScope.launch { preferencesStore.saveGuestAnalysis(analysis) }
    }

    fun deleteGuestAnalysis(analysisId: String) {
        viewModelScope.launch { preferencesStore.deleteGuestAnalysis(analysisId) }
    }

    suspend fun readGuestMigrationSnapshot(): GuestMigrationSnapshot {
        return GuestMigrationSnapshot(
            trades = preferencesStore.guestTradesFlow.first(),
            alerts = preferencesStore.guestAlertsFlow.first(),
            drawings = preferencesStore.guestDrawingsFlow.first(),
            analyses = preferencesStore.guestAnalysesFlow.first()
        )
    }

    suspend fun clearMigratedGuestData(
        clearTrades: Boolean,
        clearAlerts: Boolean,
        clearDrawings: Boolean,
        clearAnalyses: Boolean
    ) {
        preferencesStore.clearGuestData(
            clearTrades = clearTrades,
            clearAlerts = clearAlerts,
            clearDrawings = clearDrawings,
            clearAnalyses = clearAnalyses
        )
    }

    fun evaluateGuestAlerts(
        notificationsEnabled: Boolean,
        onTriggered: (PriceAlertTriggerEvent) -> Unit
    ) {
        val quotes = _state.value.quotes
        val sessMap = _state.value.sessionLevelsBySymbol
        val now = System.currentTimeMillis()
        guestAlerts.value
            .filter { it.status == "ACTIVE" && it.id.isNotBlank() && it.id !in triggeredGuestAlertIds }
            .forEach { alert ->
                val eval = TradeLifecycleEngine.evaluatePriceAlert(
                    alert = alert,
                    quote = quotes[alert.symbol],
                    sessionLevels = sessMap[alert.symbol]
                ) ?: return@forEach
                triggeredGuestAlertIds.add(alert.id)
                viewModelScope.launch {
                    preferencesStore.updateGuestAlert(
                        alert.id,
                        mapOf("status" to "TRIGGERED", "lastTriggeredAtMs" to now, "triggerPrice" to eval.livePrice)
                    )
                }
                if (notificationsEnabled) {
                    onTriggered(PriceAlertTriggerEvent(alert.symbol, eval.title, eval.message))
                }
            }
    }

    private fun syncOandaCredentialState() {
        val creds = marketService.oandaDirectClient.currentCredentials()
        val maskedAcct = creds?.accountId?.let { id ->
            if (id.length > 6) "••••${id.takeLast(4)}" else "••••"
        }.orEmpty()
        val maskedTok = creds?.apiToken?.let { FormatUtils.maskApiKey(it) }.orEmpty()
        _state.update {
            it.copy(
                oandaDirectConfigured = creds != null,
                oandaEnvironment = creds?.environment ?: "practice",
                oandaMaskedAccount = maskedAcct,
                oandaMaskedToken = maskedTok,
                backendConfigured = marketService.providerRouter.isOandaConfigured()
            )
        }
    }

    fun saveAndTestOandaCredentials(apiToken: String, accountId: String, environment: String) {
        val cleanTok = apiToken.trim()
        val cleanAcct = accountId.trim()
        val env = if (environment.equals("live", ignoreCase = true)) "live" else "practice"
        if (cleanTok.isEmpty() || cleanAcct.isEmpty()) {
            _state.update { it.copy(oandaError = "Enter both OANDA Account ID and API Token.", oandaStatusMessage = null) }
            return
        }
        val store = marketService.oandaCredentialStore
        if (store == null) {
            _state.update { it.copy(oandaError = "Secure device storage unavailable.", oandaStatusMessage = null) }
            return
        }
        _state.update { it.copy(oandaTesting = true, oandaError = null, oandaStatusMessage = "Testing OANDA connection…") }
        viewModelScope.launch {
            val testRes = marketService.oandaDirectClient.testConnection(cleanTok, cleanAcct, env)
            testRes.onSuccess { count ->
                val saved = store.save(cleanTok, cleanAcct, env)
                if (saved) {
                    syncOandaCredentialState()
                    _state.update {
                        it.copy(
                            oandaTesting = false,
                            oandaError = null,
                            oandaStatusMessage = "Connected to OANDA ($env) · $count instruments verified. Saved encrypted on this device."
                        )
                    }
                    refreshQuotes()
                    loadSelectedChart(force = true)
                } else {
                    _state.update {
                        it.copy(
                            oandaTesting = false,
                            oandaError = "Connected, but Android Keystore could not save encrypted credentials.",
                            oandaStatusMessage = null
                        )
                    }
                }
            }.onFailure { err ->
                _state.update {
                    it.copy(
                        oandaTesting = false,
                        oandaError = err.localizedMessage ?: "OANDA connection test failed.",
                        oandaStatusMessage = null
                    )
                }
            }
        }
    }

    private fun syncCustomGeminiKeyStates() {
        val store = geminiKeyStore ?: return
        _state.update {
            it.copy(
                chartAnalysisKeyState = store.toUiState(GeminiJobRole.CHART_ANALYSIS),
                chartDrawingsKeyState = store.toUiState(GeminiJobRole.CHART_DRAWINGS)
            )
        }
    }

    private fun updateCustomGeminiUiState(role: GeminiJobRole, transform: (CustomGeminiUiState) -> CustomGeminiUiState) {
        _state.update { st ->
            when (role) {
                GeminiJobRole.CHART_ANALYSIS -> st.copy(chartAnalysisKeyState = transform(st.chartAnalysisKeyState))
                GeminiJobRole.CHART_DRAWINGS -> st.copy(chartDrawingsKeyState = transform(st.chartDrawingsKeyState))
            }
        }
    }

    fun saveAndTestCustomGeminiKey(role: GeminiJobRole, apiKeyInput: String, modelId: String) {
        val store = geminiKeyStore
        if (store == null) {
            updateCustomGeminiUiState(role) {
                it.copy(
                    testing = false,
                    lastTestOk = false,
                    errorMessage = "Secure Android Keystore storage is unavailable on this device.",
                    statusMessage = null
                )
            }
            return
        }
        val cleanModel = GeminiKeyStore.normalizeModelId(modelId)
        val trimmedInput = apiKeyInput.trim()
        val existing = store.load(role)
        val keyToTest = trimmedInput.ifEmpty { existing?.apiKey.orEmpty() }
        if (keyToTest.isEmpty()) {
            updateCustomGeminiUiState(role) {
                it.copy(
                    testing = false,
                    lastTestOk = false,
                    errorMessage = "Enter a Gemini API key before testing and saving.",
                    statusMessage = null
                )
            }
            return
        }

        updateCustomGeminiUiState(role) {
            it.copy(
                modelId = cleanModel,
                testing = true,
                errorMessage = null,
                statusMessage = "Testing connection to $cleanModel…",
                lastTestOk = null
            )
        }

        viewModelScope.launch {
            val testRes = geminiDirectClient.testConnection(keyToTest, cleanModel)
            if (testRes.ok) {
                val saved = if (trimmedInput.isNotEmpty()) {
                    store.save(role, trimmedInput, cleanModel)
                } else {
                    store.saveModelOnly(role, cleanModel)
                    existing != null
                }
                if (saved) {
                    updateCustomGeminiUiState(role) {
                        it.copy(
                            configured = true,
                            maskedKey = SecretRedactor.maskKey(keyToTest),
                            modelId = cleanModel,
                            testing = false,
                            lastTestOk = true,
                            errorMessage = null,
                            statusMessage = "${testRes.message} Saved encrypted with Android Keystore."
                        )
                    }
                    // Either backup can now own analysis and drawings, so clear both legacy error slots.
                    _state.update { st ->
                        st.copy(aiSmcError = null, openChartDrawingsError = null)
                    }
                    runOpenChartAiAnalysis(symbol = _state.value.selectedSymbol, force = false)
                } else {
                    updateCustomGeminiUiState(role) {
                        it.copy(
                            testing = false,
                            lastTestOk = false,
                            statusMessage = null,
                            errorMessage = "Connection succeeded, but Android Keystore could not encrypt and save this key."
                        )
                    }
                }
            } else {
                updateCustomGeminiUiState(role) {
                    it.copy(
                        testing = false,
                        lastTestOk = false,
                        statusMessage = null,
                        errorMessage = SecretRedactor.sanitize(testRes.message, keyToTest)
                    )
                }
            }
        }
    }

    fun testCustomGeminiKey(role: GeminiJobRole, candidateKey: String, modelId: String) {
        val cleanModel = GeminiKeyStore.normalizeModelId(modelId)
        val trimmedInput = candidateKey.trim()
        val keyToTest = trimmedInput.ifEmpty { geminiKeyStore?.load(role)?.apiKey.orEmpty() }
        if (keyToTest.isEmpty()) {
            updateCustomGeminiUiState(role) {
                it.copy(
                    testing = false,
                    lastTestOk = false,
                    errorMessage = "Enter or save a Gemini API key first to test the connection.",
                    statusMessage = null
                )
            }
            return
        }
        updateCustomGeminiUiState(role) {
            it.copy(
                modelId = cleanModel,
                testing = true,
                errorMessage = null,
                statusMessage = "Testing $cleanModel…",
                lastTestOk = null
            )
        }
        viewModelScope.launch {
            val testRes = geminiDirectClient.testConnection(keyToTest, cleanModel)
            updateCustomGeminiUiState(role) {
                it.copy(
                    testing = false,
                    lastTestOk = testRes.ok,
                    statusMessage = if (testRes.ok) testRes.message else null,
                    errorMessage = if (testRes.ok) null else SecretRedactor.sanitize(testRes.message, keyToTest)
                )
            }
        }
    }

    fun clearCustomGeminiKey(role: GeminiJobRole) {
        geminiKeyStore?.clear(role)
        val model = geminiKeyStore?.loadModelId(role) ?: GeminiKeyStore.DEFAULT_MODEL_ID
        updateCustomGeminiUiState(role) {
            CustomGeminiUiState(
                role = role,
                configured = false,
                maskedKey = "Not configured",
                modelId = model,
                testing = false,
                statusMessage = "${role.displayName} removed from this device.",
                errorMessage = null,
                lastTestOk = null
            )
        }
        // Removing a backup must not remove chart analysis or existing SMC drawings.
        // The main Firebase Gemini engine remains the primary provider without either key.
        _state.update { st ->
            st.copy(
                openChartAiStatus = "Main Gemini primary · backups updated",
                aiSmcError = null,
                openChartDrawingsError = null,
                openChartDrawingsOmittedCount = 0
            )
        }
    }

    fun clearOandaCredentials() {
        marketService.oandaCredentialStore?.clear()
        syncOandaCredentialState()
        _state.update {
            it.copy(
                oandaError = null,
                oandaStatusMessage = "OANDA credentials removed from this device. Using Deriv backup."
            )
        }
        refreshQuotes()
        loadSelectedChart(force = true)
    }

    override fun onCleared() {
        marketService.clientWsManager.dispose()
        super.onCleared()
    }

    internal fun clearForTest() {
        openChartAiJob?.cancel()
        watchlistAiScanJob?.cancel()
        watchlistJob?.cancel()
        wsJob?.cancel()
        dirWsJob?.cancel()
        oandaStreamJob?.cancel()
        onCleared()
        viewModelScope.cancel()
    }
}
