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
        version: () -> String?, refresh: suspend () -> Unit, pending: () -> Boolean = { false },
        localRefresh: suspend () -> Unit = {}, acceptAnswer: () -> Boolean = { false },
    ) = coroutineScope {
        val changes = Channel<Unit>(Channel.CONFLATED)
        val observer = object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean) { if (!selfChange) changes.trySend(Unit) }
        }
        val resolver = context.contentResolver
        runCatching { resolver.registerContentObserver(folder.children, true, observer) }
        runCatching { resolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, observer) }
        if (folder.allMedia) runCatching { resolver.registerContentObserver(PhoneMedia.movies,true,observer) }
        val connected = link() != null
        fun incoming(name: String) = MediaFlow.incoming(name) ||
            (name == VisionPacket.ANSWER && acceptAnswer())
        val gallery = launch {
            if (!connected) return@launch
            // Direct screenshot watches can sleep for 45 s. Keep checking for
            // encrypted library pages while that separate connection is idle.
            while (isActive) {
                delay(if (pending()) 2500L else 14_000L)
                val linkNow = link() ?: break
                val relay = linkNow.relay
                if (relay == null) {
                    if (pending() && !busy() && unmetered()) changes.trySend(Unit)
                    continue
                }
                if (busy() || !unmetered() || (version() == null && !pending())) continue
                try {
                    if (pending() || AzureMailbox(relay) { ensureActive() }.open().list().keys.any(::incoming))
                        changes.trySend(Unit)
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { delay(15_000L) }
            }
        }
        val watching = launch {
            var retry = 2000L
            var lastDiscovery = System.currentTimeMillis()
            while (isActive) {
                val mac = link() ?: break
                if (!unmetered()) { delay(12_000); continue }
                if (busy()) { delay(700); continue }
                val last = version()
                try {
                    if (mac.relay != null && (last == null || mac.addresses.isEmpty())) {
                        delay(12_000)
                        if (unmetered() && !busy()) {
                            val queue = AzureMailbox(mac.relay) { ensureActive() }.open().list()
                            // An idle foreground check is just a mailbox listing. Occasionally try
                            // to switch back to direct Wi-Fi after a network change.
                            val discover = mac.addresses.isNotEmpty() && System.currentTimeMillis() - lastDiscovery > 90_000
                            if (discover) lastDiscovery = System.currentTimeMillis()
                            if (discover || queue.keys.any(::incoming))
                                changes.trySend(Unit)
                        }
                    } else if (last == null) {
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
                    delay(if (mac.relay != null) 12_000L else retry)
                    if (mac.relay != null) changes.trySend(Unit)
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
                if (connected && unmetered()) refresh()
                else if (folder.allMedia) localRefresh()
            }
        } finally {
            watching.cancel()
            gallery.cancel()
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
