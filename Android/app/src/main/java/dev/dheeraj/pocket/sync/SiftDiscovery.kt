package dev.dheeraj.pocket.sync

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/** Use the last working address first. If DHCP or the Mac's port changed, discover just the
 * paired service and still require the original certificate before sending any data. */
@Suppress("DEPRECATION")
internal suspend fun findSift(context: Context, link: SiftLink): SiftAddress? {
    val manager = context.getSystemService(NsdManager::class.java) ?: return null
    return withTimeoutOrNull(5500) {
        suspendCancellableCoroutine { task ->
            val ended = AtomicBoolean()
            val resolving = AtomicBoolean()
            lateinit var scan: NsdManager.DiscoveryListener
            fun end(value: SiftAddress?) {
                if (!ended.compareAndSet(false, true)) return
                runCatching { manager.stopServiceDiscovery(scan) }
                if (task.isActive) task.resume(value)
            }
            val resolved = object : NsdManager.ResolveListener {
                override fun onResolveFailed(service: NsdServiceInfo, code: Int) { end(null) }
                override fun onServiceResolved(service: NsdServiceInfo) {
                    val address = service.host?.hostAddress
                    val endpoint = if (address != null && localAddress(address) && service.port in 1024..65535)
                        SiftAddress(address, service.port) else null
                    end(endpoint)
                }
            }
            scan = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(type: String) = Unit
                override fun onDiscoveryStopped(type: String) = Unit
                override fun onStartDiscoveryFailed(type: String, error: Int) = end(null)
                override fun onStopDiscoveryFailed(type: String, error: Int) = Unit
                override fun onServiceLost(service: NsdServiceInfo) = Unit
                override fun onServiceFound(service: NsdServiceInfo) {
                    if (!ended.get() && service.serviceName == link.service && resolving.compareAndSet(false, true)) {
                        runCatching { manager.resolveService(service, resolved) }.onFailure { end(null) }
                    }
                }
            }
            runCatching { manager.discoverServices(BONJOUR_TYPE, NsdManager.PROTOCOL_DNS_SD, scan) }.onFailure { end(null) }
            task.invokeOnCancellation { end(null) }
        }
    }
}
