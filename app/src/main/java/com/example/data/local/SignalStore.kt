package com.example.data.local

import android.content.Context
import com.example.data.model.HtfPdArrayRef
import com.example.data.model.MarketBias
import com.example.data.model.MitigationStatus
import com.example.data.model.PdArrayInteraction
import com.example.data.model.PdArrayType
import com.example.data.model.SafetyCheckItem
import com.example.data.model.SafetyValidationResult
import com.example.data.model.SignalDecision
import com.example.data.model.SignalLifecycleStatus
import com.example.data.model.SignalTimeframeSummary
import com.example.data.model.SmcSignalPlan
import com.example.data.model.SmcSignalSnapshot
import com.example.data.model.StructureEventType
import com.example.data.model.TimeframeRole
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persistent local store for deterministic 3-TF SMC signal snapshots,
 * lifecycle tracking, and event-level deduplication (one alert per distinct CETF event),
 * scoped per authenticated user UID (or guest).
 */
class SignalStore(context: Context, userScopeId: String = "guest") {

    private val scopeKey = userScopeId.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "guest" }
    private val prefs = context.applicationContext.getSharedPreferences(
        "lkfx_smc_signal_store_$scopeKey",
        Context.MODE_PRIVATE
    )

    fun loadHistory(): List<SmcSignalSnapshot> {
        historyCache[scopeKey]?.let { return it }
        val raw = prefs.getString(KEY_HISTORY, null) ?: return emptyList()
        val parsed = runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { idx ->
                arr.optJSONObject(idx)?.let(::decodeSnapshot)
            }
        }.getOrDefault(emptyList())
        historyCache[scopeKey] = parsed
        return parsed
    }

    fun loadLatestBySymbol(): Map<String, SmcSignalSnapshot> =
        loadHistory().groupBy { it.symbol.uppercase() }.mapValues { it.value.maxBy { s -> s.generatedAtMs } }

    fun loadPendingSignalNotifications(nowMs: Long = System.currentTimeMillis()): List<SmcSignalSnapshot> =
        loadHistory().filter {
            it.isApprovedSignal &&
                it.eventKey.isNotBlank() &&
                it.expiresAtMs >= nowMs &&
                !hasSentSignalNotification(it.eventKey)
        }

    fun saveSnapshot(snapshot: SmcSignalSnapshot) {
        val trimmed = synchronized(cacheLock) {
            val current = loadHistory().filterNot { it.id == snapshot.id }.toMutableList()
            current.add(0, snapshot)
            current.take(MAX_HISTORY).also { historyCache[scopeKey] = it }
        }
        prefs.edit().putString(KEY_HISTORY, JSONArray(trimmed.map(::encodeSnapshot)).toString()).apply()
    }

    fun updateLifecycle(
        snapshotId: String,
        newStatus: SignalLifecycleStatus,
        outcomePrice: Double,
        outcomeAtMs: Long
    ) {
        val updated = synchronized(cacheLock) {
            loadHistory().map { s ->
                if (s.id == snapshotId) {
                    s.copy(
                        lifecycleStatus = newStatus,
                        lastOutcomePrice = outcomePrice,
                        lastOutcomeAtMs = outcomeAtMs
                    )
                } else s
            }.also { historyCache[scopeKey] = it }
        }
        prefs.edit().putString(KEY_HISTORY, JSONArray(updated.map(::encodeSnapshot)).toString()).apply()
    }

    fun getLastCandleFingerprint(symbol: String): String? =
        prefs.getString("fp_${symbol.uppercase()}", null)

    fun setLastCandleFingerprint(symbol: String, fingerprint: String) {
        prefs.edit().putString("fp_${symbol.uppercase()}", fingerprint).apply()
    }

    fun getRecentApprovedEventKeys(): Set<String> =
        prefs.getStringSet(KEY_APPROVED_EVENTS, emptySet())?.toSet().orEmpty()

    fun addApprovedEventKey(eventKey: String): Boolean {
        if (eventKey.isBlank()) return false
        val set = getRecentApprovedEventKeys().toMutableSet()
        val added = set.add(eventKey)
        val capped = if (set.size > 200) set.toList().takeLast(200).toSet() else set
        prefs.edit().putStringSet(KEY_APPROVED_EVENTS, capped).commit()
        return added
    }

    fun hasSentSignalNotification(eventKey: String): Boolean {
        if (eventKey.isBlank()) return false
        return prefs.getStringSet(KEY_SENT_SIGNAL_NOTIFS, emptySet())?.contains(eventKey) == true
    }

    fun markSignalNotificationSent(eventKey: String): Boolean {
        if (eventKey.isBlank()) return false
        val current = prefs.getStringSet(KEY_SENT_SIGNAL_NOTIFS, emptySet())?.toMutableSet() ?: mutableSetOf()
        val added = current.add(eventKey)
        if (!added) return false
        val capped = if (current.size > 200) current.toList().takeLast(200).toSet() else current
        prefs.edit().putStringSet(KEY_SENT_SIGNAL_NOTIFS, capped).commit()
        return true
    }

    fun hasSentLifecycleNotification(snapshotId: String, status: SignalLifecycleStatus): Boolean {
        val key = "${snapshotId}_${status.name}"
        return prefs.getStringSet(KEY_SENT_LIFECYCLE_NOTIFS, emptySet())?.contains(key) == true
    }

    fun markLifecycleNotificationSent(snapshotId: String, status: SignalLifecycleStatus): Boolean {
        val key = "${snapshotId}_${status.name}"
        val current = prefs.getStringSet(KEY_SENT_LIFECYCLE_NOTIFS, emptySet())?.toMutableSet() ?: mutableSetOf()
        val added = current.add(key)
        if (!added) return false
        val capped = if (current.size > 300) current.toList().takeLast(300).toSet() else current
        prefs.edit().putStringSet(KEY_SENT_LIFECYCLE_NOTIFS, capped).commit()
        return true
    }

    /**
     * Persists the honest outcome of an Android notification dispatch attempt.
     * Failed deliveries are NOT added to the sent set so they can be diagnosed or retried.
     */
    fun recordNotificationOutcome(eventKey: String, delivered: Boolean, reason: String? = null) {
        if (eventKey.isBlank()) return
        val status = if (delivered) "DELIVERED" else "FAILED:${reason?.take(80) ?: "unknown"}"
        val raw = prefs.getString(KEY_NOTIF_DELIVERY_LOG, null)
        val obj = runCatching { if (!raw.isNullOrBlank()) JSONObject(raw) else JSONObject() }.getOrElse { JSONObject() }
        obj.put(eventKey, status)
        // Keep bounded to last 150 entries
        while (obj.length() > 150) {
            val firstKey = obj.keys().asSequence().firstOrNull() ?: break
            obj.remove(firstKey)
        }
        prefs.edit().putString(KEY_NOTIF_DELIVERY_LOG, obj.toString()).commit()
    }

    fun getNotificationDeliveryStatus(eventKey: String): String? {
        if (eventKey.isBlank()) return null
        val raw = prefs.getString(KEY_NOTIF_DELIVERY_LOG, null) ?: return null
        return runCatching {
            val obj = JSONObject(raw)
            if (obj.has(eventKey)) obj.optString(eventKey).takeIf { it.isNotBlank() } else null
        }.getOrNull()
    }

    private fun encodeSnapshot(s: SmcSignalSnapshot): JSONObject = JSONObject().apply {
        put("id", s.id)
        put("eventKey", s.eventKey)
        put("symbol", s.symbol)
        put("generatedAtMs", s.generatedAtMs)
        put("expiresAtMs", s.expiresAtMs)
        put("candleFingerprint", s.candleFingerprint)
        put("dtf", encodeTfSummary(s.dtf))
        put("etf", encodeTfSummary(s.etf))
        put("cetf", encodeTfSummary(s.cetf))
        put("decision", s.decision.name)
        put("summaryExplanation", s.summaryExplanation)
        s.htfPdArrayInteraction?.let { put("htfPdArrayInteraction", encodeInteraction(it)) }
        s.etfDealingRange?.let { pd ->
            put("etfDealingRange", JSONObject().apply {
                put("swingHigh", pd.swingHigh)
                put("swingLow", pd.swingLow)
                put("highTimeMs", pd.highTimeMs)
                put("lowTimeMs", pd.lowTimeMs)
                put("currentPrice", pd.currentPrice)
                put("tier", pd.tier.name)
                put("swingHighIndex", pd.swingHighIndex)
                put("swingLowIndex", pd.swingLowIndex)
                put("highConfirmed", pd.highConfirmed)
                put("lowConfirmed", pd.lowConfirmed)
                put("timeframe", pd.timeframe)
                put("biasContext", pd.biasContext.name)
                put("invalidated", pd.invalidated)
            })
        }
        s.confirmationEventType?.let { put("confirmationEventType", it.name) }
        s.confirmationEventTimestampMs?.let { put("confirmationEventTimestampMs", it) }
        put("supportingEvidence", JSONArray(s.supportingEvidence))
        put("conflictingEvidence", JSONArray(s.conflictingEvidence))
        put("missingConfirmations", JSONArray(s.missingConfirmations))
        put("rejectionReasons", JSONArray(s.rejectionReasons))
        put("invalidatingConditions", JSONArray(s.invalidatingConditions))
        s.signalPlan?.let { put("signalPlan", encodePlan(it)) }
        put("safetyValidation", encodeSafety(s.safetyValidation))
        put("lifecycleStatus", s.lifecycleStatus.name)
        s.lastOutcomePrice?.let { put("lastOutcomePrice", it) }
        s.lastOutcomeAtMs?.let { put("lastOutcomeAtMs", it) }
        s.etfVerification?.let { v ->
            put("etfVerification", JSONObject().apply {
                put("symbol", v.symbol)
                put("expectedEtfTimeframe", v.expectedEtfTimeframe)
                put("actualRangeTimeframe", v.actualRangeTimeframe)
                put("expectedBias", v.expectedBias.name)
                put("status", v.status.name)
                v.calculatedRangeHigh?.let { put("calculatedRangeHigh", it) }
                v.calculatedRangeLow?.let { put("calculatedRangeLow", it) }
                v.calculatedEq50?.let { put("calculatedEq50", it) }
                put("failureReasons", JSONArray(v.failureReasons))
            })
        }
        s.diagnosticReport?.let { put("diagnosticAuditSummary", it.auditSummary) }
    }

    private fun decodeSnapshot(o: JSONObject): SmcSignalSnapshot = SmcSignalSnapshot(
        id = o.optString("id"),
        eventKey = o.optString("eventKey"),
        symbol = o.optString("symbol"),
        generatedAtMs = o.optLong("generatedAtMs"),
        expiresAtMs = o.optLong("expiresAtMs"),
        candleFingerprint = o.optString("candleFingerprint"),
        dtf = decodeTfSummary(o.getJSONObject("dtf")),
        etf = decodeTfSummary(o.getJSONObject("etf")),
        cetf = decodeTfSummary(o.getJSONObject("cetf")),
        decision = SignalDecision.fromRaw(o.optString("decision", "NO_TRADE")),
        summaryExplanation = o.optString("summaryExplanation"),
        htfPdArrayInteraction = o.optJSONObject("htfPdArrayInteraction")?.let(::decodeInteraction),
        etfDealingRange = o.optJSONObject("etfDealingRange")?.let { pd ->
            val sh = pd.optDouble("swingHigh")
            val sl = pd.optDouble("swingLow")
            if (sh.isFinite() && sl.isFinite() && sh > sl) {
                com.example.data.model.PremiumDiscountRange(
                    swingHigh = sh,
                    swingLow = sl,
                    highTimeMs = pd.optLong("highTimeMs"),
                    lowTimeMs = pd.optLong("lowTimeMs"),
                    currentPrice = pd.optDouble("currentPrice", (sh + sl) / 2.0),
                    tier = runCatching {
                        com.example.data.model.StructureTier.valueOf(pd.optString("tier", "EXTERNAL"))
                    }.getOrDefault(com.example.data.model.StructureTier.EXTERNAL),
                    swingHighIndex = pd.optInt("swingHighIndex", -1),
                    swingLowIndex = pd.optInt("swingLowIndex", -1),
                    highConfirmed = pd.optBoolean("highConfirmed", true),
                    lowConfirmed = pd.optBoolean("lowConfirmed", true),
                    timeframe = pd.optString("timeframe", ""),
                    biasContext = runCatching {
                        MarketBias.valueOf(pd.optString("biasContext", MarketBias.UNCLEAR.name))
                    }.getOrDefault(MarketBias.UNCLEAR),
                    invalidated = pd.optBoolean("invalidated", false)
                )
            } else null
        },
        confirmationEventType = o.optString("confirmationEventType").takeIf { it.isNotBlank() }
            ?.let { runCatching { StructureEventType.valueOf(it) }.getOrNull() },
        confirmationEventTimestampMs = if (o.has("confirmationEventTimestampMs") && !o.isNull("confirmationEventTimestampMs")) {
            o.optLong("confirmationEventTimestampMs")
        } else null,
        supportingEvidence = jsonStringList(o.optJSONArray("supportingEvidence")),
        conflictingEvidence = jsonStringList(o.optJSONArray("conflictingEvidence")),
        missingConfirmations = jsonStringList(o.optJSONArray("missingConfirmations")),
        rejectionReasons = jsonStringList(o.optJSONArray("rejectionReasons")),
        invalidatingConditions = jsonStringList(o.optJSONArray("invalidatingConditions")),
        signalPlan = o.optJSONObject("signalPlan")?.let(::decodePlan),
        safetyValidation = decodeSafety(o.optJSONObject("safetyValidation")),
        lifecycleStatus = runCatching {
            SignalLifecycleStatus.valueOf(o.optString("lifecycleStatus", SignalLifecycleStatus.WAITING_FOR_ENTRY.name))
        }.getOrDefault(SignalLifecycleStatus.WAITING_FOR_ENTRY),
        lastOutcomePrice = if (o.has("lastOutcomePrice") && !o.isNull("lastOutcomePrice")) o.optDouble("lastOutcomePrice") else null,
        lastOutcomeAtMs = if (o.has("lastOutcomeAtMs") && !o.isNull("lastOutcomeAtMs")) o.optLong("lastOutcomeAtMs") else null,
        etfVerification = o.optJSONObject("etfVerification")?.let { v ->
            val st = runCatching {
                com.example.data.model.VerificationStatus.valueOf(v.optString("status", com.example.data.model.VerificationStatus.MISSING.name))
            }.getOrDefault(com.example.data.model.VerificationStatus.MISSING)
            com.example.data.model.EtfRangeVerificationReport(
                symbol = v.optString("symbol"),
                expectedEtfTimeframe = v.optString("expectedEtfTimeframe"),
                actualRangeTimeframe = v.optString("actualRangeTimeframe"),
                expectedBias = runCatching { MarketBias.valueOf(v.optString("expectedBias", MarketBias.UNCLEAR.name)) }.getOrDefault(MarketBias.UNCLEAR),
                status = st,
                calculatedRangeHigh = if (v.has("calculatedRangeHigh") && !v.isNull("calculatedRangeHigh")) v.optDouble("calculatedRangeHigh") else null,
                calculatedRangeLow = if (v.has("calculatedRangeLow") && !v.isNull("calculatedRangeLow")) v.optDouble("calculatedRangeLow") else null,
                calculatedEq50 = if (v.has("calculatedEq50") && !v.isNull("calculatedEq50")) v.optDouble("calculatedEq50") else null,
                failureReasons = jsonStringList(v.optJSONArray("failureReasons"))
            )
        }
    )

    private fun encodeTfSummary(t: SignalTimeframeSummary): JSONObject = JSONObject().apply {
        put("role", t.role.name)
        put("timeframe", t.timeframe)
        put("bias", t.bias.name)
        put("swingSequence", t.swingSequence)
        put("summary", t.summary)
        t.latestEventType?.let { put("latestEventType", it.name) }
        t.latestEventDirection?.let { put("latestEventDirection", it.name) }
        t.latestEventTimestampMs?.let { put("latestEventTimestampMs", it) }
        put("keyEvidence", JSONArray(t.keyEvidence))
    }

    private fun decodeTfSummary(o: JSONObject): SignalTimeframeSummary = SignalTimeframeSummary(
        role = TimeframeRole.fromCode(o.optString("role", "ETF")),
        timeframe = o.optString("timeframe", "H1"),
        bias = runCatching { MarketBias.valueOf(o.optString("bias", "UNCLEAR")) }.getOrDefault(MarketBias.UNCLEAR),
        swingSequence = o.optString("swingSequence"),
        summary = o.optString("summary"),
        latestEventType = o.optString("latestEventType").takeIf { it.isNotBlank() }
            ?.let { runCatching { StructureEventType.valueOf(it) }.getOrNull() },
        latestEventDirection = o.optString("latestEventDirection").takeIf { it.isNotBlank() }
            ?.let { runCatching { MarketBias.valueOf(it) }.getOrNull() },
        latestEventTimestampMs = if (o.has("latestEventTimestampMs") && !o.isNull("latestEventTimestampMs")) o.optLong("latestEventTimestampMs") else null,
        keyEvidence = jsonStringList(o.optJSONArray("keyEvidence"))
    )

    private fun encodeInteraction(i: PdArrayInteraction): JSONObject = JSONObject().apply {
        put("pdArray", JSONObject().apply {
            put("id", i.pdArray.id)
            put("type", i.pdArray.type.name)
            put("sourceRole", i.pdArray.sourceRole.name)
            put("timeframe", i.pdArray.timeframe)
            put("direction", i.pdArray.direction.name)
            put("lower", i.pdArray.lower)
            put("upper", i.pdArray.upper)
            put("timestampMs", i.pdArray.timestampMs)
            put("mitigation", i.pdArray.mitigation.name)
            i.pdArray.zoneClassification?.let { put("zoneClassification", it.name) }
            i.pdArray.etfEquilibrium?.let { put("etfEquilibrium", it) }
            i.pdArray.etfSwingHigh?.let { put("etfSwingHigh", it) }
            i.pdArray.etfSwingLow?.let { put("etfSwingLow", it) }
        })
        put("candleIndex", i.candleIndex)
        put("candleTimestampMs", i.candleTimestampMs)
        put("candleLow", i.candleLow)
        put("candleHigh", i.candleHigh)
        put("candleClose", i.candleClose)
    }

    private fun decodeInteraction(o: JSONObject): PdArrayInteraction? {
        val p = o.optJSONObject("pdArray") ?: return null
        val ref = HtfPdArrayRef(
            id = p.optString("id"),
            type = runCatching { PdArrayType.valueOf(p.optString("type")) }.getOrDefault(PdArrayType.ORDER_BLOCK),
            sourceRole = TimeframeRole.fromCode(p.optString("sourceRole", "ETF")),
            timeframe = p.optString("timeframe"),
            direction = runCatching { MarketBias.valueOf(p.optString("direction")) }.getOrDefault(MarketBias.UNCLEAR),
            lower = p.optDouble("lower"),
            upper = p.optDouble("upper"),
            timestampMs = p.optLong("timestampMs"),
            mitigation = runCatching { MitigationStatus.valueOf(p.optString("mitigation")) }.getOrDefault(MitigationStatus.UNMITIGATED),
            zoneClassification = p.optString("zoneClassification").takeIf { it.isNotBlank() }?.let {
                runCatching { com.example.data.model.PdArrayZoneClass.valueOf(it) }.getOrNull()
            },
            etfEquilibrium = if (p.has("etfEquilibrium") && !p.isNull("etfEquilibrium")) p.optDouble("etfEquilibrium") else null,
            etfSwingHigh = if (p.has("etfSwingHigh") && !p.isNull("etfSwingHigh")) p.optDouble("etfSwingHigh") else null,
            etfSwingLow = if (p.has("etfSwingLow") && !p.isNull("etfSwingLow")) p.optDouble("etfSwingLow") else null
        )
        return PdArrayInteraction(
            pdArray = ref,
            candleIndex = o.optInt("candleIndex"),
            candleTimestampMs = o.optLong("candleTimestampMs"),
            candleLow = o.optDouble("candleLow"),
            candleHigh = o.optDouble("candleHigh"),
            candleClose = o.optDouble("candleClose")
        )
    }

    private fun encodePlan(p: SmcSignalPlan): JSONObject = JSONObject().apply {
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
        put("explanation", p.explanation)
        put("atrBuffer", p.atrBuffer)
        p.spreadWarning?.let { put("spreadWarning", it) }
    }

    private fun decodePlan(o: JSONObject): SmcSignalPlan = SmcSignalPlan(
        symbol = o.optString("symbol"),
        direction = SignalDecision.fromRaw(o.optString("direction", "NO_TRADE")),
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
        explanation = o.optString("explanation"),
        atrBuffer = o.optDouble("atrBuffer", 0.0),
        spreadWarning = o.optString("spreadWarning").takeIf { it.isNotBlank() }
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

    private fun jsonStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
    }

    companion object {
        private const val KEY_HISTORY = "smc_signal_history_v2"
        private const val KEY_APPROVED_EVENTS = "smc_approved_events_v2"
        private const val KEY_SENT_SIGNAL_NOTIFS = "smc_sent_sig_notifs_v2"
        private const val KEY_SENT_LIFECYCLE_NOTIFS = "smc_sent_life_notifs_v2"
        private const val KEY_NOTIF_DELIVERY_LOG = "smc_notif_delivery_log_v2"
        private const val MAX_HISTORY = 60
        private val cacheLock = Any()
        private val historyCache = java.util.concurrent.ConcurrentHashMap<String, List<SmcSignalSnapshot>>()

        internal fun clearCacheForScope(scope: String) {
            historyCache.remove(scope.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "guest" })
        }
    }
}
