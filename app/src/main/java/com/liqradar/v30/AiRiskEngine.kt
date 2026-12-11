package com.liqradar.v30

import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class AiRiskPlan(
    val depositUsd: Double,
    val grade: String,
    val marginUsd: Double,
    val marginPctOfDeposit: Double,
    val leverage: Int,
    val notionalUsd: Double,
    val qty: Double,
    val riskUsd: Double,
    val riskPct: Double,
    val potentialProfitUsd: Double,
    val slDistPct: Double,
    val liqSafetyX: Double,
    val summary: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("depositUsd", Math.round(depositUsd * 100.0) / 100.0)
        put("grade", grade)
        put("marginUsd", Math.round(marginUsd * 100.0) / 100.0)
        put("marginPct", Math.round(marginPctOfDeposit * 10.0) / 10.0)
        put("leverage", leverage)
        put("notionalUsd", Math.round(notionalUsd * 100.0) / 100.0)
        put("qty", qty)
        put("riskUsd", Math.round(riskUsd * 100.0) / 100.0)
        put("riskPct", Math.round(riskPct * 100.0) / 100.0)
        put("profitUsd", Math.round(potentialProfitUsd * 100.0) / 100.0)
        put("slDistPct", Math.round(slDistPct * 100.0) / 100.0)
        put("liqSafetyX", Math.round(liqSafetyX * 10.0) / 10.0)
        put("summary", summary)
    }
}

/**
 * Azymut 1.30 — ШІ Ризик-Менеджер (індивідуальна оцінка кожної угоди):
 * Користувач вводить лише свій депозит ($), а ШІ автоматично розраховує:
 * - Індивідуальний ризик % (0.45%..2.20%) через адаптивний Quarter-Kelly + стан просадки/серії/новин
 * - Безпечне плече (з обов'язковим запасом ліквідації >= 3.2× ширини стопу + ліміт волатильності монети)
 * - Точну маржу ("Скільки ставити $") з обмеженням <= 35% депозиту в одну угоду
 * - Обсяг позиції ($), очікуваний прибуток на TP1 (+) та клас угоди (A+ / A / B / C)
 */
object AiRiskEngine {

    private val coinMaxLeverage = mapOf(
        "BTCUSDT" to 15,
        "ETHUSDT" to 12,
        "SOLUSDT" to 10,
        "XRPUSDT" to 8,
        "HYPEUSDT" to 6
    )

    private val tfMaxLeverage = mapOf(
        "5m" to 8,
        "15m" to 12,
        "1h" to 10,
        "4h" to 7
    )

    private val tfRiskMult = mapOf(
        "5m" to 0.85,
        "15m" to 1.00,
        "1h" to 1.04,
        "4h" to 1.00
    )

    private val sessionRiskMult = mapOf(
        "NY_OPEN" to 1.06,
        "LONDON" to 1.04,
        "NY_PM" to 1.00,
        "LATE" to 0.78,
        "ASIA" to 0.75
    )

    private val strategyRiskMult = mapOf(
        "RANGE_BREAK_TRAP" to 1.10,
        "TRAPPED_SWEEP" to 1.05,
        "FVG_IMBALANCE" to 0.96,
        "RANGE_2C_SWEEP" to 0.88
    )

    fun currentUtcSession(): String {
        val h = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
            .get(java.util.Calendar.HOUR_OF_DAY)
        return when {
            h < 7 -> "ASIA"
            h < 13 -> "LONDON"
            h < 17 -> "NY_OPEN"
            h < 22 -> "NY_PM"
            else -> "LATE"
        }
    }

    fun evaluate(
        depositUsd: Double,
        symbol: String,
        timeframe: String,
        session: String,
        strategyName: String,
        entryPrice: Double,
        stopLoss: Double,
        takeProfit1: Double,
        aiProb: Double,
        quantScore: Int,
        stratHistWinRate: Double = 75.0,
        consecLosses: Int = 0,
        dailyNetR: Double = 0.0,
        activeOpenCount: Int = 0,
        newsCaution: Boolean = false,
        feeRoundTripPct: Double = 0.09
    ): AiRiskPlan {
        val dep = if (depositUsd.isFinite() && depositUsd >= 10.0) depositUsd else 1000.0
        if (!entryPrice.isFinite() || !stopLoss.isFinite() || entryPrice <= 0.0 || stopLoss <= 0.0) {
            val safeM = (dep * 0.05).coerceAtLeast(1.0)
            return AiRiskPlan(
                depositUsd = dep, grade = "C", marginUsd = safeM, marginPctOfDeposit = 5.0,
                leverage = 1, notionalUsd = safeM, qty = 0.0, riskUsd = dep * 0.005, riskPct = 0.5,
                potentialProfitUsd = 0.0, slDistPct = 1.0, liqSafetyX = 92.0,
                summary = "Мінімальний захисний розмір (некоректна ціна)"
            )
        }

        val slDistPct = max(0.30, (abs(entryPrice - stopLoss) / entryPrice) * 100.0)
        val tpDistPct = if (takeProfit1.isFinite() && takeProfit1 > 0.0) {
            max(slDistPct * 1.05, (abs(takeProfit1 - entryPrice) / entryPrice) * 100.0)
        } else {
            slDistPct * 1.20
        }
        val rr = (tpDistPct / slDistPct).coerceIn(0.90, 4.0)
        val effRiskPct = slDistPct + feeRoundTripPct.coerceIn(0.02, 0.35)

        // 1. Адаптивний Quarter-Kelly за оцінкою ШІ та історичним WR стратегії
        val pAi = aiProb.coerceIn(0.45, 0.95)
        val pHist = (stratHistWinRate / 100.0).coerceIn(0.45, 0.90)
        val pEff = (0.55 * pAi + 0.45 * pHist).coerceIn(0.50, 0.86)
        val kellyFull = pEff - (1.0 - pEff) / rr
        val baseRiskPct = (0.72 + max(0.0, kellyFull) * 1.85).coerceIn(0.70, 1.85)

        // 2. Індивідуальні коефіцієнти ринкового контексту
        val mStrat = strategyRiskMult[strategyName] ?: 0.92
        val mSess = sessionRiskMult[session] ?: 0.92
        val mTf = tfRiskMult[timeframe] ?: 0.96
        val mScore = when {
            quantScore >= 90 -> 1.10
            quantScore >= 84 -> 1.04
            quantScore >= 76 -> 0.96
            else -> 0.88
        }
        val mLoss = when {
            consecLosses <= 0 -> 1.00
            consecLosses == 1 -> 0.85
            else -> 0.70
        }
        val mDd = when {
            dailyNetR <= -2.5 -> 0.72
            dailyNetR <= -1.2 -> 0.86
            dailyNetR >= 2.0 -> 1.06
            else -> 1.00
        }
        val mHeat = when {
            activeOpenCount <= 0 -> 1.00
            activeOpenCount == 1 -> 0.88
            else -> 0.75
        }
        val mNews = if (newsCaution) 0.78 else 1.00
        val mVol = when {
            slDistPct > 4.0 -> 0.60
            slDistPct > 2.5 -> 0.82
            slDistPct > 1.7 -> 0.92
            else -> 1.00
        }

        val rawRiskPct = baseRiskPct * mStrat * mSess * mTf * mScore * mLoss * mDd * mHeat * mNews * mVol
        var targetRiskPct = rawRiskPct.coerceIn(0.45, 2.20)
        if (slDistPct > 4.0) targetRiskPct = min(targetRiskPct, 1.05)

        // 3. Класифікація якості сетапу (A+ / A / B / C)
        val (grade, gradeLevMult) = when {
            targetRiskPct >= 1.50 && pAi >= 0.76 && consecLosses == 0 && !newsCaution && slDistPct <= 2.5 -> Pair("A+", 1.00)
            targetRiskPct >= 1.05 && pAi >= 0.66 && slDistPct <= 3.5 -> Pair("A", 0.85)
            targetRiskPct >= 0.72 -> Pair("B", 0.70)
            else -> Pair("C", 0.50)
        }

        // 4. Індивідуальне безпечне плече (ліквідація >= 3.2× далі за стоп!)
        val coinCap = coinMaxLeverage[symbol] ?: 8
        val tfCap = tfMaxLeverage[timeframe] ?: 10
        val liqSafeLev = floor(92.0 / (slDistPct * 3.2 + 0.6)).toInt()
        var maxAllowedLev = max(1, min(coinCap, min(tfCap, liqSafeLev)))
        if (newsCaution || consecLosses >= 2) {
            maxAllowedLev = max(1, min(maxAllowedLev, max(2, coinCap / 2)))
        }

        val targetRiskUsd = dep * (targetRiskPct / 100.0)
        val idealNotional = targetRiskUsd / (effRiskPct / 100.0)

        val desiredMarginPct = if (grade == "A+" || grade == "A") 0.20 else 0.14
        val neededLev = ceil(idealNotional / max(1.0, dep * desiredMarginPct)).toInt().coerceAtLeast(1)
        val gradeLev = max(2, (maxAllowedLev * gradeLevMult).roundToInt())
        var recLev = min(maxAllowedLev, min(gradeLev, neededLev)).coerceAtLeast(1)
        if (idealNotional / recLev > dep * 0.35 && recLev < maxAllowedLev) {
            recLev = min(maxAllowedLev, ceil(idealNotional / (dep * 0.35)).toInt())
        }
        recLev = recLev.coerceIn(1, maxAllowedLev)

        // 5. Точна маржа ("Скільки ставити $") з жорстким запобіжником <= 35% депозиту
        val maxNotionalUsd = dep * 0.35 * recLev
        val notionalUsd = min(idealNotional, maxNotionalUsd)
        val marginUsd = notionalUsd / recLev
        val qty = if (entryPrice > 0.0) notionalUsd / entryPrice else 0.0
        val actualRiskUsd = notionalUsd * (effRiskPct / 100.0)
        val actualRiskPct = (actualRiskUsd / dep) * 100.0
        val tpProfitUsd = notionalUsd * max(0.0, (tpDistPct - feeRoundTripPct) / 100.0)
        val estLiqDistPct = 92.0 / recLev
        val liqSafetyX = estLiqDistPct / slDistPct

        val notes = mutableListOf<String>()
        notes.add("Клас $grade")
        if (consecLosses > 0) notes.add("анти-серія (-${(100 - mLoss * 100).toInt()}%)")
        if (newsCaution) notes.add("макро-обережність")
        if (activeOpenCount > 0) notes.add("портфель ${activeOpenCount + 1} угод")
        if (slDistPct > 2.5) notes.add("широкий SL ${"%.1f".format(slDistPct)}%")
        notes.add("запас лікв. ${"%.1f".format(liqSafetyX)}× SL")

        return AiRiskPlan(
            depositUsd = dep,
            grade = grade,
            marginUsd = marginUsd,
            marginPctOfDeposit = (marginUsd / dep) * 100.0,
            leverage = recLev,
            notionalUsd = notionalUsd,
            qty = qty,
            riskUsd = actualRiskUsd,
            riskPct = actualRiskPct,
            potentialProfitUsd = tpProfitUsd,
            slDistPct = slDistPct,
            liqSafetyX = liqSafetyX,
            summary = notes.joinToString(" • ")
        )
    }
}
