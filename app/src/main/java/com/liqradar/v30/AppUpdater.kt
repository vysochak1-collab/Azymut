package com.liqradar.v30

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

object AppUpdater {

    fun getInstalledVersion(context: Context): Pair<String, Long> {
        return try {
            val pInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            val vName = pInfo.versionName ?: "1.23"
            val vCode = PackageInfoCompat.getLongVersionCode(pInfo)
            Pair(vName, vCode)
        } catch (_: Exception) {
            Pair("1.23", 24L)
        }
    }

    fun normalizeRepo(raw: String): String {
        var s = raw.trim()
        s = s.removePrefix("https://github.com/").removePrefix("http://github.com/").removePrefix("github.com/")
        s = s.removeSuffix(".git").trim('/')
        val parts = s.split("/").filter { it.isNotBlank() }
        return if (parts.size >= 2) "${parts[0]}/${parts[1]}" else ""
    }

    private fun parseVersionScore(ver: String): Long {
        val nums = Regex("\\d+").findAll(ver).mapNotNull { it.value.toLongOrNull() }.toList()
        val major = nums.getOrElse(0) { 0L }
        val minor = nums.getOrElse(1) { 0L }
        val patch = nums.getOrElse(2) { 0L }
        return major * 1_000_000L + minor * 1_000L + patch
    }

    fun checkForUpdate(context: Context, repoRaw: String): JSONObject {
        val (curName, curCode) = getInstalledVersion(context)
        val out = JSONObject().apply {
            put("ok", false)
            put("hasUpdate", false)
            put("currentVersion", curName)
            put("currentCode", curCode)
        }
        val repo = normalizeRepo(if (repoRaw.isBlank()) "vysochak1-collab/Azymut" else repoRaw)
        if (repo.isBlank()) {
            out.put("error", "Вкажіть ваш GitHub-репозиторій (наприклад: username/azymut)")
            return out
        }
        out.put("repo", repo)

        return try {
            var rel: JSONObject? = null
            val latestTxt = httpGetText("https://api.github.com/repos/$repo/releases/latest")
            if (!latestTxt.isNullOrBlank()) {
                rel = JSONObject(latestTxt)
            } else {
                val listTxt = httpGetText("https://api.github.com/repos/$repo/releases?per_page=1")
                if (!listTxt.isNullOrBlank()) {
                    val arr = org.json.JSONArray(listTxt)
                    if (arr.length() > 0) rel = arr.getJSONObject(0)
                }
            }
            if (rel == null) {
                return out.apply { put("error", "Релізів ще немає або невірна адреса $repo (перевірте, що репозиторій публічний і в Actions горить зелена галочка)") }
            }
            val tagName = rel.optString("tag_name", "").removePrefix("v").removePrefix("V")
            val releaseNotes = rel.optString("body", "")
            val assets = rel.optJSONArray("assets")

            var apkUrl = ""
            var apkSizeMb = 0.0
            var versionJsonUrl = ""

            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    val name = a.optString("name", "")
                    val url = a.optString("browser_download_url", "")
                    if (name.endsWith(".apk", ignoreCase = true) && apkUrl.isBlank()) {
                        apkUrl = url
                        apkSizeMb = a.optLong("size", 0L) / (1024.0 * 1024.0)
                    } else if (name.equals("version.json", ignoreCase = true)) {
                        versionJsonUrl = url
                    }
                }
            }

            if (apkUrl.isBlank()) {
                out.put("error", "У релізі v$tagName не знайдено APK-файл")
                return out
            }

            var remoteCode = 0L
            var remoteName = tagName
            if (versionJsonUrl.isNotBlank()) {
                try {
                    val vjTxt = httpGetText(versionJsonUrl)
                    if (!vjTxt.isNullOrBlank()) {
                        val vj = JSONObject(vjTxt)
                        remoteCode = vj.optLong("versionCode", 0L)
                        val vn = vj.optString("versionName", "")
                        if (vn.isNotBlank()) remoteName = vn
                    }
                } catch (_: Exception) {}
            }

            val hasUpdate = if (remoteCode > 0L) {
                remoteCode > curCode
            } else {
                parseVersionScore(remoteName) > parseVersionScore(curName)
            }

            out.put("ok", true)
            out.put("hasUpdate", hasUpdate)
            out.put("latestVersion", remoteName)
            out.put("latestCode", remoteCode)
            out.put("apkUrl", apkUrl)
            out.put("apkSizeMb", Math.round(apkSizeMb * 100.0) / 100.0)
            out.put("releaseNotes", releaseNotes)
            out
        } catch (e: Exception) {
            out.put("error", "Помилка перевірки оновлень: ${e.message}")
            out
        }
    }

    fun downloadAndInstallApk(
        context: Context,
        apkUrl: String,
        onProgress: (Int, String) -> Unit
    ) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
                onProgress(-2, "Дозвольте встановлення оновлень для Azymut у вікні Android, а потім натисніть «Оновити» ще раз.")
                val permIntent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                    data = Uri.parse("package:${context.packageName}")
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                context.startActivity(permIntent)
                return
            }

            onProgress(2, "Підключення до сервера оновлень...")
            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val dstFile = File(updatesDir, "azymut_update.apk")
            if (dstFile.exists()) dstFile.delete()

            val conn = openFollowingRedirects(apkUrl)
                ?: run {
                    onProgress(-1, "Не вдалося підключитись до файлу оновлення")
                    return
                }

            val totalBytes = conn.contentLengthLong
            var downloaded = 0L
            var lastReported = -1

            conn.inputStream.use { input ->
                FileOutputStream(dstFile).use { output ->
                    val buf = ByteArray(16384)
                    while (true) {
                        val read = input.read(buf)
                        if (read == -1) break
                        output.write(buf, 0, read)
                        downloaded += read
                        if (totalBytes > 0L) {
                            val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(1, 99)
                            if (pct != lastReported && (pct - lastReported >= 3 || pct >= 99)) {
                                lastReported = pct
                                onProgress(pct, "Завантаження оновлення: $pct% (${"%.1f".format(downloaded / 1048576.0)} МБ)")
                            }
                        }
                    }
                }
            }
            conn.disconnect()

            if (!dstFile.exists() || dstFile.length() < 100_000L) {
                onProgress(-1, "Завантажений APK пошкоджено або занадто малий")
                return
            }

            onProgress(100, "Завантажено! Запуск інсталятора Android...")
            val apkUri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", dstFile)
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(installIntent)
        } catch (e: Exception) {
            onProgress(-1, "Помилка оновлення: ${e.message}")
        }
    }

    private fun openFollowingRedirects(startUrl: String): HttpURLConnection? {
        var urlStr = startUrl
        for (hop in 0 until 6) {
            val conn = URL(urlStr).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 10000
            conn.readTimeout = 20000
            conn.setRequestProperty("User-Agent", "AzymutUpdater/1.23")
            if (urlStr.contains("api.github.com")) conn.setRequestProperty("Accept", "application/vnd.github+json")
            val code = conn.responseCode
            if (code in 301..308) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) return null
                urlStr = loc
            } else if (code == 200) {
                return conn
            } else {
                conn.disconnect()
                return null
            }
        }
        return null
    }

    private fun httpGetText(urlStr: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = openFollowingRedirects(urlStr) ?: return null
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
