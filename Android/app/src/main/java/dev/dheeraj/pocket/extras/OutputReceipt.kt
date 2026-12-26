package dev.dheeraj.pocket.extras

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/**
 * Keep only a random workspace id in Android's saved state. A long PDF can create thousands
 * of output files. Their names and sizes belong on disk, outside the share provider.
 */
internal object OutputReceipt {
    private const val VERSION = 1

    fun write(receipt: File, root: File, output: Output, shared: Boolean) {
        receipt.parentFile?.mkdirs()
        val base = root.canonicalFile
        DataOutputStream(receipt.outputStream().buffered()).use { stream ->
            stream.writeInt(VERSION)
            stream.writeBoolean(shared)
            stream.writeLong(output.before ?: -1)
            stream.writeUTF(output.note.orEmpty())
            stream.writeInt(output.files.size)
            for (file in output.files) {
                val path = file.file.canonicalFile
                require(path.startsWith(base) && file.size > 0 && path.length() == file.size)
                stream.writeUTF(path.relativeTo(base).path)
                stream.writeLong(file.size)
                stream.writeUTF(file.name)
                stream.writeUTF(file.mime)
                stream.writeUTF(file.detail)
                stream.writeInt(file.page)
                stream.writeBoolean(file.exactSize)
            }
        }
    }

    /** Validate the entire set before asking Android to create even the first destination. */
    fun read(receipt: File, root: File): Pair<Output, Boolean> {
        val base = root.canonicalFile
        return DataInputStream(receipt.inputStream().buffered()).use { stream ->
            require(stream.readInt() == VERSION)
            val shared = stream.readBoolean()
            val before = stream.readLong().takeIf { it >= 0 }
            val note = stream.readUTF().takeIf(String::isNotEmpty)
            val count = stream.readInt()
            require(count in 1..50_001)
            val files = List(count) {
                val path = File(base, stream.readUTF()).canonicalFile
                val length = stream.readLong()
                require(path.startsWith(base) && path.isFile && length > 0 && path.length() == length)
                OutputFile(path, stream.readUTF(), stream.readUTF(), stream.readUTF(), stream.readInt(), stream.readBoolean())
            }
            require(stream.read() == -1)
            Output(files, before, note) to shared
        }
    }
}
