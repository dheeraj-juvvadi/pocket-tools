package dev.dheeraj.pocket.extras

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/** One page with the attributes it inherits from its parents already filled in. */
internal class PdfPage(val ref: PdfRef, val dict: PdfDict) {
    val rotation: Int get() = Math.floorMod(((dict["Rotate"] as? PdfNumber)?.int ?: 0) / 90 * 90, 360)
}

/**
 * Random access to the objects of a PDF. Objects are parsed on demand and streams stay on disk, so a large scan
 * costs little memory. A broken cross-reference table is rebuilt by scanning the file.
 *
 * A protected file opens only with its owner password, or with its reader password when the owner set no limits.
 */
internal class PdfFile(file: File, password: String = "") : Closeable {
    private sealed interface Entry
    private data class InFile(val offset: Long, val generation: Int) : Entry
    private data class InStream(val container: Int, val index: Int) : Entry
    private data object Free : Entry

    private class Container(val source: MemorySource, val numbers: IntArray, val offsets: LongArray)

    private val source = FileSource(file)
    private val entries = HashMap<Int, Entry>()
    private var origin = 0L
    private var rebuilt = false
    private var decryptor: PdfDecryptor? = null
    private val containers = object : LinkedHashMap<Int, Container>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Container>) = size > 8
    }

    var trailer: PdfDict = PdfDict()
        private set
    val catalog: PdfDict
    val pages: List<PdfPage>
    /** True when the file is protected, even if only by an empty password. */
    val encrypted: Boolean

    /** Object numbers of every node in the page tree that is not a page. */
    val pageTreeNodes = HashSet<Int>()

    /** Object streams found by [rebuild] that can only be read once the file is unlocked. */
    private var pendingContainers: List<Int> = emptyList()

    init {
        try {
            origin = findHeader()
            var found = try {
                readXrefChain()
                unlock(password)
                readPages()
            } catch (_: PdfDamagedException) {
                emptyList()
            }
            if (found.isEmpty()) {
                if (!rebuilt) {
                    decryptor = null
                    rebuild()
                    unlock(password)
                }
                indexContainers(pendingContainers)
                pendingContainers = emptyList()
                findCatalog()
                found = readPages()
            }
            encrypted = decryptor != null
            if (found.isEmpty()) throw PdfDamagedException("no pages")
            if (decryptor?.fullAccess == false) throw PdfLockedException(PdfLockedException.Reason.OwnerOnly)
            pages = found
            catalog = catalogOrNull() ?: throw PdfDamagedException("no catalog")
        } catch (problem: Throwable) {
            source.close()
            throw when (problem) {
                is IOException, is ArithmeticException, is IndexOutOfBoundsException ->
                    PdfDamagedException(problem.toString())
                else -> problem
            }
        }
    }

    override fun close() = source.close()

    // Objects

    fun resolve(value: PdfObject?): PdfObject {
        var current = value ?: return PdfNull
        repeat(32) {
            current = load(current as? PdfRef ?: return current)
        }
        return PdfNull
    }

    fun load(ref: PdfRef): PdfObject = when (val entry = entries[ref.number]) {
        null, Free -> PdfNull
        is InFile -> loadFromFile(ref, entry)
        is InStream -> loadFromContainer(ref.number, entry)
    }

    private fun loadFromFile(ref: PdfRef, entry: InFile): PdfObject {
        val parsed = try {
            readIndirect(origin + entry.offset, ref.number)
        } catch (problem: PdfDamagedException) {
            if (rebuilt) return PdfNull
            null
        }
        if (parsed != null) return parsed
        if (rebuilt) return PdfNull
        val keep = trailer
        rebuild()
        if (trailer["Root"] == null) trailer = keep
        return load(ref)
    }

    /** Reads `n g obj` at [position]. Returns null when another object, or none, starts there. */
    private fun readIndirect(position: Long, expected: Int?): PdfObject? {
        val lexer = PdfLexer(source, position)
        val number = lexer.wholeNumber() ?: return null
        val generation = lexer.wholeNumber() ?: return null
        if (!lexer.expectWord("obj")) return null
        if (expected != null && number != expected.toLong()) return null
        val owner = PdfRef(number.toInt(), generation.toInt())
        lexer.skipSpace()
        if (lexer.peek() == 'e'.code) return PdfNull
        val value = lexer.parse()
        val afterValue = lexer.position
        if (value is PdfDict && lexer.word() == "stream") {
            if (lexer.peek() == '\r'.code) lexer.position++
            if (lexer.peek() == '\n'.code) lexer.position++
            val start = lexer.position
            return PdfStream(decryptStrings(value, owner) as PdfDict, start, streamLength(value, start), owner)
        }
        lexer.position = afterValue
        return decryptStrings(value, owner)
    }

    private fun streamLength(dict: PdfDict, start: Long): Long {
        val declared = (resolve(dict["Length"]) as? PdfNumber)?.long
        if (declared != null && declared >= 0 && start + declared <= source.size) {
            if (PdfLexer(source, start + declared).expectWord("endstream")) return declared
        }
        val end = find("endstream", start)
        if (end < 0) throw PdfDamagedException("unterminated stream")
        return when {
            source.at(end - 1) == '\n'.code && source.at(end - 2) == '\r'.code -> end - 2 - start
            source.at(end - 1) == '\n'.code || source.at(end - 1) == '\r'.code -> end - 1 - start
            else -> end - start
        }.coerceAtLeast(0)
    }

    private fun decryptStrings(value: PdfObject, owner: PdfRef): PdfObject {
        val active = decryptor ?: return value
        return when (value) {
            is PdfString -> PdfString(active.string(value.bytes, owner))
            is PdfArray -> PdfArray(value.items.map { decryptStrings(it, owner) })
            is PdfDict -> PdfDict(value.entries.mapValues { decryptStrings(it.value, owner) })
            else -> value
        }
    }

    private fun loadFromContainer(number: Int, entry: InStream): PdfObject {
        val container = container(entry.container) ?: return PdfNull
        val index = if (container.numbers.getOrNull(entry.index) == number) entry.index
        else container.numbers.indexOf(number)
        if (index < 0) return PdfNull
        return try {
            PdfLexer(container.source, container.offsets[index]).parse()
        } catch (_: PdfDamagedException) {
            PdfNull
        }
    }

    private fun container(number: Int): Container? {
        containers[number]?.let { return it }
        val entry = entries[number] as? InFile ?: return null
        val stream = loadFromFile(PdfRef(number), entry) as? PdfStream ?: return null
        val bytes = decode(stream, MAX_STRUCTURE)
        val memory = MemorySource(bytes)
        val count = (resolve(stream.dict["N"]) as? PdfNumber)?.int ?: 0
        val first = (resolve(stream.dict["First"]) as? PdfNumber)?.long ?: 0
        if (count !in 0..bytes.size) throw PdfDamagedException("bad object stream")
        val numbers = IntArray(count)
        val offsets = LongArray(count)
        val lexer = PdfLexer(memory)
        for (i in 0 until count) {
            numbers[i] = lexer.wholeNumber()?.toInt() ?: -1
            offsets[i] = first + (lexer.wholeNumber() ?: 0)
        }
        return Container(memory, numbers, offsets).also { containers[number] = it }
    }

    // Stream data

    /** The stored bytes after decryption, still compressed by the stream's own filters. */
    fun open(stream: PdfStream): InputStream {
        val raw = object : InputStream() {
            private var left = stream.length
            private var at = stream.offset
            override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xFF }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (left <= 0) return -1
                val count = minOf(len.toLong(), left, COPY.toLong()).toInt()
                val chunk = if (off == 0) b else ByteArray(count)
                source.read(at, chunk, count)
                if (off != 0) chunk.copyInto(b, off, 0, count)
                at += count
                left -= count
                return count
            }
        }
        val active = decryptor
        val exempt = (stream.dict["Type"] as? PdfName)?.value == "XRef" || filters(stream.dict).firstOrNull() == "Crypt"
        return if (active == null || exempt) raw else active.stream(raw, stream.owner)
    }

    /** Length after decryption, when it is known without reading the stream. */
    fun openLength(stream: PdfStream): Long? = stream.length.takeIf { decryptor == null }

    fun filters(dict: PdfDict): List<String> = when (val filter = resolve(dict["Filter"])) {
        is PdfName -> listOf(filter.value)
        is PdfArray -> filter.items.mapNotNull { (resolve(it) as? PdfName)?.value }
        else -> emptyList()
    }

    fun decodeParams(dict: PdfDict, index: Int): PdfDict? = when (val params = resolve(dict["DecodeParms"])) {
        is PdfDict -> params.takeIf { index == 0 }
        is PdfArray -> resolve(params.items.getOrNull(index)) as? PdfDict
        else -> null
    }

    /** Decodes a stream, leaving off the filter named [until]. Fails once the result passes [limit] bytes. */
    fun decode(stream: PdfStream, limit: Int, until: String? = null): ByteArray {
        var bytes = open(stream).use { it.readAtMost(limit) }
        for ((index, filter) in filters(stream.dict).withIndex()) {
            when (filter) {
                until -> return bytes
                "Crypt" -> Unit
                "ASCII85Decode" -> bytes = AsciiFilters.base85(bytes)
                "ASCIIHexDecode" -> bytes = AsciiFilters.hex(bytes)
                "FlateDecode", "Fl" -> {
                    bytes = inflate(bytes, limit)
                    decodeParams(stream.dict, index)?.let { bytes = undoPredictor(bytes, it) }
                }
                else -> throw PdfDamagedException("unsupported filter $filter")
            }
        }
        return bytes
    }

    private fun undoPredictor(bytes: ByteArray, params: PdfDict): ByteArray {
        fun value(key: String, default: Int) = (resolve(params[key]) as? PdfNumber)?.int ?: default
        return PngPredictor.undo(
            bytes, value("Predictor", 1), value("Colors", 1), value("BitsPerComponent", 8), value("Columns", 1),
        )
    }

    // Structure

    private fun catalogOrNull() = resolve(trailer["Root"]) as? PdfDict

    private fun unlock(password: String) {
        val reference = trailer["Encrypt"]
        if (reference == null || reference == PdfNull) return
        decryptor = null
        val encrypt = expand(resolve(reference), 0) as? PdfDict ?: throw PdfDamagedException("bad encryption entry")
        val id = ((resolve(trailer["ID"]) as? PdfArray)?.items?.firstOrNull()?.let(::resolve) as? PdfString)?.bytes
        val opened = PdfDecryptor.open(encrypt, id ?: ByteArray(0), password)
        // Anything parsed so far was read without a key.
        containers.clear()
        decryptor = opened
    }

    private fun expand(value: PdfObject, depth: Int): PdfObject = when {
        depth > 8 -> PdfNull
        value is PdfRef -> expand(resolve(value), depth + 1)
        value is PdfDict -> PdfDict(value.entries.mapValues { expand(it.value, depth + 1) })
        else -> value
    }

    private fun findHeader(): Long {
        for (at in 0L..minOf(1024L, source.size)) if (matches("%PDF-", at)) return at
        throw ToolException("This file isn't a PDF.")
    }

    private fun matches(text: String, at: Long) = text.indices.all { source.at(at + it) == text[it].code }

    private fun find(text: String, from: Long): Long {
        var at = from
        while (at + text.length <= source.size) {
            if (source.at(at) == text[0].code && matches(text, at)) return at
            at++
        }
        return -1
    }

    private fun readXrefChain() {
        var at = source.size
        val stop = maxOf(0, source.size - 2048)
        while (at >= stop && !matches("startxref", at)) at--
        if (at < stop) throw PdfDamagedException("no startxref")
        var next = PdfLexer(source, at + 9).wholeNumber()
        val seen = HashSet<Long>()
        var newest: PdfDict? = null
        while (next != null && seen.add(next)) {
            val section = readXrefSection(origin + next)
            if (newest == null) newest = section
            (section["XRefStm"] as? PdfNumber)?.long?.let { if (seen.add(it)) readXrefSection(origin + it) }
            next = (section["Prev"] as? PdfNumber)?.long
        }
        trailer = newest ?: throw PdfDamagedException("no trailer")
    }

    private fun readXrefSection(position: Long): PdfDict {
        val lexer = PdfLexer(source, position)
        if (!lexer.expectWord("xref")) {
            val stream = readIndirect(position, null) as? PdfStream ?: throw PdfDamagedException("no xref at $position")
            readXrefStream(stream)
            return stream.dict
        }
        while (!lexer.expectWord("trailer")) {
            val first = lexer.wholeNumber() ?: throw PdfDamagedException("bad xref")
            val count = lexer.wholeNumber() ?: throw PdfDamagedException("bad xref")
            if (first + count > MAX_OBJECTS) throw PdfDamagedException("too many objects")
            for (i in 0 until count) {
                val offset = lexer.wholeNumber() ?: throw PdfDamagedException("bad xref")
                val generation = lexer.wholeNumber() ?: throw PdfDamagedException("bad xref")
                val kind = lexer.word()
                entries.putIfAbsent(
                    (first + i).toInt(),
                    if (kind == "n" && offset > 0) InFile(offset, generation.toInt()) else Free,
                )
            }
        }
        return lexer.parse() as? PdfDict ?: throw PdfDamagedException("bad trailer")
    }

    private fun readXrefStream(stream: PdfStream) {
        val widths = (stream.dict["W"] as? PdfArray)?.items?.map { (it as? PdfNumber)?.int ?: 0 }
        if (widths == null || widths.size < 3 || widths.any { it !in 0..8 }) throw PdfDamagedException("bad xref stream")
        val bytes = decode(stream, MAX_STRUCTURE)
        val size = (stream.dict["Size"] as? PdfNumber)?.int ?: 0
        val index = (stream.dict["Index"] as? PdfArray)?.items?.map { (it as? PdfNumber)?.int ?: 0 } ?: listOf(0, size)
        var at = 0
        fun field(width: Int, default: Long): Long {
            if (width == 0) return default
            var value = 0L
            repeat(width) { value = (value shl 8) or (bytes[at++].toLong() and 0xFF) }
            return value
        }
        val row = widths.sum()
        if (row == 0) throw PdfDamagedException("bad xref stream")
        for (range in index.chunked(2)) {
            if (range.size < 2 || range[0] < 0) break
            for (number in range[0] until range[0] + range[1]) {
                if (at + row > bytes.size) return
                val type = field(widths[0], 1)
                val second = field(widths[1], 0)
                val third = field(widths[2], 0)
                entries.putIfAbsent(
                    number,
                    when (type) {
                        1L -> InFile(second, third.toInt())
                        2L -> InStream(second.toInt(), third.toInt())
                        else -> Free
                    },
                )
            }
        }
    }

    /** Finds every object by scanning for `n g obj`. Later copies win, as they do in an updated file. */
    private fun rebuild() {
        rebuilt = true
        entries.clear()
        containers.clear()
        val savedOrigin = origin
        origin = 0
        var merged = emptyMap<String, PdfObject>()
        val streams = ArrayList<Int>()
        var at = savedOrigin
        var previous = -1
        while (at < source.size) {
            val c = source.at(at)
            val startsToken = !PdfLexer.isRegular(previous)
            previous = c
            if (startsToken && c in '0'.code..'9'.code) {
                val lexer = PdfLexer(source, at)
                val number = lexer.wholeNumber()
                val generation = if (PdfLexer.isSpace(lexer.peek())) lexer.wholeNumber() else null
                if (number != null && generation != null && number < MAX_OBJECTS && lexer.expectWord("obj")) {
                    entries[number.toInt()] = InFile(at, generation.toInt())
                    val after = lexer.position
                    val dict = runCatching { lexer.parse() }.getOrNull() as? PdfDict
                    when ((dict?.get("Type") as? PdfName)?.value) {
                        "ObjStm" -> streams += number.toInt()
                        "XRef" -> merged = merged + dict.entries.filterKeys { it in TRAILER_KEYS }
                    }
                    // Skip binary data, where the pattern could appear by chance.
                    val resume = if (dict != null) lexer.position else after
                    at = if (dict != null && lexer.expectWord("stream")) {
                        find("endstream", resume).let { if (it < 0) source.size else it + 9 }
                    } else {
                        resume
                    }
                    previous = -1
                    continue
                }
            } else if (startsToken && c == 't'.code && matches("trailer", at)) {
                val dict = runCatching { PdfLexer(source, at + 7).parse() }.getOrNull() as? PdfDict
                if (dict != null) merged = merged + dict.entries.filterKeys { it in TRAILER_KEYS }
            }
            at++
        }
        trailer = PdfDict(merged)
        if (merged["Encrypt"] == null || decryptor != null) indexContainers(streams) else pendingContainers = streams
    }

    private fun findCatalog() {
        if (catalogOrNull() != null) return
        val root = entries.keys.sortedDescending().firstOrNull {
            ((load(PdfRef(it)) as? PdfDict)?.get("Type") as? PdfName)?.value == "Catalog"
        } ?: throw PdfDamagedException("no catalog")
        trailer += mapOf("Root" to PdfRef(root))
    }

    private fun indexContainers(numbers: List<Int>) {
        for (number in numbers) {
            val container = runCatching { container(number) }.getOrNull() ?: continue
            container.numbers.forEachIndexed { index, inner ->
                if (inner >= 0) entries.putIfAbsent(inner, InStream(number, index))
            }
        }
    }

    private fun readPages(): List<PdfPage> {
        pageTreeNodes.clear()
        val root = catalogOrNull()?.get("Pages") as? PdfRef ?: return emptyList()
        val found = ArrayList<PdfPage>()
        val seen = HashSet<Int>()
        fun visit(ref: PdfRef, inherited: Map<String, PdfObject>, depth: Int) {
            if (depth > 60 || !seen.add(ref.number) || found.size > MAX_PAGES) return
            val node = resolve(ref) as? PdfDict ?: return
            val own = inherited + node.entries.filterKeys { it in INHERITED }
            val kids = resolve(node["Kids"]) as? PdfArray
            if (kids != null && (node["Type"] as? PdfName)?.value != "Page") {
                pageTreeNodes += ref.number
                kids.items.forEach { if (it is PdfRef) visit(it, own, depth + 1) }
            } else {
                found += PdfPage(ref, PdfDict(own + node.entries))
            }
        }
        visit(root, emptyMap(), 0)
        return found
    }

    companion object {
        private const val COPY = 64 * 1024
        private const val MAX_STRUCTURE = 64 * 1024 * 1024
        private const val MAX_OBJECTS = 8_388_608L
        private const val MAX_PAGES = 50_000
        private val INHERITED = setOf("Resources", "MediaBox", "CropBox", "Rotate")
        private val TRAILER_KEYS = setOf("Root", "Info", "ID", "Encrypt")

        fun inflate(bytes: ByteArray, limit: Int): ByteArray {
            val inflater = Inflater()
            try {
                inflater.setInput(bytes)
                var out = ByteArray((bytes.size.toLong() * 4).coerceIn(1024L, limit.toLong()).toInt())
                var size = 0
                while (!inflater.finished()) {
                    if (size == out.size) {
                        if (size >= limit) throw PdfDamagedException("stream too large")
                        out = out.copyOf(minOf(out.size * 2L, limit.toLong()).toInt())
                    }
                    val count = try {
                        inflater.inflate(out, size, out.size - size)
                    } catch (problem: DataFormatException) {
                        if (size == 0) throw PdfDamagedException("bad compressed data")
                        break // Keep what decoded before the damage.
                    }
                    if (count == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
                    size += count
                }
                return out.copyOf(size)
            } finally {
                inflater.end()
            }
        }
    }
}

internal fun InputStream.readAtMost(limit: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(64 * 1024)
    while (true) {
        val count = read(buffer)
        if (count < 0) return out.toByteArray()
        if (out.size() + count > limit) throw PdfDamagedException("stream too large")
        out.write(buffer, 0, count)
    }
}

internal fun PdfDict.int(key: String): Int? = (this[key] as? PdfNumber)?.long?.toInt()
internal fun PdfDict.bytes(key: String): ByteArray =
    (this[key] as? PdfString)?.bytes ?: throw PdfDamagedException("missing $key")

internal object PngPredictor {
    fun undo(bytes: ByteArray, predictor: Int, colors: Int, bits: Int, columns: Int): ByteArray {
        if (predictor <= 1) return bytes
        if (colors !in 1..32 || bits !in 1..16 || columns < 1) throw PdfDamagedException("bad predictor")
        val pixel = maxOf(1, colors * bits / 8)
        val row = ((colors.toLong() * bits * columns + 7) / 8).toInt()
        if (predictor == 2) {
            if (bits == 8) {
                for (start in bytes.indices step row) {
                    for (i in start + pixel until minOf(start + row, bytes.size)) {
                        bytes[i] = (bytes[i] + bytes[i - pixel]).toByte()
                    }
                }
                return bytes
            }
            throw PdfDamagedException("unsupported predictor")
        }
        val rows = (bytes.size + row) / (row + 1)
        val out = ByteArray(rows * row)
        for (y in 0 until rows) {
            val from = y * (row + 1)
            val to = y * row
            val filter = bytes[from].toInt()
            for (x in 0 until minOf(row, bytes.size - from - 1)) {
                val left = if (x >= pixel) out[to + x - pixel].toInt() and 0xFF else 0
                val up = if (y > 0) out[to + x - row].toInt() and 0xFF else 0
                val corner = if (x >= pixel && y > 0) out[to + x - row - pixel].toInt() and 0xFF else 0
                val add = when (filter) {
                    1 -> left
                    2 -> up
                    3 -> (left + up) / 2
                    4 -> {
                        val p = left + up - corner
                        val a = kotlin.math.abs(p - left)
                        val b = kotlin.math.abs(p - up)
                        val c = kotlin.math.abs(p - corner)
                        if (a <= b && a <= c) left else if (b <= c) up else corner
                    }
                    else -> 0
                }
                out[to + x] = (bytes[from + 1 + x] + add).toByte()
            }
        }
        return out
    }
}

/** The two filters that wrap binary data in printable text. Many report generators add them around pictures. */
internal object AsciiFilters {

    fun base85(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(bytes.size / 5 * 4 + 4)
        var value = 0L
        var held = 0
        for (byte in bytes) {
            val c = byte.toInt() and 0xFF
            when {
                c == '~'.code -> break
                c <= ' '.code -> continue
                c == 'z'.code && held == 0 -> repeat(4) { out.write(0) }
                c < '!'.code || c > 'u'.code -> throw PdfDamagedException("bad base 85 data")
                else -> {
                    value = value * 85 + (c - '!'.code)
                    if (++held == 5) {
                        for (shift in 24 downTo 0 step 8) out.write((value shr shift).toInt())
                        value = 0
                        held = 0
                    }
                }
            }
        }
        // A short last group of n characters stands for n - 1 bytes.
        if (held > 1) {
            repeat(5 - held) { value = value * 85 + 84 }
            for (index in 0 until held - 1) out.write((value shr (24 - index * 8)).toInt())
        }
        return out.toByteArray()
    }

    fun hex(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(bytes.size / 2 + 1)
        var high = -1
        for (byte in bytes) {
            val c = byte.toInt() and 0xFF
            if (c == '>'.code) break
            if (c <= ' '.code) continue
            val digit = Character.digit(c, 16)
            if (digit < 0) throw PdfDamagedException("bad hexadecimal data")
            if (high < 0) high = digit else { out.write(high * 16 + digit); high = -1 }
        }
        if (high >= 0) out.write(high * 16)
        return out.toByteArray()
    }
}
