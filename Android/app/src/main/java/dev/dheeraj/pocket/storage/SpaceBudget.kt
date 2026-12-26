package dev.dheeraj.pocket.storage

import java.io.Closeable
import java.io.File
import java.nio.file.Files
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class SpaceFull : Exception("Pocket’s temporary storage limit was reached.")

internal data class SpaceUsage(val managed: Long, val privateBytes: Long, val available: Long)

/**
 * Only private, reproducible files are eviction candidates. Everything else, including edit
 * sessions, counts against admission but is never removed. Never follow filesystem links.
 * Measurements and reservations share a lock so parallel writers cannot spend the same space.
 */
internal class SpaceBudget(
    private val cache: File,
    private val backupExcluded: File,
    private val protectedRoots: List<File>,
    private val databases: File,
    private val started: Long,
    private val downloadActive: (String) -> Boolean = { false },
    private val target: Long = TARGET,
    private val ceiling: Long = CEILING,
    private val indexReserve: Long = INDEX_RESERVE,
    private val buffer: Long = BUFFER,
) {
    private val downloads = File(backupExcluded, "downloads")
    private val leases = mutableMapOf<File, Work>()
    private data class Candidate(val file: File, val bytes: Long, val modified: Long, val expired: Boolean)

    @Synchronized
    fun open(path: File): Work {
        check(path !in leases)
        return Work(this, path).also { leases[path] = it }
    }

    /** Propagates to nested fetches, parallel segment jobs and muxers with their coroutine. */
    class Work internal constructor(private val budget: SpaceBudget, internal val path: File) :
        AbstractCoroutineContextElement(Key), Closeable {
        companion object Key : CoroutineContext.Key<Work>
        internal var reserved = 0L
        private var used = 0L

        /** Reconcile resumable data, truncation and temporary files at each stage boundary. */
        @Synchronized
        fun prepare(expected: Long = 0): Long {
            used = size(path)
            return budget.grow(this, maxOf(used, expected))
        }

        @Synchronized
        fun beforeWrite(bytes: Long) {
            if (bytes < 0 || bytes > Long.MAX_VALUE - used) throw SpaceFull()
            if (used + bytes > reserved) budget.grow(this, used + bytes)
            used += bytes
        }

        @Synchronized
        fun released(bytes: Long) { used = (used - bytes).coerceAtLeast(0) }

        /** An external downloader owns its file descriptors. Check actual growth as it runs. */
        @Synchronized
        fun checkExternal() {
            used = size(path)
            if (used > reserved) budget.grow(this, used)
        }

        override fun close() = synchronized(budget) { budget.leases.remove(path, this); Unit }
    }

    @Synchronized
    private fun grow(work: Work, need: Long): Long {
        check(leases[work.path] === work)
        if (need > target) throw SpaceFull()
        val current = size(work.path)
        val base = maxOf(current, work.reserved)
        val extra = (need - base).coerceAtLeast(0)
        val room = collect(extra).available
        if (room < extra) throw SpaceFull()
        // A stage transition should not accumulate a new block against an unused reservation.
        val block = (need - base + BLOCK).coerceIn(0L, BLOCK)
        work.reserved = base + minOf(room, maxOf(extra, block))
        return base + room
    }

    @Synchronized
    fun collect(required: Long = 0, now: Long = System.currentTimeMillis()): SpaceUsage {
        val candidates = mutableListOf<Candidate>()
        fun visit(file: File): Long {
            if (Files.isSymbolicLink(file.toPath())) return 0
            val working = file in leases
            val partial = file.parentFile == downloads && JOB.matches(file.name)
            if (partial && !working && !downloadActive(file.name)) {
                val length = size(file)
                val time = maxOf(file.lastModified(), file.listFiles()?.maxOfOrNull { it.lastModified() } ?: 0)
                candidates += Candidate(file, length, time, time < now - WEEK)
                return length
            }
            if (file.isDirectory) return file.listFiles()?.sumOf { visit(it) } ?: 0L
            val length = file.length()
            if (!working && (length > 0 || file.exists()) && file.toPath().startsWith(cache.toPath())) {
                val relative = file.relativeTo(cache).invariantSeparatorsPath
                val time = file.lastModified()
                val abandoned = time in 1 until minOf(started, now - DAY) && (
                    relative == "sift-download.part" || relative == "verified-update/download.part" ||
                        TEMPORARY.matches(relative) ||
                        relative.startsWith("sift-packs/") && relative.endsWith(".part"))
                val replaceable = relative.startsWith("sift-packs/") && !relative.endsWith(".part") ||
                    relative.startsWith("yt-dlp/") && time < started
                if (abandoned || replaceable) candidates += Candidate(file, length, time, abandoned)
            }
            return length
        }
        val index = size(databases)
        val other = protectedRoots.sumOf(::size)
        var managed = visit(cache) + visit(backupExcluded) + index
        val promised = leases.values.sumOf { (it.reserved - size(it.path)).coerceAtLeast(0) }
        val reserve = (indexReserve - index).coerceAtLeast(0) + promised + buffer
        var free = cache.usableSpace
        fun available() = minOf(target - managed - reserve, ceiling - managed - other - promised - buffer,
            free - promised - buffer)
        for (item in candidates.sortedBy { it.modified }) {
            if (!item.expired && available() >= required) continue
            val file = item.file
            if (file in leases || file.parentFile == downloads && downloadActive(file.name)) continue
            if (file.lastModified() > item.modified || size(file) != item.bytes) continue
            if (removePrivate(file)) {
                managed -= item.bytes
                free += item.bytes
            }
        }
        return SpaceUsage(managed, managed + other, available())
    }

    companion object {
        const val TARGET = 3_000_000_000L
        const val CEILING = 5_000_000_000L
        const val INDEX_RESERVE = 256_000_000L
        private const val BUFFER = 72_000_000L // Room for a full album cache and muxer metadata.
        private const val BLOCK = 32_000_000L
        private const val DAY = 86_400_000L
        private const val WEEK = 7 * DAY
        private val TEMPORARY = Regex(
            """(?:ready-input/input-[0-9]+[.][a-zA-Z0-9]+|video-work/(?:video[0-9]+[.](?:jpg|mp4|m4a|webm)|probe[0-9]+[.]tmp))"""
        )
        private val JOB = Regex("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}")

        private fun size(file: File): Long = when {
            Files.isSymbolicLink(file.toPath()) -> 0
            file.isDirectory -> file.listFiles()?.sumOf(::size) ?: 0L
            else -> file.length()
        }

        private fun removePrivate(file: File): Boolean {
            if (Files.isSymbolicLink(file.toPath())) return false
            if (file.isDirectory && file.listFiles()?.all(::removePrivate) != true) return false
            return file.delete()
        }
    }
}
