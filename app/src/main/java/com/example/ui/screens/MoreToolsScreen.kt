package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Book
import androidx.compose.material.icons.outlined.Bookmarks
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.local.AppPreferences
import com.example.data.model.AiProviderConfig
import com.example.data.model.AiProviderSlot
import com.example.data.model.AppNotification
import com.example.data.model.BreakMethod
import com.example.data.model.JournalTrade
import com.example.data.model.PriceAlert
import com.example.data.model.SavedAnalysis
import com.example.domain.engine.PerformanceSummary
import com.example.ui.components.SectionHeader
import com.example.ui.components.TerminalCard
import com.example.ui.theme.CyanInfo
import com.example.ui.theme.EmeraldPrimary
import com.example.ui.theme.GoldAccent
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.TextTertiary
import com.example.ui.theme.VioletAi
import com.example.ui.viewmodel.DataUiState
import com.example.ui.viewmodel.MarketUiState

enum class MoreTool(val title: String, val subtitle: String, val icon: ImageVector, val tint: Color) {
    JOURNAL("Trading Journal & Analytics", "Log trades, equity curve, strategies & risk calc", Icons.Outlined.Book, EmeraldPrimary),
    ANALYSES("Saved Analyses & Reports", "Review archived MTF snapshots & Gemini AI reports", Icons.Outlined.Bookmarks, VioletAi),
    SESSIONS("Trading Sessions & Killzones", "DST-accurate sessions, ICT killzones & OHLC levels", Icons.Outlined.Schedule, GoldAccent),
    CALENDAR("Economic Calendar & News", "High-impact macro schedule & verified ECB RSS headlines", Icons.Outlined.CalendarMonth, CyanInfo),
    ALERTS("Price Alerts & Notifications", "Active crossing alerts & notification centre", Icons.Outlined.NotificationsActive, GoldAccent),
    AI_PROVIDERS("AI Providers", "Watchlist AI failover: Firebase Gemini, Backup #1/#2 & OpenAI", Icons.Outlined.AutoAwesome, VioletAi),
    SETTINGS("Settings & Account", "Timezone, SMC engine rules, profile & account", Icons.Outlined.Settings, TextSecondary)
}

@Composable
fun MoreToolsHubScreen(
    selectedTool: MoreTool?,
    onSelectTool: (MoreTool?) -> Unit,
    marketState: MarketUiState,
    prefs: AppPreferences,
    aiConfigs: List<AiProviderConfig>,
    tradesState: DataUiState<List<JournalTrade>>,
    analysesState: DataUiState<List<SavedAnalysis>> = DataUiState.Success(emptyList()),
    alertsState: DataUiState<List<PriceAlert>>,
    notificationsState: DataUiState<List<AppNotification>>,
    performance: PerformanceSummary,
    userEmail: String?,
    userDisplayName: String?,
    onAddTrade: (JournalTrade) -> Unit,
    onUpdateTrade: (String, Map<String, Any?>) -> Unit,
    onDeleteTrade: (String) -> Unit,
    onDeleteAnalysis: (String) -> Unit = {},
    onInspectSymbol: (String) -> Unit = {},
    onPlotSessionLevels: () -> Unit = {},
    onAddAlert: (PriceAlert) -> Unit,
    onToggleAlert: (PriceAlert) -> Unit,
    onDeleteAlert: (String) -> Unit,
    onMarkNotifRead: (String) -> Unit,
    onMarkAllNotifRead: () -> Unit = {},
    onDeleteNotif: (String) -> Unit,
    onClearReadNotifs: () -> Unit = {},
    onRefreshNews: () -> Unit,
    onRefreshCalendar: () -> Unit = {},
    riskPrefill: RiskCalcPrefill? = null,
    onSaveTauric: (AiProviderSlot, String, String, String, Boolean) -> Unit,
    onSaveTestCustomGeminiKey: (com.example.data.ai.GeminiJobRole, String, String) -> Unit = { _, _, _ -> },
    onSaveTestOpenAiKey: (String, String) -> Unit = { _, _ -> },
    onClearOpenAiKey: () -> Unit = {},
    onTestCustomGeminiKey: (com.example.data.ai.GeminiJobRole, String, String) -> Unit = { _, _, _ -> },
    onClearCustomGeminiKey: (com.example.data.ai.GeminiJobRole) -> Unit = {},
    onSaveOandaCredentials: (String, String, String) -> Unit = { _, _, _ -> },
    onClearOandaCredentials: () -> Unit = {},
    onTimezoneChange: (String) -> Unit,
    onUpdateMtfConfig: (com.example.data.model.MtfConfig) -> Unit = {},
    onRiskDefaultsChange: (Double, Double, Double) -> Unit = { _, _, _ -> },
    onSmcConfigChange: (Int, Int, BreakMethod) -> Unit,
    onNotificationsToggle: (Boolean) -> Unit,
    onBackgroundMonitorToggle: (Boolean) -> Unit = {},
    onSignOut: () -> Unit,
    isGuest: Boolean = false,
    onSignInRequest: () -> Unit = {}
) {
    if (selectedTool != null) {
        BackHandler { onSelectTool(null) }
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().height(56.dp).padding(end = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = { onSelectTool(null) }) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
                Text(
                    selectedTool.title,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            when (selectedTool) {
                MoreTool.JOURNAL -> JournalPerformanceScreen(
                    tradesState = tradesState,
                    performance = performance,
                    quotes = marketState.quotes,
                    defaultBalance = prefs.accountBalance,
                    defaultRiskPct = prefs.riskPercent,
                    defaultMinRr = prefs.minRiskReward,
                    riskPrefill = riskPrefill,
                    onSaveRiskDefaults = onRiskDefaultsChange,
                    onAddTrade = onAddTrade,
                    onUpdateTrade = onUpdateTrade,
                    onDeleteTrade = onDeleteTrade
                )
                MoreTool.ANALYSES -> SavedAnalysesScreen(
                    analysesState = analysesState,
                    tzId = prefs.timezoneId,
                    isGuest = isGuest,
                    onInspectSymbol = onInspectSymbol,
                    onDeleteAnalysis = onDeleteAnalysis,
                    onSignInRequest = onSignInRequest
                )
                MoreTool.SESSIONS -> SessionsScreen(
                    state = marketState,
                    tzId = prefs.timezoneId,
                    onPlotSessionLevels = onPlotSessionLevels
                )
                MoreTool.CALENDAR -> CalendarAndNewsScreen(marketState, prefs.timezoneId, onRefreshNews, onRefreshCalendar)
                MoreTool.ALERTS -> AlertsAndNotificationsScreen(
                    defaultSymbol = marketState.selectedSymbol,
                    alertsState = alertsState,
                    notificationsState = notificationsState,
                    tzId = prefs.timezoneId,
                    sessionLevelsBySymbol = marketState.sessionLevelsBySymbol,
                    onAddAlert = onAddAlert,
                    onToggleAlert = onToggleAlert,
                    onDeleteAlert = onDeleteAlert,
                    onMarkNotifRead = onMarkNotifRead,
                    onMarkAllNotifRead = onMarkAllNotifRead,
                    onDeleteNotif = onDeleteNotif,
                    onClearReadNotifs = onClearReadNotifs
                )
                MoreTool.AI_PROVIDERS -> AiProvidersScreen(
                    configs = aiConfigs,
                    sessionKeys = marketState.sessionApiKeys,
                    chartAnalysisKeyState = marketState.chartAnalysisKeyState,
                    chartDrawingsKeyState = marketState.chartDrawingsKeyState,
                    openAiKeyState = marketState.openAiKeyState,
                    onSaveTestOpenAiKey = onSaveTestOpenAiKey,
                    onClearOpenAiKey = onClearOpenAiKey,
                    onSaveTestCustomGeminiKey = onSaveTestCustomGeminiKey,
                    onTestCustomGeminiKey = onTestCustomGeminiKey,
                    onClearCustomGeminiKey = onClearCustomGeminiKey,
                    onSaveTauric = onSaveTauric
                )
                MoreTool.SETTINGS -> SettingsProfileScreen(
                    userEmail = userEmail,
                    userDisplayName = userDisplayName,
                    isGuest = isGuest,
                    prefs = prefs,
                    oandaConfigured = marketState.oandaDirectConfigured,
                    oandaEnvironment = marketState.oandaEnvironment,
                    oandaMaskedAccount = marketState.oandaMaskedAccount,
                    oandaMaskedToken = marketState.oandaMaskedToken,
                    oandaTesting = marketState.oandaTesting,
                    oandaStatusMessage = marketState.oandaStatusMessage,
                    oandaError = marketState.oandaError,
                    onSaveOandaCredentials = onSaveOandaCredentials,
                    onClearOandaCredentials = onClearOandaCredentials,
                    onTimezoneChange = onTimezoneChange,
                    onUpdateMtfConfig = onUpdateMtfConfig,
                    onRiskDefaultsChange = onRiskDefaultsChange,
                    onSmcConfigChange = onSmcConfigChange,
                    onNotificationsToggle = onNotificationsToggle,
                    onBackgroundMonitorToggle = onBackgroundMonitorToggle,
                    onSignOut = onSignOut,
                    onSignInRequest = onSignInRequest
                )
            }
        }
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            SectionHeader("Tools & Terminal Settings", "Journal, analytics, macro, alerts & AI config")
        }
        items(MoreTool.entries) { tool ->
            TerminalCard(onClick = { onSelectTool(tool) }) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Icon(tool.icon, contentDescription = null, tint = tool.tint, modifier = Modifier.size(24.dp))
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text(tool.title, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold))
                            Spacer(Modifier.height(3.dp))
                            Text(tool.subtitle, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                        }
                    }
                    Spacer(Modifier.width(10.dp))
                    Icon(Icons.Outlined.ChevronRight, contentDescription = "Open ${tool.title}", tint = TextTertiary)
                }
            }
        }
    }
}
