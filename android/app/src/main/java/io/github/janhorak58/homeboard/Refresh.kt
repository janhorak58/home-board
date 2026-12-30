package io.github.janhorak58.homeboard

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import java.util.concurrent.TimeUnit

/** Schedules the widget refresh jobs. */
object Refresh {
    private const val JOB_PERIODIC = 1
    private const val JOB_ONCE = 2
    const val ACTION_REFRESH = "io.github.janhorak58.homeboard.action.REFRESH"

    private fun scheduler(ctx: Context): JobScheduler =
        ctx.applicationContext.getSystemService(JobScheduler::class.java)

    private fun component(ctx: Context) = ComponentName(ctx.applicationContext, RefreshJobService::class.java)

    /** Keeps the 15 minute job alive while at least one widget exists and removes it when none is left. */
    fun ensureScheduled(ctx: Context) {
        val js = scheduler(ctx)
        if (Widgets.count(ctx) == 0) {
            js.cancel(JOB_PERIODIC)
            return
        }
        if (js.getPendingJob(JOB_PERIODIC) != null) return
        val job = JobInfo.Builder(JOB_PERIODIC, component(ctx))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPeriodic(TimeUnit.MINUTES.toMillis(15))
            .setPersisted(true)
            .build()
        js.schedule(job)
    }

    /** One fetch as soon as there is a network. */
    fun refreshOnce(ctx: Context) {
        val b = JobInfo.Builder(JOB_ONCE, component(ctx)).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
        if (Build.VERSION.SDK_INT >= 31) {
            b.setExpedited(true)
        } else {
            b.setMinimumLatency(0).setOverrideDeadline(1000)
        }
        scheduler(ctx).schedule(b.build())
    }

    /** The refresh button. Shows feedback in the widgets at once, then fetches. */
    fun refreshWithFeedback(ctx: Context) {
        if (!isOnline(ctx)) {
            if (Cache.status(ctx) != Status.SIGNED_OUT) Cache.setStatus(ctx, Status.ERROR)
            Prefs.setRefreshing(ctx, false)
        } else {
            Prefs.setRefreshing(ctx, true)
            refreshOnce(ctx)
        }
        Widgets.updateAll(ctx)
    }

    /** Looks at all networks: activeNetwork is null for an app in the background on Android 15 and later. */
    @Suppress("DEPRECATION")
    fun isOnline(ctx: Context): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        return cm.allNetworks.any {
            cm.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        }
    }
}

/** Does the work of one refresh: one fetch of the rooms, plus the history of the rooms the Room widgets show. */
object Refresher {
    private val lock = Any()

    fun run(ctx: Context) = synchronized(lock) {
        val app = ctx.applicationContext
        when (val r = BoardClient.fetchRooms(app)) {
            is Fetch.Ok -> {
                val now = System.currentTimeMillis()
                Cache.saveRooms(app, r.raw, now)
                val rooms = Widgets.roomWidgetRooms(app)
                for (id in rooms) {
                    val h = BoardClient.fetchHistory(app, id)
                    if (h is Fetch.Ok) Cache.saveHistory(app, id, h.raw, now)
                }
                Cache.pruneHistory(app, rooms)
            }
            Fetch.SignedOut -> Cache.markSignedOut(app)
            Fetch.NotConfigured -> Cache.clear(app)
            is Fetch.Error -> {
                Log.w("HomeBoard", "Widget refresh failed: ${r.message}")
                if (Cache.status(app) != Status.SIGNED_OUT) Cache.setStatus(app, Status.ERROR)
            }
        }
        Prefs.setRefreshing(app, false)
        Widgets.updateAll(app)
    }
}

class RefreshJobService : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        Thread({
            try {
                Refresher.run(this)
            } finally {
                jobFinished(params, false)
            }
        }, "homeboard-refresh").start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = false
}

/** Receives the widget refresh button. Not exported, only our own PendingIntents reach it. */
class RefreshReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Refresh.ACTION_REFRESH) Refresh.refreshWithFeedback(context)
    }
}
