package com.liqradar.v30

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

data class Candle(
    val openTime: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Double,
    val takerBuyVol: Double
)

data class MultiExchangeMTFSnapshot(
    val symbol: String,
    val binanceFuturesPrice: Double,
    val binanceSpotPrice: Double,
    val consensusPrice: Double,
    val maxDivergencePct: Double,
    val spotFuturesSpreadPct: Double,
    val fundingRate: Double,
    val openInterest: Double,
    val oiChgPct: Double = 0.0,
    val oiDelta5mPct: Double = 0.0,
    val oiDelta15mPct: Double = 0.0,
    val oiDelta1hPct: Double = 0.0,
    val oiDelta4hPct: Double = 0.0,
    val orderbookImbalance: Double,
    val aggLsRatio: Double = 1.0,
    val aggLsDelta: Double = 0.0,
    val klines3m: List<Candle>,
    val klines5m: List<Candle>,
    val klines15m: List<Candle>,
    val klines1h: List<Candle>,
    val klines4h: List<Candle>,
    val klines1d: List<Candle>,
    val exchangesOnline: Int
)

private data class CachedKlines(val data: List<Candle>, val ts: Long)

/**
 * Швидкий паралельний клієнт для 4 надійних бірж:
 * 1. Binance (Futures + Spot)
 * 2. Bybit (Linear Futures)
 * 3. OKX (USDT-SWAP)
 * 4. Bitget (USDT-FUTURES)
 * (Gate.io та KuCoin видалено через таймаути та нестабільність)
 */
object ExchangeClient {

    val WATCHLIST = listOf("BTCUSDT", "ETHUSDT", "SOLUSDT", "HYPEUSDT", "XRPUSDT")
    val TIMEFRAMES = listOf("5m", "15m", "1h", "4h") // 5m, 15m, 1h, 4h для торгівлі; 3m вхід; 1d звірка

    private val klineCache = ConcurrentHashMap<String, CachedKlines>()
    private val prevOiMap = ConcurrentHashMap<String, Pair<Double, Long>>()
    private val oiHistCache = ConcurrentHashMap<String, Pair<Double, Long>>()
    private val candleOpenOiMap = ConcurrentHashMap<String, Pair<Long, Double>>()

    suspend fun fetchMTFSnapshotParallel(symbol: String): MultiExchangeMTFSnapshot? = coroutineScope {
        val now = System.currentTimeMillis()

        val k3mDef = async(Dispatchers.IO) { getKlinesCached(symbol, "3m", 45, 5_000L, now) }
        val k5mDef = async(Dispatchers.IO) { getKlinesCached(symbol, "5m", 80, 6_000L, now) }
        val k15Def = async(Dispatchers.IO) { getKlinesCached(symbol, "15m", 85, 8_000L, now) }
        val k1hDef = async(Dispatchers.IO) { getKlinesCached(symbol, "1h", 95, 12_000L, now) }
        val k4hDef = async(Dispatchers.IO) { getKlinesCached(symbol, "4h", 120, 20_000L, now) }
        val k1dDef = async(Dispatchers.IO) { getKlinesCached(symbol, "1d", 65, 300_000L, now) }

        val binFutDef = async(Dispatchers.IO) { fetchBinanceFuturesPrice(symbol) }
        val binSpotDef = async(Dispatchers.IO) { fetchBinanceSpotPrice(symbol) }
        val bybitDef = async(Dispatchers.IO) { fetchBybitPrice(symbol) }
        val okxDef = async(Dispatchers.IO) { fetchOkxPrice(symbol) }
        val bitgetDef = async(Dispatchers.IO) { fetchBitgetPrice(symbol) }

        val fundDef = async(Dispatchers.IO) { fetchBinanceFunding(symbol) }
        val oiDef = async(Dispatchers.IO) { fetchBinanceOI(symbol) }
        val obDef = async(Dispatchers.IO) { fetchBinanceOrderbookImbalance(symbol) }
        val lsDef = async(Dispatchers.IO) { fetchAggregatedLsRatio(symbol) }
        val oiD5Def = async(Dispatchers.IO) { getOiDeltaCached(symbol, "5m", 10_000L, now) }
        val oiD15Def = async(Dispatchers.IO) { getOiDeltaCached(symbol, "15m", 12_000L, now) }
        val oiD1hDef = async(Dispatchers.IO) { getOiDeltaCached(symbol, "1h", 15_000L, now) }
        val oiD4hDef = async(Dispatchers.IO) { getOiDeltaCached(symbol, "4h", 25_000L, now) }

        val k3m = k3mDef.await()
        val k5m = k5mDef.await()
        val k15 = k15Def.await()
        val k1h = k1hDef.await()
        val k4h = k4hDef.await()
        val k1d = k1dDef.await()
        if (k15.size < 30 || k1h.size < 30 || k4h.size < 30) return@coroutineScope null

        val binanceFut = binFutDef.await() ?: k15.last().close
        val binanceSpot = binSpotDef.await() ?: binanceFut
        val bybit = bybitDef.await()
        val okx = okxDef.await()
        val bitget = bitgetDef.await()

        val validPrices = listOfNotNull(binanceFut, bybit, okx, bitget).filter { it > 0.0 }
        val consensus = if (validPrices.isNotEmpty()) validPrices.average() else binanceFut
        val maxDiv = if (validPrices.size >= 2 && consensus > 0.0) {
            ((validPrices.max() - validPrices.min()) / consensus) * 100.0
        } else 0.0

        val spotSpread = if (binanceSpot > 0.0) ((binanceFut - binanceSpot) / binanceSpot) * 100.0 else 0.0
        val curOi = oiDef.await()
        val prevOiRec = prevOiMap[symbol]
        if (curOi > 0.0 && (prevOiRec == null || now - prevOiRec.second > 25 * 60 * 1000L)) {
            prevOiMap[symbol] = Pair(curOi, now)
        }
        val baseOi = prevOiMap[symbol]?.first ?: curOi
        val oiChgPctVal = if (baseOi > 0.0 && curOi > 0.0) ((curOi - baseOi) / baseOi) * 100.0 else 0.0

        fun liveCandleOiDelta(tfKey: String, barOpenTs: Long, histVal: Double?): Double {
            if (curOi <= 0.0 || barOpenTs <= 0L) return histVal ?: oiChgPctVal
            val mapKey = "$symbol|$tfKey"
            val rec = candleOpenOiMap[mapKey]
            val openOi = if (rec == null || rec.first != barOpenTs) {
                candleOpenOiMap[mapKey] = Pair(barOpenTs, curOi)
                curOi
            } else rec.second
            val liveDelta = if (openOi > 0.0) ((curOi - openOi) / openOi) * 100.0 else 0.0
            return when {
                histVal == null -> liveDelta
                kotlin.math.abs(liveDelta) >= 0.04 -> liveDelta * 0.70 + histVal * 0.30
                else -> histVal
            }
        }

        val liveOi5m = liveCandleOiDelta("5m", k5m.lastOrNull()?.openTime ?: 0L, oiD5Def.await())
        val liveOi15m = liveCandleOiDelta("15m", k15.lastOrNull()?.openTime ?: 0L, oiD15Def.await())
        val liveOi1h = liveCandleOiDelta("1h", k1h.lastOrNull()?.openTime ?: 0L, oiD1hDef.await())
        val liveOi4h = liveCandleOiDelta("4h", k4h.lastOrNull()?.openTime ?: 0L, oiD4hDef.await())

        MultiExchangeMTFSnapshot(
            symbol = symbol,
            binanceFuturesPrice = binanceFut,
            binanceSpotPrice = binanceSpot,
            consensusPrice = consensus,
            maxDivergencePct = maxDiv,
            spotFuturesSpreadPct = spotSpread,
            fundingRate = fundDef.await(),
            openInterest = curOi,
            oiChgPct = oiChgPctVal,
            oiDelta5mPct = liveOi5m,
            oiDelta15mPct = liveOi15m,
            oiDelta1hPct = liveOi1h,
            oiDelta4hPct = liveOi4h,
            orderbookImbalance = obDef.await(),
            aggLsRatio = lsDef.await().first,
            aggLsDelta = lsDef.await().second,
            klines3m = k3m,
            klines5m = k5m,
            klines15m = k15,
            klines1h = k1h,
            klines4h = k4h,
            klines1d = k1d,
            exchangesOnline = validPrices.size
        )
    }

    private fun getKlinesCached(symbol: String, interval: String, limit: Int, ttlMs: Long, now: Long): List<Candle> {
        val key = "$symbol|$interval"
        val cached = klineCache[key]
        if (cached != null && now - cached.ts < ttlMs && cached.data.size >= 30) {
            return cached.data
        }
        val fresh = fetchBinanceKlines(symbol, interval, limit)
        if (fresh.size >= 30) {
            klineCache[key] = CachedKlines(fresh, now)
            return fresh
        }
        val maxKlineStaleMs = maxOf(ttlMs * 6, 300_000L)
        return if (cached != null && now - cached.ts <= maxKlineStaleMs) cached.data else emptyList()
    }

    suspend fun fetchDeepHistoryKlines(
        symbol: String,
        interval: String,
        targetCount: Int,
        onBatchLoaded: (Int) -> Unit = {}
    ): List<Candle> {
        val result = ArrayList<Candle>(targetCount)
        var endTime: Long? = null
        var remaining = targetCount

        while (remaining > 0) {
            val batchSize = minOf(1500, remaining)
            val batch = fetchBinanceKlines(symbol, interval, batchSize, endTime)
            if (batch.isEmpty()) break

            result.addAll(0, batch)
            onBatchLoaded(batch.size)
            remaining -= batch.size
            if (batch.size < batchSize) break

            endTime = batch.first().openTime - 1L
            delay(80L)
        }
        return result
    }

    fun fetchBinanceKlines(
        symbol: String,
        interval: String = "15m",
        limit: Int = 100,
        endTime: Long? = null
    ): List<Candle> {
        val endParam = if (endTime != null) "&endTime=$endTime" else ""
        val url = "https://fapi.binance.com/fapi/v1/klines?symbol=$symbol&interval=$interval&limit=$limit$endParam"
        val txt = httpGet(url) ?: return emptyList()
        return try {
            val arr = JSONArray(txt)
            val list = ArrayList<Candle>(arr.length())
            for (i in 0 until arr.length()) {
                val c = arr.getJSONArray(i)
                list.add(
                    Candle(
                        openTime = c.getLong(0),
                        open = c.getDouble(1),
                        high = c.getDouble(2),
                        low = c.getDouble(3),
                        close = c.getDouble(4),
                        volume = c.getDouble(5),
                        takerBuyVol = c.getDouble(9)
                    )
                )
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun fetchBinanceFuturesPrice(symbol: String): Double? {
        val txt = httpGet("https://fapi.binance.com/fapi/v1/ticker/price?symbol=$symbol") ?: return null
        return try { JSONObject(txt).optDouble("price", 0.0).takeIf { it > 0.0 } } catch (_: Exception) { null }
    }

    private fun fetchBinanceSpotPrice(symbol: String): Double? {
        val txt = httpGet("https://api.binance.com/api/v3/ticker/price?symbol=$symbol") ?: return null
        return try { JSONObject(txt).optDouble("price", 0.0).takeIf { it > 0.0 } } catch (_: Exception) { null }
    }

    private fun fetchBybitPrice(symbol: String): Double? {
        val txt = httpGet("https://api.bybit.com/v5/market/tickers?category=linear&symbol=$symbol") ?: return null
        return try {
            val list = JSONObject(txt).getJSONObject("result").getJSONArray("list")
            if (list.length() > 0) list.getJSONObject(0).optString("lastPrice", "0").toDoubleOrNull() else null
        } catch (_: Exception) { null }
    }

    private fun fetchOkxPrice(symbol: String): Double? {
        val base = symbol.removeSuffix("USDT")
        val txt = httpGet("https://www.okx.com/api/v5/market/ticker?instId=$base-USDT-SWAP") ?: return null
        return try {
            val data = JSONObject(txt).getJSONArray("data")
            if (data.length() > 0) data.getJSONObject(0).optString("last", "0").toDoubleOrNull() else null
        } catch (_: Exception) { null }
    }

    private fun fetchBitgetPrice(symbol: String): Double? {
        val txt = httpGet("https://api.bitget.com/api/v2/mix/market/ticker?productType=USDT-FUTURES&symbol=$symbol") ?: return null
        return try {
            val data = JSONObject(txt).getJSONArray("data")
            if (data.length() > 0) data.getJSONObject(0).optString("lastPr", "0").toDoubleOrNull() else null
        } catch (_: Exception) { null }
    }

    private fun fetchBinanceFunding(symbol: String): Double {
        val txt = httpGet("https://fapi.binance.com/fapi/v1/premiumIndex?symbol=$symbol") ?: return 0.0
        return try { JSONObject(txt).optString("lastFundingRate", "0").toDoubleOrNull() ?: 0.0 } catch (_: Exception) { 0.0 }
    }

    private fun fetchBinanceOI(symbol: String): Double {
        val txt = httpGet("https://fapi.binance.com/fapi/v1/openInterest?symbol=$symbol") ?: return 0.0
        return try { JSONObject(txt).optString("openInterest", "0").toDoubleOrNull() ?: 0.0 } catch (_: Exception) { 0.0 }
    }


    private fun getOiDeltaCached(symbol: String, period: String, ttlMs: Long, now: Long): Double? {
        val key = "$symbol|$period"
        val cached = oiHistCache[key]
        if (cached != null && now - cached.second < ttlMs) return cached.first
        val fresh = fetchBinanceOiDeltaPct(symbol, period)
        if (fresh != null) {
            oiHistCache[key] = Pair(fresh, now)
            return fresh
        }
        val maxOiStaleMs = maxOf(ttlMs * 4, 180_000L)
        return if (cached != null && now - cached.second <= maxOiStaleMs) cached.first else null
    }

    private fun fetchBinanceOiDeltaPct(symbol: String, period: String): Double? {
        val txt = httpGet("https://fapi.binance.com/futures/data/openInterestHist?symbol=$symbol&period=$period&limit=3") ?: return null
        return try {
            val arr = JSONArray(txt)
            if (arr.length() >= 2) {
                val cur = arr.getJSONObject(arr.length() - 1).optString("sumOpenInterest", "0").toDoubleOrNull() ?: 0.0
                val prev = arr.getJSONObject(arr.length() - 2).optString("sumOpenInterest", "0").toDoubleOrNull() ?: 0.0
                if (prev > 0.0 && cur > 0.0) ((cur - prev) / prev) * 100.0 else null
            } else null
        } catch (_: Exception) { null }
    }

    private fun fetchAggregatedLsRatio(symbol: String): Pair<Double, Double> {
        val ratios = mutableListOf<Pair<Double, Double>>()
        // 1. Binance Futures Taker Buy/Sell Ratio (aggressive flow)
        try {
            val txt = httpGet("https://fapi.binance.com/futures/data/takerlongshortRatio?symbol=$symbol&period=5m&limit=3")
            if (!txt.isNullOrBlank()) {
                val arr = JSONArray(txt)
                if (arr.length() >= 2) {
                    val last = arr.getJSONObject(arr.length() - 1).optString("buySellRatio", "1.0").toDoubleOrNull() ?: 1.0
                    val prev = arr.getJSONObject(arr.length() - 2).optString("buySellRatio", "1.0").toDoubleOrNull() ?: 1.0
                    ratios.add(Pair(last, last - prev))
                }
            }
        } catch (_: Exception) {}
        // 2. Binance Futures Top Traders Position L/S Ratio
        try {
            val txt = httpGet("https://fapi.binance.com/futures/data/topLongShortPositionRatio?symbol=$symbol&period=5m&limit=3")
            if (!txt.isNullOrBlank()) {
                val arr = JSONArray(txt)
                if (arr.length() >= 2) {
                    val last = arr.getJSONObject(arr.length() - 1).optString("longShortRatio", "1.0").toDoubleOrNull() ?: 1.0
                    val prev = arr.getJSONObject(arr.length() - 2).optString("longShortRatio", "1.0").toDoubleOrNull() ?: 1.0
                    ratios.add(Pair(last, last - prev))
                }
            }
        } catch (_: Exception) {}
        // 3. Bybit Account Ratio (works for HYPEUSDT too)
        try {
            val txt = httpGet("https://api.bybit.com/v5/market/account-ratio?category=linear&symbol=$symbol&period=5min&limit=3")
            if (!txt.isNullOrBlank()) {
                val list = JSONObject(txt).optJSONObject("result")?.optJSONArray("list")
                if (list != null && list.length() >= 2) {
                    val b0 = list.getJSONObject(0).optString("buyRatio", "0.5").toDoubleOrNull() ?: 0.5
                    val s0 = (list.getJSONObject(0).optString("sellRatio", "0.5").toDoubleOrNull() ?: 0.5).coerceAtLeast(0.01)
                    val b1 = list.getJSONObject(1).optString("buyRatio", "0.5").toDoubleOrNull() ?: 0.5
                    val s1 = (list.getJSONObject(1).optString("sellRatio", "0.5").toDoubleOrNull() ?: 0.5).coerceAtLeast(0.01)
                    val r0 = b0 / s0
                    val r1 = b1 / s1
                    ratios.add(Pair(r0, r0 - r1))
                }
            }
        } catch (_: Exception) {}
        if (ratios.isEmpty()) return Pair(1.0, 0.0)
        val avgRatio = ratios.map { it.first }.average()
        val avgDelta = ratios.map { it.second }.average()
        return Pair(avgRatio, avgDelta)
    }

    private fun fetchBinanceOrderbookImbalance(symbol: String): Double {
        val txt = httpGet("https://fapi.binance.com/fapi/v1/depth?symbol=$symbol&limit=20") ?: return 0.0
        return try {
            val obj = JSONObject(txt)
            val bids = obj.getJSONArray("bids")
            val asks = obj.getJSONArray("asks")
            var bidSum = 0.0
            var askSum = 0.0
            for (i in 0 until bids.length()) bidSum += bids.getJSONArray(i).getDouble(1)
            for (i in 0 until asks.length()) askSum += asks.getJSONArray(i).getDouble(1)
            val total = bidSum + askSum
            if (total > 0.0) ((bidSum - askSum) / total).coerceIn(-1.0, 1.0) else 0.0
        } catch (_: Exception) { 0.0 }
    }

    fun sendTelegram(token: String, chatId: String, message: String): Boolean {
        if (token.isBlank() || chatId.isBlank()) return false
        return try {
            val encoded = java.net.URLEncoder.encode(message, "UTF-8")
            val url = "https://api.telegram.org/bot$token/sendMessage?chat_id=$chatId&text=$encoded&parse_mode=HTML"
            httpGet(url) != null
        } catch (_: Exception) {
            false
        }
    }

    private fun httpGet(urlStr: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(urlStr).openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = 2500
            conn.readTimeout = 2500
            conn.setRequestProperty("User-Agent", "LiqRadarPro/31")
            if (conn.responseCode == 200) conn.inputStream.bufferedReader().use { it.readText() } else null
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
