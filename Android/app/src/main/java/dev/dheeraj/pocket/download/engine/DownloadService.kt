package dev.dheeraj.pocket.download.engine

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.annotation.RequiresApi
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Keeps the process alive and shows progress while downloads run. The queue itself lives in [DownloadEngine]. */
class DownloadService : Service() {
    private val scope = MainScope()
    private lateinit var engine: DownloadEngine
    private lateinit var wakeLock: PowerManager.WakeLock
    private var pendingCommands = 0
    private var lastStart = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        engine = DownloadEngine.get(this)
        wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pocket:downloads")
        wakeLock.setReferenceCounted(false)
        scope.launch { engine.downloads.collect { refresh() } }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        pendingCommands++
        enterForeground()
        scope.launch {
            // A notification action can start a new process, before the history has been read.
            engine.awaitHistory()
            val id = intent?.data?.schemeSpecificPart
            when (intent?.action) {
                CANCEL -> if (id != null) engine.cancel(id) else engine.cancelAll()
                RETRY -> if (id != null) engine.retry(id)
            }
            pendingCommands--
            refresh()
        }
        return START_NOT_STICKY
    }

    /** Android 15 ends data transfer services after six hours a day. */
    @RequiresApi(35)
    override fun onTimeout(startId: Int, fgsType: Int) {
        engine.interrupt()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        // Android only removes it by itself when the service reached the foreground.
        getSystemService(NotificationManager::class.java).cancel(ONGOING_ID)
        if (wakeLock.isHeld) wakeLock.release()
        super.onDestroy()
    }

    private fun refresh() {
        val active = active()
        if (active.isNotEmpty()) {
            getSystemService(NotificationManager::class.java).notify(ONGOING_ID, engine.notifier.ongoing(active))
        } else if (pendingCommands == 0 && lastStart != 0) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(lastStart)
        }
    }

    private fun enterForeground() {
        val notification = engine.notifier.ongoing(active())
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(ONGOING_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(ONGOING_ID, notification)
            }
            wakeLock.acquire(MAX_RUNTIME_MS)
        } catch (_: IllegalStateException) {
            // Not allowed right now, for example past the daily limit. Downloads go on while the app is open.
        } catch (_: SecurityException) {
            // The host left WAKE_LOCK out of its manifest. Downloads work, but may stall with the screen off.
        }
    }

    private fun active() = engine.downloads.value.filter { it.state.isActive }

    internal companion object {
        const val CANCEL = "dev.dheeraj.pocket.download.CANCEL"
        const val RETRY = "dev.dheeraj.pocket.download.RETRY"
        private const val ONGOING_ID = 1
        private const val MAX_RUNTIME_MS = 6L * 60 * 60 * 1000

        fun start(context: Context) {
            try {
                // startForegroundService would crash the app if Android then refused the foreground state.
                context.startService(Intent(context, DownloadService::class.java))
            } catch (_: IllegalStateException) {
                // The app is in the background. The download still runs for as long as the process does.
            }
        }
    }
}
