package dev.dheeraj.pocket.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** Sift's album cache enforces network policy again before every transfer.
 * Observing the default network here also upgrades an open photo when Wi-Fi returns. */
@Composable
internal fun rememberPreviewNetwork(mobile: Boolean): Boolean {
    val app = LocalContext.current.applicationContext
    val manager = remember(app) { app.getSystemService(ConnectivityManager::class.java) }
    fun allowed() = runCatching {
        manager?.activeNetwork != null && (mobile || !manager.isActiveNetworkMetered)
    }.getOrDefault(false)
    var online by remember(manager, mobile) { mutableStateOf(allowed()) }
    DisposableEffect(manager, mobile) {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { online = allowed() }
            override fun onLost(network: Network) { online = allowed() }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { online = allowed() }
        }
        runCatching { manager?.registerDefaultNetworkCallback(callback) }
        online = allowed()
        onDispose { runCatching { manager?.unregisterNetworkCallback(callback) } }
    }
    return online
}

/** One caller owns the settled page. Losing it cancels this entire sequence.
 * A failed upgrade must never replace a usable image with the fallback thumbnail. */
internal suspend fun deliverPhoto(
    movie: Boolean,
    detail: Boolean,
    network: Boolean,
    current: PreviewData?,
    load: suspend (highQuality: Boolean) -> PreviewData?,
    display: (PreviewData) -> Unit,
): Boolean {
    suspend fun read(highQuality: Boolean): PreviewData? {
        currentCoroutineContext().ensureActive()
        val result = try { load(highQuality) }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { null }
        currentCoroutineContext().ensureActive()
        return result
    }
    if (movie) {
        if (current?.clip == true) return true
        if (!detail) return false
        // This path may use an already authenticated, cached short clip offline.
        val clip = read(true)?.takeIf { it.clip } ?: return false
        display(clip)
        return true
    }
    val preview = current ?: read(false)?.takeIf { !it.clip }?.also(display)
    if (!detail || preview?.less == false) return preview != null
    if (!network) return false
    // Give a newly settled page a moment to paint the first image. Fast swipes
    // cancel before an expensive second tier can be requested.
    delay(140)
    val hd = read(true)?.takeIf { !it.clip && !it.less } ?: return false
    val original = preview?.image
    val better = hd.image ?: return false
    if (original != null && maxOf(better.width, better.height) < maxOf(original.width, original.height)) return false
    display(hd)
    return true
}
