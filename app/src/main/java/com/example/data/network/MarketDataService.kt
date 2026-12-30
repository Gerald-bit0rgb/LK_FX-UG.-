package com.example.data.network

import android.util.Log
import com.example.BuildConfig
import com.example.data.model.AssetClass
import com.example.data.model.Candle
import com.example.data.model.FeedStatus
import com.example.data.model.Instrument
import com.example.data.model.MarketQuote
import com.example.data.model.ProviderType
import com.example.data.model.SupportedInstruments
import com.example.data.model.Timeframe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

private const val TAG = "MarketDataService"

data class NewsArticle(
    val id: String,
    val title: String,
    val summary: String,
    val source: String,
    val publishedText: String,
    val link: String,
    val category: String
)

data class EconomicEvent(
    val id: String,
    val title: String,
    val country: String,
    val impact: String,
    val timestampMs: Long,
    val forecast: String,
    val previous: String
)

/**
 * Legitimate public market data service:
 * - Binance Public REST & WebSocket for real-time Crypto Spot + PAXGUSDT tokenized gold.
 * - Frankfurter ECB Public API for daily reference FX rates (honestly labeled Daily Ref).
 * - Public ECB/FX macro RSS feed for verified financial news headlines (honest error on failure).
 * - Never fabricates prices or simulates live ticks.
 */
class MarketDataService(context: android.content.Context? = null) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val derivClient = DerivMarketClient(client)
    val oandaCredentialStore = context?.let { com.example.data.marketdata.OandaCredentialStore(it.applicationContext) }
    val oandaDirectClient = com.example.data.marketdata.OandaDirectClient(client, oandaCredentialStore)
    val oandaProxyClient = com.example.data.marketdata.OandaProxyClient(client)
    val providerRouter = com.example.data.marketdata.ProviderRouter(oandaProxyClient, derivClient, oandaDirectClient)
    val clientWsManager = com.example.data.marketdata.ClientWsManager(client, oandaProxyClient)

    private val binanceRestHosts = listOf(
        "https://data-api.binance.vision",
        "https://api.binance.com"
    )
    private val binanceWsHosts = listOf(
        "wss://data-stream.binance.vision/ws",
        "wss://stream.binance.com:9443/ws"
    )
    private val frankfurterUrls = listOf(
        "https://api.frankfurter.dev/v1",
        "https://api.frankfurter.app"
    )

    private val candleCache = ConcurrentHashMap<String, Pair<Long, List<Candle>>>()
    private val cacheTtlMs = 20_000L
    private val twelveDataCandleTtlMs = 120_000L
    private val twelveDataQuoteTtlMs = 90_000L
    @Volatile private var lastTwelveDataQuoteFetchMs: Long = 0L
    private val twelveDataQuoteCache = ConcurrentHashMap<String, MarketQuote>()
    @Volatile private var calendarCache: Pair<Long, List<EconomicEvent>>? = null
    private val calendarTtlMs = 15 * 60_000L

    private fun resolveTwelveDataKey(): String? {
        val raw = BuildConfig.TWELVE_DATA_API_KEY.trim()
        if (raw.isEmpty() || raw == "MY_TWELVE_DATA_API_KEY") return null
        return raw
    }

    private fun parseTwelveDataQuote(inst: Instrument, obj: JSONObject, now: Long): MarketQuote {
        if (obj.optString("status") == "error" || (obj.has("code") && obj.optInt("code") >= 400)) {
            val msg = obj.optString("message", "Twelve Data error ${obj.optInt("code")}")
            return MarketQuote(
                symbol = inst.symbol,
                providerName = ProviderType.TWELVE_DATA.displayName,
                feedStatus = FeedStatus.ERROR,
                statusDetail = msg.take(120)
            )
        }
        val close = obj.optString("close").toDoubleOrNull()
            ?: obj.optString("price").toDoubleOrNull()
        val pct = obj.optString("percent_change").toDoubleOrNull()
        val high = obj.optString("high").toDoubleOrNull()
        val low = obj.optString("low").toDoubleOrNull()
        val vol = obj.optString("volume").toDoubleOrNull()
        val datetime = obj.optString("datetime", "")
        val marketOpen = obj.optBoolean("is_market_open", true)
        val note = buildString {
            append(if (inst.assetClass == com.example.data.model.AssetClass.INDICES || inst.providerSymbol == "SLV") "${inst.providerSymbol} ETF proxy" else inst.providerSymbol)
            if (!marketOpen) append(" · Market closed")
            if (datetime.isNotBlank()) append(" · $datetime")
        }
        return MarketQuote(
            symbol = inst.symbol,
            price = close,
            changePercent24h = pct,
            high24h = high,
            low24h = low,
            volume24h = vol,
            providerName = ProviderType.TWELVE_DATA.displayName,
            feedStatus = if (close != null) (if (marketOpen) FeedStatus.LIVE else FeedStatus.DELAYED) else FeedStatus.ERROR,
            updatedAtMs = now,
            statusDetail = note
        )
    }

    private fun parseBinanceTickers(body: String, now: Long): Map<String, MarketQuote> {
        val parsed = mutableMapOf<String, MarketQuote>()
        val arr = JSONArray(body)
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val sym = obj.getString("symbol")
            val b = obj.optString("bidPrice").toDoubleOrNull()
            val a = obj.optString("askPrice").toDoubleOrNull()
            parsed[sym] = MarketQuote(
                symbol = sym,
                price = obj.optString("lastPrice").toDoubleOrNull(),
                bid = b,
                ask = a,
                spread = if (b != null && a != null && a >= b) a - b else null,
                changePercent24h = obj.optString("priceChangePercent").toDoubleOrNull(),
                high24h = obj.optString("highPrice").toDoubleOrNull(),
                low24h = obj.optString("lowPrice").toDoubleOrNull(),
                volume24h = obj.optString("quoteVolume").toDoubleOrNull(),
                providerName = ProviderType.BINANCE_PUBLIC.displayName,
                feedStatus = FeedStatus.LIVE,
                updatedAtMs = now,
                providerId = com.example.data.marketdata.ProviderId.BINANCE,
                providerSymbol = sym,
                connectionStatus = com.example.data.marketdata.ConnectionStatus.LIVE,
                freshness = com.example.data.marketdata.DataFreshness.REALTIME
            )
        }
        return parsed
    }

    suspend fun fetchAllQuotes(): Map<String, MarketQuote> =
        fetchQuotesForSymbols(SupportedInstruments.list.map { it.symbol })

    /** Fetch only the requested instruments so background monitoring does not poll the full catalogue. */
    suspend fun fetchQuotesForSymbols(symbols: Collection<String>): Map<String, MarketQuote> = withContext(Dispatchers.IO) {
        val requestedSymbols = symbols.asSequence().map { it.trim().uppercase() }.filter { it.isNotBlank() }.toSet()
        if (requestedSymbols.isEmpty()) return@withContext emptyMap()
        val targetInstruments = SupportedInstruments.list.filter { it.symbol in requestedSymbols }
        if (targetInstruments.isEmpty()) return@withContext emptyMap()
        val result = mutableMapOf<String, MarketQuote>()
        val now = System.currentTimeMillis()

        // 1. Binance Public 24hr tickers (crypto + PAXGUSDT) with official market-data mirror fallback
        val cryptoSymbols = targetInstruments.filter { it.provider == ProviderType.BINANCE_PUBLIC }
        if (cryptoSymbols.isNotEmpty()) {
        val symbolsJson = cryptoSymbols.joinToString(",", "[", "]") { "\"${it.providerSymbol}\"" }
        val encoded = java.net.URLEncoder.encode(symbolsJson, "UTF-8")
        var binanceError: String? = null
        var binanceOk = false

        for (host in binanceRestHosts) {
            try {
                val req = Request.Builder()
                    .url("$host/api/v3/ticker/24hr?symbols=$encoded")
                    .header("Accept", "application/json")
                    .header("User-Agent", "LK_FX-Android/1.0")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string().orEmpty()
                        val parsed = parseBinanceTickers(body, now)
                        val requestedParsed = parsed.filterKeys { it in requestedSymbols }
                        if (requestedParsed.isNotEmpty()) {
                            result.putAll(requestedParsed)
                            binanceOk = true
                        } else {
                            binanceError = "Binance returned empty ticker list"
                        }
                    } else {
                        binanceError = "Binance HTTP ${resp.code} (${host.removePrefix("https://")})"
                        Log.w(TAG, binanceError!!)
                    }
                }
            } catch (e: Exception) {
                binanceError = "Binance network error: ${e.localizedMessage ?: e.javaClass.simpleName}"
                Log.w(TAG, binanceError!!, e)
            }
            if (binanceOk) break
        }

        if (!binanceOk) {
            // Fallback: try lightweight ticker/price endpoint for each symbol if batch 24hr was blocked
            val perSymbolErrors = mutableListOf<String>()
            for (host in binanceRestHosts) {
                var anyLoaded = false
                for (inst in cryptoSymbols) {
                    if (result.containsKey(inst.symbol)) continue
                    try {
                        val req = Request.Builder()
                            .url("$host/api/v3/ticker/price?symbol=${inst.providerSymbol}")
                            .header("Accept", "application/json")
                            .header("User-Agent", "LK_FX-Android/1.0")
                            .build()
                        client.newCall(req).execute().use { resp ->
                            if (resp.isSuccessful) {
                                val obj = JSONObject(resp.body?.string().orEmpty())
                                val px = obj.optString("price").toDoubleOrNull()
                                if (px != null) {
                                    result[inst.symbol] = MarketQuote(
                                        symbol = inst.symbol,
                                        price = px,
                                        providerName = ProviderType.BINANCE_PUBLIC.displayName,
                                        feedStatus = FeedStatus.LIVE,
                                        updatedAtMs = now,
                                        statusDetail = "Spot price via ${host.removePrefix("https://")}",
                                        providerId = com.example.data.marketdata.ProviderId.BINANCE,
                                        providerSymbol = inst.providerSymbol,
                                        connectionStatus = com.example.data.marketdata.ConnectionStatus.LIVE,
                                        freshness = com.example.data.marketdata.DataFreshness.REALTIME
                                    )
                                    anyLoaded = true
                                }
                            } else {
                                perSymbolErrors += "HTTP ${resp.code}"
                            }
                        }
                    } catch (e: Exception) {
                        perSymbolErrors += e.javaClass.simpleName
                    }
                }
                if (anyLoaded) break
            }
            cryptoSymbols.forEach { inst ->
                if (!result.containsKey(inst.symbol)) {
                    result[inst.symbol] = MarketQuote(
                        symbol = inst.symbol,
                        providerName = ProviderType.BINANCE_PUBLIC.displayName,
                        feedStatus = FeedStatus.ERROR,
                        statusDetail = binanceError ?: perSymbolErrors.firstOrNull() ?: "Binance unreachable"
                    )
                }
            }
        }

        }

        // 2. OANDA-primary (via server proxy) + Deriv Public WebSocket (Synthetics primary & verified backup)
        val routedInstruments = targetInstruments.filter {
            it.provider == ProviderType.OANDA_PROXY || it.provider == ProviderType.DERIV_PUBLIC
        }
        val routedQuotes = providerRouter.fetchRoutedQuotes(routedInstruments, now)
        result.putAll(routedQuotes)

        // 2b. Frankfurter ECB Daily FX fallback ONLY when both OANDA and Deriv are unavailable (honestly labeled DELAYED)
        val fxInstruments = targetInstruments.filter { it.assetClass == AssetClass.FOREX }
        val needsFxFallback = fxInstruments.any { inst -> result[inst.symbol]?.price == null }
        if (needsFxFallback) {
            var fxError: String? = null
            var fxOk = false
            for (baseUrl in frankfurterUrls) {
                try {
                    val queryUrl = if (baseUrl.contains("frankfurter.dev")) {
                        "$baseUrl/latest?base=USD&symbols=EUR,GBP,JPY,CHF,AUD,CAD,NZD"
                    } else {
                        "$baseUrl/latest?from=USD&to=EUR,GBP,JPY,CHF,AUD,CAD,NZD"
                    }
                    val req = Request.Builder()
                        .url(queryUrl)
                        .header("Accept", "application/json")
                        .header("User-Agent", "LK_FX-Android/1.0")
                        .build()
                    client.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val obj = JSONObject(resp.body?.string().orEmpty())
                            val rates = obj.getJSONObject("rates")
                            val dateStr = obj.optString("date", "")
                            fun usdTo(ccy: String): Double? =
                                if (ccy == "USD") 1.0 else rates.optDouble(ccy).takeIf { !it.isNaN() && it > 0 }
                            fxInstruments.forEach { inst ->
                                if (result[inst.symbol]?.price == null && inst.symbol.length == 6) {
                                    val base = inst.symbol.substring(0, 3)
                                    val quote = inst.symbol.substring(3, 6)
                                    val rBase = usdTo(base)
                                    val rQuote = usdTo(quote)
                                    if (rBase != null && rQuote != null) {
                                        result[inst.symbol] = MarketQuote(
                                            symbol = inst.symbol,
                                            price = rQuote / rBase,
                                            providerName = ProviderType.FRANKFURTER_ECB.displayName,
                                            feedStatus = FeedStatus.DELAYED,
                                            updatedAtMs = now,
                                            statusDetail = "ECB daily ref $dateStr (OANDA & Deriv unavailable)",
                                            providerId = com.example.data.marketdata.ProviderId.FRANKFURTER_ECB,
                                            providerSymbol = "${base}_${quote}",
                                            isBackupProvider = true,
                                            connectionStatus = com.example.data.marketdata.ConnectionStatus.DELAYED,
                                            freshness = com.example.data.marketdata.DataFreshness.STALE
                                        )
                                    }
                                }
                            }
                            fxOk = true
                        } else {
                            fxError = "Frankfurter HTTP ${resp.code}"
                            Log.w(TAG, fxError!!)
                        }
                    }
                } catch (e: Exception) {
                    fxError = "FX network error: ${e.localizedMessage ?: e.javaClass.simpleName}"
                    Log.w(TAG, fxError!!)
                }
                if (fxOk) break
            }
            if (!fxOk) {
                fxInstruments.forEach { inst ->
                    if (!result.containsKey(inst.symbol)) {
                        result[inst.symbol] = MarketQuote(
                            symbol = inst.symbol,
                            providerName = ProviderType.FRANKFURTER_ECB.displayName,
                            feedStatus = FeedStatus.ERROR,
                            statusDetail = fxError ?: "Deriv & ECB FX feeds unreachable"
                        )
                    }
                }
            }
        }

        // 3. No fake prices: any Twelve Data legacy symbols (if ever added) require backend/key.
        val tdSymbols = targetInstruments.filter { it.provider == ProviderType.TWELVE_DATA }
        tdSymbols.forEach { inst ->
            result[inst.symbol] = MarketQuote(
                symbol = inst.symbol,
                providerName = ProviderType.TWELVE_DATA.displayName,
                feedStatus = FeedStatus.UNAVAILABLE,
                statusDetail = "Legacy provider disabled — route via OANDA/Deriv",
                providerId = com.example.data.marketdata.ProviderId.NONE,
                connectionStatus = com.example.data.marketdata.ConnectionStatus.DISCONNECTED,
                freshness = com.example.data.marketdata.DataFreshness.UNAVAILABLE
            )
        }

        // 4. Populate honest unavailable statuses for markets without free public feeds
        targetInstruments.forEach { inst ->
            if (!result.containsKey(inst.symbol)) {
                result[inst.symbol] = MarketQuote(
                    symbol = inst.symbol,
                    providerName = inst.provider.displayName,
                    feedStatus = if (inst.provider == ProviderType.UNAVAILABLE) FeedStatus.UNAVAILABLE else FeedStatus.ERROR,
                    statusDetail = inst.note ?: "No public data feed connected"
                )
            }
        }

        result
    }

    suspend fun fetchCandles(
        instrument: Instrument,
        timeframe: Timeframe,
        limit: Int = 180,
        forceRefresh: Boolean = false
    ): Result<List<Candle>> = withContext(Dispatchers.IO) {
        val cacheKey = "${instrument.symbol}_${timeframe.code}"
        val cached = candleCache[cacheKey]
        val now = System.currentTimeMillis()
        val ttl = if (instrument.provider == ProviderType.TWELVE_DATA) twelveDataCandleTtlMs else cacheTtlMs
        if (!forceRefresh && cached != null && (now - cached.first) < ttl) {
            return@withContext Result.success(cached.second)
        }

        when (instrument.provider) {
            ProviderType.BINANCE_PUBLIC -> {
                var lastErr: Exception? = null
                for (host in binanceRestHosts) {
                    try {
                        val url = "$host/api/v3/klines?symbol=${instrument.providerSymbol}&interval=${timeframe.binanceInterval}&limit=$limit"
                        val req = Request.Builder()
                            .url(url)
                            .header("Accept", "application/json")
                            .header("User-Agent", "LK_FX-Android/1.0")
                            .build()
                        client.newCall(req).execute().use { resp ->
                            if (!resp.isSuccessful) {
                                lastErr = IllegalStateException("Binance HTTP ${resp.code} (${host.removePrefix("https://")})")
                            } else {
                                val arr = JSONArray(resp.body?.string().orEmpty())
                                val candles = ArrayList<Candle>(arr.length())
                                for (i in 0 until arr.length()) {
                                    val row = arr.getJSONArray(i)
                                    val openTime = row.getLong(0)
                                    val open = row.getString(1).toDouble()
                                    val high = row.getString(2).toDouble()
                                    val low = row.getString(3).toDouble()
                                    val close = row.getString(4).toDouble()
                                    val vol = row.getString(5).toDouble()
                                    val closeTime = row.getLong(6)
                                    if (open > 0 && high >= low && close > 0) {
                                        candles.add(
                                            Candle(
                                                openTimeMs = openTime,
                                                closeTimeMs = closeTime,
                                                open = open,
                                                high = high,
                                                low = low,
                                                close = close,
                                                volume = vol,
                                                closed = closeTime <= now
                                            )
                                        )
                                    }
                                }
                                val clean = candles.distinctBy { it.openTimeMs }.sortedBy { it.openTimeMs }
                                if (clean.isNotEmpty()) {
                                    candleCache[cacheKey] = now to clean
                                    return@withContext Result.success(clean)
                                }
                                lastErr = IllegalStateException("Binance returned no candles for ${instrument.symbol}")
                            }
                        }
                    } catch (e: Exception) {
                        lastErr = e
                    }
                }
                if (cached != null) return@withContext Result.success(cached.second)
                Result.failure(lastErr ?: IllegalStateException("Binance unreachable"))
            }

            ProviderType.FRANKFURTER_ECB -> {
                if (timeframe !in instrument.supportedTimeframes) {
                    return@withContext Result.failure(
                        IllegalStateException("${instrument.symbol} via Frankfurter ECB provides daily reference closes only (D1/W1).")
                    )
                }
                val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
                val startDate = fmt.format(Date(now - 180L * 86_400_000L))
                val base = instrument.symbol.take(3)
                val quote = instrument.symbol.drop(3)
                var lastErr: Exception? = null

                for (baseUrl in frankfurterUrls) {
                    try {
                        val url = if (baseUrl.contains("frankfurter.dev")) {
                            "$baseUrl/$startDate..?base=$base&symbols=$quote"
                        } else {
                            "$baseUrl/$startDate..?from=$base&to=$quote"
                        }
                        val req = Request.Builder()
                            .url(url)
                            .header("Accept", "application/json")
                            .header("User-Agent", "LK_FX-Android/1.0")
                            .build()
                        client.newCall(req).execute().use { resp ->
                            if (!resp.isSuccessful) {
                                lastErr = IllegalStateException("Frankfurter HTTP ${resp.code}")
                            } else {
                                val obj = JSONObject(resp.body?.string().orEmpty())
                                val ratesObj = obj.getJSONObject("rates")
                                val dates = ratesObj.keys().asSequence().toList().sorted()
                                val daily = mutableListOf<Candle>()
                                var prevClose: Double? = null
                                for (dateStr in dates) {
                                    val r = ratesObj.getJSONObject(dateStr).optDouble(quote)
                                    if (r.isNaN() || r <= 0.0) continue
                                    val ts = fmt.parse(dateStr)?.time ?: continue
                                    val o = prevClose ?: r
                                    daily.add(
                                        Candle(
                                            openTimeMs = ts,
                                            closeTimeMs = ts + 86_400_000L - 1,
                                            open = o,
                                            high = maxOf(o, r),
                                            low = minOf(o, r),
                                            close = r,
                                            volume = 0.0,
                                            closed = true
                                        )
                                    )
                                    prevClose = r
                                }
                                val clean = daily.sortedBy { it.openTimeMs }
                                if (clean.isNotEmpty()) {
                                    candleCache[cacheKey] = now to clean
                                    return@withContext Result.success(clean)
                                }
                                lastErr = IllegalStateException("Frankfurter returned no historical data for ${instrument.symbol}")
                            }
                        }
                    } catch (e: Exception) {
                        lastErr = e
                    }
                }
                if (cached != null) return@withContext Result.success(cached.second)
                Result.failure(lastErr ?: IllegalStateException("Frankfurter unreachable"))
            }

            ProviderType.TWELVE_DATA -> {
                val tdKey = resolveTwelveDataKey()
                    ?: return@withContext Result.failure(
                        IllegalStateException("Add TWELVE_DATA_API_KEY in AI Studio Secrets (or GitHub Actions secret) to load ${instrument.symbol} candles.")
                    )
                try {
                    val encodedSym = java.net.URLEncoder.encode(instrument.providerSymbol, "UTF-8")
                    val encodedKey = java.net.URLEncoder.encode(tdKey, "UTF-8")
                    val cappedLimit = limit.coerceIn(10, 180)
                    val url = "https://api.twelvedata.com/time_series?symbol=$encodedSym&interval=${timeframe.twelveDataInterval}&outputsize=$cappedLimit&timezone=UTC&apikey=$encodedKey"
                    val req = Request.Builder()
                        .url(url)
                        .header("Accept", "application/json")
                        .header("User-Agent", "LK_FX-Android/1.0")
                        .build()
                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            return@withContext Result.failure(IllegalStateException("Twelve Data HTTP ${resp.code}"))
                        }
                        val root = JSONObject(resp.body?.string().orEmpty())
                        if (root.optString("status") == "error") {
                            val msg = root.optString("message", "Twelve Data returned an error").take(140)
                            return@withContext Result.failure(IllegalStateException(msg))
                        }
                        val values = root.optJSONArray("values")
                            ?: return@withContext Result.failure(IllegalStateException("No candle data returned for ${instrument.symbol}."))
                        val dtFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
                        val dFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
                        val stepMs = timeframe.minutes.toLong() * 60_000L
                        val parsed = ArrayList<Candle>(values.length())
                        for (i in 0 until values.length()) {
                            val row = values.getJSONObject(i)
                            val dtStr = row.optString("datetime", "")
                            val openMs = (if (dtStr.length > 10) dtFmt.parse(dtStr) else dFmt.parse(dtStr))?.time ?: continue
                            val open = row.optString("open").toDoubleOrNull() ?: continue
                            val high = row.optString("high").toDoubleOrNull() ?: continue
                            val low = row.optString("low").toDoubleOrNull() ?: continue
                            val close = row.optString("close").toDoubleOrNull() ?: continue
                            val vol = row.optString("volume").toDoubleOrNull() ?: 0.0
                            if (open > 0 && high >= low && close > 0) {
                                val closeMs = openMs + stepMs - 1L
                                parsed.add(
                                    Candle(
                                        openTimeMs = openMs,
                                        closeTimeMs = closeMs,
                                        open = open,
                                        high = high,
                                        low = low,
                                        close = close,
                                        volume = vol,
                                        closed = closeMs <= now
                                    )
                                )
                            }
                        }
                        val clean = parsed.distinctBy { it.openTimeMs }.sortedBy { it.openTimeMs }
                        if (clean.isEmpty()) {
                            return@withContext Result.failure(IllegalStateException("No valid candles parsed for ${instrument.symbol}."))
                        }
                        candleCache[cacheKey] = now to clean
                        Result.success(clean)
                    }
                } catch (e: Exception) {
                    if (cached != null) return@withContext Result.success(cached.second)
                    Result.failure(IllegalStateException("Twelve Data request failed: ${e.javaClass.simpleName}"))
                }
            }

            ProviderType.OANDA_PROXY, ProviderType.DERIV_PUBLIC -> {
                val res = providerRouter.fetchRoutedCandles(instrument, timeframe, limit, forceRefresh, now)
                res.map { series ->
                    candleCache[cacheKey] = now to series.candles
                    series.candles
                }
            }

            ProviderType.UNAVAILABLE -> {
                Result.failure(IllegalStateException(instrument.note ?: "No free public intraday provider configured for ${instrument.symbol}."))
            }
        }
    }

    /**
     * Real WebSocket / HTTPS stream for live candle updates (Binance Spot, OANDA Direct stream, & Deriv).
     */
    fun streamLiveCandle(instrument: Instrument, timeframe: Timeframe): Flow<Candle> {
        if (instrument.provider == ProviderType.DERIV_PUBLIC || instrument.provider == ProviderType.OANDA_PROXY) {
            return providerRouter.streamBackupOrPrimaryDerivCandle(instrument, timeframe)
        }
        return callbackFlow {
            if (instrument.provider != ProviderType.BINANCE_PUBLIC) {
                close()
                return@callbackFlow
            }
        val streamName = "${instrument.providerSymbol.lowercase(Locale.US)}@kline_${timeframe.binanceInterval}"
        var activeWs: WebSocket? = null
        var closedByCollector = false

        fun connect(hostIndex: Int) {
            if (closedByCollector || hostIndex >= binanceWsHosts.size) return
            val req = Request.Builder().url("${binanceWsHosts[hostIndex]}/$streamName").build()
            activeWs = client.newWebSocket(req, object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    try {
                        val json = JSONObject(text)
                        val k = json.optJSONObject("k") ?: return
                        val candle = Candle(
                            openTimeMs = k.getLong("t"),
                            closeTimeMs = k.getLong("T"),
                            open = k.getString("o").toDouble(),
                            high = k.getString("h").toDouble(),
                            low = k.getString("l").toDouble(),
                            close = k.getString("c").toDouble(),
                            volume = k.getString("v").toDouble(),
                            closed = k.getBoolean("x")
                        )
                        trySend(candle)
                    } catch (e: Exception) {
                        Log.w(TAG, "Malformed WS kline frame: ${e.message}")
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    Log.w(TAG, "WS stream error for ${instrument.symbol} on ${binanceWsHosts[hostIndex]}: ${t.message}")
                    if (!closedByCollector && hostIndex + 1 < binanceWsHosts.size) {
                        connect(hostIndex + 1)
                    }
                }
            })
        }

        connect(0)
        awaitClose {
            closedByCollector = true
            try {
                activeWs?.close(1000, "Screen closed")
            } catch (_: Exception) {
            }
        }
        }
    }

    /**
     * Fetches real weekly macro economic calendar from ForexFactory's public JSON endpoint
     * with a 15-minute in-memory cache. Never fabricates events when unavailable.
     */
    suspend fun fetchEconomicCalendar(forceRefresh: Boolean = false): Result<List<EconomicEvent>> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val cached = calendarCache
        if (!forceRefresh && cached != null && (now - cached.first) < calendarTtlMs) {
            return@withContext Result.success(cached.second)
        }
        try {
            val req = Request.Builder()
                .url("https://nfs.faireconomy.media/ff_calendar_thisweek.json")
                .header("Accept", "application/json")
                .header("User-Agent", "LK_FX-Android/1.0")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    if (cached != null) return@withContext Result.success(cached.second)
                    return@withContext Result.failure(IllegalStateException("Economic calendar HTTP ${resp.code}"))
                }
                val body = resp.body?.string().orEmpty()
                val arr = JSONArray(body)
                val out = ArrayList<EconomicEvent>(arr.length())
                val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)
                val utcFallbackFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val title = obj.optString("title").trim()
                    val country = obj.optString("country").trim()
                    val dateStr = obj.optString("date").trim()
                    if (title.isEmpty() || dateStr.isEmpty()) continue
                    val ts = runCatching { isoFmt.parse(dateStr)?.time }.getOrNull()
                        ?: runCatching { utcFallbackFmt.parse(dateStr.take(19))?.time }.getOrNull()
                        ?: continue
                    out += EconomicEvent(
                        id = "${country}_${ts}_${title.hashCode()}",
                        title = title,
                        country = country,
                        impact = obj.optString("impact", "Low").trim(),
                        timestampMs = ts,
                        forecast = obj.optString("forecast", "").trim(),
                        previous = obj.optString("previous", "").trim()
                    )
                }
                val sorted = out.sortedBy { it.timestampMs }
                calendarCache = now to sorted
                Result.success(sorted)
            }
        } catch (e: Exception) {
            if (cached != null) return@withContext Result.success(cached.second)
            Result.failure(e)
        }
    }

    private data class MacroFeedSource(val name: String, val category: String, val url: String)

    private val macroFeedSources = listOf(
        MacroFeedSource("Federal Reserve", "Central Bank", "https://www.federalreserve.gov/feeds/press_all.xml"),
        MacroFeedSource("Federal Reserve", "Monetary Policy", "https://www.federalreserve.gov/feeds/press_monetary.xml"),
        MacroFeedSource("Bank of England", "Central Bank", "https://www.bankofengland.co.uk/rss/news"),
        MacroFeedSource("European Central Bank", "Central Bank", "https://www.ecb.europa.eu/rss/press.html")
    )

    @Volatile private var macroNewsCache: Pair<Long, List<NewsArticle>>? = null
    private val macroNewsTtlMs = 15 * 60_000L

    /**
     * Fetches real macro/central-bank headlines from verified public RSS feeds (Federal Reserve, Bank of England, ECB).
     * Handles legacy Android SSL certificate trust paths gracefully and falls back to cached news.
     */
    suspend fun fetchPublicMacroNews(forceRefresh: Boolean = false): Result<List<NewsArticle>> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val cached = macroNewsCache
        if (!forceRefresh && cached != null && (now - cached.first) < macroNewsTtlMs && cached.second.isNotEmpty()) {
            return@withContext Result.success(cached.second)
        }

        val collected = mutableListOf<NewsArticle>()
        val errors = mutableListOf<String>()

        for (source in macroFeedSources) {
            try {
                val req = Request.Builder()
                    .url(source.url)
                    .header("User-Agent", "LK_FX-Android/1.0 (Mobile; Android)")
                    .header("Accept", "application/rss+xml, application/xml, text/xml, */*")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val xml = resp.body?.string().orEmpty()
                        if (xml.isNotBlank()) {
                            val parsed = parseRss(xml, source.name, source.category)
                            if (parsed.isNotEmpty()) {
                                collected.addAll(parsed)
                            }
                        }
                    } else {
                        errors += "${source.name} HTTP ${resp.code}"
                    }
                }
            } catch (e: Exception) {
                val msg = "${source.name}: ${e.javaClass.simpleName} (${e.localizedMessage ?: "SSL/Network error"})"
                Log.w(TAG, "Macro feed fetch failed for ${source.name}: $msg")
                errors += msg
            }
            if (collected.size >= 25) break
        }

        if (collected.isNotEmpty()) {
            val distinct = collected.distinctBy { it.title }.take(35)
            macroNewsCache = now to distinct
            return@withContext Result.success(distinct)
        }

        if (cached != null && cached.second.isNotEmpty()) {
            return@withContext Result.success(cached.second)
        }

        Result.failure(IllegalStateException(errors.firstOrNull() ?: "Unable to reach public central bank macro feeds."))
    }

    private fun parseRss(xml: String, source: String, defaultCategory: String): List<NewsArticle> {
        val articles = mutableListOf<NewsArticle>()
        val factory = XmlPullParserFactory.newInstance()
        val parser = factory.newPullParser()
        parser.setInput(StringReader(xml))
        var insideItem = false
        val titleBuilder = StringBuilder()
        val descBuilder = StringBuilder()
        val linkBuilder = StringBuilder()
        val pubDateBuilder = StringBuilder()
        val catBuilder = StringBuilder()
        var tag = ""
        var event = parser.eventType

        while (event != XmlPullParser.END_DOCUMENT && articles.size < 25) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    tag = parser.name.lowercase(Locale.US)
                    if (tag == "item") {
                        insideItem = true
                        titleBuilder.clear()
                        descBuilder.clear()
                        linkBuilder.clear()
                        pubDateBuilder.clear()
                        catBuilder.clear()
                    }
                }
                XmlPullParser.TEXT, XmlPullParser.CDSECT -> {
                    if (insideItem) {
                        val t = parser.text
                        if (!t.isNullOrEmpty()) {
                            when (tag) {
                                "title" -> titleBuilder.append(t)
                                "description" -> descBuilder.append(t)
                                "link" -> linkBuilder.append(t.trim())
                                "pubdate", "dc:date" -> pubDateBuilder.append(t)
                                "category" -> catBuilder.append(t)
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name.equals("item", ignoreCase = true) && insideItem) {
                        insideItem = false
                        val cleanTitle = titleBuilder.toString().trim()
                        if (cleanTitle.isNotBlank()) {
                            val cleanDesc = descBuilder.toString().replace(Regex("<[^>]*>"), "").trim()
                            val cleanLink = linkBuilder.toString().trim()
                            val cleanPubDate = pubDateBuilder.toString().trim()
                            val cleanCat = catBuilder.toString().trim().ifBlank { defaultCategory }
                            articles += NewsArticle(
                                id = "${source}_${cleanLink.hashCode()}_${cleanTitle.hashCode()}",
                                title = cleanTitle,
                                summary = cleanDesc.take(280),
                                source = source,
                                publishedText = cleanPubDate.ifBlank { "Recent" },
                                link = cleanLink,
                                category = cleanCat
                            )
                        }
                    }
                    tag = ""
                }
            }
            event = parser.next()
        }
        return articles
    }
}
