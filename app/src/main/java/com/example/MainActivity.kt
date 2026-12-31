package com.example

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Analytics
import androidx.compose.material.icons.filled.CandlestickChart
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.outlined.Analytics
import androidx.compose.material.icons.outlined.CandlestickChart
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Radar
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.credentials.CredentialManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.core.FormatUtils
import com.example.core.MarketMonitorService
import com.example.core.SignalNotificationHelper
import com.example.core.WatchlistSignalWorker
import com.example.core.configureAppCheck
import com.example.data.firebase.LkFxRepository
import com.example.data.firebase.signOutUser
import com.example.data.local.PreferencesStore
import com.example.ui.screens.AnalysisScreen
import com.example.ui.screens.AuthScreen
import com.example.ui.screens.ChartScreen
import com.example.ui.screens.DashboardScreen
import com.example.ui.screens.MoreTool
import com.example.ui.screens.MoreToolsHubScreen
import com.example.ui.screens.RiskCalcPrefill
import com.example.ui.screens.ScannerSignalsScreen
import com.example.data.model.AppNotification
import com.example.data.model.JournalTrade
import com.example.data.model.MarketBias
import com.example.data.model.PriceAlert
import com.example.data.model.SavedAnalysis
import com.example.data.model.SavedDrawing
import com.example.domain.engine.JournalAnalytics
import com.example.domain.engine.TradeLifecycleEngine
import com.example.ui.theme.AmberWarn
import com.example.ui.theme.EmeraldContainer
import com.example.ui.theme.EmeraldPrimary
import com.example.ui.theme.LKFXTheme
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.ObsidianSurface
import com.example.ui.theme.TextOnEmerald
import com.example.ui.theme.TextSecondary
import com.example.ui.viewmodel.DataUiState
import com.example.ui.viewmodel.TradingViewModel
import com.example.ui.viewmodel.UserDataViewModel
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import kotlinx.coroutines.launch

enum class TerminalTab(
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val tag: String
) {
    DASHBOARD("Home", Icons.Filled.Dashboard, Icons.Outlined.Dashboard, "nav_dashboard"),
    CHARTS("Charts", Icons.Filled.CandlestickChart, Icons.Outlined.CandlestickChart, "nav_charts"),
    ANALYSIS("Analysis", Icons.Filled.Analytics, Icons.Outlined.Analytics, "nav_analysis"),
    SIGNALS("Signals", Icons.Filled.Radar, Icons.Outlined.Radar, "nav_signals"),
    MORE("More", Icons.Filled.GridView, Icons.Outlined.GridView, "nav_more")
}

class MainActivity : ComponentActivity() {

    companion object {
        val pendingNavigationSymbol = mutableStateOf<String?>(null)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        handleNotificationNavigation(intent)

        // Ensure all system notification channels are registered immediately in Android OS App Info
        runCatching { SignalNotificationHelper.ensureChannel(this) }

        // STEP 1: Configure Firebase App Check with launch intent before UI or ViewModels.
        configureAppCheck(this, intent)

        enableEdgeToEdge()
        setContent {
            LKFXTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = ObsidianBg) {
                    LkFxRootApp()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        configureAppCheck(this, intent)
        handleNotificationNavigation(intent)
    }

    private fun handleNotificationNavigation(intent: Intent?) {
        val sym = intent?.getStringExtra(SignalNotificationHelper.EXTRA_NAV_SYMBOL)
        if (!sym.isNullOrBlank()) {
            pendingNavigationSymbol.value = sym.trim()
        }
    }
}

@Composable
private fun LkFxRootApp() {
    val context = LocalContext.current
    var guestMode by remember { mutableStateOf(false) }
    val pendingSym by MainActivity.pendingNavigationSymbol

    val firebaseReady = remember(context) {
        try {
            FirebaseApp.getApps(context).isNotEmpty()
        } catch (_: Exception) {
            false
        }
    }

    // If app was opened by touching a notification, ensure we enter terminal directly
    LaunchedEffect(pendingSym, firebaseReady) {
        val signedIn = if (firebaseReady) runCatching { Firebase.auth.currentUser != null }.getOrDefault(false) else false
        if (pendingSym != null && !signedIn) {
            guestMode = true
        }
    }

    if (!firebaseReady) {
        if (guestMode) {
            AuthenticatedTerminal(
                uid = null,
                userEmail = null,
                userDisplayName = null,
                onRequestSignIn = { guestMode = false }
            )
        } else {
            MissingFirebaseConfigScreen(
                onContinueWithoutAccount = { guestMode = true }
            )
        }
        return
    }

    var currentUser by remember {
        mutableStateOf(runCatching { Firebase.auth.currentUser }.getOrNull())
    }
    DisposableEffect(Unit) {
        val auth = runCatching { Firebase.auth }.getOrNull()
        val listener = FirebaseAuth.AuthStateListener { a ->
            currentUser = a.currentUser
            if (a.currentUser != null) guestMode = false
        }
        auth?.addAuthStateListener(listener)
        onDispose { auth?.removeAuthStateListener(listener) }
    }

    val activeUser = currentUser
    when {
        activeUser != null -> {
            key(activeUser.uid) {
                AuthenticatedTerminal(
                    uid = activeUser.uid,
                    userEmail = activeUser.email,
                    userDisplayName = activeUser.displayName,
                    onRequestSignIn = { guestMode = false }
                )
            }
        }
        guestMode -> {
            key("guest_mode") {
                AuthenticatedTerminal(
                    uid = null,
                    userEmail = null,
                    userDisplayName = null,
                    onRequestSignIn = { guestMode = false }
                )
            }
        }
        else -> {
            AuthScreen(
                onAuthSuccess = { currentUser = runCatching { Firebase.auth.currentUser }.getOrNull() },
                onContinueWithoutAccount = { guestMode = true }
            )
        }
    }
}

@Composable
private fun MissingFirebaseConfigScreen(
    onContinueWithoutAccount: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            color = ObsidianSurface,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.widthIn(max = 460.dp)
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.WarningAmber,
                    contentDescription = "Configuration required",
                    tint = AmberWarn,
                    modifier = Modifier.size(44.dp)
                )
                Text(
                    text = "Firebase Config Missing",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = "This APK was built without app/google-services.json, so Google Sign-In and cloud sync cannot initialize yet.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextSecondary,
                    textAlign = TextAlign.Center
                )
                Button(
                    onClick = onContinueWithoutAccount,
                    colors = ButtonDefaults.buttonColors(containerColor = EmeraldPrimary, contentColor = TextOnEmerald),
                    modifier = Modifier.height(48.dp)
                ) {
                    Text("Open Live Terminal (No Account)")
                }
            }
        }
    }
}

@Composable
private fun AuthenticatedTerminal(
    uid: String?,
    userEmail: String?,
    userDisplayName: String?,
    onRequestSignIn: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val isGuest = uid == null
    val credentialManager = remember(isGuest) {
        if (!isGuest) runCatching { CredentialManager.create(context) }.getOrNull() else null
    }

    val tradingVm: TradingViewModel = viewModel(
        key = "trading_${uid ?: "guest"}",
        factory = viewModelFactory {
            initializer { TradingViewModel(PreferencesStore(context.applicationContext), context.applicationContext) }
        }
    )
    // Firestore repository is strictly gated behind a verified Google Sign-In UID.
    val userVm: UserDataViewModel? = if (uid != null) {
        viewModel(
            key = "user_$uid",
            factory = viewModelFactory {
                initializer { UserDataViewModel(LkFxRepository(context.applicationContext)) }
            }
        )
    } else null

    val marketState by tradingVm.state.collectAsStateWithLifecycle()
    val prefs by tradingVm.preferences.collectAsStateWithLifecycle()
    val guestDrawings by tradingVm.guestDrawings.collectAsStateWithLifecycle()
    val guestTrades by tradingVm.guestTrades.collectAsStateWithLifecycle()
    val guestAlerts by tradingVm.guestAlerts.collectAsStateWithLifecycle()
    val guestAnalyses by tradingVm.guestAnalyses.collectAsStateWithLifecycle()

    val guestCloudMsg = "Sign in with Google (More → Settings) to sync across devices."
    val guestNotifMsg = "In Guest mode, alerts trigger Android notifications & banners directly. Sign in for cloud inbox history."
    val tradesState: DataUiState<List<JournalTrade>> = userVm?.tradesState?.collectAsStateWithLifecycle()?.value
        ?: DataUiState.Success(guestTrades)
    val analysesState: DataUiState<List<SavedAnalysis>> = userVm?.analysesState?.collectAsStateWithLifecycle()?.value
        ?: DataUiState.Success(guestAnalyses)
    val alertsState: DataUiState<List<PriceAlert>> = userVm?.alertsState?.collectAsStateWithLifecycle()?.value
        ?: DataUiState.Success(guestAlerts)
    val drawingsState: DataUiState<List<SavedDrawing>> = userVm?.drawingsState?.collectAsStateWithLifecycle()?.value
        ?: DataUiState.Success(guestDrawings)
    val notificationsState: DataUiState<List<AppNotification>> = userVm?.notificationsState?.collectAsStateWithLifecycle()?.value
        ?: DataUiState.Error(guestNotifMsg)
    val performance = userVm?.performanceSummary?.collectAsStateWithLifecycle()?.value
        ?: remember(guestTrades) { JournalAnalytics.compute(guestTrades) }
    val actionMessage = userVm?.actionMessage?.collectAsStateWithLifecycle()?.value

    val snackbarHostState = remember { SnackbarHostState() }
    val showGuestHint: () -> Unit = {
        scope.launch { snackbarHostState.showSnackbar(guestCloudMsg) }
    }
    LaunchedEffect(actionMessage) {
        actionMessage?.let {
            snackbarHostState.showSnackbar(it)
            userVm?.clearActionMessage()
        }
    }

    val notifPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && prefs.notificationsEnabled && prefs.backgroundMonitorEnabled) {
            val activeAlerts = (alertsState as? DataUiState.Success)?.data?.any { it.status == "ACTIVE" } == true
            val openTrades = (tradesState as? DataUiState.Success)?.data?.any { it.status == "OPEN" } == true
            if (prefs.watchlistSymbols.isNotEmpty() || activeAlerts || openTrades) {
                MarketMonitorService.start(context)
            }
        }
    }
    LaunchedEffect(prefs.notificationsEnabled) {
        if (prefs.notificationsEnabled &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !SignalNotificationHelper.hasNotificationPermission(context)
        ) {
            val permPrefs = context.getSharedPreferences("lkfx_notif_prompt", android.content.Context.MODE_PRIVATE)
            if (!permPrefs.getBoolean("prompted_once_v1", false)) {
                permPrefs.edit().putBoolean("prompted_once_v1", true).apply()
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
    val handleToggleWatchlist: (String) -> Unit = { sym ->
        val adding = sym.uppercase() !in prefs.manualWatchlistSymbols
        tradingVm.toggleWatchlist(sym)
        if (adding && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !SignalNotificationHelper.hasNotificationPermission(context)
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        scope.launch {
            snackbarHostState.showSnackbar(
                if (adding) "$sym pinned to Manual Watchlist." else "$sym unpinned from Manual Watchlist."
            )
        }
    }

    // Migrate any locally created Guest records (trades, alerts, drawings, analyses) when signing into Google
    LaunchedEffect(uid) {
        tradingVm.setUserScope(uid)
    }

    LaunchedEffect(uid, userVm) {
        if (uid != null && userVm != null) {
            userVm.migrateGuestRecords(
                loadSnapshot = { tradingVm.readGuestMigrationSnapshot() },
                onClearMigrated = { tr, al, dr, an ->
                    tradingVm.clearMigratedGuestData(tr, al, dr, an)
                }
            )
        }
    }

    // Schedule / cancel WorkManager background monitor & continuous Foreground Sentinel Service
    LaunchedEffect(
        prefs.notificationsEnabled,
        prefs.backgroundMonitorEnabled,
        prefs.watchlistSymbols,
        alertsState,
        tradesState
    ) {
        val activeAlerts = (alertsState as? DataUiState.Success)?.data?.any { it.status == "ACTIVE" } == true
        val openTrades = (tradesState as? DataUiState.Success)?.data?.any { it.status == "OPEN" } == true
        val hasTargets = prefs.watchlistSymbols.isNotEmpty() || activeAlerts || openTrades

        WatchlistSignalWorker.syncSchedule(
            context = context,
            enabled = prefs.notificationsEnabled,
            hasWatchlist = prefs.watchlistSymbols.isNotEmpty(),
            hasActiveAlerts = isGuest && activeAlerts
        )

        if (prefs.notificationsEnabled && prefs.backgroundMonitorEnabled && hasTargets &&
            SignalNotificationHelper.hasNotificationPermission(context)
        ) {
            if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                MarketMonitorService.start(context)
            }
        } else if (!prefs.notificationsEnabled || !prefs.backgroundMonitorEnabled || !hasTargets) {
            MarketMonitorService.stop(context)
        }
    }

    // Approved deterministic 3-TF SMC signal notifications
    LaunchedEffect(tradingVm, userVm, prefs.timezoneId) {
        SignalNotificationHelper.ensureChannel(context)
        tradingVm.smcSignalEvents.collect { snap ->
            if (!snap.isApprovedSignal) return@collect
            val plan = snap.signalPlan ?: return@collect
            val posted = SignalNotificationHelper.notifySmcTradeSignal(context = context, snapshot = snap, tzId = prefs.timezoneId)
            val failReason = when {
                posted -> null
                !SignalNotificationHelper.hasNotificationPermission(context) -> "POST_NOTIFICATIONS denied"
                !SignalNotificationHelper.isChannelEnabled(context, SignalNotificationHelper.CHANNEL_CONFIRMED) -> "Channel muted"
                else -> "Notification blocked or failed"
            }
            tradingVm.recordSignalNotificationOutcome(snap.eventKey, posted, failReason)
            if (!posted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !SignalNotificationHelper.hasNotificationPermission(context)
            ) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            val entry = FormatUtils.formatPrice(plan.entryMid, snap.symbol)
            val sl = FormatUtils.formatPrice(plan.stopLoss, snap.symbol)
            val tp1 = FormatUtils.formatPrice(plan.takeProfit1, snap.symbol)
            val tp2 = FormatUtils.formatPrice(plan.takeProfit2, snap.symbol)
            val summary = "${plan.direction.label} Entry $entry · SL $sl · TP1 $tp1 · TP2 $tp2"
            userVm?.logSignalNotification(
                symbol = snap.symbol,
                title = "LK_FX — ${snap.symbol} ${plan.direction.label} CONFIRMED",
                message = "$summary · ${snap.dtf.timeframe}→${snap.etf.timeframe}→${snap.cetf.timeframe}"
            )
            snackbarHostState.showSnackbar("SMC ${snap.symbol}: $summary")
        }
    }

    // SMC signal lifecycle notifications (Entry, TP1, Breakeven, TP2, SL, Expired, Invalidated)
    LaunchedEffect(tradingVm, userVm, prefs.timezoneId) {
        SignalNotificationHelper.ensureChannel(context)
        tradingVm.smcLifecycleEvents.collect { evt ->
            val posted = SignalNotificationHelper.notifySmcLifecycleUpdate(
                context = context,
                snapshot = evt.snapshot,
                newStatus = evt.newStatus,
                livePrice = evt.livePrice,
                tzId = prefs.timezoneId
            )
            val failReason = if (posted) null else "Notification blocked or channel muted"
            tradingVm.recordLifecycleNotificationOutcome(evt.snapshot.id, evt.newStatus, posted, failReason)
            val liveStr = FormatUtils.formatPrice(evt.livePrice, evt.snapshot.symbol)
            val msg = "${evt.newStatus.label} @ $liveStr"
            userVm?.logSignalNotification(
                symbol = evt.snapshot.symbol,
                title = "${evt.snapshot.symbol} · ${evt.newStatus.label}",
                message = msg
            )
            snackbarHostState.showSnackbar("${evt.snapshot.symbol}: $msg")
        }
    }

    // Dispatch Android phone notifications + snackbar for triggered Price Alerts
    LaunchedEffect(userVm) {
        if (userVm == null) return@LaunchedEffect
        SignalNotificationHelper.ensureChannel(context)
        userVm.priceAlertEvents.collect { evt ->
            SignalNotificationHelper.notifyPriceAlert(
                context = context,
                symbol = evt.symbol,
                title = evt.title,
                message = evt.message
            )
            snackbarHostState.showSnackbar("${evt.title}: ${evt.message}")
        }
    }

    // Dispatch Android phone notifications + snackbar for open Journal trade TP/SL/+1R milestones
    LaunchedEffect(userVm) {
        if (userVm == null) return@LaunchedEffect
        SignalNotificationHelper.ensureChannel(context)
        userVm.openTradeEvents.collect { evt ->
            SignalNotificationHelper.notifyOpenTradeMilestone(
                context = context,
                tradeId = evt.tradeId,
                symbol = evt.symbol,
                direction = evt.direction,
                milestoneLabel = evt.milestoneLabel,
                livePrice = evt.livePrice,
                entryPrice = evt.entryPrice,
                stopLoss = evt.stopLoss,
                takeProfit = evt.takeProfit
            )
            snackbarHostState.showSnackbar("Journal ${evt.symbol}: ${evt.milestoneLabel}")
        }
    }

    // Monitor live quotes against user's active price alerts and open Journal trades
    LaunchedEffect(marketState.quotes, marketState.sessionLevelsBySymbol, userVm, guestAlerts, prefs.notificationsEnabled) {
        if (marketState.quotes.isNotEmpty()) {
            if (userVm != null) {
                userVm.evaluateAlerts(marketState.quotes, prefs.notificationsEnabled, marketState.sessionLevelsBySymbol)
                userVm.evaluateOpenTrades(marketState.quotes, prefs.notificationsEnabled)
            } else {
                SignalNotificationHelper.ensureChannel(context)
                tradingVm.evaluateGuestAlerts(prefs.notificationsEnabled) { evt ->
                    SignalNotificationHelper.notifyPriceAlert(
                        context = context,
                        symbol = evt.symbol,
                        title = evt.title,
                        message = evt.message
                    )
                    scope.launch { snackbarHostState.showSnackbar("${evt.title}: ${evt.message}") }
                }
            }
        }
    }

    var currentTab by remember { mutableStateOf(TerminalTab.DASHBOARD) }
    var selectedMoreTool by remember { mutableStateOf<MoreTool?>(null) }
    var riskCalcPrefill by remember { mutableStateOf<RiskCalcPrefill?>(null) }

    // When a notification is touched, navigate straight to the full-screen chart for that pair
    val pendingNavSymbol by MainActivity.pendingNavigationSymbol
    LaunchedEffect(pendingNavSymbol) {
        pendingNavSymbol?.let { sym ->
            tradingVm.selectInstrument(sym)
            currentTab = TerminalTab.CHARTS
            selectedMoreTool = null
            MainActivity.pendingNavigationSymbol.value = null
        }
    }

    val openRiskCalc: (String, MarketBias, Double, Double, Double) -> Unit = { sym, dir, entry, sl, tp ->
        riskCalcPrefill = RiskCalcPrefill(sym, dir, entry, sl, tp)
        selectedMoreTool = MoreTool.JOURNAL
        currentTab = TerminalTab.MORE
    }

    if (currentTab != TerminalTab.DASHBOARD && selectedMoreTool == null) {
        BackHandler { currentTab = TerminalTab.DASHBOARD }
    }

    val activeAlertsCount = (alertsState as? DataUiState.Success)?.data?.count { it.status == "ACTIVE" } ?: 0
    val unreadNotifsCount = (notificationsState as? DataUiState.Success)?.data?.count { it.unread } ?: 0
    val savedDrawings = (drawingsState as? DataUiState.Success)?.data.orEmpty()
    val allTradesList = (tradesState as? DataUiState.Success)?.data.orEmpty()
    val openFloatingPnl = remember(allTradesList, marketState.quotes) {
        val openList = allTradesList.filter { it.status == "OPEN" }
        if (openList.isEmpty()) null
        else openList.mapNotNull { TradeLifecycleEngine.evaluateOpenTrade(it, marketState.quotes).floatingPnlUsd }
            .takeIf { it.isNotEmpty() }
            ?.sum()
    }
    val dailyLossLimitReached = remember(allTradesList, prefs.accountBalance) {
        TradeLifecycleEngine.isDailyLossLimitReached(allTradesList, prefs.accountBalance)
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isExpanded = maxWidth >= 600.dp

        val mainContent: @Composable () -> Unit = {
            when (currentTab) {
                TerminalTab.DASHBOARD -> DashboardScreen(
                    state = marketState,
                    tzId = prefs.timezoneId,
                    performance = performance,
                    activeAlertsCount = activeAlertsCount,
                    unreadNotifsCount = unreadNotifsCount,
                    watchlistSymbols = prefs.watchlistSymbols,
                    defaultBalance = prefs.accountBalance,
                    defaultRiskPct = prefs.riskPercent,
                    openFloatingPnl = openFloatingPnl,
                    dailyLossLimitReached = dailyLossLimitReached,
                    onSelectSymbol = { tradingVm.selectInstrument(it) },
                    onToggleWatchlist = handleToggleWatchlist,
                    onRefresh = {
                        tradingVm.refreshQuotes()
                        tradingVm.loadSelectedChart(force = true)
                    },
                    onOpenChart = { currentTab = TerminalTab.CHARTS },
                    onOpenAnalysis = { currentTab = TerminalTab.ANALYSIS },
                    onOpenAlerts = {
                        selectedMoreTool = MoreTool.ALERTS
                        currentTab = TerminalTab.MORE
                    },
                    onOpenJournal = {
                        riskCalcPrefill = null
                        selectedMoreTool = MoreTool.JOURNAL
                        currentTab = TerminalTab.MORE
                    },
                    onSendToRiskCalc = openRiskCalc
                )
                TerminalTab.CHARTS -> ChartScreen(
                    state = marketState,
                    tzId = prefs.timezoneId,
                    overlays = prefs.overlays,
                    savedDrawings = savedDrawings,
                    manualWatchlistSymbols = prefs.manualWatchlistSymbols,
                    autoWatchlistSymbols = prefs.autoWatchlistSymbols,
                    defaultBalance = prefs.accountBalance,
                    defaultRiskPct = prefs.riskPercent,
                    onSelectSymbol = { tradingVm.selectInstrument(it) },
                    onSelectTimeframe = { tradingVm.selectTimeframe(it) },
                    onSelectDirectionTimeframe = { tradingVm.selectDirectionTimeframe(it) },
                    onSelectCetfView = { tradingVm.loadCetfChart(force = false) },
                    onSyncChartsToMtf = { tradingVm.syncChartTimeframesWithMtf() },
                    onRefresh = { tradingVm.loadSelectedChart(force = true) },
                    onUpdateOverlays = { tradingVm.updateOverlays(it) },
                    onSaveDrawing = {
                        if (userVm != null) {
                            userVm.saveDrawing(it)
                        } else {
                            tradingVm.saveGuestDrawing(it)
                            scope.launch { snackbarHostState.showSnackbar("Drawing saved locally (Guest mode).") }
                        }
                    },
                    onDeleteDrawing = {
                        if (userVm != null) userVm.deleteDrawing(it) else tradingVm.deleteGuestDrawing(it)
                    },
                    onToggleWatchlist = handleToggleWatchlist,
                    onAddAlert = {
                        if (userVm != null) {
                            userVm.addAlert(it)
                        } else {
                            tradingVm.saveGuestAlert(it)
                            scope.launch { snackbarHostState.showSnackbar("Price alert saved locally (Guest mode).") }
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            !SignalNotificationHelper.hasNotificationPermission(context)
                        ) {
                            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    },
                    onLogSignalToJournal = {
                        if (userVm != null) {
                            userVm.addTrade(it)
                        } else {
                            tradingVm.saveGuestTrade(it)
                            scope.launch { snackbarHostState.showSnackbar("Trade logged locally (Guest mode).") }
                        }
                        riskCalcPrefill = null
                        selectedMoreTool = MoreTool.JOURNAL
                        currentTab = TerminalTab.MORE
                    },
                    onSendToRiskCalc = openRiskCalc,
                )
                TerminalTab.ANALYSIS -> AnalysisScreen(
                    state = marketState,
                    tzId = prefs.timezoneId,
                    manualWatchlistCount = prefs.manualWatchlistSymbols.size,
                    autoWatchlistCount = prefs.autoWatchlistSymbols.size,
                    defaultBalance = prefs.accountBalance,
                    defaultRiskPct = prefs.riskPercent,
                    onUpdateMtfConfig = { tradingVm.updateMtfConfig(it) },
                    onRunMtf = { tradingVm.runMtfAnalysis() },
                    onArchiveAnalysis = {
                        if (userVm != null) {
                            userVm.saveAnalysis(it)
                        } else {
                            tradingVm.saveGuestAnalysis(it)
                            scope.launch { snackbarHostState.showSnackbar("Snapshot archived locally (Guest mode).") }
                        }
                    },
                    onAddAlert = {
                        if (userVm != null) {
                            userVm.addAlert(it)
                        } else {
                            tradingVm.saveGuestAlert(it)
                            scope.launch { snackbarHostState.showSnackbar("Price alert saved locally (Guest mode).") }
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            !SignalNotificationHelper.hasNotificationPermission(context)
                        ) {
                            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    },
                    onLogSignalToJournal = {
                        if (userVm != null) {
                            userVm.addTrade(it)
                        } else {
                            tradingVm.saveGuestTrade(it)
                            scope.launch { snackbarHostState.showSnackbar("Trade logged locally (Guest mode).") }
                        }
                        riskCalcPrefill = null
                        selectedMoreTool = MoreTool.JOURNAL
                        currentTab = TerminalTab.MORE
                    },
                    onOpenSavedAnalyses = {
                        selectedMoreTool = MoreTool.ANALYSES
                        currentTab = TerminalTab.MORE
                    },
                    onInspectSymbol = {
                        tradingVm.selectInstrument(it)
                        currentTab = TerminalTab.CHARTS
                    },
                    onSendToRiskCalc = openRiskCalc,
                    onToggleAutoSmcMonitor = { enabled -> tradingVm.updateAutoSmcMonitorEnabled(enabled) },
                    onScanWatchlistSmc = { force -> tradingVm.runWatchlistSmcScan(force = force) },
                    spreadGuardConfig = prefs.spreadGuard,
                    onUpdateSpreadGuard = { cfg, sym ->
                        tradingVm.updateSpreadGuard(cfg, sym)
                        scope.launch { snackbarHostState.showSnackbar("Spread guard updated. Re-evaluating setups...") }
                    }
                )
                TerminalTab.SIGNALS -> ScannerSignalsScreen(
                    state = marketState,
                    manualWatchlistSymbols = prefs.manualWatchlistSymbols,
                    autoWatchlistSymbols = prefs.autoWatchlistSymbols,
                    defaultBalance = prefs.accountBalance,
                    defaultRiskPct = prefs.riskPercent,
                    onRunScan = { tradingVm.runMarketScanner() },
                    onCheckWatchlist = { tradingVm.runWatchlistSmcScan(force = true) },
                    onToggleWatchlist = handleToggleWatchlist,
                    onInspectSymbol = {
                        tradingVm.selectInstrument(it)
                        currentTab = TerminalTab.CHARTS
                    },
                    onLogSignalToJournal = {
                        if (userVm != null) {
                            userVm.addTrade(it)
                        } else {
                            tradingVm.saveGuestTrade(it)
                            scope.launch { snackbarHostState.showSnackbar("Trade logged locally (Guest mode).") }
                        }
                        riskCalcPrefill = null
                        selectedMoreTool = MoreTool.JOURNAL
                        currentTab = TerminalTab.MORE
                    },
                    onUpdateMtfConfig = { tradingVm.updateMtfConfig(it) },
                    onSendToRiskCalc = openRiskCalc,
                    spreadGuardConfig = prefs.spreadGuard,
                    onUpdateSpreadGuard = { cfg, sym ->
                        tradingVm.updateSpreadGuard(cfg, sym)
                        scope.launch { snackbarHostState.showSnackbar("Spread guard updated. Re-evaluating setups...") }
                    }
                )
                TerminalTab.MORE -> MoreToolsHubScreen(
                    selectedTool = selectedMoreTool,
                    onSelectTool = {
                        if (it != MoreTool.JOURNAL) riskCalcPrefill = null
                        selectedMoreTool = it
                    },
                    marketState = marketState,
                    prefs = prefs,
                    tradesState = tradesState,
                    analysesState = analysesState,
                    alertsState = alertsState,
                    notificationsState = notificationsState,
                    performance = performance,
                    userEmail = userEmail,
                    userDisplayName = userDisplayName,
                    isGuest = isGuest,
                    onSignInRequest = onRequestSignIn,
                    onAddTrade = {
                        if (userVm != null) userVm.addTrade(it) else {
                            tradingVm.saveGuestTrade(it)
                            scope.launch { snackbarHostState.showSnackbar("Trade saved locally (Guest mode).") }
                        }
                    },
                    onUpdateTrade = { id, map ->
                        if (userVm != null) userVm.updateTrade(id, map) else tradingVm.updateGuestTrade(id, map)
                    },
                    onDeleteTrade = {
                        if (userVm != null) userVm.deleteTrade(it) else tradingVm.deleteGuestTrade(it)
                    },
                    onDeleteAnalysis = {
                        if (userVm != null) userVm.deleteAnalysis(it) else tradingVm.deleteGuestAnalysis(it)
                    },
                    onInspectSymbol = { sym ->
                        tradingVm.selectInstrument(sym)
                        selectedMoreTool = null
                        currentTab = TerminalTab.CHARTS
                    },
                    onPlotSessionLevels = {
                        tradingVm.updateOverlays(prefs.overlays.copy(showSessionLevels = true))
                        selectedMoreTool = null
                        currentTab = TerminalTab.CHARTS
                    },
                    onAddAlert = {
                        if (userVm != null) userVm.addAlert(it) else {
                            tradingVm.saveGuestAlert(it)
                            scope.launch { snackbarHostState.showSnackbar("Price alert saved locally (Guest mode).") }
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            !SignalNotificationHelper.hasNotificationPermission(context)
                        ) {
                            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    },
                    onToggleAlert = {
                        if (userVm != null) userVm.toggleAlertStatus(it) else tradingVm.toggleGuestAlert(it)
                    },
                    onDeleteAlert = {
                        if (userVm != null) userVm.deleteAlert(it) else tradingVm.deleteGuestAlert(it)
                    },
                    onMarkNotifRead = { if (userVm != null) userVm.markNotificationRead(it) else showGuestHint() },
                    onMarkAllNotifRead = { if (userVm != null) userVm.markAllNotificationsRead() else showGuestHint() },
                    onDeleteNotif = { if (userVm != null) userVm.deleteNotification(it) else showGuestHint() },
                    onClearReadNotifs = { if (userVm != null) userVm.clearReadNotifications() else showGuestHint() },
                    onRefreshNews = { tradingVm.fetchNews() },
                    onRefreshCalendar = { tradingVm.fetchEconomicCalendar(forceRefresh = true) },
                    riskPrefill = riskCalcPrefill,
                    onSaveOandaCredentials = { tok, acct, env -> tradingVm.saveAndTestOandaCredentials(tok, acct, env) },
                    onClearOandaCredentials = { tradingVm.clearOandaCredentials() },
                    onTimezoneChange = { tradingVm.updateTimezone(it) },
                    onUpdateMtfConfig = { tradingVm.updateMtfConfig(it) },
                    onRiskDefaultsChange = { b, r, rr -> tradingVm.updateRiskDefaults(b, r, rr) },
                    onUpdateSpreadGuard = { cfg ->
                        tradingVm.updateSpreadGuard(cfg, marketState.selectedSymbol)
                        scope.launch { snackbarHostState.showSnackbar("Live quote & spread guard saved. Re-evaluating...") }
                    },
                    onSmcConfigChange = { ext, intB, bm -> tradingVm.updateSmcConfig(ext, intB, bm) },
                    onNotificationsToggle = { tradingVm.updateNotificationsEnabled(it) },
                    onBackgroundMonitorToggle = { enabled ->
                        tradingVm.updateBackgroundMonitorEnabled(enabled)
                        if (enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            !SignalNotificationHelper.hasNotificationPermission(context)
                        ) {
                            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    },
                    onSignOut = {
                        credentialManager?.let { cm -> signOutUser(cm, scope) } ?: onRequestSignIn()
                    }
                )
            }
        }

        if (isExpanded) {
            Scaffold(
                containerColor = ObsidianBg,
                snackbarHost = { SnackbarHost(snackbarHostState) },
                contentWindowInsets = WindowInsets.safeDrawing
            ) { padding ->
                Row(modifier = Modifier.fillMaxSize().padding(padding)) {
                    NavigationRail(containerColor = ObsidianSurface) {
                        TerminalTab.entries.forEach { tab ->
                            val selected = currentTab == tab
                            NavigationRailItem(
                                selected = selected,
                                onClick = {
                                    if (tab != TerminalTab.MORE) {
                                        selectedMoreTool = null
                                        riskCalcPrefill = null
                                    }
                                    currentTab = tab
                                },
                                icon = {
                                    Icon(
                                        if (selected) tab.selectedIcon else tab.unselectedIcon,
                                        contentDescription = tab.label
                                    )
                                },
                                label = { Text(tab.label) },
                                modifier = Modifier.testTag(tab.tag)
                            )
                        }
                    }
                    Box(modifier = Modifier.weight(1f)) { mainContent() }
                }
            }
        } else {
            Scaffold(
                containerColor = ObsidianBg,
                snackbarHost = { SnackbarHost(snackbarHostState) },
                contentWindowInsets = WindowInsets.safeDrawing,
                bottomBar = {
                    NavigationBar(containerColor = ObsidianSurface) {
                        TerminalTab.entries.forEach { tab ->
                            val selected = currentTab == tab
                            NavigationBarItem(
                                selected = selected,
                                onClick = {
                                    if (tab != TerminalTab.MORE) {
                                        selectedMoreTool = null
                                        riskCalcPrefill = null
                                    }
                                    currentTab = tab
                                },
                                icon = {
                                    Icon(
                                        if (selected) tab.selectedIcon else tab.unselectedIcon,
                                        contentDescription = tab.label
                                    )
                                },
                                label = {
                                    Text(
                                        tab.label,
                                        style = MaterialTheme.typography.bodySmall.copy(
                                            fontWeight = if (selected) androidx.compose.ui.text.font.FontWeight.SemiBold else androidx.compose.ui.text.font.FontWeight.Medium
                                        ),
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = EmeraldPrimary,
                                    selectedTextColor = EmeraldPrimary,
                                    indicatorColor = EmeraldContainer,
                                    unselectedIconColor = TextSecondary,
                                    unselectedTextColor = TextSecondary
                                ),
                                modifier = Modifier.testTag(tab.tag)
                            )
                        }
                    }
                }
            ) { padding ->
                Box(modifier = Modifier.fillMaxSize().padding(padding)) {
                    mainContent()
                }
            }
        }
    }
}
