package com.liqradar.v30

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class MonitorService : Service() {

    companion object {
        const val ACTION_NEW_SIGNAL = "com.liqradar.v30.ACTION_NEW_SIGNAL"
        const val ACTION_RELOAD_AI = "com.liqradar.v30.ACTION_RELOAD_AI"
        const val ACTION_RUN_SYNTH_TRAIN = "com.liqradar.v30.ACTION_RUN_SYNTH_TRAIN"
        const val ACTION_SYNTH_TRAIN_DONE = "com.liqradar.v30.ACTION_SYNTH_TRAIN_DONE"
        const val ACTION_CLEAR_SIGNALS = "com.liqradar.v30.ACTION_CLEAR_SIGNALS"
    }

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private lateinit var prefs: PrefsStore
    private val nn = NeuralNet()
    private val profiler = StrategyProfiler()
    private data class ShadowTrack(
        val id: String,
        val symbol: String,
        val tf: String,
        val direction: String,
        val entry: Double,
        val origSl: Double,
        val tp1: Double,
        val createdAtMs: Long,
        var mfeR: Double = 0.0,
        var maeR: Double = 0.0
    )

    private val activeSignals = ConcurrentHashMap<String, TradeSignal>()
    private val activeMfeMap = ConcurrentHashMap<String, Double>()
    private val activeMaeMap = ConcurrentHashMap<String, Double>()
    private val shadowSignals = ConcurrentHashMap<String, ShadowTrack>()
    private val lastAlertTime = ConcurrentHashMap<String, Long>()
    private var lastUrgentNewsTitle: String = ""
    private var consecutiveBgLosses: Int = 0
    private var circuitBreakerUntilMs: Long = 0L
    private var weeklyPauseUntilMs: Long = 0L
    private var monthlyPauseUntilMs: Long = 0L
    private var lastHousekeepingMs: Long = 0L
    private var dailyBgDayKey: String = ""
    private var dailyBgNetR: Double = 0.0
    private var dailyLossLocked: Boolean = false
    private var dailyTakenCount: Int = 0
    private var weeklyBgWeekKey: String = ""
    private var weeklyBgNetR: Double = 0.0
    private var monthlyBgMonthKey: String = ""
    private var monthlyBgNetR: Double = 0.0
    private var riskProgStep: Int = 0

    private var reloadReceiverRegistered = false
    private val reloadAiReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_CLEAR_SIGNALS -> {
                    activeSignals.clear()
                    activeMfeMap.clear()
                    activeMaeMap.clear()
                }
                ACTION_RELOAD_AI -> {
                    scope.launch(Dispatchers.IO) {
                        nn.deserialize(prefs.neuralWeightsJson)
                        nn.deserializeMemory(prefs.neuralMemoryJson)
                        profiler.deserialize(prefs.strategyProfilerJson)
                    }
                }
                ACTION_RUN_SYNTH_TRAIN -> {
                    val count = intent.getIntExtra("count", 4800)
                    scope.launch(Dispatchers.Default) {
                        val report = SyntheticCurriculumEngine.trainCurriculum(nn, count)
                        prefs.neuralWeightsJson = nn.serialize()
                        prefs.neuralMemoryJson = nn.serializeMemory()
                        try {
                            val done = Intent(ACTION_SYNTH_TRAIN_DONE).setPackage(packageName)
                            done.putExtra("report_json", report.toString())
                            sendBroadcast(done)
                        } catch (_: Exception) {}
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = PrefsStore(this)
        createChannels()
        startForeground(1, buildNotification("Azymut 1.31 • Снайпер + Розумний ліміт (A+)", "Моніторинг 5 монет (5m / 15m / 1h / 4h) + Новини"))
        if (!reloadReceiverRegistered) {
            try {
                val aiFilter = IntentFilter().apply {
                    addAction(ACTION_RELOAD_AI)
                    addAction(ACTION_RUN_SYNTH_TRAIN)
                    addAction(ACTION_CLEAR_SIGNALS)
                }
                ContextCompat.registerReceiver(this, reloadAiReceiver, aiFilter, ContextCompat.RECEIVER_NOT_EXPORTED)
                reloadReceiverRegistered = true
            } catch (_: Exception) {}
        }
        startEngine()
    }

    private fun broadcastSignalUpdate() {
        try {
            val intent = Intent(ACTION_NEW_SIGNAL).setPackage(packageName)
            sendBroadcast(intent)
        } catch (_: Exception) {}
    }

    private fun startEngine() {
        scope.launch(Dispatchers.IO) {
            nn.deserialize(prefs.neuralWeightsJson)
            nn.deserializeMemory(prefs.neuralMemoryJson)
            profiler.deserialize(prefs.strategyProfilerJson)
            checkBgDayRollover()
            restoreDailyCountersFromAudit()
            restoreActiveSignalsFromHistory()
            restoreShadowSignalsFromAudit()

            // 1. Миттєве стартове навчання на Синтетичному Полігоні (12 контрастних сценаріїв ринку)
            if (!nn.pretrainCompleted) {
                launch(Dispatchers.Default) {
                    SyntheticCurriculumEngine.trainCurriculum(nn, 6000)
                    prefs.neuralWeightsJson = nn.serialize()
                    prefs.neuralMemoryJson = nn.serializeMemory()
                    prefs.strategyProfilerJson = profiler.serialize()
                }
            }

            // 2. Живий моніторинг усіх 5 монет і 4 бірж паралельно
            while (isActive) {
                try {
                    checkBgDayRollover()
                    val intel = NewsSentimentEngine.getIntelAsync()
                    // Авто-сповіщення при виході важливої новини, що впливає на ринок
                    val urgNews = intel.urgentAlert
                    if (urgNews != null && urgNews.title != lastUrgentNewsTitle) {
                        val lastN = lastAlertTime["URGENT_NEWS"] ?: 0L
                        if (System.currentTimeMillis() - lastN > 12 * 60 * 1000L) {
                            lastUrgentNewsTitle = urgNews.title
                            lastAlertTime["URGENT_NEWS"] = System.currentTimeMillis()
                            val coinsStr = urgNews.affectedCoins.joinToString(", ") { it.removeSuffix("USDT") }
                            val badge = when (urgNews.sentiment) {
                                "CRITICAL_FUD" -> "🔴 КРИТИЧНИЙ FUD"
                                "BULL" -> "🟢 СИЛЬНИЙ BULL"
                                else -> "🟡 МАКРО-НОВИНА"
                            }
                            notifySignal("📰 $badge ($coinsStr)", "${urgNews.title} • ${intel.reactionSummary}")
                            val tgNews = "📰 <b>$badge [$coinsStr]</b> (${urgNews.source})\n" +
                                    "${urgNews.title}\n" +
                                    "🤖 <b>Реакція ШІ:</b> ${intel.reactionSummary}"
                            ExchangeClient.sendTelegram(prefs.tgToken, prefs.tgChatId, tgNews)
                        }
                    }

                    val snapshots = coroutineScope {
                        ExchangeClient.WATCHLIST.map { symbol ->
                            async { ExchangeClient.fetchMTFSnapshotParallel(symbol) }
                        }.awaitAll().filterNotNull()
                    }

                    val btcSnap = snapshots.firstOrNull { it.symbol == "BTCUSDT" }
                    val btcBias = if (btcSnap != null) QuantEngine.calcQuickBias(btcSnap.klines1h) else 0.0

                    val statusCoins = JSONArray()
                    var needSave = false

                    for (snap in snapshots) {
                        val symbol = snap.symbol

                        // Перевірка відкритих сигналів: синхронізація ручного закриття з UI + Авто-Безубиток (+1.25R) + TP / SL / Розворот
                        for (tf in ExchangeClient.TIMEFRAMES) {
                            val sigKey = "$symbol|$tf"
                            var openSig = activeSignals[sigKey]
                            if (openSig != null) {
                                val openHistId = "BG_${openSig.symbol}_${openSig.timeframe}_${openSig.timestampMs}"
                                if (isSignalClosedInUiHistory(openHistId)) {
                                    activeSignals.remove(sigKey)
                                    activeMfeMap.remove(openHistId)
                                    activeMaeMap.remove(openHistId)
                                    continue
                                }
                                // Оновлюємо MFE / MAE та Авто-безубиток при досягненні +1.25R
                                val origRisk = kotlin.math.abs(openSig.entryPrice - openSig.origStopLoss)
                                val alreadyBe = if (openSig.direction == "LONG") (openSig.stopLoss >= openSig.entryPrice) else (openSig.stopLoss <= openSig.entryPrice)
                                if (origRisk > 0.0) {
                                    val favMove = if (openSig.direction == "LONG") (snap.consensusPrice - openSig.entryPrice) else (openSig.entryPrice - snap.consensusPrice)
                                    val curRNow = favMove / origRisk
                                    val prevMfe = activeMfeMap[openHistId] ?: 0.0
                                    val prevMae = activeMaeMap[openHistId] ?: 0.0
                                    if (curRNow > prevMfe) activeMfeMap[openHistId] = curRNow
                                    if (curRNow < prevMae) activeMaeMap[openHistId] = curRNow
                                    if (!alreadyBe && curRNow >= 0.65) {
                                        val beSl = if (openSig.direction == "LONG") openSig.entryPrice + origRisk * 0.12 else openSig.entryPrice - origRisk * 0.12
                                        openSig = openSig.copy(stopLoss = beSl)
                                        activeSignals[sigKey] = openSig
                                        prefs.updateSignalSlInHistory(openHistId, beSl)
                                        prefs.updateAuditRecord(openHistId) { rec ->
                                            rec.put("sl", beSl)
                                            rec.put("beActive", true)
                                            rec.put("mfeR", Math.round((activeMfeMap[openHistId] ?: curRNow) * 100.0) / 100.0)
                                        }
                                        // Тихий перенос у безубиток без зайвих пуш-сповіщень
                                    }
                                }
                                val isBeProtected = if (openSig.direction == "LONG") (openSig.stopLoss >= openSig.entryPrice) else (openSig.stopLoss <= openSig.entryPrice)
                                val hitTp = (openSig.direction == "LONG" && snap.consensusPrice >= openSig.takeProfit1) ||
                                        (openSig.direction == "SHORT" && snap.consensusPrice <= openSig.takeProfit1)
                                val hitSl = (openSig.direction == "LONG" && snap.consensusPrice <= openSig.stopLoss) ||
                                        (openSig.direction == "SHORT" && snap.consensusPrice >= openSig.stopLoss)
                                val revReason = QuantEngine.checkSharpReversalExit(openSig, snap, intel)

                                if (hitTp || hitSl || revReason != null) {
                                    val isBeExit = hitSl && isBeProtected
                                    val isWin = if (hitTp || isBeExit) true else if (hitSl) false else {
                                        if (openSig.direction == "LONG") snap.consensusPrice > openSig.entryPrice else snap.consensusPrice < openSig.entryPrice
                                    }
                                    val rawMovePct = if (openSig.entryPrice > 0.0) {
                                        if (openSig.direction == "LONG") ((snap.consensusPrice - openSig.entryPrice) / openSig.entryPrice) * 100.0
                                        else ((openSig.entryPrice - snap.consensusPrice) / openSig.entryPrice) * 100.0
                                    } else 0.0
                                    val netPnlPct = rawMovePct - 0.09

                                    nn.trainOnOutcome(openSig.features, if (isWin) 1.0 else 0.0, lr = 0.003, countLive = true)
                                    profiler.recordOutcome(symbol, tf, openSig.strategy, isWin)
                                    activeSignals.remove(sigKey)
                                    needSave = true
                                    val baseR = if (origRisk > 0.0) {
                                        val mv = if (openSig.direction == "LONG") (snap.consensusPrice - openSig.entryPrice) else (openSig.entryPrice - snap.consensusPrice)
                                        (mv / origRisk) - 0.08
                                    } else (if (isWin) 2.2 else -1.0)
                                    val progMult = Math.pow(1.5, riskProgStep.coerceAtMost(3).toDouble())
                                    if (hitTp) {
                                        riskProgStep = 0
                                    } else if ((hitSl && !isBeExit) || baseR <= -0.50) {
                                        riskProgStep = (riskProgStep + 1).coerceAtMost(3)
                                    }
                                    // Рахуємо денний/тижневий/місячний R у чистому базовому 1R (щоб 3.375x прогресія не блокувала цілий тиждень!)
                                    dailyBgNetR += baseR
                                    weeklyBgNetR += baseR
                                    monthlyBgNetR += baseR
                                    val nowExMs = System.currentTimeMillis()
                                    if (!dailyLossLocked && dailyBgNetR <= -4.5) {
                                        dailyLossLocked = true
                                        notifySignal("🛑 Денний стоп-ліміт (-4.5R)", "Досягнуто денний ліміт просадки — нові входи на паузі до 00:00 UTC.")
                                    }
                                    if (weeklyBgNetR <= -8.0 && nowExMs >= weeklyPauseUntilMs) {
                                        weeklyPauseUntilMs = nowExMs + 12 * 60 * 60 * 1000L
                                        weeklyBgNetR = -4.0
                                        riskProgStep = 0
                                        notifySignal("🛑 Тижнева пауза стабілізації (12 год)", "Тижнева просадка досягла -8.0R — пауза 12 год і скидання прогресії.")
                                    }
                                    if (monthlyBgNetR <= -18.0 && nowExMs >= monthlyPauseUntilMs) {
                                        monthlyPauseUntilMs = nowExMs + 24 * 60 * 60 * 1000L
                                        monthlyBgNetR = -10.0
                                        riskProgStep = 0
                                        notifySignal("🛑 Місячна пауза стабілізації (24 год)", "Місячна просадка досягла -18.0R — пауза 24 год і скидання прогресії.")
                                    }
                                    if (isWin) {
                                        consecutiveBgLosses = 0
                                    } else if ((hitSl && !isBeExit) || netPnlPct <= -0.45) {
                                        consecutiveBgLosses++
                                        if (consecutiveBgLosses >= 3) {
                                            circuitBreakerUntilMs = nowExMs + 90 * 60 * 1000L
                                            consecutiveBgLosses = 0
                                            notifySignal("🛑 Пауза ризик-щита (90 хв)", "3 стоп-лосси поспіль у фоні — очікуємо стабілізацію ринку.")
                                        }
                                    }

                                    val statusCode = when {
                                        hitTp -> "TP"
                                        isBeExit -> "BE"
                                        hitSl -> "SL"
                                        else -> "ЗАКРИТИ"
                                    }
                                    val hitResultLbl = when {
                                        hitTp -> "ЗАЙШОВ (TP)"
                                        isBeExit -> "БЕЗУБИТОК (BE)"
                                        hitSl -> "НЕ ЗАЙШОВ (SL)"
                                        isWin -> "ЗАКРИТИ (+R)"
                                        else -> "ЗАКРИТИ (-R)"
                                    }
                                    val mfeFinal = activeMfeMap.remove(openHistId) ?: baseR.coerceAtLeast(0.0)
                                    val maeFinal = activeMaeMap.remove(openHistId) ?: baseR.coerceAtMost(0.0)
                                    val durMin = ((nowExMs - openSig.timestampMs) / 60_000L).toInt().coerceAtLeast(0)
                                    prefs.updateAuditRecord(openHistId) { rec ->
                                        rec.put("status", statusCode)
                                        rec.put("hitResult", hitResultLbl)
                                        rec.put("hit", isWin)
                                        rec.put("outcomeR", Math.round(baseR * 100.0) / 100.0)
                                        rec.put("progMult", Math.round(progMult * 100.0) / 100.0)
                                        rec.put("pnlPct", Math.round(netPnlPct * 1000.0) / 1000.0)
                                        rec.put("mfeR", Math.round(mfeFinal * 100.0) / 100.0)
                                        rec.put("maeR", Math.round(maeFinal * 100.0) / 100.0)
                                        rec.put("durationMin", durMin)
                                        rec.put("closedPrice", snap.consensusPrice)
                                        rec.put("closedAt", nowExMs)
                                    }

                                    val resText = when {
                                        hitTp -> "TP ДОСЯГНУТО (ШІ замінив симуляцію реальним патерном)"
                                        isBeExit -> "БЕЗУБИТОК (+0.12R після Авто-БУ)"
                                        hitSl -> "SL (ШІ навчився на реальній помилці)"
                                        else -> "🚪 ЗАКРИТИ ПОЗИЦІЮ: $revReason"
                                    }
                                    recordExitForUi(openSig, snap.consensusPrice, statusCode, netPnlPct, resText)
                                    notifySignal("🚪 ${openSig.symbol} [$tf] ${openSig.direction} [$statusCode]", resText)
                                    if (revReason != null || hitTp || hitSl) {
                                        val exitMsg = "🚪 <b>ВИХІД [${statusCode}]: ${openSig.symbol} [$tf] ${openSig.direction}</b>\n" +
                                                "Причина: <b>$resText</b>\n" +
                                                "Вхід: ${"%.4f".format(openSig.entryPrice)} → Зараз: ${"%.4f".format(snap.consensusPrice)} (${"%+.2f".format(netPnlPct)}%)"
                                        ExchangeClient.sendTelegram(prefs.tgToken, prefs.tgChatId, exitMsg)
                                    }
                                }
                            }
                        }

                        // Очищення старих записів антиспаму (> 24 год) для стабільної роботи тижнями
                        val nowLoopMs = System.currentTimeMillis()
                        if (lastAlertTime.size > 80) {
                            lastAlertTime.entries.removeIf { nowLoopMs - it.value > 24 * 60 * 60 * 1000L }
                        }

                        // Тіньовий трекінг усіх відфільтрованих сигналів по цій монеті (перевіряємо чи зайшли б у TP1 чи SL!)
                        updateShadowTracksForSymbol(symbol, snap.consensusPrice, nowLoopMs)

                        // Етап 1: Повний скан усіх сигналів (TAKEN + SHADOW для журналу аудиту з індикаторами та патернами!)
                        val tfPriority = mapOf("4h" to 4, "1h" to 3, "15m" to 2, "5m" to 1)
                        val allCandidateSignals = QuantEngine.analyzeMultiTimeframeAll(snap, intel, nn, profiler, prefs.stopHuntEnabled, btcBias, btcSnap)
                            .sortedByDescending { tfPriority[it.timeframe] ?: 0 }

                        val riskPauseReason = when {
                            dailyLossLocked -> "Денний ліміт (-4.5R)"
                            nowLoopMs < weeklyPauseUntilMs -> "Тижнева пауза (12 год)"
                            nowLoopMs < monthlyPauseUntilMs -> "Місячна пауза (24 год)"
                            nowLoopMs < circuitBreakerUntilMs -> "Пауза 90 хв (3 SL)"
                            dailyTakenCount >= 18 -> "Розумний ліміт: добова стеля (18 угод)"
                            dailyTakenCount >= 10 && dailyBgNetR <= 0.0 -> "Розумний ліміт: >10 угод (день не в плюсі: ${"%+.2f".format(dailyBgNetR)}R)"
                            else -> ""
                        }
                        val newsCautionNow = (intel.reactionMode == "CAUTION_MACRO" || intel.fudRiskScore >= 0.55)

                        var openedThisCoin = false
                        for (sig in allCandidateSignals) {
                            var effectiveBlock = sig.blockReason
                            if (effectiveBlock.isEmpty() && riskPauseReason.isNotEmpty()) {
                                effectiveBlock = riskPauseReason
                            }
                            if (effectiveBlock.isEmpty() && (openedThisCoin || activeSignals.values.any { it.symbol == sig.symbol } || hasRecentActiveUiSignal(sig.symbol, nowLoopMs))) {
                                effectiveBlock = "1 монета = 1 угода"
                            }
                            if (effectiveBlock.isEmpty() && sig.symbol != "HYPEUSDT") {
                                val sameDirCorrCount = activeSignals.values.count { it.symbol != "HYPEUSDT" && it.direction == sig.direction }
                                if (sameDirCorrCount >= 2) effectiveBlock = "Портфель-щит (макс 2)"
                            }

                            var precomputedPlan: AiRiskPlan? = null
                            if (effectiveBlock.isEmpty()) {
                                val plan = AiRiskEngine.evaluate(
                                    depositUsd = prefs.userDepositUsd,
                                    symbol = sig.symbol,
                                    timeframe = sig.timeframe,
                                    session = AiRiskEngine.currentUtcSession(),
                                    strategyName = sig.strategy.name,
                                    entryPrice = sig.entryPrice,
                                    stopLoss = sig.stopLoss,
                                    takeProfit1 = sig.takeProfit1,
                                    aiProb = sig.neuralProb,
                                    quantScore = sig.quantScore,
                                    stratHistWinRate = sig.stratHistWinRate,
                                    consecLosses = consecutiveBgLosses,
                                    dailyNetR = dailyBgNetR,
                                    activeOpenCount = activeSignals.size,
                                    newsCaution = newsCautionNow
                                )
                                precomputedPlan = plan
                                // РОЗУМНИЙ ЛІМІТ v1.31: після 10 угод у плюсовий день пропускаємо виключно топові сетапи класу A+!
                                if (dailyTakenCount >= 10 && plan.grade != "A+") {
                                    effectiveBlock = "Розумний ліміт (>10 угод: потрібен A+, є ${plan.grade})"
                                }
                            }

                            val sigKey = "${sig.symbol}|${sig.timeframe}|${sig.strategy.name}"
                            val coinCoolKey = "COIN|${sig.symbol}|${sig.direction}"
                            val lastTime = lastAlertTime[sigKey] ?: 0L
                            val lastCoinTime = lastAlertTime[coinCoolKey] ?: 0L
                            val cooldownMs = when (sig.timeframe) { "5m" -> 20 * 60 * 1000L; "15m" -> 35 * 60 * 1000L; "1h" -> 75 * 60 * 1000L; else -> 180 * 60 * 1000L }

                            if (effectiveBlock.isEmpty()) {
                                if (nowLoopMs - lastTime > cooldownMs && nowLoopMs - lastCoinTime > 12 * 60 * 1000L) {
                                    activeSignals["${sig.symbol}|${sig.timeframe}"] = sig
                                    lastAlertTime[sigKey] = nowLoopMs
                                    lastAlertTime[coinCoolKey] = nowLoopMs
                                    openedThisCoin = true
                                    dailyTakenCount++
                                    val confPct = (sig.neuralProb * 100.0).toInt().coerceIn(5, 99)
                                    val colorName = when {
                                        confPct >= 72 -> "green"
                                        confPct >= 50 -> "yellow"
                                        else -> "red"
                                    }
                                    val colorDot = when (colorName) {
                                        "green" -> "🟢"
                                        "yellow" -> "🟡"
                                        else -> "🔴"
                                    }
                                    val openAuditId = "BG_${sig.symbol}_${sig.timeframe}_${sig.timestampMs}"
                                    activeMfeMap[openAuditId] = 0.0
                                    activeMaeMap[openAuditId] = 0.0
                                    val riskPlan = precomputedPlan ?: AiRiskEngine.evaluate(
                                        depositUsd = prefs.userDepositUsd,
                                        symbol = sig.symbol,
                                        timeframe = sig.timeframe,
                                        session = AiRiskEngine.currentUtcSession(),
                                        strategyName = sig.strategy.name,
                                        entryPrice = sig.entryPrice,
                                        stopLoss = sig.stopLoss,
                                        takeProfit1 = sig.takeProfit1,
                                        aiProb = sig.neuralProb,
                                        quantScore = sig.quantScore,
                                        stratHistWinRate = sig.stratHistWinRate,
                                        consecLosses = consecutiveBgLosses,
                                        dailyNetR = dailyBgNetR,
                                        activeOpenCount = (activeSignals.size - 1).coerceAtLeast(0),
                                        newsCaution = newsCautionNow
                                    )
                                    recordAuditEntry(openAuditId, sig, taken = true, blockReason = "", riskPlan = riskPlan)
                                    recordSignalForUi(sig, confPct, colorName, riskPlan)
                                    val msg = "$colorDot <b>${sig.symbol} [${sig.timeframe}] ${sig.direction} — ${confPct}% [Клас ${riskPlan.grade}]</b>\n" +
                                            "Стратегія: ${sig.strategy.displayName}\n" +
                                            "Вхід: ${"%.4f".format(sig.entryPrice)} (${sig.exchangesOnline}/4 біржі)\n" +
                                            "SL: ${"%.4f".format(sig.stopLoss)} | TP1: ${"%.4f".format(sig.takeProfit1)} | TP2: ${"%.4f".format(sig.takeProfit2)}\n" +
                                            "💰 <b>ШІ Ризик-План (Деп $${"%.0f".format(riskPlan.depositUsd)}):</b>\n" +
                                            "💵 Ставити (Маржа): <b>$${"%.2f".format(riskPlan.marginUsd)}</b> (${"%.0f".format(riskPlan.marginPctOfDeposit)}%) | Плече: <b>${riskPlan.leverage}x</b>\n" +
                                            "📦 Позиція: $${"%.0f".format(riskPlan.notionalUsd)} | Ризик: -$${"%.2f".format(riskPlan.riskUsd)} (${"%.2f".format(riskPlan.riskPct)}%) | TP1: +$${"%.2f".format(riskPlan.potentialProfitUsd)}\n" +
                                            "🛡️ ${riskPlan.summary}"
                                    notifySignal(
                                        "$colorDot ${sig.symbol} [${sig.timeframe}] ${sig.direction} • Ставити $${"%.2f".format(riskPlan.marginUsd)} (${riskPlan.leverage}x)",
                                        "Клас ${riskPlan.grade} | Ризик $${"%.2f".format(riskPlan.riskUsd)} (${"%.1f".format(riskPlan.riskPct)}%) • ${sig.strategy.displayName}"
                                    )
                                    ExchangeClient.sendTelegram(prefs.tgToken, prefs.tgChatId, msg)
                                }
                            } else {
                                // Записуємо відфільтрований сигнал у тіньовий аудит (з кулдауном на сетап, без спаму пушами!)
                                val shKey = "SHADOW|${sig.symbol}|${sig.timeframe}|${sig.direction}|${sig.strategy.name}"
                                val lastSh = lastAlertTime[shKey] ?: 0L
                                if (nowLoopMs - lastSh > cooldownMs && shadowSignals.size < 120) {
                                    lastAlertTime[shKey] = nowLoopMs
                                    val shId = "SH_${sig.symbol}_${sig.timeframe}_${sig.timestampMs}"
                                    shadowSignals[shId] = ShadowTrack(
                                        id = shId, symbol = sig.symbol, tf = sig.timeframe,
                                        direction = sig.direction, entry = sig.entryPrice,
                                        origSl = sig.origStopLoss, tp1 = sig.takeProfit1,
                                        createdAtMs = sig.timestampMs
                                    )
                                    recordAuditEntry(shId, sig, taken = false, blockReason = effectiveBlock, riskPlan = precomputedPlan)
                                }
                            }
                        }

                        // Етап 2 (підготовки FVG) вимкнено у v1.30 — нуль зайвих сповіщень!

                        val activeDir = activeSignals["$symbol|5m"]?.direction
                            ?: activeSignals["$symbol|15m"]?.direction
                            ?: activeSignals["$symbol|1h"]?.direction
                            ?: activeSignals["$symbol|4h"]?.direction
                            ?: "SCAN"

                        val cObj = JSONObject()
                        cObj.put("symbol", symbol)
                        cObj.put("price", snap.consensusPrice)
                        cObj.put("exchanges", snap.exchangesOnline)
                        cObj.put("spread", snap.spotFuturesSpreadPct)
                        cObj.put("funding", snap.fundingRate * 100.0)
                        cObj.put("active", activeDir)
                        statusCoins.put(cObj)
                    }

                    val nowHk = System.currentTimeMillis()
                    if (nowHk - lastHousekeepingMs >= 6 * 60 * 60 * 1000L) {
                        lastHousekeepingMs = nowHk
                        lastAlertTime.entries.removeIf { nowHk - it.value > 24 * 60 * 60 * 1000L }
                        needSave = true
                    }
                    if (needSave) {
                        prefs.neuralWeightsJson = nn.serialize()
                        prefs.neuralMemoryJson = nn.serializeMemory()
                        prefs.strategyProfilerJson = profiler.serialize()
                    }

                    val st = JSONObject()
                    st.put("samples", nn.totalSamplesTrained)
                    st.put("simSamples", nn.simSamplesTrained)
                    st.put("realSamples", nn.realSamplesTrained)
                    st.put("memoryTotal", nn.getMemoryCount())
                    st.put("memoryReal", nn.getRealMemoryCount())
                    st.put("memorySim", nn.getSimMemoryCount())
                    st.put("realSharePct", nn.getRealSharePct())
                    st.put("wins", nn.wins)
                    st.put("losses", nn.losses)
                    st.put("winrate", nn.getWinRate())
                    st.put("fng", intel.fearGreedIndex)
                    st.put("fudRisk", intel.fudRiskScore)
                    st.put("macro", intel.macroSentiment)
                    st.put("newsMode", intel.reactionMode)
                    st.put("newsSummary", intel.reactionSummary)
                    st.put("stopHunt", prefs.stopHuntEnabled)
                    st.put("userDepositUsd", prefs.userDepositUsd)
                    st.put("aiRiskAuto", prefs.aiRiskAutoEnabled)
                    st.put("dailyBgNetR", Math.round(dailyBgNetR * 100.0) / 100.0)
                    st.put("dailyTakenCount", dailyTakenCount)
                    val smartMode = when {
                        dailyLossLocked -> "LOCKED_DD"
                        dailyTakenCount >= 18 -> "HARD_CAP_18"
                        dailyTakenCount >= 10 && dailyBgNetR > 0.0 -> "BONUS_A_PLUS"
                        dailyTakenCount >= 10 -> "PAUSED_NEG_DAY"
                        else -> "NORMAL"
                    }
                    st.put("smartLimitMode", smartMode)
                    st.put("weeklyBgNetR", Math.round(weeklyBgNetR * 100.0) / 100.0)
                    st.put("monthlyBgNetR", Math.round(monthlyBgNetR * 100.0) / 100.0)
                    st.put("coins", statusCoins)
                    prefs.lastStatusJson = st.toString()

                } catch (_: Exception) {
                }
                delay(6_000L)
            }
        }
    }

    private fun recordAuditEntry(auditId: String, sig: TradeSignal, taken: Boolean, blockReason: String, riskPlan: AiRiskPlan? = null) {
        try {
            val utcFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }
            val indObj = try { JSONObject(sig.indicatorsJson) } catch (_: Exception) { JSONObject() }
            val patArr = JSONArray()
            for (p in sig.patterns) patArr.put(p)
            val rec = JSONObject().apply {
                put("id", auditId)
                put("ts", sig.timestampMs)
                put("timeUtc", utcFmt.format(Date(sig.timestampMs)))
                put("symbol", sig.symbol)
                put("tf", sig.timeframe)
                put("dir", sig.direction)
                put("strategy", sig.strategy.name)
                put("strategyName", sig.strategy.displayName)
                put("taken", taken)
                put("blockReason", blockReason)
                put("source", "BG")
                put("entry", sig.entryPrice)
                put("origSl", sig.origStopLoss)
                put("sl", sig.stopLoss)
                put("tp1", sig.takeProfit1)
                put("tp2", sig.takeProfit2)
                put("beActive", false)
                put("status", "ACTIVE")
                put("hitResult", "АКТИВНИЙ")
                put("hit", JSONObject.NULL)
                put("outcomeR", 0.0)
                put("pnlPct", 0.0)
                put("mfeR", 0.0)
                put("maeR", 0.0)
                put("durationMin", 0)
                put("closedPrice", 0.0)
                put("closedAt", 0L)
                put("reason", sig.htfSummary)
                put("patterns", patArr)
                put("indicators", indObj)
                if (riskPlan != null) put("aiRisk", riskPlan.toJson())
            }
            prefs.appendAuditRecord(rec)
        } catch (_: Exception) {}
    }

    private fun updateShadowTracksForSymbol(symbol: String, curPrice: Double, nowMs: Long) {
        if (curPrice <= 0.0 || shadowSignals.isEmpty()) return
        val toRemove = mutableListOf<String>()
        for ((shId, sh) in shadowSignals) {
            if (sh.symbol != symbol) continue
            val origRisk = kotlin.math.abs(sh.entry - sh.origSl)
            val curR = if (origRisk > 0.0) {
                val mv = if (sh.direction == "LONG") (curPrice - sh.entry) else (sh.entry - curPrice)
                mv / origRisk
            } else 0.0
            if (curR > sh.mfeR) sh.mfeR = curR
            if (curR < sh.maeR) sh.maeR = curR

            val hitTp = (sh.direction == "LONG" && curPrice >= sh.tp1) || (sh.direction == "SHORT" && curPrice <= sh.tp1)
            val hitSl = (sh.direction == "LONG" && curPrice <= sh.origSl) || (sh.direction == "SHORT" && curPrice >= sh.origSl)
            val maxShMs = if (sh.tf == "5m" || sh.tf == "15m") 12 * 60 * 60 * 1000L else 36 * 60 * 60 * 1000L
            val expired = (nowMs - sh.createdAtMs) >= maxShMs

            if (hitTp || hitSl || expired) {
                val rawMovePct = if (sh.entry > 0.0) {
                    if (sh.direction == "LONG") ((curPrice - sh.entry) / sh.entry) * 100.0
                    else ((sh.entry - curPrice) / sh.entry) * 100.0
                } else 0.0
                val netPnlPct = rawMovePct - 0.09
                val tpR = if (origRisk > 0.0) kotlin.math.abs(sh.tp1 - sh.entry) / origRisk else 1.20
                val outR = when {
                    hitTp -> tpR - 0.08
                    hitSl -> -1.08
                    else -> curR - 0.08
                }
                val hitBool = hitTp || (!hitSl && outR > 0.25)
                val statusLbl = when {
                    hitTp -> "TP"
                    hitSl -> "SL"
                    else -> "ТАЙМ-АУТ"
                }
                val hitResLbl = when {
                    hitTp -> "ЗАЙШОВ (TP)"
                    hitSl -> "НЕ ЗАЙШОВ (SL)"
                    hitBool -> "ТАЙМ-АУТ (+R)"
                    else -> "ТАЙМ-АУТ (-R)"
                }
                val durMin = ((nowMs - sh.createdAtMs) / 60_000L).toInt().coerceAtLeast(0)
                prefs.updateAuditRecord(shId) { rec ->
                    rec.put("status", statusLbl)
                    rec.put("hitResult", hitResLbl)
                    rec.put("hit", hitBool)
                    rec.put("outcomeR", Math.round(outR * 100.0) / 100.0)
                    rec.put("pnlPct", Math.round(netPnlPct * 1000.0) / 1000.0)
                    rec.put("mfeR", Math.round(sh.mfeR * 100.0) / 100.0)
                    rec.put("maeR", Math.round(sh.maeR * 100.0) / 100.0)
                    rec.put("durationMin", durMin)
                    rec.put("closedPrice", curPrice)
                    rec.put("closedAt", nowMs)
                }
                toRemove.add(shId)
            }
        }
        for (id in toRemove) shadowSignals.remove(id)
    }

    private fun restoreDailyCountersFromAudit() {
        try {
            if (dailyBgDayKey.isBlank()) checkBgDayRollover()
            val arr = JSONArray(prefs.auditLogJson)
            var cnt = 0
            var netR = 0.0
            for (i in 0 until arr.length()) {
                val it = arr.getJSONObject(i)
                if (!it.optBoolean("taken", false)) continue
                val tUtc = it.optString("timeUtc", "")
                if (!tUtc.startsWith(dailyBgDayKey)) continue
                cnt++
                if (it.has("hit") && !it.isNull("hit")) {
                    netR += it.optDouble("outcomeR", 0.0)
                }
            }
            dailyTakenCount = cnt
            dailyBgNetR = netR
            dailyLossLocked = (dailyBgNetR <= -4.5)
        } catch (_: Exception) {}
    }

    private fun restoreShadowSignalsFromAudit() {
        try {
            val arr = JSONArray(prefs.auditLogJson)
            val now = System.currentTimeMillis()
            var changed = false
            for (i in 0 until arr.length()) {
                val it = arr.getJSONObject(i)
                if (it.optBoolean("taken", true)) continue
                if (it.optString("status", "") != "ACTIVE") continue
                val id = it.optString("id", "")
                val sym = it.optString("symbol", "")
                val tf = it.optString("tf", "15m")
                val dir = it.optString("dir", "")
                val entry = it.optDouble("entry", 0.0)
                val sl = it.optDouble("origSl", it.optDouble("sl", 0.0))
                val tp1 = it.optDouble("tp1", 0.0)
                val ts = it.optLong("ts", 0L)
                val maxShMs = if (tf == "5m" || tf == "15m") 12 * 60 * 60 * 1000L else 36 * 60 * 60 * 1000L
                if (id.isBlank() || sym.isBlank() || dir.isBlank() || entry <= 0.0 || sl <= 0.0 || tp1 <= 0.0 ||
                    (ts > 0L && now - ts > maxShMs) || shadowSignals.size >= 80) {
                    it.put("status", "ТАЙМ-АУТ")
                    it.put("hitResult", "ПРОСТРОЧЕНО")
                    it.put("closedAt", now)
                    changed = true
                    continue
                }
                shadowSignals[id] = ShadowTrack(
                    id = id, symbol = sym, tf = tf, direction = dir,
                    entry = entry, origSl = sl, tp1 = tp1,
                    createdAtMs = if (ts > 0L) ts else now,
                    mfeR = it.optDouble("mfeR", 0.0),
                    maeR = it.optDouble("maeR", 0.0)
                )
            }
            if (changed) prefs.auditLogJson = arr.toString()
        } catch (_: Exception) {}
    }

    private fun checkBgDayRollover() {
        val utcNow = Date()
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }
        val todayUtc = fmt.format(utcNow)
        if (dailyBgDayKey != todayUtc) {
            dailyBgDayKey = todayUtc
            dailyBgNetR = 0.0
            dailyLossLocked = false
            dailyTakenCount = 0
            consecutiveBgLosses = 0
        }
        val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).apply { time = utcNow }
        val weekYear = cal.get(java.util.Calendar.YEAR)
        val weekNum = cal.get(java.util.Calendar.WEEK_OF_YEAR)
        val weekKey = "$weekYear-W${"%02d".format(weekNum)}"
        if (weeklyBgWeekKey != weekKey) {
            weeklyBgWeekKey = weekKey
            weeklyBgNetR = 0.0
            weeklyPauseUntilMs = 0L
            riskProgStep = 0
        }
        val monthKey = todayUtc.take(7)
        if (monthlyBgMonthKey != monthKey) {
            monthlyBgMonthKey = monthKey
            monthlyBgNetR = 0.0
            monthlyPauseUntilMs = 0L
        }
    }

    private fun isSignalClosedInUiHistory(sigId: String): Boolean {
        return try {
            val arr = JSONArray(prefs.signalsHistoryJson)
            val limit = minOf(60, arr.length())
            for (i in 0 until limit) {
                val it = arr.getJSONObject(i)
                if (it.optString("id") == sigId) {
                    val st = it.optString("status", "ACTIVE")
                    return st != "ACTIVE" && st != "ПІДГОТОВКА"
                }
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun restoreActiveSignalsFromHistory() {
        try {
            val arr = JSONArray(prefs.signalsHistoryJson)
            val now = System.currentTimeMillis()
            var changed = false
            for (i in 0 until arr.length()) {
                val it = arr.getJSONObject(i)
                if (it.optString("type") != "ENTRY") continue
                if (it.optString("status") != "ACTIVE") continue
                val sym = it.optString("sym", "")
                val tf = it.optString("tf", "15m")
                val dir = it.optString("dir", "")
                val entry = it.optDouble("entry", 0.0)
                val sl = it.optDouble("sl", 0.0)
                val origSl = it.optDouble("origSl", sl).let { v -> if (v > 0.0) v else sl }
                val tp1 = it.optDouble("tpTarget", 0.0)
                val createdAt = it.optLong("createdAt", 0L)
                if (sym.isBlank() || dir.isBlank() || entry <= 0.0 || sl <= 0.0) continue
                // Якщо угода висить більше 24 годин без оновлення — закриваємо як застарілу
                if (createdAt > 0L && now - createdAt > 24 * 60 * 60 * 1000L) {
                    it.put("status", "ЗАКРИТИ")
                    changed = true
                    continue
                }
                if (activeSignals.values.any { a -> a.symbol == sym }) {
                    it.put("status", "ЗАКРИТИ")
                    changed = true
                    continue
                }
                val strat = when (it.optString("key")) {
                    "liq_sweep" -> StrategyType.TRAPPED_SWEEP
                    "fvg_imbalance" -> StrategyType.FVG_IMBALANCE
                    "range_2c_sweep" -> StrategyType.RANGE_2C_SWEEP
                    else -> StrategyType.RANGE_BREAK_TRAP
                }
                val restoredFeatures = DoubleArray(22)
                val f22Json = it.optJSONArray("features22")
                if (f22Json != null && f22Json.length() == 22) {
                    for (fi in 0 until 22) restoredFeatures[fi] = f22Json.optDouble(fi, 0.0)
                }
                val restored = TradeSignal(
                    symbol = sym,
                    timeframe = tf,
                    direction = dir,
                    strategy = strat,
                    entryPrice = entry,
                    stopLoss = sl,
                    takeProfit1 = if (tp1 > 0.0) tp1 else (if (dir == "LONG") entry + kotlin.math.abs(entry - origSl) * 2.4 else entry - kotlin.math.abs(entry - origSl) * 2.4),
                    takeProfit2 = if (dir == "LONG") entry + kotlin.math.abs(entry - origSl) * 3.2 else entry - kotlin.math.abs(entry - origSl) * 3.2,
                    quantScore = it.optInt("aiHealth", 80),
                    neuralProb = it.optDouble("mlp", 0.70),
                    htfSummary = it.optString("reason", "Відновлено після перезапуску сервісу"),
                    stratHistWinRate = 55.0,
                    features = restoredFeatures,
                    exchangesOnline = 4,
                    timestampMs = if (createdAt > 0L) createdAt else now,
                    origStopLoss = origSl
                )
                activeSignals["$sym|$tf"] = restored
            }
            if (changed) prefs.signalsHistoryJson = arr.toString()
        } catch (_: Exception) {}
    }

    private fun hasRecentActiveUiSignal(symbol: String, nowMs: Long): Boolean {
        return try {
            val arr = JSONArray(prefs.signalsHistoryJson)
            val limit = minOf(30, arr.length())
            for (i in 0 until limit) {
                val it = arr.getJSONObject(i)
                if (it.optString("sym") == symbol &&
                    it.optString("type") == "ENTRY" &&
                    it.optString("status") == "ACTIVE" &&
                    !it.optBoolean("fromBg", false)
                ) {
                    val created = it.optLong("createdAt", 0L)
                    if (created > 0L && nowMs - created < 12 * 60 * 60 * 1000L) return true
                }
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun recordSignalForUi(sig: TradeSignal, confPct: Int, colorName: String, riskPlan: AiRiskPlan? = null) {
        try {
            val arr = try { JSONArray(prefs.signalsHistoryJson) } catch (_: Exception) { JSONArray() }
            val shortName = sig.symbol.removeSuffix("USDT")
            val stratKey = when (sig.strategy) {
                StrategyType.TRAPPED_SWEEP -> "liq_sweep"
                StrategyType.FVG_IMBALANCE -> "fvg_imbalance"
                StrategyType.RANGE_2C_SWEEP -> "range_2c_sweep"
                else -> "range_break_trap"
            }
            val stratShort = when (sig.strategy) {
                StrategyType.TRAPPED_SWEEP -> "EMA+VWAP Тренд"
                StrategyType.FVG_IMBALANCE -> "FVG+L/S"
                StrategyType.RANGE_2C_SWEEP -> "Закол+2св"
                else -> "Break-ER"
            }
            val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(sig.timestampMs))
            val feat20Arr = org.json.JSONArray()
            if (sig.features.size >= 22) {
                val f22 = sig.features
                val sgn = if (f22[8] >= 0.0) 1.0 else -1.0
                val mapped20 = doubleArrayOf(
                    f22[14] * sgn,
                    f22[13] * sgn,
                    kotlin.math.min(1.0, kotlin.math.abs(f22[11])),
                    if (f22[13] * sgn > 0.0) 1.0 else if (f22[13] * sgn < 0.0) -1.0 else 0.0,
                    f22[11] * sgn,
                    f22[6] * sgn,
                    -f22[0] * sgn,
                    (f22[2] * 1.65).coerceIn(-1.0, 1.0),
                    f22[21],
                    0.70,
                    f22[21] * 0.65,
                    f22[1] * sgn,
                    f22[16] * sgn,
                    f22[13] * sgn,
                    f22[15] * sgn,
                    f22[18],
                    f22[19],
                    f22[20],
                    f22[11] * sgn,
                    f22[17]
                )
                for (v in mapped20) feat20Arr.put(v.coerceIn(-1.25, 1.25))
            }
            val feat22Arr = org.json.JSONArray()
            if (sig.features.size == 22) {
                for (v in sig.features) feat22Arr.put(v)
            }
            val obj = JSONObject().apply {
                put("id", "BG_${sig.symbol}_${sig.timeframe}_${sig.timestampMs}")
                if (feat20Arr.length() == 20) put("features", feat20Arr)
                if (feat22Arr.length() == 22) put("features22", feat22Arr)
                put("type", if (sig.isPrepareAlert) "PREP" else "ENTRY")
                put("tf", sig.timeframe)
                put("isIndependent", false)
                put("userEntered", false)
                put("aiHealth", confPct)
                put("sym", sig.symbol)
                put("short", shortName)
                put("strategy", "$stratShort [${sig.timeframe}] (ФОН)")
                put("key", stratKey)
                put("param", if (stratKey == "liq_sweep") 15 else 20)
                put("dir", sig.direction)
                put("mlp", sig.neuralProb)
                put("aiConfPct", confPct)
                put("confColor", colorName)
                put("entry", sig.entryPrice)
                put("origSl", sig.stopLoss)
                put("sl", sig.stopLoss)
                put("rDist", kotlin.math.abs(sig.entryPrice - sig.stopLoss))
                put("peakPrice", sig.entryPrice)
                put("barsHeld", 0)
                put("trailingActive", false)
                put("tpTarget", sig.takeProfit1)
                put("exitRule", "Фоновий сигнал (${sig.exchangesOnline}/4 біржі)")
                put("reason", "${sig.strategy.displayName} | ${sig.htfSummary} | Score ${sig.quantScore}")
                put("status", if (sig.isPrepareAlert) "ПІДГОТОВКА" else "ACTIVE")
                put("pnlPct", -0.09)
                put("createdAt", sig.timestampMs)
                put("time", timeStr)
                put("fromBg", true)
                put("quantScore", sig.quantScore)
                put("session", AiRiskEngine.currentUtcSession())
                if (riskPlan != null) {
                    put("aiRisk", riskPlan.toJson())
                    put("sizing", JSONObject().apply {
                        put("slDistPct", riskPlan.slDistPct)
                        put("notionalUsd", riskPlan.notionalUsd)
                        put("marginUsd", riskPlan.marginUsd)
                        put("marginPct", riskPlan.marginPctOfDeposit)
                        put("qty", riskPlan.qty)
                        put("safeMaxLev", riskPlan.leverage)
                        put("leverage", riskPlan.leverage)
                        put("riskUsd", riskPlan.riskUsd)
                        put("riskPct", riskPlan.riskPct)
                        put("profitUsd", riskPlan.potentialProfitUsd)
                        put("grade", riskPlan.grade)
                        put("liqSafetyX", riskPlan.liqSafetyX)
                        put("summary", riskPlan.summary)
                    })
                }
            }
            val nextArr = JSONArray()
            nextArr.put(obj)
            val limit = minOf(199, arr.length())
            for (i in 0 until limit) nextArr.put(arr.get(i))
            prefs.signalsHistoryJson = nextArr.toString()
            broadcastSignalUpdate()
        } catch (_: Exception) {}
    }

    private fun recordExitForUi(openSig: TradeSignal, exitPrice: Double, statusCode: String, netPnlPct: Double, reason: String) {
        try {
            val arr = try { JSONArray(prefs.signalsHistoryJson) } catch (_: Exception) { JSONArray() }
            val shortName = openSig.symbol.removeSuffix("USDT")
            val stratKey = when (openSig.strategy) {
                StrategyType.TRAPPED_SWEEP -> "liq_sweep"
                StrategyType.FVG_IMBALANCE -> "fvg_imbalance"
                StrategyType.RANGE_2C_SWEEP -> "range_2c_sweep"
                else -> "range_break_trap"
            }
            val stratShort = when (openSig.strategy) {
                StrategyType.TRAPPED_SWEEP -> "EMA+VWAP Тренд"
                StrategyType.FVG_IMBALANCE -> "FVG+L/S"
                StrategyType.RANGE_2C_SWEEP -> "Закол+2св"
                else -> "Break-ER"
            }
            val now = System.currentTimeMillis()
            val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(now))
            val exitObj = JSONObject().apply {
                put("id", "BG_EXIT_${openSig.symbol}_${openSig.timeframe}_$now")
                put("type", "EXIT")
                put("tf", openSig.timeframe)
                put("sym", openSig.symbol)
                put("short", shortName)
                put("strategy", "$stratShort [${openSig.timeframe}] (ФОН)")
                put("key", stratKey)
                put("param", if (stratKey == "liq_sweep") 15 else 20)
                put("dir", openSig.direction)
                put("entry", openSig.entryPrice)
                put("sl", openSig.stopLoss)
                put("closedPrice", exitPrice)
                put("pnlPct", netPnlPct)
                put("pnlUsd", 0.0)
                put("status", statusCode)
                put("reason", reason)
                put("exitRule", "Закрито у фоні по ${"%.4f".format(exitPrice)}")
                put("createdAt", now)
                put("time", timeStr)
                put("fromBg", true)
            }
            val openId = "BG_${openSig.symbol}_${openSig.timeframe}_${openSig.timestampMs}"
            val nextArr = JSONArray()
            nextArr.put(exitObj)
            val limit = minOf(199, arr.length())
            for (i in 0 until limit) {
                val it = arr.getJSONObject(i)
                if (it.optString("id") == openId) {
                    it.put("status", statusCode)
                    it.put("closedPrice", exitPrice)
                    it.put("pnlPct", netPnlPct)
                }
                nextArr.put(it)
            }
            prefs.signalsHistoryJson = nextArr.toString()
            broadcastSignalUpdate()
        } catch (_: Exception) {}
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel("liq_bg", "LiqRadar Background", NotificationManager.IMPORTANCE_LOW)
            )
            nm.createNotificationChannel(
                NotificationChannel("liq_sig", "LiqRadar Signals", NotificationManager.IMPORTANCE_HIGH)
            )
        }
    }

    private fun buildNotification(title: String, text: String): android.app.Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(this, 1, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, "liq_bg")
            .setSmallIcon(R.drawable.ic_stat_radar)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun notifySignal(title: String, text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_signals_tab", true)
        }
        val reqCode = (System.currentTimeMillis() % 100000).toInt()
        val pi = PendingIntent.getActivity(this, reqCode, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(this, "liq_sig")
            .setSmallIcon(R.drawable.ic_stat_radar)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        nm.notify((System.currentTimeMillis() % 10000).toInt(), n)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() {
        if (reloadReceiverRegistered) {
            try { unregisterReceiver(reloadAiReceiver) } catch (_: Exception) {}
            reloadReceiverRegistered = false
        }
        scope.cancel()
        super.onDestroy()
    }
}
