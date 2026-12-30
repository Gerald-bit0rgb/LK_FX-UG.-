package com.example.data.network

import android.util.Log
import com.example.data.model.AssetClass
import com.example.data.model.Candle
import com.example.data.model.FeedStatus
import com.example.data.model.Instrument
import com.example.data.model.MarketQuote
import com.example.data.model.ProviderType
import com.example.data.model.Timeframe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

private const val TAG = "DerivMarketClient"

/**
 * Unauthenticated public Deriv WebSocket client for:
 * - 24/7 Synthetic Indices (Volatility, 1s Volatility, Boom, Crash, Step)
 * - Intraday Forex majors & crosses (M1–D1 OHLC candles & live updates)
 *
 * Uses Deriv's new public options market-data channel first (no app_id required),
 * with fallback to the standard v3 WebSocket hosts.
 */
class DerivMarketClient(private val client: OkHttpClient) {

    private val wsHosts = listOf(
        "wss://api.derivws.com/trading/v1/options/ws/public",
        "wss://ws.derivws.com/websockets/v3?app_id=1089",
        "wss://ws.binaryws.com/websockets/v3?app_id=1089"
    )

    private val quoteCache = ConcurrentHashMap<String, MarketQuote>()
    @Volatile private var lastQuoteFetchMs: Long = 0L
    private val quoteTtlMs = 30_000L

    private fun JSONObject.safeDouble(key: String): Double? {
        if (!has(key) || isNull(key)) return null
        val s = optString(key)
        return s.toDoubleOrNull() ?: optDouble(key).takeIf { !it.isNaN() && !it.isInfinite() }
    }

    suspend fun fetchQuotes(
        instruments: List<Instrument>,
        forceRefresh: Boolean = false
    ): Map<String, MarketQuote> = withContext(Dispatchers.IO) {
        if (instruments.isEmpty()) return@withContext emptyMap()
        val now = System.currentTimeMillis()
        val freshFromCache = if (!forceRefresh) {
            instruments.mapNotNull { inst ->
                val cached = quoteCache[inst.symbol]
                if (cached != null &&
                    cached.price != null &&
                    cached.feedStatus != FeedStatus.ERROR &&
                    cached.updatedAtMs > 0L &&
                    (now - cached.updatedAtMs) < quoteTtlMs
                ) {
                    inst.symbol to cached
                } else null
            }.toMap()
        } else {
            emptyMap()
        }
        if (freshFromCache.size == instruments.size) {
            return@withContext freshFromCache
        }

        val targetInstruments = instruments.filter { it.symbol !in freshFromCache }
        // Prioritize 24/7 Deriv synthetics before FX pairs so they arrive first
        val ordered = targetInstruments.sortedBy { if (it.assetClass == AssetClass.DERIV) 0 else 1 }
        var lastError = "Deriv WebSocket unreachable"
        val combined = mutableMapOf<String, MarketQuote>()
        var remaining = ordered

        for (host in wsHosts) {
            if (remaining.isEmpty()) break
            val (fetched, hostErr) = fetchQuotesFromHost(host, remaining, now)
            if (hostErr != null) lastError = hostErr
            fetched.forEach { (sym, q) ->
                if (q.price != null && q.feedStatus != FeedStatus.ERROR) {
                    combined[sym] = q
                    quoteCache[sym] = q
                } else if (!combined.containsKey(sym)) {
                    combined[sym] = q
                }
            }
            val missing = remaining.filter { inst ->
                val q = combined[inst.symbol]
                q?.price == null || q.feedStatus == FeedStatus.ERROR
            }
            if (missing.isEmpty()) break
            remaining = missing
        }

        // Extra single-symbol tick fallback for any symbol (e.g., 1HZ100V / V100_1S) that skipped candle history
        if (remaining.isNotEmpty()) {
            for (host in wsHosts) {
                if (remaining.isEmpty()) break
                val tickRes = fetchTickFallbackFromHost(host, remaining, now)
                tickRes.forEach { (sym, q) ->
                    if (q.price != null) {
                        combined[sym] = q
                        quoteCache[sym] = q
                    }
                }
                remaining = remaining.filter { inst -> combined[inst.symbol]?.price == null }
            }
        }

        if (combined.values.any { it.price != null && it.feedStatus != FeedStatus.ERROR }) {
            lastQuoteFetchMs = now
        }

        instruments.associate { inst ->
            val cachedFresh = freshFromCache[inst.symbol]
            val current = combined[inst.symbol]
            inst.symbol to when {
                cachedFresh != null -> cachedFresh
                current?.price != null && current.feedStatus != FeedStatus.ERROR -> current
                quoteCache[inst.symbol] != null -> quoteCache[inst.symbol]!!.copy(
                    feedStatus = FeedStatus.DELAYED,
                    statusDetail = "Cached quote (latest Deriv refresh missed ${inst.providerSymbol})"
                )
                current != null -> current
                else -> MarketQuote(
                    symbol = inst.symbol,
                    providerName = ProviderType.DERIV_PUBLIC.displayName,
                    feedStatus = FeedStatus.ERROR,
                    statusDetail = lastError
                )
            }
        }
    }

    private suspend fun fetchTickFallbackFromHost(
        hostUrl: String,
        instruments: List<Instrument>,
        now: Long
    ): Map<String, MarketQuote> {
        val idToInst = instruments.mapIndexed { idx, inst -> (idx + 1000) to inst }.toMap()
        val results = ConcurrentHashMap<String, MarketQuote>()
        val completed = AtomicInteger(0)
        val done = CompletableDeferred<Unit>()
        var socket: WebSocket? = null
        try {
            val req = Request.Builder().url(hostUrl).build()
            socket = client.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    idToInst.forEach { (reqId, inst) ->
                        val payload = JSONObject()
                            .put("ticks_history", inst.providerSymbol)
                            .put("style", "ticks")
                            .put("count", 2)
                            .put("end", "latest")
                            .put("adjust_start_time", 1)
                            .put("req_id", reqId)
                        webSocket.send(payload.toString())
                    }
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    try {
                        val root = JSONObject(text)
                        val reqId = root.optInt("req_id", root.optJSONObject("echo_req")?.optInt("req_id", -1) ?: -1)
                        val inst = idToInst[reqId] ?: return
                        if (root.optJSONObject("error") == null) {
                            val prices = root.optJSONObject("history")?.optJSONArray("prices")
                            if (prices != null && prices.length() > 0) {
                                val lastPx = prices.optString(prices.length() - 1).toDoubleOrNull()
                                val prevPx = if (prices.length() >= 2) prices.optString(prices.length() - 2).toDoubleOrNull() else null
                                val pct = if (lastPx != null && prevPx != null && prevPx > 0.0) {
                                    ((lastPx - prevPx) / prevPx) * 100.0
                                } else null
                                if (lastPx != null && lastPx > 0.0) {
                                    results[inst.symbol] = MarketQuote(
                                        symbol = inst.symbol,
                                        price = lastPx,
                                        changePercent24h = pct,
                                        providerName = ProviderType.DERIV_PUBLIC.displayName,
                                        feedStatus = FeedStatus.LIVE,
                                        updatedAtMs = now,
                                        statusDetail = "Deriv tick (${inst.providerSymbol})"
                                    )
                                }
                            }
                        }
                        if (completed.incrementAndGet() >= idToInst.size && !done.isCompleted) {
                            done.complete(Unit)
                        }
                    } catch (_: Exception) {
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (!done.isCompleted) done.complete(Unit)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (!done.isCompleted) done.complete(Unit)
                }
            })
            withTimeoutOrNull(8_000L) { done.await() }
        } catch (_: Exception) {
        } finally {
            socket?.close(1000, "Tick fallback complete")
        }
        return results.toMap()
    }

    private suspend fun fetchQuotesFromHost(
        hostUrl: String,
        instruments: List<Instrument>,
        now: Long
    ): Pair<Map<String, MarketQuote>, String?> {
        val idToInst = instruments.mapIndexed { idx, inst -> (idx + 1) to inst }.toMap()
        val symToInst = instruments.associateBy { it.providerSymbol }
        val results = ConcurrentHashMap<String, MarketQuote>()
        val completed = AtomicInteger(0)
        val done = CompletableDeferred<Unit>()
        val senderScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val hostError = AtomicReference<String?>(null)
        var socket: WebSocket? = null

        try {
            val req = Request.Builder().url(hostUrl).build()

            socket = client.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    // Pace requests gently (3 every 180ms) to avoid shared WebSocket rate-limit drops
                    senderScope.launch {
                        val entries = idToInst.entries.toList()
                        entries.chunked(3).forEachIndexed { batchIdx, chunk ->
                            if (batchIdx > 0) delay(180L)
                            if (done.isCompleted) return@launch
                            chunk.forEach { (reqId, inst) ->
                                val granularity = if (
                                    inst.assetClass == AssetClass.FOREX ||
                                    inst.assetClass == AssetClass.METALS ||
                                    inst.assetClass == AssetClass.INDICES ||
                                    inst.providerSymbol.startsWith("1HZ")
                                ) 60 else 86400
                                val payload = JSONObject()
                                    .put("ticks_history", inst.providerSymbol)
                                    .put("style", "candles")
                                    .put("granularity", granularity)
                                    .put("count", 2)
                                    .put("end", "latest")
                                    .put("adjust_start_time", 1)
                                    .put("req_id", reqId)
                                webSocket.send(payload.toString())
                            }
                        }
                    }
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    try {
                        val root = JSONObject(text)
                        val echo = root.optJSONObject("echo_req")
                        val reqId = root.optInt("req_id", echo?.optInt("req_id", -1) ?: -1)
                        val inst = idToInst[reqId]
                            ?: echo?.optString("ticks_history")?.takeIf { it.isNotBlank() }?.let { symToInst[it] }

                        val err = root.optJSONObject("error")
                        if (err != null) {
                            val errMsg = err.optString("message", "Deriv API error").take(110)
                            if (inst == null) {
                                hostError.set("Deriv: $errMsg")
                                Log.w(TAG, "Deriv global error on $hostUrl: $errMsg")
                                return
                            }
                            if (results.containsKey(inst.symbol)) return
                            results[inst.symbol] = MarketQuote(
                                symbol = inst.symbol,
                                providerName = ProviderType.DERIV_PUBLIC.displayName,
                                feedStatus = FeedStatus.ERROR,
                                statusDetail = errMsg
                            )
                        } else if (inst != null) {
                            if (results.containsKey(inst.symbol)) return
                            val arr = root.optJSONArray("candles")
                            if (arr != null && arr.length() > 0) {
                                val last = arr.getJSONObject(arr.length() - 1)
                                val close = last.safeDouble("close")
                                val high = last.safeDouble("high")
                                val low = last.safeDouble("low")
                                val prevClose = if (arr.length() >= 2) {
                                    arr.getJSONObject(arr.length() - 2).safeDouble("close")
                                } else {
                                    last.safeDouble("open")
                                }
                                val pct = if (close != null && prevClose != null && prevClose > 0.0) {
                                    ((close - prevClose) / prevClose) * 100.0
                                } else null
                                val epochSec = last.optLong("epoch", 0L)
                                val ageMs = if (epochSec > 0L) (now - epochSec * 1000L) else 0L
                                val isLive = inst.assetClass == AssetClass.DERIV || ageMs < 30L * 3_600_000L
                                val note = buildString {
                                    append(if (inst.assetClass == AssetClass.DERIV) "24/7 synthetic (${inst.providerSymbol})" else "Deriv FX (${inst.providerSymbol})")
                                    if (!isLive) append(" · Last close")
                                }
                                results[inst.symbol] = MarketQuote(
                                    symbol = inst.symbol,
                                    price = close,
                                    changePercent24h = pct,
                                    high24h = high,
                                    low24h = low,
                                    providerName = ProviderType.DERIV_PUBLIC.displayName,
                                    feedStatus = if (close != null) (if (isLive) FeedStatus.LIVE else FeedStatus.DELAYED) else FeedStatus.ERROR,
                                    updatedAtMs = now,
                                    statusDetail = note
                                )
                            } else {
                                results[inst.symbol] = MarketQuote(
                                    symbol = inst.symbol,
                                    providerName = ProviderType.DERIV_PUBLIC.displayName,
                                    feedStatus = FeedStatus.ERROR,
                                    statusDetail = "Empty candles from Deriv"
                                )
                            }
                        } else {
                            return
                        }

                        if (completed.incrementAndGet() >= idToInst.size && !done.isCompleted) {
                            done.complete(Unit)
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Malformed Deriv quote message: ${e.message}")
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val codePart = response?.code?.let { " (HTTP $it)" }.orEmpty()
                    val msg = "Deriv WS error$codePart: ${t.message ?: t.javaClass.simpleName}".take(110)
                    hostError.set(msg)
                    Log.w(TAG, "Deriv quote WS error on $hostUrl: $msg")
                    if (!done.isCompleted) done.complete(Unit)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (results.isEmpty() && hostError.get() == null) {
                        hostError.set("Deriv WS closed ($code): ${reason.ifBlank { "no data" }}".take(110))
                    }
                    if (!done.isCompleted) done.complete(Unit)
                }
            })

            val finished = withTimeoutOrNull(15_000L) { done.await() }
            if (finished == null && results.isEmpty() && hostError.get() == null) {
                hostError.set("Deriv WS timed out (${hostUrl.substringAfter("://").substringBefore("/")})")
            }
        } catch (e: Exception) {
            val msg = "Deriv WS exception: ${e.message ?: e.javaClass.simpleName}".take(110)
            hostError.set(msg)
            Log.w(TAG, msg)
        } finally {
            senderScope.cancel()
            socket?.close(1000, "Batch quotes complete")
        }

        return results.toMap() to hostError.get()
    }

    suspend fun fetchCandles(
        instrument: Instrument,
        timeframe: Timeframe,
        limit: Int = 180
    ): Result<List<Candle>> = withContext(Dispatchers.IO) {
        val granularity = timeframe.derivGranularity
            ?: return@withContext Result.failure(
                IllegalStateException("${timeframe.code} is not supported by Deriv API (use M1–D1).")
            )

        var lastError: String? = null
        for (host in wsHosts) {
            val res = fetchCandlesFromHost(host, instrument, granularity, limit)
            if (res.isSuccess) return@withContext res
            lastError = res.exceptionOrNull()?.message
        }
        Result.failure(IllegalStateException(lastError ?: "Deriv candle feed unreachable for ${instrument.symbol}."))
    }

    private suspend fun fetchCandlesFromHost(
        hostUrl: String,
        instrument: Instrument,
        granularitySec: Int,
        limit: Int
    ): Result<List<Candle>> {
        val outcome = CompletableDeferred<Result<List<Candle>>>()
        var socket: WebSocket? = null
        try {
            val req = Request.Builder().url(hostUrl).build()

            socket = client.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val payload = JSONObject()
                        .put("ticks_history", instrument.providerSymbol)
                        .put("style", "candles")
                        .put("granularity", granularitySec)
                        .put("count", limit.coerceIn(10, 500))
                        .put("end", "latest")
                        .put("adjust_start_time", 1)
                    webSocket.send(payload.toString())
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (outcome.isCompleted) return
                    try {
                        val root = JSONObject(text)
                        val err = root.optJSONObject("error")
                        if (err != null) {
                            outcome.complete(Result.failure(IllegalStateException(err.optString("message", "Deriv API error"))))
                            return
                        }
                        if (root.optString("msg_type") != "candles") return
                        val arr = root.optJSONArray("candles")
                        if (arr == null || arr.length() == 0) {
                            outcome.complete(Result.failure(IllegalStateException("No candles returned for ${instrument.symbol}.")))
                            return
                        }
                        val stepMs = granularitySec * 1000L
                        val list = ArrayList<Candle>(arr.length())
                        for (i in 0 until arr.length()) {
                            val obj = arr.getJSONObject(i)
                            val openMs = obj.optLong("epoch", 0L) * 1000L
                            val o = obj.safeDouble("open") ?: continue
                            val h = obj.safeDouble("high") ?: continue
                            val l = obj.safeDouble("low") ?: continue
                            val c = obj.safeDouble("close") ?: continue
                            if (openMs <= 0L) continue
                            list += Candle(
                                openTimeMs = openMs,
                                closeTimeMs = openMs + stepMs,
                                open = o,
                                high = h,
                                low = l,
                                close = c,
                                volume = 0.0,
                                closed = i < arr.length() - 1
                            )
                        }
                        val clean = list.sortedBy { it.openTimeMs }
                        if (clean.isEmpty()) {
                            outcome.complete(Result.failure(IllegalStateException("Empty parsed candles for ${instrument.symbol}.")))
                        } else {
                            outcome.complete(Result.success(clean))
                        }
                    } catch (e: Exception) {
                        outcome.complete(Result.failure(e))
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (!outcome.isCompleted) {
                        val codePart = response?.code?.let { " (HTTP $it)" }.orEmpty()
                        outcome.complete(Result.failure(IllegalStateException("Deriv WS failed$codePart: ${t.message ?: t.javaClass.simpleName}")))
                    }
                }
            })

            return withTimeoutOrNull(12_000L) { outcome.await() }
                ?: Result.failure(IllegalStateException("Deriv request timed out for ${instrument.symbol}."))
        } finally {
            socket?.close(1000, "Candles fetched")
        }
    }

    fun streamLiveCandle(instrument: Instrument, timeframe: Timeframe): Flow<Candle> = callbackFlow {
        val granularitySec = timeframe.derivGranularity
        if (granularitySec == null) {
            close()
            return@callbackFlow
        }
        val stepMs = granularitySec * 1000L
        var activeWs: WebSocket? = null
        var closedByCollector = false

        fun connect(hostIndex: Int) {
            if (closedByCollector || hostIndex >= wsHosts.size) return
            val req = Request.Builder().url(wsHosts[hostIndex]).build()
            activeWs = client.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val payload = JSONObject()
                        .put("ticks_history", instrument.providerSymbol)
                        .put("style", "candles")
                        .put("granularity", granularitySec)
                        .put("count", 1)
                        .put("end", "latest")
                        .put("adjust_start_time", 1)
                        .put("subscribe", 1)
                    webSocket.send(payload.toString())
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    try {
                        val root = JSONObject(text)
                        if (root.optString("msg_type") != "ohlc") return
                        val ohlc = root.optJSONObject("ohlc") ?: return
                        val openSec = ohlc.optLong("open_time", 0L)
                        val epochSec = ohlc.optLong("epoch", openSec)
                        if (openSec <= 0L) return
                        val o = ohlc.safeDouble("open") ?: return
                        val h = ohlc.safeDouble("high") ?: return
                        val l = ohlc.safeDouble("low") ?: return
                        val c = ohlc.safeDouble("close") ?: return
                        val openMs = openSec * 1000L
                        val isClosed = (epochSec - openSec) >= (granularitySec - 1)
                        trySend(
                            Candle(
                                openTimeMs = openMs,
                                closeTimeMs = openMs + stepMs,
                                open = o,
                                high = h,
                                low = l,
                                close = c,
                                volume = 0.0,
                                closed = isClosed
                            )
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "Malformed Deriv OHLC frame: ${e.message}")
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    Log.w(TAG, "Deriv live WS error for ${instrument.symbol} on ${wsHosts[hostIndex]}: ${t.message}")
                    if (!closedByCollector && hostIndex + 1 < wsHosts.size) {
                        connect(hostIndex + 1)
                    }
                }
            })
        }

        connect(0)
        awaitClose {
            closedByCollector = true
            try {
                activeWs?.send("""{"forget_all":"candles"}""")
            } catch (_: Exception) {
            }
            activeWs?.close(1000, "Screen closed")
        }
    }
}
