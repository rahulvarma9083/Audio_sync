package com.audiosync.dual

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Free, zero-server in-app updater backed by GitHub Releases.
 *
 * Security guarantees:
 *  - HTTPS only; strictly validates download host is GitHub.
 *  - Installs strictly through Android's system package installer via FileProvider,
 *    so Android verifies the APK signature matches before allowing an upgrade.
 *  - Never installs silently without user tapping Update.
 */
object AppUpdater {

    private const val RELEASES_LATEST_URL =
        "https://api.github.com/repos/rahulvarma9083/Audio_sync/releases/latest"

    private val ALLOWED_HOSTS = setOf(
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com"
    )

    data class UpdateInfo(
        val version: String,
        val apkUrl: String,
        val notes: String
    )

    /** Returns positive if [remote] is newer than [local], 0 if equal, negative otherwise. */
    fun compareVersions(remote: String, local: String): Int {
        val r = remote.trim().removePrefix("v").removePrefix("V").split(".").mapNotNull { it.toIntOrNull() }
        val l = local.trim().removePrefix("v").removePrefix("V").split(".").mapNotNull { it.toIntOrNull() }
        val max = maxOf(r.size, l.size)
        for (i in 0 until max) {
            val rv = r.getOrElse(i) { 0 }
            val lv = l.getOrElse(i) { 0 }
            if (rv != lv) return rv.compareTo(lv)
        }
        return 0
    }

    fun isAllowedApkUrl(urlStr: String): Boolean {
        return try {
            val url = URL(urlStr)
            url.protocol.equals("https", ignoreCase = true) &&
                isAllowedHost(url.host) &&
                url.path.lowercase().endsWith(".apk")
        } catch (_: Exception) {
            false
        }
    }

    /** GitHub Releases redirects signed asset downloads to UUID paths without ".apk". */
    fun isAllowedRedirectUrl(urlStr: String): Boolean {
        return try {
            val url = URL(urlStr)
            url.protocol.equals("https", ignoreCase = true) && isAllowedHost(url.host)
        } catch (_: Exception) {
            false
        }
    }

    private fun isAllowedHost(host: String): Boolean {
        val h = host.lowercase()
        return ALLOWED_HOSTS.any { h == it } || h.endsWith(".githubusercontent.com")
    }

    /** Checks GitHub Releases for a newer APK. Returns null if up-to-date, offline, or no APK asset. */
    fun checkForUpdate(currentVersion: String): UpdateInfo? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(RELEASES_LATEST_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 5000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "AudioSync-Android")
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val tag = json.optString("tag_name", "").trim()
            if (tag.isEmpty() || compareVersions(tag, currentVersion) <= 0) return null

            val assets = json.optJSONArray("assets") ?: return null
            var apkUrl: String? = null
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name", "")
                val dl = asset.optString("browser_download_url", "")
                if (name.lowercase().endsWith(".apk") && isAllowedApkUrl(dl)) {
                    apkUrl = dl
                    break
                }
            }
            val url = apkUrl ?: return null
            val notes = json.optString("body", "").trim().take(240)
            UpdateInfo(version = tag.removePrefix("v").removePrefix("V"), apkUrl = url, notes = notes)
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** Downloads [apkUrl] to app cache/updates/audiosync-update.apk. Returns file or null on failure. */
    fun downloadApk(context: Context, apkUrl: String): File? {
        if (!isAllowedApkUrl(apkUrl)) return null
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val outFile = File(dir, "audiosync-update.apk")
        var currentUrl = apkUrl
        var redirects = 0
        while (redirects < 5) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 10000
                    readTimeout = 30000
                    setRequestProperty("User-Agent", "AudioSync-Android")
                }
                val code = conn.responseCode
                if (code in 301..308) {
                    val loc = conn.getHeaderField("Location") ?: return null
                    if (!isAllowedRedirectUrl(loc)) return null
                    currentUrl = loc
                    redirects++
                    continue
                }
                if (code != HttpURLConnection.HTTP_OK) return null
                conn.inputStream.use { input ->
                    outFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                return if (outFile.length() > 100_000L) outFile else null
            } catch (_: Exception) {
                outFile.delete()
                return null
            } finally {
                conn?.disconnect()
            }
        }
        return null
    }

    /**
     * Installs [apkFile] directly via Android's native [PackageInstaller.Session] API
     * (skips the "Open with Package Installer" chooser and avoids hung installs).
     */
    fun promptInstall(context: Context, apkFile: File): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            return false
        }
        return try {
            val pi = context.packageManager.packageInstaller
            // Abandon any stale abandoned sessions from earlier interrupted updates
            try {
                for (info in pi.mySessions) {
                    if (!info.isActive) {
                        pi.abandonSession(info.sessionId)
                    }
                }
            } catch (_: Exception) {
            }

            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(context.packageName)
            }
            val sessionId = pi.createSession(params)
            pi.openSession(sessionId).use { session ->
                apkFile.inputStream().use { input ->
                    session.openWrite("audiosync.apk", 0, apkFile.length()).use { out ->
                        input.copyTo(out)
                        session.fsync(out)
                    }
                }
                val intent = Intent(context, UpdateInstallReceiver::class.java)
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
                val pending = PendingIntent.getBroadcast(context, sessionId, intent, flags)
                session.commit(pending.intentSender)
            }
            true
        } catch (_: Exception) {
            false
        }
    }
}
