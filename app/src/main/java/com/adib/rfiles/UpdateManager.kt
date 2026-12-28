package com.adib.rfiles

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class RFilesRelease(val versionCode: Long, val versionName: String, val downloadUrl: String)

object UpdateManager {
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/adibraziq10-netizen/RFiles/releases/latest"

    fun checkLatest(context: Context): RFilesRelease? {
        val connection = (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"; connectTimeout = 12000; readTimeout = 12000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "RFiles-Android")
        }
        try {
            if (connection.responseCode !in 200..299) error("GitHub gagal memeriksa pembaruan (HTTP " + connection.responseCode + ").")
            val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            val tag = json.optString("tag_name")
            val releaseCode = tag.substringAfterLast('.').toLongOrNull() ?: error("Versi rilis GitHub tidak valid.")
            val packageInfo = if (Build.VERSION.SDK_INT >= 33) context.packageManager.getPackageInfo(context.packageName, android.content.pm.PackageManager.PackageInfoFlags.of(0)) else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            @Suppress("DEPRECATION")
            val installedCode = if (Build.VERSION.SDK_INT >= 28) packageInfo.longVersionCode else packageInfo.versionCode.toLong()
            if (releaseCode <= installedCode) return null
            val assets = json.getJSONArray("assets")
            for (i in 0 until assets.length()) {
                val asset = assets.getJSONObject(i)
                if (asset.optString("name") == "app-release.apk") return RFilesRelease(releaseCode, tag.removePrefix("v"), asset.getString("browser_download_url"))
            }
            error("APK release tidak ditemukan di GitHub Releases.")
        } finally { connection.disconnect() }
    }

    fun download(context: Context, release: RFilesRelease): File {
        val target = File(context.cacheDir, "rfiles-update.apk")
        val connection = (URL(release.downloadUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000; readTimeout = 30000; instanceFollowRedirects = true
            setRequestProperty("User-Agent", "RFiles-Android")
        }
        try {
            if (connection.responseCode !in 200..299) error("Unduhan gagal (HTTP " + connection.responseCode + ").")
            connection.inputStream.use { input -> target.outputStream().buffered().use { output -> input.copyTo(output, 64 * 1024) } }
        } finally { connection.disconnect() }
        if (!target.isFile || target.length() < 1024L) { target.delete(); error("File pembaruan tidak lengkap.") }
        return target
    }

    fun install(context: Context, apk: File) {
        val uri: Uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}