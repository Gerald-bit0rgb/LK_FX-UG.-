package com.example.data.local

import android.content.Context
import com.example.data.model.AiAnnotationStatus
import com.example.data.model.AiAnnotationType
import com.example.data.model.AiChartAnnotation
import com.example.data.model.AiDecision
import com.example.data.model.AiSignalLifecycleStatus
import com.example.data.model.AiSignalPlan
import com.example.data.model.AiSmcAnalysisSnapshot
import com.example.data.model.AiTimeframeAnalysis
import com.example.data.model.EngineComparison
import com.example.data.model.MarketBias
import com.example.data.model.SafetyCheckItem
import com.example.data.model.SafetyValidationResult
import com.example.data.model.SetupStatus
import com.example.data.model.TimeframeRole
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persistent local store for AI SMC analysis snapshots, structured chart drawings,
 * signal history, and lifecycle states, strictly isolated per authenticated user ID (or guest).
 */
class AiSignalStore(context: Context, userScopeId: String = "guest") {

    private val scopeKey = userScopeId.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "guest" }
    private val prefs = context.applicationContext.getSharedPreferences(
        "lkfx_ai_smc_store_$scopeKey",
        Context.MODE_PRIVATE
    )

    fun loadHistory(): List<AiSmcAnalysisSnapshot> {
        val raw = prefs.getString(KEY_HISTORY, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { idx ->
                arr.optJSONObject(idx)?.let(::decodeSnapshot)
            }.filterNot { it.isDiagnosticFallback() }
        }.getOrDefault(emptyList())
    }

    fun loadLatestBySymbol(): Map<String, AiSmcAnalysisSnapshot> =
        loadHistory().groupBy { it.symbol.uppercase() }.mapValues { it.value.maxBy { s -> s.generatedAtMs } }

    fun saveSnapshot(snapshot: AiSmcAnalysisSnapshot) {
        if (snapshot.isDiagnosticFallback()) return
        val current = loadHistory().filterNot { it.id == snapshot.id }.toMutableList()
        current.add(0, snapshot)
        val trimmed = current.take(MAX_HISTORY)
        prefs.edit().putString(KEY_HISTORY, JSONArray(trimmed.map(::encodeSnapshot)).toString()).apply()
    }

    private fun AiSmcAnalysisSnapshot.isDiagnosticFallback(): Boolean =
        !isAiGenerated && (id.startsWith("watch_algo_") || providerLabel.contains("Algorithmic Diagnostic", ignoreCase = true))

    fun updateLifecycle(
        snapshotId: String,
        newStatus: AiSignalLifecycleStatus,
        outcomePrice: Double,
        outcomeAtMs: Long
    ) {
        val updated = loadHistory().map { s ->
            if (s.id == snapshotId) {
                s.copy(
                    lifecycleStatus = newStatus,
                    lastOutcomePrice = outcomePrice,
                    lastOutcomeAtMs = outcomeAtMs
                )
            } else s
        }
        prefs.edit().putString(KEY_HISTORY, JSONArray(updated.map(::encodeSnapshot)).toString()).apply()
    }

    fun loadLatestOpenChartBySymbol(): Map<String, AiSmcAnalysisSnapshot> {
        val raw = prefs.getString(KEY_OPEN_CHART_LATEST, null) ?: return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            buildMap {
                obj.keys().forEach { sym ->
                    val item = obj.optJSONObject(sym) ?: return@forEach
                    val snap = decodeSnapshot(item)
                    if (snap.isOpenChartKey1Snapshot) {
                        put(sym.uppercase(), snap)
                    }
                }
            }
        }.getOrDefault(emptyMap())
    }

    fun saveOpenChartSnapshot(snapshot: AiSmcAnalysisSnapshot) {
        val map = loadLatestOpenChartBySymbol().toMutableMap()
        map[snapshot.symbol.uppercase()] = snapshot
        val root = JSONObject()
        map.forEach { (sym, snap) -> root.put(sym, encodeSnapshot(snap)) }
        prefs.edit().putString(KEY_OPEN_CHART_LATEST, root.toString()).apply()
    }

    fun stripOpenChartAnnotations() {
        val current = loadLatestOpenChartBySymbol()
        if (current.isEmpty()) return
        val root = JSONObject()
        current.forEach { (sym, snap) ->
            val stripped = snap.copy(
                dtf = snap.dtf.copy(annotations = emptyList()),
                etf = snap.etf.copy(annotations = emptyList()),
                cetf = snap.cetf.copy(annotations = emptyList()),
                providerLabel = snap.providerLabel,
                drawingsGeneratedByKey2 = false
            )
            root.put(sym, encodeSnapshot(stripped))
        }
        prefs.edit().putString(KEY_OPEN_CHART_LATEST, root.toString()).apply()
    }

    fun clearOpenChartSnapshots() {
        val ed = prefs.edit().remove(KEY_OPEN_CHART_LATEST)
        prefs.all.keys.filter { it.startsWith("open_fp_") }.forEach { ed.remove(it) }
        ed.apply()
    }

    fun getLastOpenChartCandleFingerprint(symbol: String): String? =
        prefs.getString("open_fp_${symbol.uppercase()}", null)

    fun setLastOpenChartCandleFingerprint(symbol: String, fingerprint: String) {
        prefs.edit().putString("open_fp_${symbol.uppercase()}", fingerprint).apply()
    }

    fun getLastCandleFingerprint(symbol: String): String? =
        prefs.getString("fp_${symbol.uppercase()}", null)

    fun setLastCandleFingerprint(symbol: String, fingerprint: String) {
        prefs.edit().putString("fp_${symbol.uppercase()}", fingerprint).apply()
    }

    fun getRecentApprovedFingerprints(): Set<String> =
        prefs.getStringSet(KEY_APPROVED_FPS, emptySet())?.toSet().orEmpty()

    fun addApprovedFingerprint(fp: String): Boolean {
        val set = getRecentApprovedFingerprints().toMutableSet()
        val added = set.add(fp)
        val capped = if (set.size > 120) set.toList().takeLast(120).toSet() else set
        prefs.edit().putStringSet(KEY_APPROVED_FPS, capped).commit()
        return added
    }

    fun hasSentSignalNotification(fp: String): Boolean {
        if (fp.isBlank()) return false
        return prefs.getStringSet(KEY_SENT_SIGNAL_NOTIFS, emptySet())?.contains(fp) == true
    }

    fun markSignalNotificationSent(fp: String): Boolean {
        if (fp.isBlank()) return false
        val current = prefs.getStringSet(KEY_SENT_SIGNAL_NOTIFS, emptySet())?.toMutableSet() ?: mutableSetOf()
        val added = current.add(fp)
        if (!added) return false
        val capped = if (current.size > 160) current.toList().takeLast(160).toSet() else current
        prefs.edit().putStringSet(KEY_SENT_SIGNAL_NOTIFS, capped).commit()
        return true
    }

    fun hasSentLifecycleNotification(snapshotId: String, status: AiSignalLifecycleStatus): Boolean {
        val key = "${snapshotId}_${status.name}"
        return prefs.getStringSet(KEY_SENT_LIFECYCLE_NOTIFS, emptySet())?.contains(key) == true
    }

    fun markLifecycleNotificationSent(snapshotId: String, status: AiSignalLifecycleStatus): Boolean {
        val key = "${snapshotId}_${status.name}"
        val current = prefs.getStringSet(KEY_SENT_LIFECYCLE_NOTIFS, emptySet())?.toMutableSet() ?: mutableSetOf()
        val added = current.add(key)
        if (!added) return false
        val capped = if (current.size > 300) current.toList().takeLast(300).toSet() else current
        prefs.edit().putStringSet(KEY_SENT_LIFECYCLE_NOTIFS, capped).commit()
        return true
    }

    private fun encodeSnapshot(s: AiSmcAnalysisSnapshot): JSONObject = JSONObject().apply {
        put("id", s.id)
        put("symbol", s.symbol)
        put("generatedAtMs", s.generatedAtMs)
        put("expiresAtMs", s.expiresAtMs)
        put("candleFingerprint", s.candleFingerprint)
        put("isAiGenerated", s.isAiGenerated)
        put("providerLabel", s.providerLabel)
        put("modelName", s.modelName)
        put("dtf", encodeTfAnalysis(s.dtf))
        put("etf", encodeTfAnalysis(s.etf))
        put("cetf", encodeTfAnalysis(s.cetf))
        put("decision", s.decision.name)
        put("confidence", s.confidence)
        put("summaryExplanation", s.summaryExplanation)
        put("supportingEvidence", JSONArray(s.supportingEvidence))
        put("conflictingEvidence", JSONArray(s.conflictingEvidence))
        put("missingConfirmations", JSONArray(s.missingConfirmations))
        put("invalidatingConditions", JSONArray(s.invalidatingConditions))
        s.signalPlan?.let { put("signalPlan", encodeSignalPlan(it)) }
        put("safetyValidation", encodeSafety(s.safetyValidation))
        s.comparison?.let { put("comparison", encodeComparison(it)) }
        put("lifecycleStatus", s.lifecycleStatus.name)
        s.lastOutcomePrice?.let { put("lastOutcomePrice", it) }
        s.lastOutcomeAtMs?.let { put("lastOutcomeAtMs", it) }
        put("drawingsGeneratedByKey2", s.drawingsGeneratedByKey2)
    }

    private fun decodeSnapshot(o: JSONObject): AiSmcAnalysisSnapshot {
        val dtf = decodeTfAnalysis(o.getJSONObject("dtf"))
        val etf = decodeTfAnalysis(o.getJSONObject("etf"))
        val cetf = decodeTfAnalysis(o.getJSONObject("cetf"))
        val providerLabel = o.optString("providerLabel", "Google Gemini")
        // Open-chart snapshots are never trade-authorizing, regardless of which Gemini
        // provider generated them. Keep the legacy Key #1 label readable for saved data.
        val isOpenChart = providerLabel.startsWith("Custom Gemini Key #1") ||
            providerLabel.startsWith("Open Chart", ignoreCase = true)
        return AiSmcAnalysisSnapshot(
            id = o.optString("id"),
            symbol = o.optString("symbol"),
            generatedAtMs = o.optLong("generatedAtMs"),
            expiresAtMs = o.optLong("expiresAtMs"),
            candleFingerprint = o.optString("candleFingerprint"),
            isAiGenerated = o.optBoolean("isAiGenerated", false),
            providerLabel = providerLabel,
            modelName = o.optString("modelName", "unknown"),
            dtf = dtf,
            etf = etf,
            cetf = cetf,
            decision = AiDecision.fromRaw(o.optString("decision", "NO_TRADE")),
            confidence = o.optString("confidence", "Low"),
            summaryExplanation = o.optString("summaryExplanation"),
            supportingEvidence = jsonStringList(o.optJSONArray("supportingEvidence")),
            conflictingEvidence = jsonStringList(o.optJSONArray("conflictingEvidence")),
            missingConfirmations = jsonStringList(o.optJSONArray("missingConfirmations")),
            invalidatingConditions = jsonStringList(o.optJSONArray("invalidatingConditions")),
            signalPlan = if (isOpenChart || !o.optBoolean("isAiGenerated", false)) null else o.optJSONObject("signalPlan")?.let(::decodeSignalPlan),
            safetyValidation = decodeSafety(o.optJSONObject("safetyValidation")),
            comparison = o.optJSONObject("comparison")?.let(::decodeComparison),
            lifecycleStatus = runCatching {
                AiSignalLifecycleStatus.valueOf(o.optString("lifecycleStatus", AiSignalLifecycleStatus.WAITING_FOR_ENTRY.name))
            }.getOrDefault(AiSignalLifecycleStatus.WAITING_FOR_ENTRY),
            lastOutcomePrice = if (o.has("lastOutcomePrice") && !o.isNull("lastOutcomePrice")) o.optDouble("lastOutcomePrice") else null,
            lastOutcomeAtMs = if (o.has("lastOutcomeAtMs") && !o.isNull("lastOutcomeAtMs")) o.optLong("lastOutcomeAtMs") else null,
            drawingsGeneratedByKey2 = o.optBoolean("drawingsGeneratedByKey2", false)
        )
    }

    private fun encodeTfAnalysis(t: AiTimeframeAnalysis): JSONObject = JSONObject().apply {
        put("role", t.role.name)
        put("timeframe", t.timeframe)
        put("bias", t.bias.name)
        put("structureSummary", t.structureSummary)
        put("keyEvidence", JSONArray(t.keyEvidence))
        put("annotations", JSONArray(t.annotations.map(::encodeAnnotation)))
    }

    private fun decodeTfAnalysis(o: JSONObject): AiTimeframeAnalysis = AiTimeframeAnalysis(
        role = TimeframeRole.fromCode(o.optString("role", "ETF")),
        timeframe = o.optString("timeframe", "H1"),
        bias = runCatching { MarketBias.valueOf(o.optString("bias", "UNCLEAR")) }.getOrDefault(MarketBias.UNCLEAR),
        structureSummary = o.optString("structureSummary"),
        keyEvidence = jsonStringList(o.optJSONArray("keyEvidence")),
        annotations = (0 until (o.optJSONArray("annotations")?.length() ?: 0)).mapNotNull { i ->
            o.optJSONArray("annotations")?.optJSONObject(i)?.let(::decodeAnnotation)
        }
    )

    private fun encodeAnnotation(a: AiChartAnnotation): JSONObject = JSONObject().apply {
        put("id", a.id)
        put("symbol", a.symbol)
        put("timeframeRole", a.timeframeRole.name)
        put("timeframe", a.timeframe)
        put("annotationType", a.annotationType.name)
        put("direction", a.direction.name)
        a.price?.let { put("price", it) }
        a.priceLow?.let { put("priceLow", it) }
        a.priceHigh?.let { put("priceHigh", it) }
        put("startTimestampMs", a.startTimestampMs)
        a.endTimestampMs?.let { put("endTimestampMs", it) }
        put("status", a.status.name)
        put("label", a.label)
        put("explanation", a.explanation)
        put("confidence", a.confidence)
    }

    private fun decodeAnnotation(o: JSONObject): AiChartAnnotation = AiChartAnnotation(
        id = o.optString("id"),
        symbol = o.optString("symbol"),
        timeframeRole = TimeframeRole.fromCode(o.optString("timeframeRole", "ETF")),
        timeframe = o.optString("timeframe"),
        annotationType = AiAnnotationType.fromRaw(o.optString("annotationType", "LIQUIDITY_POOL")),
        direction = runCatching { MarketBias.valueOf(o.optString("direction", "UNCLEAR")) }.getOrDefault(MarketBias.UNCLEAR),
        price = if (o.has("price") && !o.isNull("price")) o.optDouble("price") else null,
        priceLow = if (o.has("priceLow") && !o.isNull("priceLow")) o.optDouble("priceLow") else null,
        priceHigh = if (o.has("priceHigh") && !o.isNull("priceHigh")) o.optDouble("priceHigh") else null,
        startTimestampMs = o.optLong("startTimestampMs"),
        endTimestampMs = if (o.has("endTimestampMs") && !o.isNull("endTimestampMs")) o.optLong("endTimestampMs") else null,
        status = AiAnnotationStatus.fromRaw(o.optString("status", "ACTIVE")),
        label = o.optString("label"),
        explanation = o.optString("explanation"),
        confidence = o.optString("confidence", "Moderate")
    )

    private fun encodeSignalPlan(p: AiSignalPlan): JSONObject = JSONObject().apply {
        put("symbol", p.symbol)
        put("direction", p.direction.name)
        put("entryLow", p.entryLow)
        put("entryHigh", p.entryHigh)
        put("entryMid", p.entryMid)
        put("stopLoss", p.stopLoss)
        put("takeProfit1", p.takeProfit1)
        put("takeProfit2", p.takeProfit2)
        put("calculatedRrTp1", p.calculatedRrTp1)
        put("calculatedRrTp2", p.calculatedRrTp2)
        put("invalidationCondition", p.invalidationCondition)
        put("supportingEvidence", JSONArray(p.supportingEvidence))
        put("conflictingEvidence", JSONArray(p.conflictingEvidence))
        put("missingConfirmations", JSONArray(p.missingConfirmations))
        put("confidence", p.confidence)
        put("explanation", p.explanation)
    }

    private fun decodeSignalPlan(o: JSONObject): AiSignalPlan = AiSignalPlan(
        symbol = o.optString("symbol"),
        direction = AiDecision.fromRaw(o.optString("direction", "NO_TRADE")),
        entryLow = o.optDouble("entryLow"),
        entryHigh = o.optDouble("entryHigh"),
        entryMid = o.optDouble("entryMid"),
        stopLoss = o.optDouble("stopLoss"),
        takeProfit1 = o.optDouble("takeProfit1"),
        takeProfit2 = o.optDouble("takeProfit2"),
        calculatedRrTp1 = o.optDouble("calculatedRrTp1"),
        calculatedRrTp2 = o.optDouble("calculatedRrTp2"),
        invalidationCondition = o.optString("invalidationCondition"),
        supportingEvidence = jsonStringList(o.optJSONArray("supportingEvidence")),
        conflictingEvidence = jsonStringList(o.optJSONArray("conflictingEvidence")),
        missingConfirmations = jsonStringList(o.optJSONArray("missingConfirmations")),
        confidence = o.optString("confidence"),
        explanation = o.optString("explanation")
    )

    private fun encodeSafety(v: SafetyValidationResult): JSONObject = JSONObject().apply {
        put("approved", v.approved)
        put("rejectionReasons", JSONArray(v.rejectionReasons))
        v.calculatedRrTp1?.let { put("calculatedRrTp1", it) }
        v.calculatedRrTp2?.let { put("calculatedRrTp2", it) }
        put(
            "checks",
            JSONArray(
                v.checks.map { c ->
                    JSONObject().apply {
                        put("name", c.name)
                        put("passed", c.passed)
                        put("detail", c.detail)
                        put("blocking", c.blocking)
                    }
                }
            )
        )
    }

    private fun decodeSafety(o: JSONObject?): SafetyValidationResult {
        if (o == null) return SafetyValidationResult(false, emptyList(), listOf("Missing validation metadata"))
        val checksArr = o.optJSONArray("checks")
        val checks = (0 until (checksArr?.length() ?: 0)).mapNotNull { i ->
            checksArr?.optJSONObject(i)?.let { c ->
                SafetyCheckItem(
                    name = c.optString("name"),
                    passed = c.optBoolean("passed", false),
                    detail = c.optString("detail"),
                    blocking = c.optBoolean("blocking", true)
                )
            }
        }
        return SafetyValidationResult(
            approved = o.optBoolean("approved", false),
            checks = checks,
            rejectionReasons = jsonStringList(o.optJSONArray("rejectionReasons")),
            calculatedRrTp1 = if (o.has("calculatedRrTp1") && !o.isNull("calculatedRrTp1")) o.optDouble("calculatedRrTp1") else null,
            calculatedRrTp2 = if (o.has("calculatedRrTp2") && !o.isNull("calculatedRrTp2")) o.optDouble("calculatedRrTp2") else null
        )
    }

    private fun encodeComparison(c: EngineComparison): JSONObject = JSONObject().apply {
        put("deterministicBias", c.deterministicBias.name)
        put("deterministicStatus", c.deterministicStatus.name)
        put("agreesWithAi", c.agreesWithAi)
        put("note", c.note)
    }

    private fun decodeComparison(o: JSONObject): EngineComparison = EngineComparison(
        deterministicBias = runCatching { MarketBias.valueOf(o.optString("deterministicBias", "UNCLEAR")) }.getOrDefault(MarketBias.UNCLEAR),
        deterministicStatus = runCatching { SetupStatus.valueOf(o.optString("deterministicStatus", "NO_TRADE")) }.getOrDefault(SetupStatus.NO_TRADE),
        agreesWithAi = o.optBoolean("agreesWithAi", false),
        note = o.optString("note")
    )

    private fun jsonStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
    }

    companion object {
        private const val KEY_HISTORY = "ai_smc_signal_history_v1"
        private const val KEY_OPEN_CHART_LATEST = "ai_open_chart_latest_v1"
        private const val KEY_APPROVED_FPS = "ai_smc_approved_fps_v1"
        private const val KEY_SENT_SIGNAL_NOTIFS = "ai_smc_sent_sig_notifs_v1"
        private const val KEY_SENT_LIFECYCLE_NOTIFS = "ai_smc_sent_life_notifs_v1"
        private const val MAX_HISTORY = 40
    }
}
