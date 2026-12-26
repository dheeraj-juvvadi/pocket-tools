package dev.dheeraj.pocket.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import dev.dheeraj.pocket.PocketFile
import java.io.File
import java.io.IOException
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class SyncState(
    val mac: String? = null,
    val folder: String? = null,
    val automatic: Boolean = true,
    val last: Long = 0,
    val sent: Int = 0,
    val received: Int = 0,
    val skipped: Int = 0,
    val files: List<PocketFile> = emptyList(),
    val progress: SyncStep? = null,
    val problem: String? = null,
    val complete: Int = 0,
) {
    val busy get() = progress != null
}

/** Activity, manual refresh and Android's scheduler share one transfer. Leaving a screen does
 * not lose the link or start a second copy. An interrupted sync retries only outstanding files. */
internal class SiftSync private constructor(private val app: Context) {
    private val prefs = app.getSharedPreferences("sift-sync", Context.MODE_PRIVATE)
    private val ledger = ShotLedger(app)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Mutex()
    private val current = AtomicReference<Job?>()
    private val tcp = AtomicReference<Socket?>()
    private val link get() = SiftLink.decode(prefs.getString("mac", null))
    private val tree get() = prefs.getString("tree", null)?.let { ScreenshotFolder(app,Uri.parse(it)) }
    private val automatic get() = prefs.getBoolean("auto", true)
    private val mutable = MutableStateFlow(SyncState(mac = link?.name, folder = prefs.getString("name",null),
        automatic = automatic, last = prefs.getLong("last", 0)))
    val state = mutable.asStateFlow()

    init {
        scope.launch {
            gate.withLock {
                File(app.cacheDir, "sift-download.part").delete()
                if (link != null) {
                    runCatching { history() }
                    schedule()
                }
            }
        }
    }

    fun problem(message: String?) { mutable.update { it.copy(problem = message) } }

    fun select(uri: Uri) = scope.launch {
        gate.withLock {
            val source = ScreenshotFolder(app,uri)
            val old = tree
            try {
                source.retain()
                val title = source.name()
                val files = source.list()
                val name = title + " · " + files.files.size + if (files.files.size == 1) " image" else " images"
                prefs.edit().putString("tree",uri.toString()).putString("name",name).apply()
                if (old?.tree != uri) old?.release()
                mutable.update { it.copy(folder=name,problem=null) }
                schedule()
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) {
                if (old?.tree != uri) source.release()
                problem(SyncIssue.Folder.text)
            }
        }
    }

    fun automatic(value: Boolean) {
        prefs.edit().putBoolean("auto",value).apply()
        mutable.update { it.copy(automatic=value) }
        schedule()
    }

    private fun schedule() {
        val enabled = automatic && link != null
        val ok = ScreenshotSyncJob.schedule(app,enabled,if (enabled) tree?.children else null)
        if (enabled && !ok) problem("Android paused background sync. Open Pocket or tap Sync now to try again.")
    }

    fun foreground() {
        if (!automatic || link == null || !unmetered()) return
        if (System.currentTimeMillis() - prefs.getLong("attempt",0) !in 0..19_999) start(background=true)
    }

    /** The connection is scoped to the visible app. The system scheduler takes over on pause. */
    fun visible(): Job = scope.launch {
        state.map { if (it.automatic && it.mac != null) tree?.tree else null }.distinctUntilChanged().collectLatest { uri ->
            if (uri == null) return@collectLatest
            foreground()
            LiveScreenshots(app,ScreenshotFolder(app,uri)).listen(
                link = { link }, unmetered = ::unmetered, busy = { current.get() != null },
                version = { prefs.getString("version",null) },
                refresh = { start(background=true).join() },
            )
        }
    }

    private fun unmetered() = runCatching {
        val manager = app.getSystemService(ConnectivityManager::class.java)
        manager?.activeNetwork != null && !manager.isActiveNetworkMetered
    }.getOrDefault(false)

    fun start(invitation: Invitation? = null, background: Boolean = false): Job = scope.launch {
        run(invitation,background)
    }

    suspend fun run(invitation: Invitation? = null, background: Boolean = true) = withContext(Dispatchers.IO) {
        if (background && (!automatic || !unmetered())) return@withContext
        val owner = currentCoroutineContext().job
        if (!current.compareAndSet(null,owner)) return@withContext
        try {
            gate.withLock {
                val source = tree ?: return@withLock
                val saved = link
                if (invitation != null && saved != null) return@withLock
                val peer = saved ?: invitation?.link ?: return@withLock
                if (background && !automatic) return@withLock
                prefs.edit().putLong("attempt",System.currentTimeMillis()).apply()
                mutable.update { it.copy(progress=SyncStep("Connecting to Sift",CopyStats()),problem=null) }
                try {
                    val list = source.list { owner.ensureActive() }
                    val name = source.name() + " · " + list.files.size + if (list.files.size == 1) " image" else " images"
                    prefs.edit().putString("name",name).apply()
                    mutable.update { it.copy(folder=name) }
                    val result = exchange(peer,source,list,invitation,owner)
                    val time = System.currentTimeMillis()
                    prefs.edit().putLong("last",time).apply()
                    val feedback = if (!background || result.sent + result.received > 0) 1 else 0
                    mutable.update { it.copy(last=time,skipped=result.skipped,problem=null,complete=it.complete+feedback) }
                    schedule()
                } catch (cancel: CancellationException) { throw cancel }
                catch (e: Exception) {
                    if (e is SyncFailure && e.issue == SyncIssue.Denied) prefs.edit().remove("pending").apply()
                    if (owner.isActive) problem(when (e) {
                        is SyncFailure -> e.issue.text
                        is SecurityException -> SyncIssue.Folder.text
                        is IOException -> SyncIssue.Offline.text
                        else -> SyncIssue.Invalid.text
                    })
                } finally {
                    tcp.getAndSet(null)?.let { runCatching { it.close() } }
                    runCatching { history() }
                    mutable.update { it.copy(progress=null) }
                }
            }
        } finally { current.compareAndSet(owner,null) }
    }

    private suspend fun exchange(peer: SiftLink, source: ScreenshotFolder, list: FolderListing,
                                 invitation: Invitation?, owner: Job): CopyStats {
        val verify = { owner.ensureActive() }
        val bind: (Socket) -> Unit = { tcp.set(it) }
        val socket = try { SiftWire.open(peer, bind=bind, check=verify) }
        catch (failure: SyncFailure) {
            val address = findSift(app,peer) ?: throw failure
            SiftWire.open(peer,listOf(address),bind,verify)
        }
        return socket.use { wire ->
            // If the QR was consumed just before a dropped connection, recover the client key
            // on request. A pending link grants no background access.
            if (invitation != null) prefs.edit().putString("pending",peer.encode()).commit()
            val connected = wire.authenticate(peer,invitation?.secret,Build.MODEL)
            if (!prefs.edit().putString("mac",connected.encode()).remove("pending").commit()) throw SyncFailure(SyncIssue.Write)
            mutable.update { it.copy(mac=connected.name) }
            if (invitation != null) schedule()
            val version = wire.version
            val mustPull = prefs.getBoolean("incomplete",false) || invitation != null || version == null || prefs.getString("version",null) != version
            val result = CopyScreenshots(app,source,ledger,peer.pin,verify) { progress ->
                mutable.update { it.copy(progress=progress) }
            }.exchange(wire,list,pull=mustPull)
            if (mustPull) prefs.edit().putString("version",version).putBoolean("incomplete", result.skipped > 0).apply()
            result
        }
    }

    fun retryPending() = scope.launch {
        val pending = SiftLink.decode(prefs.getString("pending",null)) ?: return@launch
        gate.withLock {
            if (link != null) return@withLock
            try {
                mutable.update { it.copy(progress=SyncStep("Checking the link",CopyStats())) }
                val connected = SiftWire.open(pending).use { it.authenticate(pending) }
                prefs.edit().putString("mac",connected.encode()).remove("pending").apply()
                mutable.update { it.copy(mac=connected.name,problem=null) }
                schedule()
                start()
            } catch (_: Exception) { problem("Make a fresh pairing code in Sift and scan it here.") }
            finally { mutable.update { it.copy(progress=null) } }
        }
    }

    fun stop() {
        current.get()?.cancel()
        val socket = tcp.getAndSet(null)
        if (socket != null) scope.launch { runCatching { socket.close() } }
    }

    fun forget() {
        stop()
        scope.launch {
            gate.withLock {
                val old = link ?: SiftLink.decode(prefs.getString("pending",null))
                tree?.release()
                prefs.edit().clear().commit()
                schedule()
                mutable.value = SyncState()
                if (old != null) {
                    val notified = runCatching {
                        SiftWire.open(old).use { it.authenticate(old); it.forget() }
                    }.isSuccess
                    if (!notified && link == null) problem("Disconnected here. Choose Disconnect in Sift on your Mac too.")
                }
            }
        }
    }

    fun hasPending() = prefs.contains("pending") && link == null

    private fun history() {
        val peer = link ?: return
        val (sent,received) = ledger.totals(peer.pin)
        val recent = ledger.recent(peer.pin).filter { file ->
            val exists = runCatching { app.contentResolver.getType(file.uri) != null }.getOrDefault(false)
            if (!exists) ledger.hide(file.uri)
            exists
        }
        mutable.update { it.copy(files=recent,sent=sent,received=received) }
    }

    fun removeHistory(uri: Uri?) = scope.launch {
        gate.withLock {
            if (uri == null) ledger.clearHistory() else ledger.hide(uri)
            history()
        }
    }

    companion object {
        @Volatile private var shared: SiftSync? = null
        fun get(context: Context): SiftSync = shared ?: synchronized(this) {
            shared ?: SiftSync(context.applicationContext).also { shared = it }
        }
    }
}
