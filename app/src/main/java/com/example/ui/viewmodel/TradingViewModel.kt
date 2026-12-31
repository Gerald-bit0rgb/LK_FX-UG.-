package com.example.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.core.FormatUtils
import com.example.data.local.AppPreferences
import com.example.data.local.ChartOverlaySettings
import com.example.data.local.PreferencesStore
import com.example.data.local.SignalStore
import com.example.data.marketdata.ConnectionStatus
import com.example.data.marketdata.DataFreshness
import com.example.data.marketdata.PriceNormalizer
import com.example.data.marketdata.ProviderId
import com.example.data.model.AssetClass
import com.example.data.model.AutoMonitorStatus
import com.example.data.model.BreakMethod
import com.example.data.model.Candle
import com.example.data.model.FeedStatus
import com.example.data.model.Instrument
import com.example.data.model.JournalTrade
import com.example.data.model.MarketQuote
import com.example.data.model.MtfAnalysisResult
import com.example.data.model.MtfConfig
import com.example.data.model.PriceAlert
import com.example.data.model.ProviderType
import com.example.data.model.SavedAnalysis
import com.example.data.model.SavedDrawing
import com.example.data.model.SessionLevelSet
import com.example.data.model.SetupStatus
import com.example.data.model.SignalLifecycleStatus
import com.example.data.model.SmcAnalysisResult
import com.example.data.model.SmcConfig
import com.example.data.model.SmcSignalSnapshot
import com.example.data.model.SpreadGuardConfig
import com.example.data.model.SupportedInstruments
import com.example.data.model.Timeframe
import com.example.data.model.TradePlan
import com.example.data.model.WatchlistPairScanState
import com.example.data.model.WatchlistPairStatus
import com.example.data.network.EconomicEvent
import com.example.data.network.MarketDataService
import com.example.data.network.NewsArticle
import com.example.domain.engine.KillzoneStatus
import com.example.domain.engine.LifecycleNotificationEvent
import com.example.domain.engine.MtfEngine
import com.example.domain.engine.SessionEngine
import com.example.domain.engine.SignalMilestone
import com.example.domain.engine.SignalSafetyValidator
import com.example.domain.engine.SmcDecisionEngine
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
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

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

data class SmcLifecycleAlertEvent(
    val snapshot: SmcSignalSnapshot,
    val newStatus: SignalLifecycleStatus,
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
        return updated.takeLast(250) to rolledNewCandle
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
        return updated.takeLast(250) to (live.closed || rolledNewCandle)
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
    val cetfCandles: List<Candle> = emptyList(),
    val cetfCandlesLoading: Boolean = false,
    val cetfCandlesError: String? = null,
    val cetfSmcResult: SmcAnalysisResult? = null,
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
    val smcSnapshot: SmcSignalSnapshot? = null,
    val smcSnapshotsBySymbol: Map<String, SmcSignalSnapshot> = emptyMap(),
    val smcHistory: List<SmcSignalSnapshot> = emptyList(),
    val smcScanRunning: Boolean = false,
    val smcScanError: String? = null,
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
    val providerStatuses: List<Pair<ProviderId, ConnectionStatus>> = emptyList(),
    val sessionLevelsBySymbol: Map<String, SessionLevelSet> = emptyMap(),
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
    private val marketService = com.example.LkFxApplication.marketDataService(appContext)
    private var signalStore: SignalStore? = appCtx?.let { SignalStore(it, "guest") }
    private var currentUserScopeId: String = "guest"
    private val lifecyclePrefs = appCtx?.getSharedPreferences(
        "lkfx_vm_lifecycle_state",
        android.content.Context.MODE_PRIVATE
    )

    private val _state = MutableStateFlow(MarketUiState())
    val state: StateFlow<MarketUiState> = _state.asStateFlow()

    val preferences: StateFlow<AppPreferences> = preferencesStore.preferencesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), AppPreferences())

    val guestDrawings: StateFlow<List<SavedDrawing>> = preferencesStore.guestDrawingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyList())

    val guestTrades: StateFlow<List<JournalTrade>> = preferencesStore.guestTradesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyList())

    val guestAlerts: StateFlow<List<PriceAlert>> = preferencesStore.guestAlertsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyList())

    val guestAnalyses: StateFlow<List<SavedAnalysis>> = preferencesStore.guestAnalysesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyList())

    private val _signalEvents = MutableSharedFlow<SignalAlertEvent>(extraBufferCapacity = 16)
    val signalEvents: SharedFlow<SignalAlertEvent> = _signalEvents.asSharedFlow()

    private val _lifecycleEvents = MutableSharedFlow<LifecycleNotificationEvent>(extraBufferCapacity = 16)
    val lifecycleEvents: SharedFlow<LifecycleNotificationEvent> = _lifecycleEvents.asSharedFlow()

    private val _smcSignalEvents = MutableSharedFlow<SmcSignalSnapshot>(extraBufferCapacity = 16)
    val smcSignalEvents: SharedFlow<SmcSignalSnapshot> = _smcSignalEvents.asSharedFlow()

    private val _smcLifecycleEvents = MutableSharedFlow<SmcLifecycleAlertEvent>(extraBufferCapacity = 16)
    val smcLifecycleEvents: SharedFlow<SmcLifecycleAlertEvent> = _smcLifecycleEvents.asSharedFlow()

    private val notifiedSignals = mutableMapOf<String, Pair<String, Long>>()
    private val notifiedMilestones = mutableSetOf<String>()
    private val filledFingerprints = mutableSetOf<String>()
    private val tp1HitFingerprints = mutableSetOf<String>()
    private val triggeredGuestAlertIds = mutableSetOf<String>()
    private val smcCandleFingerprints = mutableMapOf<String, String>()

    private var watchlistJob: Job? = null
    private var watchlistSmcScanJob: Job? = null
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
                val obj = JSONObject(rawSig)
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
        val sigJson = JSONObject().apply {
            notifiedSignals.entries.toList().takeLast(60).forEach { (sym, pair) ->
                put(sym, JSONObject().put("fp", pair.first).put("ts", pair.second))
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
            runCatching { preferencesStore.ensureSmcOnlyChartOverlayDefaults() }
            runCatching { preferencesStore.migrateWatchlistSplitIfNeeded() }
            val savedPrefs = runCatching { preferencesStore.preferencesFlow.first() }.getOrNull()
            if (savedPrefs != null) {
                lastSmcConfig = savedPrefs.smcConfig
                val restoredInst = SupportedInstruments.bySymbol(savedPrefs.defaultSymbol)
                _state.update { st ->
                    val entryTf = savedPrefs.mtfConfig.middleTf.takeIf { it in restoredInst.supportedTimeframes }
                        ?: restoredInst.supportedTimeframes.firstOrNull { it != Timeframe.M1 } ?: Timeframe.M15
                    val dirTf = savedPrefs.mtfConfig.directionTf.takeIf { it in restoredInst.supportedTimeframes }
                        ?: restoredInst.supportedTimeframes.lastOrNull() ?: Timeframe.H4
                    st.copy(
                        selectedSymbol = restoredInst.symbol,
                        selectedTimeframe = entryTf,
                        directionTimeframe = dirTf,
                        mtfConfig = savedPrefs.mtfConfig,
                        autoMonitorStatus = st.autoMonitorStatus.copy(
                            enabled = savedPrefs.autoSmcMonitorEnabled,
                            monitoredSymbols = savedPrefs.watchlistSymbols.ifEmpty { setOf(restoredInst.symbol) }.toList()
                        )
                    )
                }
            }
            reloadSignalStoreState()
            syncOandaCredentialState()
            if (marketService.oandaProxyClient.isConfigured()) {
                marketService.clientWsManager.start(listOf(_state.value.selectedSymbol))
                viewModelScope.launch {
                    marketService.clientWsManager.quoteUpdates.collect { nq ->
                        val mq = PriceNormalizer.toMarketQuote(nq)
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
            delay(2_000L)
            if (preferences.value.autoSmcMonitorEnabled && preferences.value.watchlistSymbols.isNotEmpty()) {
                runWatchlistSmcScan(force = false)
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
                if (tick % 3 == 0 && preferences.value.autoSmcMonitorEnabled && preferences.value.watchlistSymbols.isNotEmpty()) {
                    runWatchlistSmcScan(force = false)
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

    private suspend fun ensureFreshQuotesFor(
        symbols: Collection<String>,
        maxAgeMs: Long = 120_000L
    ): Map<String, MarketQuote> {
        val clean = symbols.asSequence().map { it.trim().uppercase() }.filter { it.isNotBlank() }.distinct().toList()
        if (clean.isEmpty()) return _state.value.quotes
        val now = System.currentTimeMillis()
        val currentQuotes = _state.value.quotes
        val staleOrMissing = clean.filter { sym ->
            val q = currentQuotes[sym]
            q == null || q.price == null || q.feedStatus == FeedStatus.ERROR ||
                q.updatedAtMs <= 0L || (now - q.updatedAtMs) > maxAgeMs
        }
        if (staleOrMissing.isEmpty()) return currentQuotes
        val fetched = runCatching { marketService.fetchQuotesForSymbols(staleOrMissing) }.getOrDefault(emptyMap())
        if (fetched.isNotEmpty()) {
            _state.update { st ->
                st.copy(
                    quotes = st.quotes + fetched,
                    lastQuoteRefreshMs = System.currentTimeMillis()
                )
            }
        }
        return _state.value.quotes
    }

    fun selectInstrument(symbol: String) {
        val inst = SupportedInstruments.bySymbol(symbol)
        val validEntryTf = _state.value.selectedTimeframe.takeIf { it in inst.supportedTimeframes }
            ?: inst.supportedTimeframes.firstOrNull { it != Timeframe.M1 } ?: Timeframe.M15
        val validDirTf = _state.value.directionTimeframe.takeIf { it in inst.supportedTimeframes }
            ?: inst.supportedTimeframes.lastOrNull() ?: Timeframe.H4
        val switchingSymbol = !inst.symbol.equals(_state.value.selectedSymbol, ignoreCase = true)
        oandaStreamJob?.cancel()
        _state.update {
            it.copy(
                selectedSymbol = inst.symbol,
                selectedTimeframe = validEntryTf,
                directionTimeframe = validDirTf,
                candles = if (switchingSymbol) emptyList() else it.candles,
                smcResult = if (switchingSymbol) null else it.smcResult,
                chartSignalPlan = if (switchingSymbol) null else it.chartSignalPlan,
                directionCandles = if (switchingSymbol) emptyList() else it.directionCandles,
                directionSmcResult = if (switchingSymbol) null else it.directionSmcResult,
                cetfCandles = if (switchingSymbol) emptyList() else it.cetfCandles,
                cetfSmcResult = if (switchingSymbol) null else it.cetfSmcResult,
                mtfResult = if (switchingSymbol) null else it.mtfResult,
                mtfError = if (switchingSymbol) null else it.mtfError,
                smcSnapshot = it.smcSnapshotsBySymbol[inst.symbol.uppercase()],
                smcScanError = null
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
        val dirTf = cfg.directionTf.takeIf { it in inst.supportedTimeframes } ?: _state.value.directionTimeframe
        val entryTf = cfg.middleTf.takeIf { it in inst.supportedTimeframes } ?: _state.value.selectedTimeframe
        _state.update { it.copy(directionTimeframe = dirTf, selectedTimeframe = entryTf) }
        loadSelectedChart(force = true)
    }

    fun loadSelectedChart(force: Boolean = false) {
        loadDirectionChart(force)
        loadEntryChart(force)
        if (_state.value.cetfCandles.isNotEmpty() || force) {
            loadCetfChart(force)
        }
    }

    fun loadCetfChart(force: Boolean = false) {
        val inst = _state.value.selectedInstrument
        val tf = _state.value.mtfConfig.entryTf.takeIf { it in inst.supportedTimeframes } ?: _state.value.selectedTimeframe
        _state.update { it.copy(cetfCandlesLoading = true, cetfCandlesError = null) }
        viewModelScope.launch {
            val res = marketService.fetchCandles(inst, tf, limit = 250, forceRefresh = force)
            res.onSuccess { candles ->
                val merged = mergeTwoSessionLevels(_state.value.directionSessionLevels, _state.value.sessionLevels)
                val smc = SmcEngine.analyze(inst.symbol, tf.code, candles, lastSmcConfig, sessionLevels = merged)
                _state.update {
                    if (it.selectedSymbol != inst.symbol) return@update it
                    it.copy(
                        cetfCandles = candles,
                        cetfCandlesLoading = false,
                        cetfCandlesError = null,
                        cetfSmcResult = smc
                    )
                }
            }.onFailure { err ->
                _state.update {
                    if (it.selectedSymbol != inst.symbol) return@update it
                    it.copy(
                        cetfCandles = emptyList(),
                        cetfCandlesLoading = false,
                        cetfCandlesError = err.localizedMessage ?: "Unable to load CETF candles for ${inst.symbol}.",
                        cetfSmcResult = null
                    )
                }
            }
        }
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
                val merged = mergeTwoSessionLevels(rawDirSess, _state.value.sessionLevels)
                val smc = SmcEngine.analyze(inst.symbol, tf.code, candles, lastSmcConfig, sessionLevels = merged)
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
                val merged = mergeTwoSessionLevels(_state.value.directionSessionLevels, rawEntrySess)
                val smc = SmcEngine.analyze(inst.symbol, tf.code, candles, lastSmcConfig, sessionLevels = merged)
                val chartPlan = MtfEngine.buildChartTradePlan(
                    symbol = inst.symbol,
                    smc = smc,
                    quote = _state.value.quotes[inst.symbol],
                    minRiskReward = preferences.value.minRiskReward,
                    spreadGuard = preferences.value.spreadGuard
                )
                _state.update {
                    if (it.selectedSymbol != inst.symbol || it.selectedTimeframe != tf) return@update it
                    val combined = mergeTwoSessionLevels(it.directionSessionLevels, rawEntrySess)
                    it.copy(
                        candles = candles,
                        candlesLoading = false,
                        candlesError = null,
                        smcResult = smc,
                        chartSignalPlan = chartPlan,
                        sessionLevels = combined,
                        sessionLevelsBySymbol = it.sessionLevelsBySymbol + (inst.symbol to combined)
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

    private fun mergeTwoSessionLevels(dirLevels: SessionLevelSet, entryLevels: SessionLevelSet): SessionLevelSet =
        entryLevels.copy(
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

    private fun ensureOandaDualStream(inst: Instrument) {
        if (oandaStreamJob?.isActive == true && _state.value.selectedSymbol == inst.symbol) return
        oandaStreamJob?.cancel()
        dirWsJob?.cancel()
        wsJob?.cancel()
        oandaStreamJob = viewModelScope.launch {
            marketService.oandaDirectClient.streamLivePrice(inst).collect { nq ->
                val px = nq.mid ?: return@collect
                val mq = PriceNormalizer.toMarketQuote(nq)
                var rolled = false
                _state.update { st ->
                    if (st.selectedSymbol != inst.symbol) return@update st
                    val (entryUpdated, entryRolled) = DualChartTickUpdater.applyTickToCandles(
                        st.candles, px, nq.timestampMs, st.selectedTimeframe
                    )
                    if (entryRolled) rolled = true
                    val (dirUpdated, dirRolled) = DualChartTickUpdater.applyTickToCandles(
                        st.directionCandles, px, nq.timestampMs, st.directionTimeframe
                    )
                    val entryRecompute = entryUpdated.isNotEmpty() && (entryRolled || st.smcResult == null || st.chartSignalPlan == null)
                    val dirRecompute = dirUpdated.isNotEmpty() && (dirRolled || st.directionSmcResult == null)
                    val rawEntrySess = if (entryRecompute) SessionEngine.computeSessionLevels(entryUpdated) else st.sessionLevels
                    val rawDirSess = if (dirRecompute) SessionEngine.computeSessionLevels(dirUpdated) else st.directionSessionLevels
                    val combined = mergeTwoSessionLevels(rawDirSess, rawEntrySess)
                    val entrySmc = if (entryRecompute) {
                        SmcEngine.analyze(inst.symbol, st.selectedTimeframe.code, entryUpdated, lastSmcConfig, sessionLevels = combined)
                    } else st.smcResult
                    val entryPlan = if (entrySmc != null && entryRecompute) {
                        MtfEngine.buildChartTradePlan(
                            symbol = inst.symbol,
                            smc = entrySmc,
                            quote = mq,
                            minRiskReward = preferences.value.minRiskReward,
                            spreadGuard = preferences.value.spreadGuard
                        )
                    } else st.chartSignalPlan
                    val dirSmc = if (dirRecompute) {
                        SmcEngine.analyze(inst.symbol, st.directionTimeframe.code, dirUpdated, lastSmcConfig, sessionLevels = combined)
                    } else st.directionSmcResult
                    st.copy(
                        candles = entryUpdated,
                        smcResult = entrySmc,
                        chartSignalPlan = entryPlan,
                        sessionLevels = combined,
                        wsConnected = entryUpdated.isNotEmpty(),
                        directionCandles = dirUpdated,
                        directionSmcResult = dirSmc,
                        directionSessionLevels = combined,
                        directionWsConnected = dirUpdated.isNotEmpty(),
                        quotes = st.quotes + (inst.symbol to mq),
                        sessionLevelsBySymbol = st.sessionLevelsBySymbol + (inst.symbol to combined)
                    )
                }
                evaluateLifecycles(_state.value.quotes)
                if (rolled) {
                    runMtfAnalysis()
                    if (preferences.value.autoSmcMonitorEnabled) runWatchlistSmcScan(force = false)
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
                    val combined = mergeTwoSessionLevels(rawDirSess, st.sessionLevels)
                    val newSmc = if (recompute || st.directionSmcResult == null) {
                        SmcEngine.analyze(inst.symbol, tf.code, trimmed, lastSmcConfig, sessionLevels = combined)
                    } else st.directionSmcResult
                    st.copy(
                        directionCandles = trimmed,
                        directionSmcResult = newSmc,
                        directionSessionLevels = combined,
                        directionWsConnected = true,
                        sessionLevelsBySymbol = st.sessionLevelsBySymbol + (inst.symbol to combined)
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
                        connectionStatus = if (existing.isBackupProvider) ConnectionStatus.BACKUP_PROVIDER else ConnectionStatus.LIVE,
                        freshness = DataFreshness.REALTIME
                    )
                    val quotes = if (liveQuote != null) st.quotes + (inst.symbol to liveQuote) else st.quotes
                    val rawEntrySess = if (recompute || st.smcResult == null) SessionEngine.computeSessionLevels(trimmed) else st.sessionLevels
                    val combined = mergeTwoSessionLevels(st.directionSessionLevels, rawEntrySess)
                    val newSmc = if (recompute || st.smcResult == null) {
                        SmcEngine.analyze(inst.symbol, tf.code, trimmed, lastSmcConfig, sessionLevels = combined)
                    } else st.smcResult
                    val newChartPlan = if (newSmc != null && (recompute || st.chartSignalPlan == null)) {
                        MtfEngine.buildChartTradePlan(
                            symbol = inst.symbol,
                            smc = newSmc,
                            quote = liveQuote ?: st.quotes[inst.symbol],
                            minRiskReward = preferences.value.minRiskReward,
                            spreadGuard = preferences.value.spreadGuard
                        )
                    } else st.chartSignalPlan
                    st.copy(
                        candles = trimmed,
                        quotes = quotes,
                        smcResult = newSmc,
                        chartSignalPlan = newChartPlan,
                        sessionLevels = combined,
                        sessionLevelsBySymbol = st.sessionLevelsBySymbol + (inst.symbol to combined),
                        wsConnected = true
                    )
                }
                evaluateLifecycles(_state.value.quotes)
                if (live.closed) {
                    runMtfAnalysis()
                    if (preferences.value.autoSmcMonitorEnabled) runWatchlistSmcScan(force = false)
                }
            }
        }
    }

    fun updateMtfConfig(config: MtfConfig) {
        _state.update {
            it.copy(
                mtfConfig = config,
                mtfError = if (SmcDecisionEngine.isValidHierarchy(config)) null else "Timeframes must be ordered strictly: DTF > ETF > CETF."
            )
        }
        if (SmcDecisionEngine.isValidHierarchy(config)) {
            viewModelScope.launch { preferencesStore.updateMtfConfig(config) }
            runMtfAnalysis()
            if (preferences.value.watchlistSymbols.isNotEmpty()) {
                runWatchlistSmcScan(force = true)
            }
        }
    }

    /**
     * Evaluates the currently open instrument using the SAME unified deterministic 3-TF SMC
     * decision engine (`SmcDecisionEngine`) used by the watchlist scanner and background monitor.
     */
    fun runMtfAnalysis() {
        val inst = _state.value.selectedInstrument
        val cfg = _state.value.mtfConfig.copy(minRiskReward = preferences.value.minRiskReward)
        if (inst.provider != ProviderType.BINANCE_PUBLIC &&
            inst.provider != ProviderType.OANDA_PROXY &&
            inst.provider != ProviderType.DERIV_PUBLIC
        ) {
            _state.update {
                it.copy(
                    mtfLoading = false,
                    mtfResult = null,
                    mtfError = "${inst.symbol} uses ${inst.provider.displayName} (intraday candles required for 3-TF SMC analysis)."
                )
            }
            return
        }
        if (!SmcDecisionEngine.isValidHierarchy(cfg)) {
            _state.update { it.copy(mtfError = "Select DTF > ETF > CETF in descending order.") }
            return
        }

        viewModelScope.launch {
            _state.update { it.copy(mtfLoading = true, mtfError = null, smcScanError = null) }
            val dtfRes = marketService.fetchCandles(inst, cfg.directionTf, limit = 250)
            val etfRes = marketService.fetchCandles(inst, cfg.middleTf, limit = 250)
            val cetfRes = marketService.fetchCandles(inst, cfg.entryTf, limit = 250)

            val err = dtfRes.exceptionOrNull() ?: etfRes.exceptionOrNull() ?: cetfRes.exceptionOrNull()
            if (err != null) {
                _state.update {
                    it.copy(
                        mtfLoading = false,
                        mtfError = err.localizedMessage ?: "Failed to load 3-TF candles.",
                        smcScanError = err.localizedMessage ?: "Failed to load 3-TF candles."
                    )
                }
                return@launch
            }
            val latestPrefs = preferencesStore.preferencesFlow.first()
            val sg = latestPrefs.spreadGuard
            val now = System.currentTimeMillis()
            val dtfCandles = dtfRes.getOrThrow()
            val etfCandles = etfRes.getOrThrow()
            val cetfCandles = cetfRes.getOrThrow()
            val dtfClosed = dtfCandles.filter { it.closed }.ifEmpty { dtfCandles.dropLast(1) }
            val etfClosed = etfCandles.filter { it.closed }.ifEmpty { etfCandles.dropLast(1) }
            val cetfClosed = cetfCandles.filter { it.closed }.ifEmpty { cetfCandles.dropLast(1) }
            val sessionLevels = mergeSessionLevels(dtfClosed, etfClosed, now)
            val quote = ensureFreshQuotesFor(listOf(inst.symbol), sg.effectiveMaxQuoteAgeMs)[inst.symbol]
            val dtfSmc = SmcEngine.analyze(inst.symbol, cfg.directionTf.code, dtfClosed, lastSmcConfig, now, sessionLevels)
            val etfSmc = SmcEngine.analyze(inst.symbol, cfg.middleTf.code, etfClosed, lastSmcConfig, now, sessionLevels)
            val cetfSmc = SmcEngine.analyze(inst.symbol, cfg.entryTf.code, cetfClosed, lastSmcConfig, now, sessionLevels)

            val mtfResult = MtfEngine.analyze(inst.symbol, cfg, dtfSmc, etfSmc, cetfSmc, quote = quote, spreadGuard = sg)
            val snap = SmcDecisionEngine.evaluateAnalyzed(
                symbol = inst.symbol,
                config = cfg,
                dtfCandles = dtfClosed,
                etfCandles = etfClosed,
                cetfCandles = cetfClosed,
                dtfSmc = dtfSmc,
                etfSmc = etfSmc,
                cetfSmc = cetfSmc,
                quote = quote,
                recentApprovedEventKeys = signalStore?.getRecentApprovedEventKeys().orEmpty(),
                nowMs = now,
                spreadGuard = sg,
                displayedEtfDealingRange = etfSmc.premiumDiscount,
                displayedEtfEq = etfSmc.premiumDiscount?.equilibrium
            )

            persistAndEmitIfNewApproved(snap)

            _state.update { st ->
                val history = signalStore?.loadHistory() ?: st.smcHistory
                val latestBySym = st.smcSnapshotsBySymbol + (inst.symbol.uppercase() to snap)
                val updatedWatch = if (inst.symbol in preferences.value.watchlistSymbols) {
                    st.watchlistSignals + (inst.symbol to mtfResult)
                } else st.watchlistSignals
                val syncEntryChart = st.selectedTimeframe == cfg.middleTf
                val syncDirChart = st.directionTimeframe == cfg.directionTf
                val syncedChartPlan = if (syncEntryChart) {
                    MtfEngine.buildChartTradePlan(
                        symbol = inst.symbol,
                        smc = etfSmc,
                        quote = quote,
                        minRiskReward = cfg.minRiskReward,
                        spreadGuard = sg
                    )
                } else st.chartSignalPlan
                st.copy(
                    mtfLoading = false,
                    mtfResult = mtfResult,
                    mtfError = null,
                    candles = if (syncEntryChart) etfCandles else st.candles,
                    smcResult = if (syncEntryChart) etfSmc else st.smcResult,
                    chartSignalPlan = syncedChartPlan,
                    directionCandles = if (syncDirChart) dtfCandles else st.directionCandles,
                    directionSmcResult = if (syncDirChart) dtfSmc else st.directionSmcResult,
                    cetfCandles = cetfCandles,
                    cetfCandlesLoading = false,
                    cetfCandlesError = null,
                    cetfSmcResult = cetfSmc,
                    smcSnapshot = snap,
                    smcSnapshotsBySymbol = latestBySym,
                    smcHistory = history,
                    watchlistSignals = updatedWatch,
                    sessionLevels = if (syncEntryChart) sessionLevels else st.sessionLevels,
                    directionSessionLevels = if (syncDirChart) sessionLevels else st.directionSessionLevels,
                    sessionLevelsBySymbol = st.sessionLevelsBySymbol + (inst.symbol to sessionLevels),
                    autoMonitorStatus = st.autoMonitorStatus.copy(
                        detectedSetupsCount = history.count { it.decision.isActionable },
                        approvedSignalsCount = history.count { it.isApprovedSignal },
                        rejectedSetupsCount = history.count { it.decision.isActionable && !it.safetyValidation.approved }
                    )
                )
            }
        }
    }

    /**
     * Toggles a symbol in the user's MANUAL watchlist. Scanner never removes manual entries.
     */
    fun toggleWatchlist(symbol: String) {
        viewModelScope.launch {
            val clean = symbol.trim().uppercase()
            val added = preferencesStore.toggleManualWatchlistSymbol(clean)
            if (added) {
                if (preferences.value.autoSmcMonitorEnabled) {
                    runWatchlistSmcScan(force = false)
                }
            } else {
                val stillAuto = clean in preferences.value.autoWatchlistSymbols
                if (!stillAuto) {
                    _state.update { it.copy(watchlistSignals = it.watchlistSignals - clean) }
                    notifiedSignals.remove(clean)
                    persistLifecycleState()
                }
            }
        }
    }

    fun removeManualWatchlistSymbol(symbol: String) {
        viewModelScope.launch {
            val clean = symbol.trim().uppercase()
            preferencesStore.removeManualWatchlistSymbol(clean)
        }
    }

    fun checkWatchlistSignals(silent: Boolean = false, onlySymbol: String? = null) {
        runWatchlistSmcScan(
            force = !silent,
            symbolsOverride = if (onlySymbol != null) setOf(onlySymbol.uppercase()) else null
        )
    }

    private fun mergeSessionLevels(dtfCandles: List<Candle>, etfCandles: List<Candle>, nowMs: Long): SessionLevelSet {
        val dtfLevels = SessionEngine.computeSessionLevels(dtfCandles, nowMs = nowMs)
        val etfLevels = SessionEngine.computeSessionLevels(etfCandles, nowMs = nowMs)
        return etfLevels.copy(
            previousDayHigh = etfLevels.previousDayHigh ?: dtfLevels.previousDayHigh,
            previousDayLow = etfLevels.previousDayLow ?: dtfLevels.previousDayLow,
            previousWeekHigh = etfLevels.previousWeekHigh ?: dtfLevels.previousWeekHigh,
            previousWeekLow = etfLevels.previousWeekLow ?: dtfLevels.previousWeekLow
        )
    }

    /**
     * Scans all supported instruments for DTF+ETF directional alignment.
     * - Automatically adds aligned pairs to `autoWatchlistSymbols`.
     * - Automatically removes misaligned pairs from `autoWatchlistSymbols`.
     * - NEVER removes entries from `manualWatchlistSymbols`.
     * - Runs the same unified 3-TF SMC decision engine across the combined watchlist.
     */
    fun runMarketScanner(autoSyncAutoWatchlist: Boolean = true) {
        viewModelScope.launch {
            _state.update { it.copy(scannerLoading = true) }
            try {
                val cfg = _state.value.mtfConfig.copy(minRiskReward = preferences.value.minRiskReward)
                val prefsSnapshot = preferencesStore.preferencesFlow.first()
                val scannerSmcConfig = prefsSnapshot.smcConfig
                val scannerSpreadGuard = prefsSnapshot.spreadGuard
                val quotesSnapshot = ensureFreshQuotesFor(
                    SupportedInstruments.scannerSymbols.map { it.symbol },
                    scannerSpreadGuard.effectiveMaxQuoteAgeMs
                )
                val semaphore = Semaphore(4)
                val scanErrors = AtomicInteger(0)
                val alignedSymbols = ConcurrentHashMap.newKeySet<String>()
                val evaluatedSymbols = ConcurrentHashMap.newKeySet<String>()

                val scanned = coroutineScope {
                    SupportedInstruments.scannerSymbols.map { inst ->
                        async {
                            semaphore.withPermit {
                                val d = marketService.fetchCandles(inst, cfg.directionTf, 250).getOrNull()
                                val m = marketService.fetchCandles(inst, cfg.middleTf, 250).getOrNull()
                                if (d == null || m == null) {
                                    scanErrors.incrementAndGet()
                                    return@withPermit null
                                }
                                val now = System.currentTimeMillis()
                                val sessionLevels = mergeSessionLevels(d, m, now)
                                val dClosed = d.filter { it.closed }.ifEmpty { d.dropLast(1) }
                                val mClosed = m.filter { it.closed }.ifEmpty { m.dropLast(1) }
                                if (dClosed.size < 30 || mClosed.size < 30) {
                                    scanErrors.incrementAndGet()
                                    return@withPermit null
                                }
                                evaluatedSymbols.add(inst.symbol.uppercase())
                                val dtfSmc = SmcEngine.analyze(inst.symbol, cfg.directionTf.code, dClosed, scannerSmcConfig, now, sessionLevels)
                                val etfSmc = SmcEngine.analyze(inst.symbol, cfg.middleTf.code, mClosed, scannerSmcConfig, now, sessionLevels)

                                if (SmcDecisionEngine.isDtfEtfAligned(dtfSmc.bias, etfSmc.bias)) {
                                    alignedSymbols.add(inst.symbol.uppercase())
                                }

                                val e = marketService.fetchCandles(inst, cfg.entryTf, 250).getOrNull()
                                if (e == null) {
                                    scanErrors.incrementAndGet()
                                    return@withPermit null
                                }
                                val eClosed = e.filter { it.closed }.ifEmpty { e.dropLast(1) }
                                val cetfSmc = SmcEngine.analyze(inst.symbol, cfg.entryTf.code, eClosed, scannerSmcConfig, now, sessionLevels)
                                val mtfRes = MtfEngine.analyze(
                                    inst.symbol, cfg, dtfSmc, etfSmc, cetfSmc,
                                    quote = quotesSnapshot[inst.symbol],
                                    spreadGuard = scannerSpreadGuard
                                )
                                val snap = SmcDecisionEngine.evaluateAnalyzed(
                                    symbol = inst.symbol,
                                    config = cfg,
                                    dtfCandles = dClosed,
                                    etfCandles = mClosed,
                                    cetfCandles = eClosed,
                                    dtfSmc = dtfSmc,
                                    etfSmc = etfSmc,
                                    cetfSmc = cetfSmc,
                                    quote = quotesSnapshot[inst.symbol],
                                    recentApprovedEventKeys = signalStore?.getRecentApprovedEventKeys().orEmpty(),
                                    nowMs = now,
                                    spreadGuard = scannerSpreadGuard,
                                    displayedEtfDealingRange = etfSmc.premiumDiscount,
                                    displayedEtfEq = etfSmc.premiumDiscount?.equilibrium
                                )
                                Triple(ScannerRow(inst, quotesSnapshot[inst.symbol], mtfRes), sessionLevels, snap)
                            }
                        }
                    }.awaitAll().filterNotNull()
                }

                // Preserve auto-managed pairs that couldn't be fetched during a partial transient failure
                val prevAuto = prefsSnapshot.autoWatchlistSymbols
                val nextAuto = if (autoSyncAutoWatchlist) {
                    val unchangedAuto = prevAuto.filter { it !in evaluatedSymbols }.toSet()
                    unchangedAuto + alignedSymbols
                } else {
                    prevAuto
                }

                if (autoSyncAutoWatchlist) {
                    preferencesStore.updateAutoWatchlistSymbols(nextAuto)
                }

                val combinedWatchlist = prefsSnapshot.manualWatchlistSymbols + nextAuto
                val rows = scanned.map { it.first }
                val updatedSessions = _state.value.sessionLevelsBySymbol.toMutableMap()
                val updatedSnaps = _state.value.smcSnapshotsBySymbol.toMutableMap()
                val updatedWatch = _state.value.watchlistSignals.toMutableMap()

                scanned.forEach { (row, sess, snap) ->
                    updatedSessions[row.instrument.symbol] = sess
                    updatedSnaps[row.instrument.symbol.uppercase()] = snap
                    if (row.instrument.symbol.uppercase() in combinedWatchlist) {
                        updatedWatch[row.instrument.symbol] = row.mtf
                        persistAndEmitIfNewApproved(snap)
                    }
                }

                val sorted = rows.sortedWith(
                    compareBy<ScannerRow>(
                        { updatedSnaps[it.instrument.symbol.uppercase()]?.isApprovedSignal != true },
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

                val history = signalStore?.loadHistory() ?: _state.value.smcHistory
                _state.update {
                    it.copy(
                        scannerRows = sorted,
                        watchlistSignals = updatedWatch,
                        smcSnapshotsBySymbol = updatedSnaps,
                        smcHistory = history,
                        sessionLevelsBySymbol = updatedSessions,
                        scannerLoading = false,
                        autoMonitorStatus = it.autoMonitorStatus.copy(
                            monitoredSymbols = combinedWatchlist.toList(),
                            detectedSetupsCount = history.count { s -> s.decision.isActionable },
                            approvedSignalsCount = history.count { s -> s.isApprovedSignal },
                            rejectedSetupsCount = history.count { s -> s.decision.isActionable && !s.safetyValidation.approved }
                        )
                    )
                }

                if (scanErrors.get() > 0) {
                    _state.update { it.copy(mtfError = "Scanner partially completed: ${scanErrors.get()} pair(s) lacked timeframe data.") }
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

    /**
     * Runs the unified deterministic 3-TF SMC decision engine across every instrument in the
     * combined watchlist (manual + scanner-managed auto).
     */
    fun runWatchlistSmcScan(force: Boolean = false, symbolsOverride: Set<String>? = null) {
        val prefsSnap = preferences.value
        val manualSet = prefsSnap.manualWatchlistSymbols
        val autoSet = prefsSnap.autoWatchlistSymbols
        val watched = (symbolsOverride ?: (manualSet + autoSet)).toList()
        if (watched.isEmpty()) {
            _state.update {
                it.copy(
                    smcScanRunning = false,
                    autoMonitorStatus = it.autoMonitorStatus.copy(
                        scanningNow = false,
                        monitoredSymbols = emptyList(),
                        engineStatus = "Add watchlist pairs",
                        pairStatuses = emptyMap()
                    )
                )
            }
            return
        }
        val cfg = _state.value.mtfConfig.copy(minRiskReward = prefsSnap.minRiskReward)
        if (!SmcDecisionEngine.isValidHierarchy(cfg)) {
            _state.update {
                it.copy(
                    smcScanRunning = false,
                    autoMonitorStatus = it.autoMonitorStatus.copy(
                        scanningNow = false,
                        lastError = "Timeframes must be ordered strictly: DTF > ETF > CETF."
                    )
                )
            }
            return
        }
        if (!force && watchlistSmcScanJob?.isActive == true) return
        if (force) watchlistSmcScanJob?.cancel()

        watchlistSmcScanJob = viewModelScope.launch {
            val latestPrefs = preferencesStore.preferencesFlow.first()
            val sg = latestPrefs.spreadGuard
            val pairMap = _state.value.autoMonitorStatus.pairStatuses.filterKeys { it in watched }.toMutableMap()
            watched.forEach { sym ->
                val prev = pairMap[sym]
                pairMap[sym] = WatchlistPairStatus(
                    symbol = sym,
                    state = WatchlistPairScanState.SCANNING,
                    detail = "Evaluating ${cfg.directionTf.code}→${cfg.middleTf.code}→${cfg.entryTf.code}...",
                    updatedAtMs = prev?.updatedAtMs ?: 0L,
                    isAutoManaged = sym in autoSet && sym !in manualSet
                )
            }
            _state.update {
                it.copy(
                    smcScanRunning = true,
                    smcScanError = null,
                    autoMonitorStatus = it.autoMonitorStatus.copy(
                        scanningNow = true,
                        engineStatus = "Scanning ${watched.size} pair(s)...",
                        monitoredSymbols = watched,
                        pairStatuses = pairMap.toMap(),
                        lastError = null
                    )
                )
            }

            val freshQuotes = ensureFreshQuotesFor(watched, sg.effectiveMaxQuoteAgeMs)
            var updatedAny = false
            var firstError: String? = null
            val semaphore = Semaphore(3)

            coroutineScope {
                watched.map { sym ->
                    async {
                        semaphore.withPermit {
                            val inst = SupportedInstruments.bySymbol(sym)
                            if (inst.provider != ProviderType.BINANCE_PUBLIC &&
                                inst.provider != ProviderType.DERIV_PUBLIC &&
                                inst.provider != ProviderType.OANDA_PROXY
                            ) {
                                pairMap[sym] = WatchlistPairStatus(
                                    symbol = sym,
                                    state = WatchlistPairScanState.SKIPPED,
                                    detail = "Intraday candles unavailable for ${inst.provider.displayName}",
                                    isAutoManaged = sym in autoSet && sym !in manualSet
                                )
                                return@withPermit
                            }
                            try {
                                val d = marketService.fetchCandles(inst, cfg.directionTf, 250, forceRefresh = force).getOrNull()
                                val m = marketService.fetchCandles(inst, cfg.middleTf, 250, forceRefresh = force).getOrNull()
                                val e = marketService.fetchCandles(inst, cfg.entryTf, 250, forceRefresh = force).getOrNull()
                                if (d == null || m == null || e == null) {
                                    pairMap[sym] = WatchlistPairStatus(
                                        symbol = sym,
                                        state = WatchlistPairScanState.ERROR,
                                        detail = "Missing timeframe candle data",
                                        isAutoManaged = sym in autoSet && sym !in manualSet
                                    )
                                    if (firstError == null) firstError = "$sym: missing candle data"
                                    return@withPermit
                                }
                                val dClosed = d.filter { it.closed }.ifEmpty { d.dropLast(1) }
                                val mClosed = m.filter { it.closed }.ifEmpty { m.dropLast(1) }
                                val eClosed = e.filter { it.closed }.ifEmpty { e.dropLast(1) }
                                val fp = SmcDecisionEngine.buildCandleCloseFingerprint(inst.symbol, cfg, dClosed, mClosed, eClosed)
                                val scanKey = "$fp|sg:${sg.cacheSignature()}"
                                val lastFp = smcCandleFingerprints[inst.symbol] ?: signalStore?.getLastCandleFingerprint(inst.symbol)

                                val existingSnap = _state.value.smcSnapshotsBySymbol[inst.symbol.uppercase()]
                                if (!force && lastFp == scanKey && existingSnap != null) {
                                    pairMap[sym] = WatchlistPairStatus(
                                        symbol = sym,
                                        state = WatchlistPairScanState.WAITING_CLOSE,
                                        detail = "Waiting next closed candle",
                                        updatedAtMs = existingSnap.generatedAtMs,
                                        isAutoManaged = sym in autoSet && sym !in manualSet
                                    )
                                    return@withPermit
                                }

                                val now = System.currentTimeMillis()
                                val sessionLevels = mergeSessionLevels(dClosed, mClosed, now)
                                val dtfSmc = SmcEngine.analyze(inst.symbol, cfg.directionTf.code, dClosed, lastSmcConfig, now, sessionLevels)
                                val etfSmc = SmcEngine.analyze(inst.symbol, cfg.middleTf.code, mClosed, lastSmcConfig, now, sessionLevels)
                                val cetfSmc = SmcEngine.analyze(inst.symbol, cfg.entryTf.code, eClosed, lastSmcConfig, now, sessionLevels)
                                val quote = freshQuotes[inst.symbol] ?: _state.value.quotes[inst.symbol]
                                val mtfRes = MtfEngine.analyze(
                                    inst.symbol, cfg, dtfSmc, etfSmc, cetfSmc,
                                    quote = quote,
                                    spreadGuard = sg
                                )

                                val snap = SmcDecisionEngine.evaluateAnalyzed(
                                    symbol = inst.symbol,
                                    config = cfg,
                                    dtfCandles = dClosed,
                                    etfCandles = mClosed,
                                    cetfCandles = eClosed,
                                    dtfSmc = dtfSmc,
                                    etfSmc = etfSmc,
                                    cetfSmc = cetfSmc,
                                    quote = quote,
                                    recentApprovedEventKeys = signalStore?.getRecentApprovedEventKeys().orEmpty(),
                                    nowMs = now,
                                    spreadGuard = sg,
                                    displayedEtfDealingRange = etfSmc.premiumDiscount,
                                    displayedEtfEq = etfSmc.premiumDiscount?.equilibrium
                                )

                                smcCandleFingerprints[inst.symbol] = scanKey
                                signalStore?.setLastCandleFingerprint(inst.symbol, scanKey)
                                persistAndEmitIfNewApproved(snap)
                                updatedAny = true

                                val scanState = when {
                                    snap.isApprovedSignal -> WatchlistPairScanState.APPROVED
                                    snap.rejectionReasons.isNotEmpty() && snap.decision.isActionable -> WatchlistPairScanState.REJECTED
                                    else -> WatchlistPairScanState.WAITING_SETUP
                                }
                                val detail = when {
                                    snap.isApprovedSignal -> "${snap.decision.label} · ${snap.confirmationEventType?.label ?: "Confirmed"}"
                                    snap.rejectionReasons.isNotEmpty() -> snap.rejectionReasons.first().take(72)
                                    else -> snap.summaryExplanation.take(72).ifBlank { "Monitoring DTF→ETF→CETF" }
                                }
                                pairMap[sym] = WatchlistPairStatus(
                                    symbol = sym,
                                    state = scanState,
                                    detail = detail,
                                    updatedAtMs = now,
                                    isAutoManaged = sym in autoSet && sym !in manualSet
                                )

                                _state.update { st ->
                                    st.copy(
                                        smcSnapshotsBySymbol = st.smcSnapshotsBySymbol + (inst.symbol.uppercase() to snap),
                                        smcSnapshot = if (st.selectedSymbol.equals(inst.symbol, true)) snap else st.smcSnapshot,
                                        watchlistSignals = st.watchlistSignals + (inst.symbol to mtfRes),
                                        sessionLevelsBySymbol = st.sessionLevelsBySymbol + (inst.symbol to sessionLevels)
                                    )
                                }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (err: Exception) {
                                pairMap[sym] = WatchlistPairStatus(
                                    symbol = sym,
                                    state = WatchlistPairScanState.ERROR,
                                    detail = err.localizedMessage ?: "Evaluation error",
                                    isAutoManaged = sym in autoSet && sym !in manualSet
                                )
                                if (firstError == null) firstError = "$sym: ${err.localizedMessage ?: "error"}"
                            }
                        }
                    }
                }.awaitAll()
            }

            val history = signalStore?.loadHistory() ?: _state.value.smcHistory
            val nowDone = System.currentTimeMillis()
            val statusText = when {
                updatedAny -> "SMC scan complete (${watched.size} pairs)"
                pairMap.values.any { it.state == WatchlistPairScanState.WAITING_CLOSE } -> "Waiting candle close"
                firstError != null -> "Partial error"
                else -> "Monitoring active"
            }

            _state.update { st ->
                st.copy(
                    smcScanRunning = false,
                    smcScanError = firstError,
                    smcHistory = history,
                    autoMonitorStatus = st.autoMonitorStatus.copy(
                        scanningNow = false,
                        engineStatus = statusText,
                        lastAnalysisTimeMs = if (updatedAny) nowDone else st.autoMonitorStatus.lastAnalysisTimeMs,
                        lastCompletedScanMs = nowDone,
                        detectedSetupsCount = history.count { it.decision.isActionable },
                        approvedSignalsCount = history.count { it.isApprovedSignal },
                        rejectedSetupsCount = history.count { it.decision.isActionable && !it.safetyValidation.approved },
                        pairStatuses = pairMap.toMap(),
                        lastError = firstError
                    )
                )
            }
        }
    }

    private fun persistAndEmitIfNewApproved(snap: SmcSignalSnapshot) {
        signalStore?.saveSnapshot(snap)
        if (snap.isApprovedSignal && snap.eventKey.isNotBlank()) {
            signalStore?.addApprovedEventKey(snap.eventKey)
            val alreadySent = signalStore?.hasSentSignalNotification(snap.eventKey) == true
            if (!alreadySent && preferences.value.notificationsEnabled) {
                // Do NOT mark notification sent here — only after SignalNotificationHelper returns true.
                _smcSignalEvents.tryEmit(snap)
            }
        }
    }

    /**
     * Called by MainActivity ONLY after SignalNotificationHelper.notifySmcTradeSignal(...) returns
     * its real Boolean delivery outcome. Failed dispatches are NOT marked sent.
     */
    fun recordSignalNotificationOutcome(eventKey: String, delivered: Boolean, reason: String? = null) {
        if (eventKey.isBlank()) return
        if (delivered) {
            signalStore?.markSignalNotificationSent(eventKey)
        }
        signalStore?.recordNotificationOutcome(eventKey, delivered, reason)
    }

    /**
     * Called by MainActivity ONLY after SignalNotificationHelper.notifySmcLifecycleUpdate(...)
     * returns its real Boolean delivery outcome.
     */
    fun recordLifecycleNotificationOutcome(
        signalId: String,
        newStatus: SignalLifecycleStatus,
        delivered: Boolean,
        reason: String? = null
    ) {
        if (signalId.isBlank()) return
        if (delivered) {
            signalStore?.markLifecycleNotificationSent(signalId, newStatus)
        }
        signalStore?.recordNotificationOutcome("life:$signalId:${newStatus.name}", delivered, reason)
    }

    private fun evaluateLifecycles(quotes: Map<String, MarketQuote>) {
        val now = System.currentTimeMillis()
        val store = signalStore
        val historySnapshot = store?.loadHistory()?.ifEmpty { _state.value.smcHistory } ?: _state.value.smcHistory
        if (historySnapshot.isEmpty()) return

        val notifyEnabled = preferences.value.notificationsEnabled
        var anyUpdated = false
        val updatedHistory = historySnapshot.map { snap ->
            if (!snap.isApprovedSignal) return@map snap
            val live = quotes[snap.symbol]?.price ?: return@map snap
            val next = SignalSafetyValidator.evaluateLifecycleTransition(snap, live, now) ?: return@map snap
            anyUpdated = true
            store?.updateLifecycle(snap.id, next, live, now)
            if (notifyEnabled) {
                val alreadySent = store?.hasSentLifecycleNotification(snap.id, next) == true
                if (!alreadySent) {
                    // Do NOT mark sent prematurely — wait for actual Android notification result.
                    _smcLifecycleEvents.tryEmit(SmcLifecycleAlertEvent(snap, next, live))
                }
            }
            snap.copy(lifecycleStatus = next, lastOutcomePrice = live, lastOutcomeAtMs = now)
        }

        if (anyUpdated) {
            val updatedMap = updatedHistory.groupBy { it.symbol.uppercase() }
                .mapValues { it.value.maxBy { s -> s.generatedAtMs } }
            _state.update { st ->
                st.copy(
                    smcHistory = updatedHistory,
                    smcSnapshotsBySymbol = updatedMap,
                    smcSnapshot = updatedMap[st.selectedSymbol.uppercase()] ?: st.smcSnapshot
                )
            }
        }
    }

    fun setUserScope(uid: String?) {
        val clean = uid?.takeIf { it.isNotBlank() } ?: "guest"
        if (clean == currentUserScopeId && signalStore != null) return
        currentUserScopeId = clean
        signalStore = appCtx?.let { SignalStore(it, clean) }
        reloadSignalStoreState()
    }

    private fun reloadSignalStoreState() {
        val store = signalStore ?: return
        val history = store.loadHistory()
        val latestBySym = store.loadLatestBySymbol()
        _state.update { st ->
            st.copy(
                smcHistory = history,
                smcSnapshotsBySymbol = latestBySym,
                smcSnapshot = latestBySym[st.selectedSymbol.uppercase()],
                autoMonitorStatus = st.autoMonitorStatus.copy(
                    detectedSetupsCount = history.count { it.decision.isActionable },
                    approvedSignalsCount = history.count { it.isApprovedSignal },
                    rejectedSetupsCount = history.count { it.decision.isActionable && !it.safetyValidation.approved }
                )
            )
        }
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
        val combined = mergeTwoSessionLevels(rawDirSess, rawEntrySess)
        val entrySmc = if (candles.isNotEmpty()) SmcEngine.analyze(sym, _state.value.selectedTimeframe.code, candles, lastSmcConfig, sessionLevels = combined) else _state.value.smcResult
        val chartPlan = entrySmc?.let {
            MtfEngine.buildChartTradePlan(
                symbol = sym,
                smc = it,
                quote = quote,
                minRiskReward = preferences.value.minRiskReward,
                spreadGuard = preferences.value.spreadGuard
            )
        }
        val dirSmc = if (dirCandles.isNotEmpty()) SmcEngine.analyze(sym, _state.value.directionTimeframe.code, dirCandles, lastSmcConfig, sessionLevels = combined) else _state.value.directionSmcResult
        _state.update {
            it.copy(
                smcResult = entrySmc,
                chartSignalPlan = chartPlan,
                sessionLevels = combined,
                directionSmcResult = dirSmc,
                directionSessionLevels = combined,
                sessionLevelsBySymbol = it.sessionLevelsBySymbol + (sym to combined)
            )
        }
        if (candles.isNotEmpty()) runMtfAnalysis()
    }

    fun updateTimezone(tzId: String) {
        viewModelScope.launch { preferencesStore.setTimezone(tzId) }
    }

    fun updateRiskDefaults(balance: Double, riskPct: Double, minRr: Double) {
        val clampedMinRr = minRr.coerceIn(0.5, 20.0)
        viewModelScope.launch { preferencesStore.setRiskDefaults(balance, riskPct, clampedMinRr) }
        val cur = _state.value
        val updatedPlan = cur.smcResult?.let {
            MtfEngine.buildChartTradePlan(
                symbol = cur.selectedSymbol,
                smc = it,
                quote = cur.quotes[cur.selectedSymbol],
                minRiskReward = clampedMinRr,
                spreadGuard = preferences.value.spreadGuard
            )
        }
        _state.update {
            it.copy(
                mtfConfig = it.mtfConfig.copy(minRiskReward = clampedMinRr),
                chartSignalPlan = updatedPlan
            )
        }
        if (cur.candles.isNotEmpty() || cur.mtfResult != null) runMtfAnalysis()
    }

    fun updateSpreadGuard(config: SpreadGuardConfig, targetSymbol: String? = null) {
        viewModelScope.launch {
            preferencesStore.updateSpreadGuard(config)
            val cur = _state.value
            val updatedPlan = cur.smcResult?.let {
                MtfEngine.buildChartTradePlan(
                    symbol = cur.selectedSymbol,
                    smc = it,
                    quote = cur.quotes[cur.selectedSymbol],
                    minRiskReward = cur.mtfConfig.minRiskReward,
                    spreadGuard = config
                )
            }
            _state.update { it.copy(chartSignalPlan = updatedPlan) }
            if (cur.candles.isNotEmpty() || cur.mtfResult != null || cur.smcSnapshot != null) {
                runMtfAnalysis()
            }
            val latestPrefs = preferencesStore.preferencesFlow.first()
            val watched = latestPrefs.watchlistSymbols
            if (watched.isNotEmpty()) {
                runWatchlistSmcScan(force = true)
            }
            val targetClean = targetSymbol?.trim()?.uppercase()
            if (targetClean != null &&
                !targetClean.equals(cur.selectedSymbol, ignoreCase = true) &&
                targetClean !in watched
            ) {
                runWatchlistSmcScan(force = true, symbolsOverride = setOf(targetClean))
            }
        }
    }

    fun updateNotificationsEnabled(enabled: Boolean) {
        viewModelScope.launch { preferencesStore.setNotificationsEnabled(enabled) }
    }

    fun updateBackgroundMonitorEnabled(enabled: Boolean) {
        viewModelScope.launch { preferencesStore.setBackgroundMonitorEnabled(enabled) }
    }

    fun updateAutoSmcMonitorEnabled(enabled: Boolean) {
        viewModelScope.launch { preferencesStore.setAutoSmcMonitorEnabled(enabled) }
        _state.update { it.copy(autoMonitorStatus = it.autoMonitorStatus.copy(enabled = enabled)) }
    }

    fun saveGuestDrawing(drawing: SavedDrawing) {
        viewModelScope.launch { preferencesStore.saveGuestDrawing(drawing) }
    }

    fun deleteGuestDrawing(drawingId: String) {
        viewModelScope.launch { preferencesStore.deleteGuestDrawing(drawingId) }
    }

    fun saveGuestTrade(trade: JournalTrade) {
        viewModelScope.launch { preferencesStore.saveGuestTrade(trade) }
    }

    fun updateGuestTrade(tradeId: String, updates: Map<String, Any?>) {
        viewModelScope.launch { preferencesStore.updateGuestTrade(tradeId, updates) }
    }

    fun deleteGuestTrade(tradeId: String) {
        viewModelScope.launch { preferencesStore.deleteGuestTrade(tradeId) }
    }

    fun saveGuestAlert(alert: PriceAlert) {
        viewModelScope.launch { preferencesStore.saveGuestAlert(alert) }
    }

    fun toggleGuestAlert(alert: PriceAlert) {
        val next = if (alert.status == "ACTIVE") "PAUSED" else "ACTIVE"
        if (next == "ACTIVE") triggeredGuestAlertIds.remove(alert.id)
        viewModelScope.launch { preferencesStore.updateGuestAlert(alert.id, mapOf("status" to next)) }
    }

    fun deleteGuestAlert(alertId: String) {
        triggeredGuestAlertIds.remove(alertId)
        viewModelScope.launch { preferencesStore.deleteGuestAlert(alertId) }
    }

    fun saveGuestAnalysis(analysis: SavedAnalysis) {
        viewModelScope.launch { preferencesStore.saveGuestAnalysis(analysis) }
    }

    fun deleteGuestAnalysis(analysisId: String) {
        viewModelScope.launch { preferencesStore.deleteGuestAnalysis(analysisId) }
    }

    suspend fun readGuestMigrationSnapshot(): GuestMigrationSnapshot = GuestMigrationSnapshot(
        trades = preferencesStore.guestTradesFlow.first(),
        alerts = preferencesStore.guestAlertsFlow.first(),
        drawings = preferencesStore.guestDrawingsFlow.first(),
        analyses = preferencesStore.guestAnalysesFlow.first()
    )

    suspend fun clearMigratedGuestData(
        clearTrades: Boolean,
        clearAlerts: Boolean,
        clearDrawings: Boolean,
        clearAnalyses: Boolean
    ) {
        preferencesStore.clearGuestData(clearTrades, clearAlerts, clearDrawings, clearAnalyses)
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
                val eval = TradeLifecycleEngine.evaluatePriceAlert(alert, quotes[alert.symbol], sessMap[alert.symbol])
                    ?: return@forEach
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
        val maskedAcct = creds?.accountId?.let { if (it.length > 6) "••••${it.takeLast(4)}" else "••••" }.orEmpty()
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
        watchlistSmcScanJob?.cancel()
        watchlistJob?.cancel()
        wsJob?.cancel()
        dirWsJob?.cancel()
        oandaStreamJob?.cancel()
        onCleared()
        viewModelScope.cancel()
    }
}
