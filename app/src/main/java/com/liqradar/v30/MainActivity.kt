package com.liqradar.v30

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: PrefsStore
    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var webView: WebView? = null
    private var pageLoaded = false
    private var pendingOpenSignals = false
    private var receiverRegistered = false

    private val importAiLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        ioScope.launch {
            val (ok, msg) = try {
                val raw = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                if (raw.isBlank()) {
                    Pair(false, "Обраний файл порожній")
                } else {
                    val res = prefs.importFullAiBackupJson(raw)
                    if (res.first) {
                        try {
                            sendBroadcast(Intent(MonitorService.ACTION_RELOAD_AI).setPackage(packageName))
                        } catch (_: Exception) {}
                    }
                    res
                }
            } catch (e: Exception) {
                Pair(false, "Помилка імпорту: ${e.message}")
            }
            val safeMsg = JSONObject.quote(msg)
            evalJs("window.onAiImportResult && window.onAiImportResult($ok, $safeMsg);")
        }
    }

    private val signalReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                MonitorService.ACTION_NEW_SIGNAL -> {
                    pushSignalsToWebView(openSignalsTab = false)
                }
                MonitorService.ACTION_SYNTH_TRAIN_DONE -> {
                    val rep = intent.getStringExtra("report_json") ?: "{}"
                    val quoted = JSONObject.quote(rep)
                    evalJs("window.onBgSynthTrainDone && window.onBgSynthTrainDone($quoted);")
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = PrefsStore(this)
        pendingOpenSignals = intent?.getBooleanExtra("open_signals_tab", false) == true

        if (Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }

        val svc = Intent(this, MonitorService::class.java)
        ContextCompat.startForegroundService(this, svc)

        val wv = WebView(this)
        webView = wv
        setContentView(wv)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            allowFileAccess = false
            allowContentAccess = false
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
        }
        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val uri = request?.url ?: return null
                if (uri.host == "appassets.androidplatform.net" && uri.path == "/assets/liqradar_v30.html") {
                    return try {
                        val stream = assets.open("liqradar_v30.html")
                        WebResourceResponse("text/html", "UTF-8", stream)
                    } catch (_: Exception) {
                        null
                    }
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                pageLoaded = true
                pushSignalsToWebView(openSignalsTab = pendingOpenSignals)
                pendingOpenSignals = false
            }
        }
        wv.webChromeClient = WebChromeClient()
        wv.addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        wv.loadUrl("https://appassets.androidplatform.net/assets/liqradar_v30.html")
    }

    override fun onStart() {
        super.onStart()
        if (!receiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(MonitorService.ACTION_NEW_SIGNAL)
                addAction(MonitorService.ACTION_SYNTH_TRAIN_DONE)
            }
            ContextCompat.registerReceiver(this, signalReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
        }
    }

    override fun onResume() {
        super.onResume()
        pushSignalsToWebView(openSignalsTab = false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val openTab = intent.getBooleanExtra("open_signals_tab", false)
        if (pageLoaded) {
            pushSignalsToWebView(openSignalsTab = openTab)
        } else if (openTab) {
            pendingOpenSignals = true
        }
    }

    override fun onStop() {
        if (receiverRegistered) {
            try { unregisterReceiver(signalReceiver) } catch (_: Exception) {}
            receiverRegistered = false
        }
        super.onStop()
    }

    override fun onDestroy() {
        ioScope.cancel()
        webView?.destroy()
        webView = null
        super.onDestroy()
    }

    private fun evalJs(js: String) {
        val wv = webView ?: return
        if (!pageLoaded) return
        runOnUiThread {
            try {
                wv.evaluateJavascript(js, null)
            } catch (_: Exception) {}
        }
    }

    private fun pushSignalsToWebView(openSignalsTab: Boolean) {
        val js = if (openSignalsTab) {
            "window.openSignalsTabFromPush ? window.openSignalsTabFromPush() : (window.syncBgSignalsFromAndroid && window.syncBgSignalsFromAndroid(false));"
        } else {
            "window.syncBgSignalsFromAndroid && window.syncBgSignalsFromAndroid(false);"
        }
        evalJs(js)
    }

    private fun openBatteryOptimizationSettings() {
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {}
    }

    private fun saveToDownloadsIfSupported(fileName: String, mimeType: String, content: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
            resolver.openOutputStream(uri)?.use { os ->
                os.write(content.toByteArray(Charsets.UTF_8))
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun exportTradeAuditInternal(uiSignalsJson: String) {
        ioScope.launch {
            try {
                val (vName, vCode) = AppUpdater.getInstalledVersion(this@MainActivity)
                val (auditJson, auditCsv) = prefs.buildAuditExportFiles(vName, vCode, uiSignalsJson)
                val stamp = SimpleDateFormat("yyyy-MM-dd_HHmm", Locale.getDefault()).format(Date())
                val jsonName = "Azymut_Trade_Audit_${stamp}.json"
                val csvName = "Azymut_Trade_Audit_${stamp}.csv"

                val savedDlJson = saveToDownloadsIfSupported(jsonName, "application/json", auditJson)
                val savedDlCsv = saveToDownloadsIfSupported(csvName, "text/csv", auditCsv)

                val shareDir = File(cacheDir, "share").apply { mkdirs() }
                val jsonFile = File(shareDir, jsonName).apply { writeText(auditJson, Charsets.UTF_8) }
                val csvFile = File(shareDir, csvName).apply { writeText(auditCsv, Charsets.UTF_8) }

                val jsonUri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", jsonFile)
                val csvUri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", csvFile)
                val uris = ArrayList<Uri>().apply { add(jsonUri); add(csvUri) }

                val dlNote = if (savedDlJson || savedDlCsv) "Збережено в Завантаження (Downloads) + відкрито меню передачі!" else "Готово до збереження/передачі!"
                val safeMsg = JSONObject.quote(dlNote)
                evalJs("window.onAuditExportDone && window.onAuditExportDone(true, $safeMsg);")

                runOnUiThread {
                    try {
                        val shareIntent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                            type = "*/*"
                            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                            putExtra(Intent.EXTRA_SUBJECT, "Azymut v$vName — Повний Аудит Угод (Індикатори + Патерни)")
                            putExtra(Intent.EXTRA_TEXT, "Повний журнал усіх сигналів (TAKEN + SHADOW) з індикаторами, патернами та статусами ЗАЙШОВ/НЕ ЗАЙШОВ.")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(Intent.createChooser(shareIntent, "Зберегти або Надіслати Аудит Угод (JSON + CSV)"))
                    } catch (e: Exception) {
                        val err = JSONObject.quote("Файли збережено в Downloads, помилка меню: ${e.message}")
                        evalJs("window.onAuditExportDone && window.onAuditExportDone(true, $err);")
                    }
                }
            } catch (e: Exception) {
                val err = JSONObject.quote("Помилка експорту аудиту: ${e.message}")
                evalJs("window.onAuditExportDone && window.onAuditExportDone(false, $err);")
            }
        }
    }

    private fun shareExperienceInternal(includeLink: Boolean, latestWebViewBrainJson: String) {
        ioScope.launch {
            try {
                if (latestWebViewBrainJson.isNotBlank()) {
                    prefs.webviewBrainJson = latestWebViewBrainJson
                }
                val (vName, vCode) = AppUpdater.getInstalledVersion(this@MainActivity)
                val shareDir = File(cacheDir, "share").apply { mkdirs() }
                val stamp = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())

                val aiFile = File(shareDir, "Azymut_AI_Experience_${stamp}.azymut.json")
                aiFile.writeText(prefs.exportFullAiBackupJson(vName, vCode), Charsets.UTF_8)
                val aiUri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", aiFile)
                val repoUrl = "https://github.com/${prefs.updateRepo}/releases/latest"

                runOnUiThread {
                    try {
                        val extraText = if (includeLink) {
                            "Повний досвід ШІ Azymut v$vName (.azymut.json). Посилання на програму: $repoUrl — встановіть додаток, відкрийте вкладку «ШІ» та імпортуйте цей файл."
                        } else {
                            "Повний досвід ШІ Azymut v$vName. На іншому телефоні у вкладці «ШІ» натисніть «Імпортувати досвід ШІ» та оберіть цей файл."
                        }
                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "application/json"
                            putExtra(Intent.EXTRA_STREAM, aiUri)
                            putExtra(Intent.EXTRA_SUBJECT, "Azymut v$vName — Досвід ШІ")
                            putExtra(Intent.EXTRA_TEXT, extraText)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(Intent.createChooser(shareIntent, "Передати Досвід ШІ"))
                    } catch (e: Exception) {
                        val msg = JSONObject.quote("Помилка відкриття меню передачі: ${e.message}")
                        evalJs("window.onAiShareError && window.onAiShareError($msg);")
                    }
                }
            } catch (e: Exception) {
                val msg = JSONObject.quote("Помилка підготовки передачі: ${e.message}")
                evalJs("window.onAiShareError && window.onAiShareError($msg);")
            }
        }
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun runBgSyntheticTraining(scenariosCount: Int): Boolean {
            return try {
                val i = Intent(MonitorService.ACTION_RUN_SYNTH_TRAIN).setPackage(packageName)
                i.putExtra("count", scenariosCount.coerceIn(1200, 12000))
                sendBroadcast(i)
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun getStatusJson(): String = PrefsStore.cachedStatusJson

        @JavascriptInterface
        fun getNewsIntelJson(): String = NewsSentimentEngine.cachedIntel.toJson()

        @JavascriptInterface
        fun exportTradeAuditReport(uiSignalsJson: String): Boolean {
            exportTradeAuditInternal(uiSignalsJson)
            return true
        }

        @JavascriptInterface
        fun getAuditSummaryJson(): String = prefs.getAuditSummaryJson()

        @JavascriptInterface
        fun recordUiAuditSignal(auditJson: String): Boolean {
            return try {
                if (auditJson.isNotBlank()) prefs.appendAuditRecord(JSONObject(auditJson))
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun markBgSignalClosed(sigId: String, status: String, exitPrice: Double, pnlPct: Double) {
            if (sigId.isNotBlank()) {
                prefs.markSignalClosedInHistory(sigId, status.ifBlank { "ЗАКРИТИ" }, exitPrice, pnlPct)
            }
        }

        @JavascriptInterface
        fun getBgSignalsJson(): String = prefs.signalsHistoryJson

        @JavascriptInterface
        fun clearClosedBgSignals(): Int {
            return prefs.clearClosedSignalsInHistory()
        }

        @JavascriptInterface
        fun clearBgSignals(): Boolean {
            prefs.signalsHistoryJson = "[]"
            try {
                sendBroadcast(Intent(MonitorService.ACTION_CLEAR_SIGNALS).setPackage(packageName))
            } catch (_: Exception) {}
            return true
        }

        @JavascriptInterface
        fun sendTelegramNative(token: String, chatId: String, message: String, isTest: Boolean): Boolean {
            if (token.isBlank() || chatId.isBlank() || message.isBlank()) return false
            ioScope.launch {
                val ok = ExchangeClient.sendTelegram(token, chatId, message)
                if (isTest) {
                    evalJs("window.onTgTestNativeResult && window.onTgTestNativeResult($ok);")
                }
            }
            return true
        }

        @JavascriptInterface
        fun saveWebViewBrain(json: String): Boolean {
            prefs.webviewBrainJson = json
            return true
        }

        @JavascriptInterface
        fun loadWebViewBrain(): String = prefs.webviewBrainJson

        @JavascriptInterface
        fun getStorageStatsJson(): String = prefs.getStorageStatsJson()

        @JavascriptInterface
        fun shareAiAndApp(includeApk: Boolean, latestWebViewBrainJson: String): Boolean {
            shareExperienceInternal(includeApk, latestWebViewBrainJson)
            return true
        }

        @JavascriptInterface
        fun pickAndImportAiBackup(): Boolean {
            runOnUiThread {
                try {
                    importAiLauncher.launch(arrayOf("application/json", "application/octet-stream", "*/*"))
                } catch (_: Exception) {}
            }
            return true
        }

        @JavascriptInterface
        fun getAppVersionJson(): String {
            val (vName, vCode) = AppUpdater.getInstalledVersion(this@MainActivity)
            return JSONObject().apply {
                put("versionName", vName)
                put("versionCode", vCode)
                put("updateRepo", prefs.updateRepo)
            }.toString()
        }

        @JavascriptInterface
        fun setUpdateRepo(repoRaw: String): String {
            val norm = AppUpdater.normalizeRepo(repoRaw)
            prefs.updateRepo = norm
            return norm
        }

        @JavascriptInterface
        fun checkAppUpdate(repoOverride: String): Boolean {
            val targetRepo = if (repoOverride.isNotBlank()) {
                val n = AppUpdater.normalizeRepo(repoOverride)
                if (n.isNotBlank()) prefs.updateRepo = n
                n
            } else {
                prefs.updateRepo
            }
            ioScope.launch {
                val res = AppUpdater.checkForUpdate(this@MainActivity, targetRepo)
                val quoted = JSONObject.quote(res.toString())
                evalJs("window.onAppUpdateCheck && window.onAppUpdateCheck($quoted);")
            }
            return true
        }

        @JavascriptInterface
        fun downloadAndInstallUpdate(apkUrl: String): Boolean {
            ioScope.launch {
                AppUpdater.downloadAndInstallApk(this@MainActivity, apkUrl) { pct, msg ->
                    val safeMsg = JSONObject.quote(msg)
                    evalJs("window.onAppUpdateProgress && window.onAppUpdateProgress($pct, $safeMsg);")
                }
            }
            return true
        }

        @JavascriptInterface
        fun saveTelegram(token: String, chatId: String) {
            prefs.tgToken = token
            prefs.tgChatId = chatId
        }

        @JavascriptInterface
        fun getTgToken(): String = prefs.tgToken

        @JavascriptInterface
        fun getTgChatId(): String = prefs.tgChatId

        @JavascriptInterface
        fun setStopHunt(enabled: Boolean) {
            prefs.stopHuntEnabled = enabled
        }

        @JavascriptInterface
        fun setUserDeposit(depositUsd: Double): Double {
            prefs.userDepositUsd = depositUsd
            return prefs.userDepositUsd
        }

        @JavascriptInterface
        fun getUserDeposit(): Double = prefs.userDepositUsd

        @JavascriptInterface
        fun setAiRiskAuto(enabled: Boolean): Boolean {
            prefs.aiRiskAutoEnabled = enabled
            return prefs.aiRiskAutoEnabled
        }

        @JavascriptInterface
        fun getAiRiskAuto(): Boolean = prefs.aiRiskAutoEnabled

        @JavascriptInterface
        fun requestBackgroundMode(): Boolean {
            runOnUiThread { openBatteryOptimizationSettings() }
            return true
        }

        @JavascriptInterface
        fun isBackgroundUnrestricted(): Boolean {
            return try {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                pm.isIgnoringBatteryOptimizations(packageName)
            } catch (_: Exception) { false }
        }
    }
}
