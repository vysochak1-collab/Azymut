package com.liqradar.v30

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Потокобезпечне нативне файлове сховище Azymut 1.20:
 * - Зберігає ваги і пам'ять обох нейромереж (Kotlin 10k + WebView 5k), профайлер та сигнали у filesDir.
 * - Повний експорт/імпорт у єдиний переносний файл (.azymut.json) для передачі досвіду ШІ на інший телефон.
 */
class PrefsStore(context: Context) {
    private val appCtx = context.applicationContext
    private val prefs = appCtx.getSharedPreferences("liqradar_v31_fast_prefs", Context.MODE_PRIVATE)

    companion object {
        private val fileLock = Any()
        private val sigLock = Any()
        private val auditLock = Any()

        @Volatile
        var cachedStatusJson: String = "{}"

        @Volatile
        var cachedSignalsJson: String = ""

        @Volatile
        var cachedAuditJson: String = ""
    }

    var tgToken: String
        get() = prefs.getString("tg_token", "") ?: ""
        set(v) = prefs.edit().putString("tg_token", v.trim()).apply()

    var tgChatId: String
        get() = prefs.getString("tg_chat_id", "") ?: ""
        set(v) = prefs.edit().putString("tg_chat_id", v.trim()).apply()

    var stopHuntEnabled: Boolean
        get() = prefs.getBoolean("stop_hunt", true)
        set(v) = prefs.edit().putBoolean("stop_hunt", v).apply()

    var userDepositUsd: Double
        get() {
            val raw = prefs.getFloat("user_deposit_usd", 1000f).toDouble()
            return if (raw.isFinite() && raw >= 10.0) raw else 1000.0
        }
        set(v) {
            val safe = if (v.isFinite() && v >= 10.0) v.coerceAtMost(10_000_000.0) else 1000.0
            prefs.edit().putFloat("user_deposit_usd", safe.toFloat()).apply()
        }

    var aiRiskAutoEnabled: Boolean
        get() = prefs.getBoolean("ai_risk_auto", true)
        set(v) = prefs.edit().putBoolean("ai_risk_auto", v).apply()

    var updateRepo: String
        get() {
            val v = prefs.getString("update_repo", "") ?: ""
            val norm = AppUpdater.normalizeRepo(v)
            return if (norm.isBlank()) "vysochak1-collab/Azymut" else norm
        }
        set(v) {
            val norm = AppUpdater.normalizeRepo(v)
            prefs.edit().putString("update_repo", if (norm.isBlank()) v.trim() else norm).apply()
        }

    var lastStatusJson: String
        get() = cachedStatusJson
        set(v) { cachedStatusJson = v }

    private fun readInternalFile(name: String): String? = synchronized(fileLock) {
        return try {
            val f = File(appCtx.filesDir, name)
            if (f.exists()) f.readText(Charsets.UTF_8) else null
        } catch (_: Exception) {
            null
        }
    }

    private fun writeInternalFile(name: String, content: String?): Boolean = synchronized(fileLock) {
        if (content == null) return false
        return try {
            val tmp = File(appCtx.filesDir, "$name.tmp")
            val dst = File(appCtx.filesDir, name)
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(dst)) {
                dst.writeText(content, Charsets.UTF_8)
                tmp.delete()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    var neuralWeightsJson: String?
        get() = readInternalFile("nn_weights_v38.json")
        set(v) { writeInternalFile("nn_weights_v38.json", v) }

    var neuralMemoryJson: String?
        get() = readInternalFile("nn_memory_10k.json")
        set(v) { writeInternalFile("nn_memory_10k.json", v) }

    var strategyProfilerJson: String?
        get() = readInternalFile("strat_profiler_v38.json")
        set(v) { writeInternalFile("strat_profiler_v38.json", v) }

    var webviewBrainJson: String
        get() = readInternalFile("webview_ai_brain_v18.json") ?: ""
        set(v) { writeInternalFile("webview_ai_brain_v18.json", v) }

    var signalsHistoryJson: String
        get() = synchronized(sigLock) {
            if (cachedSignalsJson.isBlank()) {
                val disk = readInternalFile("bg_signals_history.json")
                cachedSignalsJson = if (!disk.isNullOrBlank()) disk else "[]"
            }
            cachedSignalsJson
        }
        set(v) = synchronized(sigLock) {
            cachedSignalsJson = v
            writeInternalFile("bg_signals_history.json", v)
        }

    fun clearClosedSignalsInHistory(): Int = synchronized(sigLock) {
        return try {
            val arr = org.json.JSONArray(signalsHistoryJson)
            val kept = org.json.JSONArray()
            var removed = 0
            for (i in 0 until arr.length()) {
                val it = arr.getJSONObject(i)
                val isActiveEntry = it.optString("type") == "ENTRY" && it.optString("status") == "ACTIVE"
                if (isActiveEntry) {
                    kept.put(it)
                } else {
                    removed++
                }
            }
            signalsHistoryJson = kept.toString()
            removed
        } catch (_: Exception) {
            0
        }
    }

    fun updateSignalSlInHistory(sigId: String, newSl: Double) = synchronized(sigLock) {
        try {
            val arr = org.json.JSONArray(signalsHistoryJson)
            var changed = false
            for (i in 0 until arr.length()) {
                val it = arr.getJSONObject(i)
                if (it.optString("id") == sigId) {
                    if (!it.has("origSl") || it.optDouble("origSl", 0.0) <= 0.0) {
                        it.put("origSl", it.optDouble("sl", newSl))
                    }
                    it.put("sl", newSl)
                    it.put("beActive", true)
                    changed = true
                }
            }
            if (changed) signalsHistoryJson = arr.toString()
        } catch (_: Exception) {}
    }

    fun markSignalClosedInHistory(sigId: String, status: String, exitPrice: Double, pnlPct: Double) {
        synchronized(sigLock) {
            try {
                val arr = org.json.JSONArray(signalsHistoryJson)
                var changed = false
                for (i in 0 until arr.length()) {
                    val it = arr.getJSONObject(i)
                    if (it.optString("id") == sigId) {
                        it.put("status", status)
                        if (exitPrice > 0.0) it.put("closedPrice", exitPrice)
                        it.put("pnlPct", pnlPct)
                        changed = true
                    }
                }
                if (changed) signalsHistoryJson = arr.toString()
            } catch (_: Exception) {}
        }
        // Синхронізуємо ручне/UI закриття прямо в signals_full_audit.json, щоб угода не висіла як ACTIVE
        updateAuditRecord(sigId) { rec ->
            if (rec.optString("status", "ACTIVE") == "ACTIVE") {
                val nowMs = System.currentTimeMillis()
                val entry = rec.optDouble("entry", 0.0)
                val origSl = rec.optDouble("origSl", rec.optDouble("sl", 0.0))
                val dir = rec.optString("dir", "LONG")
                val risk = kotlin.math.abs(entry - origSl)
                val outR = if (risk > 0.0 && exitPrice > 0.0 && entry > 0.0) {
                    val mv = if (dir == "LONG") (exitPrice - entry) else (entry - exitPrice)
                    (mv / risk) - 0.08
                } else (if (pnlPct > 0.0) 1.0 else -1.0)
                val isWin = (status == "TP" || status == "BE" || pnlPct > 0.0)
                val hitRes = when {
                    status == "TP" -> "ЗАЙШОВ (TP)"
                    status == "BE" -> "БЕЗУБИТОК (BE)"
                    status == "SL" -> "НЕ ЗАЙШОВ (SL)"
                    isWin -> "ЗАКРИТО UI (+R)"
                    else -> "ЗАКРИТО UI (-R)"
                }
                val ts = rec.optLong("ts", nowMs)
                val durMin = ((nowMs - ts) / 60_000L).toInt().coerceAtLeast(0)
                rec.put("status", status)
                rec.put("hitResult", hitRes)
                rec.put("hit", isWin)
                rec.put("outcomeR", Math.round(outR * 100.0) / 100.0)
                rec.put("pnlPct", Math.round(pnlPct * 1000.0) / 1000.0)
                if (exitPrice > 0.0) rec.put("closedPrice", exitPrice)
                rec.put("closedAt", nowMs)
                rec.put("durationMin", durMin)
            }
        }
    }

    var auditLogJson: String
        get() = synchronized(auditLock) {
            if (cachedAuditJson.isBlank()) {
                val disk = readInternalFile("signals_full_audit.json")
                cachedAuditJson = if (!disk.isNullOrBlank()) disk else "[]"
            }
            cachedAuditJson
        }
        set(v) = synchronized(auditLock) {
            cachedAuditJson = v
            writeInternalFile("signals_full_audit.json", v)
        }

    fun appendAuditRecord(rec: JSONObject) = synchronized(auditLock) {
        try {
            val arr = org.json.JSONArray(auditLogJson)
            val newId = rec.optString("id", "")
            val next = org.json.JSONArray()
            next.put(rec)
            var takenKept = if (rec.optBoolean("taken", true)) 1 else 0
            var shadowKept = if (rec.optBoolean("taken", true)) 0 else 1
            // Роздільні квоти (до 2500 TAKEN + до 1500 SHADOW): зберігає 100% реальних угод за 3–4 місяці без витіснення!
            for (i in 0 until arr.length()) {
                if (takenKept >= 2500 && shadowKept >= 1500) break
                val it = arr.getJSONObject(i)
                if (newId.isNotBlank() && it.optString("id") == newId) continue
                val isTaken = it.optBoolean("taken", true)
                if (isTaken) {
                    if (takenKept >= 2500) continue
                    takenKept++
                } else {
                    if (shadowKept >= 1500) continue
                    shadowKept++
                }
                next.put(it)
            }
            auditLogJson = next.toString()
        } catch (_: Exception) {}
    }

    fun updateAuditRecord(sigId: String, updater: (JSONObject) -> Unit) = synchronized(auditLock) {
        if (sigId.isBlank()) return@synchronized
        try {
            val arr = org.json.JSONArray(auditLogJson)
            var changed = false
            for (i in 0 until arr.length()) {
                val it = arr.getJSONObject(i)
                if (it.optString("id") == sigId) {
                    updater(it)
                    changed = true
                    break
                }
            }
            if (changed) auditLogJson = arr.toString()
        } catch (_: Exception) {}
    }

    fun getAuditSummaryJson(): String = synchronized(auditLock) {
        return try {
            val arr = org.json.JSONArray(auditLogJson)
            var taken = 0; var takenWins = 0; var takenLosses = 0
            var shadow = 0; var shadowWins = 0; var shadowLosses = 0
            var active = 0
            for (i in 0 until arr.length()) {
                val it = arr.getJSONObject(i)
                val isTaken = it.optBoolean("taken", true)
                val status = it.optString("status", "ACTIVE")
                if (status == "ACTIVE") active++
                val hasHit = it.has("hit") && !it.isNull("hit")
                val hit = if (hasHit) it.optBoolean("hit", false) else null
                if (isTaken) {
                    taken++
                    if (hit == true) takenWins++ else if (hit == false) takenLosses++
                } else {
                    shadow++
                    if (hit == true) shadowWins++ else if (hit == false) shadowLosses++
                }
            }
            JSONObject().apply {
                put("total", arr.length())
                put("active", active)
                put("taken", taken)
                put("takenWins", takenWins)
                put("takenLosses", takenLosses)
                put("takenWinRatePct", if (takenWins + takenLosses > 0) Math.round(takenWins * 1000.0 / (takenWins + takenLosses)) / 10.0 else 0.0)
                put("shadow", shadow)
                put("shadowWins", shadowWins)
                put("shadowLosses", shadowLosses)
                put("shadowWinRatePct", if (shadowWins + shadowLosses > 0) Math.round(shadowWins * 1000.0 / (shadowWins + shadowLosses)) / 10.0 else 0.0)
            }.toString()
        } catch (_: Exception) {
            """{"total":0,"taken":0,"shadow":0}"""
        }
    }

    fun buildAuditExportFiles(versionName: String, versionCode: Long, uiSignalsRaw: String): Pair<String, String> = synchronized(auditLock) {
        val merged = mutableListOf<JSONObject>()
        val seenIds = HashSet<String>()
        try {
            val arr = org.json.JSONArray(auditLogJson)
            for (i in 0 until arr.length()) {
                val it = arr.getJSONObject(i)
                val id = it.optString("id", "")
                if (id.isNotBlank()) seenIds.add(id)
                merged.add(JSONObject(it.toString()))
            }
        } catch (_: Exception) {}

        // Merge any UI-only ENTRY signals that aren't already in auditLogJson
        if (uiSignalsRaw.isNotBlank()) {
            try {
                val uiArr = org.json.JSONArray(uiSignalsRaw)
                for (i in 0 until uiArr.length()) {
                    val u = uiArr.getJSONObject(i)
                    val id = u.optString("id", "")
                    val typ = u.optString("type", "ENTRY")
                    if (typ == "EXIT" || typ == "PREP" || id.isBlank() || seenIds.contains(id)) continue
                    seenIds.add(id)
                    val status = u.optString("status", "ACTIVE")
                    val pnl = u.optDouble("pnlPct", 0.0)
                    val isClosed = status != "ACTIVE"
                    val hitVal: Boolean? = if (!isClosed) null else (status == "TP" || status == "BE" || pnl > 0.0)
                    val hitRes = when {
                        !isClosed -> "АКТИВНИЙ"
                        status == "TP" -> "ЗАЙШОВ (TP)"
                        status == "BE" -> "БЕЗУБИТОК (BE)"
                        status == "SL" -> "НЕ ЗАЙШОВ (SL)"
                        pnl > 0.0 -> "ЗАЙШОВ (+)"
                        else -> "НЕ ЗАЙШОВ (-)"
                    }
                    val rec = JSONObject().apply {
                        put("id", id)
                        put("ts", u.optLong("createdAt", System.currentTimeMillis()))
                        put("timeUtc", u.optString("time", ""))
                        put("symbol", u.optString("sym", ""))
                        put("tf", u.optString("tf", ""))
                        put("dir", u.optString("dir", ""))
                        put("strategy", u.optString("key", ""))
                        put("strategyName", u.optString("strategy", ""))
                        put("taken", true)
                        put("blockReason", "")
                        put("source", if (u.optBoolean("fromBg", false)) "BG" else "UI")
                        put("entry", u.optDouble("entry", 0.0))
                        put("origSl", u.optDouble("origSl", u.optDouble("sl", 0.0)))
                        put("sl", u.optDouble("sl", 0.0))
                        put("tp1", u.optDouble("tpTarget", 0.0))
                        put("tp2", 0.0)
                        put("status", status)
                        put("hitResult", hitRes)
                        if (hitVal != null) put("hit", hitVal) else put("hit", JSONObject.NULL)
                        put("pnlPct", Math.round(pnl * 1000.0) / 1000.0)
                        put("outcomeR", 0.0)
                        put("mfeR", 0.0)
                        put("maeR", 0.0)
                        put("durationMin", 0)
                        put("closedPrice", u.optDouble("closedPrice", 0.0))
                        put("reason", u.optString("reason", ""))
                        put("patterns", org.json.JSONArray())
                        put("indicators", JSONObject().apply {
                            put("aiProbPct", u.optInt("aiConfPct", 50))
                        })
                    }
                    merged.add(rec)
                }
            } catch (_: Exception) {}
        }

        merged.sortByDescending { it.optLong("ts", 0L) }

        // Build analytics summary for fast AI inspection
        var takenCnt = 0; var takenW = 0; var takenL = 0
        var shadowCnt = 0; var shadowW = 0; var shadowL = 0
        val byStrat = HashMap<String, IntArray>()   // [total, wins, losses]
        val byPattern = HashMap<String, IntArray>() // [total, wins, losses]
        val byBlock = HashMap<String, IntArray>()   // [total, wins, losses]

        for (r in merged) {
            val isTaken = r.optBoolean("taken", true)
            val hasHit = r.has("hit") && !r.isNull("hit")
            val hit = if (hasHit) r.optBoolean("hit", false) else null
            if (isTaken) {
                takenCnt++
                if (hit == true) takenW++ else if (hit == false) takenL++
            } else {
                shadowCnt++
                if (hit == true) shadowW++ else if (hit == false) shadowL++
                val br = r.optString("blockReason", "UNKNOWN").ifBlank { "UNKNOWN" }
                val bArr = byBlock.getOrPut(br) { IntArray(3) }
                bArr[0]++
                if (hit == true) bArr[1]++ else if (hit == false) bArr[2]++
            }
            val sk = r.optString("strategy", "UNKNOWN").ifBlank { "UNKNOWN" }
            val sArr = byStrat.getOrPut(sk) { IntArray(3) }
            sArr[0]++
            if (hit == true) sArr[1]++ else if (hit == false) sArr[2]++

            val pArr = r.optJSONArray("patterns")
            if (pArr != null) {
                for (j in 0 until pArr.length()) {
                    val pTag = pArr.optString(j, "")
                    if (pTag.isNotBlank()) {
                        val pa = byPattern.getOrPut(pTag) { IntArray(3) }
                        pa[0]++
                        if (hit == true) pa[1]++ else if (hit == false) pa[2]++
                    }
                }
            }
        }

        fun mapStatsToJson(m: Map<String, IntArray>): JSONObject {
            val o = JSONObject()
            for ((k, v) in m) {
                val closed = v[1] + v[2]
                val wr = if (closed > 0) Math.round(v[1] * 1000.0 / closed) / 10.0 else 0.0
                o.put(k, JSONObject().apply {
                    put("total", v[0])
                    put("wins", v[1])
                    put("losses", v[2])
                    put("winRatePct", wr)
                })
            }
            return o
        }

        val nowStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }.format(Date())

        val root = JSONObject().apply {
            put("format", "azymut_trade_audit_v1")
            put("exportedAtUtc", nowStr)
            put("appVersion", versionName)
            put("versionCode", versionCode)
            put("summary", JSONObject().apply {
                put("totalSignals", merged.size)
                put("takenCount", takenCnt)
                put("takenWins", takenW)
                put("takenLosses", takenL)
                put("takenWinRatePct", if (takenW + takenL > 0) Math.round(takenW * 1000.0 / (takenW + takenL)) / 10.0 else 0.0)
                put("shadowCount", shadowCnt)
                put("shadowWins", shadowW)
                put("shadowLosses", shadowL)
                put("shadowWinRatePct", if (shadowW + shadowL > 0) Math.round(shadowW * 1000.0 / (shadowW + shadowL)) / 10.0 else 0.0)
                put("byStrategy", mapStatsToJson(byStrat))
                put("byPattern", mapStatsToJson(byPattern))
                put("byBlockReason", mapStatsToJson(byBlock))
                put("byPeriod", JSONObject().apply {
                    val nowEvalMs = System.currentTimeMillis()
                    val periods = listOf(
                        Pair("1h", 60L * 60_000L),
                        Pair("1d", 24L * 60L * 60_000L),
                        Pair("7d", 7L * 24L * 60L * 60_000L),
                        Pair("14d", 14L * 24L * 60L * 60_000L),
                        Pair("30d", 30L * 24L * 60L * 60_000L),
                        Pair("60d", 60L * 24L * 60L * 60_000L),
                        Pair("90d", 90L * 24L * 60L * 60_000L),
                        Pair("120d", 120L * 24L * 60L * 60_000L)
                    )
                    for ((pKey, durMs) in periods) {
                        var pt = 0; var ptw = 0; var ptl = 0; var ptNetR = 0.0
                        var psCnt = 0; var psw = 0; var psl = 0
                        for (r in merged) {
                            val tsVal = r.optLong("ts", 0L)
                            if (tsVal <= 0L || nowEvalMs - tsVal > durMs) continue
                            val isT = r.optBoolean("taken", true)
                            val hasH = r.has("hit") && !r.isNull("hit")
                            val hVal = if (hasH) r.optBoolean("hit", false) else null
                            if (isT) {
                                pt++
                                if (hVal == true) ptw++ else if (hVal == false) ptl++
                                if (hasH) ptNetR += r.optDouble("outcomeR", 0.0)
                            } else {
                                psCnt++
                                if (hVal == true) psw++ else if (hVal == false) psl++
                            }
                        }
                        put(pKey, JSONObject().apply {
                            put("taken", pt)
                            put("takenWins", ptw)
                            put("takenLosses", ptl)
                            put("takenWinRatePct", if (ptw + ptl > 0) Math.round(ptw * 1000.0 / (ptw + ptl)) / 10.0 else 0.0)
                            put("takenNetR", Math.round(ptNetR * 100.0) / 100.0)
                            put("shadow", psCnt)
                            put("shadowWins", psw)
                            put("shadowLosses", psl)
                            put("shadowWinRatePct", if (psw + psl > 0) Math.round(psw * 1000.0 / (psw + psl)) / 10.0 else 0.0)
                        })
                    }
                })
            })
            val arrOut = org.json.JSONArray()
            for (r in merged) arrOut.put(r)
            put("signals", arrOut)
        }

        // Build UTF-8 BOM CSV with all 37 columns for instant table review
        val sb = StringBuilder("\uFEFF")
        sb.append("TimeUTC,Coin,TF,Dir,Mode,BlockReason,Strategy,Patterns,Result,Hit,OutcomeR,NetPnL%,MFE_R,MAE_R,DurationMin,Entry,OrigSL,SL,TP1,ClosedPrice,AI%,Score,RSI14,VolRatio,VolDelta%,OI_Delta%,OB_Imb%,LS_Ratio,LS_Delta,Funding%,ATR%,BTC_Corr,BTC_1H,HTF_1H,HTF_4H,HTF_1D,Reason\n")
        fun csvEsc(raw: String): String = "\"" + raw.replace("\"", "'").replace("\n", " ").replace("\r", " ") + "\""
        for (r in merged) {
            val ind = r.optJSONObject("indicators") ?: JSONObject()
            val pArr = r.optJSONArray("patterns")
            val pats = mutableListOf<String>()
            if (pArr != null) {
                for (j in 0 until pArr.length()) pats.add(pArr.optString(j, ""))
            }
            val hitCell = if (!r.has("hit") || r.isNull("hit")) "ACTIVE" else if (r.optBoolean("hit")) "YES" else "NO"
            val row = listOf(
                csvEsc(r.optString("timeUtc", "")),
                r.optString("symbol", ""),
                r.optString("tf", ""),
                r.optString("dir", ""),
                if (r.optBoolean("taken", true)) "TAKEN" else "SHADOW",
                csvEsc(r.optString("blockReason", "")),
                csvEsc(r.optString("strategyName", r.optString("strategy", ""))),
                csvEsc(pats.joinToString("|")),
                csvEsc(r.optString("hitResult", r.optString("status", ""))),
                hitCell,
                "%.2f".format(Locale.US, r.optDouble("outcomeR", 0.0)),
                "%.3f".format(Locale.US, r.optDouble("pnlPct", 0.0)),
                "%.2f".format(Locale.US, r.optDouble("mfeR", 0.0)),
                "%.2f".format(Locale.US, r.optDouble("maeR", 0.0)),
                r.optInt("durationMin", 0).toString(),
                "%.4f".format(Locale.US, r.optDouble("entry", 0.0)),
                "%.4f".format(Locale.US, r.optDouble("origSl", 0.0)),
                "%.4f".format(Locale.US, r.optDouble("sl", 0.0)),
                "%.4f".format(Locale.US, r.optDouble("tp1", 0.0)),
                "%.4f".format(Locale.US, r.optDouble("closedPrice", 0.0)),
                "%.1f".format(Locale.US, ind.optDouble("aiProbPct", 0.0)),
                ind.optInt("quantScore", 0).toString(),
                "%.2f".format(Locale.US, ind.optDouble("rsi14", 0.0)),
                "%.2f".format(Locale.US, ind.optDouble("volRatio", 0.0)),
                "%.2f".format(Locale.US, ind.optDouble("volDeltaPct", 0.0)),
                "%.2f".format(Locale.US, ind.optDouble("oiDeltaTfPct", 0.0)),
                "%.2f".format(Locale.US, ind.optDouble("obImbalancePct", 0.0)),
                "%.3f".format(Locale.US, ind.optDouble("aggLsRatio", 0.0)),
                "%.3f".format(Locale.US, ind.optDouble("aggLsDelta", 0.0)),
                "%.4f".format(Locale.US, ind.optDouble("fundingPct", 0.0)),
                "%.3f".format(Locale.US, ind.optDouble("atrPct", 0.0)),
                "%.2f".format(Locale.US, ind.optDouble("btcCorr", 0.0)),
                "%.2f".format(Locale.US, ind.optDouble("btc1hBias", 0.0)),
                "%.2f".format(Locale.US, ind.optDouble("htf1hBias", 0.0)),
                "%.2f".format(Locale.US, ind.optDouble("htf4hBias", 0.0)),
                "%.2f".format(Locale.US, ind.optDouble("htf1dBias", 0.0)),
                csvEsc(r.optString("reason", ""))
            )
            sb.append(row.joinToString(",")).append("\n")
        }

        val jsonOut = if (merged.size <= 1200) root.toString(2) else root.toString()
        Pair(jsonOut, sb.toString())
    }

    fun exportFullAiBackupJson(versionName: String, versionCode: Long): String {
        val root = JSONObject()
        val nowStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        root.put("format", "azymut_ai_transfer_v1")
        root.put("exportedAt", nowStr)
        root.put("appVersion", versionName)
        root.put("versionCode", versionCode)
        root.put("stopHuntEnabled", stopHuntEnabled)
        root.put("userDepositUsd", userDepositUsd)
        root.put("aiRiskAutoEnabled", aiRiskAutoEnabled)
        root.put("updateRepo", updateRepo)
        root.put("neuralWeightsJson", neuralWeightsJson ?: "")
        root.put("neuralMemoryJson", neuralMemoryJson ?: "")
        root.put("strategyProfilerJson", strategyProfilerJson ?: "")
        root.put("webviewBrainJson", webviewBrainJson)
        root.put("signalsHistoryJson", signalsHistoryJson)
        root.put("auditLogJson", auditLogJson)
        return root.toString()
    }

    fun importFullAiBackupJson(rawJson: String): Pair<Boolean, String> {
        return try {
            val obj = JSONObject(rawJson)
            val fmt = obj.optString("format", "")
            if (fmt == "azymut_ai_transfer_v1") {
                val parts = mutableListOf<String>()
                val nw = obj.optString("neuralWeightsJson", "")
                if (nw.isNotBlank()) { neuralWeightsJson = nw; parts.add("Ваги фонового ШІ") }
                val nm = obj.optString("neuralMemoryJson", "")
                if (nm.isNotBlank()) { neuralMemoryJson = nm; parts.add("Пам'ять фону (10k)") }
                val sp = obj.optString("strategyProfilerJson", "")
                if (sp.isNotBlank()) { strategyProfilerJson = sp; parts.add("Профайлер стратегій") }
                val wb = obj.optString("webviewBrainJson", "")
                if (wb.isNotBlank()) { webviewBrainJson = wb; parts.add("UI UltraAI + профілі") }
                val sh = obj.optString("signalsHistoryJson", "")
                if (sh.isNotBlank() && sh != "[]") { signalsHistoryJson = sh; parts.add("Історія сигналів") }
                val al = obj.optString("auditLogJson", "")
                if (al.isNotBlank() && al != "[]") { auditLogJson = al; parts.add("Аудит угод (індикатори/патерни)") }
                val repo = obj.optString("updateRepo", "")
                if (repo.isNotBlank()) updateRepo = AppUpdater.normalizeRepo(repo)
                if (obj.has("stopHuntEnabled")) stopHuntEnabled = obj.optBoolean("stopHuntEnabled", true)
                if (obj.has("userDepositUsd")) userDepositUsd = obj.optDouble("userDepositUsd", 1000.0)
                if (obj.has("aiRiskAutoEnabled")) aiRiskAutoEnabled = obj.optBoolean("aiRiskAutoEnabled", true)
                val dateStr = obj.optString("exportedAt", "")
                val summary = if (parts.isNotEmpty()) {
                    "Відновлено: ${parts.joinToString(", ")}" + if (dateStr.isNotBlank()) " (від $dateStr)" else ""
                } else {
                    "Файл порожній — дані ШІ не знайдено"
                }
                Pair(parts.isNotEmpty(), summary)
            } else if (obj.optString("version", "").startsWith("v3") && obj.has("W1")) {
                webviewBrainJson = rawJson
                Pair(true, "Імпортовано WebView UltraAI + профілі монет")
            } else {
                Pair(false, "Невідомий формат файлу. Оберіть файл Azymut_AI_Experience_*.azymut.json")
            }
        } catch (e: Exception) {
            Pair(false, "Помилка читання файлу: ${e.message}")
        }
    }

    fun getStorageStatsJson(): String = synchronized(fileLock) {
        return try {
            val names = listOf(
                "nn_weights_v38.json",
                "nn_memory_10k.json",
                "strat_profiler_v38.json",
                "webview_ai_brain_v18.json",
                "bg_signals_history.json",
                "signals_full_audit.json"
            )
            var totalBytes = 0L
            for (n in names) {
                val f = File(appCtx.filesDir, n)
                if (f.exists()) totalBytes += f.length()
            }
            val freeMb = appCtx.filesDir.usableSpace / (1024L * 1024L)
            JSONObject().apply {
                put("usedKb", (totalBytes / 1024.0))
                put("freeMb", freeMb)
                put("dir", appCtx.filesDir.absolutePath)
            }.toString()
        } catch (_: Exception) {
            "{}"
        }
    }
}
