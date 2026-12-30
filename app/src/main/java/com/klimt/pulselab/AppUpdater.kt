package com.klimt.pulselab

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import org.json.JSONObject
import java.io.BufferedInputStream
import java.net.HttpURLConnection
import java.net.URL

data class UpdateInfo(
    val tagName: String,
    val versionName: String,
    val apkUrl: String,
    val apkName: String,
    val apkSizeBytes: Long,
    val releaseNotes: String,
    val releasePageUrl: String
)

/**
 * Pure Android SDK in-app updater backed by public GitHub Releases.
 * - Checks releases/latest via HttpURLConnection on a background thread.
 * - Streams APK directly into PackageInstaller.Session (no FileProvider/AndroidX needed).
 * - Handles GitHub redirects, Android 13-17 RECEIVER_NOT_EXPORTED, and install permission prompts.
 */
class AppUpdater(
    private val context: Context,
    private val currentVersion: String
) {
    companion object {
        private const val REPO = "bambadooma-star/klimt-pulselab"
        private const val LATEST_API_URL = "https://api.github.com/repos/$REPO/releases/latest"
        private const val ACTION_INSTALL_STATUS = "com.klimt.pulselab.ACTION_INSTALL_STATUS"
        private const val MAX_REDIRECTS = 6
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var receiverRegistered = false
    private var installStatusCallback: ((String, Boolean) -> Unit)? = null
    @Volatile private var busyDownloading = false

    private val installReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
            when (status) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirmIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    } else {
                        intent.getParcelableExtra(Intent.EXTRA_INTENT)
                    }
                    if (confirmIntent != null) {
                        confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        try {
                            ctx.startActivity(confirmIntent)
                            installStatusCallback?.invoke("אשר את ההתקנה בחלון המערכת", false)
                        } catch (_: Exception) {
                            installStatusCallback?.invoke("לא ניתן לפתוח מסך התקנה", true)
                        }
                    }
                }
                PackageInstaller.STATUS_SUCCESS -> {
                    installStatusCallback?.invoke("העדכון הותקן בהצלחה ✓", false)
                }
                PackageInstaller.STATUS_FAILURE_ABORTED -> {
                    installStatusCallback?.invoke("העדכון בוטל", false)
                }
                else -> {
                    val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "שגיאה ($status)"
                    installStatusCallback?.invoke("ההתקנה נכשלה: $msg", true)
                }
            }
        }
    }

    private fun ensureReceiverRegistered() {
        if (receiverRegistered) return
        val filter = IntentFilter(ACTION_INSTALL_STATUS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(installReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(installReceiver, filter)
        }
        receiverRegistered = true
    }

    fun unregister() {
        if (!receiverRegistered) return
        try {
            context.unregisterReceiver(installReceiver)
        } catch (_: Exception) {}
        receiverRegistered = false
        installStatusCallback = null
    }

    fun isNewerVersion(remote: String, local: String): Boolean {
        val r = parseVersionParts(remote)
        val l = parseVersionParts(local)
        val maxLen = maxOf(r.size, l.size)
        for (i in 0 until maxLen) {
            val rv = r.getOrElse(i) { 0 }
            val lv = l.getOrElse(i) { 0 }
            if (rv != lv) return rv > lv
        }
        return false
    }

    private fun parseVersionParts(v: String): List<Int> {
        val cleaned = v.trim().removePrefix("v").removePrefix("V")
            .substringBefore("-").substringBefore("+")
        return cleaned.split(".").mapNotNull { it.toIntOrNull() }
    }

    fun checkForUpdates(onResult: (update: UpdateInfo?, isLatest: Boolean, error: String?) -> Unit) {
        Thread {
            var conn: HttpURLConnection? = null
            try {
                conn = openWithRedirects(
                    LATEST_API_URL,
                    accept = "application/vnd.github+json",
                    connectTimeoutMs = 8000,
                    readTimeoutMs = 10000
                )
                val code = conn.responseCode
                if (code !in 200..299) {
                    mainHandler.post { onResult(null, false, "שגיאת שרת ($code)") }
                    return@Thread
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(body)
                val tag = json.optString("tag_name", "").trim()
                val remoteVer = tag.removePrefix("v").removePrefix("V")
                val notes = json.optString("body", "").trim()
                val htmlUrl = json.optString("html_url", "https://github.com/$REPO/releases/latest")
                val assets = json.optJSONArray("assets")

                var apkUrl: String? = null
                var apkName = "PulseLab.apk"
                var apkSize = 0L
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.getJSONObject(i)
                        val name = a.optString("name", "")
                        if (name.endsWith(".apk", ignoreCase = true)) {
                            apkUrl = a.optString("browser_download_url", "")
                            apkName = name
                            apkSize = a.optLong("size", 0L)
                            break
                        }
                    }
                }

                if (remoteVer.isEmpty() || apkUrl.isNullOrEmpty()) {
                    mainHandler.post { onResult(null, false, "לא נמצא קובץ APK בגרסה האחרונה") }
                    return@Thread
                }

                if (!isNewerVersion(remoteVer, currentVersion)) {
                    mainHandler.post { onResult(null, true, null) }
                    return@Thread
                }

                val info = UpdateInfo(
                    tagName = tag,
                    versionName = remoteVer,
                    apkUrl = apkUrl,
                    apkName = apkName,
                    apkSizeBytes = apkSize,
                    releaseNotes = notes,
                    releasePageUrl = htmlUrl
                )
                mainHandler.post { onResult(info, false, null) }
            } catch (e: Exception) {
                mainHandler.post { onResult(null, false, "אין חיבור לבדיקת עדכונים") }
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }.start()
    }

    fun downloadAndInstall(
        activity: Activity,
        info: UpdateInfo,
        onProgress: (pct: Int) -> Unit,
        onStatus: (message: String, isError: Boolean) -> Unit
    ) {
        if (busyDownloading) {
            onStatus("כבר מוריד עדכון...", false)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
            Toast.makeText(
                activity,
                "אשר התקנה ממקורות לא ידועים עבור PulseLab וחזור לכאן",
                Toast.LENGTH_LONG
            ).show()
            try {
                val settingsIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${activity.packageName}")
                )
                activity.startActivity(settingsIntent)
            } catch (_: Exception) {
                openInBrowser(activity, info.apkUrl)
            }
            onStatus("ממתין לאישור התקנה ממקורות לא ידועים", false)
            return
        }

        ensureReceiverRegistered()
        installStatusCallback = { msg, err ->
            mainHandler.post { onStatus(msg, err) }
        }

        busyDownloading = true
        onProgress(0)
        onStatus("מוריד ${info.tagName}...", false)

        Thread {
            var conn: HttpURLConnection? = null
            var session: PackageInstaller.Session? = null
            var sessionId = -1
            try {
                conn = openWithRedirects(
                    info.apkUrl,
                    accept = "application/octet-stream",
                    connectTimeoutMs = 10000,
                    readTimeoutMs = 30000
                )
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("HTTP $code")
                }
                val totalBytes = if (conn.contentLengthLong > 0L) conn.contentLengthLong else info.apkSizeBytes

                val installer = activity.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                if (totalBytes > 0L) params.setSize(totalBytes)
                params.setAppPackageName(activity.packageName)
                sessionId = installer.createSession(params)
                session = installer.openSession(sessionId)

                var downloaded = 0L
                var lastPct = -1
                BufferedInputStream(conn.inputStream, 16 * 1024).use { input ->
                    session.openWrite(info.apkName, 0, if (totalBytes > 0L) totalBytes else -1L).use { out ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            out.write(buf, 0, read)
                            downloaded += read
                            if (totalBytes > 0L) {
                                val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    mainHandler.post { onProgress(pct) }
                                }
                            }
                        }
                        session.fsync(out)
                    }
                }

                val statusIntent = Intent(ACTION_INSTALL_STATUS).setPackage(activity.packageName)
                val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
                val pendingIntent = PendingIntent.getBroadcast(activity, sessionId, statusIntent, piFlags)
                session.commit(pendingIntent.intentSender)
                session.close()
                session = null
                mainHandler.post {
                    onProgress(100)
                    onStatus("מוכן להתקנה — אשר בחלון המערכת", false)
                }
            } catch (e: Exception) {
                try { session?.abandon() } catch (_: Exception) {}
                try { session?.close() } catch (_: Exception) {}
                if (sessionId != -1) {
                    try { activity.packageManager.packageInstaller.abandonSession(sessionId) } catch (_: Exception) {}
                }
                mainHandler.post {
                    onStatus("ההורדה נכשלה (${e.message ?: "שגיאה"}) — אפשר להוריד מהדפדפן", true)
                }
            } finally {
                busyDownloading = false
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }.start()
    }

    fun openInBrowser(context: Context, url: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (_: Exception) {}
    }

    private fun openWithRedirects(
        startUrl: String,
        accept: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int
    ): HttpURLConnection {
        var currentUrl = startUrl
        for (attempt in 0 until MAX_REDIRECTS) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                requestMethod = "GET"
                setRequestProperty("Accept", accept)
                setRequestProperty("User-Agent", "PulseLab/$currentVersion")
            }
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location") ?: return conn
                conn.disconnect()
                currentUrl = URL(URL(currentUrl), loc).toString()
                continue
            }
            return conn
        }
        throw IllegalStateException("Too many redirects")
    }
}
