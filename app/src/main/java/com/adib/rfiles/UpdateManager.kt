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
import java.security.MessageDigest

data class RFilesRelease(
    val versionCode: Long,
    val versionName: String,
    val downloadUrl: String,
    val sha256: String
)

object UpdateManager {
    private const val LATEST_RELEASE_API =
        "https://api.github.com/repos/adibraziq10-netizen/RFiles/releases/latest"

    private fun openConnection(url: String, timeout: Int = 15000): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = timeout
            readTimeout = timeout
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "RFiles-Android")
        }

    private fun fetchText(url: String): String {
        val connection = openConnection(url)
        try {
            val code = connection.responseCode
            if (code !in 200..299) error("GitHub gagal mengambil data (HTTP $code).")
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    fun checkLatest(context: Context): RFilesRelease? {
        val json = JSONObject(fetchText(LATEST_RELEASE_API))
        if (json.optBoolean("draft") || json.optBoolean("prerelease")) return null
        val tag = json.optString("tag_name")
        val releaseCode = tag.substringAfterLast('.').toLongOrNull()
            ?: error("Versi rilis GitHub tidak valid.")

        val packageInfo = if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageInfo(
                context.packageName,
                android.content.pm.PackageManager.PackageInfoFlags.of(0)
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0)
        }
        @Suppress("DEPRECATION")
        val installedCode = if (Build.VERSION.SDK_INT >= 28) {
            packageInfo.longVersionCode
        } else {
            packageInfo.versionCode.toLong()
        }
        if (releaseCode <= installedCode) return null

        val assets = json.getJSONArray("assets")
        var apkUrl: String? = null
        var checksumUrl: String? = null
        for (i in 0 until assets.length()) {
            val asset = assets.getJSONObject(i)
            when (asset.optString("name")) {
                "app-release.apk" -> apkUrl = asset.optString("browser_download_url")
                "app-release.apk.sha256" -> checksumUrl = asset.optString("browser_download_url")
            }
        }
        val downloadUrl = apkUrl?.takeIf { it.startsWith("https://") }
            ?: error("APK release tidak ditemukan atau URL tidak aman.")
        val checksumAssetUrl = checksumUrl?.takeIf { it.startsWith("https://") }
            ?: error("Checksum APK tidak ditemukan di release ini.")

        val checksumLine = fetchText(checksumAssetUrl).trim()
        val checksum = checksumLine.split(Regex("\\s+")).firstOrNull()?.lowercase().orEmpty()
        if (!checksum.matches(Regex("[a-f0-9]{64}"))) {
            error("Checksum APK dari GitHub tidak valid.")
        }
        return RFilesRelease(releaseCode, tag.removePrefix("v"), downloadUrl, checksum)
    }

    fun download(context: Context, release: RFilesRelease): File {
        val target = File(context.cacheDir, "rfiles-update.apk")
        val temporary = File(context.cacheDir, "rfiles-update.apk.part")
        temporary.delete()

        val connection = openConnection(release.downloadUrl, 30000)
        try {
            val code = connection.responseCode
            if (code !in 200..299) error("Unduhan gagal (HTTP $code).")
            connection.inputStream.use { input ->
                temporary.outputStream().buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                    output.flush()
                }
            }
        } catch (e: Exception) {
            temporary.delete()
            throw e
        } finally {
            connection.disconnect()
        }

        if (!temporary.isFile || temporary.length() < 1024L) {
            temporary.delete()
            error("File pembaruan tidak lengkap.")
        }

        val digest = MessageDigest.getInstance("SHA-256")
        temporary.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actual.equals(release.sha256, ignoreCase = true)) {
            temporary.delete()
            error("Verifikasi keamanan APK gagal. Unduhan dibatalkan.")
        }

        if (target.exists() && !target.delete()) {
            temporary.delete()
            error("Tidak dapat mengganti file pembaruan lama.")
        }
        if (!temporary.renameTo(target)) {
            temporary.delete()
            error("Tidak dapat menyiapkan file pembaruan.")
        }
        return target
    }

    fun install(context: Context, apk: File) {
        require(apk.isFile && apk.length() > 0L) { "File APK tidak tersedia." }
        val uri: Uri = FileProvider.getUriForFile(
            context,
            context.packageName + ".fileprovider",
            apk
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
