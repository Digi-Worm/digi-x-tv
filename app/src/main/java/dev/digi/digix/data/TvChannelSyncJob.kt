package dev.digi.digix.data

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log
import dev.digi.digix.cast.CastReceiverHub
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Periodically refreshes Android TV Home Screen channels ("New Movies",
 * "Trending Movies", "New Series") and Watch Next even while Digi X TV is
 * closed, so new releases always show up right on the TV home screen.
 */
class TvChannelSyncJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var running: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        Log.i(TAG, "background home channel sync started")
        running = scope.launch {
            runCatching { TvHomeChannels.syncFromAddons(applicationContext) }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        running?.cancel()
        return true
    }

    companion object {
        private const val TAG = "TvChannelSyncJob"
        private const val JOB_ID = 42037
        private const val PERIOD_MS = 3L * 60L * 60L * 1000L // 3 hours

        fun schedule(context: Context) {
            if (!CastReceiverHub.isTelevision(context)) return
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            if (scheduler.getPendingJob(JOB_ID) != null) return
            val component = ComponentName(context, TvChannelSyncJob::class.java)
            val info = JobInfo.Builder(JOB_ID, component)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(PERIOD_MS)
                .setPersisted(true)
                .build()
            val result = scheduler.schedule(info)
            Log.i(TAG, "scheduled home channel sync result=$result")
        }
    }
}
