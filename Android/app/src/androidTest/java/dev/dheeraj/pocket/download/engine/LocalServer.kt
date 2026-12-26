package dev.dheeraj.pocket.download.engine

import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import kotlin.concurrent.thread

/**
 * A web server inside the test process, reachable only from this device. Android blocks plain http by default,
 * so it speaks https with a certificate that is made for each run and trusted by nothing but [tls].
 */
internal class LocalServer(secure: Boolean = true) : Closeable {
    /** [halfway] runs after half of the body was sent. Returning false hangs up. */
    private class Page(val type: String, val body: ByteArray, val halfway: () -> Boolean)

    val tls: SSLContext = localTls()
    private val pages = ConcurrentHashMap<String, Page>()
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val socket = if (secure) tls.serverSocketFactory.createServerSocket(0, 50, loopback) else ServerSocket(0, 50, loopback)

    /** The path and the first byte asked for, for every request so far. */
    val requests = CopyOnWriteArrayList<Pair<String, Int?>>()
    val url = "${if (secure) "https" else "http"}://127.0.0.1:${socket.localPort}"

    init {
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (_: IOException) {
                    break
                }
                thread(isDaemon = true) {
                    try {
                        client.use(::serve)
                    } catch (_: IOException) {
                        // The app hung up, which several tests are about.
                    }
                }
            }
        }
    }

    fun page(path: String, type: String, body: ByteArray, halfway: () -> Boolean = { true }) = apply { pages[path] = Page(type, body, halfway) }

    fun page(path: String, type: String, body: String) = page(path, type, body.toByteArray())

    private fun serve(client: Socket) {
        val input = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        val path = input.readLine()?.split(' ')?.getOrNull(1) ?: return
        var from: Int? = null
        while (true) {
            val line = input.readLine() ?: return
            if (line.isEmpty()) break
            if (line.startsWith("Range:", ignoreCase = true)) from = line.substringAfter('=').substringBefore('-').toInt()
        }
        requests += path to from
        val page = pages[path]
        val body = page?.body ?: ByteArray(0)
        val start = from ?: 0
        val status = when {
            page == null -> "404 Not Found"
            from == null -> "200 OK"
            else -> "206 Partial Content\r\nContent-Range: bytes $start-${body.size - 1}/${body.size}"
        }
        val head = "HTTP/1.1 $status\r\nContent-Type: ${page?.type ?: "text/plain"}\r\nContent-Length: ${body.size - start}\r\nETag: \"1\"\r\nConnection: close\r\n\r\n"
        val out = client.getOutputStream()
        val middle = start + (body.size - start) / 2
        out.write(head.toByteArray())
        out.write(body, start, middle - start)
        out.flush()
        if (page?.halfway?.invoke() == false) return
        out.write(body, middle, body.size - middle)
        out.flush()
    }

    override fun close() = socket.close()
}

private fun localTls(): SSLContext {
    val keys = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
    val certificate = selfSigned(keys)
    val seal = "test".toCharArray()
    val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null, null)
        setKeyEntry("server", keys.private, seal, arrayOf(certificate))
        setCertificateEntry("trusted", certificate)
    }
    val server = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, seal) }
    val client = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
    return SSLContext.getInstance("TLS").apply { init(server.keyManagers, client.trustManagers, null) }
}

/** A two-day certificate for 127.0.0.1. Android can't make one without the hardware keystore, so this writes the bytes (RFC 5280). */
private fun selfSigned(keys: KeyPair): Certificate {
    fun der(tag: Int, vararg parts: ByteArray): ByteArray {
        val body = parts.fold(ByteArray(0), ByteArray::plus)
        val size = when {
            body.size < 128 -> byteArrayOf(body.size.toByte())
            body.size < 256 -> byteArrayOf(0x81.toByte(), body.size.toByte())
            else -> byteArrayOf(0x82.toByte(), (body.size shr 8).toByte(), body.size.toByte())
        }
        return byteArrayOf(tag.toByte()) + size + body
    }
    fun list(vararg parts: ByteArray) = der(0x30, *parts)
    fun id(vararg bytes: Int) = der(0x06, ByteArray(bytes.size) { bytes[it].toByte() })
    fun day(offset: Int): ByteArray {
        val format = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }
        return der(0x17, format.format(Date(System.currentTimeMillis() + offset * 86_400_000L)).toByteArray())
    }
    val sha256WithEcdsa = list(id(0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x04, 0x03, 0x02))
    val name = list(der(0x31, list(id(0x55, 0x04, 0x03), der(0x0C, "127.0.0.1".toByteArray()))))
    val address = list(id(0x55, 0x1D, 0x11), der(0x04, list(der(0x87, byteArrayOf(127, 0, 0, 1)))))
    val content = list(
        der(0xA0, der(0x02, byteArrayOf(2))), der(0x02, byteArrayOf(1)), sha256WithEcdsa,
        name, list(day(-1), day(1)), name, keys.public.encoded, der(0xA3, list(address)),
    )
    val signature = Signature.getInstance("SHA256withECDSA").run {
        initSign(keys.private)
        update(content)
        sign()
    }
    val signed = list(content, sha256WithEcdsa, der(0x03, byteArrayOf(0) + signature))
    return CertificateFactory.getInstance("X.509").generateCertificate(signed.inputStream())
}
