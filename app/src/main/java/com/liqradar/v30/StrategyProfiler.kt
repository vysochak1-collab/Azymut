package com.liqradar.v30

import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

enum class StrategyType(val displayName: String) {
    RANGE_BREAK_TRAP("Боковик: Пробій + L/S Вхід"),
    TRAPPED_SWEEP("Засаджені + FVG (Sweep + Імбаланс)"),
    FVG_IMBALANCE("FVG + Стакан (2-етапний L/S)"),
    RANGE_2C_SWEEP("Боковик: BOS за межу + 2 св. розвороту")
}

data class StratStat(
    @Volatile var wins: Int = 0,
    @Volatile var losses: Int = 0
) {
    val total: Int get() = wins + losses
    val winRate: Double get() = if (total == 0) 50.0 else (wins.toDouble() / total.toDouble()) * 100.0
    val score: Double get() = if (total < 3) 0.0 else (winRate / 100.0) * 1.75 - (1.0 - winRate / 100.0)
}

class StrategyProfiler {
    private val stats = ConcurrentHashMap<String, StratStat>()
    private fun key(symbol: String, tf: String, strat: StrategyType) = "$symbol|$tf|${strat.name}"

    fun recordOutcome(symbol: String, tf: String, strat: StrategyType, isWin: Boolean) {
        val k = key(symbol, tf, strat)
        val st = stats.getOrPut(k) { StratStat() }
        synchronized(st) {
            if (isWin) st.wins++ else st.losses++
            if (st.wins + st.losses > 36) {
                st.wins = maxOf(1, st.wins / 2)
                st.losses = maxOf(1, st.losses / 2)
            }
        }
    }

    fun getStat(symbol: String, tf: String, strat: StrategyType): StratStat {
        return stats[key(symbol, tf, strat)] ?: StratStat()
    }

    fun getBestStrategy(symbol: String, tf: String): Pair<StrategyType, StratStat> {
        var bestType = StrategyType.RANGE_BREAK_TRAP
        var bestStat = getStat(symbol, tf, bestType)
        for (st in StrategyType.values()) {
            val cur = getStat(symbol, tf, st)
            if (cur.score > bestStat.score || (cur.score == bestStat.score && cur.winRate > bestStat.winRate)) {
                bestType = st
                bestStat = cur
            }
        }
        return Pair(bestType, bestStat)
    }

    fun getStrategyRank(symbol: String, tf: String, strat: StrategyType): Int {
        val sorted = StrategyType.values().sortedByDescending { getStat(symbol, tf, it).score }
        return sorted.indexOf(strat) + 1
    }

    fun serialize(): String {
        val root = JSONObject()
        for ((k, v) in stats) {
            val item = JSONObject()
            item.put("w", v.wins)
            item.put("l", v.losses)
            root.put(k, item)
        }
        return root.toString()
    }

    fun deserialize(jsonStr: String?) {
        if (jsonStr.isNullOrBlank()) return
        try {
            val root = JSONObject(jsonStr)
            stats.clear()
            val keys = root.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val item = root.getJSONObject(k)
                stats[k] = StratStat(item.optInt("w", 0), item.optInt("l", 0))
            }
        } catch (_: Exception) {
        }
    }
}
