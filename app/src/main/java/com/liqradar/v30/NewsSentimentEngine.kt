package com.liqradar.v30

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class NewsHeadline(
    val title: String,
    val source: String,
    val sentiment: String,       // "BULL", "BEAR", "CRITICAL_FUD", "MACRO", "NEUTRAL"
    val impactScore: Int,        // 1..100
    val affectedCoins: List<String>, // e.g. ["BTCUSDT", "ETHUSDT"] or ["ALL"]
    val publishedSec: Long,
    val isUrgent: Boolean
)

data class MarketIntel(
    val fearGreedIndex: Int,
    val macroSentiment: Double,      // -1.0 .. +1.0
    val fudRiskScore: Double,        // 0.0 .. 1.0
    val pumpHypeScore: Double,       // 0.0 .. 1.0
    val marketCapChange24h: Double,
    val lastUpdatedMs: Long,
    val headlines: List<NewsHeadline> = emptyList(),
    val coinSentiment: Map<String, Double> = emptyMap(),
    val urgentAlert: NewsHeadline? = null,
    val reactionMode: String = "NEUTRAL", // "BLOCK_LONG_FUD", "BLOCK_SHORT_BULL", "CAUTION_MACRO", "BULL_BIAS", "BEAR_BIAS", "NEUTRAL"
    val reactionSummary: String = "Новинний фон спокійний"
) {
    fun getCoinEffectiveSentiment(symbol: String): Double {
        if (lastUpdatedMs > 0L && System.currentTimeMillis() - lastUpdatedMs > 60 * 60 * 1000L) {
            return 0.0
        }
        val coinS = coinSentiment[symbol] ?: 0.0
        return (macroSentiment * 0.55 + coinS * 0.45).coerceIn(-1.0, 1.0)
    }

    fun getUrgentForCoin(symbol: String): NewsHeadline? {
        val nowSec = System.currentTimeMillis() / 1000L
        return headlines.firstOrNull { h ->
            h.isUrgent &&
                (nowSec - h.publishedSec) <= 45 * 60L &&
                (h.affectedCoins.contains("ALL") || h.affectedCoins.contains(symbol) || h.affectedCoins.contains("BTCUSDT"))
        }
    }

    fun toJson(): String {
        val root = JSONObject()
        root.put("fng", fearGreedIndex)
        root.put("macroSentiment", macroSentiment)
        root.put("fudRiskScore", fudRiskScore)
        root.put("pumpHypeScore", pumpHypeScore)
        root.put("mcap24h", marketCapChange24h)
        root.put("updatedAt", lastUpdatedMs)
        root.put("reactionMode", reactionMode)
        root.put("reactionSummary", reactionSummary)
        val csObj = JSONObject()
        for ((k, v) in coinSentiment) csObj.put(k, v)
        root.put("coinSentiment", csObj)
        val hArr = JSONArray()
        for (h in headlines.take(12)) {
            hArr.put(JSONObject().apply {
                put("title", h.title)
                put("source", h.source)
                put("sentiment", h.sentiment)
                put("impact", h.impactScore)
                put("coins", JSONArray(h.affectedCoins))
                put("ts", h.publishedSec * 1000L)
                put("urgent", h.isUrgent)
            })
        }
        root.put("headlines", hArr)
        return root.toString()
    }
}

object NewsSentimentEngine {
    @Volatile
    var cachedIntel = MarketIntel(50, 0.0, 0.0, 0.0, 0.0, 0L)
        private set

    private val criticalBearTriggers = listOf(
        "hack", "hacked", "exploit", "drained", "stolen", "insolvency", "bankrupt",
        "sec sues", "lawsuit", "crypto ban", "delist", "depeg", "halted", "arrested",
        "emergency rate hike", "tariff", "war escalat", "sanctions", "cpi hotter",
        "inflation surge", "massive outflow", "liquidation cascade", "rug pull", "fraud", "crash"
    )
    private val moderateBearTriggers = listOf(
        "bearish", "selloff", "sell-off", "outflow", "hawkish", "rate hike",
        "rejection", "delay", "investigation", "fud", "plunge", "tumbles", "drops", "slump", "dump"
    )
    private val criticalBullTriggers = listOf(
        "etf approved", "spot etf", "approves etf", "rate cut", "fed cuts", "cpi cooler",
        "dovish", "strategic reserve", "bitcoin reserve", "sec drops", "wins lawsuit",
        "record inflow", "institutional buy", "treasury buys", "major partnership", "buyback"
    )
    private val moderateBullTriggers = listOf(
        "etf", "approved", "partnership", "adoption", "listing", "upgrade",
        "institutional", "inflow", "bullish", "breakout", "record high", "rally", "surges", "soars"
    )
    private val macroTriggers = listOf(
        "fomc", "powell", "federal reserve", "fed ", "cpi", "ppi", "nfp", "payroll",
        "interest rate", "inflation", "recession", "trump", "tariff", "treasury", "sec "
    )

    suspend fun getIntelAsync(forceRefresh: Boolean = false): MarketIntel {
        val now = System.currentTimeMillis()
        // Оновлюємо новини кожні 3 хвилини, щоб ШІ встигав реагувати на термінові події
        if (!forceRefresh && now - cachedIntel.lastUpdatedMs < 3 * 60 * 1000L && cachedIntel.lastUpdatedMs != 0L) {
            return cachedIntel
        }
        return coroutineScope {
            val fngDef = async { fetchFearAndGreed() }
            val newsDef = async { fetchParsedHeadlines() }
            val mcapDef = async { fetchGlobalMarketCapChange() }

            val fng = fngDef.await()
            val headlines = newsDef.await()
            val mcapChg = mcapDef.await()

            var negWeight = 0.0
            var posWeight = 0.0
            val coinScores = mutableMapOf(
                "BTCUSDT" to 0.0, "ETHUSDT" to 0.0, "SOLUSDT" to 0.0, "HYPEUSDT" to 0.0, "XRPUSDT" to 0.0
            )
            val nowSec = now / 1000L

            for (h in headlines) {
                val ageMin = ((nowSec - h.publishedSec) / 60L).coerceAtLeast(1L)
                // Свіжі новини (<60 хв) мають максимальну вагу для ШІ
                val recencyMult = when {
                    ageMin <= 30L -> 1.6
                    ageMin <= 90L -> 1.15
                    ageMin <= 240L -> 0.75
                    else -> 0.40
                }
                val w = (h.impactScore / 100.0) * recencyMult
                when (h.sentiment) {
                    "CRITICAL_FUD" -> {
                        negWeight += w * 1.45
                        applyCoinDelta(coinScores, h.affectedCoins, -0.45 * recencyMult)
                    }
                    "BEAR" -> {
                        negWeight += w * 0.85
                        applyCoinDelta(coinScores, h.affectedCoins, -0.22 * recencyMult)
                    }
                    "BULL" -> {
                        posWeight += w * 1.05
                        applyCoinDelta(coinScores, h.affectedCoins, +0.28 * recencyMult)
                    }
                }
            }

            val fud = (negWeight / 3.8).coerceIn(0.0, 1.0)
            val hype = (posWeight / 3.8).coerceIn(0.0, 1.0)
            val fngNorm = (fng - 50.0) / 50.0
            val newsNet = (hype - fud).coerceIn(-1.0, 1.0)
            val mcapNorm = (mcapChg / 5.0).coerceIn(-1.0, 1.0)
            val combined = (fngNorm * 0.25 + newsNet * 0.55 + mcapNorm * 0.20).coerceIn(-1.0, 1.0)

            val clampedCoinMap = coinScores.mapValues { it.value.coerceIn(-1.0, 1.0) }
            val urgent = headlines.firstOrNull { it.isUrgent && (nowSec - it.publishedSec) <= 60 * 60L }

            val (mode, summary) = when {
                fud >= 0.62 || (urgent != null && urgent.sentiment == "CRITICAL_FUD") ->
                    Pair("BLOCK_LONG_FUD", "🔴 КРИТИЧНИЙ FUD — ШІ блокує LONG, посилює SHORT та захищає відкриті лонги")
                hype >= 0.62 || (urgent != null && urgent.sentiment == "BULL" && urgent.impactScore >= 82) ->
                    Pair("BLOCK_SHORT_BULL", "🟢 СИЛЬНИЙ ПОЗИТИВ — ШІ блокує SHORT, посилює LONG та захищає шорти")
                urgent != null && urgent.sentiment == "MACRO" ->
                    Pair("CAUTION_MACRO", "🟡 МАКРО-ПОДІЯ (Fed/CPI/FOMC) — підвищений фільтр волатильності")
                combined <= -0.28 ->
                    Pair("BEAR_BIAS", "🔻 Негативний новинний фон — пріоритет SHORT, обережно з LONG")
                combined >= 0.28 ->
                    Pair("BULL_BIAS", "🔺 Позитивний новинний фон — пріоритет LONG, обережно з SHORT")
                else ->
                    Pair("NEUTRAL", "⚪ Новинний фон нейтральний (F&G: $fng)")
            }

            val fresh = MarketIntel(
                fearGreedIndex = fng,
                macroSentiment = combined,
                fudRiskScore = fud,
                pumpHypeScore = hype,
                marketCapChange24h = mcapChg,
                lastUpdatedMs = now,
                headlines = headlines,
                coinSentiment = clampedCoinMap,
                urgentAlert = urgent,
                reactionMode = mode,
                reactionSummary = summary
            )
            cachedIntel = fresh
            fresh
        }
    }

    private fun applyCoinDelta(map: MutableMap<String, Double>, coins: List<String>, delta: Double) {
        if (coins.contains("ALL")) {
            for (k in map.keys.toList()) map[k] = (map[k] ?: 0.0) + delta * 0.65
        } else {
            for (c in coins) {
                if (map.containsKey(c)) map[c] = (map[c] ?: 0.0) + delta
            }
        }
    }

    private fun detectAffectedCoins(textLower: String): List<String> {
        val list = mutableListOf<String>()
        if (textLower.contains("bitcoin") || textLower.contains("btc")) list.add("BTCUSDT")
        if (textLower.contains("ethereum") || textLower.contains("eth ") || textLower.contains("ether ")) list.add("ETHUSDT")
        if (textLower.contains("solana") || textLower.contains("sol ")) list.add("SOLUSDT")
        if (textLower.contains("hyperliquid") || textLower.contains("hype")) list.add("HYPEUSDT")
        if (textLower.contains("ripple") || textLower.contains("xrp")) list.add("XRPUSDT")
        if (list.isEmpty()) list.add("ALL")
        return list
    }

    private fun classifyHeadline(title: String, bodyTags: String, source: String, pubSec: Long): NewsHeadline {
        val text = "$title $bodyTags".lowercase()
        val critBear = criticalBearTriggers.count { text.contains(it) }
        val modBear = moderateBearTriggers.count { text.contains(it) }
        val critBull = criticalBullTriggers.count { text.contains(it) }
        val modBull = moderateBullTriggers.count { text.contains(it) }
        val isMacro = macroTriggers.any { text.contains(it) }
        val coins = detectAffectedCoins(text)

        val bearScore = critBear * 38 + modBear * 18
        val bullScore = critBull * 38 + modBull * 18

        val sentiment: String
        val impact: Int
        when {
            critBear > 0 && bearScore >= bullScore -> {
                sentiment = "CRITICAL_FUD"
                impact = (68 + bearScore + if (isMacro) 12 else 0).coerceIn(72, 99)
            }
            bearScore > bullScore && bearScore >= 18 -> {
                sentiment = "BEAR"
                impact = (42 + bearScore + if (isMacro) 10 else 0).coerceIn(45, 86)
            }
            bullScore > bearScore && bullScore >= 18 -> {
                sentiment = "BULL"
                impact = (45 + bullScore + if (isMacro) 10 else 0).coerceIn(48, 96)
            }
            isMacro -> {
                sentiment = "MACRO"
                impact = 74
            }
            else -> {
                sentiment = "NEUTRAL"
                impact = 25
            }
        }
        val urgent = (sentiment == "CRITICAL_FUD" && impact >= 76) ||
            (sentiment == "BULL" && critBull > 0 && impact >= 80) ||
            (sentiment == "MACRO" && impact >= 74)

        return NewsHeadline(
            title = title.take(140),
            source = source.take(20),
            sentiment = sentiment,
            impactScore = impact,
            affectedCoins = coins,
            publishedSec = pubSec,
            isUrgent = urgent
        )
    }

    private fun fetchParsedHeadlines(): List<NewsHeadline> {
        val list = mutableListOf<NewsHeadline>()
        // 1. Primary: CryptoCompare News API
        try {
            val text = httpGet("https://min-api.cryptocompare.com/data/v2/news/?lang=EN")
            if (!text.isNullOrBlank()) {
                val arr = JSONObject(text).optJSONArray("Data")
                if (arr != null) {
                    val limit = minOf(25, arr.length())
                    for (i in 0 until limit) {
                        val item = arr.getJSONObject(i)
                        val title = item.optString("title", "").trim()
                        if (title.isBlank()) continue
                        val tags = item.optString("tags", "") + " " + item.optString("categories", "")
                        val src = item.optString("source", "News")
                        val pub = item.optLong("published_on", System.currentTimeMillis() / 1000L)
                        list.add(classifyHeadline(title, tags, src, pub))
                    }
                }
            }
        } catch (_: Exception) {}

        // 2. Fallback: CoinDesk RSS XML if primary returned few/no items
        if (list.size < 4) {
            try {
                val xml = httpGet("https://www.coindesk.com/arc/outboundfeeds/rss/")
                if (!xml.isNullOrBlank()) {
                    val re = Regex("<item>[\\s\\S]*?<title>(?:<!\\[CDATA\\[)?(.*?)(?:\\]\\]>)?</title>", RegexOption.IGNORE_CASE)
                    val nowSec = System.currentTimeMillis() / 1000L
                    for (m in re.findAll(xml).take(12)) {
                        val title = m.groupValues[1].replace("&amp;", "&").replace("&#39;", "'").trim()
                        if (title.length > 10) {
                            list.add(classifyHeadline(title, "", "CoinDesk", nowSec - 600L))
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        // Спочатку найважливіші / найсвіжіші новини, які реально впливають на ринок
        return list.sortedWith(compareByDescending<NewsHeadline> { it.isUrgent }.thenByDescending { it.impactScore }.thenByDescending { it.publishedSec })
    }

    private fun fetchFearAndGreed(): Int {
        return try {
            val text = httpGet("https://api.alternative.me/fng/?limit=1") ?: return 50
            val data = JSONObject(text).getJSONArray("data").getJSONObject(0)
            data.optString("value", "50").toIntOrNull() ?: 50
        } catch (_: Exception) { 50 }
    }

    private fun fetchGlobalMarketCapChange(): Double {
        return try {
            val text = httpGet("https://api.coingecko.com/api/v3/global") ?: return 0.0
            val data = JSONObject(text).getJSONObject("data")
            data.optDouble("market_cap_change_percentage_24h_usd", 0.0)
        } catch (_: Exception) { 0.0 }
    }

    private fun httpGet(urlStr: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(urlStr).openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = 3500
            conn.readTimeout = 3500
            conn.setRequestProperty("User-Agent", "AzymutNewsAI/1.25")
            if (conn.responseCode == 200) conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() } else null
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
