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

        @Volatile
        var cachedStatusJson: String = "{}"

        @Volatile
        var cachedSignalsJson: String = ""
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

    fun exportFullAiBackupJson(versionName: String, versionCode: Long): String {
        val root = JSONObject()
        val nowStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        root.put("format", "azymut_ai_transfer_v1")
        root.put("exportedAt", nowStr)
        root.put("appVersion", versionName)
        root.put("versionCode", versionCode)
        root.put("stopHuntEnabled", stopHuntEnabled)
        root.put("updateRepo", updateRepo)
        root.put("neuralWeightsJson", neuralWeightsJson ?: "")
        root.put("neuralMemoryJson", neuralMemoryJson ?: "")
        root.put("strategyProfilerJson", strategyProfilerJson ?: "")
        root.put("webviewBrainJson", webviewBrainJson)
        root.put("signalsHistoryJson", signalsHistoryJson)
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
                val repo = obj.optString("updateRepo", "")
                if (repo.isNotBlank()) updateRepo = AppUpdater.normalizeRepo(repo)
                if (obj.has("stopHuntEnabled")) stopHuntEnabled = obj.optBoolean("stopHuntEnabled", true)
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
                "bg_signals_history.json"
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
