package dev.dheeraj.pocket.download.engine

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.fail

/** A small HTTP server on the loopback interface. Tests never leave this machine. */
internal class FixtureServer : Closeable {
    class Request(val path: String, val headers: Map<String, String>) {
        val range = headers["range"]?.let { Regex("bytes=(\\d+)-(\\d*)").find(it) }
            ?.let { it.groupValues[1].toInt() to it.groupValues[2].toIntOrNull() }
    }

    class Reply(
        val status: Int = 200,
        val headers: Map<String, String> = emptyMap(),
        val body: ByteArray = ByteArray(0),
        /** Closes the connection after this many body bytes. */
        val cutAfter: Int? = null,
        /** Leaves out Content-Length, so the body ends with the connection. */
        val hideLength: Boolean = false,
        /** Runs after the first half of the body was sent. */
        val halfway: () -> Unit = {},
    )

    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val routes = ConcurrentHashMap<String, (Request) -> Reply>()
    val requests = CopyOnWriteArrayList<Request>()
    val url = "http://127.0.0.1:${socket.localPort}"

    init {
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (_: IOException) {
                    break
                }
                thread(isDaemon = true) { client.use(::serve) }
            }
        }
    }

    fun on(path: String, reply: (Request) -> Reply) = apply { routes[path] = reply }

    fun text(path: String, type: String, body: String) = on(path) { Reply(headers = mapOf("Content-Type" to type), body = body.toByteArray()) }

    /** Serves a file the way a normal web server does, with ranges and an ETag. */
    fun file(path: String, type: String, body: ByteArray, etag: String? = "\"1\"", dropFirst: Int = 0) = apply {
        var drops = dropFirst
        on(path) { request ->
            val unchanged = request.headers["if-range"].let { it == null || it == etag }
            val from = request.range?.first?.takeIf { unchanged } ?: 0
            val to = request.range?.second?.takeIf { unchanged }?.coerceAtMost(body.size - 1) ?: (body.size - 1)
            val ranged = request.range != null && unchanged
            if (ranged && from >= body.size) return@on Reply(416, mapOf("Content-Range" to "bytes */${body.size}", "Content-Type" to "text/html"))
            val part = body.copyOfRange(from, to + 1)
            val headers = buildMap {
                put("Content-Type", type)
                put("Accept-Ranges", "bytes")
                etag?.let { put("ETag", it) }
                if (ranged) put("Content-Range", "bytes $from-$to/${body.size}")
            }
            Reply(if (ranged) 206 else 200, headers, part, cutAfter = if (drops-- > 0) part.size / 2 else null)
        }
    }

    fun hits(path: String) = requests.count { it.path == path }

    private fun serve(client: Socket) {
        val input = client.getInputStream().buffered()
        val out = client.getOutputStream()
        while (true) {
            val request = read(input) ?: return
            requests += request
            val reply = routes[request.path]?.invoke(request) ?: routes[request.path.substringBefore('?')]?.invoke(request) ?: Reply(404)
            val head = StringBuilder("HTTP/1.1 ${reply.status} Status\r\n")
            reply.headers.forEach { (name, value) -> head.append("$name: $value\r\n") }
            head.append(if (reply.hideLength) "Connection: close\r\n" else "Content-Length: ${reply.body.size}\r\n").append("\r\n")
            try {
                out.write(head.toString().toByteArray())
                val end = reply.cutAfter ?: reply.body.size
                out.write(reply.body, 0, end / 2)
                out.flush()
                reply.halfway()
                out.write(reply.body, end / 2, end - end / 2)
                out.flush()
            } catch (_: IOException) {
                return
            }
            if (reply.cutAfter != null || reply.hideLength) return
        }
    }

    private fun read(input: InputStream): Request? {
        fun line(): String? {
            val bytes = ByteArrayOutputStream()
            while (true) {
                val next = try {
                    input.read()
                } catch (_: IOException) {
                    -1
                }
                // A TLS handshake starts with this byte. Hang up, as a server without https does.
                if (next < 0 || next == 0x16) return null
                if (next == '\n'.code) return bytes.toString("ISO-8859-1").trimEnd('\r')
                bytes.write(next)
            }
        }
        val path = line()?.split(' ')?.getOrNull(1) ?: return null
        val headers = mutableMapOf<String, String>()
        while (true) {
            val header = line() ?: return null
            if (header.isEmpty()) return Request(path, headers)
            headers[header.substringBefore(':').lowercase()] = header.substringAfter(':').trim()
        }
    }

    override fun close() = socket.close()
}

/** Synthetic bytes that carry real container signatures. */
internal object Media {
    fun noise(size: Int, seed: Int = 1): ByteArray = Random(seed).nextBytes(size)

    fun transportStream(packets: Int, seed: Int = 1): ByteArray =
        noise(packets * 188, seed).also { bytes -> for (packet in 0 until packets) bytes[packet * 188] = 0x47 }

    fun webm(size: Int = 2_000): ByteArray =
        byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + "....webm".toByteArray() + noise(size)

    /** An MP4 with a real header and filler media. [headerLast] puts the header after the media, as cameras do. */
    fun mp4(
        width: Int = 1920, height: Int = 1080, seconds: Int = 90, video: String? = "avc1", audio: String? = "mp4a",
        size: Int = 4_000, headerLast: Boolean = false,
    ): ByteArray {
        val tracks = listOfNotNull(video?.let { track(it, width, height) }, audio?.let { track(it, 0, 0) })
        val header = box("moov", box("mvhd", ints(0, 0, 0, 1000, seconds * 1000)), *tracks.toTypedArray())
        val media = box("mdat", noise(size))
        val brand = box("ftyp", "isom".toByteArray(), ints(0))
        return if (headerLast) brand + media + header else brand + header + media
    }

    fun fragmented(size: Int = 1_000): ByteArray =
        box("ftyp", "iso5".toByteArray(), ints(0)) + box("moov", track("avc1", 640, 360)) + box("moof", noise(64)) + box("mdat", noise(size))

    private fun track(codec: String, width: Int, height: Int) = box(
        "trak",
        box("tkhd", ByteArray(76), ints(width shl 16, height shl 16)),
        box("mdia", box("minf", box("stbl", box("stsd", ints(0, 1, 86), codec.toByteArray(), ByteArray(78))))),
    )

    private fun box(type: String, vararg parts: ByteArray): ByteArray {
        val body = parts.fold(ByteArray(0)) { all, part -> all + part }
        return ints(body.size + 8) + type.toByteArray() + body
    }

    private fun ints(vararg values: Int): ByteArray =
        ByteArrayOutputStream().also { out -> DataOutputStream(out).use { data -> values.forEach(data::writeInt) } }.toByteArray()
}

internal class FakeNetwork(online: Boolean = true) : Network {
    val online = MutableStateFlow(online)
    override val isOnline get() = online.value
    override suspend fun awaitOnline() {
        online.first { it }
    }
}

/** Joins files by appending them, so a test can see what went in. */
internal class FakeMuxer(private val fails: Boolean = false) : Muxer {
    val calls = CopyOnWriteArrayList<Pair<ByteArray?, ByteArray?>>()

    override suspend fun combine(video: File?, audio: File?, folder: File, onProgress: (Float) -> Unit): File {
        calls += video?.readBytes() to audio?.readBytes()
        if (fails) throw EngineException(EngineError.COMBINE_FAILED)
        return File(folder, if (video == null) "finished.m4a" else "finished.mp4")
            .apply { writeBytes((video?.readBytes() ?: ByteArray(0)) + (audio?.readBytes() ?: ByteArray(0))) }
    }
}

internal class FakeShelf(private val folder: File) : Shelf {
    val saved = CopyOnWriteArrayList<String>()
    val discarded = CopyOnWriteArrayList<String>()
    var beforeSave: suspend () -> Unit = {}

    override suspend fun save(file: File, name: String, extension: String): Shelf.Saved {
        beforeSave()
        val target = File(folder.apply { mkdirs() }, "$name.$extension")
        file.copyTo(target, overwrite = true)
        saved += target.name
        return Shelf.Saved("content://test/${target.name}", target.name, target.length())
    }

    override suspend fun discard(saved: Shelf.Saved) {
        discarded += saved.name
        File(folder, saved.name).delete()
    }

    fun bytes(name: String): ByteArray = File(folder, name).readBytes()
}

/** Answers from [reply] and remembers every command line. */
internal class FakeYtDlp(private val reply: (arguments: List<String>, onLine: (String) -> Unit) -> YtDlp.Result) : YtDlp {
    val commands = CopyOnWriteArrayList<List<String>>()

    override suspend fun run(arguments: List<String>, onLine: (String) -> Unit): YtDlp.Result {
        commands += arguments
        return reply(arguments, onLine)
    }

    companion object {
        fun json(text: String) = FakeYtDlp { _, _ -> YtDlp.Result(true, text, "") }
        fun error(text: String) = FakeYtDlp { _, _ -> YtDlp.Result(false, "", text) }
    }
}

internal suspend fun assertFails(expected: EngineError, block: suspend () -> Any?) {
    try {
        block()
    } catch (e: EngineException) {
        assertEquals(expected, e.error)
        return
    }
    fail("Expected $expected")
}
