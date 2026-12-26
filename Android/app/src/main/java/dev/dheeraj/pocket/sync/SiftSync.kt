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
    val allMedia: Boolean = false,
    val screenshotLimit: Int = 25,
    val visualIndex: Boolean = false,
    val access: MediaAccess = MediaAccess.None,
    val media: MediaCounts = MediaCounts(),
    val mediaRevision: Int = 0,
    val withdrawals: Int = 0,
    val mediaWaiting: Boolean = false,
    val automatic: Boolean = true,
    val mobile: Boolean = false,
    val anywhere: Boolean = false,
    val mediaLink: Boolean = false,
    val viaCloud: Boolean = false,
    val queued: Int = 0,
    val indexed: Int = 0,
    val searchVersion: Int = 0,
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
    private val library = PhoneMedia(app)
    private val album = AlbumCache(File(app.cacheDir,"sift-packs"),scope,{ link?.relay },::unmetered)
    val ready = ReadyClient(app,album,{ link?.relay },::unmetered)
    private val hints by lazy { PhotoHints(app) }
    private val assisted = AssistedPhotos(app,{ link?.relay },::unmetered)
    private val screenshotLimit get() = prefs.getInt("screen-limit",25).takeIf { it in listOf(0,10,25,50,100) } ?: 25
    private val visualIndex get()=usingMedia && (link?.relay?.slot?.let { prefs.getString("visual-slot",null)==it }==true)
    private val digest by lazy { PhoneDigest(app,ledger.writableDatabase) }
    private val usingMedia get() = prefs.getBoolean("allMedia",false)
    private fun catalog(slot: String) = MediaCatalog(ledger.writableDatabase,slot,link?.pin,screenshotLimit) { peer,packs ->
        if (peer==link?.mediaSlot) mutable.update { it.copy(withdrawals=it.withdrawals+1,mediaRevision=it.mediaRevision+1) }
        retirePacks(peer,packs)
    }

    suspend fun stillVisible(tiles: List<MediaTile>) = withContext(Dispatchers.IO) {
        val key = link?.mediaSlot ?: return@withContext false
        catalog(key).stillVisible(tiles.map { it.item.id }) && key==link?.mediaSlot
    }

    private fun retirePacks(slot: String, removed: Set<String>) {
        if (link?.relay?.slot!=slot || removed.isEmpty()) return
        val cached=album.cached(slot).intersect(removed)
        if (cached.isEmpty()) return
        val documents=ready.state.value.files.flatMap { file -> file.parts.map { it.pack } }
        album.evict(slot,catalog(slot).unreferenced(cached-documents.toSet()))
    }

    private fun sweepOldPreviews() {
        val slot=link?.relay?.slot ?: return
        if (prefs.getString("pack-sweep-v2",null)==slot || ready.state.value.stale) return
        retirePacks(slot,album.cached(slot))
        if (link?.relay?.slot==slot) prefs.edit().putString("pack-sweep-v2",slot).apply()
    }
    private val automatic get() = prefs.getBoolean("auto", true)
    private val mobile get() = prefs.getBoolean("mobile",false)
    private val mutable = MutableStateFlow(SyncState(mac = link?.name, folder = prefs.getString("name",null),
        automatic = automatic, mobile=mobile, screenshotLimit=screenshotLimit, visualIndex=visualIndex, anywhere=link?.relay != null, allMedia=usingMedia,
        access=library.access,mediaLink=link?.relay != null || prefs.getBoolean("mediaLink",false),
        viaCloud=prefs.getBoolean("cloud",false), last = prefs.getLong("last", 0)))
    val state = mutable.asStateFlow()

    init {
        scope.launch {
            gate.withLock {
                File(app.cacheDir, "sift-download.part").delete()
                File(app.cacheDir,"photo-edit").listFiles()?.filter { it.isFile &&
                    System.currentTimeMillis() - it.lastModified()>86_400_000L }?.forEach { it.delete() }
                if (usingMedia) runCatching { refreshOrigins() }
                if (link != null) {
                    runCatching {
                        val peer=catalog(link?.mediaSlot.orEmpty())
                        if (peer.counts().bulk) peer.requestAll(false)
                        peer.trimPreviews()
                        history()
                    }
                    ready.local()
                    runCatching { sweepOldPreviews() }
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
                prefs.edit().putString("tree",uri.toString()).putString("name",name).putBoolean("allMedia",false)
                    .remove("generation").apply()
                if (old?.allMedia == true) {
                    setVisualIndex(false)
                    catalog(link?.mediaSlot.orEmpty()).reconcile { }
                }
                ledger.retainSources(files.files)
                if (old?.tree != uri) old?.release()
                mutable.update { it.copy(folder=name,problem=null,allMedia=false,media=it.media.copy(local=0)) }
                schedule()
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) {
                if (old?.tree != uri) source.release()
                problem(SyncIssue.Folder.text)
            }
        }
    }

    fun selectLibrary() = scope.launch {
        gate.withLock {
            if (library.access == MediaAccess.None) {
                problem("Allow photos and videos, or choose a single screenshots folder.")
                return@withLock
            }
            val previous = tree
            val name = if (library.access == MediaAccess.All) "All photos & videos" else "Selected photos & videos"
            prefs.edit().putString("tree",PhoneMedia.pictures.toString()).putString("name",name)
                .putBoolean("allMedia",true).remove("generation").apply()
            if (previous?.allMedia == false) {
                ledger.retainSources(emptyList())
                previous.release()
            }
            mutable.update { it.copy(folder=name,allMedia=true,access=library.access,problem=null) }
            try {
                refreshOrigins()
                schedule()
                if (link != null && automatic && unmetered()) start(background=true)
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { problem("Couldn’t read the media library. Check photo access and try again.") }
        }
    }

    fun permissionsChanged() = scope.launch {
        val currentAccess = library.access
        val changed = state.value.access != currentAccess || usingMedia && currentAccess==MediaAccess.Selected
        if (changed) mutable.update { it.copy(access=currentAccess) }
        if (currentAccess==MediaAccess.None && visualIndex) setVisualIndex(false)
        if (usingMedia && (changed || currentAccess != MediaAccess.None)) {
            refreshLocal(invalidate = changed)
            if (changed && link != null && automatic && unmetered()) start(background=true)
        }
    }

    /** The phone library also works without a Mac, and while sync or the network is off. */
    private suspend fun refreshLocal(invalidate: Boolean = false) {
        gate.withLock {
            if (invalidate) prefs.edit().remove("generation").apply()
            try { refreshOrigins() }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { problem("Couldn’t refresh this phone. Check photo access.") }
        }
    }

    private suspend fun refreshOrigins() {
        if (!usingMedia) return
        val generation = library.generation()
        if (generation != null && prefs.getString("generation",null) == generation) {
            if (state.value.mediaRevision==0) {
                val counts=catalog(link?.mediaSlot.orEmpty()).counts()
                mutable.update { it.copy(media=counts,mediaRevision=1) }
            }
            return
        }
        val peer = catalog(link?.mediaSlot.orEmpty())
        val job = currentCoroutineContext().job
        peer.reconcile { emit -> library.scan({ job.ensureActive() },emit) }
        prefs.edit().putString("generation",generation).apply()
        val counts = peer.counts()
        mutable.update { it.copy(media=counts,mediaRevision=it.mediaRevision+1,access=library.access) }
    }

    suspend fun gallery(mac: Boolean, text: String, video: Boolean?, limit: Int = 90, offset: Int = 0) =
        withContext(Dispatchers.IO) {
            val key = link?.mediaSlot
            if (mac && key == null || !mac && !usingMedia) return@withContext MediaShelf()
            val page = catalog(key.orEmpty()).shelf(mac,text,video,limit,offset)
            ensureActive()
            if (key == link?.mediaSlot) page else MediaShelf()
        }

    suspend fun galleryTile(id: String): MediaTile? = withContext(Dispatchers.IO) {
        val key=link?.mediaSlot ?: return@withContext null
        if (!MediaEntry.key.matches(id)) return@withContext null
        val tile=catalog(key).tile(id)
        ensureActive()
        if (key==link?.mediaSlot) tile else null
    }

    suspend fun galleryDays(mac: Boolean,video: Boolean?): List<Pair<Long,Int>> = withContext(Dispatchers.IO) {
        val key = link?.mediaSlot
        if (mac && key == null || !mac && !usingMedia) return@withContext emptyList()
        val result = catalog(key.orEmpty()).days(mac,video)
        ensureActive()
        if (key==link?.mediaSlot) result else emptyList()
    }

    suspend fun rankedGallery(mac: Boolean,text: String,video: Boolean?,limit: Int,offset: Int,
                              assist: Boolean = false): MediaShelf = withContext(Dispatchers.IO) {
        val key = link?.mediaSlot
        if (mac && key == null || !mac && !usingMedia) return@withContext MediaShelf()
        val cloud = if (assist && offset==0 && text.trim().length>=2) assisted.find(text,mac) else PhotoAnswer()
        ensureActive()
        if (key!=link?.mediaSlot) return@withContext MediaShelf()
        val found=catalog(key.orEmpty()).ranked(text,mac,video,limit,offset,hints,cloud)
        ensureActive()
        if (key==link?.mediaSlot) found else MediaShelf()
    }

    /** Private, replaceable input for the editor, created only by an explicit action. */
    suspend fun usePreview(tile: MediaTile,data: PreviewData): Uri = withContext(Dispatchers.IO) {
        require(link?.relay?.slot==data.slot && MediaEntry.key.matches(tile.item.id) && catalog(data.slot).available(tile.item.id))
        require(if (data.clip) tile.item.kind=="video" && AlbumRef.motion(data.bytes)
            else AlbumRef.picture(data.bytes,fullScreen=true))
        val dir=File(app.cacheDir,"photo-edit").apply { mkdirs() }
        val target=File.createTempFile("edit-","."+data.ext,dir)
        try {
            dev.dheeraj.pocket.storage.PocketSpace.budget(app).open(target).use { work ->
                work.beforeWrite(data.bytes.size.toLong())
                target.writeBytes(data.bytes)
            }
            ensureActive()
            if (link?.relay?.slot!=data.slot || !catalog(data.slot).available(tile.item.id)) throw IOException()
            dir.listFiles()?.filter { it!=target && it.isFile }?.sortedByDescending { it.lastModified() }
                ?.drop(23)?.forEach { it.delete() }
            androidx.core.content.FileProvider.getUriForFile(app,app.packageName+".fileprovider",target)
        } catch (failure: Throwable) {
            target.delete()
            throw failure
        }
    }

    /** Opt-in is per pair. Switching phones or revoking library access cancels the current job. */
    fun setVisualIndex(enabled: Boolean) {
        val peer=link?.relay
        if (enabled && (peer==null || !usingMedia || library.access==MediaAccess.None ||
            !ready.state.value.available || !ready.state.value.enabled)) return
        val edit=prefs.edit()
        if (enabled) edit.putString("visual-slot",peer?.slot).remove("retire-visual")
        else edit.remove("visual-slot").putString("retire-visual",peer?.slot)
        edit.apply()
        mutable.update { it.copy(visualIndex=enabled) }
        if (enabled) {
            if (visualNetwork()) start()
        } else scope.launch {
            gate.withLock {
                if (!visualIndex && peer?.slot==link?.relay?.slot) {
                    val box=peer?.let { runCatching { AzureMailbox(it) { }.open() }.getOrNull() }
                    val cleared=runCatching { digest.clear(box,peer) }.isSuccess
                    if (box!=null && cleared && prefs.getString("retire-visual",null)==peer.slot)
                        prefs.edit().remove("retire-visual").apply()
                }
            }
        }
    }

    private fun visualNetwork(): Boolean = runCatching {
        val net=app.getSystemService(ConnectivityManager::class.java)
        val power=app.getSystemService(android.os.PowerManager::class.java)
        val battery=app.getSystemService(android.os.BatteryManager::class.java)
        val percent=battery?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        net?.activeNetwork!=null && !net.isActiveNetworkMetered && power!=null && !power.isPowerSaveMode &&
            (battery?.isCharging==true || percent>=30) &&
            (Build.VERSION.SDK_INT<29 || power.currentThermalStatus<android.os.PowerManager.THERMAL_STATUS_MODERATE)
    }.getOrDefault(false)

    /** This is optional and must never fail a file transfer. Even when mobile sync
     * is enabled, visual analysis runs only on an unmetered connection. */
    private fun visualBatch(box: Storage,peer: RelayLink,verify: ()->Unit) {
        try {
            if (!visualIndex) {
                if (prefs.getString("retire-visual",null)==peer.slot && link?.relay?.slot==peer.slot) {
                    digest.clear(box,peer)
                    prefs.edit().remove("retire-visual").apply()
                }
                return
            }
            if (!visualNetwork() || !ready.state.value.available || !ready.state.value.enabled) return
            val index=File(File(File(app.noBackupFilesDir,"ready"),peer.slot),"index")
            if (index.length() !in 29..1048576) return
            val grant=ReadyBundle.open(android.util.AtomicFile(index).readFully(),peer)
            if (!grant.enabled) return
            val cap=screenshotLimit
            val check = {
                verify()
                if (link?.relay?.slot!=peer.slot || !visualIndex || screenshotLimit!=cap || !visualNetwork() ||
                    !ready.state.value.enabled || !ready.state.value.available || library.access==MediaAccess.None)
                    throw SyncFailure(SyncIssue.Denied)
            }
            check()
            digest.exchange(box,peer,grant.key,cap,check)
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { /* Retry the single pending batch on a later sync. */ }
    }

    fun setScreenshotLimit(limit: Int) {
        if (limit !in listOf(0,10,25,50,100) || limit==screenshotLimit) return
        prefs.edit().putInt("screen-limit",limit).apply()
        mutable.update { it.copy(screenshotLimit=limit,mediaRevision=it.mediaRevision+1) }
        scope.launch {
            gate.withLock {
                link?.let { catalog(it.mediaSlot).trimPreviews() }
            }
        }
    }

    suspend fun savePreview(tile: MediaTile,preview: PreviewData,destination: Uri?): SavedReady {
        val peer = link?.relay ?: throw IOException()
        val name=tile.item.name.substringBeforeLast('.').take(60)+"-preview."+preview.ext
        if (peer.slot!=preview.slot) throw IOException()
        return saveDownload(app,name,preview.mime,preview.bytes,destination) {
            link?.relay?.slot==preview.slot && catalog(peer.slot).available(tile.item.id)
        }
    }

    suspend fun preview(tile: MediaTile,highQuality: Boolean=false): PreviewData? = withContext(Dispatchers.IO) {
        val peer = link?.relay ?: return@withContext null
        val file = tile.item
        val clip = file.kind=="video" && file.detail!=null
        val detail = if (file.detail!=null && (highQuality || clip)) detail(tile) else null
        val data=detail ?: if (clip) null else thumbnail(tile)
        if (data==null || peer.slot!=link?.relay?.slot) return@withContext null
        if (clip) return@withContext PreviewData(data,null,peer.slot)
        if (!AlbumRef.picture(data,fullScreen=true)) return@withContext null
        val image=decodePreview(data,2560) ?: return@withContext null
        PreviewData(data,image,peer.slot,less=file.detail!=null && detail==null)
    }

    suspend fun detail(tile: MediaTile): ByteArray? = withContext(Dispatchers.IO) {
        val peer=link?.relay ?: return@withContext null
        val ref=AlbumRef.parse(tile.item.detail) ?: return@withContext null
        if (!catalog(peer.slot).available(tile.item.id)) return@withContext null
        val bytes=album.read(peer,ref) ?: return@withContext null
        ensureActive()
        if (peer.slot!=link?.relay?.slot || !catalog(peer.slot).available(tile.item.id)) return@withContext null
        val usable=if (tile.item.kind=="video") AlbumRef.motion(bytes) else AlbumRef.picture(bytes,fullScreen=true)
        bytes.takeIf { usable }
    }

    suspend fun thumbnail(tile: MediaTile): ByteArray? = withContext(Dispatchers.IO) {
        val file = tile.saved ?: tile.local
        if (file != null) return@withContext runCatching { library.thumbnail(file,tile.item.kind=="video") }.getOrNull()
        val slot = link?.mediaSlot ?: return@withContext null
        val media = catalog(slot)
        if (!media.available(tile.item.id)) return@withContext null
        val online = link?.relay
        val ref = AlbumRef.parse(tile.item.album)
        if (online != null && ref != null) {
            val preview = album.read(online,ref)
            if (link?.mediaSlot != slot || !media.available(tile.item.id)) return@withContext null
            if (preview != null && AlbumRef.picture(preview)) return@withContext preview
        }
        if (tile.item.image != null) return@withContext tile.item.image
        if (tile.preview==0) {
            media.request(tile.item.id,preview=true)
            kickMedia(preview=true)
        }
        null
    }

    private val refresh = AtomicReference<Job?>()
    private fun kickMedia(preview: Boolean = false) {
        if (preview && !automatic) return
        val task = scope.launch(start=CoroutineStart.LAZY) {
            delay(if (preview) 600 else 60)
            current.get()?.join()
            if (!unmetered()) {
                mutable.update { it.copy(mediaWaiting=true) }
                return@launch
            }
            if (!preview || automatic) start().join()
        }
        refresh.getAndSet(task)?.cancel()
        task.start()
    }
    fun saveOriginal(id: String, cancel: Boolean = false) = scope.launch {
        val peer = catalog(link?.mediaSlot ?: return@launch)
        peer.request(id,cancel=cancel)
        updateMedia(peer)
        if (!cancel) kickMedia()
    }
    fun saveAllOriginals(enabled: Boolean) = scope.launch {
        if (enabled) return@launch
        val peer = catalog(link?.mediaSlot ?: return@launch)
        peer.requestAll(false)
        updateMedia(peer)
    }
    private fun updateMedia(peer: MediaCatalog) {
        val totals = peer.counts()
        if (peer.slot == link?.mediaSlot) mutable.update { it.copy(media=totals,mediaRevision=it.mediaRevision+1) }
    }

    fun automatic(value: Boolean) {
        prefs.edit().putBoolean("auto",value).apply()
        mutable.update { it.copy(automatic=value) }
        schedule()
    }

    fun mobile(value: Boolean) {
        prefs.edit().putBoolean("mobile",value).apply()
        mutable.update { it.copy(mobile=value) }
        schedule()
        if (value) foreground()
    }

    private fun schedule() {
        val enabled = automatic && link != null
        val ok = ScreenshotSyncJob.schedule(app,enabled,if (enabled) tree?.children else null,mobile=mobile)
        if (enabled && !ok) problem("Android paused background sync. Open Pocket or tap Sync now to try again.")
    }

    suspend fun search(text: String, topic: String?,limit: Int = 80) = withContext(Dispatchers.IO) {
        val pin = link?.pin ?: return@withContext RecallResult()
        val hits = RecallIndex.find(ledger.readableDatabase,pin,text,topic,limit.coerceIn(1,500))
        ensureActive()
        if (link?.pin == pin) hits else RecallResult()
    }

    suspend fun details(item: RecallMatch) = withContext(Dispatchers.IO) {
        val pin = link?.pin ?: return@withContext null
        RecallIndex.details(ledger.readableDatabase,pin,item)
    }

    fun foreground() {
        if (!automatic || link == null || !unmetered()) return
        if (System.currentTimeMillis() - prefs.getLong("attempt",0) !in 0..19_999) start(background=true)
    }

    /** The connection is scoped to the visible app. The system scheduler takes over on pause. */
    fun visible(): Job = scope.launch {
        state.map {
            val remote = it.automatic && it.mac != null
            val folder = if (it.allMedia && it.access!=MediaAccess.None || remote) tree?.tree else null
            folder to remote
        }.distinctUntilChanged().collectLatest { (uri, remote) ->
            if (uri == null) return@collectLatest
            if (remote) foreground()
            LiveScreenshots(app,ScreenshotFolder(app,uri)).listen(
                link = { if (remote) link else null }, unmetered = ::unmetered, busy = { current.get() != null },
                version = { if (prefs.getBoolean("cloud",false)) null else prefs.getString("version",null) },
                refresh = { start(background=true).join() },
                pending = { state.value.mediaWaiting || state.value.media.pending > 0 },
                localRefresh = { refreshLocal() },
                acceptAnswer = { visualIndex && ready.state.value.enabled && visualNetwork() },
            )
        }
    }

    private fun unmetered() = runCatching {
        val manager = app.getSystemService(ConnectivityManager::class.java)
        manager?.activeNetwork != null && (mobile || !manager.isActiveNetworkMetered)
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
                    refreshOrigins()
                    // Full-library sync sends descriptors. A dedicated screenshot folder is
                    // an explicit export source, restricted to the latest selected count.
                    val list = if (source.allMedia || screenshotLimit==0) FolderListing(emptyList())
                    else source.list { owner.ensureActive() }.let { it.copy(files=it.files.take(screenshotLimit)) }
                    if (!source.allMedia) ledger.retainSources(list.files)
                    val name = if (source.allMedia) when (library.access) {
                        MediaAccess.All -> "All photos & videos"
                        MediaAccess.Selected -> "Selected photos & videos"
                        MediaAccess.None -> "Photo access paused"
                    } else source.name() + " · " + list.files.size + if (list.files.size == 1) " image" else " images"
                    prefs.edit().putString("name",name).apply()
                    mutable.update { it.copy(folder=name) }
                    val result = exchange(peer,source,list,invitation,owner)
                    val time = System.currentTimeMillis()
                    prefs.edit().putLong("last",time).apply()
                    val feedback = if (!background || result.sent + result.received + result.queued > 0) 1 else 0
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

    // Pairing and publishing the owner's first encrypted file index can cross
    // in transit. A bounded retry reads just the new grant, without requesting
    // a second Claude scan or sleeping through the normal minute-long cache.
    private fun firstReady(relay: RelayLink) = scope.launch {
        for (wait in listOf(0L,2_000L,5_000L,10_000L,18_000L)) {
            delay(wait)
            if (link?.relay?.slot!=relay.slot || !unmetered() || ready.state.value.available) return@launch
            ready.refresh(pairing=true)
        }
    }

    private suspend fun exchange(peer: SiftLink, source: ScreenshotFolder, list: FolderListing,
                                 invitation: Invitation?, owner: Job): CopyStats {
        val verify = { owner.ensureActive() }
        val bind: (Socket) -> Unit = { tcp.set(it) }
        val relay = peer.relay
        val socket = try {
            val targets = if (relay == null) peer.addresses else peer.addresses.take(2)
            SiftWire.open(peer,targets,bind,verify)
        } catch (failure: SyncFailure) {
            verify()
            if (relay != null) {
                if (invitation != null) prefs.edit().putString("pending",peer.encode()).commit()
                mutable.update { it.copy(progress=SyncStep(if (invitation == null) "Checking encrypted queue"
                    else "Linking through Sift",CopyStats())) }
                val mailbox = AzureMailbox(relay,verify)
                val cloud = if (invitation != null) mailbox.pair(invitation,Build.MODEL) else mailbox.open()
                verify()
                saveLink(peer,cloud=true)
                if (invitation == null) scope.launch { ready.refresh() }
                else { schedule(); firstReady(relay) }
                val copier = CopyScreenshots(app,source,ledger,peer.pin,verify) { progress ->
                    mutable.update { it.copy(progress=progress) }
                }
                val result = copier.exchange(cloud,relay,list)
                if (invitation==null) visualBatch(cloud,relay,verify)
                syncMedia(cloud,relay,copier,source,result,verify,first=invitation!=null)
                return result
            }
            val address = findSift(app,peer) ?: throw failure
            SiftWire.open(peer,listOf(address),bind,verify)
        }
        return socket.use { wire ->
            // If the QR was consumed just before a dropped connection, recover the client key
            // on request. A pending link grants no background access.
            if (invitation != null) prefs.edit().putString("pending",peer.encode()).commit()
            val connected = wire.authenticate(peer,invitation?.secret,Build.MODEL)
            prefs.edit().putBoolean("mediaLink",wire.supportsMedia).apply()
            saveLink(connected,cloud=false)
            if (invitation != null) {
                schedule()
                connected.relay?.let { firstReady(it) }
            }
            val version = wire.version
            val mustPull = prefs.getBoolean("incomplete",false) || invitation != null || version == null || prefs.getString("version",null) != version
            val copier = CopyScreenshots(app,source,ledger,peer.pin,verify) { progress ->
                mutable.update { it.copy(progress=progress) }
            }
            var directMedia=false
            val result = copier.exchange(wire,list,pull=false) {
                if (wire.supportsMedia && unmetered() && wire.beginMedia()) {
                    directMedia=true
                    val catalog = catalog(connected.mediaSlot)
                    val more=NearbyMedia(app,wire,catalog,source.allMedia,verify) { title ->
                        mutable.update { it.copy(progress=SyncStep(title,CopyStats())) }
                    }.exchange()
                    updateMedia(catalog)
                    mutable.update { it.copy(mediaWaiting=more) }
                }
            }
            if (mustPull) prefs.edit().putString("version",version).putBoolean("incomplete", result.skipped > 0).apply()
            // A direct transfer can finish without internet. Check separately
            // for later index pages, with no second upload scan.
            if (relay != null && invitation == null) {
                scope.launch { ready.refresh() }
                try {
                    val storage = AzureMailbox(relay,verify).open()
                    val delta = copier.exchange(storage,relay,FolderListing(emptyList()))
                    visualBatch(storage,relay,verify)
                    if (!directMedia) syncMedia(storage,relay,copier,source,delta,verify)
                    else if (unmetered()) {
                        val remote = catalog(connected.mediaSlot)
                        val paths = copier.queueSnapshot.keys
                        if (remote.requests().isEmpty()) MediaFlow.removeStale(storage,paths)
                        val metadata = paths.filter { it.startsWith("cm/") || it.startsWith("acp/") || it.startsWith("cp/") }.toSet()
                        if (metadata.isNotEmpty()) {
                            MediaFlow(app,relay,remote,false,verify) { }.exchange(storage,metadata,0L,false)
                            updateMedia(remote)
                        }
                    }
                    return@use result.copy(indexed=delta.indexed,received=result.received+delta.received,
                        sent=result.sent+delta.sent,skipped=result.skipped+delta.skipped)
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { /* Keep the successful LAN result. */ }
            }
            result
        }
    }

    private suspend fun syncMedia(storage: Storage, relay: RelayLink, copier: CopyScreenshots, source: ScreenshotFolder,
                                  stats: CopyStats, verify: () -> Unit, first: Boolean=false) {
        if (!unmetered()) {
            mutable.update { it.copy(mediaWaiting=true) }
            return
        }
        val peer = catalog(relay.slot)
        val flow = MediaFlow(app,relay,peer,source.allMedia,verify) { title ->
            mutable.update { it.copy(progress=SyncStep(title,stats)) }
        }
        var files = copier.queueSnapshot
        var room = copier.remainingBytes
        var waits = 0
        var passes = 0
        do {
            verify()
            if ("disconnect" in files) throw SyncFailure(SyncIssue.Denied)
            val change = flow.exchange(storage,files.keys,room,mayUpload=true)
            updateMedia(peer)
            val warmingUp = first && waits<3 && mutable.value.media.mac==0
            val pending = change.active || change.waiting || change.damaged || warmingUp
            mutable.update { it.copy(mediaWaiting=pending) }
            if (!pending || !unmetered() || ++passes >= 32) return
            if (!change.active && ++waits > 3) return
            if (change.active) waits = 0
            delay(if (change.active) 180L else if (warmingUp) 1600L*waits else 1800L)
            files = storage.list()
            room = 2_147_483_648L - files.values.sumOf { it.toLong() }
        } while (true)
    }

    private fun saveLink(peer: SiftLink, cloud: Boolean) {
        if (!prefs.edit().putString("mac",peer.encode()).putBoolean("cloud",cloud).remove("pending").commit())
            throw SyncFailure(SyncIssue.Write)
        mutable.update { it.copy(mac=peer.name,anywhere=peer.relay != null,mediaLink=peer.relay != null || prefs.getBoolean("mediaLink",false),viaCloud=cloud,problem=null) }
    }

    fun retryPending() = scope.launch {
        val pending = SiftLink.decode(prefs.getString("pending",null)) ?: return@launch
        gate.withLock {
            if (link != null) return@withLock
            try {
                mutable.update { it.copy(progress=SyncStep("Checking the link",CopyStats())) }
                val nearby = runCatching { SiftWire.open(pending).use { it.authenticate(pending) } }.getOrNull()
                if (nearby != null) saveLink(nearby,cloud=false)
                else {
                    val mail = pending.relay ?: throw SyncFailure(SyncIssue.Denied)
                    AzureMailbox(mail) { ensureActive() }.open(wait=true)
                    saveLink(pending,cloud=true)
                }
                schedule()
                pending.relay?.let { firstReady(it) }
                start()
            } catch (_: Exception) { problem("Make a fresh pairing code in Sift and scan it here.") }
            finally { mutable.update { it.copy(progress=null) } }
        }
    }

    fun stop() {
        refresh.getAndSet(null)?.cancel()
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
                ledger.retainSources(emptyList())
                if (old != null) runCatching { ledger.clearIndex(old.pin) }
                val media = catalog(old?.mediaSlot.orEmpty())
                runCatching { digest.clear(null,old?.relay) }
                MediaReceiver(app,media).clear()
                media.clear()
                prefs.edit().clear().commit()
                File(app.cacheDir,"photo-edit").deleteRecursively()
                album.clear()
                ready.clear()
                schedule()
                mutable.value = SyncState()
                if (old != null) {
                    val notified = runCatching {
                        SiftWire.open(old).use { it.authenticate(old); it.forget() }
                    }.isSuccess
                    val closed = notified || old.relay?.let { relay ->
                        runCatching {
                            AzureMailbox(relay) { ensureActive() }.open().put("disconnect",byteArrayOf(1))
                        }.isSuccess
                    } == true
                    if (!closed && link == null) problem("Disconnected here. Choose Disconnect in Sift on your Mac too.")
                }
            }
        }
    }

    fun hasPending() = prefs.contains("pending") && link == null

    private fun history() {
        val peer = link ?: return
        val (sent,received) = ledger.totals(peer.pin)
        updateMedia(catalog(peer.mediaSlot))
        val recent = ledger.recent(peer.pin).filter { file ->
            val exists = runCatching { app.contentResolver.getType(file.uri) != null }.getOrDefault(false)
            if (!exists) ledger.hide(file.uri)
            exists
        }
        val queued = if (peer.relay == null) 0 else ledger.pending(peer.pin).size
        val indexed = RecallIndex.count(ledger.readableDatabase,peer.pin)
        mutable.update { it.copy(files=recent,sent=sent,received=received,queued=queued,indexed=indexed,
            searchVersion=it.searchVersion+1) }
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
