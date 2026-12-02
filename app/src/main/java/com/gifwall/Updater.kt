package com.gifwall

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Updates from the GitHub "latest" release. CI publishes version.json next to the APK with the
 * APK's versionCode; if that's newer than this app, we download the APK and hand it to Android's
 * installer (the user confirms with one tap, and it installs over this version).
 */
object Updater {
    private const val BASE = "https://github.com/wyze1/the_coing/releases/download/latest/"
    private const val VERSION_URL = BASE + "version.json"
    private const val APK_URL = BASE + "GifWallpaper.apk"
    const val KEY_AUTO = "auto_update"
    const val KEY_LAST_CHECK = "update_last_check"
    const val EXTRA_INSTALL = "install_update"
    private const val CHANNEL = "updates"

    /**
     * The updater keeps its own small settings file, separate from the wallpaper's settings:
     * the wallpaper reloads itself whenever one of its settings changes, and an update check
     * must never do that.
     */
    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences("updater", Context.MODE_PRIVATE)

    fun autoEnabled(ctx: Context) = prefs(ctx).getBoolean(KEY_AUTO, true)

    fun setAutoEnabled(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_AUTO, on).apply()
        if (on) UpdateJob.schedule(ctx) else UpdateJob.cancel(ctx)
    }

    fun currentCode(ctx: Context): Long =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode

    /** Build number shown to people (CI run number). */
    fun buildOf(code: Long) = if (code > 100) code - 100 else code

    fun apkFile(ctx: Context) = File(ctx.cacheDir, "update.apk")

    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "GifWallpaper-Updater")
        }

    /** The newest published versionCode, or null if it can't be read. Network: call off the UI thread. */
    fun latestCode(): Long? = runCatching {
        val c = open(VERSION_URL)
        try {
            if (c.responseCode != 200) return null
            JSONObject(c.inputStream.bufferedReader().readText()).getLong("versionCode")
        } finally {
            c.disconnect()
        }
    }.getOrNull()

    /**
     * Downloads the APK (reusing an earlier download of the same version) and returns it only if
     * it really is newer than this app. Network: call off the UI thread.
     */
    fun download(ctx: Context, wanted: Long): File? {
        val file = apkFile(ctx)
        if ((archiveCode(ctx, file) ?: 0L) >= wanted) return file
        val tmp = File(ctx.cacheDir, "update.tmp")
        val c = open(APK_URL)
        try {
            if (c.responseCode != 200) return null
            c.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
        } finally {
            c.disconnect()
        }
        if (!tmp.renameTo(file)) return null
        val code = archiveCode(ctx, file) ?: return null
        return file.takeIf { code > currentCode(ctx) }
    }

    private fun archiveCode(ctx: Context, file: File): Long? =
        if (!file.exists()) null
        else ctx.packageManager.getPackageArchiveInfo(file.path, 0)?.longVersionCode

    /** Hands the APK to Android's installer; the result comes back to [MainActivity]. */
    fun install(ctx: Context, apk: File) {
        val installer = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(ctx.packageName)
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { s ->
            s.openWrite("app.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                s.fsync(out)
            }
            val back = Intent(ctx, MainActivity::class.java)
                .setAction(ACTION_INSTALL_RESULT)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
            val pi = PendingIntent.getActivity(
                ctx, 7, back, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            s.commit(pi.intentSender)
        }
    }

    const val ACTION_INSTALL_RESULT = "com.gifwall.INSTALL_RESULT"

    /**
     * Daily background check (from [UpdateJob]; runs off the UI thread): if a newer version is out,
     * download it and post a notification. Tapping it opens the app and installs.
     */
    fun checkInBackground(ctx: Context) {
        val app = ctx.applicationContext
        if (!autoEnabled(app)) return
        if (!(app.getSystemService(android.os.UserManager::class.java)?.isUserUnlocked ?: true)) return
        try {
            markChecked(app)
            val latest = latestCode() ?: return
            if (latest <= currentCode(app)) return
            download(app, latest) ?: return
            notifyReady(app, latest)
        } catch (e: Exception) {
            // Never let a network or storage problem crash the app.
        }
    }

    /** Remember that we just checked (so the wallpaper doesn't repeat it right away). */
    fun markChecked(ctx: Context) =
        prefs(ctx).edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()

    fun lastCheck(ctx: Context) = prefs(ctx).getLong(KEY_LAST_CHECK, 0)

    private fun notifyReady(ctx: Context, code: Long) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "App updates", NotificationManager.IMPORTANCE_DEFAULT)
        )
        val open = PendingIntent.getActivity(
            ctx, 8,
            Intent(ctx, MainActivity::class.java).putExtra(EXTRA_INSTALL, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("GIF Wallpaper update ready")
            .setContentText("Build ${buildOf(code)} is downloaded. Tap to install.")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        nm.notify(1, n)
    }
}
