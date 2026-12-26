package dev.dheeraj.pocket.download.engine

import java.io.File
import java.io.RandomAccessFile

/** Reads just enough of an MP4 to label it. Tolerates input that stops halfway through the header. */
internal object Mp4 {
    class Info(
        val width: Int?, val height: Int?, val video: Codec?, val audio: Codec?, val seconds: Double?,
    )

    /** Header found in the bytes read so far, or the offset where it starts further into the file. */
    class Lookup(val info: Info?, val headerAt: Long?)

    fun look(head: ByteArray): Lookup {
        var at = 0L
        while (at + 8 <= head.size) {
            val box = boxAt(head, at.toInt(), head.size) ?: break
            if (box.type == "moov") return Lookup(read(head, box), null)
            if (box.size <= 0) return Lookup(null, null)
            at += box.size
        }
        return Lookup(null, at.takeIf { it >= head.size })
    }

    /** Parses bytes that start at the header box itself. */
    fun header(bytes: ByteArray): Info? =
        boxAt(bytes, 0, bytes.size)?.takeIf { it.type == "moov" }?.let { read(bytes, it) }

    /** True for DASH and HLS fragments, which many gallery apps can't seek. */
    fun isFragmented(file: File): Boolean = RandomAccessFile(file, "r").use { input ->
        val head = ByteArray(16)
        var at = 0L
        while (at + 8 <= input.length()) {
            input.seek(at)
            val count = input.read(head)
            val box = boxAt(head, 0, count) ?: return false
            if (box.type == "moof" || box.type == "sidx") return true
            if (box.size <= 0 || box.type == "mdat") return false
            at += box.size
        }
        false
    }

    private class Box(val type: String, val body: Int, val end: Int, val size: Long)

    private fun boxAt(data: ByteArray, at: Int, limit: Int): Box? {
        if (at < 0 || at + 8 > limit) return null
        val type = String(data, at + 4, 4, Charsets.ISO_8859_1)
        if (!type.all { it.code in 32..126 || it.code == 0xA9 }) return null
        val short = u32(data, at)
        val long = short == 1L && at + 16 <= limit
        val size = when {
            long -> u32(data, at + 8) shl 32 or u32(data, at + 12)
            short == 0L -> Long.MAX_VALUE - at
            short < 8 -> return null
            else -> short
        }
        val end = if (size < 0 || at + size > limit) limit else (at + size).toInt()
        return Box(type, at + if (long) 16 else 8, end, size)
    }

    private fun children(data: ByteArray, parent: Box): Sequence<Box> = sequence {
        var at = parent.body
        while (true) {
            val box = boxAt(data, at, parent.end) ?: break
            yield(box)
            if (box.end >= parent.end) break
            at = box.end
        }
    }

    private fun read(data: ByteArray, moov: Box): Info {
        var width: Int? = null
        var height: Int? = null
        var video: Codec? = null
        var audio: Codec? = null
        var seconds: Double? = null
        for (box in children(data, moov)) {
            if (box.type == "mvhd") seconds = duration(data, box)
            if (box.type != "trak") continue
            val size = children(data, box).firstOrNull { it.type == "tkhd" }?.let { dimensions(data, it) }
            val media = children(data, box).firstOrNull { it.type == "mdia" } ?: continue
            val codec = children(data, media).firstOrNull { it.type == "minf" }
                ?.let { minf -> children(data, minf).firstOrNull { it.type == "stbl" } }
                ?.let { stbl -> children(data, stbl).firstOrNull { it.type == "stsd" } }
                ?.takeIf { it.body + 16 <= data.size }
                ?.let { Codec.of(String(data, it.body + 12, 4, Charsets.ISO_8859_1)) }
            if (codec?.isVideo == true || size != null) {
                video = video ?: codec
                width = width ?: size?.first
                height = height ?: size?.second
            } else if (codec != null) {
                audio = audio ?: codec
            }
        }
        return Info(width, height, video, audio, seconds)
    }

    private fun duration(data: ByteArray, mvhd: Box): Double? {
        val long = data.getOrNull(mvhd.body)?.toInt() == 1
        val scaleAt = mvhd.body + if (long) 20 else 12
        if (scaleAt + (if (long) 12 else 8) > mvhd.end) return null
        val scale = u32(data, scaleAt)
        val ticks = if (long) u32(data, scaleAt + 4) shl 32 or u32(data, scaleAt + 8) else u32(data, scaleAt + 4)
        if (scale == 0L || ticks <= 0 || ticks == 0xFFFFFFFFL) return null
        return ticks.toDouble() / scale
    }

    private fun dimensions(data: ByteArray, tkhd: Box): Pair<Int, Int>? {
        val at = tkhd.body + if (data.getOrNull(tkhd.body)?.toInt() == 1) 88 else 76
        if (at + 8 > tkhd.end) return null
        val width = (u32(data, at) shr 16).toInt()
        val height = (u32(data, at + 4) shr 16).toInt()
        return if (width > 0 && height > 0) width to height else null
    }

    private fun u32(data: ByteArray, at: Int): Long =
        (data[at].toLong() and 0xFF shl 24) or (data[at + 1].toLong() and 0xFF shl 16) or
            (data[at + 2].toLong() and 0xFF shl 8) or (data[at + 3].toLong() and 0xFF)
}
