package com.gifwall

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A small log file (in the app's private storage) of errors and recoveries, so problems on a real
 * phone can be seen: Settings → Updates → Share debug log. Keeps only the newest ~64 KB.
 */
object DebugLog {
    private const val MAX = 64 * 1024
    private val time = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)

    fun file(ctx: Context) = File(ctx.applicationContext.filesDir, "debug.log")

    @Synchronized
    fun add(ctx: Context, msg: String) {
        runCatching {
            val f = file(ctx)
            if (f.length() > MAX) {
                val keep = f.readText().takeLast(MAX / 2)
                f.writeText(keep)
            }
            f.appendText("${time.format(Date())}  $msg\n")
        }
    }

    /** Runs [block]; an exception is logged instead of crashing the wallpaper. */
    inline fun guard(ctx: Context, what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            add(ctx, "$what failed: ${e.stackTraceToString().take(1500)}")
        }
    }

    /** Logs crashes (then lets Android handle them as usual). */
    fun installCrashLogger(ctx: Context) {
        val app = ctx.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        if (previous is CrashLogger) return
        Thread.setDefaultUncaughtExceptionHandler(CrashLogger(app, previous))
    }

    private class CrashLogger(
        val ctx: Context,
        val previous: Thread.UncaughtExceptionHandler?,
    ) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(t: Thread, e: Throwable) {
            add(ctx, "CRASH in ${t.name}: ${e.stackTraceToString().take(3000)}")
            previous?.uncaughtException(t, e)
        }
    }

    fun read(ctx: Context): String = runCatching { file(ctx).readText() }.getOrDefault("")
}
