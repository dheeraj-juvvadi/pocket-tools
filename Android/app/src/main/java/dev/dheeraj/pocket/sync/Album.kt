package dev.dheeraj.pocket.sync

import android.graphics.BitmapFactory
import android.os.SystemClock
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Arrives inside a paired encrypted catalogue page. Keys stay on the devices.
 * The broker sees a digest of ciphertext, never a file name or image hash. */
internal class AlbumRef private constructor(val pack: String, private val key: String, val offset: Int, val length: Int) {
    fun open(bytes: ByteArray): ByteArray {
        require(bytes.size in offset+length..PACK_LIMIT && digestOf(bytes) == pack)
        return RelayPacket.open(bytes.copyOfRange(offset,offset+length),key,"album/1/"+offset)
    }

    companion object {
        const val PACK_LIMIT = 512 * 1024
        private val pattern = Regex("a1\\.([A-Za-z0-9_-]{43})\\.([A-Za-z0-9_-]{43})\\.(0|[1-9][0-9]{0,5})\\.([1-9][0-9]{0,5})")
        fun parse(value: String?): AlbumRef? {
            if (value == null || value.length > 108) return null
            val (pack,key,start,count) = pattern.matchEntire(value)?.destructured ?: return null
            val offset = start.toInt()
            val length = count.toInt()
            if (length !in 29..491_548 || offset > PACK_LIMIT-length ||
                key != token(Base64.getUrlDecoder().decode(key)) || pack != token(Base64.getUrlDecoder().decode(pack))) return null
            return AlbumRef(pack,key,offset,length)
        }
        fun digestOf(bytes: ByteArray) = token(MessageDigest.getInstance("SHA-256").digest(bytes))
        fun motion(bytes: ByteArray): Boolean {
            if (bytes.size !in 512..487_000 || String(bytes,4,4,Charsets.US_ASCII)!="ftyp") return false
            // Only our fast-start MP4 profile. The outer boxes must be complete.
            val data=java.nio.ByteBuffer.wrap(bytes)
            var meta=false
            var frame=false
            while (data.remaining()>=8) {
                val length=data.int
                val kind=data.int
                if (length < 8 || length-8 > data.remaining()) return false
                when (kind) {
                    0x6d6f6f76 -> meta=true  // moov
                    0x6d646174 -> { if (!meta) return false; frame=length>8 } // mdat
                }
                data.position(data.position()+length-8)
            }
            return !data.hasRemaining() && meta && frame
        }
        fun picture(bytes: ByteArray, fullScreen: Boolean = false): Boolean {
            val maximum = if (fullScreen) 2560 else 1280
            val bounds=BitmapFactory.Options().apply { inJustDecodeBounds=true }
            BitmapFactory.decodeByteArray(bytes,0,bytes.size,bounds)
            return bounds.outWidth in 1..maximum && bounds.outHeight in 1..maximum &&
                bounds.outMimeType in setOf("image/jpeg","image/webp")
        }
    }
}

/** A small encrypted LRU, shared by gallery tiles and Ready documents.
 * Coalesce adjacent tiles. Scrolling away doesn't restart a partially fetched pack.
 * On disconnect, evict the entire link and reject late HTTP completions. */
internal class AlbumCache(
    private val directory: File, private val scope: CoroutineScope,
    private val current: () -> RelayLink?, private val online: () -> Boolean,
    private val fetch: suspend (RelayLink,String,() -> Unit) -> ByteArray? = ::fetchAlbumPack,
) {
    private val lock = Any()
    private val reads = mutableMapOf<String,Deferred<ByteArray?>>()
    private val misses = mutableMapOf<String,Long>()
    private val slots = Semaphore(4)
    private val hot = object: LinkedHashMap<String,ByteArray>(8,0.75f,true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String,ByteArray>?) = size>5
    }
    private var generation = 0L

    suspend fun read(peer: RelayLink, reference: AlbumRef): ByteArray? = withContext(Dispatchers.IO) {
        if (current()?.slot != peer.slot) return@withContext null
        val id = peer.slot + "/" + reference.pack
        val pack = try {
            synchronized(lock) { hot[id] } ?: slots.withPermit {
                val task = synchronized(lock) {
                    val epoch = generation
                    if (current()?.slot != peer.slot || (misses[id] ?: 0L) > SystemClock.elapsedRealtime()) return@withContext null
                    reads[id] ?: scope.async(Dispatchers.IO,start=CoroutineStart.LAZY) {
                        val job = currentCoroutineContext().job
                        val check = {
                            job.ensureActive()
                            if (current()?.slot != peer.slot || !online()) throw SyncFailure(SyncIssue.Internet)
                        }
                        val cached = synchronized(lock) { hot[id] } ?: disk(id,reference.pack)
                        val data = cached ?: if (online()) fetch(peer,reference.pack,check) else null
                        if (data != null && (data.size !in 29..AlbumRef.PACK_LIMIT || AlbumRef.digestOf(data) != reference.pack))
                            throw SyncFailure(SyncIssue.Invalid)
                        synchronized(lock) {
                            if (epoch != generation || reads[id] !== job || current()?.slot != peer.slot) return@async null
                            if (data != null) {
                                hot[id]=data
                                if (cached == null) runCatching { save(id,data) }
                            } else if (online()) {
                                misses.entries.removeAll { it.value < SystemClock.elapsedRealtime() }
                                misses[id] = SystemClock.elapsedRealtime()+20_000
                            }
                        }
                        data
                    }.also { task ->
                        reads[id] = task
                        task.invokeOnCompletion { synchronized(lock) { reads.remove(id,task) } }
                    }
                }
                task.await()
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { null }
        if (pack == null || current()?.slot != peer.slot) return@withContext null
        runCatching { reference.open(pack) }.getOrNull()
    }

    private fun disk(id: String,hash: String): ByteArray? = runCatching {
        val file = File(directory,id)
        if (file.isFile && file.length() in 29..AlbumRef.PACK_LIMIT.toLong()) {
            val bytes = file.readBytes()
            if (hash == AlbumRef.digestOf(bytes)) {
                file.setLastModified(System.currentTimeMillis())
                return@runCatching bytes
            }
            file.delete()
        }
        null
    }.getOrNull()

    private fun save(id: String,data: ByteArray) {
        val target = File(directory,id)
        val folder = target.parentFile ?: return
        folder.mkdirs()
        val file = File.createTempFile("pack-",".part",folder)
        try { file.writeBytes(data); file.renameTo(target) } finally { file.delete() }
        var remaining = 64L * 1024 * 1024
        val files = folder.listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()
        files.forEachIndexed { index,old ->
            remaining -= old.length()
            if (remaining<0 || index>=300) old.delete()
        }
    }

    /** Retire only the peer's unreferenced encrypted packs. A fetch that was
     * already under way loses its entry in reads, so it can't refill the cache. */
    fun cached(slot: String): Set<String> = synchronized(lock) {
        if (current()?.slot!=slot) return@synchronized emptySet()
        val prefix = slot + "/"
        buildSet {
            File(directory,slot).list()?.filterTo(this) { MediaEntry.key.matches(it) }
            for (id in hot.keys + reads.keys) if (id.startsWith(prefix)) add(id.removePrefix(prefix))
        }
    }

    fun evict(slot: String, packs: Set<String>) = synchronized(lock) {
        if (current()?.slot!=slot) return@synchronized
        for (pack in packs) {
            if (!MediaEntry.key.matches(pack)) continue
            val id = slot + "/" + pack
            reads.remove(id)
            hot.remove(id)
            misses.remove(id)
            File(directory,id).delete()
        }
    }

    fun clear() = synchronized(lock) {
        generation++
        reads.values.toList().forEach { it.cancel() }
        reads.clear()
        hot.clear()
        misses.clear()
        directory.deleteRecursively()
    }
}

private suspend fun fetchAlbumPack(link: RelayLink,key: String,check: () -> Unit): ByteArray? {
    val store = AzureMailbox(link,check).open()
    val response = "vr/"+key
    val request = "vq/"+key
    for (pause in longArrayOf(0,550,900,1150,1600,2100,2600,3500,4100)) {
        if (pause>0) delay(pause)
        check()
        val data = store.get(response,AlbumRef.PACK_LIMIT)
        if (data != null) {
            runCatching { store.remove(response) }
            if (data.size==1 && data[0]==0.toByte()) return null
            return data
        }
        if (pause==0L) {
            store.put(request,byteArrayOf(1))
            store.put("view",byteArrayOf(1))
        }
    }
    return null
}
