package dev.dheeraj.pocket.download.engine

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.nio.charset.Charset
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream
import javax.net.ssl.SSLException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Plain HTTP(S) reads. Sends no cookies, credentials or device details, and never logs a link. */
internal class Http(
    private val isOnline: () -> Boolean = { true },
    private val allowsCleartext: (host: String) -> Boolean = { true },
    private val connectTimeout: Int = 15_000,
    private val readTimeout: Int = 25_000,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    class Reply(private val connection: HttpURLConnection, val url: String, val status: Int) {
        val body = BufferedInputStream(if (status < 400) connection.inputStream else EMPTY, 64 * 1024)
        val mime: String? = connection.contentType?.substringBefore(';')?.trim()?.lowercase()
        val length: Long? = header("Content-Length")?.toLongOrNull()?.takeIf { it >= 0 }

        fun header(name: String): String? = connection.getHeaderField(name)

        /** Reads up to [count] bytes without consuming them. */
        fun peek(count: Int): ByteArray {
            body.mark(count)
            val bytes = ByteArray(count)
            var size = 0
            while (size < count) {
                val read = body.read(bytes, size, count - size)
                if (read < 0) break
                size += read
            }
            body.reset()
            return bytes.copyOf(size)
        }

        /** Reads a page or manifest, honouring gzip and the declared charset. */
        fun text(limit: Int = TEXT_LIMIT): String {
            val gzip = header("Content-Encoding").equals("gzip", ignoreCase = true)
            val bytes = (if (gzip) GZIPInputStream(body) else body).readUpTo(limit)
            return String(bytes, charset(bytes))
        }

        private fun charset(bytes: ByteArray): Charset {
            val declared = connection.contentType?.let { charsetPattern.find(it) }
                ?: charsetPattern.find(String(bytes, 0, minOf(bytes.size, 2048), Charsets.ISO_8859_1))
            return try {
                Charset.forName(declared?.groupValues?.get(1) ?: "UTF-8")
            } catch (_: IllegalArgumentException) {
                Charsets.UTF_8
            }
        }

        private fun InputStream.readUpTo(limit: Int): ByteArray {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (out.size() < limit) {
                val read = read(buffer, 0, minOf(buffer.size, limit - out.size()))
                if (read < 0) break
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }
    }

    /** Opens [url] and passes the reply to [read]. Cancelling the coroutine closes the connection. */
    suspend fun <T> get(
        url: String,
        referer: String? = null,
        headers: Map<String, String> = emptyMap(),
        accept: (status: Int) -> Boolean = { it in 200..299 },
        read: suspend (Reply) -> T,
    ): T = withContext(io) {
        val open = AtomicReference<HttpURLConnection?>()
        // HttpURLConnection blocks its thread, so only closing the socket can interrupt it.
        val closer = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                open.getAndSet(null)?.disconnect()
            }
        }
        try {
            val reply = follow(url, referer, headers, open)
            if (!accept(reply.status)) throw EngineException(errorFor(reply.status), "HTTP ${reply.status}")
            val result = read(reply)
            // Closing instead of disconnecting lets the next segment reuse the connection.
            open.getAndSet(null)?.let { reply.body.close() }
            result
        } catch (e: IOException) {
            ensureActive()
            throw translate(e)
        } finally {
            closer.cancel()
        }
    }

    suspend fun text(url: String, referer: String? = null): String =
        get(url, referer, mapOf("Accept-Encoding" to "gzip")) { it.text() }

    private fun follow(
        start: String,
        referer: String?,
        headers: Map<String, String>,
        open: AtomicReference<HttpURLConnection?>,
    ): Reply {
        var url = secured(start)
        repeat(MAX_REDIRECTS) {
            val connection = URL(url.substringBefore('#')).openConnection() as HttpURLConnection
            open.set(connection)
            connection.instanceFollowRedirects = false
            connection.connectTimeout = connectTimeout
            connection.readTimeout = readTimeout
            connection.useCaches = false
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.setRequestProperty("Accept", "*/*")
            connection.setRequestProperty("Accept-Encoding", "identity")
            referer?.let { connection.setRequestProperty("Referer", it) }
            headers.forEach(connection::setRequestProperty)

            val status = connection.responseCode
            if (status !in REDIRECTS) return Reply(connection, url, status)
            val next = connection.getHeaderField("Location")?.let { Links.resolve(url, it) }
                ?: throw EngineException(EngineError.SITE_ERROR, "Bad redirect")
            connection.disconnect()
            url = secured(next)
        }
        throw EngineException(EngineError.SITE_ERROR, "Too many redirects")
    }

    /** Android blocks plain http unless the app opts in, and most sites answer on https anyway. */
    private fun secured(url: String): String =
        if (url.startsWith("http://") && !allowsCleartext(Links.host(url))) "https://" + url.removePrefix("http://") else url

    fun translate(e: IOException): EngineException {
        val error = when {
            !isOnline() -> EngineError.OFFLINE
            e is UnknownHostException -> EngineError.SITE_NOT_FOUND
            e is SocketTimeoutException -> EngineError.TIMEOUT
            e is SSLException -> EngineError.INSECURE
            else -> EngineError.CONNECTION
        }
        return EngineException(error, e.javaClass.simpleName, e)
    }

    companion object {
        /** A generic mobile browser string. The platform default would send the phone's model and build. */
        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Mobile Safari/537.36"
        private const val MAX_REDIRECTS = 10
        private const val TEXT_LIMIT = 8 * 1024 * 1024
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)
        private val EMPTY = ByteArray(0).inputStream()
        private val charsetPattern = Regex("""charset\s*=\s*["']?([\w-]+)""", RegexOption.IGNORE_CASE)

        fun errorFor(status: Int): EngineError = when (status) {
            401, 407 -> EngineError.SIGN_IN_REQUIRED
            404, 410 -> EngineError.NOT_FOUND
            408 -> EngineError.TIMEOUT
            429 -> EngineError.RATE_LIMITED
            451 -> EngineError.REGION_BLOCKED
            in 400..499 -> EngineError.REFUSED
            else -> EngineError.SITE_ERROR
        }
    }
}
