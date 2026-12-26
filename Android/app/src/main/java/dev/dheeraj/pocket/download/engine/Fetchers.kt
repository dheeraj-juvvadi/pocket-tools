package dev.dheeraj.pocket.download.engine

import dev.dheeraj.pocket.storage.SpaceBudget
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

private val TRANSIENT = setOf(EngineError.CONNECTION, EngineError.TIMEOUT, EngineError.SITE_ERROR, EngineError.RATE_LIMITED)
private const val MAX_FAILURES = 5
private const val BUFFER = 64 * 1024

/** Repeats [block] after a dropped connection. The budget starts over whenever [received] has grown. */
private suspend fun <T> persist(received: () -> Long, pause: suspend (Long) -> Unit, block: suspend () -> T): T {
    var failures = 0
    var before = received()
    while (true) {
        try {
            return block()
        } catch (e: EngineException) {
            if (e.error !in TRANSIENT) throw e
            val now = received()
            failures = if (now > before) 1 else failures + 1
            before = now
            if (failures >= MAX_FAILURES) throw e
            pause(1000L shl (failures - 1))
        }
    }
}

/** Separates a full or failing disk from a failing network, which look the same in a copy loop. */
internal inline fun <T> onDisk(folder: File?, block: () -> T): T = try {
    block()
} catch (e: IOException) {
    val full = (folder?.usableSpace ?: Long.MAX_VALUE) < 4L * 1024 * 1024 || e.message.orEmpty().contains("ENOSPC")
    throw EngineException(if (full) EngineError.NO_SPACE else EngineError.STORAGE, "Write failed", e)
}

/** Links that expired often answer with a web page instead of an error status. */
private fun Http.Reply.requireMedia() {
    if (mime == "text/html") throw EngineException(EngineError.REFUSED, "Got a page instead of media")
}

/** Downloads one file and continues a partial one when the server confirms it hasn't changed. */
internal class FileFetcher(private val http: Http, private val pause: suspend (Long) -> Unit = { delay(it) }) {
    private class Notes(val validator: String?, val total: Long?)

    suspend fun fetch(url: String, referer: String?, target: File, onBytes: (done: Long, total: Long?) -> Unit) =
        persist({ target.length() }, pause) { attempt(url, referer, target, onBytes) }

    private suspend fun attempt(url: String, referer: String?, target: File, onBytes: (Long, Long?) -> Unit) {
        val file = File(target.path + ".meta")
        val notes = read(file)
        val known = notes?.validator != null || notes?.total != null
        val have = if (known) target.length() else 0
        if (have > 0 && have == notes?.total) return onBytes(have, have)
        val headers = if (have == 0L) emptyMap() else buildMap {
            put("Range", "bytes=$have-")
            notes?.validator?.let { put("If-Range", it) }
        }
        http.get(url, referer, headers, accept = { it in 200..299 || it == 416 }) { reply ->
            if (reply.status != 416) reply.requireMedia()
            val range = reply.header("Content-Range")?.let { contentRange.find(it) }
            val resumed = reply.status == 206 && range != null
            val total = if (resumed) range.groupValues[2].toLongOrNull() else reply.length
            val matches = range?.groupValues?.get(1)?.toLongOrNull() == have && (notes?.total == null || notes.total == total)
            if (reply.status == 416 || resumed && !matches) {
                target.delete()
                file.delete()
                throw EngineException(EngineError.CONNECTION, "The file changed on the server")
            }
            val work = currentCoroutineContext()[SpaceBudget.Work]
            var done = if (resumed) have else 0
            val previous = target.length()
            onDisk(target.parentFile) { file.writeText("${total ?: ""}\n${validator(reply).orEmpty()}") }
            onDisk(target.parentFile) { RandomAccessFile(target, "rw") }.use { out ->
                onDisk(target.parentFile) {
                    out.setLength(done)
                    out.seek(done)
                }
                work?.released(previous - done)
                onBytes(done, total)
                val buffer = ByteArray(BUFFER)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = reply.body.read(buffer)
                    if (count < 0) break
                    work?.beforeWrite(count.toLong())
                    onDisk(target.parentFile) { out.write(buffer, 0, count) }
                    done += count
                    onBytes(done, total)
                }
            }
            if (total != null && done != total) throw EngineException(EngineError.CONNECTION, "Ended early")
            if (total == null) onDisk(target.parentFile) { file.writeText("$done\n") }
        }
    }

    /** If-Range only accepts strong validators, so a weak ETag falls back to the date. */
    private fun validator(reply: Http.Reply): String? =
        reply.header("ETag")?.takeIf { !it.startsWith("W/") } ?: reply.header("Last-Modified")

    private fun read(file: File): Notes? {
        val lines = if (file.exists()) onDisk(null) { file.readLines() } else return null
        return Notes(lines.getOrNull(1)?.takeIf { it.isNotEmpty() }, lines.getOrNull(0)?.toLongOrNull())
    }

    private companion object {
        val contentRange = Regex("""bytes (\d+)-\d+/(\d+|\*)""")
    }
}

/** Downloads the segments of a stream a few at a time and appends them in order. */
internal class PieceFetcher(
    private val http: Http,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val parallel: Int = 3,
) {
    suspend fun fetch(pieces: List<Piece>, referer: String?, target: File, onBytes: (done: Long, total: Long?) -> Unit) = coroutineScope {
        val work = currentCoroutineContext()[SpaceBudget.Work]
        val ledger = File(target.path + ".meta")
        var next = resume(ledger, target, pieces.size)
        val seconds = pieces.sumOf { it.seconds }
        var played = pieces.take(next).sumOf { it.seconds }
        val appended = AtomicLong(target.length())
        val flying = AtomicLong()
        val estimate = AtomicLong()
        fun report() {
            val done = appended.get() + flying.get()
            // Only a finished stream may report as many bytes as its total.
            onBytes(done, estimate.get().takeIf { it > 0 }?.coerceAtLeast(done + 1))
        }

        val window = ArrayDeque<Deferred<File>>()
        var ahead = next
        onDisk(target.parentFile) { FileOutputStream(target, true) }.use { out ->
            while (next < pieces.size) {
                while (window.size < parallel && ahead < pieces.size) {
                    val piece = pieces[ahead]
                    val part = File(target.path + ".${ahead++}")
                    window += async { part.also { download(piece, referer, it, flying, ::report) } }
                }
                val part = window.removeFirst().await()
                val size = part.length()
                onDisk(target.parentFile) {
                    part.inputStream().use { input ->
                        val tag = idTagLength(input.readNBytesCompat(10))
                        input.channel.position(tag)
                        work?.beforeWrite(size - tag)
                        input.copyTo(out, BUFFER)
                    }
                    out.flush()
                    if (part.delete()) work?.released(size)
                    ledger.writeText("${pieces.size} ${next + 1} ${target.length()}")
                }
                flying.addAndGet(-size)
                appended.set(target.length())
                played += pieces[next].seconds
                next++
                estimate.set(if (played > 0) (appended.get() / played * seconds).toLong() else 0)
                report()
            }
        }
        onBytes(target.length(), target.length())
    }

    private suspend fun download(piece: Piece, referer: String?, into: File, flying: AtomicLong, report: () -> Unit) {
        val work = currentCoroutineContext()[SpaceBudget.Work]
        val length = piece.length
        val offset = piece.offset ?: 0
        val headers = if (length != null) mapOf("Range" to "bytes=$offset-${offset + length - 1}") else emptyMap()
        persist({ 0 }, pause) {
            var got = 0L
            var complete = false
            try {
                http.get(piece.url, referer, headers) { reply ->
                    reply.requireMedia()
                    // A server that ignores ranges sends the whole file, so skip to the part that was asked for.
                    var skip = if (length != null && reply.status != 206) offset else 0
                    val expected = length ?: reply.length
                    val previous = into.length()
                    onDisk(into.parentFile) { into.outputStream() }.use { out ->
                        work?.released(previous)
                        val buffer = ByteArray(BUFFER)
                        while (expected == null || got < expected) {
                            currentCoroutineContext().ensureActive()
                            val want = if (skip > 0) minOf(skip, BUFFER.toLong()) else minOf((expected ?: Long.MAX_VALUE) - got, BUFFER.toLong())
                            val count = reply.body.read(buffer, 0, want.toInt())
                            if (count < 0) break
                            if (skip > 0) {
                                skip -= count
                                continue
                            }
                            work?.beforeWrite(count.toLong())
                            onDisk(into.parentFile) { out.write(buffer, 0, count) }
                            got += count
                            flying.addAndGet(count.toLong())
                            report()
                        }
                    }
                    if (expected != null && got != expected) throw EngineException(EngineError.CONNECTION, "Segment ended early")
                }
                complete = true
            } finally {
                if (!complete) flying.addAndGet(-got)
            }
        }
    }

    /** Returns the first segment still missing, after cutting off anything appended but not recorded. */
    private fun resume(ledger: File, target: File, count: Int): Int = onDisk(target.parentFile) {
        val notes = if (ledger.exists()) ledger.readText().split(' ').mapNotNull { it.toLongOrNull() } else emptyList()
        if (notes.size == 3 && notes[0] == count.toLong() && target.length() >= notes[2]) {
            RandomAccessFile(target, "rw").use { it.setLength(notes[2]) }
            notes[1].toInt()
        } else {
            target.delete()
            ledger.delete()
            0
        }
    }

    /** Raw audio segments each start with an ID3 timestamp, which would break the joined file. */
    private fun idTagLength(head: ByteArray): Long {
        if (head.size < 10 || head[0] != 'I'.code.toByte() || head[1] != 'D'.code.toByte() || head[2] != '3'.code.toByte()) return 0
        return 10L + (6..9).fold(0) { size, at -> size shl 7 or (head[at].toInt() and 0x7F) }
    }

    /** InputStream.readNBytes only exists from API 33. */
    private fun java.io.InputStream.readNBytesCompat(count: Int): ByteArray {
        val bytes = ByteArray(count)
        var size = 0
        while (size < count) size += read(bytes, size, count - size).also { if (it < 0) return bytes.copyOf(size) }
        return bytes
    }
}
