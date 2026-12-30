package com.example.ui.screens

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.example.core.MarketMonitorService
import com.example.core.SignalNotificationHelper
import com.example.core.TimeUtils
import com.example.data.local.AppPreferences
import com.example.data.model.BreakMethod
import com.example.data.model.MarketQuote
import com.example.data.model.MtfConfig
import com.example.data.model.SmcSignalSnapshot
import com.example.data.model.SpreadGuardConfig
import com.example.ui.components.LiveQuoteSpreadGuardCard
import com.example.ui.components.SectionHeader
import com.example.ui.components.SignalTimeframeSelectorCard
import com.example.ui.components.StatusPill
import com.example.ui.components.TerminalCard
import com.example.ui.theme.AmberContainer
import com.example.ui.theme.AmberWarn
import com.example.ui.theme.BearishRed
import com.example.ui.theme.BullishGreen
import com.example.ui.theme.BullishGreenMuted
import com.example.ui.theme.CyanContainer
import com.example.ui.theme.CyanInfo
import com.example.ui.theme.EmeraldContainer
import com.example.ui.theme.EmeraldPrimary
import com.example.ui.theme.GoldAccent
import com.example.ui.theme.TextOnEmerald
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.TextTertiary

@Composable
fun SettingsProfileScreen(
    userEmail: String?,
    userDisplayName: String?,
    prefs: AppPreferences,
    oandaConfigured: Boolean = false,
    oandaEnvironment: String = "practice",
    oandaMaskedAccount: String = "",
    oandaMaskedToken: String = "",
    oandaTesting: Boolean = false,
    oandaStatusMessage: String? = null,
    oandaError: String? = null,
    onSaveOandaCredentials: (token: String, accountId: String, environment: String) -> Unit = { _, _, _ -> },
    onClearOandaCredentials: () -> Unit = {},
    onTimezoneChange: (String) -> Unit,
    onUpdateMtfConfig: (MtfConfig) -> Unit = {},
    onRiskDefaultsChange: (balance: Double, riskPct: Double, minRr: Double) -> Unit = { _, _, _ -> },
    activeSymbol: String = "EURUSD",
    activeQuote: MarketQuote? = null,
    activeSnapshot: SmcSignalSnapshot? = null,
    onUpdateSpreadGuard: (SpreadGuardConfig) -> Unit = {},
    onSmcConfigChange: (Int, Int, BreakMethod) -> Unit,
    onNotificationsToggle: (Boolean) -> Unit,
    onBackgroundMonitorToggle: (Boolean) -> Unit = {},
    onSignOut: () -> Unit,
    isGuest: Boolean = false,
    onSignInRequest: () -> Unit = {}
) {
    val context = LocalContext.current
    var extBars by remember(prefs.smcConfig.externalLeftBars) { mutableFloatStateOf(prefs.smcConfig.externalLeftBars.toFloat()) }
    var intBars by remember(prefs.smcConfig.internalLeftBars) { mutableFloatStateOf(prefs.smcConfig.internalLeftBars.toFloat()) }
    var breakMethod by remember(prefs.smcConfig.breakMethod) { mutableStateOf(prefs.smcConfig.breakMethod) }
    var balanceText by remember(prefs.accountBalance) { mutableStateOf(prefs.accountBalance.toInt().toString()) }
    var riskPctText by remember(prefs.riskPercent) { mutableStateOf(prefs.riskPercent.toString()) }
    var minRrText by remember(prefs.minRiskReward) { mutableStateOf(prefs.minRiskReward.toString()) }
    var oandaToken by remember { mutableStateOf("") }
    var oandaAccountId by remember { mutableStateOf("") }
    var oandaEnv by remember(oandaEnvironment) { mutableStateOf(oandaEnvironment) }
    var hasNotifPerm by remember { mutableStateOf(SignalNotificationHelper.hasNotificationPermission(context)) }
    var pendingTestNotif by remember { mutableStateOf(false) }
    var testNotifFeedback by remember { mutableStateOf<String?>(null) }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasNotifPerm = granted
        if (granted) {
            onNotificationsToggle(true)
            if (pendingTestNotif) {
                pendingTestNotif = false
                val sent = SignalNotificationHelper.notifyTestSignalPreview(context, prefs.timezoneId)
                testNotifFeedback = if (sent) "Test notification sent to your phone." else "Enable app notifications in Android Settings."
            }
        } else {
            pendingTestNotif = false
            testNotifFeedback = "Notification permission denied. Tap App Notifs to enable."
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Account Profile
        item {
            TerminalCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Person, contentDescription = null, tint = EmeraldPrimary, modifier = Modifier.size(28.dp))
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            if (isGuest) "Local Guest Terminal" else (userDisplayName ?: "LK_FX Trader"),
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                        )
                        Text(
                            if (isGuest) "On-device drawings, journal, alerts & signals" else (userEmail ?: "Google Account Connected"),
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                    }
                    StatusPill(
                        text = if (isGuest) "GUEST" else "SYNCED",
                        color = if (isGuest) AmberWarn else BullishGreen,
                        backgroundColor = if (isGuest) AmberContainer else BullishGreenMuted
                    )
                }
                Spacer(Modifier.height(12.dp))
                if (isGuest) {
                    Button(
                        onClick = onSignInRequest,
                        modifier = Modifier.fillMaxWidth().height(48.dp).testTag("settings_sign_in_button"),
                        colors = ButtonDefaults.buttonColors(containerColor = EmeraldPrimary, contentColor = TextOnEmerald)
                    ) {
                        Text("Sign In with Google to Sync Cloud Data")
                    }
                } else {
                    OutlinedButton(
                        onClick = onSignOut,
                        modifier = Modifier.fillMaxWidth().height(48.dp).testTag("settings_sign_out_button")
                    ) {
                        Icon(Icons.AutoMirrored.Filled.Logout, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Sign Out")
                    }
                }
            }
        }

        // OANDA Direct Encrypted Configuration
        item {
            TerminalCard(borderColor = if (oandaConfigured) BullishGreen.copy(alpha = 0.45f) else CyanInfo.copy(alpha = 0.35f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("OANDA Market Data Feed", style = MaterialTheme.typography.titleMedium)
                    StatusPill(
                        text = if (oandaConfigured) "CONFIGURED" else "OPTIONAL",
                        color = if (oandaConfigured) BullishGreen else CyanInfo,
                        backgroundColor = if (oandaConfigured) BullishGreenMuted else CyanContainer
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "Stored encrypted on-device. Primary feed for FX, Metals, and Indices with Deriv failover.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
                if (oandaConfigured) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Account: $oandaMaskedAccount · Token: $oandaMaskedToken · Env: ${oandaEnvironment.uppercase()}",
                        style = MaterialTheme.typography.labelSmall,
                        color = BullishGreen
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = oandaEnv == "practice",
                        onClick = { oandaEnv = "practice" },
                        label = { Text("Practice") },
                        modifier = Modifier.height(48.dp)
                    )
                    FilterChip(
                        selected = oandaEnv == "live",
                        onClick = { oandaEnv = "live" },
                        label = { Text("Live") },
                        modifier = Modifier.height(48.dp)
                    )
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = oandaAccountId,
                    onValueChange = { oandaAccountId = it },
                    label = { Text("OANDA Account ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = oandaToken,
                    onValueChange = { oandaToken = it },
                    label = { Text("OANDA Personal Access Token") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                oandaStatusMessage?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(it, style = MaterialTheme.typography.labelSmall, color = BullishGreen)
                }
                oandaError?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(it, style = MaterialTheme.typography.labelSmall, color = BearishRed)
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            onSaveOandaCredentials(oandaToken.trim(), oandaAccountId.trim(), oandaEnv)
                            oandaToken = ""
                        },
                        enabled = !oandaTesting && oandaToken.isNotBlank() && oandaAccountId.isNotBlank(),
                        modifier = Modifier.weight(1f).height(48.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = EmeraldPrimary, contentColor = TextOnEmerald)
                    ) {
                        Text(if (oandaTesting) "Testing..." else "Save & Test")
                    }
                    if (oandaConfigured) {
                        OutlinedButton(
                            onClick = onClearOandaCredentials,
                            modifier = Modifier.height(48.dp)
                        ) {
                            Text("Clear", color = BearishRed)
                        }
                    }
                }
            }
        }

        // Display Timezone
        item {
            TerminalCard {
                Text("Display Timezone", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(4.dp))
                Text(
                    "Active: ${TimeUtils.tzShortLabel(prefs.timezoneId)} (${prefs.timezoneId})",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        TimeUtils.DEFAULT_TIMEZONE_ID to "EAT (UTC+3)",
                        TimeUtils.UTC_ID to "UTC",
                        "America/New_York" to "NY",
                        "Europe/London" to "London"
                    ).forEach { (id, label) ->
                        FilterChip(
                            selected = prefs.timezoneId == id,
                            onClick = { onTimezoneChange(id) },
                            label = { Text(label) },
                            modifier = Modifier.height(48.dp)
                        )
                    }
                }
            }
        }

        // 3-TF Hierarchy
        item {
            SignalTimeframeSelectorCard(
                config = prefs.mtfConfig,
                onUpdate = onUpdateMtfConfig
            )
        }

        // Account & Risk Defaults
        item {
            TerminalCard {
                Text("Account & Risk Defaults", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = balanceText,
                        onValueChange = { balanceText = it },
                        label = { Text("Balance ($)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = riskPctText,
                        onValueChange = { riskPctText = it },
                        label = { Text("Risk %") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true,
                        modifier = Modifier.weight(0.75f)
                    )
                    OutlinedTextField(
                        value = minRrText,
                        onValueChange = { minRrText = it },
                        label = { Text("Min R:R") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true,
                        modifier = Modifier.weight(0.75f)
                    )
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        val b = balanceText.toDoubleOrNull() ?: prefs.accountBalance
                        val r = riskPctText.toDoubleOrNull() ?: prefs.riskPercent
                        val rr = minRrText.toDoubleOrNull() ?: prefs.minRiskReward
                        onRiskDefaultsChange(b, r, rr)
                    },
                    modifier = Modifier.fillMaxWidth().height(48.dp)
                ) {
                    Text("Save Risk Defaults")
                }
            }
        }

        // Editable Live Quote & Spread Guard
        item {
            LiveQuoteSpreadGuardCard(
                activeSymbol = activeSymbol,
                activeQuote = activeQuote,
                activeSnapshot = activeSnapshot,
                config = prefs.spreadGuard,
                onSave = onUpdateSpreadGuard
            )
        }

        // Deterministic SMC Engine Rules
        item {
            TerminalCard {
                Text("Deterministic SMC Engine Rules", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(4.dp))
                Text(
                    "Sole signal authority: DTF bias → ETF agreement → HTF PD-array reaction → closed-candle CETF CHoCH or MSS.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
                Spacer(Modifier.height(10.dp))
                Text("External Swing Strength: ${extBars.toInt()} bars", style = MaterialTheme.typography.bodySmall)
                Slider(value = extBars, onValueChange = { extBars = it }, valueRange = 2f..10f, steps = 7)
                Text("Internal Swing Strength: ${intBars.toInt()} bars", style = MaterialTheme.typography.bodySmall)
                Slider(value = intBars, onValueChange = { intBars = it }, valueRange = 1f..5f, steps = 3)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BreakMethod.entries.forEach { method ->
                        FilterChip(
                            selected = breakMethod == method,
                            onClick = { breakMethod = method },
                            label = { Text(method.label) },
                            modifier = Modifier.height(48.dp)
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = { onSmcConfigChange(extBars.toInt(), intBars.toInt(), breakMethod) },
                    modifier = Modifier.fillMaxWidth().height(48.dp)
                ) {
                    Text("Apply SMC Rules")
                }
            }
        }

        // Notifications & Background Sentinel
        item {
            TerminalCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Outlined.NotificationsActive, contentDescription = null, tint = GoldAccent)
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text("Trade & Price Notifications", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold))
                            Text("Sends phone alerts with Entry, SL, TP1 & TP2", style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                        }
                    }
                    Switch(
                        checked = prefs.notificationsEnabled,
                        onCheckedChange = { enabled ->
                            if (enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotifPerm) {
                                permLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                onNotificationsToggle(enabled)
                            }
                        }
                    )
                }
                Spacer(Modifier.height(6.dp))
                val notifPillText = when {
                    !prefs.notificationsEnabled -> "OFF"
                    !hasNotifPerm -> "NEEDS PERMISSION"
                    else -> "ACTIVE"
                }
                val notifPillColor = when {
                    !prefs.notificationsEnabled -> TextTertiary
                    !hasNotifPerm -> AmberWarn
                    else -> BullishGreen
                }
                StatusPill(
                    text = notifPillText,
                    color = notifPillColor,
                    backgroundColor = notifPillColor.copy(alpha = 0.16f)
                )
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Foreground Sentinel Monitor", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold))
                        Text(
                            "Monitors DTF/ETF discovery & closed candles while app runs in background. Instant M1 alerts cannot be promised during Android Doze throttling.",
                            style = MaterialTheme.typography.labelSmall,
                            color = TextSecondary
                        )
                    }
                    Switch(checked = prefs.backgroundMonitorEnabled, onCheckedChange = onBackgroundMonitorToggle)
                }
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = {
                        hasNotifPerm = SignalNotificationHelper.hasNotificationPermission(context)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotifPerm) {
                            pendingTestNotif = true
                            permLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            val sent = SignalNotificationHelper.notifyTestSignalPreview(context, prefs.timezoneId)
                            testNotifFeedback = if (sent) "Test notification sent to your phone." else "Enable app notifications in Android Settings."
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = EmeraldPrimary, contentColor = TextOnEmerald),
                    modifier = Modifier.fillMaxWidth().height(48.dp).testTag("test_notification_button")
                ) {
                    Icon(Icons.Outlined.NotificationsActive, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Send Test Alert (Entry / SL / TP)")
                }
                testNotifFeedback?.let { msg ->
                    Spacer(Modifier.height(4.dp))
                    Text(msg, style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { SignalNotificationHelper.openAppNotificationSettings(context) },
                        modifier = Modifier.weight(1f).height(48.dp)
                    ) {
                        Icon(Icons.Outlined.Settings, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("App Notifs")
                    }
                    val batteryIgnored = MarketMonitorService.isBatteryOptimizationIgnored(context)
                    OutlinedButton(
                        onClick = { MarketMonitorService.requestIgnoreBatteryOptimizations(context) },
                        modifier = Modifier.weight(1f).height(48.dp)
                    ) {
                        Icon(
                            if (batteryIgnored) Icons.Outlined.CheckCircle else Icons.Outlined.BatteryChargingFull,
                            contentDescription = null,
                            tint = if (batteryIgnored) BullishGreen else AmberWarn,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(if (batteryIgnored) "Unrestricted" else "Battery")
                    }
                }
            }
        }

        // Transparency
        item {
            TerminalCard(borderColor = EmeraldPrimary.copy(alpha = 0.35f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Security, contentDescription = null, tint = EmeraldPrimary, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Deterministic Engine Transparency", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold))
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "LK_FX is an alert-only trading terminal with zero AI providers or external LLM API keys. Every BUY/SELL approval is produced strictly by the deterministic 3-TF SMC decision engine (DTF → ETF → CETF) and verified against 12 blocking safety checks. No orders are ever auto-executed.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}
