package dev.dheeraj.pocket.sync

import android.content.Context
import android.database.ContentObserver
import android.provider.MediaStore
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

/** Event-driven while Pocket is visible. Avoid rescanning either library on a timer. */
internal class LiveScreenshots(private val context: Context, private val folder: ScreenshotFolder) {
    suspend fun listen(
        link: () -> SiftLink?, unmetered: () -> Boolean, busy: () -> Boolean,
        version: () -> String?, refresh: suspend () -> Unit,
    ) = coroutineScope {
        val changes = Channel<Unit>(Channel.CONFLATED)
        val observer = object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean) { if (!selfChange) changes.trySend(Unit) }
        }
        val resolver = context.contentResolver
        runCatching { resolver.registerContentObserver(folder.children, true, observer) }
        runCatching { resolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, observer) }
        val watching = launch {
            var retry = 2000L
            while (isActive) {
                val mac = link() ?: break
                if (!unmetered()) { delay(12_000); continue }
                if (busy()) { delay(700); continue }
                val last = version()
                try {
                    if (last == null) {
                        // Incomplete batches are retried by the next normal job, never in a tight loop.
                        delay(45_000)
                        changes.trySend(Unit)
                    } else if (awaitChange(mac,last)) {
                        changes.trySend(Unit)
                        delay(2200)
                    }
                    retry = 2000L
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) {
                    delay(retry)
                    retry = minOf(120_000L, retry * 3)
                    // A regular transfer can rediscover the pinned host after a network change.
                    if (retry >= 54_000L) changes.trySend(Unit)
                }
            }
        }
        try {
            for (ignored in changes) {
                // A screenshot can be published as several file events. Let the writer finish.
                delay(1200)
                while (busy()) delay(500)
                // Conflation leaves at most one queued signal from this burst.
                changes.tryReceive()
                if (unmetered()) refresh()
            }
        } finally {
            watching.cancel()
            changes.close()
            runCatching { resolver.unregisterContentObserver(observer) }
        }
    }

    private suspend fun awaitChange(mac: SiftLink, last: String) = coroutineScope {
        val tcp = AtomicReference<Socket?>()
        val cleanup = launch(start=CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() }
            finally { runCatching { tcp.getAndSet(null)?.close() } }
        }
        try {
            SiftWire.open(mac,bind={ tcp.set(it) },check={ ensureActive() }).use { wire ->
                wire.authenticate(mac)
                wire.changedSince(last)
            }
        } finally { cleanup.cancel() }
    }
}
