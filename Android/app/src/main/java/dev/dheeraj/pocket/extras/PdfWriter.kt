package dev.dheeraj.pocket.extras

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

/**
 * Writes a PDF 1.7 file front to back. Small objects are packed into compressed object streams, so a copy does not
 * grow when its source used them. Stream bodies pass straight through to disk.
 */
internal class PdfWriter(file: File, private val encryptor: PdfEncryptor? = null) : Closeable {
    private class Counting(private val out: OutputStream) : OutputStream() {
        var count = 0L
        override fun write(b: Int) { out.write(b); count++ }
        override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); count += len }
        override fun flush() = out.flush()
        override fun close() = out.close()
    }

    private val out = Counting(BufferedOutputStream(FileOutputStream(file), 128 * 1024))

    /** Three longs per object: kind, offset or container, generation or index. */
    private var table = LongArray(3 * 256)
    private var next = 1

    private val packed = ByteArrayOutputStream()
    private val packedIndex = StringBuilder()
    private var packedNumbers = ArrayList<Int>()

    init {
        out.ascii("%PDF-1.7\n%")
        out.write(byteArrayOf(-30, -29, -49, -45))
        out.ascii("\n")
    }

    fun allocate(): PdfRef = PdfRef(next++)

    fun add(value: PdfObject): PdfRef = allocate().also { put(it, value) }

    fun put(ref: PdfRef, value: PdfObject) {
        packedIndex.append(ref.number).append(' ').append(packed.size()).append(' ')
        packedNumbers += ref.number
        packed.writeObject(value)
        packed.write('\n'.code)
        if (packedNumbers.size == PER_CONTAINER || packed.size() > 512 * 1024) flushPacked()
    }

    /** [length] is the size [body] will write, or null when that is unknown until it has been written. */
    fun putStream(ref: PdfRef, dict: PdfDict, length: Long?, body: (OutputStream) -> Unit) {
        val lengthRef = if (length == null) allocate() else null
        val stored = length?.let { if (encryptor == null) it else PdfEncryptor.encryptedLength(it) }
        val lengthValue = lengthRef ?: PdfNumber(stored.toString())
        begin(ref)
        out.writeObject(dict + mapOf("Length" to lengthValue))
        out.ascii("\nstream\n")
        val start = out.count
        if (encryptor == null) body(out) else encryptor.wrap(out).use(body)
        val written = out.count - start
        check(stored == null || stored == written) { "stream length changed from $stored to $written" }
        out.ascii("\nendstream\nendobj\n")
        if (lengthRef != null) {
            begin(lengthRef)
            out.ascii("$written\nendobj\n")
        }
    }

    fun addStream(dict: PdfDict, bytes: ByteArray): PdfRef =
        allocate().also { ref -> putStream(ref, dict, bytes.size.toLong()) { it.write(bytes) } }

    fun finish(root: PdfRef, info: PdfRef?) {
        flushPacked()
        val encrypt = encryptor?.let { active ->
            allocate().also {
                begin(it)
                out.writeObject(active.dict)
                out.ascii("\nendobj\n")
            }
        }
        val table = allocate()
        val position = out.count
        entry(table.number, 1, position, 0)
        val width = generateSequence(1) { it + 1 }.first { it == 8 || position < 1L shl (8 * it) }
        val rows = ByteArrayOutputStream()
        for (number in 0 until next) {
            rows.write(kind(number).toInt())
            for (shift in width - 1 downTo 0) rows.write((this.table[number * 3 + 1] shr (8 * shift)).toInt())
            for (shift in 1 downTo 0) rows.write((this.table[number * 3 + 2] shr (8 * shift)).toInt())
        }
        val data = deflate(rows.toByteArray())
        val id = PdfString(ByteArray(16).also(SecureRandom()::nextBytes))
        val dict = linkedMapOf(
            "Type" to PdfName("XRef"),
            "Size" to PdfNumber(next),
            "W" to PdfArray(PdfNumber(1), PdfNumber(width), PdfNumber(2)),
            "Root" to root,
            "ID" to PdfArray(id, id),
            "Filter" to PdfName("FlateDecode"),
            "Length" to PdfNumber(data.size),
        )
        if (info != null) dict["Info"] = info
        if (encrypt != null) dict["Encrypt"] = encrypt
        out.ascii("${table.number} 0 obj\n")
        out.writeObject(PdfDict(dict))
        out.ascii("\nstream\n")
        out.write(data)
        out.ascii("\nendstream\nendobj\nstartxref\n$position\n%%EOF\n")
        out.flush()
    }

    override fun close() = out.close()

    private fun begin(ref: PdfRef) {
        entry(ref.number, 1, out.count, 0)
        out.ascii("${ref.number} 0 obj\n")
    }

    private fun kind(number: Int) = table.getOrElse(number * 3) { 0 }

    private fun entry(number: Int, kind: Long, second: Long, third: Long) {
        val at = number * 3
        val needed = maxOf(at, (next - 1) * 3) + 3
        if (needed > table.size) table = table.copyOf(maxOf(table.size * 2, needed))
        table[at] = kind
        table[at + 1] = second
        table[at + 2] = third
    }

    private fun flushPacked() {
        if (packedNumbers.isEmpty()) return
        val container = allocate()
        val head = packedIndex.toString().toByteArray(Charsets.ISO_8859_1)
        val numbers = packedNumbers
        val data = ByteArrayOutputStream()
        DeflaterOutputStream(data, Deflater(Deflater.DEFAULT_COMPRESSION)).use {
            it.write(head)
            packed.writeTo(it)
        }
        packed.reset()
        packedIndex.setLength(0)
        packedNumbers = ArrayList()
        numbers.forEachIndexed { index, number -> entry(number, 2, container.number.toLong(), index.toLong()) }
        putStream(
            container,
            PdfDict(
                "Type" to PdfName("ObjStm"),
                "N" to PdfNumber(numbers.size),
                "First" to PdfNumber(head.size),
                "Filter" to PdfName("FlateDecode"),
            ),
            data.size().toLong(),
        ) { data.writeTo(it) }
    }

    companion object {
        private const val PER_CONTAINER = 200

        fun deflate(bytes: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(bytes.size / 2 + 64)
            DeflaterOutputStream(out).use { it.write(bytes) }
            return out.toByteArray()
        }
    }
}
