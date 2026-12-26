package dev.dheeraj.pocket.download.engine

/**
 * Sparse read-only view of bytes already fetched for the format picker. A missing range is an
 * end-of-input signal, never a reason to fetch the rest of a movie or allocate a file-sized buffer.
 */
internal class MovieProbe(
    val size: Long,
    private val prefix: ByteArray,
    private val tailAt: Long?,
    private val tail: ByteArray?,
) {
    fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
        if (count == 0) return 0
        if (position !in 0 until size) return -1
        val source: ByteArray
        val start: Int
        if (position < prefix.size) {
            source = prefix
            start = position.toInt()
        } else if (tailAt != null && tailAt >= 0 && position >= tailAt && tail != null && position - tailAt < tail.size) {
            source = tail
            start = (position - tailAt).toInt()
        } else return -1
        val length = minOf(count.toLong(), size - position, (source.size - start).toLong()).toInt()
        source.copyInto(buffer, offset, start, start + length)
        return length
    }

    companion object {
        // At most six pairs of 128 KiB reads. Match by identity so reused links cannot show an old clip.
        private val recent = ArrayDeque<Pair<Plan.File, MovieProbe>>()

        @Synchronized
        fun remember(plan: Plan.File, sample: MovieProbe) {
            if (recent.size == 6) recent.removeFirst()
            recent.addLast(plan to sample)
        }

        @Synchronized
        fun forItem(item: MediaItem): MovieProbe? = item.qualities.asReversed().firstNotNullOfOrNull { quality ->
            recent.lastOrNull { it.first === quality.plan }?.second
        }
    }
}
