package com.fastshare.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

/**
 * The same update flow the StudyNotes app uses: read the repository's latest GitHub Release,
 * compare it with the installed version, download the APK and hand it to Android's installer.
 */
data class UpdateInfo(
    val tag: String,
    val versionName: String,
    val versionCode: Int?,
    val notes: String,
    val apkUrl: String,
    val apkSizeBytes: Long,
    val pageUrl: String
)

object Updater {

    private const val API = "https://api.github.com/repos/ebrahimeltrawy2008-svg/Fastshare/releases/latest"
    private const val USER_AGENT = "FastShare-Updater"

    private val main = Handler(Looper.getMainLooper())

    /** Installed version name and code. */
    fun installed(context: Context): Pair<String, Int> = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        (info.versionName ?: "0") to
            (if (Build.VERSION.SDK_INT >= 28) info.longVersionCode.toInt() else info.versionCode)
    } catch (_: Exception) {
        "0" to 0
    }

    /** Compares versions number by number, so 2.0.42 beats 2.0.7 (a string compare says the opposite). */
    fun isNewer(candidate: String, current: String): Boolean {
        val left = numbers(candidate)
        val right = numbers(current)
        if (left.isEmpty() || right.isEmpty()) return false
        for (i in 0 until maxOf(left.size, right.size)) {
            val a = left.getOrElse(i) { 0 }
            val b = right.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    private fun numbers(version: String): List<Int> = version.trim()
        .removePrefix("v").removePrefix("V")
        .split('.', '-', '+', '_')
        .mapNotNull { part -> part.takeWhile { it.isDigit() }.takeIf { it.isNotEmpty() }?.toIntOrNull() }

    /** Asks GitHub for the latest release. Callbacks arrive on the main thread. */
    fun check(context: Context, onResult: (UpdateInfo?, String?) -> Unit) {
        Thread {
            try {
                val info = fetch()
                main.post { onResult(info, null) }
            } catch (e: Exception) {
                val msg = e.message ?: "Could not reach GitHub"
                main.post { onResult(null, msg) }
            }
        }.start()
    }

    private fun fetch(): UpdateInfo {
        val connection = URL(API).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 20_000
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        connection.setRequestProperty("User-Agent", USER_AGENT)
        try {
            val code = connection.responseCode
            if (code == 404) throw IOException("No release published yet")
            if (code != 200) throw IOException("GitHub answered HTTP $code")
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val root = JSONObject(body)
            val tag = root.optString("tag_name").trim()
            if (tag.isEmpty()) throw IOException("The release has no tag")
            val versionName = tag.removePrefix("v").removePrefix("V")
            var apkUrl: String? = null
            var apkSize = 0L
            val assets = root.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name")
                    if (apkUrl == null && name.endsWith(".apk", ignoreCase = true)) {
                        apkUrl = asset.optString("browser_download_url")
                        apkSize = asset.optLong("size")
                    }
                }
            }
            val url = apkUrl ?: throw IOException("The release has no APK file")
            return UpdateInfo(
                tag = tag,
                versionName = versionName,
                versionCode = numbers(versionName).lastOrNull(),
                notes = root.optString("body"),
                apkUrl = url,
                apkSizeBytes = apkSize,
                pageUrl = root.optString("html_url")
            )
        } finally {
            connection.disconnect()
        }
    }

    /** Downloads the APK into the app's own folder. Progress and result arrive on the main thread. */
    fun download(
        context: Context,
        info: UpdateInfo,
        onProgress: (Int) -> Unit,
        onResult: (File?, String?) -> Unit
    ) {
        Thread {
            var target: File? = null
            try {
                val folder = File(context.getExternalFilesDir(null) ?: context.cacheDir, "updates")
                    .apply { mkdirs() }
                folder.listFiles()?.forEach { old -> if (old.isFile && old.name.endsWith(".apk")) old.delete() }
                target = File(folder, "FastShare-${info.versionName}.apk")
                val connection = URL(info.apkUrl).openConnection() as HttpURLConnection
                connection.connectTimeout = 15_000
                connection.readTimeout = 30_000
                connection.instanceFollowRedirects = true
                connection.setRequestProperty("Accept", "application/octet-stream")
                connection.setRequestProperty("User-Agent", USER_AGENT)
                try {
                    val code = connection.responseCode
                    if (code !in 200..299) throw IOException("Download failed (HTTP $code)")
                    val total = connection.contentLengthLong.takeIf { it > 0 } ?: info.apkSizeBytes
                    var copied = 0L
                    var lastPercent = -1
                    connection.inputStream.use { input ->
                        target.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                                copied += read
                                if (total > 0) {
                                    val percent = ((copied * 100) / total).toInt().coerceIn(0, 100)
                                    if (percent != lastPercent) {
                                        lastPercent = percent
                                        main.post { onProgress(percent) }
                                    }
                                }
                            }
                        }
                    }
                    if (copied == 0L) throw IOException("The downloaded file was empty")
                    val file = target
                    main.post { onResult(file, null) }
                } finally {
                    connection.disconnect()
                }
            } catch (e: Exception) {
                target?.delete()
                val msg = e.message ?: "Download failed"
                main.post { onResult(null, msg) }
            }
        }.start()
    }

    fun canInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < 26 || context.packageManager.canRequestPackageInstalls()

    fun openInstallPermission(context: Context) {
        try {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + context.packageName))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
        }
    }
}
