package com.gifwall

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context

/**
 * Once a day, when the phone is online, Android runs this to check for a new version
 * (see [Updater.checkInBackground]). Separate from the wallpaper, so it never affects it.
 */
class UpdateJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        Thread {
            Updater.checkInBackground(this)
            jobFinished(params, false)
        }.start()
        return true // work continues on the thread
    }

    override fun onStopJob(params: JobParameters) = true // try again later

    companion object {
        private const val ID = 4201

        fun schedule(ctx: Context) {
            val js = ctx.getSystemService(JobScheduler::class.java) ?: return
            if (js.getPendingJob(ID) != null) return
            val job = JobInfo.Builder(ID, ComponentName(ctx, UpdateJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(24 * 3600_000L)
                .setPersisted(true) // keeps running after a restart
                .build()
            runCatching { js.schedule(job) }
        }

        fun cancel(ctx: Context) {
            ctx.getSystemService(JobScheduler::class.java)?.cancel(ID)
        }
    }
}
