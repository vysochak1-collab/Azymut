package com.liqradar.v30

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.random.Random

data class TradeMemory(
    val features: DoubleArray,
    val target: Double,
    val isReal: Boolean = false
)

/**
 * Azymut 1.19 — Deep Adam MLP (22 -> 64 -> 32 -> 16 -> 1) зі схемою 80/20 витіснення симуляції:
 * - Загальна ємність пам'яті: 10 000 угод у нативному файлі телефону.
 * - На старті базу формує симуляція (до 10 000 угод із 85k свічок).
 * - Кожна нова реальна угода поступово витісняє найстаріші симуляції, поки реальні не займуть до 80% (8 000 угод).
 * - 20% (2 000 угод) — незгоряючий збалансований якір симуляції (50/50 перемоги/поразки різних фаз ринку),
 *   який захищає ШІ від забування обвалів і боковиків.
 * - Динамічний Experience Replay адаптує частку реальних угод у навчанні до 80/20 з пріоритетом 3x для реальних.
 */
class NeuralNet(
    val inputSize: Int = 22,
    val h1Size: Int = 96,
    val h2Size: Int = 48,
    val h3Size: Int = 24
) {
    private var w1 = Array(inputSize) { DoubleArray(h1Size) }
    private var b1 = DoubleArray(h1Size)
    private var w2 = Array(h1Size) { DoubleArray(h2Size) }
    private var b2 = DoubleArray(h2Size)
    private var w3 = Array(h2Size) { DoubleArray(h3Size) }
    private var b3 = DoubleArray(h3Size)
    private var w4 = DoubleArray(h3Size)
    private var b4 = 0.0

    private var mw1 = Array(inputSize) { DoubleArray(h1Size) }
    private var vw1 = Array(inputSize) { DoubleArray(h1Size) }
    private var mb1 = DoubleArray(h1Size)
    private var vb1 = DoubleArray(h1Size)

    private var mw2 = Array(h1Size) { DoubleArray(h2Size) }
    private var vw2 = Array(h1Size) { DoubleArray(h2Size) }
    private var mb2 = DoubleArray(h2Size)
    private var vb2 = DoubleArray(h2Size)

    private var mw3 = Array(h2Size) { DoubleArray(h3Size) }
    private var vw3 = Array(h2Size) { DoubleArray(h3Size) }
    private var mb3 = DoubleArray(h3Size)
    private var vb3 = DoubleArray(h3Size)

    private var mw4 = DoubleArray(h3Size)
    private var vw4 = DoubleArray(h3Size)
    private var mb4 = 0.0
    private var vb4 = 0.0

    private var adamStep: Int = 0
    private var sessionAdamStep: Int = 0

    // Схема 80/20: загальна ємність 10 000 = до 8 000 реальних (80%) + мінімум 2 000 якір симуляції (20%)
    private val totalCapacity = 20000
    private val minSimAnchor = 4000
    private val maxRealMemory = totalCapacity - minSimAnchor // 8 000 (80%)
    private val simBuffer = ArrayDeque<TradeMemory>(totalCapacity + 16)
    private val realBuffer = ArrayDeque<TradeMemory>(maxRealMemory + 16)
    private val rnd = Random(2026)

    @Volatile var totalCandlesAnalyzed: Int = 0
    @Volatile var totalSamplesTrained: Int = 0
        private set
    @Volatile var simSamplesTrained: Int = 0
        private set
    @Volatile var realSamplesTrained: Int = 0
        private set
    @Volatile var pretrainCompleted: Boolean = false
    @Volatile var wins: Int = 0
        private set
    @Volatile var losses: Int = 0
        private set

    init {
        initWeights()
    }

    private fun initWeights() {
        val r = Random(42069)
        fun heInit(rows: Int, cols: Int): Array<DoubleArray> {
            val scale = sqrt(2.0 / rows)
            return Array(rows) { DoubleArray(cols) { (r.nextDouble() * 2.0 - 1.0) * scale } }
        }
        w1 = heInit(inputSize, h1Size)
        w2 = heInit(h1Size, h2Size)
        w3 = heInit(h2Size, h3Size)
        val s4 = sqrt(2.0 / h3Size)
        w4 = DoubleArray(h3Size) { (r.nextDouble() * 2.0 - 1.0) * s4 }
        b1 = DoubleArray(h1Size)
        b2 = DoubleArray(h2Size)
        b3 = DoubleArray(h3Size)
        b4 = 0.0
        adamStep = 0
        sessionAdamStep = 0
    }

    private fun act(x: Double): Double = if (x > 0.0) x else 0.02 * x
    private fun dAct(x: Double): Double = if (x > 0.0) 1.0 else 0.02
    private fun sigmoid(x: Double): Double = 1.0 / (1.0 + exp(-x.coerceIn(-20.0, 20.0)))

    @Synchronized
    fun getMemoryCount(): Int = simBuffer.size + realBuffer.size

    @Synchronized
    fun getRealMemoryCount(): Int = realBuffer.size

    @Synchronized
    fun getSimMemoryCount(): Int = simBuffer.size

    @Synchronized
    fun getRealSharePct(): Int {
        val tot = simBuffer.size + realBuffer.size
        return if (tot == 0) 0 else ((realBuffer.size * 100.0) / tot).toInt()
    }

    /**
     * Балансоване витіснення найстарішої симуляції:
     * при перевищенні загального ліміту видаляємо симуляцію того класу (Win або Loss),
     * якого зараз більше, щоб незгоряючий 20%-якір (2 000 угод) завжди залишався 50/50 збалансованим.
     */
    private fun evictOneSimBalanced() {
        if (simBuffer.size <= minSimAnchor) return
        var simWins = 0
        for (m in simBuffer) if (m.target >= 0.5) simWins++
        val simLosses = simBuffer.size - simWins
        val dropWin = simWins > simLosses
        val idx = simBuffer.indexOfFirst { if (dropWin) it.target >= 0.5 else it.target < 0.5 }
        if (idx >= 0) simBuffer.removeAt(idx) else simBuffer.removeFirst()
    }

    @Synchronized
    fun predict(features: DoubleArray): Double {
        if (features.size != inputSize) return 0.5
        val a1 = DoubleArray(h1Size)
        for (j in 0 until h1Size) {
            var s = b1[j]
            for (i in 0 until inputSize) s += features[i] * w1[i][j]
            a1[j] = act(s)
        }
        val a2 = DoubleArray(h2Size)
        for (k in 0 until h2Size) {
            var s = b2[k]
            for (j in 0 until h1Size) s += a1[j] * w2[j][k]
            a2[k] = act(s)
        }
        val a3 = DoubleArray(h3Size)
        for (m in 0 until h3Size) {
            var s = b3[m]
            for (k in 0 until h2Size) s += a2[k] * w3[k][m]
            a3[m] = act(s)
        }
        var z4 = b4
        for (m in 0 until h3Size) z4 += a3[m] * w4[m]
        return sigmoid(z4)
    }

    @Synchronized
    fun trainOnOutcome(features: DoubleArray, target: Double, lr: Double = 0.0025, countLive: Boolean = true) {
        if (features.size != inputSize) return
        if (features.none { kotlin.math.abs(it) > 1e-6 }) return

        stepAdam(features, target, lr)
        totalSamplesTrained++

        if (countLive) {
            realSamplesTrained++
            if (target >= 0.5) wins++ else losses++

            if (realBuffer.size >= maxRealMemory) {
                var rWins = 0
                for (m in realBuffer) if (m.target >= 0.5) rWins++
                val rLosses = realBuffer.size - rWins
                val dropWin = rWins > rLosses
                val evIdx = realBuffer.indexOfFirst { if (dropWin) it.target >= 0.5 else it.target < 0.5 }
                if (evIdx >= 0) realBuffer.removeAt(evIdx) else realBuffer.removeFirst()
            }
            realBuffer.addLast(TradeMemory(features.copyOf(), target, isReal = true))

            // Поступове витіснення симуляції до незгоряючого 20% якоря (2 000 угод)
            while (simBuffer.size + realBuffer.size > totalCapacity && simBuffer.size > minSimAnchor) {
                evictOneSimBalanced()
            }

            // 3x пріоритет реальній угоді
            stepAdam(features, target, lr * 1.45)
            stepAdam(features, target, lr * 0.90)

            // Місячний анти-перекіс Replay: балансуємо 50/50 Win/Loss з реального досвіду + якір симуляції
            val totalReplay = 24
            val realWins = realBuffer.filter { it.target >= 0.5 }
            val realLosses = realBuffer.filter { it.target < 0.5 }
            val hasBothClasses = realWins.isNotEmpty() && realLosses.isNotEmpty()
            val realRatio = if (!hasBothClasses) 0.15 else (realBuffer.size.toDouble() / (realBuffer.size + simBuffer.size)).coerceIn(0.30, 0.75)
            val realReplayCount = if (realBuffer.isEmpty()) 0 else (totalReplay * realRatio).toInt().coerceIn(2, 18)
            val simReplayCount = if (simBuffer.isEmpty()) 0 else (totalReplay - realReplayCount).coerceAtLeast(6)

            for (k in 0 until realReplayCount) {
                val sample = if (hasBothClasses) {
                    if (k % 2 == 0) realWins[rnd.nextInt(realWins.size)] else realLosses[rnd.nextInt(realLosses.size)]
                } else {
                    realBuffer[rnd.nextInt(realBuffer.size)]
                }
                stepAdam(sample.features, sample.target, lr * 0.55)
            }
            for (k in 0 until simReplayCount) {
                val sample = simBuffer[rnd.nextInt(simBuffer.size)]
                stepAdam(sample.features, sample.target, lr * 0.35)
            }
        } else {
            simSamplesTrained++
            val maxAllowedSim = (totalCapacity - realBuffer.size).coerceAtLeast(minSimAnchor)
            if (simBuffer.size >= maxAllowedSim) {
                if (simBuffer.size > minSimAnchor) evictOneSimBalanced() else simBuffer.removeFirst()
            }
            simBuffer.addLast(TradeMemory(features.copyOf(), target, isReal = false))
        }
    }


    @Synchronized
    fun trainStepOnly(features: DoubleArray, target: Double, lr: Double = 0.002) {
        if (features.size != inputSize) return
        stepAdam(features, target, lr)
        totalSamplesTrained++
        simSamplesTrained++
    }

    @Synchronized
    fun reinforceRealExperience(lr: Double = 0.002) {
        if (realBuffer.isEmpty()) return
        for (m in realBuffer) {
            stepAdam(m.features, m.target, lr * 1.35)
        }
    }

    private fun stepAdam(features: DoubleArray, target: Double, lr: Double) {
        adamStep++
        sessionAdamStep++
        val beta1 = 0.9
        val beta2 = 0.999
        val eps = 1e-8
        val l2 = 0.00018
        val bc1 = 1.0 - beta1.pow(sessionAdamStep.coerceAtMost(5000))
        val bc2 = 1.0 - beta2.pow(sessionAdamStep.coerceAtMost(5000))

        val z1 = DoubleArray(h1Size)
        val a1 = DoubleArray(h1Size)
        for (j in 0 until h1Size) {
            var s = b1[j]
            for (i in 0 until inputSize) s += features[i] * w1[i][j]
            z1[j] = s; a1[j] = act(s)
        }

        val z2 = DoubleArray(h2Size)
        val a2 = DoubleArray(h2Size)
        for (k in 0 until h2Size) {
            var s = b2[k]
            for (j in 0 until h1Size) s += a1[j] * w2[j][k]
            z2[k] = s; a2[k] = act(s)
        }

        val z3 = DoubleArray(h3Size)
        val a3 = DoubleArray(h3Size)
        for (m in 0 until h3Size) {
            var s = b3[m]
            for (k in 0 until h2Size) s += a2[k] * w3[k][m]
            z3[m] = s; a3[m] = act(s)
        }

        var z4 = b4
        for (m in 0 until h3Size) z4 += a3[m] * w4[m]
        val pred = sigmoid(z4)
        val dz4 = (pred - target).coerceIn(-1.0, 1.0)

        val da3 = DoubleArray(h3Size)
        for (m in 0 until h3Size) {
            da3[m] = dz4 * w4[m]
            val g = (dz4 * a3[m] + l2 * w4[m]).coerceIn(-1.5, 1.5)
            mw4[m] = beta1 * mw4[m] + (1.0 - beta1) * g
            vw4[m] = beta2 * vw4[m] + (1.0 - beta2) * g * g
            w4[m] -= lr * (mw4[m] / bc1) / (sqrt(vw4[m] / bc2) + eps)
        }
        mb4 = beta1 * mb4 + (1.0 - beta1) * dz4
        vb4 = beta2 * vb4 + (1.0 - beta2) * dz4 * dz4
        b4 = (b4 - lr * (mb4 / bc1) / (sqrt(vb4 / bc2) + eps)).coerceIn(-0.85, 0.85)

        val dz3 = DoubleArray(h3Size) { m -> (da3[m] * dAct(z3[m])).coerceIn(-1.5, 1.5) }
        val da2 = DoubleArray(h2Size)
        for (k in 0 until h2Size) {
            var gs = 0.0
            for (m in 0 until h3Size) {
                gs += dz3[m] * w3[k][m]
                val g = (dz3[m] * a2[k] + l2 * w3[k][m]).coerceIn(-1.5, 1.5)
                mw3[k][m] = beta1 * mw3[k][m] + (1.0 - beta1) * g
                vw3[k][m] = beta2 * vw3[k][m] + (1.0 - beta2) * g * g
                w3[k][m] -= lr * (mw3[k][m] / bc1) / (sqrt(vw3[k][m] / bc2) + eps)
            }
            da2[k] = gs
        }
        for (m in 0 until h3Size) {
            mb3[m] = beta1 * mb3[m] + (1.0 - beta1) * dz3[m]
            vb3[m] = beta2 * vb3[m] + (1.0 - beta2) * dz3[m] * dz3[m]
            b3[m] -= lr * (mb3[m] / bc1) / (sqrt(vb3[m] / bc2) + eps)
        }

        val dz2 = DoubleArray(h2Size) { k -> (da2[k] * dAct(z2[k])).coerceIn(-1.5, 1.5) }
        val da1 = DoubleArray(h1Size)
        for (j in 0 until h1Size) {
            var gs = 0.0
            for (k in 0 until h2Size) {
                gs += dz2[k] * w2[j][k]
                val g = (dz2[k] * a1[j] + l2 * w2[j][k]).coerceIn(-1.5, 1.5)
                mw2[j][k] = beta1 * mw2[j][k] + (1.0 - beta1) * g
                vw2[j][k] = beta2 * vw2[j][k] + (1.0 - beta2) * g * g
                w2[j][k] -= lr * (mw2[j][k] / bc1) / (sqrt(vw2[j][k] / bc2) + eps)
            }
            da1[j] = gs
        }
        for (k in 0 until h2Size) {
            mb2[k] = beta1 * mb2[k] + (1.0 - beta1) * dz2[k]
            vb2[k] = beta2 * vb2[k] + (1.0 - beta2) * dz2[k] * dz2[k]
            b2[k] -= lr * (mb2[k] / bc1) / (sqrt(vb2[k] / bc2) + eps)
        }

        for (j in 0 until h1Size) {
            val dz1 = (da1[j] * dAct(z1[j])).coerceIn(-1.5, 1.5)
            for (i in 0 until inputSize) {
                val g = (dz1 * features[i] + l2 * w1[i][j]).coerceIn(-1.5, 1.5)
                mw1[i][j] = beta1 * mw1[i][j] + (1.0 - beta1) * g
                vw1[i][j] = beta2 * vw1[i][j] + (1.0 - beta2) * g * g
                w1[i][j] -= lr * (mw1[i][j] / bc1) / (sqrt(vw1[i][j] / bc2) + eps)
            }
            mb1[j] = beta1 * mb1[j] + (1.0 - beta1) * dz1
            vb1[j] = beta2 * vb1[j] + (1.0 - beta2) * dz1 * dz1
            b1[j] -= lr * (mb1[j] / bc1) / (sqrt(vb1[j] / bc2) + eps)
        }
    }

    fun getWinRate(): Double {
        val total = wins + losses
        return if (total == 0) 0.0 else (wins.toDouble() / total.toDouble()) * 100.0
    }

    @Synchronized
    fun serialize(): String {
        val obj = JSONObject()
        obj.put("ver", 40)
        obj.put("candles", totalCandlesAnalyzed)
        obj.put("samples", totalSamplesTrained)
        obj.put("simSamples", simSamplesTrained)
        obj.put("realSamples", realSamplesTrained)
        obj.put("pretrained", pretrainCompleted)
        obj.put("wins", wins)
        obj.put("losses", losses)
        obj.put("adamStep", adamStep)
        obj.put("b4", b4)
        obj.put("b1", JSONArray(b1.toList()))
        obj.put("b2", JSONArray(b2.toList()))
        obj.put("b3", JSONArray(b3.toList()))
        obj.put("w4", JSONArray(w4.toList()))
        fun matToJson(m: Array<DoubleArray>): JSONArray {
            val a = JSONArray()
            for (r in m) a.put(JSONArray(r.toList()))
            return a
        }
        obj.put("w1", matToJson(w1))
        obj.put("w2", matToJson(w2))
        obj.put("w3", matToJson(w3))
        return obj.toString()
    }

    @Synchronized
    fun deserialize(jsonStr: String?) {
        if (jsonStr.isNullOrBlank()) return
        try {
            val obj = JSONObject(jsonStr)
            val v = obj.optInt("ver", 0)
            if (v != 40) { initWeights(); pretrainCompleted = false; return }
            totalCandlesAnalyzed = obj.optInt("candles", 0)
            totalSamplesTrained = obj.optInt("samples", 0)
            simSamplesTrained = obj.optInt("simSamples", 0)
            realSamplesTrained = obj.optInt("realSamples", 0)
            pretrainCompleted = obj.optBoolean("pretrained", false)
            wins = obj.optInt("wins", 0)
            losses = obj.optInt("losses", 0)
            adamStep = obj.optInt("adamStep", 0)
            b4 = obj.optDouble("b4", 0.0).coerceIn(-0.85, 0.85)
            sessionAdamStep = 0
            fun readArr(key: String, dst: DoubleArray) {
                val arr = obj.getJSONArray(key)
                for (i in 0 until minOf(dst.size, arr.length())) dst[i] = arr.getDouble(i)
            }
            fun readMat(key: String, dst: Array<DoubleArray>) {
                val arr = obj.getJSONArray(key)
                for (i in 0 until minOf(dst.size, arr.length())) {
                    val row = arr.getJSONArray(i)
                    for (j in 0 until minOf(dst[i].size, row.length())) dst[i][j] = row.getDouble(j)
                }
            }
            readArr("b1", b1); readArr("b2", b2); readArr("b3", b3); readArr("w4", w4)
            readMat("w1", w1); readMat("w2", w2); readMat("w3", w3)
        } catch (_: Exception) {
            initWeights()
        }
    }

    @Synchronized
    fun serializeMemory(): String {
        val arr = JSONArray()
        for (m in realBuffer) {
            val item = JSONObject()
            item.put("t", m.target)
            item.put("r", 1)
            item.put("f", JSONArray(m.features.toList()))
            arr.put(item)
        }
        for (m in simBuffer) {
            val item = JSONObject()
            item.put("t", m.target)
            item.put("r", 0)
            item.put("f", JSONArray(m.features.toList()))
            arr.put(item)
        }
        return arr.toString()
    }

    @Synchronized
    fun deserializeMemory(jsonStr: String?) {
        if (jsonStr.isNullOrBlank()) return
        try {
            val arr = JSONArray(jsonStr)
            realBuffer.clear()
            simBuffer.clear()
            for (i in 0 until arr.length()) {
                val item = arr.getJSONObject(i)
                val fArr = item.getJSONArray("f")
                if (fArr.length() == inputSize) {
                    val f = DoubleArray(inputSize) { idx -> fArr.getDouble(idx) }
                    if (f.none { kotlin.math.abs(it) > 1e-6 }) continue
                    val isReal = item.optInt("r", 0) == 1
                    val mem = TradeMemory(f, item.getDouble("t"), isReal)
                    if (isReal && realBuffer.size < maxRealMemory) realBuffer.addLast(mem)
                    else if (!isReal && simBuffer.size < totalCapacity) simBuffer.addLast(mem)
                }
            }
            while (simBuffer.size + realBuffer.size > totalCapacity && simBuffer.size > minSimAnchor) {
                evictOneSimBalanced()
            }
        } catch (_: Exception) {
        }
    }
}
