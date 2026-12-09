package com.liqradar.v30

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class TradeSignal(
    val symbol: String,
    val timeframe: String,
    val direction: String,
    val strategy: StrategyType,
    val entryPrice: Double,
    val stopLoss: Double,
    val takeProfit1: Double,
    val takeProfit2: Double,
    val quantScore: Int,
    val neuralProb: Double,
    val htfSummary: String,
    val stratHistWinRate: Double,
    val features: DoubleArray,
    val exchangesOnline: Int,
    val timestampMs: Long,
    val isPrepareAlert: Boolean = false,
    val entryCandleOpen: Double = 0.0
)

data class FvgZone(
    val dir: String,
    val low: Double,
    val high: Double,
    val eq: Double
)

data class CandidateSetup(
    val strategy: StrategyType,
    val direction: String,
    val baseScore: Int,
    val customSl: Double? = null,
    val customTp1: Double? = null,
    val customTp2: Double? = null,
    val note: String = ""
)

object QuantEngine {

    /**
     * Початкове навчання на 85 000 свічках (5 монет * [10800 15m + 4200 1h + 2000 4h] = 85 000).
     * Виконується у фоні з yield(), не блокує інтерфейс і живий моніторинг.
     */
    suspend fun pretrainOn85kCandles(nn: NeuralNet, profiler: StrategyProfiler) {
        if (nn.pretrainCompleted) return

        val plan = listOf(
            Pair("4h", 2000),
            Pair("1h", 4200),
            Pair("15m", 10800)
        )
        var processed = 0

        for (symbol in ExchangeClient.WATCHLIST) {
            val loadedMap = mutableMapOf<String, List<Candle>>()
            for ((tf, count) in plan) {
                val klines = withContext(Dispatchers.IO) {
                    ExchangeClient.fetchDeepHistoryKlines(symbol, tf, count) { batchCount ->
                        processed += batchCount
                    }
                }
                loadedMap[tf] = klines
                yield()
            }
            val k4h = loadedMap["4h"] ?: emptyList()
            val k1h = loadedMap["1h"] ?: emptyList()
            val k15m = loadedMap["15m"] ?: emptyList()

            withContext(Dispatchers.Default) {
                // Торгівля та навчання тільки на 15m та 1h; 4h використовується як старший фільтр
                trainSingleTfHistory(symbol, "1h", k1h, k1h, k4h, nn, profiler)
                yield()
                trainSingleTfHistory(symbol, "15m", k15m, k1h, k4h, nn, profiler)
                yield()
            }
        }

        nn.totalCandlesAnalyzed = processed
        nn.pretrainCompleted = true
    }

    private suspend fun trainSingleTfHistory(
        symbol: String,
        tf: String,
        klines: List<Candle>,
        k1h: List<Candle>,
        k4h: List<Candle>,
        nn: NeuralNet,
        profiler: StrategyProfiler
    ) {
        if (klines.size < 60) return
        val tfCode = when (tf) { "15m" -> 0.0; "1h" -> 0.5; else -> 1.0 }
        var idx1h = 0
        var idx4h = 0

        var i = 35
        while (i < klines.size - 10) {
            if (i % 200 == 0) yield()
            val curr = klines[i]
            while (idx1h + 1 < k1h.size && k1h[idx1h + 1].openTime <= curr.openTime) idx1h++
            while (idx4h + 1 < k4h.size && k4h[idx4h + 1].openTime <= curr.openTime) idx4h++

            val window = klines.subList(i - 30, i + 1)
            val atr = calcAtr(window, 14)
            if (atr <= 0.0) { i++; continue }

            val htf1hBias = if (idx1h >= 25) calcTrendBias(k1h.subList(idx1h - 25, idx1h + 1)) else 0.0
            val htf4hBias = if (idx4h >= 25) calcTrendBias(k4h.subList(idx4h - 25, idx4h + 1)) else 0.0

            val setups = detectCandidates(window, atr, 0.0, 0.0, htf1hBias, htf4hBias, true)
            if (setups.isNotEmpty()) {
                val rsi = calcRsi(window, 14)
                val poc = calcVolumeProfilePoc(window)
                val avgVol = window.dropLast(1).takeLast(20).map { it.volume }.average()
                val volRatio = if (avgVol > 0.0) curr.volume / avgVol else 1.0
                val deltaRatio = if (curr.volume > 0.0) ((2.0 * curr.takerBuyVol - curr.volume) / curr.volume) else 0.0

                for (setup in setups) {
                    val isLong = setup.direction == "LONG"
                    val slDist = atr * 1.40
                    val tpDist = slDist * 1.65
                    var hitTp = false
                    var hitSl = false

                    for (f in 1..8) {
                        val fut = klines[i + f]
                        if (isLong) {
                            if (fut.low <= curr.close - slDist) { hitSl = true; break }
                            if (fut.high >= curr.close + tpDist) { hitTp = true; break }
                        } else {
                            if (fut.high >= curr.close + slDist) { hitSl = true; break }
                            if (fut.low <= curr.close - tpDist) { hitTp = true; break }
                        }
                    }

                    if (hitTp || hitSl) {
                        val (simBullFvg, simBearFvg) = findNearestFvg(window, atr)
                        val simFvgScore = if (isLong && simBullFvg != null && curr.low <= simBullFvg.high * 1.003) 1.0
                                          else if (!isLong && simBearFvg != null && curr.high >= simBearFvg.low * 0.997) 1.0 else 0.0
                        val features = buildFeatureVector(
                            rsi, deltaRatio, volRatio, 0.0, 0.0, 0.0,
                            (curr.close - poc) / (atr * 3.0), 0.0,
                            if (isLong) 1.0 else -1.0,
                            setup.strategy.ordinal / 3.0,
                            0.0, (curr.close - curr.open) / atr,
                            tfCode, htf1hBias, htf4hBias, htf4hBias, 0.0,
                            calcAlignment(setup.direction, tf, htf1hBias, htf4hBias, htf4hBias),
                            0.0, deltaRatio, simFvgScore, 0.0
                        )
                        nn.trainOnOutcome(features, if (hitTp) 1.0 else 0.0, lr = 0.0025, countLive = false)
                        profiler.recordOutcome(symbol, tf, setup.strategy, hitTp)
                    }
                }
                i += 3
            } else {
                i++
            }
        }
    }


    fun calcBtcCorrelation30(altKlines: List<Candle>, btcKlines: List<Candle>): Double {
        if (altKlines.size < 20 || btcKlines.size < 20) return 0.70
        val btcByTime = HashMap<Long, Double>(btcKlines.size)
        for (i in 1 until btcKlines.size) {
            val prev = btcKlines[i - 1].close
            if (prev > 0.0) btcByTime[btcKlines[i].openTime] = (btcKlines[i].close - prev) / prev
        }
        val ra = ArrayList<Double>(30)
        val rb = ArrayList<Double>(30)
        val start = max(1, altKlines.size - 31)
        for (i in start until altKlines.size) {
            val prev = altKlines[i - 1].close
            val bRet = btcByTime[altKlines[i].openTime] ?: continue
            if (prev > 0.0) {
                ra.add((altKlines[i].close - prev) / prev)
                rb.add(bRet)
            }
        }
        val n = ra.size
        if (n < 12) return 0.70
        val ma = ra.average(); val mb = rb.average()
        var cov = 0.0; var va = 0.0; var vb = 0.0
        for (i in 0 until n) {
            val da = ra[i] - ma; val db = rb[i] - mb
            cov += da * db; va += da * da; vb += db * db
        }
        val denom = kotlin.math.sqrt(va * vb)
        return if (denom > 1e-12) (cov / denom).coerceIn(-1.0, 1.0) else 0.70
    }

    fun calcBtcShockPct(klines: List<Candle>): Double {
        if (klines.size < 5) return 0.0
        val last = klines.last()
        val hi4 = klines.takeLast(4).maxOf { it.high }
        val lo4 = klines.takeLast(4).minOf { it.low }
        val drop = if (hi4 > 0.0) ((last.close - hi4) / hi4) * 100.0 else 0.0
        val pump = if (lo4 > 0.0) ((last.close - lo4) / lo4) * 100.0 else 0.0
        return if (abs(drop) >= abs(pump)) drop else pump
    }

    fun checkSharpReversalExit(sig: TradeSignal, snap: MultiExchangeMTFSnapshot, intel: MarketIntel? = null): String? {
        // Екстрена реакція ШІ на критичну новину ПРОТИ відкритої позиції (діє навіть у grace period!)
        if (intel != null) {
            val urgent = intel.getUrgentForCoin(sig.symbol)
            if (urgent != null) {
                if (sig.direction == "LONG" && urgent.sentiment == "CRITICAL_FUD") {
                    return "📰 КРИТИЧНА FUD-НОВИНА (${urgent.source}): ${urgent.title.take(70)}"
                }
                if (sig.direction == "SHORT" && urgent.sentiment == "BULL" && urgent.impactScore >= 82) {
                    return "📰 СИЛЬНА BULL-НОВИНА (${urgent.source}): ${urgent.title.take(70)}"
                }
            }
        }

        // Grace period: 2.5 хв (5m), 4 хв (15m), 12 хв (1h), 25 хв (4h)
        val minHoldMs = when (sig.timeframe) {
            "5m" -> 150_000L
            "15m" -> 4 * 60 * 1000L
            "1h" -> 12 * 60 * 1000L
            else -> 25 * 60 * 1000L
        }
        val elapsedMs = System.currentTimeMillis() - sig.timestampMs
        if (elapsedMs < minHoldMs) return null

        val rawKlines = when (sig.timeframe) {
            "5m" -> snap.klines5m
            "15m" -> snap.klines15m
            "1h" -> snap.klines1h
            else -> snap.klines4h
        }
        if (rawKlines.size < 28) return null
        // Аналізуємо ЗАКРИТУ свічку (dropLast(1)) для точного виходу без шуму тіків
        val klines = rawKlines.dropLast(1)
        val curr = klines.last()
        val atr = calcAtr(klines, 14)
        if (atr <= 0.0) return null
        val closes = klines.map { it.close }
        val ema20 = calcEma(closes, 20)
        val avgVol = klines.dropLast(1).takeLast(20).map { it.volume }.average()
        val volRatio = if (avgVol > 0.0) curr.volume / avgVol else 1.0
        val deltaRatio = if (curr.volume > 0.0) ((2.0 * curr.takerBuyVol - curr.volume) / curr.volume) else 0.0
        val body = abs(curr.close - curr.open)
        val rDist = abs(sig.entryPrice - sig.stopLoss).coerceAtLeast(atr * 0.5)
        val curMove = if (sig.direction == "LONG") (snap.consensusPrice - sig.entryPrice) else (sig.entryPrice - snap.consensusPrice)
        val curR = curMove / rDist
        val swLo5 = klines.dropLast(1).takeLast(5).minOf { it.low }
        val swHi5 = klines.dropLast(1).takeLast(5).maxOf { it.high }

        // Спеціальний вихід для «Боковик: Закол + 2 свічки» при зламі імпульсу викупу
        if (sig.strategy == StrategyType.RANGE_2C_SWEEP && sig.entryCandleOpen > 0.0) {
            val stallMs = when (sig.timeframe) { "5m" -> 20 * 60 * 1000L; "15m" -> 60 * 60 * 1000L; "1h" -> 240 * 60 * 1000L; else -> 480 * 60 * 1000L }
            val brokeBack = if (sig.direction == "LONG") (curr.close < curr.open && curr.close < sig.entryCandleOpen)
                            else (curr.close > curr.open && curr.close > sig.entryCandleOpen)
            if (brokeBack && curR < 0.80 && (elapsedMs >= stallMs || curR <= -0.30)) {
                return "Злам імпульсу 2-ї свічки (закриття за open входу) — вихід до стопа"
            }
        }

        return if (sig.direction == "LONG") {
            val structBreak = curr.close < ema20 && curr.close < swLo5 && curr.close < curr.open
            val flowAgainst = deltaRatio <= -0.22 && (snap.aggLsDelta <= -0.025 || volRatio >= 1.45)
            val impulseDump = curr.close < curr.open && body >= atr * 1.45 && volRatio >= 1.60 && curr.close < ema20 && deltaRatio < -0.25
            val profitProtect = curR >= 1.40 && curr.close < ema20 && deltaRatio <= -0.20 && snap.oiChgPct <= -0.40
            when {
                impulseDump -> "Імпульсний злив (${"%.1f".format(volRatio)}x Vol) + пробій EMA20"
                structBreak && flowAgainst && curR <= -0.35 -> "Злам структури (нижче EMA20 і лоу 5 св.) + продажі по потоку"
                profitProtect -> "Фіксація профіту (+${"%.1f".format(curR)}R): вихід капіталу (OI↓) + пробій EMA20"
                else -> null
            }
        } else {
            val structBreak = curr.close > ema20 && curr.close > swHi5 && curr.close > curr.open
            val flowAgainst = deltaRatio >= 0.22 && (snap.aggLsDelta >= 0.025 || volRatio >= 1.45)
            val impulsePump = curr.close > curr.open && body >= atr * 1.45 && volRatio >= 1.60 && curr.close > ema20 && deltaRatio > 0.25
            val profitProtect = curR >= 1.40 && curr.close > ema20 && deltaRatio >= 0.20 && snap.oiChgPct <= -0.40
            when {
                impulsePump -> "Імпульсний викуп (${"%.1f".format(volRatio)}x Vol) + пробій EMA20"
                structBreak && flowAgainst && curR <= -0.35 -> "Злам структури (вище EMA20 і хая 5 св.) + покупки по потоку"
                profitProtect -> "Фіксація профіту (+${"%.1f".format(curR)}R): вихід капіталу (OI↓) + пробій EMA20"
                else -> null
            }
        }
    }

    fun calcQuickBias(klines: List<Candle>): Double = calcTrendBias(klines)

    fun analyzeMultiTimeframe(
        snap: MultiExchangeMTFSnapshot,
        intel: MarketIntel,
        nn: NeuralNet,
        profiler: StrategyProfiler,
        stopHuntEnabled: Boolean,
        btcBias: Double = 0.0,
        btcSnap: MultiExchangeMTFSnapshot? = null
    ): List<TradeSignal> {
        val signals = mutableListOf<TradeSignal>()
        val bias3m = calcTrendBias(snap.klines3m)
        val bias1h = calcTrendBias(snap.klines1h)
        val bias4h = calcTrendBias(snap.klines4h)
        val bias1d = calcTrendBias(snap.klines1d)

        val tfMap = listOf(
            Triple("4h", snap.klines4h, 1.0),
            Triple("1h", snap.klines1h, 0.5),
            Triple("15m", snap.klines15m, 0.0),
            Triple("5m", snap.klines5m, -0.5)
        )

        for ((tf, klines, tfCode) in tfMap) {
            val btcK = if (btcSnap != null) {
                when (tf) {
                    "5m" -> btcSnap.klines5m
                    "15m" -> btcSnap.klines15m
                    "1h" -> btcSnap.klines1h
                    else -> btcSnap.klines4h
                }
            } else emptyList()
            val sig = analyzeTimeframe(snap, tf, tfCode, klines, bias3m, bias1h, bias4h, bias1d, intel, nn, profiler, stopHuntEnabled, btcBias, btcK)
            if (sig != null) signals.add(sig)
        }
        return signals
    }

    private fun analyzeTimeframe(
        snap: MultiExchangeMTFSnapshot,
        tf: String,
        tfCode: Double,
        klines: List<Candle>,
        entry3mBias: Double,
        htf1hBias: Double,
        htf4hBias: Double,
        htf1dBias: Double,
        intel: MarketIntel,
        nn: NeuralNet,
        profiler: StrategyProfiler,
        stopHuntEnabled: Boolean,
        btcBias: Double = 0.0,
        btcKlines: List<Candle> = emptyList()
    ): TradeSignal? {
        if (klines.size < 35) return null
        val closedKlines = klines.dropLast(1)
        val curr = closedKlines.last()
        val atr = calcAtr(closedKlines, 14)
        if (atr <= 0.0) return null

        val rsi = calcRsi(closedKlines, 14)
        val poc = calcVolumeProfilePoc(closedKlines.takeLast(30))
        val avgVol = closedKlines.takeLast(21).dropLast(1).map { it.volume }.average()
        val volRatio = if (avgVol > 0.0) curr.volume / avgVol else 1.0
        val deltaRatio = if (curr.volume > 0.0) ((2.0 * curr.takerBuyVol - curr.volume) / curr.volume) else 0.0

        val candidates = detectCandidates(
            closedKlines.takeLast(31), atr, snap.orderbookImbalance,
            snap.spotFuturesSpreadPct, htf1hBias, htf4hBias, stopHuntEnabled, snap.aggLsDelta, snap.oiChgPct, tf
        )
        if (candidates.isEmpty()) return null

        val bestCandidate = candidates.maxByOrNull { cand ->
            val st = profiler.getStat(snap.symbol, tf, cand.strategy)
            val rankBonus = when (profiler.getStrategyRank(snap.symbol, tf, cand.strategy)) {
                1 -> 12.0; 2 -> 4.0; else -> -6.0
            }
            cand.baseScore + rankBonus + (st.winRate - 50.0) * 0.35
        } ?: return null

        val rank = profiler.getStrategyRank(snap.symbol, tf, bestCandidate.strategy)
        val stratStat = profiler.getStat(snap.symbol, tf, bestCandidate.strategy)
        val direction = bestCandidate.direction
        val dirSignVal = if (direction == "LONG") 1.0 else -1.0

        // ЖОРСТКИЙ BTC-ЩИТ (Кореляція Пірсона 30 свічок — для всіх альткоїнів КРІМ HYPE)
        val isBtc = snap.symbol == "BTCUSDT"
        val isHype = snap.symbol == "HYPEUSDT"
        val btcCorr = if (isBtc) 1.0 else if (isHype) 0.0 else calcBtcCorrelation30(closedKlines, btcKlines)
        val btcTfBias = if (btcKlines.size >= 25) calcTrendBias(btcKlines) else btcBias
        val btcShock = if (btcKlines.size >= 5) calcBtcShockPct(btcKlines) else 0.0
        if (!isBtc && !isHype && btcCorr >= 0.55) {
            if (direction == "LONG" && (btcTfBias <= -0.35 || btcBias <= -0.40 || btcShock <= -1.35)) return null
            if (direction == "SHORT" && (btcTfBias >= 0.35 || btcBias >= 0.40 || btcShock >= 1.35)) return null
        }

        // РЕАКЦІЯ ШІ НА РИНКОВІ НОВИНИ (блокує вхід проти термінових FUD/памп-новин)
        val effectiveNewsSent = intel.getCoinEffectiveSentiment(snap.symbol)
        val urgentCoinNews = intel.getUrgentForCoin(snap.symbol)
        if (direction == "LONG" && (intel.reactionMode == "BLOCK_LONG_FUD" || urgentCoinNews?.sentiment == "CRITICAL_FUD" || effectiveNewsSent <= -0.55)) {
            return null
        }
        if (direction == "SHORT" && (intel.reactionMode == "BLOCK_SHORT_BULL" || (urgentCoinNews != null && urgentCoinNews.sentiment == "BULL" && urgentCoinNews.impactScore >= 82) || effectiveNewsSent >= 0.55)) {
            return null
        }

        val htfAlign = calcAlignment(direction, tf, htf1hBias, htf4hBias, htf1dBias)
        val (liveBullFvg, liveBearFvg) = findNearestFvg(closedKlines.takeLast(31), atr)
        val liveFvgScore = if (direction == "LONG" && liveBullFvg != null && curr.low <= liveBullFvg.high * 1.003) 1.0
                           else if (direction == "SHORT" && liveBearFvg != null && curr.high >= liveBearFvg.low * 0.997) 1.0 else 0.0
        val btcAlignVal = if (isBtc || isHype) 0.0 else (btcTfBias * dirSignVal * btcCorr).coerceIn(-1.0, 1.0)

        val features = buildFeatureVector(
            rsi, deltaRatio, volRatio, snap.orderbookImbalance,
            snap.spotFuturesSpreadPct, snap.fundingRate,
            (curr.close - poc) / (atr * 3.0), effectiveNewsSent,
            dirSignVal,
            bestCandidate.strategy.ordinal / 3.0,
            snap.maxDivergencePct, (curr.close - curr.open) / atr,
            tfCode, htf1hBias, htf4hBias, htf1dBias, entry3mBias, htfAlign,
            (snap.aggLsRatio - 1.0) * dirSignVal,
            (snap.aggLsDelta * 10.0) * dirSignVal,
            liveFvgScore,
            btcAlignVal
        )

        val rawNnProb = nn.predict(features)
        // Коригуємо впевненість ШІ залежно від узгодженості з новинами (+8% за новинами, -10% проти)
        val newsDirAlign = effectiveNewsSent * dirSignVal
        val newsProbAdj = (newsDirAlign * 0.12).coerceIn(-0.10, 0.10)
        val nnProb = (rawNnProb + newsProbAdj).coerceIn(0.05, 0.98)
        // При макро-події (Fed/CPI) підвищуємо поріг входу до 64%, інакше 58%
        val minProbGate = if (intel.reactionMode == "CAUTION_MACRO") 0.64 else 0.58
        if (nn.pretrainCompleted && nnProb < minProbGate) return null

        var finalScore = bestCandidate.baseScore
        if (htfAlign > 0.30) finalScore += 7
        if (rank == 1) finalScore += 5
        if (snap.exchangesOnline >= 3) finalScore += 4
        if (snap.oiChgPct >= 0.25) finalScore += 5
        if (direction == "LONG" && snap.aggLsDelta >= 0.04) finalScore += 6
        if (direction == "SHORT" && snap.aggLsDelta <= -0.04) finalScore += 6
        if (!isBtc && !isHype && btcCorr >= 0.55 && btcAlignVal > 0.20) finalScore += 5

        val entry = snap.consensusPrice
        val minSlPct = when (tf) { "5m" -> 0.0035; "15m" -> 0.0065; "1h" -> 0.010; else -> 0.016 }
        val maxSlPct = when (tf) { "5m" -> 0.025; "15m" -> 0.040; "1h" -> 0.050; else -> 0.070 }
        val defaultSlDist = (atr * 1.65).coerceIn(entry * minSlPct, entry * maxSlPct)
        val sl = bestCandidate.customSl?.let { cSl ->
            val d = abs(entry - cSl).coerceIn(entry * minSlPct, entry * maxSlPct)
            if (direction == "LONG") entry - d else entry + d
        } ?: (if (direction == "LONG") entry - defaultSlDist else entry + defaultSlDist)
        val slDist = abs(entry - sl).coerceAtLeast(entry * minSlPct)
        val tp1 = bestCandidate.customTp1 ?: (if (direction == "LONG") entry + slDist * 2.40 else entry - slDist * 2.40)
        val tp2 = bestCandidate.customTp2 ?: (if (direction == "LONG") entry + slDist * 3.20 else entry - slDist * 3.20)

        val htfTag = when (tf) {
            "4h" -> if (htf1dBias > 0.15) "1D:BULL" else if (htf1dBias < -0.15) "1D:BEAR" else "1D:FLAT"
            "1h" -> if (htf4hBias > 0.15) "4H:BULL" else if (htf4hBias < -0.15) "4H:BEAR" else "4H:FLAT"
            else -> if (htf1hBias > 0.15) "1H:BULL" else if (htf1hBias < -0.15) "1H:BEAR" else "1H:FLAT"
        }
        val newsTag = when {
            effectiveNewsSent >= 0.25 -> " • 📰BULL"
            effectiveNewsSent <= -0.25 -> " • 📰BEAR"
            intel.reactionMode == "CAUTION_MACRO" -> " • 📰MACRO"
            else -> ""
        }
        val btcTag = if (isBtc) "BTC Лідер" else if (isHype) "HYPE незал." else "BTC r=${"%.2f".format(btcCorr)}✓"
        val notePart = if (bestCandidate.note.isNotBlank()) " • ${bestCandidate.note}" else ""
        val oiPart = if (snap.oiChgPct >= 0.15) " • OI+" + "%.1f".format(snap.oiChgPct) + "%" else ""
        val confTag = "Vol ${"%.1f".format(volRatio)}x • Δ=${"%+.0f".format(deltaRatio * 100)}%$oiPart"
        val htfLabel = "$htfTag • $btcTag$newsTag$notePart • $confTag"

        return TradeSignal(
            symbol = snap.symbol,
            timeframe = tf,
            direction = direction,
            strategy = bestCandidate.strategy,
            entryPrice = entry,
            stopLoss = sl,
            takeProfit1 = tp1,
            takeProfit2 = tp2,
            quantScore = finalScore.coerceAtMost(99),
            neuralProb = nnProb,
            htfSummary = htfLabel,
            stratHistWinRate = stratStat.winRate,
            features = features,
            exchangesOnline = snap.exchangesOnline,
            timestampMs = System.currentTimeMillis(),
            entryCandleOpen = curr.open
        )
    }

    private fun findNearestFvg(window: List<Candle>, atr: Double): Pair<FvgZone?, FvgZone?> {
        var bullFvg: FvgZone? = null
        var bearFvg: FvgZone? = null
        if (window.size < 6 || atr <= 0.0) return Pair(null, null)
        val curr = window.last()
        for (i in window.size - 2 downTo 2) {
            val c1 = window[i - 2]
            val c3 = window[i]
            if (bullFvg == null && c3.low > c1.high && (c3.low - c1.high) >= atr * 0.25) {
                // Check if not fully broken below
                var broken = false
                for (k in i + 1 until window.size - 1) {
                    if (window[k].close < c1.high) { broken = true; break }
                }
                if (!broken && curr.close >= c1.high * 0.995) {
                    bullFvg = FvgZone("LONG", c1.high, c3.low, (c1.high + c3.low) * 0.5)
                }
            }
            if (bearFvg == null && c3.high < c1.low && (c1.low - c3.high) >= atr * 0.25) {
                var broken = false
                for (k in i + 1 until window.size - 1) {
                    if (window[k].close > c1.low) { broken = true; break }
                }
                if (!broken && curr.close <= c1.low * 1.005) {
                    bearFvg = FvgZone("SHORT", c3.high, c1.low, (c3.high + c1.low) * 0.5)
                }
            }
            if (bullFvg != null && bearFvg != null) break
        }
        return Pair(bullFvg, bearFvg)
    }

    private fun detectCandidates(
        window: List<Candle>,
        atr: Double,
        obImbalance: Double,
        spotSpread: Double,
        htf1hBias: Double,
        htf4hBias: Double,
        stopHuntEnabled: Boolean,
        aggLsDelta: Double = 0.0,
        oiChgPct: Double = 0.0,
        tf: String = "15m"
    ): List<CandidateSetup> {
        val list = mutableListOf<CandidateSetup>()
        if (window.size < 25) return list
        val curr = window.last()
        val prev = window[window.size - 2]
        val prev2 = window[window.size - 3]
        val avgVol = window.dropLast(1).takeLast(20).map { it.volume }.average()
        val volRatio = if (avgVol > 0.0) curr.volume / avgVol else 1.0
        val deltaRatio = if (curr.volume > 0.0) ((2.0 * curr.takerBuyVol - curr.volume) / curr.volume) else 0.0
        val rsi = calcRsi(window, 14)
        val closes = window.map { it.close }
        val ema20 = calcEma(closes, 20)
        val ema50 = calcEma(closes, 50)

        // Kaufman Efficiency Ratio (ER): відсікаємо мертву пилу (ER < 0.20)
        var pathSum = 0.0
        for (k in window.size - 14 until window.size) pathSum += abs(window[k].close - window[k - 1].close)
        val er14 = if (pathSum > 1e-9) abs(curr.close - window[window.size - 15].close) / pathSum else 0.0

        val rng = max(1e-9, curr.high - curr.low)
        val bodyPct = abs(curr.close - curr.open) / rng
        val upperWick = (curr.high - max(curr.open, curr.close)) / rng
        val lowerWick = (min(curr.open, curr.close) - curr.low) / rng

        // АНТИ-FOMO фільтр: заборона входу після 3+ сильних свічок підряд або відриву >2.2×ATR від EMA20
        val distEma20Atr = abs(curr.close - ema20) / atr
        val fomoLong = rsi > 71.0 || (curr.close > ema20 && distEma20Atr > 2.2) || (curr.close > curr.open && prev.close > prev.open && prev2.close > prev2.open && distEma20Atr > 1.6)
        val fomoShort = rsi < 29.0 || (curr.close < ema20 && distEma20Atr > 2.2) || (curr.close < curr.open && prev.close < prev.open && prev2.close < prev2.open && distEma20Atr > 1.6)

        val boxLow = window.dropLast(1).takeLast(18).minOf { it.low }
        val boxHigh = window.dropLast(1).takeLast(18).maxOf { it.high }
        val boxWidthAtr = if (atr > 0.0) (boxHigh - boxLow) / atr else 4.0
        val validBox = boxWidthAtr in 1.8..6.2

        // 1. СТРАТЕГІЯ «ЗАСАДЖЕНІ» (Реальний Sweep ліквідності: довга тінь + сплеск об'єму >=1.35x + викуп по дельті/стакану)
        if (stopHuntEnabled) {
            val sweepLow = window.dropLast(1).takeLast(15).minOf { it.low }
            val sweepHigh = window.dropLast(1).takeLast(15).maxOf { it.high }
            val liqSpike = volRatio >= 1.35
            val confirmLong = (deltaRatio >= 0.16 && (aggLsDelta >= 0.025 || obImbalance >= 0.12)) || (volRatio >= 1.75 && deltaRatio >= 0.12)
            val confirmShort = (deltaRatio <= -0.16 && (aggLsDelta <= -0.025 || obImbalance <= -0.12)) || (volRatio >= 1.75 && deltaRatio <= -0.12)

            if (!fomoLong && curr.low < sweepLow && curr.close > sweepLow && lowerWick >= 0.38 && liqSpike && confirmLong && rsi in 26.0..52.0) {
                list.add(CandidateSetup(StrategyType.TRAPPED_SWEEP, "LONG", 87))
            }
            if (!fomoShort && curr.high > sweepHigh && curr.close < sweepHigh && upperWick >= 0.38 && liqSpike && confirmShort && rsi in 48.0..74.0) {
                list.add(CandidateSetup(StrategyType.TRAPPED_SWEEP, "SHORT", 87))
            }
        }

        // 2. СТРАТЕГІЯ «ПРОБІЙ БОКОВИКА» (Тільки чистий вихід на об'ємі >=1.45x + ER>=0.22 + підтвердження L/S/OI, без Upthrust-спаму!)
        if (validBox && er14 >= 0.22) {
            val breakConfirmLong = (volRatio >= 1.45 && deltaRatio >= 0.18) && (aggLsDelta >= 0.03 || oiChgPct >= 0.20 || obImbalance >= 0.15)
            val breakConfirmShort = (volRatio >= 1.45 && deltaRatio <= -0.18) && (aggLsDelta <= -0.03 || oiChgPct >= 0.20 || obImbalance <= -0.15)
            if (!fomoLong && curr.close > boxHigh && prev.close <= boxHigh && curr.close > curr.open && bodyPct >= 0.55 && upperWick < 0.24 && breakConfirmLong && curr.close > ema20 && curr.close > ema50 && rsi in 52.0..69.0) {
                list.add(CandidateSetup(StrategyType.RANGE_BREAK_TRAP, "LONG", 86))
            }
            if (!fomoShort && curr.close < boxLow && prev.close >= boxLow && curr.close < curr.open && bodyPct >= 0.55 && lowerWick < 0.24 && breakConfirmShort && curr.close < ema20 && curr.close < ema50 && rsi in 31.0..48.0) {
                list.add(CandidateSetup(StrategyType.RANGE_BREAK_TRAP, "SHORT", 86))
            }
        }

        // 3. СТРАТЕГІЯ «FVG 50% EQ + ПОТІК» (Тільки при тесті EQ + реальному об'ємі >=1.30x + одночасному L/S і CVD!)
        val (bullFvg, bearFvg) = findNearestFvg(window, atr)
        val fvgLongConfirm = volRatio >= 1.30 && deltaRatio >= 0.18 && (aggLsDelta >= 0.035 || obImbalance >= 0.18) && curr.close > curr.open && bodyPct >= 0.40
        val fvgShortConfirm = volRatio >= 1.30 && deltaRatio <= -0.18 && (aggLsDelta <= -0.035 || obImbalance <= -0.18) && curr.close < curr.open && bodyPct >= 0.40
        if (!fomoLong && bullFvg != null && curr.low <= bullFvg.eq * 1.001 && curr.close >= bullFvg.low && fvgLongConfirm) {
            list.add(CandidateSetup(StrategyType.FVG_IMBALANCE, "LONG", 88))
        }
        if (!fomoShort && bearFvg != null && curr.high >= bearFvg.eq * 0.999 && curr.close <= bearFvg.high && fvgShortConfirm) {
            list.add(CandidateSetup(StrategyType.FVG_IMBALANCE, "SHORT", 88))
        }

        // 4. СТРАТЕГІЯ «БОКОВИК: BOS ЗА МЕЖУ + 2 СВІЧКИ РОЗВОРОТУ»
        // Працює ТІЛЬКИ коли ціна вийшла ЗА МЕЖІ боковика (мінімум 2 свічки за межею + закриття тілом = BOS)
        // і дала розворот 2 свічками (з micro-CHoCH над/під свічкою пробою)!
        if (window.size >= 24) {
            val c1 = prev
            val c2 = curr
            val isLong2c = c1.close > c1.open && c2.close > c2.open && c2.close > c1.close
            val isShort2c = c1.close < c1.open && c2.close < c2.open && c2.close < c1.close

            if ((isLong2c && !fomoLong) || (isShort2c && !fomoShort)) {
                var best2c: CandidateSetup? = null
                // Динамічно шукаємо межі боковика ДО початку виходу за межі (вікно девіації 3..6 свічок)
                for (devLen in 3..6) {
                    val boxEndEx = window.size - devLen
                    if (boxEndEx < 14) continue
                    val boxStart = max(0, boxEndEx - 18)
                    val preBox = window.subList(boxStart, boxEndEx)
                    val rLow = preBox.minOf { it.low }
                    val rHigh = preBox.maxOf { it.high }
                    val rWidth = rHigh - rLow
                    val rWidthAtr = if (atr > 0.0) rWidth / atr else 0.0
                    if (rWidthAtr !in 1.5..6.5 || rWidth <= 0.0) continue

                    // Перевіряємо, що preBox — саме боковик, а не крутий односторонній тренд
                    val boxDrift = abs(preBox.last().close - preBox.first().close) / rWidth
                    if (boxDrift > 0.85) continue

                    val devBars = window.subList(boxEndEx, window.size)
                    val devVolMax = devBars.maxOf { it.volume }
                    val devVolRatio = if (avgVol > 0.0) devVolMax / avgVol else 1.0
                    if (devVolRatio < 1.25) continue

                    if (isLong2c) {
                        // 1. BOS за нижню межу: мінімум 2 свічки вийшли за rLow і хоча б 1 закрилась тілом нижче rLow
                        val barsOutside = devBars.count { it.low < rLow && (it.open < rLow || it.close < rLow) }
                        val bosClosedOutside = devBars.dropLast(1).any { it.close < rLow }
                        val devLow = devBars.minOf { it.low }
                        val devDepthAtr = (rLow - devLow) / atr
                        val lastRedBreak = devBars.dropLast(2).lastOrNull { it.close < it.open && it.close < rLow }
                        // 2. Розворот: 1-ша зелена почалась/сформувалась за межею, 2-га зелена дає CHoCH (вище open свічки пробою)
                        val c1FromOutside = c1.open < rLow || c1.low < rLow
                        val chochConfirm = lastRedBreak == null || c2.close >= lastRedBreak.open || c2.close > rLow
                        val posInBox = (c2.close - rLow) / rWidth // може бути <= 0 (обидві ще за межею!) або в нижній половині (<=0.52)

                        if (barsOutside >= 2 && bosClosedOutside && devDepthAtr in 0.25..2.50 && c1FromOutside && chochConfirm && posInBox <= 0.52) {
                            val cSl = devLow - atr * 0.15
                            val slDist = (c2.close - cSl).coerceAtLeast(atr * 0.45)
                            val cTp1 = max(c2.close + slDist * 1.45, rLow + rWidth * 0.52)
                            val cTp2 = max(c2.close + slDist * 1.90, rHigh - atr * 0.30)
                            val rrToWall = (cTp2 - c2.close) / slDist
                            if (rrToWall >= 1.65) {
                                best2c = CandidateSetup(
                                    StrategyType.RANGE_2C_SWEEP, "LONG", 90,
                                    customSl = cSl, customTp1 = cTp1, customTp2 = cTp2,
                                    note = "BOS за межу (${barsOutside}св < ${"%.2f".format(rLow)}) + 2 зел. розворот (R:R ${"%.1f".format(rrToWall)})"
                                )
                                break
                            }
                        }
                    } else if (isShort2c) {
                        // 1. BOS за верхню межу: мінімум 2 свічки вийшли за rHigh і хоча б 1 закрилась тілом вище rHigh
                        val barsOutside = devBars.count { it.high > rHigh && (it.open > rHigh || it.close > rHigh) }
                        val bosClosedOutside = devBars.dropLast(1).any { it.close > rHigh }
                        val devHigh = devBars.maxOf { it.high }
                        val devDepthAtr = (devHigh - rHigh) / atr
                        val lastGreenBreak = devBars.dropLast(2).lastOrNull { it.close > it.open && it.close > rHigh }
                        // 2. Розворот: 1-ша червона почалась за межею, 2-га червона дає CHoCH (нижче open свічки пробою)
                        val c1FromOutside = c1.open > rHigh || c1.high > rHigh
                        val chochConfirm = lastGreenBreak == null || c2.close <= lastGreenBreak.open || c2.close < rHigh
                        val posInBox = (rHigh - c2.close) / rWidth

                        if (barsOutside >= 2 && bosClosedOutside && devDepthAtr in 0.25..2.50 && c1FromOutside && chochConfirm && posInBox <= 0.52) {
                            val cSl = devHigh + atr * 0.15
                            val slDist = (cSl - c2.close).coerceAtLeast(atr * 0.45)
                            val cTp1 = min(c2.close - slDist * 1.45, rHigh - rWidth * 0.52)
                            val cTp2 = min(c2.close - slDist * 1.90, rLow + atr * 0.30)
                            val rrToWall = (c2.close - cTp2) / slDist
                            if (rrToWall >= 1.65) {
                                best2c = CandidateSetup(
                                    StrategyType.RANGE_2C_SWEEP, "SHORT", 90,
                                    customSl = cSl, customTp1 = cTp1, customTp2 = cTp2,
                                    note = "BOS за межу (${barsOutside}св > ${"%.2f".format(rHigh)}) + 2 черв. розворот (R:R ${"%.1f".format(rrToWall)})"
                                )
                                break
                            }
                        }
                    }
                }
                if (best2c != null) list.add(best2c)
            }
        }

        // На 5m фільтруємо шум: залишаємо тільки точні стратегії боковика/заколів (Закол+2св та Засаджені)
        if (tf == "5m") {
            return list.filter { it.strategy == StrategyType.RANGE_2C_SWEEP || it.strategy == StrategyType.TRAPPED_SWEEP }
        }

        return list
    }

    fun checkFvgPrepareAlert(snap: MultiExchangeMTFSnapshot, tf: String): TradeSignal? {
        if (tf == "5m") return null
        val klines = when (tf) { "15m" -> snap.klines15m; "1h" -> snap.klines1h; else -> snap.klines4h }
        if (klines.size < 32) return null
        val atr = calcAtr(klines, 14)
        if (atr <= 0.0) return null
        val (bullFvg, bearFvg) = findNearestFvg(klines.takeLast(31), atr)
        val p = snap.consensusPrice
        if (bullFvg != null && p > bullFvg.high && (p - bullFvg.high) / p <= 0.0045) {
            return TradeSignal(
                symbol = snap.symbol, timeframe = tf, direction = "LONG",
                strategy = StrategyType.FVG_IMBALANCE, entryPrice = bullFvg.eq,
                stopLoss = bullFvg.low - atr * 0.5, takeProfit1 = p + atr * 2.5, takeProfit2 = p + atr * 3.5,
                quantScore = 76, neuralProb = 0.68,
                htfSummary = "⏳ ПІДГОТОВКА: ціна підходить до Bull FVG (${"%.4f".format(bullFvg.low)}–${"%.4f".format(bullFvg.high)}, EQ ${"%.4f".format(bullFvg.eq)})",
                stratHistWinRate = 60.0, features = DoubleArray(22), exchangesOnline = snap.exchangesOnline,
                timestampMs = System.currentTimeMillis(), isPrepareAlert = true
            )
        }
        if (bearFvg != null && p < bearFvg.low && (bearFvg.low - p) / p <= 0.0045) {
            return TradeSignal(
                symbol = snap.symbol, timeframe = tf, direction = "SHORT",
                strategy = StrategyType.FVG_IMBALANCE, entryPrice = bearFvg.eq,
                stopLoss = bearFvg.high + atr * 0.5, takeProfit1 = p - atr * 2.5, takeProfit2 = p - atr * 3.5,
                quantScore = 76, neuralProb = 0.68,
                htfSummary = "⏳ ПІДГОТОВКА: ціна підходить до Bear FVG (${"%.4f".format(bearFvg.low)}–${"%.4f".format(bearFvg.high)}, EQ ${"%.4f".format(bearFvg.eq)})",
                stratHistWinRate = 60.0, features = DoubleArray(22), exchangesOnline = snap.exchangesOnline,
                timestampMs = System.currentTimeMillis(), isPrepareAlert = true
            )
        }
        return null
    }

    private fun calcTrendBias(klines: List<Candle>): Double {
        if (klines.size < 25) return 0.0
        val closes = klines.map { it.close }
        val ema9 = calcEma(closes, 9)
        val ema21 = calcEma(closes, 21)
        val price = closes.last()
        val atr = calcAtr(klines, 14)
        if (atr <= 0.0) return 0.0
        val emaDiff = (ema9 - ema21) / (atr * 1.5)
        val pricePos = (price - ema21) / (atr * 2.0)
        return (emaDiff * 0.6 + pricePos * 0.4).coerceIn(-1.0, 1.0)
    }

    private fun calcAlignment(direction: String, tf: String, bias1h: Double, bias4h: Double, bias1d: Double): Double {
        val dirSign = if (direction == "LONG") 1.0 else -1.0
        return when (tf) {
            "5m", "15m" -> (dirSign * bias1h).coerceIn(-1.0, 1.0)
            "1h" -> (dirSign * bias4h).coerceIn(-1.0, 1.0)
            "4h" -> (dirSign * bias1d).coerceIn(-1.0, 1.0)
            else -> 0.0
        }
    }

    private fun buildFeatureVector(
        rsi: Double, deltaRatio: Double, volRatio: Double, obImbalance: Double,
        spotSpread: Double, funding: Double, pocDistAtr: Double, macroSent: Double,
        directionSign: Double, stratOrdinal: Double, maxDiv: Double, candleBodyAtr: Double,
        tfCode: Double, htf1hBias: Double, htf4hBias: Double, htf1dBias: Double, entry3mBias: Double, htfAlign: Double,
        aggLsRatioNorm: Double = 0.0, aggLsDeltaNorm: Double = 0.0, fvgScore: Double = 0.0, btcAlign: Double = 0.0
    ): DoubleArray {
        return doubleArrayOf(
            ((rsi - 50.0) / 50.0).coerceIn(-1.0, 1.0),
            deltaRatio.coerceIn(-1.0, 1.0),
            ((volRatio - 1.0) / 3.0).coerceIn(-1.0, 1.0),
            obImbalance.coerceIn(-1.0, 1.0),
            (spotSpread * 10.0).coerceIn(-1.0, 1.0),
            (funding * 1000.0).coerceIn(-1.0, 1.0),
            pocDistAtr.coerceIn(-1.0, 1.0),
            macroSent.coerceIn(-1.0, 1.0),
            directionSign,
            stratOrdinal,
            (maxDiv * 5.0).coerceIn(0.0, 1.0),
            candleBodyAtr.coerceIn(-1.0, 1.0),
            tfCode,
            htf1hBias.coerceIn(-1.0, 1.0),
            htf4hBias.coerceIn(-1.0, 1.0),
            htf1dBias.coerceIn(-1.0, 1.0),
            entry3mBias.coerceIn(-1.0, 1.0),
            htfAlign.coerceIn(-1.0, 1.0),
            aggLsRatioNorm.coerceIn(-1.0, 1.0),
            aggLsDeltaNorm.coerceIn(-1.0, 1.0),
            fvgScore.coerceIn(-1.0, 1.0),
            btcAlign.coerceIn(-1.0, 1.0)
        )
    }

    private fun calcEma(values: List<Double>, period: Int): Double {
        if (values.isEmpty()) return 0.0
        val k = 2.0 / (period + 1.0)
        var ema = values.first()
        for (i in 1 until values.size) ema = values[i] * k + ema * (1.0 - k)
        return ema
    }

    private fun calcAtr(klines: List<Candle>, period: Int): Double {
        if (klines.size <= period) return 0.0
        var sum = 0.0
        for (i in klines.size - period until klines.size) {
            val c = klines[i]; val p = klines[i - 1]
            sum += max(c.high - c.low, max(abs(c.high - p.close), abs(c.low - p.close)))
        }
        return sum / period
    }

    private fun calcRsi(klines: List<Candle>, period: Int): Double {
        if (klines.size <= period) return 50.0
        var gains = 0.0; var losses = 0.0
        for (i in klines.size - period until klines.size) {
            val diff = klines[i].close - klines[i - 1].close
            if (diff > 0) gains += diff else losses -= diff
        }
        if (losses == 0.0) return 100.0
        return 100.0 - (100.0 / (1.0 + gains / losses))
    }

    private fun calcVolumeProfilePoc(klines: List<Candle>): Double {
        if (klines.isEmpty()) return 0.0
        val minP = klines.minOf { it.low }
        val maxP = klines.maxOf { it.high }
        if (maxP <= minP) return klines.last().close
        val bins = 20
        val step = (maxP - minP) / bins
        val volBins = DoubleArray(bins)
        for (c in klines) {
            val mid = (c.high + c.low + c.close) / 3.0
            val idx = ((mid - minP) / step).toInt().coerceIn(0, bins - 1)
            volBins[idx] += c.volume
        }
        var bestIdx = 0
        for (i in 1 until bins) if (volBins[i] > volBins[bestIdx]) bestIdx = i
        return minP + (bestIdx + 0.5) * step
    }
}
