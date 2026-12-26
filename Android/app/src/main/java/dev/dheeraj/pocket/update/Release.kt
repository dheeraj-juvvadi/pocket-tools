package dev.dheeraj.pocket.update

import org.json.JSONObject
import java.io.File
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** All user-visible fields and the package digest belong to the same signed record.
 * The download path is derived, never read from a remotely supplied URL. */
internal class Release private constructor(
    val app: String, val version: String, val code: Long, val bytes: Long,
    val digest: String, val notes: String, val minApi: Int, val abi: String,
) {
    val fileName get() = (if (app.endsWith(".lite")) "lite" else "full") +
        "-" + code + "-" + digest.take(16) + ".apk"

    fun supported(api: Int, abis: List<String>) = api >= minApi && (abi == "universal" || abi in abis)

    fun verify(file: File, check: () -> Unit = {}): Boolean {
        if (!file.isFile || file.length() != bytes) return false
        return file.inputStream().use { verifyStream(it,check) }
    }

    fun verifyStream(input: java.io.InputStream,check: () -> Unit = {}): Boolean {
        val hash = MessageDigest.getInstance("SHA-256")
        val b = ByteArray(64 * 1024)
        var length = 0L
        while (true) {
            check()
            val read = input.read(b)
            if (read < 0) break
            length += read
            if (read == 0 || length > bytes) return false
            hash.update(b,0,read)
        }
        if (length != bytes) return false
        val expected = ByteArray(32) { digest.substring(2 * it,2 * it + 2).toInt(16).toByte() }
        return MessageDigest.isEqual(hash.digest(), expected)
    }

    companion object {
        const val MAX_FEED = 16_384
        fun read(raw: String, key: String, packageName: String): Release {
            require(raw.length in 1..MAX_FEED)
            val envelope = JSONObject(raw)
            val b64 = Base64.getDecoder()
            val bytes = b64.decode(envelope.getString("payload"))
            val signature = b64.decode(envelope.getString("signature"))
            val publicKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(b64.decode(key)))
            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(publicKey)
            verifier.update(bytes)
            require(verifier.verify(signature))
            val record = JSONObject(String(bytes,Charsets.UTF_8))
            require(record.getInt("schema") == 1 && record.getString("app") == packageName)
            val release = Release(packageName,record.getString("version"),record.getLong("code"),
                record.getLong("bytes"),record.getString("sha256"),record.getString("notes"),
                record.getInt("minApi"),record.getString("abi"))
            require(release.code in 1..Int.MAX_VALUE.toLong() && release.bytes in 1..134_217_728L)
            require(release.digest.matches(Regex("[0-9a-f]{64}")) && release.minApi in 26..200)
            require(release.notes.length in 1..650 && release.version.matches(Regex("[0-9a-zA-Z.-]{1,32}")))
            require(release.abi in setOf("universal","arm64-v8a","x86_64"))
            return release
        }
    }
}
