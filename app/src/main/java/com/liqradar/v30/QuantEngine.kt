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
    val entryCandleOpen: Double = 0.0,
    val origStopLoss: Double = stopLoss,
    val indicatorsJson: String = "{}",
    val patterns: List<String> = emptyList(),
    val blockReason: String = ""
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
        // Аналізуємо закриту свічку для структури + миттєво реагуємо на живу свічку при аномальному об'ємі (>=1.7x)
        val liveC = rawKlines.last()
        val closedK = rawKlines.dropLast(1)
        val avgVClosed = closedK.takeLast(20).map { it.volume }.average()
        val liveSpike = avgVClosed > 0.0 && liveC.volume >= avgVClosed * 1.70
        val klines = if (liveSpike) rawKlines else closedK
        val curr = klines.last()
        val atr = calcAtr(klines, 14)
        if (atr <= 0.0) return null
        val closes = klines.map { it.close }
        val ema20 = calcEma(closes, 20)
        val avgVol = klines.dropLast(1).takeLast(20).map { it.volume }.average()
        val volRatio = if (avgVol > 0.0) curr.volume / avgVol else 1.0
        val deltaRatio = if (curr.volume > 0.0) ((2.0 * curr.takerBuyVol - curr.volume) / curr.volume) else 0.0
        val body = abs(curr.close - curr.open)
        val rDist = abs(sig.entryPrice - sig.origStopLoss).coerceAtLeast(atr * 0.5)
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

        val tfOiDelta = when (sig.timeframe) {
            "5m" -> snap.oiDelta5mPct
            "15m" -> snap.oiDelta15mPct
            "1h" -> snap.oiDelta1hPct
            else -> snap.oiDelta4hPct
        }
        val prevCandle = klines[klines.size - 2]
        val tfStepMs = when (sig.timeframe) { "5m" -> 5 * 60_000L; "15m" -> 15 * 60_000L; "1h" -> 60 * 60_000L; else -> 4 * 60 * 60_000L }
        val barsElapsed = (System.currentTimeMillis() - sig.timestampMs) / tfStepMs
        val maxStaleBars = when (sig.timeframe) { "5m" -> 18L; "15m" -> 16L; "1h" -> 14L; else -> 12L }
        val staleChopExit = barsElapsed >= maxStaleBars && curR < 0.35

        return if (sig.direction == "LONG") {
            val structBreak = curr.close < ema20 && curr.close < swLo5 && curr.close < curr.open
            val flowAgainst = deltaRatio <= -0.22 && (snap.aggLsDelta <= -0.025 || volRatio >= 1.45)
            val impulseDump = curr.close < curr.open && body >= atr * 1.45 && volRatio >= 1.60 && curr.close < ema20 && deltaRatio < -0.25
            val deltaDivTop = curR >= 1.25 && curr.high >= prevCandle.high && deltaRatio <= -0.18 && (tfOiDelta <= -0.25 || snap.fundingRate >= 0.00035)
            val profitProtect = curR >= 1.40 && curr.close < ema20 && deltaRatio <= -0.20 && tfOiDelta <= -0.35
            when {
                impulseDump -> "Імпульсний злив (${"%.1f".format(volRatio)}x Vol) + пробій EMA20"
                structBreak && flowAgainst && curR <= -0.35 -> "Злам структури (нижче EMA20 і лоу 5 св.) + продажі по потоку"
                deltaDivTop -> "Дивергенція VolΔ (${"%+.0f".format(deltaRatio * 100)}%) + вихід OI (${"%+.2f".format(tfOiDelta)}%) на піку (+${"%.1f".format(curR)}R)"
                profitProtect -> "Фіксація профіту (+${"%.1f".format(curR)}R): вихід капіталу (OI↓) + пробій EMA20"
                staleChopExit -> "Тайм-аут боковика (${barsElapsed} св. без імпульсу, ${"%+.2f".format(curR)}R)"
                else -> null
            }
        } else {
            val structBreak = curr.close > ema20 && curr.close > swHi5 && curr.close > curr.open
            val flowAgainst = deltaRatio >= 0.22 && (snap.aggLsDelta >= 0.025 || volRatio >= 1.45)
            val impulsePump = curr.close > curr.open && body >= atr * 1.45 && volRatio >= 1.60 && curr.close > ema20 && deltaRatio > 0.25
            val deltaDivBot = curR >= 1.25 && curr.low <= prevCandle.low && deltaRatio >= 0.18 && (tfOiDelta <= -0.25 || snap.fundingRate <= -0.00035)
            val profitProtect = curR >= 1.40 && curr.close > ema20 && deltaRatio >= 0.20 && tfOiDelta <= -0.35
            when {
                impulsePump -> "Імпульсний викуп (${"%.1f".format(volRatio)}x Vol) + пробій EMA20"
                structBreak && flowAgainst && curR <= -0.35 -> "Злам структури (вище EMA20 і хая 5 св.) + покупки по потоку"
                deltaDivBot -> "Дивергенція VolΔ (${"%+.0f".format(deltaRatio * 100)}%) + вихід OI (${"%+.2f".format(tfOiDelta)}%) на дні (+${"%.1f".format(curR)}R)"
                profitProtect -> "Фіксація профіту (+${"%.1f".format(curR)}R): вихід капіталу (OI↓) + пробій EMA20"
                staleChopExit -> "Тайм-аут боковика (${barsElapsed} св. без імпульсу, ${"%+.2f".format(curR)}R)"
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
            val sig = analyzeTimeframe(snap, tf, tfCode, klines, bias3m, bias1h, bias4h, bias1d, intel, nn, profiler, stopHuntEnabled, btcBias, btcK, includeBlocked = false)
            if (sig != null) signals.add(sig)
        }
        return signals
    }

    fun analyzeMultiTimeframeAll(
        snap: MultiExchangeMTFSnapshot,
        intel: MarketIntel,
        nn: NeuralNet,
        profiler: StrategyProfiler,
        stopHuntEnabled: Boolean,
        btcBias: Double = 0.0,
        btcSnap: MultiExchangeMTFSnapshot? = null
    ): List<TradeSignal> {
        val signals = mutableListOf<TradeSignal>()
        val bias1d = calcTrendBias(snap.klines1d)
        val bias4h = calcTrendBias(snap.klines4h)
        val bias1h = calcTrendBias(snap.klines1h)
        val bias3m = calcTrendBias(snap.klines3m)
        val tfMap = listOf(
            Triple("5m", snap.klines5m, -0.5),
            Triple("15m", snap.klines15m, -0.25),
            Triple("1h", snap.klines1h, 0.25),
            Triple("4h", snap.klines4h, 0.75)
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
            val sig = analyzeTimeframe(snap, tf, tfCode, klines, bias3m, bias1h, bias4h, bias1d, intel, nn, profiler, stopHuntEnabled, btcBias, btcK, includeBlocked = true)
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
        btcKlines: List<Candle> = emptyList(),
        includeBlocked: Boolean = false
    ): TradeSignal? {
        if (klines.size < 35) return null
        val utcCal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
        val utcHour = utcCal.get(java.util.Calendar.HOUR_OF_DAY)
        val utcMin = utcCal.get(java.util.Calendar.MINUTE)
        val utcDow = utcCal.get(java.util.Calendar.DAY_OF_WEEK) // 1=Sun, 6=Fri, 7=Sat
        val tfDurMs = when (tf) {
            "5m" -> 5 * 60_000L
            "15m" -> 15 * 60_000L
            "1h" -> 60 * 60_000L
            else -> 4 * 60 * 60_000L
        }
        val liveBar = klines.last()
        val elapsedFrac = ((System.currentTimeMillis() - liveBar.openTime).toDouble() / tfDurMs).coerceIn(0.0, 1.0)
        val tfOiDelta = when (tf) {
            "5m" -> snap.oiDelta5mPct
            "15m" -> snap.oiDelta15mPct
            "1h" -> snap.oiDelta1hPct
            else -> snap.oiDelta4hPct
        }

        // (1) Спершу перевіряємо щойно ЗАКРИТУ свічку (максимальна надійність)
        val closedKlines = klines.dropLast(1)
        val atrClosed = calcAtr(closedKlines, 14)
        if (atrClosed <= 0.0) return null
        val closedCandidates = detectCandidates(
            closedKlines.takeLast(min(closedKlines.size, 110)), atrClosed, snap.orderbookImbalance,
            snap.spotFuturesSpreadPct, htf1hBias, htf4hBias, stopHuntEnabled, snap.aggLsDelta, tfOiDelta, tf, snap.fundingRate
        )

        // (2) РЕАЛЬНИЙ ЧАС + АНТИ-FOMO: якщо закрита свічка мовчить, перевіряємо живу свічку при зрілості >= 45% (для FVG/Climax) або >= 65% (для пробою)
        var useLiveBar = false
        val candidates: List<CandidateSetup>
        val activeWindow: List<Candle>
        val atr: Double
        if (closedCandidates.isNotEmpty()) {
            candidates = closedCandidates
            activeWindow = closedKlines
            atr = atrClosed
        } else if (elapsedFrac >= 0.45) {
            val liveCandidates = detectCandidates(
                klines.takeLast(min(klines.size, 110)), atrClosed, snap.orderbookImbalance,
                snap.spotFuturesSpreadPct, htf1hBias, htf4hBias, stopHuntEnabled, snap.aggLsDelta, tfOiDelta, tf, snap.fundingRate
            ).filter { cand ->
                val isRebound = cand.strategy == StrategyType.FVG_IMBALANCE || cand.strategy == StrategyType.TRAPPED_SWEEP
                val minProgress = if (isRebound) 0.45 else 0.65
                if (elapsedFrac < minProgress) return@filter false
                // Захист від зливу хвоста всередині свічки (не заходимо, якщо ціна вже відкотила >26% діапазону свічки!)
                val lr = max(1e-9, liveBar.high - liveBar.low)
                val upWick = (liveBar.high - max(liveBar.open, liveBar.close)) / lr
                val dnWick = (min(liveBar.open, liveBar.close) - liveBar.low) / lr
                if (cand.direction == "LONG" && upWick > 0.26) return@filter false
                if (cand.direction == "SHORT" && dnWick > 0.26) return@filter false
                true
            }
            if (liveCandidates.isEmpty()) return null
            useLiveBar = true
            candidates = liveCandidates
            activeWindow = klines
            atr = atrClosed
        } else {
            return null
        }

        val curr = activeWindow.last()
        val atrPct = if (curr.close > 0.0) atr / curr.close else 0.0
        val rsi = calcRsi(activeWindow, 14)
        val poc = calcVolumeProfilePoc(activeWindow.takeLast(30))
        val avgVol = activeWindow.takeLast(21).dropLast(1).map { it.volume }.average()
        val volRatio = if (avgVol > 0.0) curr.volume / avgVol else 1.0
        val deltaRatio = if (curr.volume > 0.0) ((2.0 * curr.takerBuyVol - curr.volume) / curr.volume) else 0.0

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

        val isBtc = snap.symbol == "BTCUSDT"
        val isHype = snap.symbol == "HYPEUSDT"
        val btcCorr = if (isBtc) 1.0 else if (isHype) 0.0 else calcBtcCorrelation30(closedKlines, btcKlines)
        val btcTfBias = if (btcKlines.size >= 25) calcTrendBias(btcKlines) else btcBias
        val btcShock = if (btcKlines.size >= 5) calcBtcShockPct(btcKlines) else 0.0
        val effectiveNewsSent = intel.getCoinEffectiveSentiment(snap.symbol)
        val urgentCoinNews = intel.getUrgentForCoin(snap.symbol)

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
            ((1.65 - snap.aggLsRatio) * dirSignVal).coerceIn(-1.0, 1.0),
            (snap.aggLsDelta * 10.0) * dirSignVal,
            liveFvgScore,
            btcAlignVal
        )

        val rawNnProb = nn.predict(features)
        val newsDirAlign = effectiveNewsSent * dirSignVal
        val newsProbAdj = (newsDirAlign * 0.12).coerceIn(-0.10, 0.10)
        val nnProb = (rawNnProb + newsProbAdj).coerceIn(0.05, 0.98)
        val minProbGate = when {
            tf == "5m" -> 0.74
            useLiveBar || intel.reactionMode == "CAUTION_MACRO" -> 0.66
            else -> 0.60
        }

        // Збираємо причину фільтрації з індивідуальною матрицею Монета × Сесія × ТФ × Стратегія (Снайпер 80% WR)
        var filterReason = ""
        val nearFunding = ((utcHour == 7 || utcHour == 15 || utcHour == 23) && utcMin >= 56) ||
                          ((utcHour == 0 || utcHour == 8 || utcHour == 16) && utcMin <= 2)
        val isWeekendUtc = (utcDow == java.util.Calendar.SATURDAY || utcDow == java.util.Calendar.SUNDAY)
        val sessionName = when {
            utcHour < 7 -> "ASIA"
            utcHour < 13 -> "LONDON"
            utcHour < 17 -> "NY_OPEN"
            utcHour < 22 -> "NY_PM"
            else -> "LATE"
        }
        val btc1hLimit = if (tf == "5m" || tf == "15m") 0.14 else 0.30
        val aligned1hStrict = (direction == "LONG" && htf1hBias >= 0.08) || (direction == "SHORT" && htf1hBias <= -0.08)
        val deltaAlignedOk = (direction == "LONG" && deltaRatio >= 0.09) || (direction == "SHORT" && deltaRatio <= -0.09)

        // Індивідуальна матриця Монета × Сесія × ТФ (видалено збиткові комбінації з реального аудиту!)
        val matrixBlock = when {
            tf == "1h" && bestCandidate.strategy == StrategyType.RANGE_2C_SWEEP -> "Матриця: 1h BOS-2C вимкнено (0% WR)"
            tf == "5m" && bestCandidate.strategy == StrategyType.FVG_IMBALANCE -> "Матриця: 5m FVG вимкнено"
            snap.symbol == "XRPUSDT" && tf == "5m" && bestCandidate.strategy == StrategyType.RANGE_2C_SWEEP -> "Матриця: XRP 5m BOS-2C вимкнено"
            sessionName == "ASIA" && tf == "5m" -> "Матриця ASIA: 5m вимкнено"
            sessionName == "ASIA" && (bestCandidate.strategy == StrategyType.RANGE_2C_SWEEP || bestCandidate.strategy == StrategyType.FVG_IMBALANCE) -> "Матриця ASIA: тільки тренд"
            sessionName == "ASIA" && (snap.symbol == "ETHUSDT" || snap.symbol == "XRPUSDT") && tf == "15m" -> "Матриця ASIA: ${snap.symbol} 15m пауза"
            sessionName == "LATE" && bestCandidate.strategy != StrategyType.RANGE_BREAK_TRAP -> "Матриця LATE >22 UTC: тільки Пробій"
            tf == "5m" && sessionName !in listOf("LONDON", "NY_OPEN") -> "Матриця: 5m тільки Лондон/NY_OPEN"
            else -> ""
        }

        if (snap.maxDivergencePct > 0.45 || abs(snap.spotFuturesSpreadPct) > 0.40) {
            filterReason = "Тонкий стакан/Спред"
        } else if ((tf == "5m" || tf == "15m") && nearFunding) {
            filterReason = "Передфандинг UTC"
        } else if (matrixBlock.isNotEmpty()) {
            filterReason = matrixBlock
        } else if ((tf == "5m" && atrPct < 0.0018) || (tf == "15m" && atrPct < 0.0028)) {
            filterReason = "Низький ATR (${"%.2f".format(atrPct * 100)}%)"
        } else if (isWeekendUtc && (tf == "5m" || tf == "15m") && (volRatio < 1.35 || abs(deltaRatio) < 0.16)) {
            filterReason = "Вихідний флет"
        } else if (!aligned1hStrict) {
            filterReason = "1H-Щит (контртренд 1H=${"%.2f".format(htf1hBias)})"
        } else if (!deltaAlignedOk) {
            filterReason = "Слабкий потік VolΔ (${"%+.0f".format(deltaRatio * 100)}%)"
        } else if (!isBtc && !isHype && btcCorr >= 0.55 &&
            ((direction == "LONG" && (btcTfBias <= -0.25 || btcBias <= -btc1hLimit || btcShock <= -1.25)) ||
             (direction == "SHORT" && (btcTfBias >= 0.25 || btcBias >= btc1hLimit || btcShock >= 1.25)))) {
            filterReason = "BTC-Щит (r=${"%.2f".format(btcCorr)})"
        } else if ((direction == "LONG" && (intel.reactionMode == "BLOCK_LONG_FUD" || urgentCoinNews?.sentiment == "CRITICAL_FUD" || effectiveNewsSent <= -0.55)) ||
                   (direction == "SHORT" && (intel.reactionMode == "BLOCK_SHORT_BULL" || (urgentCoinNews != null && urgentCoinNews.sentiment == "BULL" && urgentCoinNews.impactScore >= 82) || effectiveNewsSent >= 0.55))) {
            filterReason = "Новини FUD/BULL"
        } else if ((direction == "LONG" && snap.fundingRate >= 0.00085) || (direction == "SHORT" && snap.fundingRate <= -0.00085)) {
            filterReason = "Екстр. фандинг"
        } else if (nn.pretrainCompleted && nnProb < minProbGate) {
            filterReason = "ШІ ${(nnProb * 100).toInt()}% < ${(minProbGate * 100).toInt()}%"
        }
        if (filterReason.isNotEmpty() && !includeBlocked) return null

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
        val sniperTpMult = if (tf == "5m" || tf == "15m") 1.20 else 1.30
        val tp1 = bestCandidate.customTp1?.let { cTp ->
            // Не тягнемо TP1 далі 1.35R, щоб фіксувати 80%+ прибуткових імпульсів
            val maxDist = slDist * 1.35
            val dTp = abs(cTp - entry).coerceIn(slDist * 1.05, maxDist)
            if (direction == "LONG") entry + dTp else entry - dTp
        } ?: (if (direction == "LONG") entry + slDist * sniperTpMult else entry - slDist * sniperTpMult)
        var tp2 = bestCandidate.customTp2 ?: (if (direction == "LONG") entry + slDist * 2.00 else entry - slDist * 2.00)

        // ПРОЄКЦІЯ ВЕЛИКОГО 4H FVG (120 св.): магніт для TP2 + зона обережності
        var htfFvgTag = ""
        if (snap.klines4h.size >= 35) {
            val k4Closed = snap.klines4h.dropLast(1)
            val atr4h = calcAtr(k4Closed, 14)
            if (atr4h > 0.0) {
                val fvgs4h = findAllActiveFvgs(k4Closed, atr4h, 115)
                if (direction == "LONG") {
                    val magnetUp = fvgs4h.filter { it.dir == "SHORT" && it.eq > entry + slDist * 1.4 && it.eq <= entry + slDist * 6.0 }
                        .minByOrNull { it.eq - entry }
                    val insideBear4h = fvgs4h.any { it.dir == "SHORT" && entry >= it.low && entry <= it.high }
                    if (insideBear4h) {
                        htfFvgTag = " • 🧲У 4H FVG!"
                    } else if (magnetUp != null) {
                        tp2 = magnetUp.eq
                        finalScore += 5
                        htfFvgTag = " • 🧲4H FVG→${"%.2f".format(magnetUp.eq)}"
                    }
                } else {
                    val magnetDn = fvgs4h.filter { it.dir == "LONG" && it.eq < entry - slDist * 1.4 && it.eq >= entry - slDist * 6.0 }
                        .minByOrNull { entry - it.eq }
                    val insideBull4h = fvgs4h.any { it.dir == "LONG" && entry >= it.low && entry <= it.high }
                    if (insideBull4h) {
                        htfFvgTag = " • 🧲У 4H FVG!"
                    } else if (magnetDn != null) {
                        tp2 = magnetDn.eq
                        finalScore += 5
                        htfFvgTag = " • 🧲4H FVG→${"%.2f".format(magnetDn.eq)}"
                    }
                }
            }
        }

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
        val rtBadge = if (useLiveBar) " • ⚡RT(${(elapsedFrac * 100).toInt()}%)" else ""
        val notePart = if (bestCandidate.note.isNotBlank()) " • ${bestCandidate.note}$rtBadge" else rtBadge
        val oiPart = if (abs(tfOiDelta) >= 0.10) " • OIΔ" + "%+.2f".format(tfOiDelta) + "%" else ""
        val confTag = "Vol ${"%.1f".format(volRatio)}x • VolΔ${"%+.0f".format(deltaRatio * 100)}%$oiPart"
        val htfLabel = "$htfTag • $btcTag$newsTag$htfFvgTag$notePart • $confTag"

        val patternTags = mutableListOf<String>()
        when (bestCandidate.strategy) {
            StrategyType.RANGE_BREAK_TRAP -> {
                if (bestCandidate.note.contains("Squeeze", ignoreCase = true)) patternTags.add("BB_SQUEEZE_BREAK")
                else if (bestCandidate.note.contains("EMA10", ignoreCase = true)) patternTags.add("EMA10_OI_PULLBACK")
                else patternTags.add("RANGE_BREAK_OI_VOL")
            }
            StrategyType.TRAPPED_SWEEP -> patternTags.add("EMA_VWAP_TREND_CONT")
            StrategyType.FVG_IMBALANCE -> patternTags.add(if (direction == "LONG") "FVG_BULL_PULLBACK" else "FVG_BEAR_PULLBACK")
            StrategyType.RANGE_2C_SWEEP -> patternTags.add("BOS_2C_SWEEP_CHOCH")
        }
        if (liveFvgScore >= 0.5) patternTags.add("NEAR_FVG_ZONE")
        if (htfFvgTag.contains("У 4H FVG")) patternTags.add("INSIDE_4H_FVG")
        else if (htfFvgTag.contains("4H FVG→")) patternTags.add("4H_FVG_MAGNET")
        if (htfAlign > 0.25) patternTags.add("HTF_ALIGNED")
        if (!isBtc && !isHype && btcCorr >= 0.55) patternTags.add("BTC_COUPLED")
        if (useLiveBar) patternTags.add("LIVE_BAR_ENTRY")

        val indJsonObj = org.json.JSONObject().apply {
            put("rsi14", Math.round(rsi * 100.0) / 100.0)
            put("volRatio", Math.round(volRatio * 100.0) / 100.0)
            put("volDeltaPct", Math.round(deltaRatio * 10000.0) / 100.0)
            put("oiChgPct", Math.round(snap.oiChgPct * 100.0) / 100.0)
            put("oiDeltaTfPct", Math.round(tfOiDelta * 100.0) / 100.0)
            put("obImbalancePct", Math.round(snap.orderbookImbalance * 10000.0) / 100.0)
            put("aggLsRatio", Math.round(snap.aggLsRatio * 1000.0) / 1000.0)
            put("aggLsDelta", Math.round(snap.aggLsDelta * 1000.0) / 1000.0)
            put("fundingPct", Math.round(snap.fundingRate * 100000.0) / 1000.0)
            put("atrPct", Math.round(atrPct * 10000.0) / 100.0)
            put("spreadPct", Math.round(snap.spotFuturesSpreadPct * 1000.0) / 1000.0)
            put("maxDivPct", Math.round(snap.maxDivergencePct * 1000.0) / 1000.0)
            put("btcCorr", Math.round(btcCorr * 100.0) / 100.0)
            put("btc1hBias", Math.round(btcBias * 100.0) / 100.0)
            put("htf1hBias", Math.round(htf1hBias * 100.0) / 100.0)
            put("htf4hBias", Math.round(htf4hBias * 100.0) / 100.0)
            put("htf1dBias", Math.round(htf1dBias * 100.0) / 100.0)
            put("htfAlign", Math.round(htfAlign * 100.0) / 100.0)
            put("entry3mBias", Math.round(entry3mBias * 100.0) / 100.0)
            put("aiProbPct", Math.round(nnProb * 1000.0) / 10.0)
            put("quantScore", finalScore.coerceAtMost(99))
            put("exchangesOnline", snap.exchangesOnline)
            put("newsSentiment", Math.round(effectiveNewsSent * 100.0) / 100.0)
            put("newsMode", intel.reactionMode)
            put("fng", intel.fearGreedIndex)
            put("session", sessionName)
            put("note", bestCandidate.note)
        }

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
            entryCandleOpen = curr.open,
            origStopLoss = sl,
            indicatorsJson = indJsonObj.toString(),
            patterns = patternTags,
            blockReason = filterReason
        )
    }

    private fun findAllActiveFvgs(window: List<Candle>, atr: Double, maxLookback: Int = 110): List<FvgZone> {
        val result = mutableListOf<FvgZone>()
        if (window.size < 6 || atr <= 0.0) return result
        val curr = window.last()
        val startIdx = max(2, window.size - maxLookback)
        for (i in window.size - 2 downTo startIdx) {
            val c1 = window[i - 2]
            val c3 = window[i]
            if (c3.low > c1.high && (c3.low - c1.high) >= atr * 0.25) {
                var broken = false
                for (k in i + 1 until window.size - 1) {
                    if (window[k].close < c1.high) { broken = true; break }
                }
                if (!broken && curr.close >= c1.high * 0.994) {
                    result.add(FvgZone("LONG", c1.high, c3.low, (c1.high + c3.low) * 0.5))
                }
            }
            if (c3.high < c1.low && (c1.low - c3.high) >= atr * 0.25) {
                var broken = false
                for (k in i + 1 until window.size - 1) {
                    if (window[k].close > c1.low) { broken = true; break }
                }
                if (!broken && curr.close <= c1.low * 1.006) {
                    result.add(FvgZone("SHORT", c3.high, c1.low, (c3.high + c1.low) * 0.5))
                }
            }
            if (result.size >= 10) break
        }
        return result
    }

    private fun findNearestFvg(window: List<Candle>, atr: Double): Pair<FvgZone?, FvgZone?> {
        val all = findAllActiveFvgs(window, atr, 110)
        return Pair(all.firstOrNull { it.dir == "LONG" }, all.firstOrNull { it.dir == "SHORT" })
    }

    private fun calcMacdHistPair(closes: List<Double>): Pair<Double, Double> {
        if (closes.size < 30) return Pair(0.0, 0.0)
        val k12 = 2.0 / 13.0; val k26 = 2.0 / 27.0; val k9 = 2.0 / 10.0
        var e12 = closes[0]; var e26 = closes[0]
        var sig = 0.0; var histPrev = 0.0; var histCur = 0.0
        for (i in 1 until closes.size) {
            e12 = closes[i] * k12 + e12 * (1.0 - k12)
            e26 = closes[i] * k26 + e26 * (1.0 - k26)
            val m = e12 - e26
            sig = if (i == 1) m else m * k9 + sig * (1.0 - k9)
            histPrev = histCur
            histCur = m - sig
        }
        return Pair(histCur, histPrev)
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
        tf: String = "15m",
        fundingRate: Double = 0.0
    ): List<CandidateSetup> {
        val list = mutableListOf<CandidateSetup>()
        if (window.size < 25) return list
        val curr = window.last()
        val prev = window[window.size - 2]
        val prev2 = window[window.size - 3]
        val avgVol = window.dropLast(1).takeLast(20).map { it.volume }.average()
        val avgVol10 = window.dropLast(1).takeLast(10).map { it.volume }.average()
        val volRatio = if (avgVol > 0.0) curr.volume / avgVol else 1.0
        val volRatio10 = if (avgVol10 > 0.0) curr.volume / avgVol10 else 1.0
        val deltaRatio = if (curr.volume > 0.0) ((2.0 * curr.takerBuyVol - curr.volume) / curr.volume) else 0.0
        val prevDeltaRatio = if (prev.volume > 0.0) ((2.0 * prev.takerBuyVol - prev.volume) / prev.volume) else 0.0
        val rsi = calcRsi(window, 14)
        val closes = window.map { it.close }
        val ema10 = calcEma(closes, 10)
        val ema20 = calcEma(closes, 20)
        val ema50 = calcEma(closes, 50)
        val (macdCur, macdPrev) = calcMacdHistPair(closes)
        val macdRising = macdCur > macdPrev
        val macdFalling = macdCur < macdPrev

        // Kaufman Efficiency Ratio (ER)
        var pathSum = 0.0
        for (k in window.size - 14 until window.size) pathSum += abs(window[k].close - window[k - 1].close)
        val er14 = if (pathSum > 1e-9) abs(curr.close - window[window.size - 15].close) / pathSum else 0.0

        // Детектор стиснення Bollinger Band Squeeze за останні 12 свічок (SOL 1h кейс!)
        val prevCloses20 = window.dropLast(1).takeLast(20).map { it.close }
        val mean20 = prevCloses20.average()
        val std20 = kotlin.math.sqrt(prevCloses20.map { (it - mean20) * (it - mean20) }.average())
        val recentSqueeze = atr > 0.0 && (2.0 * std20) <= (atr * 1.85)

        val rng = max(1e-9, curr.high - curr.low)
        val bodyPct = abs(curr.close - curr.open) / rng
        val upperWick = (curr.high - max(curr.open, curr.close)) / rng
        val lowerWick = (min(curr.open, curr.close) - curr.low) / rng

        // АНТИ-ПАСТКА XRP 15m: на зливі одночасно росте OI + стрибає L/S + червона дельта -> натовп ловить ножі!
        val knifeLongTrap = (prev.close < prev.open && prevDeltaRatio <= -0.10 && oiChgPct >= 0.15 && aggLsDelta >= 0.020) &&
            !(deltaRatio >= 0.18 && (curr.close > prev.open || lowerWick >= 0.42))
        val knifeShortTrap = (prev.close > prev.open && prevDeltaRatio >= 0.10 && oiChgPct >= 0.15 && aggLsDelta <= -0.020) &&
            !(deltaRatio <= -0.18 && (curr.close < prev.open || upperWick >= 0.42))

        // АНТИ-ПЕРЕГРІВ FUNDING + ШОРТ-СКВІЗ БЕЗ ПАЛИВА
        val fundingOverheatLong = fundingRate >= 0.00035 && deltaRatio < 0.10
        val fundingOverheatShort = fundingRate <= -0.00035 && deltaRatio > -0.10
        val squeezeExhaustLong = oiChgPct <= -0.20 && curr.close > curr.open && rsi > 55.0
        val squeezeExhaustShort = oiChgPct <= -0.20 && curr.close < curr.open && rsi < 45.0

        // АНТИ-FOMO фільтр (пом'якшено при чистому виході зі стиснення BB Squeeze!)
        val distEma20Atr = abs(curr.close - ema20) / atr
        val maxDistAtr = if (recentSqueeze) 2.75 else 2.25
        val fomoLong = fundingOverheatLong || rsi > 73.0 || (curr.close > ema20 && distEma20Atr > maxDistAtr) ||
            (!recentSqueeze && curr.close > curr.open && prev.close > prev.open && prev2.close > prev2.open && distEma20Atr > 1.75)
        val fomoShort = fundingOverheatShort || rsi < 27.0 || (curr.close < ema20 && distEma20Atr > maxDistAtr) ||
            (!recentSqueeze && curr.close < curr.open && prev.close < prev.open && prev2.close < prev2.open && distEma20Atr > 1.75)

        // Локальний боковик за 14 свічок + очищений від 1 старого викиду (щоб старий хвіст 58.54 не ламав свіжий закол!)
        val boxSlice = window.dropLast(1).takeLast(14)
        val sortedLows = boxSlice.map { it.low }.sorted()
        val sortedHighs = boxSlice.map { it.high }.sortedDescending()
        val boxLow = if (sortedLows.size >= 4 && (sortedLows[1] - sortedLows[0]) > atr * 0.9) sortedLows[1] else sortedLows.first()
        val boxHigh = if (sortedHighs.size >= 4 && (sortedHighs[0] - sortedHighs[1]) > atr * 0.9) sortedHighs[1] else sortedHighs.first()
        val boxWidthAtr = if (atr > 0.0) (boxHigh - boxLow) / atr else 4.0
        val validBox = boxWidthAtr in 1.5..6.5

        // Додаткові індикатори v1.30: Session VWAP (24 свічки) + EMA9/EMA21 + 3-свічковий CVD
        val vwapSlice = window.takeLast(24)
        var pvSum = 0.0; var vSum = 0.0
        for (vb in vwapSlice) {
            val typP = (vb.high + vb.low + vb.close) / 3.0
            pvSum += typP * vb.volume
            vSum += vb.volume
        }
        val vwap24 = if (vSum > 1e-9) pvSum / vSum else ema20
        val ema9 = calcEma(closes, 9)
        val ema21 = calcEma(closes, 21)
        val cvd3 = window.takeLast(3).sumOf { b -> if (b.volume > 0.0) (2.0 * b.takerBuyVol - b.volume) / b.volume else 0.0 } / 3.0

        // 1. НОВА СТРАТЕГІЯ v1.30 «EMA9/21 + VWAP ТРЕНД (ER + CVD)» — ЗАМІНИЛА ЗБИТКОВИЙ TRAPPED_SWEEP (8.7% WR)!
        // Працює виключно ЗА трендом (EMA9/EMA21/EMA50 + ціна по правильний бік VWAP + Kaufman ER >= 0.24 + 3-свічковий CVD)
        if (er14 >= 0.24) {
            val trendStackLong = ema9 > ema21 && ema21 > ema50 && curr.close > vwap24 && htf1hBias >= 0.12
            val trendStackShort = ema9 < ema21 && ema21 < ema50 && curr.close < vwap24 && htf1hBias <= -0.12
            val pullbackTouchLong = min(curr.low, prev.low) <= max(ema9, vwap24) + atr * 0.25 &&
                min(curr.low, prev.low) >= ema50 - atr * 0.15 && curr.close > ema9 && curr.close > curr.open && bodyPct >= 0.40 && upperWick < 0.30
            val pullbackTouchShort = max(curr.high, prev.high) >= min(ema9, vwap24) - atr * 0.25 &&
                max(curr.high, prev.high) <= ema50 + atr * 0.15 && curr.close < ema9 && curr.close < curr.open && bodyPct >= 0.40 && lowerWick < 0.30

            if (!fomoLong && !knifeLongTrap && !squeezeExhaustLong && trendStackLong && pullbackTouchLong &&
                macdCur >= 0.0 && macdRising && deltaRatio >= 0.12 && cvd3 >= 0.05 && (volRatio10 >= 1.05 || oiChgPct >= 0.08) && rsi in 46.0..69.0
            ) {
                val cSl = min(min(curr.low, prev.low), ema21) - atr * 0.30
                list.add(CandidateSetup(
                    StrategyType.TRAPPED_SWEEP, "LONG", 90,
                    customSl = cSl,
                    note = "EMA9/21+VWAP Тренд • ER ${"%.2f".format(er14)} • CVD ${"%+.0f".format(cvd3 * 100)}%"
                ))
            }
            if (!fomoShort && !knifeShortTrap && !squeezeExhaustShort && trendStackShort && pullbackTouchShort &&
                macdCur <= 0.0 && macdFalling && deltaRatio <= -0.12 && cvd3 <= -0.05 && (volRatio10 >= 1.05 || oiChgPct >= 0.08) && rsi in 31.0..54.0
            ) {
                val cSl = max(max(curr.high, prev.high), ema21) + atr * 0.30
                list.add(CandidateSetup(
                    StrategyType.TRAPPED_SWEEP, "SHORT", 90,
                    customSl = cSl,
                    note = "EMA9/21+VWAP Тренд • ER ${"%.2f".format(er14)} • CVD ${"%+.0f".format(cvd3 * 100)}%"
                ))
            }
        }

        // 2. СТРАТЕГІЯ «ПРОБІЙ БОКОВИКА + BB SQUEEZE + ПРОДОВЖЕННЯ НА OIΔ/VOLΔ» (SOL 1h + BTC 15m 10:30!)
        val minEr = if (recentSqueeze) 0.16 else 0.20
        if (validBox && er14 >= minEr) {
            val isBreak1or2Up = (curr.close > boxHigh && prev.close <= boxHigh) ||
                (curr.close > boxHigh && prev.close > boxHigh && prev2.close <= boxHigh && curr.close > prev.close)
            val isBreak1or2Dn = (curr.close < boxLow && prev.close >= boxLow) ||
                (curr.close < boxLow && prev.close < boxLow && prev2.close >= boxLow && curr.close < prev.close)

            val flowOkLong = (deltaRatio >= 0.14 && (volRatio >= 1.20 || volRatio10 >= 1.25)) &&
                (oiChgPct >= 0.12 || aggLsDelta >= 0.025 || obImbalance >= 0.12 || (recentSqueeze && macdRising))
            val flowOkShort = (deltaRatio <= -0.14 && (volRatio >= 1.20 || volRatio10 >= 1.25)) &&
                (oiChgPct >= 0.12 || aggLsDelta <= -0.025 || obImbalance <= -0.12 || (recentSqueeze && macdFalling))

            if (!fomoLong && !squeezeExhaustLong && isBreak1or2Up && curr.close > curr.open && bodyPct >= 0.50 && upperWick < 0.28 &&
                flowOkLong && curr.close > ema20 && curr.close > ema50 && rsi in 50.0..72.0
            ) {
                list.add(CandidateSetup(
                    StrategyType.RANGE_BREAK_TRAP, "LONG", if (recentSqueeze) 88 else 86,
                    note = if (recentSqueeze) "BB Squeeze + MACD пробій" else "Пробій + VolΔ/OIΔ"
                ))
            }
            if (!fomoShort && !squeezeExhaustShort && isBreak1or2Dn && curr.close < curr.open && bodyPct >= 0.50 && lowerWick < 0.28 &&
                flowOkShort && curr.close < ema20 && curr.close < ema50 && rsi in 28.0..50.0
            ) {
                list.add(CandidateSetup(
                    StrategyType.RANGE_BREAK_TRAP, "SHORT", if (recentSqueeze) 88 else 86,
                    note = if (recentSqueeze) "BB Squeeze + MACD пробій" else "Пробій + VolΔ/OIΔ"
                ))
            }
        }

        // 2B. ПРОДОВЖЕННЯ ПІСЛЯ ВІДКАТУ ДО EMA10/EMA20 НА OI DELTA + VOLUME DELTA (BTC 15m 10:30 кейс!)
        if (tf != "5m") {
            val healthyFundLong = fundingRate <= 0.00025
            val healthyFundShort = fundingRate >= -0.00025
            val pullLong = ema10 > ema20 && ema20 > ema50 && macdCur > 0.0 && macdRising &&
                min(curr.low, prev.low) <= ema10 + atr * 0.25 && min(curr.low, prev.low) >= ema50 - atr * 0.20 &&
                curr.close > ema10 && curr.close > curr.open && bodyPct >= 0.42
            val pullShort = ema10 < ema20 && ema20 < ema50 && macdCur < 0.0 && macdFalling &&
                max(curr.high, prev.high) >= ema10 - atr * 0.25 && max(curr.high, prev.high) <= ema50 + atr * 0.20 &&
                curr.close < ema10 && curr.close < curr.open && bodyPct >= 0.42

            if (!fomoLong && !knifeLongTrap && !squeezeExhaustLong && pullLong && healthyFundLong &&
                volRatio10 >= 1.15 && deltaRatio >= 0.14 && oiChgPct >= 0.12
            ) {
                list.add(CandidateSetup(
                    StrategyType.RANGE_BREAK_TRAP, "LONG", 89,
                    note = "Продовження EMA10 + OIΔ+${"%.2f".format(oiChgPct)}% + VolΔ"
                ))
            }
            if (!fomoShort && !knifeShortTrap && !squeezeExhaustShort && pullShort && healthyFundShort &&
                volRatio10 >= 1.15 && deltaRatio <= -0.14 && oiChgPct >= 0.12
            ) {
                list.add(CandidateSetup(
                    StrategyType.RANGE_BREAK_TRAP, "SHORT", 89,
                    note = "Продовження EMA10 + OIΔ+${"%.2f".format(oiChgPct)}% + VolΔ"
                ))
            }
        }

        // 3. СТРАТЕГІЯ «FVG-ВІДКАТ + ПОТІК» (глибина занурення >=40% зони + VolΔ >=12% + реальний приріст OIΔ або дисбаланс стакана)
        val allFvgs = findAllActiveFvgs(window, atr, 110)
        val tappedBullFvg = allFvgs.firstOrNull { z ->
            z.dir == "LONG" &&
                min(curr.low, prev.low) <= z.high - (z.high - z.low) * 0.40 &&
                curr.close >= z.low && curr.close <= z.high + atr * 0.25
        }
        val tappedBearFvg = allFvgs.firstOrNull { z ->
            z.dir == "SHORT" &&
                max(curr.high, prev.high) >= z.low + (z.high - z.low) * 0.40 &&
                curr.close <= z.high && curr.close >= z.low - atr * 0.25
        }

        val fvgReactLong = (curr.close > curr.open && bodyPct >= 0.34 || lowerWick >= 0.38) &&
            deltaRatio >= 0.12 && (volRatio >= 0.85 || curr.volume > prev.volume) &&
            (oiChgPct >= 0.05 || obImbalance >= 0.10) && macdCur >= -0.05
        val fvgReactShort = (curr.close < curr.open && bodyPct >= 0.34 || upperWick >= 0.38) &&
            deltaRatio <= -0.12 && (volRatio >= 0.85 || curr.volume > prev.volume) &&
            (oiChgPct >= 0.05 || obImbalance <= -0.10) && macdCur <= 0.05

        if (!fomoLong && !knifeLongTrap && tappedBullFvg != null && fvgReactLong) {
            val nearEma = abs(tappedBullFvg.eq - ema10) <= atr * 0.9 || abs(tappedBullFvg.eq - ema20) <= atr * 0.9
            val cSl = min(tappedBullFvg.low, min(curr.low, prev.low)) - atr * 0.25
            list.add(CandidateSetup(
                StrategyType.FVG_IMBALANCE, "LONG", if (nearEma) 90 else 87,
                customSl = cSl,
                note = "FVG відкат (${"%.2f".format(tappedBullFvg.eq)})${if (nearEma) " + EMA" else ""}"
            ))
        }
        if (!fomoShort && !knifeShortTrap && tappedBearFvg != null && fvgReactShort) {
            val nearEma = abs(tappedBearFvg.eq - ema10) <= atr * 0.9 || abs(tappedBearFvg.eq - ema20) <= atr * 0.9
            val cSl = max(tappedBearFvg.high, max(curr.high, prev.high)) + atr * 0.25
            list.add(CandidateSetup(
                StrategyType.FVG_IMBALANCE, "SHORT", if (nearEma) 90 else 87,
                customSl = cSl,
                note = "FVG відкат (${"%.2f".format(tappedBearFvg.eq)})${if (nearEma) " + EMA" else ""}"
            ))
        }

        // 4. СТРАТЕГІЯ «БОКОВИК: BOS ЗА МЕЖУ + 2 СВІЧКИ РОЗВОРОТУ»
        if (window.size >= 24) {
            val c1 = prev
            val c2 = curr
            val isLong2c = c1.close > c1.open && c2.close > c2.open && c2.close > c1.close
            val isShort2c = c1.close < c1.open && c2.close < c2.open && c2.close < c1.close

            if (er14 >= 0.22 && ((isLong2c && !fomoLong && !knifeLongTrap) || (isShort2c && !fomoShort && !knifeShortTrap))) {
                var best2c: CandidateSetup? = null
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

                    val boxDrift = abs(preBox.last().close - preBox.first().close) / rWidth
                    if (boxDrift > 0.85) continue

                    val devBars = window.subList(boxEndEx, window.size)
                    val devVolMax = devBars.maxOf { it.volume }
                    val devVolRatio = if (avgVol > 0.0) devVolMax / avgVol else 1.0
                    if (devVolRatio < 1.25) continue

                    if (isLong2c) {
                        val barsOutside = devBars.count { it.low < rLow && (it.open < rLow || it.close < rLow) }
                        val bosClosedOutside = devBars.dropLast(1).any { it.close < rLow }
                        val devLow = devBars.minOf { it.low }
                        val devDepthAtr = (rLow - devLow) / atr
                        val lastRedBreak = devBars.dropLast(2).lastOrNull { it.close < it.open && it.close < rLow }
                        val c1FromOutside = c1.open < rLow || c1.low < rLow
                        val chochConfirm = lastRedBreak == null || c2.close >= lastRedBreak.open || c2.close > rLow
                        val posInBox = (c2.close - rLow) / rWidth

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
                        val barsOutside = devBars.count { it.high > rHigh && (it.open > rHigh || it.close > rHigh) }
                        val bosClosedOutside = devBars.dropLast(1).any { it.close > rHigh }
                        val devHigh = devBars.maxOf { it.high }
                        val devDepthAtr = (devHigh - rHigh) / atr
                        val lastGreenBreak = devBars.dropLast(2).lastOrNull { it.close > it.open && it.close > rHigh }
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

        // На 5m фільтруємо шум: залишаємо точні бокові та FVG-ретести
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
