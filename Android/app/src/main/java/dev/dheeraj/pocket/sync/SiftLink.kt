package dev.dheeraj.pocket.sync

import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64
import org.json.JSONObject

internal const val MAX_SHOT = 32 * 1024 * 1024
internal const val BONJOUR_TYPE = "_pocketsift._tcp."
private val TOKEN = Regex("[a-zA-Z0-9_-]{43}")

internal enum class SyncIssue(val text: String) {
    Code("Use the code in Sift’s Pocket sync window."),
    Denied("This link expired or was disconnected. Make a new code in Sift."),
    Internet("No connection to the encrypted relay. Your files will retry when you’re online."),
    Full("The encrypted queue is full. Open Sift to receive files, then try again."),
    Pairing("Still waiting for Sift. Keep its pairing window open and try Recover connection."),
    Offline("Can’t reach Sift. Open it on your Mac and check that both devices are on the same Wi-Fi or private network."),
    Identity("This Mac’s identity has changed. No files were sent. Reconnect from Sift."),
    Storage("Sift couldn’t save a file. Check the Pictures folder and free space on your Mac."),
    Folder("Can’t read the selected folder. Choose your Screenshots folder again."),
    Write("Couldn’t save a file. Check available space and folder access."),
    Invalid("The transfer couldn’t be verified. Your originals are safe. Try again."),
    Version("Update Sift and Pocket to sync these files.")
}
internal class SyncFailure(val issue: SyncIssue) : IOException(issue.text)

internal fun localAddress(value: String): Boolean {
    val fields = value.split('.')
    if (fields.size != 4 || fields.any { it.length !in 1..3 || it.toIntOrNull() !in 0..255 || it.toInt().toString() != it }) return false
    val a = fields[0].toInt()
    val b = fields[1].toInt()
    return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168) ||
        (a == 100 && b in 64..127) || (a == 169 && b == 254)
}

internal data class SiftAddress(val host: String, val port: Int) {
    init { require(localAddress(host) && port in 1024..65535) }
}

/** The secret exists only for the initial connection. Persist the certificate pin and a fresh
 * per-installation token, never the pairing QR or credentials in a link handler or activity extras. */
internal class SiftLink(
    val pin: String, val access: String, val addresses: List<SiftAddress>, val name: String = "Mac",
    val relay: RelayLink? = null,
) {
    val mediaSlot get() = relay?.slot ?: digest(access).take(16).joinToString("") { "%02x".format(it) }
    val service get() = "Sift-" + pin.take(12)
    init {
        require(TOKEN.matches(pin) && TOKEN.matches(access))
        require(addresses.size in 1..6 || (addresses.isEmpty() && relay != null))
    }

    fun updated(address: SiftAddress, label: String = name) = SiftLink(
        pin, access, (listOf(address) + addresses).distinct().take(6), label.take(60), relay
    )

    fun encode(): String = JSONObject().put("pin", pin).put("access", access).put("name", name)
        .put("relay",relay?.json())
        .put("hosts", addresses.joinToString(",") { it.host + ":" + it.port }).toString()

    companion object {
        fun decode(raw: String?): SiftLink? = runCatching {
            if (raw == null) return null
            val obj = JSONObject(raw)
            val addresses = obj.getString("hosts").split(',').filter { it.isNotEmpty() }.map {
                SiftAddress(it.substringBefore(':'), it.substringAfter(':').toInt())
            }
            SiftLink(obj.getString("pin"), obj.getString("access"), addresses, obj.getString("name"),obj.optJSONObject("relay")?.let { RelayLink.from(it) })
        }.getOrNull()
    }
}

internal class Invitation private constructor(val link: SiftLink, val secret: String) {
    companion object {
        fun read(raw: String): Invitation {
            if (raw.length > 768) throw SyncFailure(SyncIssue.Code)
            val parts = raw.trim().split(':')
            val internet = parts.size == 9 && parts[1] == "2"
            if ((!internet && (parts.size != 6 || parts[1] != "1")) || parts[0] != "pocket-sift" ||
                !TOKEN.matches(parts[2]) || !TOKEN.matches(parts[3])) throw SyncFailure(SyncIssue.Code)
            val port = parts[4].toIntOrNull() ?: throw SyncFailure(SyncIssue.Code)
            val hosts = if (internet && parts[5].isEmpty()) emptyList() else parts[5].split(',')
            if (hosts.size > 5 || hosts.any { !localAddress(it) } ||
                (port !in 1024..65535 && !(internet && port == 0))) throw SyncFailure(SyncIssue.Code)
            val relay = if (internet) try { RelayLink.create(parts) } catch (_: Exception) { throw SyncFailure(SyncIssue.Code) } else null
            val addresses = if (port == 0) emptyList() else hosts.distinct().map { SiftAddress(it,port) }
            return Invitation(SiftLink(parts[2],token(),addresses,relay=relay),parts[3])
        }
    }
}

internal data class Shot(val id: Long, val hash: String, val bytes: Int, val date: Long, val format: String) {
    init {
        require(id >= 0 && hash.length == 44 && Base64.getDecoder().decode(hash).size == 32)
        require(bytes in 1..MAX_SHOT && date in 0 until 4_102_444_800_000L && format in listOf("jpg", "png", "heic", "webp"))
    }
    val mime get() = if (format == "jpg") "image/jpeg" else "image/" + format
    val name get() = "Screenshot Sift " + STAMP.format(java.time.Instant.ofEpochMilli(date)) +
        " " + hash.take(8).replace('/', '_').replace('+', '-') + "." + format
    fun json(): JSONObject = JSONObject().put("id", id).put("hash", hash).put("bytes", bytes)
        .put("date", date).put("format", format)

    companion object {
        private val STAMP = java.time.format.DateTimeFormatter.ofPattern("uuuu-MM-dd HH.mm.ss", java.util.Locale.ROOT)
            .withZone(java.time.ZoneOffset.UTC)
        fun from(json: JSONObject) = Shot(json.getLong("id"), json.getString("hash"),
            json.getLong("bytes").also { require(it in 1..MAX_SHOT.toLong()) }.toInt(), json.getLong("date"), json.getString("format"))

        fun format(name: String): String? = when (name.substringAfterLast('.', "").lowercase()) {
            "jpg", "jpeg" -> "jpg"
            "png" -> "png"
            "webp" -> "webp"
            "heic", "heif" -> "heic"
            else -> null
        }

        fun hash(input: InputStream, check: () -> Unit = {}): Pair<String, Int> {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            var size = 0
            while (true) {
                check()
                val count = input.read(buffer)
                if (count < 0) break
                size += count
                if (count == 0 || size > MAX_SHOT) throw SyncFailure(SyncIssue.Invalid)
                digest.update(buffer, 0, count)
            }
            if (size == 0) throw SyncFailure(SyncIssue.Invalid)
            return Base64.getEncoder().encodeToString(digest.digest()) to size
        }
    }
}
