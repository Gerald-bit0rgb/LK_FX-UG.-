package com.example.ui.screens

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.Sensors
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.core.MarketMonitorService
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.example.core.AppCheckMode
import com.example.core.FormatUtils
import com.example.core.SignalNotificationHelper
import com.example.core.TimeUtils
import com.example.core.getAppCheckStatus
import com.example.core.verifyAppCheckToken
import com.example.data.ai.CustomGeminiUiState
import com.example.data.ai.GeminiJobRole
import com.example.data.ai.GeminiKeyStore
import com.example.data.ai.OpenAiUiState
import com.example.data.ai.OpenAiKeyStore
import com.example.data.local.AppPreferences
import com.example.data.model.AiConnectionStatus
import com.example.data.model.AiProviderConfig
import com.example.data.model.AiProviderSlot
import com.example.data.model.BreakMethod
import com.example.ui.components.SectionHeader
import com.example.ui.components.StatusPill
import com.example.ui.components.TerminalCard
import com.example.ui.theme.AmberContainer
import com.example.ui.theme.AmberWarn
import com.example.ui.theme.BearishRed
import com.example.ui.theme.BullishGreen
import com.example.ui.theme.BullishGreenMuted
import com.example.ui.theme.CyanContainer
import com.example.ui.theme.CyanInfo
import com.example.ui.theme.EmeraldPrimary
import com.example.ui.theme.ObsidianSurfaceVariant
import com.example.ui.theme.TextOnEmerald
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.TextTertiary

@Composable
fun AiProvidersScreen(
    configs: List<AiProviderConfig>,
    sessionKeys: Map<AiProviderSlot, String>,
    chartAnalysisKeyState: CustomGeminiUiState = CustomGeminiUiState(GeminiJobRole.CHART_ANALYSIS),
    chartDrawingsKeyState: CustomGeminiUiState = CustomGeminiUiState(GeminiJobRole.CHART_DRAWINGS),
    openAiKeyState: OpenAiUiState = OpenAiUiState(),
    onSaveTestOpenAiKey: (apiKey: String, modelId: String) -> Unit = { _, _ -> },
    onClearOpenAiKey: () -> Unit = {},
    onSaveTestCustomGeminiKey: (role: GeminiJobRole, apiKey: String, modelId: String) -> Unit = { _, _, _ -> },
    onTestCustomGeminiKey: (role: GeminiJobRole, candidateKey: String, modelId: String) -> Unit = { _, _, _ -> },
    onClearCustomGeminiKey: (role: GeminiJobRole) -> Unit = {},
    onSaveTauric: (slot: AiProviderSlot, url: String, model: String, sessionKey: String, enabled: Boolean) -> Unit
) {
    val geminiWatchlistCfg = configs.firstOrNull { it.slot == AiProviderSlot.GEMINI }
    val tauricConfigs = configs.filter { it.slot != AiProviderSlot.GEMINI }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            SectionHeader(
                "AI Architecture & Backup Failover",
                "Open Chart uses the deterministic SMC engine only. AI Watchlist providers recycle in this order: keyless Firebase Gemini, Gemini API Backup #1, Gemini API Backup #2, then OpenAI Backup #3. Every provider must complete the full DTF/ETF/CETF analysis and candle-grounded drawings; no AI provider is used by Open Chart."
            )
        }
        if (geminiWatchlistCfg != null) {
            item(key = geminiWatchlistCfg.slot.id) {
                val appCheckStatus = remember { getAppCheckStatus() }
                val isHealthy = appCheckStatus.mode == AppCheckMode.DEBUG_HARNESS || appCheckStatus.mode == AppCheckMode.RECAPTCHA
                val pillColor = if (isHealthy) BullishGreen else AmberWarn
                val pillBg = if (isHealthy) BullishGreenMuted else AmberContainer
                var appCheckDiag by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
                var checkingAppCheck by remember { mutableStateOf(false) }
                TerminalCard(borderColor = if (isHealthy) EmeraldPrimary.copy(alpha = 0.45f) else AmberWarn.copy(alpha = 0.45f)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Outlined.AutoAwesome, contentDescription = "Watchlist Scanner Gemini", tint = EmeraldPrimary)
                            Spacer(Modifier.width(8.dp))
                            Column {
                                Text("Main Gemini SMC Engine", style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "Primary · Keyless Firebase AI Logic (AI Watchlist only)",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TextSecondary
                                )
                            }
                        }
                        StatusPill(appCheckStatus.mode.label, pillColor, pillBg, showDot = true)
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "${appCheckStatus.detail} First provider for AI Watchlist scanning only. Open Chart is powered by the local SMC engine.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = {
                            checkingAppCheck = true
                            verifyAppCheckToken { ok, message ->
                                checkingAppCheck = false
                                appCheckDiag = ok to message
                            }
                        },
                        enabled = !checkingAppCheck,
                        modifier = Modifier.testTag("verify_app_check_button").height(48.dp)
                    ) {
                        Text(if (checkingAppCheck) "Checking App Check…" else "Verify App Check")
                    }
                    appCheckDiag?.let { (ok, msg) ->
                        Spacer(Modifier.height(6.dp))
                        Text(
                            msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (ok) BullishGreen else BearishRed
                        )
                    }
                }
            }
        }
        item(key = "custom_gemini_chart_analysis") {
            CustomGeminiKeyCard(
                keyState = chartAnalysisKeyState,
                onTestAndSave = { apiKey, modelId ->
                    onSaveTestCustomGeminiKey(GeminiJobRole.CHART_ANALYSIS, apiKey, modelId)
                },
                onTestOnly = { candidateKey, modelId ->
                    onTestCustomGeminiKey(GeminiJobRole.CHART_ANALYSIS, candidateKey, modelId)
                },
                onClear = {
                    onClearCustomGeminiKey(GeminiJobRole.CHART_ANALYSIS)
                }
            )
        }
        item(key = "custom_gemini_chart_drawings") {
            CustomGeminiKeyCard(
                keyState = chartDrawingsKeyState,
                onTestAndSave = { apiKey, modelId ->
                    onSaveTestCustomGeminiKey(GeminiJobRole.CHART_DRAWINGS, apiKey, modelId)
                },
                onTestOnly = { candidateKey, modelId ->
                    onTestCustomGeminiKey(GeminiJobRole.CHART_DRAWINGS, candidateKey, modelId)
                },
                onClear = {
                    onClearCustomGeminiKey(GeminiJobRole.CHART_DRAWINGS)
                }
            )
        }
        item(key = "openai_watchlist_backup_3") {
            OpenAiWatchlistKeyCard(
                keyState = openAiKeyState,
                onSaveAndTest = onSaveTestOpenAiKey,
                onClear = onClearOpenAiKey
            )
        }
        if (tauricConfigs.isNotEmpty()) {
            item {
                SectionHeader(
                    "Optional Comparison Providers",
                    "Tauric keys remain strictly in memory for the current session and are never persisted."
                )
            }
        }
        items(tauricConfigs, key = { it.slot.id }) { cfg ->
            TauricConfigCard(cfg, sessionKeys[cfg.slot].orEmpty(), onSaveTauric)
        }
    }
}

@Composable
private fun OpenAiWatchlistKeyCard(
    keyState: OpenAiUiState,
    onSaveAndTest: (apiKey: String, modelId: String) -> Unit,
    onClear: () -> Unit
) {
    var keyInput by remember { mutableStateOf("") }
    var modelInput by remember(keyState.modelId) { mutableStateOf(keyState.modelId) }
    val connected = keyState.configured && keyState.lastTestOk != false
    TerminalCard(borderColor = if (connected) EmeraldPrimary.copy(alpha = 0.45f) else ObsidianSurfaceVariant) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("OpenAI API Backup #3", style = MaterialTheme.typography.titleMedium)
                Text("AI Watchlist only · after Firebase Gemini and Gemini API #1/#2", style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                Text("Key: ${keyState.maskedKey}", style = MaterialTheme.typography.labelSmall, color = TextTertiary)
            }
            StatusPill(
                text = when { keyState.testing -> "TESTING"; connected -> "CONNECTED"; keyState.lastTestOk == false -> "ERROR"; else -> "NOT SET" },
                color = if (connected) BullishGreen else if (keyState.lastTestOk == false) BearishRed else AmberWarn,
                backgroundColor = if (connected) BullishGreenMuted else AmberContainer
            )
        }
        Spacer(Modifier.height(8.dp))
        Text("Final sequential Watchlist backup. Performs the complete three-timeframe SMC analysis and its own candle-grounded drawings. Never used on the open chart.", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = modelInput,
            onValueChange = { modelInput = it },
            label = { Text("OpenAI model (default: ${OpenAiKeyStore.DEFAULT_MODEL_ID})") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = keyInput,
            onValueChange = { keyInput = it },
            label = { Text(if (keyState.configured) "Replace OpenAI API key (leave blank to keep saved)" else "OpenAI API key (sk-…)") },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("openai_watchlist_key_input")
        )
        Text("Encrypted on this device using Android Keystore. The key is sent only to api.openai.com over HTTPS and is never committed to GitHub.", style = MaterialTheme.typography.labelSmall, color = TextTertiary)
        keyState.errorMessage?.let { Text(it, color = BearishRed, style = MaterialTheme.typography.bodySmall) }
        keyState.statusMessage?.let { Text(it, color = BullishGreen, style = MaterialTheme.typography.bodySmall) }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { onSaveAndTest(keyInput, modelInput) },
                enabled = !keyState.testing,
                modifier = Modifier.weight(1f).height(48.dp).testTag("openai_watchlist_save_test")
            ) { Text(if (keyState.testing) "Testing…" else "Test & Save") }
            if (keyState.configured) {
                OutlinedButton(onClick = onClear, modifier = Modifier.height(48.dp)) { Text("Remove") }
            }
        }
    }
}

@Composable
private fun CustomGeminiKeyCard(
    keyState: CustomGeminiUiState,
    onTestAndSave: (apiKey: String, modelId: String) -> Unit,
    onTestOnly: (candidateKey: String, modelId: String) -> Unit,
    onClear: () -> Unit
) {
    var keyInput by remember(keyState.role) { mutableStateOf("") }
    var selectedModel by remember(keyState.role, keyState.modelId) { mutableStateOf(keyState.modelId) }

    val (pillText, pillColor, pillBg) = when {
        keyState.testing -> Triple("TESTING", CyanInfo, CyanContainer)
        keyState.lastTestOk == true -> Triple("CONNECTED", BullishGreen, BullishGreenMuted)
        keyState.lastTestOk == false && !keyState.errorMessage.isNullOrBlank() -> Triple("ERROR", BearishRed, AmberContainer)
        keyState.configured -> Triple("CONFIGURED", CyanInfo, CyanContainer)
        else -> Triple("NOT SET", AmberWarn, AmberContainer)
    }

    TerminalCard(
        borderColor = when {
            keyState.configured && keyState.lastTestOk != false -> EmeraldPrimary.copy(alpha = 0.45f)
            keyState.lastTestOk == false -> BearishRed.copy(alpha = 0.45f)
            else -> ObsidianSurfaceVariant
        }
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(keyState.role.displayName, style = MaterialTheme.typography.titleMedium)
                Text(
                    "Key: ${keyState.maskedKey} · Model: $selectedModel",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextTertiary
                )
            }
            Spacer(Modifier.width(8.dp))
            StatusPill(pillText, pillColor, pillBg, showDot = keyState.configured && !keyState.testing)
        }
        Spacer(Modifier.height(6.dp))
        Text(
            keyState.role.jobDescription,
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary
        )
        Spacer(Modifier.height(8.dp))
        Text("Model:", style = MaterialTheme.typography.labelSmall, color = TextTertiary)
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            GeminiKeyStore.SUPPORTED_MODEL_OPTIONS.forEach { model ->
                FilterChip(
                    selected = selectedModel == model,
                    onClick = { selectedModel = model },
                    label = { Text(model, style = MaterialTheme.typography.labelSmall) },
                    modifier = Modifier.height(48.dp).testTag("gemini_model_chip_${keyState.role.id}_$model")
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = keyInput,
            onValueChange = { keyInput = it },
            label = {
                Text(
                    if (keyState.configured) "Replace Gemini API Key (leave blank to keep saved)"
                    else "Gemini API Key (AIza…)"
                )
            },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("gemini_key_input_${keyState.role.id}")
        )
        Spacer(Modifier.height(4.dp))
        Text(
            "Encrypted on-device via Android Keystore (AES-256-GCM). Sent only in the x-goog-api-key header — never logged or exposed.",
            style = MaterialTheme.typography.labelSmall,
            color = TextTertiary
        )
        keyState.errorMessage?.let { err ->
            Spacer(Modifier.height(6.dp))
            Text(err, style = MaterialTheme.typography.bodySmall, color = BearishRed)
        }
        keyState.statusMessage?.let { msg ->
            Spacer(Modifier.height(6.dp))
            Text(msg, style = MaterialTheme.typography.bodySmall, color = BullishGreen)
        }
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = {
                    val toSubmit = keyInput
                    onTestAndSave(toSubmit, selectedModel)
                    keyInput = ""
                },
                enabled = !keyState.testing,
                colors = ButtonDefaults.buttonColors(containerColor = EmeraldPrimary, contentColor = TextOnEmerald),
                modifier = Modifier.weight(1f).height(48.dp).testTag("gemini_test_save_${keyState.role.id}")
            ) {
                Text(if (keyState.testing) "Testing…" else "Test & Save")
            }
            OutlinedButton(
                onClick = { onTestOnly(keyInput, selectedModel) },
                enabled = !keyState.testing,
                modifier = Modifier.height(48.dp).testTag("gemini_test_only_${keyState.role.id}")
            ) {
                Text("Test")
            }
            if (keyState.configured) {
                OutlinedButton(
                    onClick = {
                        keyInput = ""
                        onClear()
                    },
                    enabled = !keyState.testing,
                    modifier = Modifier.height(48.dp).testTag("gemini_clear_${keyState.role.id}")
                ) {
                    Text("Clear", color = BearishRed)
                }
            }
        }
    }
}

@Composable
private fun TauricConfigCard(
    cfg: AiProviderConfig,
    existingKey: String,
    onSave: (AiProviderSlot, String, String, String, Boolean) -> Unit
) {
    var baseUrl by remember(cfg.baseUrl) { mutableStateOf(cfg.baseUrl) }
    var modelId by remember(cfg.modelId) { mutableStateOf(cfg.modelId) }
    var apiKey by remember { mutableStateOf("") }
    var enabled by remember(cfg.enabled) { mutableStateOf(cfg.enabled) }

    val statusColor = when (cfg.lastStatus) {
        AiConnectionStatus.CONFIGURED -> CyanInfo
        AiConnectionStatus.CONNECTED -> BullishGreen
        AiConnectionStatus.ERROR -> BearishRed
        else -> TextSecondary
    }
    val statusBg = when (cfg.lastStatus) {
        AiConnectionStatus.CONFIGURED -> CyanContainer
        AiConnectionStatus.CONNECTED -> BullishGreenMuted
        else -> ObsidianSurfaceVariant
    }

    TerminalCard {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column {
                Text(cfg.slot.displayName, style = MaterialTheme.typography.titleMedium)
                Text("Key: ${FormatUtils.maskApiKey(existingKey)}", style = MaterialTheme.typography.labelSmall, color = TextTertiary)
            }
            StatusPill(cfg.lastStatus.label.uppercase(), statusColor, statusBg)
        }
        Spacer(Modifier.height(8.dp))
        Text("1-Tap Provider Presets:", style = MaterialTheme.typography.labelSmall, color = TextTertiary)
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            FilterChip(
                selected = baseUrl == "https://openrouter.ai/api/v1",
                onClick = {
                    baseUrl = "https://openrouter.ai/api/v1"
                    modelId = "deepseek/deepseek-chat"
                },
                label = { Text("OpenRouter", style = MaterialTheme.typography.labelSmall) }
            )
            FilterChip(
                selected = baseUrl == "https://api.deepseek.com",
                onClick = {
                    baseUrl = "https://api.deepseek.com"
                    modelId = "deepseek-chat"
                },
                label = { Text("DeepSeek", style = MaterialTheme.typography.labelSmall) }
            )
            FilterChip(
                selected = baseUrl == "https://api.groq.com/openai/v1",
                onClick = {
                    baseUrl = "https://api.groq.com/openai/v1"
                    modelId = "llama-3.3-70b-versatile"
                },
                label = { Text("Groq", style = MaterialTheme.typography.labelSmall) }
            )
            FilterChip(
                selected = baseUrl == "https://api.openai.com/v1",
                onClick = {
                    baseUrl = "https://api.openai.com/v1"
                    modelId = "gpt-4o-mini"
                },
                label = { Text("OpenAI", style = MaterialTheme.typography.labelSmall) }
            )
        }
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(value = baseUrl, onValueChange = { baseUrl = it }, label = { Text("HTTPS Base URL (OpenAI-compatible)") }, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(value = modelId, onValueChange = { modelId = it }, label = { Text("Model Identifier") }, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = apiKey,
            onValueChange = { apiKey = it },
            label = { Text("Session API Key (not persisted to disk)") },
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(6.dp))
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = enabled, onCheckedChange = { enabled = it })
                Spacer(Modifier.width(8.dp))
                Text("Include in Compare All", style = MaterialTheme.typography.bodySmall)
            }
            Button(
                onClick = {
                    val keyToKeep = if (apiKey.isNotBlank()) apiKey else existingKey
                    onSave(cfg.slot, baseUrl, modelId, keyToKeep, enabled)
                    apiKey = ""
                },
                colors = ButtonDefaults.buttonColors(containerColor = EmeraldPrimary, contentColor = TextOnEmerald),
                modifier = Modifier.height(48.dp)
            ) { Text("Save") }
        }
    }
}

@Composable
fun SettingsProfileScreen(
    userEmail: String?,
    userDisplayName: String?,
    isGuest: Boolean = false,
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
    onUpdateMtfConfig: (com.example.data.model.MtfConfig) -> Unit = {},
    onRiskDefaultsChange: (balance: Double, riskPct: Double, minRr: Double) -> Unit = { _, _, _ -> },
    onSmcConfigChange: (extBars: Int, intBars: Int, method: BreakMethod) -> Unit,
    onNotificationsToggle: (Boolean) -> Unit,
    onBackgroundMonitorToggle: (Boolean) -> Unit = {},
    onSignOut: () -> Unit,
    onSignInRequest: () -> Unit = {}
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            TerminalCard {
                Text("Account Profile", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(6.dp))
                Text(
                    if (isGuest) "Guest Mode (No Cloud Account)" else userDisplayName?.ifBlank { "LK_FX Trader" } ?: "LK_FX Trader",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold)
                )
                Text(
                    if (isGuest) "Charts, SMC/ICT, scanner & sessions work live. Sign in to sync journal, alerts & drawings."
                    else userEmail ?: "Authenticated via Google Sign-In",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
                Spacer(Modifier.height(10.dp))
                if (isGuest) {
                    Button(
                        onClick = onSignInRequest,
                        colors = ButtonDefaults.buttonColors(containerColor = EmeraldPrimary, contentColor = TextOnEmerald),
                        modifier = Modifier.fillMaxWidth().height(48.dp).testTag("settings_sign_in_button")
                    ) {
                        Text("Sign in with Google")
                    }
                } else {
                    OutlinedButton(
                        onClick = onSignOut,
                        modifier = Modifier.fillMaxWidth().height(48.dp).testTag("sign_out_button")
                    ) {
                        Icon(Icons.AutoMirrored.Outlined.Logout, contentDescription = null, tint = BearishRed)
                        Spacer(Modifier.width(8.dp))
                        Text("Sign Out", color = BearishRed)
                    }
                }
            }
        }

        item {
            var accountInput by remember { mutableStateOf("") }
            var tokenInput by remember { mutableStateOf("") }
            var selectedEnv by remember(oandaEnvironment) { mutableStateOf(oandaEnvironment) }

            TerminalCard(borderColor = if (oandaConfigured) EmeraldPrimary.copy(alpha = 0.45f) else ObsidianSurfaceVariant) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("OANDA Market Data (No Server)", style = MaterialTheme.typography.titleMedium)
                        Text(
                            if (oandaConfigured) {
                                "Saved encrypted · ${oandaEnvironment.uppercase()} · Acct $oandaMaskedAccount · Key $oandaMaskedToken"
                            } else {
                                "Optional · Uses live Deriv backup automatically if left blank"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = TextSecondary
                        )
                    }
                    StatusPill(
                        text = if (oandaTesting) "TESTING" else if (oandaConfigured) "CONNECTED" else "NOT SET",
                        color = if (oandaTesting) CyanInfo else if (oandaConfigured) BullishGreen else AmberWarn,
                        backgroundColor = if (oandaTesting) CyanContainer else if (oandaConfigured) BullishGreenMuted else AmberContainer,
                        showDot = oandaConfigured && !oandaTesting
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "Connects directly from your phone over HTTPS at \$0 cost. Your token and Account ID are encrypted with Android Keystore on this device only—never sent to GitHub or baked into the APK.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = selectedEnv == "practice",
                        onClick = { selectedEnv = "practice" },
                        label = { Text("Practice (Demo)") },
                        modifier = Modifier.height(48.dp).testTag("oanda_env_practice_chip")
                    )
                    FilterChip(
                        selected = selectedEnv == "live",
                        onClick = { selectedEnv = "live" },
                        label = { Text("Live") },
                        modifier = Modifier.height(48.dp).testTag("oanda_env_live_chip")
                    )
                }
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = accountInput,
                    onValueChange = { accountInput = it },
                    label = { Text("OANDA Account ID") },
                    placeholder = { Text("e.g. 101-001-12345678-001") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("oanda_account_input")
                )
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = tokenInput,
                    onValueChange = { tokenInput = it },
                    label = { Text("OANDA API Access Token") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("oanda_token_input")
                )
                oandaError?.let { err ->
                    Spacer(Modifier.height(6.dp))
                    Text(err, style = MaterialTheme.typography.bodySmall, color = BearishRed)
                }
                oandaStatusMessage?.let { msg ->
                    Spacer(Modifier.height(6.dp))
                    Text(msg, style = MaterialTheme.typography.bodySmall, color = BullishGreen)
                }
                Spacer(Modifier.height(10.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            onSaveOandaCredentials(tokenInput, accountInput, selectedEnv)
                        },
                        enabled = !oandaTesting,
                        colors = ButtonDefaults.buttonColors(containerColor = EmeraldPrimary, contentColor = TextOnEmerald),
                        modifier = Modifier.weight(1f).height(48.dp).testTag("oanda_save_button")
                    ) {
                        Text(if (oandaTesting) "Testing…" else "Test & Save")
                    }
                    if (oandaConfigured) {
                        OutlinedButton(
                            onClick = {
                                accountInput = ""
                                tokenInput = ""
                                onClearOandaCredentials()
                            },
                            enabled = !oandaTesting,
                            modifier = Modifier.height(48.dp).testTag("oanda_clear_button")
                        ) {
                            Text("Clear", color = BearishRed)
                        }
                    }
                }
            }
        }

        item {
            TerminalCard {
                Text("Display Timezone", style = MaterialTheme.typography.titleMedium)
                Text("Default: EAT (UTC+3). Internal data stays UTC.", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                Spacer(Modifier.height(8.dp))
                TimeUtils.availableTimezones().forEach { (id, label) ->
                    FilterChip(
                        selected = prefs.timezoneId == id,
                        onClick = { onTimezoneChange(id) },
                        label = { Text(label) },
                        modifier = Modifier.fillMaxWidth().height(48.dp)
                    )
                    Spacer(Modifier.height(4.dp))
                }
            }
        }

        item {
            var balanceText by remember(prefs.accountBalance) {
                val formatted = if (prefs.accountBalance % 1.0 == 0.0) {
                    prefs.accountBalance.toLong().toString()
                } else {
                    prefs.accountBalance.toString()
                }
                mutableStateOf(formatted)
            }
            var riskText by remember(prefs.riskPercent) { mutableStateOf(prefs.riskPercent.toString()) }
            var minRrText by remember(prefs.minRiskReward) { mutableStateOf(prefs.minRiskReward.toString()) }
            var savedConfirm by remember { mutableStateOf(false) }

            TerminalCard {
                Text("Account & Risk Defaults", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Drives auto lot-size badges across Charts, Scanner, Analysis & Journal.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedTextField(
                        value = balanceText,
                        onValueChange = { balanceText = it; savedConfirm = false },
                        label = { Text("Balance ($)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1.2f).testTag("settings_balance_input")
                    )
                    OutlinedTextField(
                        value = riskText,
                        onValueChange = { riskText = it; savedConfirm = false },
                        label = { Text("Risk (%)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(0.9f).testTag("settings_risk_input")
                    )
                    OutlinedTextField(
                        value = minRrText,
                        onValueChange = { minRrText = it; savedConfirm = false },
                        label = { Text("Min R:R") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(0.9f).testTag("settings_min_rr_input")
                    )
                }
                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = {
                        val b = balanceText.toDoubleOrNull() ?: prefs.accountBalance
                        val r = riskText.toDoubleOrNull() ?: prefs.riskPercent
                        val rr = minRrText.toDoubleOrNull() ?: prefs.minRiskReward
                        onRiskDefaultsChange(b, r, rr)
                        savedConfirm = true
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = EmeraldPrimary, contentColor = TextOnEmerald),
                    modifier = Modifier.fillMaxWidth().height(48.dp).testTag("save_risk_defaults_button")
                ) {
                    Text(if (savedConfirm) "Saved Risk Defaults" else "Save Risk Defaults")
                }
            }
        }

        item {
            com.example.ui.components.SignalTimeframeSelectorCard(
                config = prefs.mtfConfig,
                onUpdate = onUpdateMtfConfig
            )
        }

        item {
            TerminalCard {
                Text("SMC/ICT Engine Rules", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Text("Break Confirmation Method", style = MaterialTheme.typography.labelLarge, color = TextSecondary)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = prefs.smcConfig.breakMethod == BreakMethod.CANDLE_CLOSE,
                        onClick = { onSmcConfigChange(prefs.smcConfig.externalLeftBars, prefs.smcConfig.internalLeftBars, BreakMethod.CANDLE_CLOSE) },
                        label = { Text("Candle Close") },
                        modifier = Modifier.height(48.dp)
                    )
                    FilterChip(
                        selected = prefs.smcConfig.breakMethod == BreakMethod.WICK,
                        onClick = { onSmcConfigChange(prefs.smcConfig.externalLeftBars, prefs.smcConfig.internalLeftBars, BreakMethod.WICK) },
                        label = { Text("Wick Break") },
                        modifier = Modifier.height(48.dp)
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text("External Swing Confirmation Bars: ${prefs.smcConfig.externalLeftBars}", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(2, 3, 4, 5).forEach { bars ->
                        FilterChip(
                            selected = prefs.smcConfig.externalLeftBars == bars,
                            onClick = { onSmcConfigChange(bars, prefs.smcConfig.internalLeftBars, prefs.smcConfig.breakMethod) },
                            label = { Text("${bars}b") },
                            modifier = Modifier.height(48.dp)
                        )
                    }
                }
            }
        }

        item {
            val context = LocalContext.current
            TerminalCard {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Notifications Master Switch", style = MaterialTheme.typography.titleMedium)
                        Text("Enable/disable background watchlist monitors & alerts", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                    }
                    Switch(checked = prefs.notificationsEnabled, onCheckedChange = onNotificationsToggle)
                }
                Spacer(Modifier.height(10.dp))
                Text("System Notification Categories (App Info):", style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold), color = CyanInfo)
                Spacer(Modifier.height(4.dp))
                Text("• Confirmed BUY/SELL Signals — Entry, SL, TP1, TP2 setups", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                Text("• Developing Signals — Prospective structural patterns", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                Text("• SL Movement Signals — Move SL to Break-Even (TP1 Hit)", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                Text("• Price Alerts — Crossing above / below targets", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                Text("• Trade Lifecycle & Journal — Open positions & milestones", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    onClick = { SignalNotificationHelper.openAppNotificationSettings(context) },
                    modifier = Modifier.fillMaxWidth().height(48.dp)
                ) {
                    Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Manage Categories in Android App Info")
                }
            }
        }

        item {
            val context = LocalContext.current
            val lifecycleOwner = LocalLifecycleOwner.current
            val isSentinelRunning by MarketMonitorService.isRunning.collectAsStateWithLifecycle()
            val lastSentinelStatus by MarketMonitorService.lastStatus.collectAsStateWithLifecycle()
            var batteryIgnored by remember { mutableStateOf(MarketMonitorService.isBatteryOptimizationIgnored(context)) }
            DisposableEffect(lifecycleOwner) {
                val observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_RESUME) {
                        batteryIgnored = MarketMonitorService.isBatteryOptimizationIgnored(context)
                    }
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
            }

            TerminalCard(
                borderColor = if (isSentinelRunning && prefs.backgroundMonitorEnabled) EmeraldPrimary.copy(alpha = 0.5f) else ObsidianSurfaceVariant
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Outlined.Sensors, contentDescription = null, tint = if (isSentinelRunning) EmeraldPrimary else TextSecondary)
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text("Background Market Sentinel", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold))
                            Text("Continuous SMC analysis on locked screen & app switch", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                        }
                    }
                    Switch(
                        checked = prefs.backgroundMonitorEnabled && prefs.notificationsEnabled,
                        onCheckedChange = { onBackgroundMonitorToggle(it) }
                    )
                }

                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Sentinel Service Status", style = MaterialTheme.typography.labelSmall, color = TextTertiary)
                    StatusPill(
                        text = if (isSentinelRunning) "RUNNING IN BACKGROUND" else "IDLE / PAUSED",
                        color = if (isSentinelRunning) BullishGreen else TextSecondary,
                        backgroundColor = if (isSentinelRunning) BullishGreenMuted else ObsidianSurfaceVariant,
                        showDot = isSentinelRunning
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    lastSentinelStatus,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isSentinelRunning) MaterialTheme.colorScheme.onSurface else TextSecondary
                )

                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.BatteryChargingFull, contentDescription = null, tint = if (batteryIgnored) BullishGreen else AmberWarn, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Lock Screen Battery Saver", style = MaterialTheme.typography.labelSmall, color = TextTertiary)
                    }
                    StatusPill(
                        text = if (batteryIgnored) "UNRESTRICTED" else "OPTIMIZED (CAN SLEEP)",
                        color = if (batteryIgnored) BullishGreen else AmberWarn,
                        backgroundColor = if (batteryIgnored) BullishGreenMuted else AmberContainer,
                        showDot = batteryIgnored
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    if (batteryIgnored) {
                        "Unrestricted battery active. Android OEM battery saver will not freeze network or pause SMC analysis when your phone is locked."
                    } else {
                        "Android may suspend network & CPU when phone is locked. Allow unrestricted background battery to ensure zero missed trade signals."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )

                if (!batteryIgnored) {
                    Spacer(Modifier.height(8.dp))
                    Button(
                        onClick = {
                            MarketMonitorService.requestIgnoreBatteryOptimizations(context)
                            batteryIgnored = MarketMonitorService.isBatteryOptimizationIgnored(context)
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = AmberWarn, contentColor = ObsidianSurfaceVariant),
                        modifier = Modifier.fillMaxWidth().height(48.dp)
                    ) {
                        Text("Allow Unrestricted Background Running")
                    }
                }
            }
        }

        item {
            TerminalCard(borderColor = AmberWarn.copy(alpha = 0.4f)) {
                StatusPill("TRANSPARENCY", AmberWarn, AmberContainer)
                Spacer(Modifier.height(4.dp))
                Text(
                    "LK_FX is a decision-support analysis terminal. No broker execution, no profit guarantees, and no fabricated live feeds. Live crypto uses Binance Public API/WS; daily FX uses Frankfurter ECB reference rates.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
            }
        }
    }
}
