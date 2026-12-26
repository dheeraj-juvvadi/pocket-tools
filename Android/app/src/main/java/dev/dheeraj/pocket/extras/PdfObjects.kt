package dev.dheeraj.pocket.extras

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile

/** A failure whose message is written for the person using the tool. */
internal open class ToolException(message: String, cause: Throwable? = null) : Exception(message, cause)

internal class PdfDamagedException(detail: String) :
    ToolException("This PDF is damaged and Pocket couldn't read it.", IOException(detail))

/** The PDF needs a password, or a different one. */
internal class PdfLockedException(val reason: Reason) : ToolException(reason.message) {
    enum class Reason(val message: String) {
        Needed("This PDF needs a password."),
        Wrong("That password doesn't open this PDF."),
        OwnerOnly("The owner limited what can be done with this PDF. Enter the owner password to continue."),
    }
}

internal sealed interface PdfObject

internal data object PdfNull : PdfObject

internal data class PdfBool(val value: Boolean) : PdfObject

/** Numbers keep their original spelling so copying never changes precision. */
internal data class PdfNumber(val text: String) : PdfObject {
    constructor(value: Int) : this(value.toString())

    val int: Int get() = double.toInt()
    val long: Long get() = text.toLongOrNull() ?: double.toLong()
    val double: Double get() = text.toDoubleOrNull() ?: 0.0
}

internal data class PdfName(val value: String) : PdfObject

/** Holds decoded, and for encrypted files decrypted, string bytes. */
internal class PdfString(val bytes: ByteArray) : PdfObject

internal data class PdfRef(val number: Int, val generation: Int = 0) : PdfObject

internal class PdfArray(val items: List<PdfObject>) : PdfObject {
    constructor(vararg items: PdfObject) : this(items.toList())
}

internal class PdfDict(val entries: Map<String, PdfObject>) : PdfObject {
    constructor(vararg entries: Pair<String, PdfObject>) : this(linkedMapOf(*entries))

    operator fun get(key: String): PdfObject? = entries[key]
    operator fun plus(more: Map<String, PdfObject>) = PdfDict(entries + more)
    operator fun minus(keys: Set<String>) = PdfDict(entries - keys)
}

/** A stream left in the source file. [offset] and [length] cover the stored, possibly encrypted, bytes. */
internal class PdfStream(
    val dict: PdfDict,
    val offset: Long,
    val length: Long,
    val owner: PdfRef,
) : PdfObject

internal interface ByteSource {
    val size: Long
    /** The unsigned byte at [position], or -1 past either end. */
    fun at(position: Long): Int
}

internal class MemorySource(private val bytes: ByteArray) : ByteSource {
    override val size: Long get() = bytes.size.toLong()
    override fun at(position: Long): Int =
        if (position in 0 until size) bytes[position.toInt()].toInt() and 0xFF else -1
}

/** Reads a file through a small set of cached blocks, so memory use does not follow file size. */
internal class FileSource(file: File) : ByteSource, Closeable {
    private val input = RandomAccessFile(file, "r")
    override val size: Long = input.length()

    private val blocks = object : LinkedHashMap<Long, ByteArray>(CACHED, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>) = size > CACHED
    }
    private var currentIndex = -1L
    private var current = ByteArray(0)

    override fun at(position: Long): Int {
        if (position !in 0 until size) return -1
        val index = position / BLOCK
        if (index != currentIndex) {
            current = blocks.getOrPut(index) {
                val start = index * BLOCK
                ByteArray(minOf(BLOCK.toLong(), size - start).toInt()).also { read(start, it, it.size) }
            }
            currentIndex = index
        }
        return current[(position % BLOCK).toInt()].toInt() and 0xFF
    }

    fun read(position: Long, into: ByteArray, count: Int) {
        input.seek(position)
        input.readFully(into, 0, count)
    }

    override fun close() = input.close()

    private companion object {
        const val BLOCK = 32 * 1024
        const val CACHED = 16
    }
}

/** Reads PDF tokens and objects from [source], starting at [position]. */
internal class PdfLexer(private val source: ByteSource, var position: Long = 0) {

    fun peek(): Int = source.at(position)

    fun skipSpace() {
        while (true) {
            val c = peek()
            when {
                c == '%'.code -> while (peek() != -1 && peek() != '\n'.code && peek() != '\r'.code) position++
                isSpace(c) -> position++
                else -> return
            }
        }
    }

    /** Reads a bare word such as `obj`, `xref` or `true`. */
    fun word(): String {
        skipSpace()
        val text = StringBuilder()
        while (isRegular(peek()) && text.length < 64) text.append(source.at(position++).toChar())
        return text.toString()
    }

    fun expectWord(expected: String): Boolean {
        val start = position
        if (word() == expected) return true
        position = start
        return false
    }

    /** Reads an unsigned whole number, or returns null and stays in place. */
    fun wholeNumber(): Long? {
        skipSpace()
        val start = position
        var value = 0L
        while (peek() in '0'.code..'9'.code) {
            if (position - start >= 18) { position = start; return null }
            value = value * 10 + (source.at(position++) - '0'.code)
        }
        if (position == start) return null
        return value
    }

    fun parse(depth: Int = 0): PdfObject {
        if (depth > MAX_DEPTH) throw PdfDamagedException("nesting too deep")
        skipSpace()
        val c = peek()
        return when {
            c == -1 -> throw PdfDamagedException("unexpected end")
            c == '/'.code -> name()
            c == '('.code -> literalString()
            c == '<'.code && source.at(position + 1) == '<'.code -> dictionary(depth)
            c == '<'.code -> hexString()
            c == '['.code -> array(depth)
            c in '0'.code..'9'.code -> numberOrRef()
            c == '+'.code || c == '-'.code || c == '.'.code -> number()
            isRegular(c) -> when (val word = word()) {
                "true" -> PdfBool(true)
                "false" -> PdfBool(false)
                "null" -> PdfNull
                else -> throw PdfDamagedException("unexpected word $word at $position")
            }
            else -> throw PdfDamagedException("unexpected byte $c at $position")
        }
    }

    private fun number(): PdfNumber {
        val text = StringBuilder()
        while (isRegular(peek())) text.append(source.at(position++).toChar())
        val value = text.toString()
        if (value.toDoubleOrNull() != null && value.all { it in '0'..'9' || it in "+-." }) return PdfNumber(value)
        // Some writers emit numbers such as "--5" or "12.-3". Keep the readable part.
        val lead = Regex("^[+-]*(\\d*\\.?\\d*)").find(value)?.groupValues?.get(1).orEmpty()
        val number = lead.toDoubleOrNull() ?: return PdfNumber("0")
        return PdfNumber((if (value.startsWith("-")) "-" else "") + number.toBigDecimal().toPlainString())
    }

    private fun numberOrRef(): PdfObject {
        val start = position
        val number = wholeNumber()
        if (number != null && isSpace(peek())) {
            val generation = wholeNumber()
            if (generation != null && isSpace(peek())) {
                skipSpace()
                if (peek() == 'R'.code && !isRegular(source.at(position + 1))) {
                    position++
                    if (number > Int.MAX_VALUE || generation > 65535) return PdfNull
                    return PdfRef(number.toInt(), generation.toInt())
                }
            }
        }
        position = start
        return number()
    }

    private fun name(): PdfName {
        position++
        val text = StringBuilder()
        while (isRegular(peek())) {
            val c = source.at(position++)
            val high = hexValue(source.at(position))
            val low = hexValue(source.at(position + 1))
            if (c == '#'.code && high >= 0 && low >= 0) {
                text.append((high * 16 + low).toChar())
                position += 2
            } else {
                text.append(c.toChar())
            }
        }
        return PdfName(text.toString())
    }

    private fun literalString(): PdfString {
        position++
        val out = ByteArrayOutputStream()
        var nesting = 1
        while (true) {
            when (val c = source.at(position++)) {
                -1 -> throw PdfDamagedException("unterminated string")
                '('.code -> { nesting++; out.write(c) }
                ')'.code -> { if (--nesting == 0) return PdfString(out.toByteArray()); out.write(c) }
                '\r'.code -> { if (peek() == '\n'.code) position++; out.write('\n'.code) }
                '\\'.code -> escape(out)
                else -> out.write(c)
            }
        }
    }

    private fun escape(out: ByteArrayOutputStream) {
        when (val c = source.at(position++)) {
            'n'.code -> out.write('\n'.code)
            'r'.code -> out.write('\r'.code)
            't'.code -> out.write('\t'.code)
            'b'.code -> out.write('\b'.code)
            'f'.code -> out.write(0x0C)
            '\r'.code -> if (peek() == '\n'.code) position++
            '\n'.code -> Unit
            in '0'.code..'7'.code -> {
                var value = c - '0'.code
                repeat(2) {
                    if (peek() in '0'.code..'7'.code) value = value * 8 + (source.at(position++) - '0'.code)
                }
                out.write(value and 0xFF)
            }
            -1 -> throw PdfDamagedException("unterminated string")
            else -> out.write(c)
        }
    }

    private fun hexString(): PdfString {
        position++
        val out = ByteArrayOutputStream()
        var pending = -1
        while (true) {
            val c = source.at(position++)
            if (c == -1) throw PdfDamagedException("unterminated hex string")
            if (c == '>'.code) break
            val value = hexValue(c)
            if (value < 0) continue
            if (pending < 0) pending = value else { out.write(pending * 16 + value); pending = -1 }
        }
        if (pending >= 0) out.write(pending * 16)
        return PdfString(out.toByteArray())
    }

    private fun array(depth: Int): PdfArray {
        position++
        val items = ArrayList<PdfObject>()
        while (true) {
            skipSpace()
            if (peek() == ']'.code) { position++; return PdfArray(items) }
            items += parse(depth + 1)
        }
    }

    private fun dictionary(depth: Int): PdfDict {
        position += 2
        val entries = LinkedHashMap<String, PdfObject>()
        while (true) {
            skipSpace()
            when (peek()) {
                '>'.code -> {
                    position++
                    if (peek() == '>'.code) position++
                    return PdfDict(entries)
                }
                '/'.code -> {
                    val key = name().value
                    skipSpace()
                    entries[key] = if (peek() == '>'.code) PdfNull else parse(depth + 1)
                }
                -1 -> throw PdfDamagedException("unterminated dictionary")
                else -> parse(depth + 1) // A stray value. Skip it, as other readers do.
            }
        }
    }

    companion object {
        private const val MAX_DEPTH = 120

        fun isSpace(c: Int) = c == 32 || c == 10 || c == 13 || c == 9 || c == 12 || c == 0
        private fun isDelimiter(c: Int) = c >= 0 && "()<>[]{}/%".indexOf(c.toChar()) >= 0
        fun isRegular(c: Int) = c > 0 && !isSpace(c) && !isDelimiter(c)

        fun hexValue(c: Int) = when (c) {
            in '0'.code..'9'.code -> c - '0'.code
            in 'a'.code..'f'.code -> c - 'a'.code + 10
            in 'A'.code..'F'.code -> c - 'A'.code + 10
            else -> -1
        }
    }
}

/** Writes any object except a stream body. */
internal fun OutputStream.writeObject(value: PdfObject) {
    when (value) {
        PdfNull -> ascii("null")
        is PdfBool -> ascii(value.value.toString())
        is PdfNumber -> ascii(value.text)
        is PdfRef -> ascii("${value.number} ${value.generation} R")
        is PdfName -> {
            write('/'.code)
            for (c in value.value) {
                if (c.code in 33..126 && c != '#' && PdfLexer.isRegular(c.code)) write(c.code)
                else ascii("#%02X".format(c.code and 0xFF))
            }
        }
        is PdfString -> {
            write('('.code)
            for (byte in value.bytes) {
                when (val c = byte.toInt() and 0xFF) {
                    '('.code, ')'.code, '\\'.code -> { write('\\'.code); write(c) }
                    '\r'.code -> ascii("\\r")
                    '\n'.code -> ascii("\\n")
                    else -> write(c)
                }
            }
            write(')'.code)
        }
        is PdfArray -> {
            write('['.code)
            value.items.forEachIndexed { index, item ->
                if (index > 0) write(' '.code)
                writeObject(item)
            }
            write(']'.code)
        }
        is PdfDict -> {
            ascii("<<")
            for ((key, item) in value.entries) {
                writeObject(PdfName(key))
                write(' '.code)
                writeObject(item)
            }
            ascii(">>")
        }
        is PdfStream -> error("streams are written by PdfWriter")
    }
}

internal fun OutputStream.ascii(text: String) = write(text.toByteArray(Charsets.ISO_8859_1))
