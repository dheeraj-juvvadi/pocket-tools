package dev.dheeraj.pocket.sync

import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private val random = SecureRandom()
private const val BLOCK = 262_144
internal const val MAX_PACKET = MAX_SHOT + 16_384
internal fun token(bytes: ByteArray = ByteArray(32).also(random::nextBytes)): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

internal fun digest(text: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())

/** Account names are validated before URL construction. The public reader can only
 * read unguessable grant paths, never list them, change pairing or see the owner SAS. */
internal class RelayLink private constructor(
    val account: String, val prefix: String, val reader: String, val slot: String,
    val ticket: String, val content: String, val index: String,
) {
    init {
        require(account.matches(Regex("[a-z0-9]{3,24}")) && prefix.matches(Regex("pk-[a-f0-9]{14}")))
        require(reader.matches(Regex("[A-Za-z0-9%=:&+_.\\-/]{30,260}")))
        require(reader.split('&').containsAll(listOf("sp=r","sr=c","spr=https")))
        require(slot.matches(Regex("[a-f0-9]{32}")))
        require(setOf(ticket,content,index).size == 3)
        for (s in listOf(ticket,content,index)) require(s.length == 43 && token(Base64.getUrlDecoder().decode(s)) == s)
    }

    fun mail() = JSONObject().put("slot",slot).put("ticket",ticket).put("content",content).put("index",index)
    fun json() = mail().put("account",account).put("prefix",prefix).put("reader",reader)

    companion object {
        fun create(parts: List<String>): RelayLink {
            val slot = digest("box:" + parts[3]).take(16).joinToString("") { "%02x".format(it) }
            return RelayLink(parts[6],parts[7],String(Base64.getUrlDecoder().decode(parts[8]),Charsets.US_ASCII),
                slot,token(),token(),token())
        }

        fun from(raw: JSONObject) = RelayLink(raw.getString("account"),raw.getString("prefix"),raw.getString("reader"),
            raw.getString("slot"),raw.getString("ticket"),raw.getString("content"),raw.getString("index"))
    }
}

/** CryptoKit's combined AES-GCM representation is nonce || ciphertext || 16-byte tag.
 * Independent records cap working memory on low-RAM devices, even at the file limit. */
internal class RelayPacket(private val link: RelayLink) {
    private fun context(path: String) = link.slot + "/" + path
    fun id(hash: String): String {
        val hmac = Mac.getInstance("HmacSHA256")
        hmac.init(SecretKeySpec(Base64.getUrlDecoder().decode(link.index),"HmacSHA256"))
        return token(hmac.doFinal(hash.toByteArray()))
    }

    fun receipt(hash: String, path: String) = seal(hash.toByteArray(),link.content,context(path))
    fun confirm(bytes: ByteArray, path: String): String {
        val hash = String(open(bytes,link.content,context(path)),Charsets.US_ASCII)
        require(hash.length == 44 && Base64.getDecoder().decode(hash).size == 32 && path.endsWith("/" + id(hash)))
        return hash
    }

    fun upload(shot: Shot, path: String, source: InputStream, check: () -> Unit,
               send: (Int, (OutputStream) -> Unit) -> Unit) {
        val label = context(path) + "/"
        val header = seal(shot.json().toString().toByteArray(),link.content,label + "0")
        val length = 4 + header.size + shot.bytes + 28 * ((shot.bytes - 1) / BLOCK + 1)
        require(header.size <= 1024 && length <= MAX_PACKET)
        send(length) { sink ->
            val output = DataOutputStream(sink)
            output.writeInt(header.size)
            output.write(header)
            val hash = MessageDigest.getInstance("SHA-256")
            val input = DataInputStream(source)
            var count = 0
            var part = 1
            while (count < shot.bytes) {
                check()
                val block = ByteArray(minOf(shot.bytes - count,BLOCK))
                input.readFully(block)
                hash.update(block)
                count += block.size
                if (count == shot.bytes && (!MessageDigest.isEqual(Base64.getDecoder().decode(shot.hash),hash.digest()) ||
                        input.read() != -1)) throw SyncFailure(SyncIssue.Invalid)
                output.write(seal(block,link.content,label + part++))
            }
            output.flush()
        }
    }

    fun receive(input: InputStream, path: String, length: Int, output: OutputStream, check: () -> Unit): Shot {
        require(length in 1..MAX_PACKET)
        val stream = DataInputStream(input)
        val size = stream.readInt()
        require(size in 30..1024 && size + 4 < length)
        val label = context(path) + "/"
        val header = open(ByteArray(size).also { stream.readFully(it) },link.content,label + "0")
        val shot = Shot.from(JSONObject(String(header,Charsets.UTF_8)))
        require(path.endsWith("/" + id(shot.hash)))
        require(length == 4 + size + shot.bytes + ((shot.bytes - 1) / BLOCK + 1) * 28)
        val hash = MessageDigest.getInstance("SHA-256")
        var count = 0
        var part = 1
        while (count < shot.bytes) {
            check()
            val block = ByteArray(minOf(BLOCK,shot.bytes - count) + 28)
            stream.readFully(block)
            val plain = open(block,link.content,label + part++)
            hash.update(plain)
            output.write(plain)
            count += plain.size
        }
        require(count == shot.bytes && MessageDigest.isEqual(Base64.getDecoder().decode(shot.hash),hash.digest()))
        return shot
    }

    companion object {
        private fun cipher(key: String, label: String, nonce: ByteArray, mode: Int): Cipher {
            val aes = Cipher.getInstance("AES/GCM/NoPadding")
            aes.init(mode,SecretKeySpec(Base64.getUrlDecoder().decode(key),"AES"),GCMParameterSpec(128,nonce))
            aes.updateAAD(("pocket-sift/2/" + label).toByteArray())
            return aes
        }
        fun seal(plain: ByteArray, key: String, label: String): ByteArray {
            val nonce = ByteArray(12).also(random::nextBytes)
            return nonce + cipher(key,label,nonce,Cipher.ENCRYPT_MODE).doFinal(plain)
        }
        fun open(bytes: ByteArray, key: String, label: String): ByteArray {
            require(bytes.size >= 28)
            val nonce = bytes.copyOfRange(0,12)
            return cipher(key,label,nonce,Cipher.DECRYPT_MODE).doFinal(bytes,12,bytes.size - 12)
        }
    }
}
