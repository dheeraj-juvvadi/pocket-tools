package dev.dheeraj.pocket.sync

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.AtomicFile
import androidx.core.content.FileProvider
import dev.dheeraj.pocket.fit.FitEngine
import dev.dheeraj.pocket.fit.FitSpec
import dev.dheeraj.pocket.fit.MAX_KB
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class SavedReady(val uri: Uri,val name: String,val bytes: Int)

/** Only authenticated, bounded packets are cached. File keys come from Sift.
 * The service has no vault key and accepts no user/model-generated prompts. */
internal class ReadyClient(
    private val app: Context,private val cache: AlbumCache,
    private val link: () -> RelayLink?,private val online: () -> Boolean,
) {
    private val gate=Mutex()
    private val folder=File(app.noBackupFilesDir,"ready")
    private val prefs=app.getSharedPreferences("ready-actions",Context.MODE_PRIVATE)
    private val mutable=MutableStateFlow(ReadyView())
    val state=mutable.asStateFlow()
    private var lastCheck=0L
    private var lastRequest=0L
    var adaptive: Boolean
        get()=prefs.getBoolean("adaptive",true)
        set(value) { prefs.edit().putBoolean("adaptive",value).apply() }
    private fun hidden(peer: RelayLink)=prefs.getStringSet(peer.slot,emptySet()).orEmpty().toSet()
    private fun file(peer: RelayLink,name: String)=File(File(folder,peer.slot),name)
    private fun read(peer: RelayLink,name: String): ByteArray? {
        val file=file(peer,name)
        return if (file.length() in 29..1_048_576) AtomicFile(file).readFully() else null
    }
    private fun put(peer: RelayLink,name: String,data: ByteArray) {
        val target=file(peer,name)
        target.parentFile?.mkdirs()
        val atomic=AtomicFile(target)
        val sink=atomic.startWrite()
        try { sink.write(data);atomic.finishWrite(sink) }
        catch (e:Exception) { atomic.failWrite(sink);throw e }
    }

    private fun snapshot(peer: RelayLink,activity: ReadyActivity?=null) {
        val raw=read(peer,"index") ?: run { mutable.value=ReadyView(paired=true);return }
        val index=ReadyBundle.open(raw,peer)
        val view=runCatching { ReadyView.read(index,read(peer,"view"),hidden(peer)) }
            .getOrElse { ReadyView.read(index,null,hidden(peer)).copy(stale=true) }
        if (link()?.slot==peer.slot) mutable.value=view.copy(activity=activity)
    }

    suspend fun local()=withContext(Dispatchers.IO) {
        gate.withLock {
            val peer=link() ?: return@withLock
            runCatching { snapshot(peer) }.onFailure { mutable.value=ReadyView(paired=true,stale=true) }
        }
    }

    suspend fun refresh(force: Boolean=false, observe: Boolean=false, pairing: Boolean=false): Boolean = withContext(Dispatchers.IO) {
        gate.withLock {
            val peer=link() ?: return@withLock false
            val job=currentCoroutineContext().job
            val check: () -> Unit = {
                job.ensureActive()
                if (link()?.slot!=peer.slot) throw CancellationException()
                if (!online()) throw SyncFailure(SyncIssue.Internet)
            }
            try {
                if (!mutable.value.paired) snapshot(peer)
                val now=System.currentTimeMillis()
                if (!online()) {
                    mutable.value=mutable.value.copy(activity=null,note="Waiting for a connection allowed by sync settings.")
                    return@withLock false
                }
                if (!force && !observe && !pairing && now-lastCheck in 1..60_000L)
                    return@withLock lastRequest>0 && lastRequest/1000>mutable.value.checked && now-lastRequest<180_000
                val box=AzureMailbox(peer,check).open()
                val index=if (observe) read(peer,"index") else box.get("ready/files",1_048_576)
                lastCheck=now
                if (index==null) {
                    if (!observe && mutable.value.available) {
                        check()
                        File(folder,peer.slot).deleteRecursively()
                    }
                    mutable.value=ReadyView(paired=true)
                    return@withLock false
                }
                val docs=ReadyBundle.open(index,peer)
                check()
                if (!observe) put(peer,"index",index)
                if (!docs.enabled) {
                    snapshot(peer)
                    return@withLock false
                }
                val activity=try {
                    box.get("ready/activity",1024)?.let { ReadyActivity.read(it,docs.key) }
                } catch (e:CancellationException) { throw e } catch (_:Exception) { null }
                if (observe && activity?.running==true) {
                    check()
                    mutable.value=mutable.value.copy(activity=activity,note=null)
                    return@withLock true
                }
                val sealed=box.get("ready/view",196608)
                if (sealed!=null) {
                    val next=runCatching { ReadyView.read(docs,sealed,hidden(peer)) }.getOrNull()
                    if (next!=null && (next.checked >= mutable.value.checked || !mutable.value.available)) {
                        check()
                        put(peer,"view",sealed)
                    }
                }
                snapshot(peer,activity?.takeIf { it.running || (observe && it.at>=lastRequest/1000) })
                val view=mutable.value
                if (activity?.running==true) return@withLock true
                if (observe || (!force && now-view.updated*1000 in 0L..18_000_000L)) return@withLock false
                if (now-lastRequest in 1..(if (force) 60_000L else 480_000L)) return@withLock false
                box.put("ready/check",byteArrayOf(if (force) 2 else 1))
                lastRequest=now
                mutable.value=view.copy(activity=null)
                true
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) {
                mutable.value=mutable.value.copy(activity=null,note="Couldn’t check for requests. Showing saved files.")
                false
            }
        }
    }

    suspend fun dismiss(id: String?)=withContext(Dispatchers.IO) {
        gate.withLock {
            val peer=link() ?: return@withLock
            val ids=if (id==null) emptySet() else (hidden(peer)+id).toList().takeLast(160).toSet()
            prefs.edit().putStringSet(peer.slot,ids).apply()
            snapshot(peer,mutable.value.activity)
        }
    }
    suspend fun clear() = gate.withLock {
        folder.deleteRecursively()
        File(app.cacheDir,"ready-input").deleteRecursively()
        prefs.edit().clear().apply()
        lastCheck=0
        lastRequest=0
        mutable.value=ReadyView()
    }

    private suspend fun content(peer: RelayLink,file: ReadyFile): ByteArray = coroutineScope {
        require(mutable.value.files.any { it.id==file.id })
        val data=ByteArray(file.bytes)
        var position=0
        val pieces=file.parts.map { ref ->
            val start=position
            position += ref.length-28
            async {
                val part=cache.read(peer,ref) ?: throw IOException()
                ensureActive()
                require(part.size==ref.length-28)
                part.copyInto(data,start)
            }
        }
        pieces.awaitAll()
        require(AlbumRef.digestOf(data)==file.id)
        data
    }

    private suspend fun fit(original: ByteArray,file: ReadyFile,need: ReadyNeed): ByteArray {
        require(need.canResize(file))
        val work=File(app.cacheDir,"ready-input").apply { mkdirs() }
        val temp=File.createTempFile("input-","."+file.extension,work)
        try {
            temp.writeBytes(original)
            val uri=FileProvider.getUriForFile(app,app.packageName+".fileprovider",temp)
            val resolver=app.contentResolver
            val input=FitEngine.open(resolver,uri)
            try {
                val kb=if (need.maxBytes>0) (need.maxBytes/1000).coerceIn(1,MAX_KB) else MAX_KB
                val result=FitEngine.prepare(resolver,input,FitSpec(kb))
                return try { result.checkedBytes() } finally { result.preview.recycle() }
            } finally { input.photo.preview.recycle() }
        } finally { temp.delete() }
    }

    suspend fun save(file: ReadyFile,need: ReadyNeed?=null,destination: Uri?=null): SavedReady = withContext(Dispatchers.IO) {
        val peer=link() ?: throw IOException()
        val original=content(peer,file)
        val resize=need?.canResize(file)==true
        val data=if (resize) fit(original,file,requireNotNull(need)) else original
        val name=if (resize) file.name.substringBeforeLast('.')+"-upload.jpg" else file.name
        val mime=if (resize) "image/jpeg" else file.mime
        ensureActive()
        if (peer.slot!=link()?.slot) throw CancellationException()
        saveDownload(app,name,mime,data,destination) { peer.slot==link()?.slot }
    }
}

internal suspend fun saveDownload(
    app: Context, name: String, mime: String, data: ByteArray, destination: Uri?, allowed: () -> Boolean,
): SavedReady = withContext(Dispatchers.IO) {
        if (!allowed()) throw CancellationException()
        val resolver=app.contentResolver
        val target=if (destination!=null) destination else {
            if (Build.VERSION.SDK_INT<29) throw IOException()
            val values=ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME,name)
                put(MediaStore.MediaColumns.MIME_TYPE,mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH,Environment.DIRECTORY_DOWNLOADS+"/Pocket")
                put(MediaStore.MediaColumns.IS_PENDING,1)
            }
            resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,values) ?: throw IOException()
        }
        require(target.scheme=="content")
        try {
            resolver.openOutputStream(target,"wt")?.use { it.write(data) } ?: throw IOException()
            ensureActive()
            if (!allowed()) throw CancellationException()
            if (destination==null && Build.VERSION.SDK_INT>=29) {
                val values=ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING,0) }
                if (resolver.update(target,values,null,null)!=1) throw IOException()
            }
            SavedReady(target,name,data.size)
        } catch (e:Exception) {
            if (destination==null) runCatching { resolver.delete(target,null,null) }
            throw e
        }
}
