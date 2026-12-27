package dev.frontconsole.launcher

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class PortalApplication : Application() {
    // The separate figure process never accesses either of these.
    internal val repo by lazy { ConsoleRepository(this) }
    internal val hub by lazy { HubServer(repo, this) }
}

class HubReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            HubService.ensure(context)
        }
    }
}

/** Owns the LAN connection to paired PCs. Camera capture stays in the resumed launcher. */
class HubService : Service() {
    private val scope = CoroutineScope(Dispatchers.IO)
    private var worker: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (worker?.isActive == true) return START_STICKY
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "PC 동기화 허브", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_hub_status)
            .setContentTitle("Front PORTAL · PC 동기화 허브")
            .setContentText("페어링한 PC와의 연결을 유지하고 있어요.")
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        try {
            startForeground(8443, notification)
        } catch (error: RuntimeException) {
            restricted(this, error)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        worker = scope.launch {
            // A replacement service waits for its predecessor to release both listeners.
            ownership.withLock { (application as PortalApplication).hub.serve() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "front-portal-hub"
        private val ownership = Mutex()

        fun ensure(context: Context) {
            try {
                context.startForegroundService(Intent(context, HubService::class.java))
            } catch (error: RuntimeException) {
                restricted(context, error)
            }
        }

        // On restricted devices the next visible launch can start the service again.
        private fun restricted(context: Context, error: RuntimeException) {
            if (error !is IllegalStateException && error !is SecurityException) throw error
            (context.applicationContext as PortalApplication).hub.restricted()
        }
    }
}
