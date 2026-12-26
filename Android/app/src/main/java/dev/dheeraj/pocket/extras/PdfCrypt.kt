package dev.dheeraj.pocket.extras

import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.CipherOutputStream
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Reads files protected by the PDF standard security handler, revisions 2 to 6, given a password that opens them.
 *
 * [fullAccess] is true when the owner password was given, or when the owner left every permission on. Tools that
 * produce an unprotected copy must check it, since the copy would otherwise lose restrictions its owner set.
 */
internal class PdfDecryptor private constructor(
    private val key: ByteArray,
    val fullAccess: Boolean,
    private val streamMethod: Method,
    private val stringMethod: Method,
) {
    private enum class Method { None, Rc4, Aes128, Aes256 }

    fun string(bytes: ByteArray, owner: PdfRef): ByteArray = when (stringMethod) {
        Method.None -> bytes
        Method.Rc4 -> rc4(objectKey(owner, stringMethod), bytes)
        else -> open(bytes.inputStream(), owner, stringMethod).use { it.readBytes() }
    }

    fun stream(raw: InputStream, owner: PdfRef): InputStream = open(raw, owner, streamMethod)

    private fun open(raw: InputStream, owner: PdfRef, method: Method): InputStream = when (method) {
        Method.None -> raw
        Method.Rc4 -> Rc4Input(raw, Rc4(objectKey(owner, method)))
        else -> AesInput(raw, objectKey(owner, method))
    }

    private fun objectKey(owner: PdfRef, method: Method): ByteArray {
        if (method == Method.Aes256) return key
        val md5 = MessageDigest.getInstance("MD5")
        md5.update(key)
        for (shift in intArrayOf(0, 8, 16)) md5.update((owner.number shr shift).toByte())
        for (shift in intArrayOf(0, 8)) md5.update((owner.generation shr shift).toByte())
        if (method == Method.Aes128) md5.update("sAlT".toByteArray())
        return md5.digest().copyOf(minOf(key.size + 5, 16))
    }

    companion object {
        /**
         * Checks [password] as both the user and the owner password.
         * [encrypt] must have its references resolved already.
         */
        fun open(encrypt: PdfDict, fileId: ByteArray, password: String): PdfDecryptor {
            if ((encrypt["Filter"] as? PdfName)?.value != "Standard") {
                throw ToolException("This PDF uses a protection type Pocket doesn't support.")
            }
            val version = encrypt.int("V") ?: 0
            val revision = encrypt.int("R") ?: 0
            val o = encrypt.bytes("O")
            val u = encrypt.bytes("U")
            val filters = encrypt["CF"] as? PdfDict
            fun method(entry: String): Method {
                if (version < 4) return Method.Rc4
                val name = (encrypt[entry] as? PdfName)?.value ?: "Identity"
                val filter = filters?.get(name) as? PdfDict ?: return Method.None
                return when ((filter["CFM"] as? PdfName)?.value) {
                    "V2" -> Method.Rc4
                    "AESV2" -> Method.Aes128
                    "AESV3" -> Method.Aes256
                    else -> Method.None
                }
            }
            val permissions = encrypt.int("P") ?: 0
            val opened = when (revision) {
                2, 3, 4 -> {
                    val length = when {
                        version == 1 -> 5
                        version == 4 -> 16
                        else -> ((encrypt.int("Length") ?: 40) / 8).coerceIn(5, 16)
                    }
                    val metadata = (encrypt["EncryptMetadata"] as? PdfBool)?.value ?: true
                    Legacy(revision, length, o, u, permissions, fileId, metadata).open(password)
                }
                5, 6 -> modernKey(encrypt, revision, o, u, password)
                else -> throw ToolException("This PDF uses a protection type Pocket doesn't support.")
            } ?: throw PdfLockedException(if (password.isEmpty()) PdfLockedException.Reason.Needed else PdfLockedException.Reason.Wrong)
            val needed = if (revision == 2) EVERYTHING_BASIC else EVERYTHING
            val unrestricted = permissions and needed == needed &&
                (revision < 5 || sealedPermissions(encrypt, opened.key) == permissions)
            return PdfDecryptor(opened.key, opened.asOwner || unrestricted, method("StmF"), method("StrF"))
        }

        /** Print, change, copy, annotate, and from revision 3 fill in, assemble and print in full quality. */
        private const val EVERYTHING_BASIC = 0x3C
        private const val EVERYTHING = 0xD3C

        /** Newer files repeat the permissions inside an encrypted block, so an edited plain value can be noticed. */
        private fun sealedPermissions(encrypt: PdfDict, key: ByteArray): Int? {
            val sealed = (encrypt["Perms"] as? PdfString)?.bytes?.takeIf { it.size == 16 } ?: return null
            val cipher = Cipher.getInstance("AES/ECB/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
            val block = cipher.doFinal(sealed)
            if (String(block, 9, 3, Charsets.ISO_8859_1) != "adb") return null
            return (3 downTo 0).fold(0) { sum, i -> (sum shl 8) or (block[i].toInt() and 0xFF) }
        }

        private fun modernKey(encrypt: PdfDict, revision: Int, o: ByteArray, u: ByteArray, password: String): Opened? {
            if (o.size < 48 || u.size < 48) throw PdfDamagedException("short key data")
            val secret = password.toByteArray(Charsets.UTF_8).let { it.copyOf(minOf(it.size, 127)) }
            fun hash(entry: ByteArray, saltAt: Int, user: ByteArray) =
                modernHash(secret, entry.copyOfRange(saltAt, saltAt + 8), user, revision)
            val none = ByteArray(0)
            val user = u.copyOf(48)
            val asOwner = hash(o, 32, user).contentEquals(o.copyOf(32))
            val (wrapped, wrappingKey) = when {
                asOwner -> encrypt.bytes("OE") to hash(o, 40, user)
                hash(u, 32, none).contentEquals(u.copyOf(32)) -> encrypt.bytes("UE") to hash(u, 40, none)
                else -> return null
            }
            if (wrapped.size < 32) throw PdfDamagedException("short key data")
            return Opened(aes(Cipher.DECRYPT_MODE, wrappingKey, ByteArray(16)).doFinal(wrapped, 0, 32), asOwner)
        }
    }

    private class Opened(val key: ByteArray, val asOwner: Boolean)

    private class Legacy(
        val revision: Int,
        val length: Int,
        val o: ByteArray,
        val u: ByteArray,
        val permissions: Int,
        val fileId: ByteArray,
        val encryptMetadata: Boolean,
    ) {
        fun open(password: String): Opened? {
            if (o.size < 32 || u.size < 16) throw PdfDamagedException("short key data")
            val padded = pad(password.toByteArray(Charsets.ISO_8859_1))
            userKey(userPasswordFromOwner(padded))?.let { return Opened(it, asOwner = true) }
            return userKey(padded)?.let { Opened(it, asOwner = false) }
        }

        private fun userKey(padded: ByteArray): ByteArray? {
            val md5 = MessageDigest.getInstance("MD5")
            md5.update(padded)
            md5.update(o, 0, 32)
            for (shift in intArrayOf(0, 8, 16, 24)) md5.update((permissions shr shift).toByte())
            md5.update(fileId)
            if (revision >= 4 && !encryptMetadata) md5.update(ByteArray(4) { -1 })
            var digest = md5.digest()
            if (revision >= 3) repeat(50) { digest = md5.digest(digest.copyOf(length)) }
            val key = digest.copyOf(length)

            val matches = if (revision == 2) {
                rc4(key, PADDING).contentEquals(u.copyOf(32))
            } else {
                md5.update(PADDING)
                var check = rc4(key, md5.digest(fileId))
                for (round in 1..19) check = rc4(key.xor(round), check)
                check.contentEquals(u.copyOf(16))
            }
            return key.takeIf { matches }
        }

        private fun userPasswordFromOwner(padded: ByteArray): ByteArray {
            val md5 = MessageDigest.getInstance("MD5")
            var digest = md5.digest(padded)
            if (revision >= 3) repeat(50) { digest = md5.digest(digest) }
            val key = digest.copyOf(length)
            var value = o.copyOf(32)
            for (round in (if (revision == 2) 0 else 19) downTo 0) value = rc4(key.xor(round), value)
            return value
        }

        private fun ByteArray.xor(value: Int) = ByteArray(size) { (this[it].toInt() xor value).toByte() }
        private fun pad(password: ByteArray) = (password.copyOf(minOf(password.size, 32)) + PADDING).copyOf(32)
    }
}

/** AES-256 protection as defined by PDF 2.0. The same password opens and owns the file. */
internal class PdfEncryptor(password: String, random: SecureRandom = SecureRandom()) {
    private val fileKey = ByteArray(32).also(random::nextBytes)
    private val source = random
    val dict: PdfDict

    init {
        require(password.isNotEmpty())
        val secret = password.toByteArray(Charsets.UTF_8).let { it.copyOf(minOf(it.size, 127)) }
        fun salts() = ByteArray(16).also(random::nextBytes)
        fun entry(user: ByteArray): Pair<ByteArray, ByteArray> {
            val salts = salts()
            val check = modernHash(secret, salts.copyOf(8), user, 6)
            val wrap = modernHash(secret, salts.copyOfRange(8, 16), user, 6)
            return check + salts to aes(Cipher.ENCRYPT_MODE, wrap, ByteArray(16)).doFinal(fileKey)
        }
        val (u, ue) = entry(ByteArray(0))
        val (o, oe) = entry(u)

        val block = ByteArray(16).also(random::nextBytes)
        for (i in 0..3) block[i] = (PERMISSIONS shr (8 * i)).toByte()
        for (i in 4..7) block[i] = -1
        "Tadb".forEachIndexed { i, c -> block[8 + i] = c.code.toByte() }
        val ecb = Cipher.getInstance("AES/ECB/NoPadding")
        ecb.init(Cipher.ENCRYPT_MODE, SecretKeySpec(fileKey, "AES"))

        dict = PdfDict(
            "Filter" to PdfName("Standard"),
            "V" to PdfNumber(5),
            "R" to PdfNumber(6),
            "Length" to PdfNumber(256),
            "CF" to PdfDict(
                "StdCF" to PdfDict(
                    "AuthEvent" to PdfName("DocOpen"),
                    "CFM" to PdfName("AESV3"),
                    "Length" to PdfNumber(32),
                ),
            ),
            "StmF" to PdfName("StdCF"),
            "StrF" to PdfName("StdCF"),
            "O" to PdfString(o),
            "U" to PdfString(u),
            "OE" to PdfString(oe),
            "UE" to PdfString(ue),
            "P" to PdfNumber(PERMISSIONS),
            "Perms" to PdfString(ecb.doFinal(block)),
        )
    }

    /** Encrypts what is written until the returned stream closes. [out] stays open. */
    fun wrap(out: OutputStream): OutputStream {
        val iv = ByteArray(16).also(source::nextBytes)
        out.write(iv)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(fileKey, "AES"), IvParameterSpec(iv))
        return CipherOutputStream(object : OutputStream() {
            override fun write(b: Int) = out.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
        }, cipher)
    }

    companion object {
        /** Everything allowed. The password controls opening, not what a reader may do afterwards. */
        private const val PERMISSIONS = -4

        fun encryptedLength(plain: Long) = 16 + (plain / 16 + 1) * 16
    }
}

private val PADDING = intArrayOf(
    0x28, 0xBF, 0x4E, 0x5E, 0x4E, 0x75, 0x8A, 0x41, 0x64, 0x00, 0x4E, 0x56, 0xFF, 0xFA, 0x01, 0x08,
    0x2E, 0x2E, 0x00, 0xB6, 0xD0, 0x68, 0x3E, 0x80, 0x2F, 0x0C, 0xA9, 0xFE, 0x64, 0x53, 0x69, 0x7A,
).map { it.toByte() }.toByteArray()

private fun aes(mode: Int, key: ByteArray, iv: ByteArray): Cipher =
    Cipher.getInstance("AES/CBC/NoPadding").apply { init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(iv)) }

/** Revision 5 is plain SHA-256. Revision 6 is algorithm 2.B of ISO 32000-2. */
private fun modernHash(password: ByteArray, salt: ByteArray, user: ByteArray, revision: Int): ByteArray {
    var k = MessageDigest.getInstance("SHA-256").digest(password + salt + user)
    if (revision == 5) return k
    var round = 0
    while (true) {
        val unit = password + k + user
        val repeated = ByteArray(unit.size * 64) { unit[it % unit.size] }
        val e = aes(Cipher.ENCRYPT_MODE, k.copyOf(16), k.copyOfRange(16, 32)).doFinal(repeated)
        // 256 mod 3 is 1, so the first 16 bytes as a number mod 3 equal their sum mod 3.
        val algorithm = when ((0 until 16).sumOf { e[it].toInt() and 0xFF } % 3) {
            0 -> "SHA-256"
            1 -> "SHA-384"
            else -> "SHA-512"
        }
        k = MessageDigest.getInstance(algorithm).digest(e)
        round++
        if (round >= 64 && (e.last().toInt() and 0xFF) <= round - 32) return k.copyOf(32)
    }
}

private class Rc4(key: ByteArray) {
    private val state = IntArray(256) { it }
    private var i = 0
    private var j = 0

    init {
        var swap = 0
        for (n in 0..255) {
            swap = (swap + state[n] + (key[n % key.size].toInt() and 0xFF)) and 0xFF
            state[n] = state[swap].also { state[swap] = state[n] }
        }
    }

    fun apply(bytes: ByteArray, offset: Int, count: Int) {
        for (n in offset until offset + count) {
            i = (i + 1) and 0xFF
            j = (j + state[i]) and 0xFF
            state[i] = state[j].also { state[j] = state[i] }
            bytes[n] = (bytes[n].toInt() xor state[(state[i] + state[j]) and 0xFF]).toByte()
        }
    }
}

private fun rc4(key: ByteArray, bytes: ByteArray) = bytes.copyOf().also { Rc4(key).apply(it, 0, it.size) }

private class Rc4Input(private val raw: InputStream, private val cipher: Rc4) : InputStream() {
    override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xFF }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val count = raw.read(b, off, len)
        if (count > 0) cipher.apply(b, off, count)
        return count
    }
    override fun close() = raw.close()
}

/**
 * CBC with the vector stored in the first block. The padding is removed by hand because files in the wild
 * carry wrong padding, which the platform would report by dropping the whole final block.
 */
private class AesInput(private val raw: InputStream, private val key: ByteArray) : InputStream() {
    private var cipher: Cipher? = null
    private var ready = ByteArray(0)
    private var at = 0
    private var held: ByteArray? = null
    private var ended = false
    private val chunk = ByteArray(16 * 1024)

    override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xFF }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (at >= ready.size) {
            if (ended) return -1
            fill()
        }
        val count = minOf(len, ready.size - at)
        ready.copyInto(b, off, at, at + count)
        at += count
        return count
    }

    private fun fill() {
        val active = cipher ?: run {
            val iv = ByteArray(16)
            if (readFully(iv) < 16) { ended = true; return }
            aes(Cipher.DECRYPT_MODE, key, iv).also { cipher = it }
        }
        val count = readFully(chunk)
        val whole = count - count % 16
        val next = if (whole > 0) active.update(chunk, 0, whole) ?: ByteArray(0) else ByteArray(0)
        val previous = held
        if (count < chunk.size) {
            ended = true
            val last = if (next.isNotEmpty()) next else previous ?: ByteArray(0)
            val pad = last.lastOrNull()?.toInt() ?: 0
            val trimmed = if (pad in 1..16 && pad <= last.size) last.copyOf(last.size - pad) else last
            ready = if (next.isNotEmpty() && previous != null) previous + trimmed else trimmed
            held = null
        } else {
            ready = previous ?: ByteArray(0)
            held = next
        }
        at = 0
    }

    private fun readFully(into: ByteArray): Int {
        var total = 0
        while (total < into.size) {
            val count = raw.read(into, total, into.size - total)
            if (count < 0) break
            total += count
        }
        return total
    }

    override fun close() = raw.close()
}
