package sa.pos.callwatch

import android.app.*
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.CallLog
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

class CallWatchApp : Application() {
    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("running", "متابعة سجل المكالمات", NotificationManager.IMPORTANCE_LOW))
        Monitor.init(this)
    }
}

/** Watches the call log and keeps WhatsApp connected. The notification says so for as long as it does. */
class WatchService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val look = Runnable { Monitor.now() }
    private var ticks = 0
    private val timer = object : Runnable {
        override fun run() {
            // The connection every minute, the calls every five
            if (ticks++ % 5 == 0) Monitor.now() else Monitor.send()
            handler.postDelayed(this, 60_000L)
        }
    }
    private val observer = object : ContentObserver(handler) {
        override fun onChange(self: Boolean) {
            // The entry is written in steps; wait until it is complete.
            handler.removeCallbacks(look)
            handler.postDelayed(look, 1500)
        }
    }
    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: Network) { Monitor.now() }
    }
    private var running = false
    private var observing = false
    private var awake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = NotificationCompat.Builder(this, "running").setSmallIcon(R.drawable.ic_missed)
            .setContentTitle("مراقب الاتصالات يعمل").setContentText("يتابع مكالمات دوام المحل، ويرد على كلمة «تقرير»")
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .setOngoing(true).build()
        ServiceCompat.startForeground(this, 1, notification, if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
        if (!observing && Monitor.canRead()) {
            contentResolver.registerContentObserver(CallLog.Calls.CONTENT_URI, true, observer)
            observing = true
        }
        val stay = Monitor.settings.instant && Monitor.settings.linked
        if (stay && awake == null) {
            @Suppress("WakelockTimeout") // wanted for as long as the service runs; the owner can turn it off
            awake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "callwatch:instant").apply { acquire() }
        } else if (!stay) release()
        if (!running) {
            running = true
            KeepAlive.schedule(this)
            getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(network)
            handler.post(timer)
        } else Monitor.now()
        return START_STICKY
    }

    private fun release() { awake?.release(); awake = null }

    /** Swiped away from the recent apps: some phones end the service with it. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val again = PendingIntent.getBroadcast(this, 3, Intent(this, WakeReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)
        getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 5000, again)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (observing) contentResolver.unregisterContentObserver(observer)
        if (running) getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(network)
        release()
        super.onDestroy()
    }

    companion object {
        fun start(c: Context) = ContextCompat.startForegroundService(c, Intent(c, WatchService::class.java))
    }
}

/** Reboot, app update, and closing time. */
class WakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!Monitor.settings.active) return
        KeepAlive.wake(context)
        val pending = goAsync()
        Monitor.now { pending.finish() }
    }
}

/** Has the system start the app again if it was closed: with every new call, and every quarter of an hour. */
object KeepAlive {
    private const val PERIODIC = 1
    const val NEW_CALL = 2

    fun schedule(c: Context) {
        val jobs = c.getSystemService(JobScheduler::class.java)
        // Scheduling again would restart the quarter of an hour each time.
        if (jobs.getPendingJob(PERIODIC) == null)
            jobs.schedule(JobInfo.Builder(PERIODIC, ComponentName(c, KeepAliveJob::class.java)).setPeriodic(15 * 60_000L).setPersisted(true).build())
        if (jobs.getPendingJob(NEW_CALL) == null) watchCalls(c)
    }

    /** Works once, so it is set again each time; and not across a reboot, after which [schedule] sets it. */
    fun watchCalls(c: Context) {
        c.getSystemService(JobScheduler::class.java).schedule(JobInfo.Builder(NEW_CALL, ComponentName(c, KeepAliveJob::class.java))
            .addTriggerContentUri(JobInfo.TriggerContentUri(CallLog.Calls.CONTENT_URI, JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS))
            .setTriggerContentUpdateDelay(1000).setTriggerContentMaxDelay(5000).build())
    }

    /** The service, when there is something to do and the system allows it to start now. */
    fun wake(c: Context) {
        if (!Monitor.settings.active) return
        schedule(c)
        try { WatchService.start(c) } catch (e: IllegalStateException) { /* the round that follows still runs */ }
    }
}

class KeepAliveJob : JobService() {
    override fun onStartJob(p: JobParameters): Boolean {
        if (!Monitor.settings.active) return false
        KeepAlive.wake(this)
        Monitor.now {
            jobFinished(p, false)
            if (p.jobId == KeepAlive.NEW_CALL) KeepAlive.watchCalls(this)
        }
        return true
    }

    override fun onStopJob(p: JobParameters) = true
}
