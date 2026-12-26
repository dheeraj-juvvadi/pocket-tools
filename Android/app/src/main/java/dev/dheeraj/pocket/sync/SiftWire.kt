package dev.dheeraj.pocket.sync

import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/** Only the exact certificate conveyed in Sift's pairing code may receive credentials or files.
 * This trust manager belongs to this socket alone. It never changes Android's HTTPS defaults. */
private class PairedMac(pin: String) : X509TrustManager {
    private val expected = Base64.getUrlDecoder().decode(pin)
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val leaf = chain?.firstOrNull() ?: throw CertificateException("Missing certificate")
        val actual = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
        if (!MessageDigest.isEqual(expected, actual)) throw CertificateException("Different Mac")
        leaf.checkValidity()
    }
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        throw CertificateException("Not a TLS server")
    }
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

internal class SiftWire private constructor(
    private val socket: SSLSocket, val address: SiftAddress, private val check: () -> Unit
) : Closeable {
    var version: String? = null
        private set
    var supportsMedia = false
        private set
    private var relay = false
    private val input = DataInputStream(socket.inputStream.buffered(64 * 1024))
    private val output = DataOutputStream(socket.outputStream.buffered(64 * 1024))
    override fun close() { runCatching { socket.close() } }

    private fun frame(op: String) = JSONObject().put("v", 1).put("op", op)

    private fun send(obj: JSONObject) {
        check()
        val data = obj.toString().toByteArray(Charsets.UTF_8)
        require(data.size in 2..65_536)
        output.writeInt(data.size)
        output.write(data)
    }

    private fun reply(): JSONObject {
        output.flush()
        val size = input.readInt()
        if (size !in 2..65_536) throw SyncFailure(SyncIssue.Invalid)
        val bytes = ByteArray(size)
        input.readFully(bytes)
        return JSONObject(String(bytes, Charsets.UTF_8)).also {
            when (it.getString("status")) {
                "ok", "unavailable", "invalid" -> Unit
                "storage" -> throw SyncFailure(SyncIssue.Storage)
                "denied" -> throw SyncFailure(SyncIssue.Denied)
                else -> throw SyncFailure(SyncIssue.Version)
            }
        }
    }

    private fun request(obj: JSONObject): JSONObject {
        send(obj)
        return reply().also { if (it.getString("status") != "ok") throw SyncFailure(SyncIssue.Invalid) }
    }

    fun authenticate(link: SiftLink, secret: String? = null, phone: String = "Android"): SiftLink {
        val msg = frame(if (secret != null) "pair" else "auth").put("access", link.access)
        if (secret != null) msg.put("secret", secret).put("device", phone.take(48)).put("mail", link.relay?.mail())
        relay = link.relay != null
        val hello = request(msg)
        supportsMedia=hello.optBoolean("media",false)
        version = hello.optString("version").takeIf { it.length == 36 }
        val name = hello.getString("device").filter { it.isLetterOrDigit() || it in " ._-()’'" }.trim()
        return link.updated(address, name.ifEmpty { "Mac" })
    }

    /** Terminal command on a separate, cancellable foreground socket. */
    fun changedSince(previous: String): Boolean {
        socket.soTimeout = 55_000
        return request(frame("watch").put("version",previous)).getString("version") != previous
    }

    fun missing(hashes: Collection<String>): Set<String> {
        require(hashes.size in 1..256)
        val need = request(frame("offer").put("hashes", JSONArray(hashes))).getJSONArray("need")
        return (0 until need.length()).map { need.getString(it) }.toSet().also { require(hashes.containsAll(it)) }
    }

    /** Null means a file changed or has an unsupported encoding. It must not receive a receipt. */
    fun put(shot: Shot, source: InputStream): Boolean? {
        send(frame("put").put("photo", shot.json()))
        var remaining = shot.bytes
        val buffer = ByteArray(64 * 1024)
        while (remaining > 0) {
            check()
            val count = source.read(buffer, 0, minOf(buffer.size, remaining))
            if (count <= 0) throw EOFException()
            output.write(buffer, 0, count)
            remaining -= count
        }
        val result = reply()
        return if (result.getString("status") == "ok") result.getBoolean("added") else null
    }

    fun list(after: Long): Pair<List<Shot>, Long> {
        val msg = request(frame("list").put("after", after))
        val entries = msg.getJSONArray("photos")
        val next = msg.getLong("next")
        require(entries.length() <= 192 && (next == 0L || next > after))
        val shots = (0 until entries.length()).map { Shot.from(entries.getJSONObject(it)) }
        require(shots.all { it.id > after && (next == 0L || it.id <= next) })
        return shots to next
    }

    /** Download outside shared storage. Only the verified copy can be published to MediaStore. */
    fun get(shot: Shot, temporary: File): Boolean {
        send(frame("get").put("id", shot.id).put("hash", shot.hash))
        val response = reply()
        if (response.getString("status") == "unavailable") return false
        if (response.getString("status") != "ok" || Shot.from(response.getJSONObject("photo")) != shot) {
            throw SyncFailure(SyncIssue.Invalid)
        }
        val digest = MessageDigest.getInstance("SHA-256")
        temporary.outputStream().use { file ->
            var remaining = shot.bytes
            val buffer = ByteArray(64 * 1024)
            while (remaining > 0) {
                check()
                val count = input.read(buffer, 0, minOf(buffer.size, remaining))
                if (count <= 0) throw EOFException()
                digest.update(buffer, 0, count)
                file.write(buffer, 0, count)
                remaining -= count
            }
        }
        if (!MessageDigest.isEqual(Base64.getDecoder().decode(shot.hash), digest.digest())) throw SyncFailure(SyncIssue.Invalid)
        return true
    }

    fun confirm(hashes: List<String>) {
        if (relay && hashes.isNotEmpty()) request(frame("confirm").put("hashes", JSONArray(hashes)))
    }

    fun beginMedia() = supportsMedia && request(frame("begin-media")).optBoolean("added")
    fun pushPage(data: ByteArray) {
        require(data.size in 1..MediaCatalog.PAGE_LIMIT)
        send(frame("phone-catalog").put("size",data.size))
        output.write(data)
        require(reply().getString("status") == "ok")
    }
    fun nextPage(): ByteArray? {
        val size = request(frame("mac-catalog")).getInt("size")
        if (size == 0) return null
        require(size in 1..MediaCatalog.PAGE_LIMIT)
        return ByteArray(size).also { input.readFully(it) }
    }
    fun pageAccepted() { request(frame("mac-accepted")) }
    fun original(query: MediaRange): ByteArray {
        val size = request(frame("mac-original").put("range",JSONObject(String(query.json())))).getInt("size")
        require(size in 8..MediaRange.LIMIT)
        return ByteArray(size).also { input.readFully(it) }
    }
    fun requests(): List<MediaRange> {
        val rows = request(frame("phone-wanted")).getJSONArray("ranges")
        require(rows.length() <= 20)
        return List(rows.length()) { i ->
            val row = rows.getJSONObject(i)
            MediaRange(row.getString("id"),row.getLong("offset"))
        }
    }
    fun share(query: MediaRange,data: ByteArray) {
        require(data.size in 8..MediaRange.LIMIT)
        send(frame("phone-original").put("range",JSONObject(String(query.json()))).put("size",data.size))
        output.write(data)
        require(reply().getString("status")=="ok")
    }

    fun finish(received: Int) { request(frame("end").put("received", received)) }
    fun forget() { request(frame("forget")) }

    companion object {
        fun open(link: SiftLink, addresses: List<SiftAddress> = link.addresses, bind: (Socket) -> Unit = {},
                 check: () -> Unit = {}): SiftWire {
            val context = SSLContext.getInstance("TLS")
            context.init(null, arrayOf(PairedMac(link.pin)), null)
            var wrongMac = false
            for (target in addresses.distinct()) {
                check()
                val tcp = Socket()
                try {
                    bind(tcp)
                    tcp.tcpNoDelay = true
                    tcp.soTimeout = if (link.relay == null) 5000 else 1600
                    tcp.connect(InetSocketAddress(target.host, target.port), if (link.relay == null) 2300 else 650)
                    val tls = context.socketFactory.createSocket(tcp, target.host, target.port, true) as SSLSocket
                    tls.enabledProtocols = tls.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
                    tls.startHandshake()
                    tls.soTimeout = 25_000
                    check()
                    return SiftWire(tls, target, check)
                } catch (e: Throwable) {
                    runCatching { tcp.close() }
                    if (e is SSLHandshakeException) wrongMac = true
                    if (e !is IOException) throw e
                }
            }
            throw SyncFailure(if (wrongMac) SyncIssue.Identity else SyncIssue.Offline)
        }
    }
}
