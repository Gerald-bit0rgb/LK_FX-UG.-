package com.example.data.local

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.core.TimeUtils
import com.example.data.model.AiConnectionStatus
import com.example.data.model.AiProviderConfig
import com.example.data.model.AiProviderSlot
import com.example.data.model.BreakMethod
import com.example.data.model.MtfConfig
import com.example.data.model.SavedDrawing
import com.example.data.model.SmcConfig
import com.example.data.model.Timeframe
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

private val Context.lkfxDataStore by preferencesDataStore(name = "lkfx_prefs")

data class ChartOverlaySettings(
    val showVolume: Boolean = true,
    // Native SMC overlays are enabled by default; advanced block types stay optional to keep charts readable.
    val showSwings: Boolean = true,
    val showStructure: Boolean = true,
    val showFvg: Boolean = true,
    val showOrderBlocks: Boolean = true,
    val showRejectionBlocks: Boolean = false,
    val showBreakerBlocks: Boolean = false,
    val showLiquidity: Boolean = true,
    val showPremiumDiscount: Boolean = true,
    val showSessionLevels: Boolean = false,
    // AI annotations are not used on the open chart. AI providers belong to Watchlist only.
    val showAiAnnotations: Boolean = false,
    val showAiDtf: Boolean = false,
    val showAiEtf: Boolean = false,
    val showAiCetf: Boolean = false,
    val showAiSwings: Boolean = false,
    val showAiBosChoch: Boolean = false,
    val showAiLiquidity: Boolean = false,
    val showAiOrderBlocks: Boolean = false,
    val showAiFvgs: Boolean = false,
    val showAiPremiumDiscount: Boolean = false
)

data class AppPreferences(
    val timezoneId: String = TimeUtils.DEFAULT_TIMEZONE_ID,
    val defaultSymbol: String = "BTCUSDT",
    val accountBalance: Double = 10_000.0,
    val riskPercent: Double = 1.0,
    val minRiskReward: Double = 2.0,
    val overlays: ChartOverlaySettings = ChartOverlaySettings(),
    val smcConfig: SmcConfig = SmcConfig(),
    val mtfConfig: MtfConfig = MtfConfig(),
    val notificationsEnabled: Boolean = true,
    val backgroundMonitorEnabled: Boolean = true,
    val autoAiMonitorEnabled: Boolean = true,
    val watchlistSymbols: Set<String> = emptySet()
)

class PreferencesStore(private val context: Context) {
    private object Keys {
        val TZ = stringPreferencesKey("timezone_id")
        val SYMBOL = stringPreferencesKey("default_symbol")
        val BALANCE = doublePreferencesKey("account_balance")
        val RISK_PCT = doublePreferencesKey("risk_percent")
        val MIN_RR = doublePreferencesKey("min_rr")
        val NOTIFS = booleanPreferencesKey("notifications_enabled")
        val BG_MONITOR = booleanPreferencesKey("background_monitor_enabled")
        val AUTO_AI_MONITOR = booleanPreferencesKey("auto_ai_monitor_enabled")
        val WATCHLIST = stringSetPreferencesKey("signal_watchlist")
        val GUEST_DRAWINGS = stringPreferencesKey("guest_drawings_json")
        val GUEST_TRADES = stringPreferencesKey("guest_trades_json")
        val GUEST_ALERTS = stringPreferencesKey("guest_alerts_json")
        val GUEST_ANALYSES = stringPreferencesKey("guest_analyses_json")

        val OV_VOL = booleanPreferencesKey("ov_vol")
        val OV_SWINGS = booleanPreferencesKey("ov_swings")
        val OV_STRUCT = booleanPreferencesKey("ov_struct")
        val OV_FVG = booleanPreferencesKey("ov_fvg")
        val OV_OB = booleanPreferencesKey("ov_ob")
        val OV_RB = booleanPreferencesKey("ov_rb")
        val OV_BB = booleanPreferencesKey("ov_bb")
        val OV_LIQ = booleanPreferencesKey("ov_liq")
        val OV_PD = booleanPreferencesKey("ov_pd")
        val OV_SESS = booleanPreferencesKey("ov_sess")
        val OV_AI_ALL = booleanPreferencesKey("ov_ai_all")
        val OV_AI_DTF = booleanPreferencesKey("ov_ai_dtf")
        val OV_AI_ETF = booleanPreferencesKey("ov_ai_etf")
        val OV_AI_CETF = booleanPreferencesKey("ov_ai_cetf")
        val OV_AI_SWINGS = booleanPreferencesKey("ov_ai_swings")
        val OV_AI_BOS = booleanPreferencesKey("ov_ai_bos")
        val OV_AI_LIQ = booleanPreferencesKey("ov_ai_liq")
        val OV_AI_OB = booleanPreferencesKey("ov_ai_ob")
        val OV_AI_FVG = booleanPreferencesKey("ov_ai_fvg")
        val OV_AI_PD = booleanPreferencesKey("ov_ai_pd")
        val OV_AI_ONLY_MIGRATED = booleanPreferencesKey("ov_ai_only_migrated_v1")
        val OV_SMC_ONLY_MIGRATED = booleanPreferencesKey("smc_only_chart_overlay_migrated_v1")

        val EXT_BARS = intPreferencesKey("smc_ext_bars")
        val INT_BARS = intPreferencesKey("smc_int_bars")
        val BREAK_METHOD = stringPreferencesKey("smc_break_method")

        val MTF_DTF = stringPreferencesKey("mtf_dtf")
        val MTF_MTF = stringPreferencesKey("mtf_mtf")
        val MTF_ETF = stringPreferencesKey("mtf_etf")

        fun tauricUrl(slot: AiProviderSlot) = stringPreferencesKey("ai_${slot.id}_url")
        fun tauricModel(slot: AiProviderSlot) = stringPreferencesKey("ai_${slot.id}_model")
        fun tauricEnabled(slot: AiProviderSlot) = booleanPreferencesKey("ai_${slot.id}_enabled")
    }

    val preferencesFlow: Flow<AppPreferences> = context.lkfxDataStore.data.map { p ->
        val ext = (p[Keys.EXT_BARS] ?: 4).coerceIn(2, 10)
        val internal = (p[Keys.INT_BARS] ?: 2).coerceIn(1, 5)
        val bm = if (p[Keys.BREAK_METHOD] == BreakMethod.WICK.name) BreakMethod.WICK else BreakMethod.CANDLE_CLOSE
        val dtf = runCatching { Timeframe.valueOf(p[Keys.MTF_DTF] ?: Timeframe.H4.name) }.getOrDefault(Timeframe.H4)
        val mtf = runCatching { Timeframe.valueOf(p[Keys.MTF_MTF] ?: Timeframe.H1.name) }.getOrDefault(Timeframe.H1)
        val etf = runCatching { Timeframe.valueOf(p[Keys.MTF_ETF] ?: Timeframe.M15.name) }.getOrDefault(Timeframe.M15)
        val minRrVal = p[Keys.MIN_RR] ?: 2.0
        AppPreferences(
            timezoneId = p[Keys.TZ] ?: TimeUtils.DEFAULT_TIMEZONE_ID,
            defaultSymbol = p[Keys.SYMBOL] ?: "BTCUSDT",
            accountBalance = p[Keys.BALANCE] ?: 10_000.0,
            riskPercent = p[Keys.RISK_PCT] ?: 1.0,
            minRiskReward = minRrVal,
            notificationsEnabled = p[Keys.NOTIFS] ?: true,
            backgroundMonitorEnabled = p[Keys.BG_MONITOR] ?: true,
            autoAiMonitorEnabled = p[Keys.AUTO_AI_MONITOR] ?: true,
            watchlistSymbols = p[Keys.WATCHLIST] ?: emptySet(),
            overlays = ChartOverlaySettings(
                showVolume = p[Keys.OV_VOL] ?: true,
                showSwings = p[Keys.OV_SWINGS] ?: true,
                showStructure = p[Keys.OV_STRUCT] ?: true,
                showFvg = p[Keys.OV_FVG] ?: true,
                showOrderBlocks = p[Keys.OV_OB] ?: true,
                showRejectionBlocks = p[Keys.OV_RB] ?: false,
                showBreakerBlocks = p[Keys.OV_BB] ?: false,
                showLiquidity = p[Keys.OV_LIQ] ?: true,
                showPremiumDiscount = p[Keys.OV_PD] ?: true,
                showSessionLevels = p[Keys.OV_SESS] ?: false,
                showAiAnnotations = p[Keys.OV_AI_ALL] ?: false,
                showAiDtf = p[Keys.OV_AI_DTF] ?: false,
                showAiEtf = p[Keys.OV_AI_ETF] ?: false,
                showAiCetf = p[Keys.OV_AI_CETF] ?: false,
                showAiSwings = p[Keys.OV_AI_SWINGS] ?: false,
                showAiBosChoch = p[Keys.OV_AI_BOS] ?: false,
                showAiLiquidity = p[Keys.OV_AI_LIQ] ?: false,
                showAiOrderBlocks = p[Keys.OV_AI_OB] ?: false,
                showAiFvgs = p[Keys.OV_AI_FVG] ?: false,
                showAiPremiumDiscount = p[Keys.OV_AI_PD] ?: false
            ),
            smcConfig = SmcConfig(
                externalLeftBars = ext,
                externalRightBars = ext,
                internalLeftBars = internal,
                internalRightBars = internal,
                breakMethod = bm
            ),
            mtfConfig = MtfConfig(
                directionTf = dtf,
                middleTf = mtf,
                entryTf = etf,
                minRiskReward = minRrVal
            )
        )
    }

    val aiConfigsFlow: Flow<List<AiProviderConfig>> = context.lkfxDataStore.data.map { p ->
        listOf(
            AiProviderConfig(
                slot = AiProviderSlot.GEMINI,
                enabled = true,
                modelId = "gemini-4-hydrogen",
                lastStatus = AiConnectionStatus.READY
            )
        ) + listOf(AiProviderSlot.TAURIC_1, AiProviderSlot.TAURIC_2, AiProviderSlot.TAURIC_3).map { slot ->
            val url = p[Keys.tauricUrl(slot)].orEmpty()
            val model = p[Keys.tauricModel(slot)].orEmpty()
            val enabled = p[Keys.tauricEnabled(slot)] ?: false
            val configured = url.startsWith("https://") && model.isNotBlank()
            AiProviderConfig(
                slot = slot,
                enabled = enabled && configured,
                baseUrl = url,
                modelId = model,
                lastStatus = if (configured) AiConnectionStatus.CONFIGURED else AiConnectionStatus.NOT_CONFIGURED
            )
        }
    }

    suspend fun setTimezone(tzId: String) {
        context.lkfxDataStore.edit { it[Keys.TZ] = tzId }
    }

    suspend fun setDefaultSymbol(symbol: String) {
        context.lkfxDataStore.edit { it[Keys.SYMBOL] = symbol }
    }

    suspend fun setRiskDefaults(balance: Double, riskPct: Double, minRr: Double) {
        context.lkfxDataStore.edit {
            it[Keys.BALANCE] = balance.coerceAtLeast(10.0)
            it[Keys.RISK_PCT] = riskPct.coerceIn(0.1, 20.0)
            it[Keys.MIN_RR] = minRr.coerceIn(0.5, 20.0)
        }
    }

    suspend fun setNotificationsEnabled(enabled: Boolean) {
        context.lkfxDataStore.edit { it[Keys.NOTIFS] = enabled }
    }

    suspend fun setBackgroundMonitorEnabled(enabled: Boolean) {
        context.lkfxDataStore.edit { it[Keys.BG_MONITOR] = enabled }
    }

    suspend fun setAutoAiMonitorEnabled(enabled: Boolean) {
        context.lkfxDataStore.edit { it[Keys.AUTO_AI_MONITOR] = enabled }
    }

    suspend fun toggleWatchlistSymbol(symbol: String): Boolean {
        val clean = symbol.trim().uppercase()
        var added = false
        context.lkfxDataStore.edit { prefs ->
            val current = prefs[Keys.WATCHLIST] ?: emptySet()
            if (clean in current) {
                prefs[Keys.WATCHLIST] = current - clean
                added = false
            } else {
                prefs[Keys.WATCHLIST] = current + clean
                added = true
            }
        }
        return added
    }

    suspend fun updateWatchlistSymbols(symbols: Set<String>) {
        val clean = symbols.map { it.trim().uppercase() }.toSet()
        context.lkfxDataStore.edit { prefs ->
            prefs[Keys.WATCHLIST] = clean
        }
    }

    suspend fun ensureSmcOnlyChartOverlayDefaults() {
        val current = context.lkfxDataStore.data.first()
        if (current[Keys.OV_SMC_ONLY_MIGRATED] == true) return
        val hasAnySmcLayer = listOf(
            Keys.OV_SWINGS, Keys.OV_STRUCT, Keys.OV_FVG, Keys.OV_OB,
            Keys.OV_RB, Keys.OV_BB, Keys.OV_LIQ, Keys.OV_PD, Keys.OV_SESS
        ).any { current[it] == true }
        context.lkfxDataStore.edit { prefs ->
            if (prefs[Keys.OV_SMC_ONLY_MIGRATED] != true) {
                // Preserve existing user selections. If all SMC layers are off, enable the core chart layers.
                if (!hasAnySmcLayer) {
                    prefs[Keys.OV_SWINGS] = true
                    prefs[Keys.OV_STRUCT] = true
                    prefs[Keys.OV_FVG] = true
                    prefs[Keys.OV_OB] = true
                    prefs[Keys.OV_LIQ] = true
                    prefs[Keys.OV_PD] = true
                    prefs[Keys.OV_RB] = false
                    prefs[Keys.OV_BB] = false
                    prefs[Keys.OV_SESS] = false
                }
                // Open Chart is SMC-engine-only: suppress legacy AI chart annotations.
                prefs[Keys.OV_AI_ALL] = false
                prefs[Keys.OV_AI_DTF] = false
                prefs[Keys.OV_AI_ETF] = false
                prefs[Keys.OV_AI_CETF] = false
                prefs[Keys.OV_AI_SWINGS] = false
                prefs[Keys.OV_AI_BOS] = false
                prefs[Keys.OV_AI_LIQ] = false
                prefs[Keys.OV_AI_OB] = false
                prefs[Keys.OV_AI_FVG] = false
                prefs[Keys.OV_AI_PD] = false
                prefs[Keys.OV_SMC_ONLY_MIGRATED] = true
            }
        }
    }

    suspend fun updateOverlays(overlays: ChartOverlaySettings) {
        context.lkfxDataStore.edit {
            it[Keys.OV_AI_ONLY_MIGRATED] = true
            it[Keys.OV_SMC_ONLY_MIGRATED] = true
            it[Keys.OV_VOL] = overlays.showVolume
            it[Keys.OV_SWINGS] = overlays.showSwings
            it[Keys.OV_STRUCT] = overlays.showStructure
            it[Keys.OV_FVG] = overlays.showFvg
            it[Keys.OV_OB] = overlays.showOrderBlocks
            it[Keys.OV_RB] = overlays.showRejectionBlocks
            it[Keys.OV_BB] = overlays.showBreakerBlocks
            it[Keys.OV_LIQ] = overlays.showLiquidity
            it[Keys.OV_PD] = overlays.showPremiumDiscount
            it[Keys.OV_SESS] = overlays.showSessionLevels
            it[Keys.OV_AI_ALL] = overlays.showAiAnnotations
            it[Keys.OV_AI_DTF] = overlays.showAiDtf
            it[Keys.OV_AI_ETF] = overlays.showAiEtf
            it[Keys.OV_AI_CETF] = overlays.showAiCetf
            it[Keys.OV_AI_SWINGS] = overlays.showAiSwings
            it[Keys.OV_AI_BOS] = overlays.showAiBosChoch
            it[Keys.OV_AI_LIQ] = overlays.showAiLiquidity
            it[Keys.OV_AI_OB] = overlays.showAiOrderBlocks
            it[Keys.OV_AI_FVG] = overlays.showAiFvgs
            it[Keys.OV_AI_PD] = overlays.showAiPremiumDiscount
        }
    }

    suspend fun updateSmcConfig(extBars: Int, intBars: Int, method: BreakMethod) {
        context.lkfxDataStore.edit {
            it[Keys.EXT_BARS] = extBars.coerceIn(2, 10)
            it[Keys.INT_BARS] = intBars.coerceIn(1, 5)
            it[Keys.BREAK_METHOD] = method.name
        }
    }

    suspend fun updateMtfConfig(config: MtfConfig) {
        context.lkfxDataStore.edit {
            it[Keys.MTF_DTF] = config.directionTf.name
            it[Keys.MTF_MTF] = config.middleTf.name
            it[Keys.MTF_ETF] = config.entryTf.name
        }
    }

    suspend fun saveTauricEndpoint(slot: AiProviderSlot, baseUrl: String, modelId: String, enabled: Boolean) {
        context.lkfxDataStore.edit {
            it[Keys.tauricUrl(slot)] = baseUrl.trim()
            it[Keys.tauricModel(slot)] = modelId.trim()
            it[Keys.tauricEnabled(slot)] = enabled
        }
    }

    val guestDrawingsFlow: Flow<List<SavedDrawing>> = context.lkfxDataStore.data.map { p ->
        decodeDrawingsJson(p[Keys.GUEST_DRAWINGS])
    }

    suspend fun saveGuestDrawing(drawing: SavedDrawing) {
        val withId = if (drawing.id.isBlank()) drawing.copy(id = "local_${UUID.randomUUID()}") else drawing
        context.lkfxDataStore.edit { p ->
            val list = decodeDrawingsJson(p[Keys.GUEST_DRAWINGS]).toMutableList()
            list.add(0, withId)
            p[Keys.GUEST_DRAWINGS] = encodeDrawingsJson(list.take(100))
        }
    }

    suspend fun deleteGuestDrawing(drawingId: String) {
        context.lkfxDataStore.edit { p ->
            val list = decodeDrawingsJson(p[Keys.GUEST_DRAWINGS]).filterNot { it.id == drawingId }
            p[Keys.GUEST_DRAWINGS] = encodeDrawingsJson(list)
        }
    }

    val guestTradesFlow: Flow<List<com.example.data.model.JournalTrade>> = context.lkfxDataStore.data.map { p ->
        decodeTradesJson(p[Keys.GUEST_TRADES])
    }

    suspend fun saveGuestTrade(trade: com.example.data.model.JournalTrade) {
        val withId = if (trade.id.isBlank()) trade.copy(id = "local_tr_${UUID.randomUUID()}") else trade
        context.lkfxDataStore.edit { p ->
            val list = decodeTradesJson(p[Keys.GUEST_TRADES]).toMutableList()
            list.add(0, withId)
            p[Keys.GUEST_TRADES] = encodeTradesJson(list.take(150))
        }
    }

    suspend fun updateGuestTrade(tradeId: String, updates: Map<String, Any?>) {
        context.lkfxDataStore.edit { p ->
            val list = decodeTradesJson(p[Keys.GUEST_TRADES]).map { t ->
                if (t.id != tradeId) t else t.copy(
                    status = (updates["status"] as? String) ?: t.status,
                    stopLoss = (updates["stopLoss"] as? Number)?.toDouble() ?: t.stopLoss,
                    takeProfit = (updates["takeProfit"] as? Number)?.toDouble() ?: t.takeProfit,
                    positionSize = (updates["positionSize"] as? Number)?.toDouble() ?: t.positionSize,
                    plannedRr = (updates["plannedRr"] as? Number)?.toDouble() ?: t.plannedRr,
                    exitPrice = (updates["exitPrice"] as? Number)?.toDouble() ?: t.exitPrice,
                    actualPnl = (updates["actualPnl"] as? Number)?.toDouble() ?: t.actualPnl,
                    rMultiple = (updates["rMultiple"] as? Number)?.toDouble() ?: t.rMultiple,
                    exitReason = (updates["exitReason"] as? String) ?: t.exitReason,
                    lessonsLearned = (updates["lessonsLearned"] as? String) ?: t.lessonsLearned,
                    exitTimeMs = (updates["exitTimeMs"] as? Number)?.toLong() ?: t.exitTimeMs
                )
            }
            p[Keys.GUEST_TRADES] = encodeTradesJson(list)
        }
    }

    suspend fun deleteGuestTrade(tradeId: String) {
        context.lkfxDataStore.edit { p ->
            val list = decodeTradesJson(p[Keys.GUEST_TRADES]).filterNot { it.id == tradeId }
            p[Keys.GUEST_TRADES] = encodeTradesJson(list)
        }
    }

    val guestAlertsFlow: Flow<List<com.example.data.model.PriceAlert>> = context.lkfxDataStore.data.map { p ->
        decodeAlertsJson(p[Keys.GUEST_ALERTS])
    }

    suspend fun saveGuestAlert(alert: com.example.data.model.PriceAlert) {
        val withId = if (alert.id.isBlank()) alert.copy(id = "local_al_${UUID.randomUUID()}") else alert
        context.lkfxDataStore.edit { p ->
            val list = decodeAlertsJson(p[Keys.GUEST_ALERTS]).toMutableList()
            list.add(0, withId)
            p[Keys.GUEST_ALERTS] = encodeAlertsJson(list.take(100))
        }
    }

    suspend fun updateGuestAlert(alertId: String, updates: Map<String, Any?>) {
        context.lkfxDataStore.edit { p ->
            val list = decodeAlertsJson(p[Keys.GUEST_ALERTS]).map { a ->
                if (a.id != alertId) a else a.copy(
                    status = (updates["status"] as? String) ?: a.status,
                    lastTriggeredAtMs = (updates["lastTriggeredAtMs"] as? Number)?.toLong() ?: a.lastTriggeredAtMs,
                    triggerPrice = (updates["triggerPrice"] as? Number)?.toDouble() ?: a.triggerPrice
                )
            }
            p[Keys.GUEST_ALERTS] = encodeAlertsJson(list)
        }
    }

    suspend fun deleteGuestAlert(alertId: String) {
        context.lkfxDataStore.edit { p ->
            val list = decodeAlertsJson(p[Keys.GUEST_ALERTS]).filterNot { it.id == alertId }
            p[Keys.GUEST_ALERTS] = encodeAlertsJson(list)
        }
    }

    val guestAnalysesFlow: Flow<List<com.example.data.model.SavedAnalysis>> = context.lkfxDataStore.data.map { p ->
        decodeAnalysesJson(p[Keys.GUEST_ANALYSES])
    }

    suspend fun saveGuestAnalysis(analysis: com.example.data.model.SavedAnalysis) {
        val withId = if (analysis.id.isBlank()) analysis.copy(id = "local_an_${UUID.randomUUID()}") else analysis
        context.lkfxDataStore.edit { p ->
            val list = decodeAnalysesJson(p[Keys.GUEST_ANALYSES]).toMutableList()
            list.add(0, withId)
            p[Keys.GUEST_ANALYSES] = encodeAnalysesJson(list.take(80))
        }
    }

    suspend fun deleteGuestAnalysis(analysisId: String) {
        context.lkfxDataStore.edit { p ->
            val list = decodeAnalysesJson(p[Keys.GUEST_ANALYSES]).filterNot { it.id == analysisId }
            p[Keys.GUEST_ANALYSES] = encodeAnalysesJson(list)
        }
    }

    suspend fun clearGuestData(
        clearTrades: Boolean,
        clearAlerts: Boolean,
        clearDrawings: Boolean,
        clearAnalyses: Boolean
    ) {
        context.lkfxDataStore.edit { p ->
            if (clearTrades) p.remove(Keys.GUEST_TRADES)
            if (clearAlerts) p.remove(Keys.GUEST_ALERTS)
            if (clearDrawings) p.remove(Keys.GUEST_DRAWINGS)
            if (clearAnalyses) p.remove(Keys.GUEST_ANALYSES)
        }
    }

    private fun decodeDrawingsJson(raw: String?): List<SavedDrawing> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(
                        SavedDrawing(
                            id = o.optString("id"),
                            symbol = o.optString("symbol"),
                            timeframe = o.optString("timeframe", "H1"),
                            drawingType = o.optString("drawingType", "HORIZONTAL_LINE"),
                            price1 = o.optDouble("price1", 0.0),
                            time1Ms = o.optLong("time1Ms", 0L),
                            price2 = if (o.has("price2") && !o.isNull("price2")) o.optDouble("price2") else null,
                            time2Ms = if (o.has("time2Ms") && !o.isNull("time2Ms")) o.optLong("time2Ms") else null,
                            colorHex = o.optLong("colorHex", 0xFF38BDF8),
                            label = o.optString("label"),
                            reversed = o.optBoolean("reversed", false)
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun encodeDrawingsJson(list: List<SavedDrawing>): String {
        val arr = JSONArray()
        list.forEach { d ->
            val obj = JSONObject().apply {
                put("id", d.id)
                put("symbol", d.symbol)
                put("timeframe", d.timeframe)
                put("drawingType", d.drawingType)
                put("price1", d.price1)
                put("time1Ms", d.time1Ms)
                d.price2?.let { put("price2", it) }
                d.time2Ms?.let { put("time2Ms", it) }
                put("colorHex", d.colorHex)
                put("label", d.label)
                put("reversed", d.reversed)
            }
            arr.put(obj)
        }
        return arr.toString()
    }

    private fun decodeTradesJson(raw: String?): List<com.example.data.model.JournalTrade> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(
                        com.example.data.model.JournalTrade(
                            id = o.optString("id"),
                            symbol = o.optString("symbol"),
                            direction = o.optString("direction", "LONG"),
                            status = o.optString("status", "OPEN"),
                            entryPrice = o.optDouble("entryPrice", 0.0),
                            stopLoss = o.optDouble("stopLoss", 0.0),
                            takeProfit = o.optDouble("takeProfit", 0.0),
                            exitPrice = if (o.has("exitPrice") && !o.isNull("exitPrice")) o.optDouble("exitPrice") else null,
                            positionSize = o.optDouble("positionSize", 0.0),
                            riskPercent = o.optDouble("riskPercent", 1.0),
                            plannedRr = o.optDouble("plannedRr", 0.0),
                            actualPnl = if (o.has("actualPnl") && !o.isNull("actualPnl")) o.optDouble("actualPnl") else null,
                            rMultiple = if (o.has("rMultiple") && !o.isNull("rMultiple")) o.optDouble("rMultiple") else null,
                            sessionName = o.optString("sessionName", "London"),
                            timeframe = o.optString("timeframe", "M15"),
                            strategy = o.optString("strategy", "SMC Liquidity Sweep"),
                            setupNotes = o.optString("setupNotes"),
                            entryReason = o.optString("entryReason"),
                            exitReason = o.optString("exitReason"),
                            lessonsLearned = o.optString("lessonsLearned"),
                            followedRules = o.optBoolean("followedRules", true),
                            followedRisk = o.optBoolean("followedRisk", true),
                            screenshotUri = o.optString("screenshotUri").takeIf { it.isNotBlank() },
                            signalId = o.optString("signalId").takeIf { it.isNotBlank() },
                            entryTimeMs = o.optLong("entryTimeMs", 0L),
                            exitTimeMs = if (o.has("exitTimeMs") && !o.isNull("exitTimeMs")) o.optLong("exitTimeMs") else null
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun encodeTradesJson(list: List<com.example.data.model.JournalTrade>): String {
        val arr = JSONArray()
        list.forEach { t ->
            arr.put(
                JSONObject().apply {
                    put("id", t.id)
                    put("symbol", t.symbol)
                    put("direction", t.direction)
                    put("status", t.status)
                    put("entryPrice", t.entryPrice)
                    put("stopLoss", t.stopLoss)
                    put("takeProfit", t.takeProfit)
                    t.exitPrice?.let { put("exitPrice", it) }
                    put("positionSize", t.positionSize)
                    put("riskPercent", t.riskPercent)
                    put("plannedRr", t.plannedRr)
                    t.actualPnl?.let { put("actualPnl", it) }
                    t.rMultiple?.let { put("rMultiple", it) }
                    put("sessionName", t.sessionName)
                    put("timeframe", t.timeframe)
                    put("strategy", t.strategy)
                    put("setupNotes", t.setupNotes)
                    put("entryReason", t.entryReason)
                    put("exitReason", t.exitReason)
                    put("lessonsLearned", t.lessonsLearned)
                    put("followedRules", t.followedRules)
                    put("followedRisk", t.followedRisk)
                    t.screenshotUri?.let { put("screenshotUri", it) }
                    t.signalId?.let { put("signalId", it) }
                    put("entryTimeMs", t.entryTimeMs)
                    t.exitTimeMs?.let { put("exitTimeMs", it) }
                }
            )
        }
        return arr.toString()
    }

    private fun decodeAlertsJson(raw: String?): List<com.example.data.model.PriceAlert> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(
                        com.example.data.model.PriceAlert(
                            id = o.optString("id"),
                            symbol = o.optString("symbol"),
                            condition = o.optString("condition", "CROSS_ABOVE"),
                            targetValue = o.optDouble("targetValue", 0.0),
                            timeframe = o.optString("timeframe", "M15"),
                            status = o.optString("status", "ACTIVE"),
                            note = o.optString("note"),
                            lastTriggeredAtMs = if (o.has("lastTriggeredAtMs") && !o.isNull("lastTriggeredAtMs")) o.optLong("lastTriggeredAtMs") else null,
                            triggerPrice = if (o.has("triggerPrice") && !o.isNull("triggerPrice")) o.optDouble("triggerPrice") else null
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun encodeAlertsJson(list: List<com.example.data.model.PriceAlert>): String {
        val arr = JSONArray()
        list.forEach { a ->
            arr.put(
                JSONObject().apply {
                    put("id", a.id)
                    put("symbol", a.symbol)
                    put("condition", a.condition)
                    put("targetValue", a.targetValue)
                    put("timeframe", a.timeframe)
                    put("status", a.status)
                    put("note", a.note)
                    a.lastTriggeredAtMs?.let { put("lastTriggeredAtMs", it) }
                    a.triggerPrice?.let { put("triggerPrice", it) }
                }
            )
        }
        return arr.toString()
    }

    private fun decodeAnalysesJson(raw: String?): List<com.example.data.model.SavedAnalysis> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(
                        com.example.data.model.SavedAnalysis(
                            id = o.optString("id"),
                            symbol = o.optString("symbol"),
                            directionTf = o.optString("directionTf", "H4"),
                            middleTf = o.optString("middleTf", "H1"),
                            entryTf = o.optString("entryTf", "M15"),
                            bias = o.optString("bias", "UNCLEAR"),
                            setupStatus = o.optString("setupStatus", "NO_TRADE"),
                            provider = o.optString("provider", "GEMINI"),
                            entryPrice = if (o.has("entryPrice") && !o.isNull("entryPrice")) o.optDouble("entryPrice") else null,
                            stopLoss = if (o.has("stopLoss") && !o.isNull("stopLoss")) o.optDouble("stopLoss") else null,
                            takeProfit = if (o.has("takeProfit") && !o.isNull("takeProfit")) o.optDouble("takeProfit") else null,
                            riskReward = if (o.has("riskReward") && !o.isNull("riskReward")) o.optDouble("riskReward") else null,
                            summary = o.optString("summary"),
                            invalidation = o.optString("invalidation")
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun encodeAnalysesJson(list: List<com.example.data.model.SavedAnalysis>): String {
        val arr = JSONArray()
        list.forEach { a ->
            arr.put(
                JSONObject().apply {
                    put("id", a.id)
                    put("symbol", a.symbol)
                    put("directionTf", a.directionTf)
                    put("middleTf", a.middleTf)
                    put("entryTf", a.entryTf)
                    put("bias", a.bias)
                    put("setupStatus", a.setupStatus)
                    put("provider", a.provider)
                    a.entryPrice?.let { put("entryPrice", it) }
                    a.stopLoss?.let { put("stopLoss", it) }
                    a.takeProfit?.let { put("takeProfit", it) }
                    a.riskReward?.let { put("riskReward", it) }
                    put("summary", a.summary)
                    put("invalidation", a.invalidation)
                }
            )
        }
        return arr.toString()
    }
}
