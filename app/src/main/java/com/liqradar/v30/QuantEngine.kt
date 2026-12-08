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
    val isPrepareAlert: Boolean = false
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
    val baseScore: Int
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


    fun checkSharpReversalExit(sig: TradeSignal, snap: MultiExchangeMTFSnapshot): String? {
        val klines = if (sig.timeframe == "15m") snap.klines15m else snap.klines1h
        if (klines.size < 25) return null
        val curr = klines.last()
        val atr = calcAtr(klines, 14)
        if (atr <= 0.0) return null
        val closes = klines.map { it.close }
        val ema20 = calcEma(closes, 20)
        val rsi = calcRsi(klines, 14)
        val prevRsi = calcRsi(klines.dropLast(1), 14)
        val avgVol = klines.dropLast(1).takeLast(20).map { it.volume }.average()
        val volRatio = if (avgVol > 0.0) curr.volume / avgVol else 1.0
        val deltaRatio = if (curr.volume > 0.0) ((2.0 * curr.takerBuyVol - curr.volume) / curr.volume) else 0.0
        val body = abs(curr.close - curr.open)
        val strongOppCandle = body >= atr * 1.15 && volRatio >= 1.35

        return if (sig.direction == "LONG") {
            val sharpDump = curr.close < curr.open && strongOppCandle && curr.close < ema20 && deltaRatio < -0.18
            val momFlip = (prevRsi - rsi >= 8.5 || rsi < 40.0) && curr.close < ema20 && deltaRatio < -0.10
            when {
                sharpDump -> "Різкий ведмежий імпульс + пробій EMA20 (Vol ${"%.1f".format(volRatio)}x)"
                momFlip -> "Різкий розворот RSI (${"%.0f".format(prevRsi)}→${"%.0f".format(rsi)}) під EMA20"
                else -> null
            }
        } else {
            val sharpPump = curr.close > curr.open && strongOppCandle && curr.close > ema20 && deltaRatio > 0.18
            val momFlip = (rsi - prevRsi >= 8.5 || rsi > 60.0) && curr.close > ema20 && deltaRatio > 0.10
            when {
                sharpPump -> "Різкий бичачий імпульс + пробій EMA20 (Vol ${"%.1f".format(volRatio)}x)"
                momFlip -> "Різкий розворот RSI (${"%.0f".format(prevRsi)}→${"%.0f".format(rsi)}) над EMA20"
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
        btcBias: Double = 0.0
    ): List<TradeSignal> {
        val signals = mutableListOf<TradeSignal>()
        val bias3m = calcTrendBias(snap.klines3m)
        val bias1h = calcTrendBias(snap.klines1h)
        val bias4h = calcTrendBias(snap.klines4h)
        val bias1d = calcTrendBias(snap.klines1d)

        // Торгівля ТІЛЬКИ на 15m та 1h; 3m — точний вхід; 4h та 1d — звірка без торгівлі
        val tfMap = listOf(
            Triple("1h", snap.klines1h, 0.5),
            Triple("15m", snap.klines15m, 0.0)
        )

        for ((tf, klines, tfCode) in tfMap) {
            val sig = analyzeTimeframe(snap, tf, tfCode, klines, bias3m, bias1h, bias4h, bias1d, intel, nn, profiler, stopHuntEnabled, btcBias)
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
        btcBias: Double = 0.0
    ): TradeSignal? {
        if (klines.size < 32) return null
        // Аналізуємо останню ЗАКРИТУ свічку (dropLast(1)), бо поточна ще формується і має малий об'єм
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
            snap.spotFuturesSpreadPct, htf1hBias, htf4hBias, stopHuntEnabled, snap.aggLsDelta
        )
        if (candidates.isEmpty()) return null

        val bestCandidate = candidates.maxByOrNull { cand ->
            val st = profiler.getStat(snap.symbol, tf, cand.strategy)
            val rankBonus = when (profiler.getStrategyRank(snap.symbol, tf, cand.strategy)) {
                1 -> 15.0; 2 -> 6.0; else -> -8.0
            }
            cand.baseScore + rankBonus + (st.winRate - 50.0) * 0.4
        } ?: return null

        val rank = profiler.getStrategyRank(snap.symbol, tf, bestCandidate.strategy)
        val stratStat = profiler.getStat(snap.symbol, tf, bestCandidate.strategy)
        // Не блокуємо сигнали по рангу

        val direction = bestCandidate.direction
        val htfAlign = calcAlignment(direction, tf, htf1hBias, htf4hBias, htf1dBias)
        // Всі блоки та залежності знято — ШІ оцінює кожен сигнал у % впевненості (🟢/🟡/🔴)

        val (liveBullFvg, liveBearFvg) = findNearestFvg(closedKlines.takeLast(31), atr)
        val liveFvgScore = if (direction == "LONG" && liveBullFvg != null && curr.low <= liveBullFvg.high * 1.003) 1.0
                           else if (direction == "SHORT" && liveBearFvg != null && curr.high >= liveBearFvg.low * 0.997) 1.0 else 0.0
        val dirSignVal = if (direction == "LONG") 1.0 else -1.0
        val btcAlignVal = if (snap.symbol == "BTCUSDT" || snap.symbol == "HYPEUSDT") 0.0 else (btcBias * dirSignVal).coerceIn(-1.0, 1.0)
        val features = buildFeatureVector(
            rsi, deltaRatio, volRatio, snap.orderbookImbalance,
            snap.spotFuturesSpreadPct, snap.fundingRate,
            (curr.close - poc) / (atr * 3.0), intel.macroSentiment,
            dirSignVal,
            bestCandidate.strategy.ordinal / 3.0,
            snap.maxDivergencePct, (curr.close - curr.open) / atr,
            tfCode, htf1hBias, htf4hBias, htf1dBias, entry3mBias, htfAlign,
            (snap.aggLsRatio - 1.0) * dirSignVal,
            (snap.aggLsDelta * 10.0) * dirSignVal,
            liveFvgScore,
            btcAlignVal
        )

        val nnProb = nn.predict(features)
        // Холодний старт: поки ШІ не навчився на >=30 угодах, не блокуємо реальні сигнали
        // ШІ не блокує сигнали — показує впевненість у сповіщенні

        var finalScore = bestCandidate.baseScore
        if (htfAlign > 0.35) finalScore += 8
        if (rank == 1) finalScore += 6
        if (snap.exchangesOnline >= 3) finalScore += 5
        if (direction == "LONG" && snap.fundingRate < -0.0002) finalScore += 4
        if (direction == "SHORT" && snap.fundingRate > 0.0003) finalScore += 4
        if (direction == "LONG" && snap.aggLsDelta >= 0.035) finalScore += 7
        if (direction == "SHORT" && snap.aggLsDelta <= -0.035) finalScore += 7
        if (snap.symbol != "BTCUSDT" && snap.symbol != "HYPEUSDT") {
            if (btcAlignVal > 0.25) finalScore += 6
            else if (btcAlignVal < -0.35) finalScore -= 12
        }

        val entry = snap.consensusPrice
        val slDist = atr * 1.40
        val sl = if (direction == "LONG") entry - slDist else entry + slDist
        val tp1 = if (direction == "LONG") entry + slDist * 2.50 else entry - slDist * 2.50
        val tp2 = if (direction == "LONG") entry + slDist * 3.0 else entry - slDist * 3.0

        val b1hStr = if (htf1hBias > 0.15) "1H:BULL" else if (htf1hBias < -0.15) "1H:BEAR" else "1H:FLAT"
        val htfLabel = if (tf == "15m") "Фільтр $b1hStr" else "1H Незалежний"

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
            timestampMs = System.currentTimeMillis()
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
        aggLsDelta: Double = 0.0
    ): List<CandidateSetup> {
        val list = mutableListOf<CandidateSetup>()
        val curr = window.last()
        val prev = window[window.size - 2]
        val avgVol = window.dropLast(1).takeLast(20).map { it.volume }.average()
        val volRatio = if (avgVol > 0.0) curr.volume / avgVol else 1.0
        val deltaRatio = if (curr.volume > 0.0) ((2.0 * curr.takerBuyVol - curr.volume) / curr.volume) else 0.0
        val rsi = calcRsi(window, 14)
        val ema20 = calcEma(window.map { it.close }, 20)
        val ema50 = calcEma(window.map { it.close }, 50)

        val rng = max(1e-9, curr.high - curr.low)
        val upperWick = (curr.high - max(curr.open, curr.close)) / rng
        val lowerWick = (min(curr.open, curr.close) - curr.low) / rng

        val boxLow = window.dropLast(1).takeLast(18).minOf { it.low }
        val boxHigh = window.dropLast(1).takeLast(18).maxOf { it.high }
        val boxWidthAtr = if (atr > 0.0) (boxHigh - boxLow) / atr else 4.0
        val validBox = boxWidthAtr in 1.6..6.5

        // 1. СТРАТЕГІЯ «ЗАСАДЖЕНІ» (Trapped Traders / Liquidity Sweep + Викуп)
        if (stopHuntEnabled) {
            val sweepLow = window.dropLast(1).takeLast(15).minOf { it.low }
            val sweepHigh = window.dropLast(1).takeLast(15).maxOf { it.high }
            if (curr.low < sweepLow && curr.close > sweepLow && lowerWick >= 0.30 && volRatio >= 1.05 && deltaRatio > 0.0 && rsi < 55.0) {
                list.add(CandidateSetup(StrategyType.TRAPPED_SWEEP, "LONG", 86))
            }
            if (curr.high > sweepHigh && curr.close < sweepHigh && upperWick >= 0.30 && volRatio >= 1.05 && deltaRatio < 0.0 && rsi > 45.0) {
                list.add(CandidateSetup(StrategyType.TRAPPED_SWEEP, "SHORT", 86))
            }
        }

        // 2. СТРАТЕГІЯ «БОКОВИК: ПРОБІЙ / UPTHRUST» (Range Break + False Breakout Reversal)
        if (validBox) {
            // Справжній вихід із боковика вгору / вниз
            if (curr.close > boxHigh && prev.close <= boxHigh * 1.003 && curr.close > curr.open && upperWick < 0.28 && volRatio >= 1.10 && deltaRatio > 0.02 && curr.close > ema20 && curr.close > ema50 && rsi in 50.0..70.0) {
                list.add(CandidateSetup(StrategyType.RANGE_BREAK_TRAP, "LONG", 84))
            }
            if (curr.close < boxLow && prev.close >= boxLow * 0.997 && curr.close < curr.open && lowerWick < 0.28 && volRatio >= 1.10 && deltaRatio < -0.02 && curr.close < ema20 && curr.close < ema50 && rsi in 30.0..50.0) {
                list.add(CandidateSetup(StrategyType.RANGE_BREAK_TRAP, "SHORT", 84))
            }
            // Хибний пробій вгору (Upthrust) -> SHORT / вниз (Spring) -> LONG
            if (curr.high > boxHigh && curr.close < boxHigh && curr.close < curr.open && upperWick >= 0.32 && volRatio >= 1.05 && rsi > 50.0) {
                list.add(CandidateSetup(StrategyType.RANGE_BREAK_TRAP, "SHORT", 85))
            }
            if (curr.low < boxLow && curr.close > boxLow && curr.close > curr.open && lowerWick >= 0.32 && volRatio >= 1.05 && rsi < 50.0) {
                list.add(CandidateSetup(StrategyType.RANGE_BREAK_TRAP, "LONG", 85))
            }
        }

        val (bullFvg, bearFvg) = findNearestFvg(window, atr)
        val lsPullLong = aggLsDelta >= 0.035 || (deltaRatio > 0.14 && obImbalance > 0.10)
        val lsPullShort = aggLsDelta <= -0.035 || (deltaRatio < -0.14 && obImbalance < -0.10)

        // 3. СТРАТЕГІЯ «FVG + СТАКАН + L/S ІМПУЛЬС» (Вхід у зоні FVG при різкому перекосі L/S)
        if (bullFvg != null && curr.low <= bullFvg.high * 1.002 && curr.close >= bullFvg.low && lsPullLong) {
            list.add(CandidateSetup(StrategyType.FVG_IMBALANCE, "LONG", 88))
        }
        if (bearFvg != null && curr.high >= bearFvg.low * 0.998 && curr.close <= bearFvg.high && lsPullShort) {
            list.add(CandidateSetup(StrategyType.FVG_IMBALANCE, "SHORT", 88))
        }

        return list
    }

    fun checkFvgPrepareAlert(snap: MultiExchangeMTFSnapshot, tf: String): TradeSignal? {
        val klines = if (tf == "15m") snap.klines15m else snap.klines1h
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
            "15m" -> (dirSign * bias1h).coerceIn(-1.0, 1.0)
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
