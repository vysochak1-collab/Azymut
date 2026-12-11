package com.liqradar.v30

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.pm.PackageInfoCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

object AppUpdater {

    fun getInstalledVersion(context: Context): Pair<String, Long> {
        return try {
            val pInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            val vName = pInfo.versionName ?: "1.30"
            val vCode = PackageInfoCompat.getLongVersionCode(pInfo)
            Pair(vName, vCode)
        } catch (_: Exception) {
            Pair("1.30", 33L)
        }
    }

    fun normalizeRepo(raw: String): String {
        var s = raw.trim()
        s = s.removePrefix("https://github.com/").removePrefix("http://github.com/").removePrefix("github.com/")
        s = s.removeSuffix(".git").trim('/')
        val parts = s.split("/").filter { it.isNotBlank() }
        return if (parts.size >= 2) {
            val owner = parts[0]
            val repoName = if (parts[1].equals("azymut", ignoreCase = true)) "Azymut" else parts[1]
            "$owner/$repoName"
        } else ""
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
            out.put("error", "Вкажіть ваш GitHub-репозиторій (наприклад: vysochak1-collab/Azymut)")
            return out
        }
        out.put("repo", repo)

        return try {
            val latestTxt = httpGetText("https://api.github.com/repos/$repo/releases/latest")
            val rel: JSONObject = if (!latestTxt.isNullOrBlank()) {
                JSONObject(latestTxt)
            } else {
                val listTxt = httpGetText("https://api.github.com/repos/$repo/releases?per_page=1")
                val arr = if (!listTxt.isNullOrBlank()) org.json.JSONArray(listTxt) else null
                if (arr != null && arr.length() > 0) arr.getJSONObject(0)
                else return out.apply { put("error", "Релізів ще немає або невірна адреса $repo") }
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
            onProgress(100, "Відкриття завантаження APK у браузері Android...")
            val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(apkUrl)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(viewIntent)
        } catch (e: Exception) {
            onProgress(-1, "Не вдалося відкрити посилання оновлення: ${e.message}")
        }
    }

    private fun openFollowingRedirects(startUrl: String): HttpURLConnection? {
        var urlStr = startUrl
        for (hop in 0 until 6) {
            val conn = URL(urlStr).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 10000
            conn.readTimeout = 20000
            conn.setRequestProperty("User-Agent", "AzymutUpdater/1.30")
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
