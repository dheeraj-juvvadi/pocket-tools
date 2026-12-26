package dev.dheeraj.pocket.storage

import android.content.Context
import android.os.Process
import android.os.SystemClock
import dev.dheeraj.pocket.download.engine.DownloadEngine
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

internal object PocketSpace {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val collecting = AtomicBoolean()
    private var shared: SpaceBudget? = null

    @Synchronized
    fun budget(context: Context): SpaceBudget = shared ?: with(context.applicationContext) {
        SpaceBudget(cacheDir, noBackupFilesDir, listOf(filesDir, codeCacheDir, File(dataDir, "shared_prefs")),
            File(dataDir, "databases"), System.currentTimeMillis() - (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()),
            { id -> DownloadEngine.isActiveDownload(id) }).also { shared = it }
    }

    /** Safe on the main thread. Call at startup and on return to the foreground. */
    fun maintain(context: Context) {
        if (!collecting.compareAndSet(false, true)) return
        val app = context.applicationContext
        scope.launch {
            try { runCatching { budget(app).collect() } }
            finally { collecting.set(false) }
        }
    }
}
