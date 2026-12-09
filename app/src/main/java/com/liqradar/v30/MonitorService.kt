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
import android.os.PowerManager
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
    }

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private lateinit var prefs: PrefsStore
    private val nn = NeuralNet()
    private val profiler = StrategyProfiler()
    private val activeSignals = ConcurrentHashMap<String, TradeSignal>()
    private val lastAlertTime = ConcurrentHashMap<String, Long>()
    private var lastUrgentNewsTitle: String = ""
    private var wakeLock: PowerManager.WakeLock? = null

    private var reloadReceiverRegistered = false
    private val reloadAiReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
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
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Azymut::BgMonitorLock").apply {
            setReferenceCounted(false)
            acquire()
        }
        startForeground(1, buildNotification("Azymut 1.27 • Чистий ШІ + PlayProtect Safe", "Моніторинг 5 монет (5m / 15m / 1h / 4h) + Новини"))
        if (!reloadReceiverRegistered) {
            try {
                val aiFilter = IntentFilter().apply {
                    addAction(ACTION_RELOAD_AI)
                    addAction(ACTION_RUN_SYNTH_TRAIN)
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

                        // Перевірка відкритих сигналів для навчання на реальних результатах (TP / SL / Розворот)
                        for (tf in ExchangeClient.TIMEFRAMES) {
                            val sigKey = "$symbol|$tf"
                            val openSig = activeSignals[sigKey]
                            if (openSig != null) {
                                val hitTp = (openSig.direction == "LONG" && snap.consensusPrice >= openSig.takeProfit1) ||
                                        (openSig.direction == "SHORT" && snap.consensusPrice <= openSig.takeProfit1)
                                val hitSl = (openSig.direction == "LONG" && snap.consensusPrice <= openSig.stopLoss) ||
                                        (openSig.direction == "SHORT" && snap.consensusPrice >= openSig.stopLoss)
                                val revReason = QuantEngine.checkSharpReversalExit(openSig, snap, intel)

                                if (hitTp || hitSl || revReason != null) {
                                    val isWin = if (hitTp) true else if (hitSl) false else {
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

                                    val statusCode = when {
                                        hitTp -> "TP"
                                        hitSl -> "SL"
                                        else -> "ЗАКРИТИ"
                                    }
                                    val resText = when {
                                        hitTp -> "TP ДОСЯГНУТО (ШІ замінив симуляцію реальним патерном)"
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

                        // Етап 1: Перевірка підходу до FVG (⏳ ПРИГОТУВАТИСЬ ДО ПЕРЕКРИТТЯ FVG)
                        for (tf in ExchangeClient.TIMEFRAMES) {
                            val prep = QuantEngine.checkFvgPrepareAlert(snap, tf)
                            if (prep != null) {
                                val pKey = "PREP|${prep.symbol}|$tf|${prep.direction}"
                                val lastP = lastAlertTime[pKey] ?: 0L
                                if (System.currentTimeMillis() - lastP > 90 * 60 * 1000L) {
                                    lastAlertTime[pKey] = System.currentTimeMillis()
                                    recordSignalForUi(prep, 68, "yellow")
                                    notifySignal("⏳ ПІДГОТОВКА FVG: ${prep.symbol} [$tf] ${prep.direction}", prep.htfSummary)
                                    val pMsg = "⏳ <b>ПРИГОТУВАТИСЬ ДО ПЕРЕКРИТТЯ FVG: ${prep.symbol} [$tf] ${prep.direction}</b>\n" +
                                            "${prep.htfSummary}\n" +
                                            "Чекаємо ривок Агрег. L/S (зараз ${"%.2f".format(snap.aggLsRatio)}, Δ=${"%+.2f".format(snap.aggLsDelta)}) для входу!"
                                    ExchangeClient.sendTelegram(prefs.tgToken, prefs.tgChatId, pMsg)
                                }
                            }
                        }

                        // Етап 2: Пошук підтверджених сигналів на ВХІД (15m, 1h)
                        val newSignals = QuantEngine.analyzeMultiTimeframe(snap, intel, nn, profiler, prefs.stopHuntEnabled, btcBias, btcSnap)
                        for (sig in newSignals) {
                            val sigKey = "${sig.symbol}|${sig.timeframe}|${sig.strategy.name}"
                            val lastTime = lastAlertTime[sigKey] ?: 0L
                            val cooldownMs = when (sig.timeframe) { "5m" -> 15 * 60 * 1000L; "15m" -> 30 * 60 * 1000L; "1h" -> 75 * 60 * 1000L; else -> 180 * 60 * 1000L }
                            if (activeSignals.containsKey("${sig.symbol}|${sig.timeframe}")) continue
                            if (System.currentTimeMillis() - lastTime > cooldownMs) {
                                activeSignals["${sig.symbol}|${sig.timeframe}"] = sig
                                lastAlertTime[sigKey] = System.currentTimeMillis()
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
                                recordSignalForUi(sig, confPct, colorName)
                                val msg = "$colorDot <b>${sig.symbol} [${sig.timeframe}] ${sig.direction} — ${confPct}%</b>\n" +
                                        "Стратегія: ${sig.strategy.displayName}\n" +
                                        "Вхід: ${"%.4f".format(sig.entryPrice)} (${sig.exchangesOnline}/4 біржі)\n" +
                                        "SL: ${"%.4f".format(sig.stopLoss)} | TP1: ${"%.4f".format(sig.takeProfit1)} | TP2: ${"%.4f".format(sig.takeProfit2)}\n" +
                                        "ШІ Оцінка: $colorDot <b>${confPct}%</b> | Score: ${sig.quantScore}"
                                notifySignal("$colorDot ${sig.symbol} [${sig.timeframe}] ${sig.direction} (${confPct}%)", sig.strategy.displayName)
                                ExchangeClient.sendTelegram(prefs.tgToken, prefs.tgChatId, msg)
                            }
                        }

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
                    st.put("coins", statusCoins)
                    prefs.lastStatusJson = st.toString()

                } catch (_: Exception) {
                }
                delay(6_000L)
            }
        }
    }

    private fun recordSignalForUi(sig: TradeSignal, confPct: Int, colorName: String) {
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
                StrategyType.TRAPPED_SWEEP -> "Засаджені+FVG"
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
            val obj = JSONObject().apply {
                put("id", "BG_${sig.symbol}_${sig.timeframe}_${sig.timestampMs}")
                if (feat20Arr.length() == 20) put("features", feat20Arr)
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
                StrategyType.TRAPPED_SWEEP -> "Засаджені+FVG"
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
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        scope.cancel()
        super.onDestroy()
    }
}
