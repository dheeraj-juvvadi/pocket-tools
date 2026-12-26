package dev.dheeraj.pocket.download.engine

import dev.dheeraj.pocket.download.engine.TransferProgress.Stage
import dev.dheeraj.pocket.storage.SpaceBudget
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** Turns a chosen quality into one finished media file inside a private folder. */
internal class Transfer(
    private val http: Http,
    private val files: FileFetcher,
    private val pieces: PieceFetcher,
    private val ytDlp: YtDlp?,
    private val muxer: Muxer,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Tracks(val video: File?, val audio: File?)

    suspend fun run(quality: Quality, folder: File, report: (TransferProgress) -> Unit): File {
        requireSpace(quality, folder)
        val plan = quality.plan
        val parts = when (plan) {
            is Plan.File -> 1
            is Plan.Hls -> listOfNotNull(plan.video, plan.audio).size
            is Plan.Dash -> listOfNotNull(plan.video, plan.audio).size
            is Plan.Site -> plan.formats.size
        }
        val work = currentCoroutineContext()[SpaceBudget.Work]
        val limit = work?.prepare(if (parts > 1) quality.workingBytes else quality.downloadBytes ?: 0L)
        val tally = Tally(quality.downloadBytes, parts, clock, report)
        val soundOnly = quality.kind == Quality.Kind.AUDIO
        val tracks = when (plan) {
            is Plan.File -> {
                val file = File(folder, "file")
                files.fetch(plan.url, plan.referer, file) { done, total -> tally.update("file", done, total) }
                if (soundOnly) Tracks(null, file) else Tracks(file, null)
            }
            is Plan.Hls -> segmented(folder, plan.referer, tally, hls(plan.video, plan.referer), hls(plan.audio, plan.referer))
            is Plan.Dash -> {
                val tracks = Dash.parse(http.text(plan.manifest, plan.referer), plan.manifest).tracks
                fun find(id: String?) = id?.let {
                    tracks.firstOrNull { track -> track.id == it }?.pieces ?: throw EngineException(EngineError.NOT_FOUND)
                }
                segmented(folder, plan.referer, tally, find(plan.video), find(plan.audio))
            }
            is Plan.Site -> site(plan, quality.bytes != null, folder, tally, limit).let { if (soundOnly) Tracks(null, it.video) else it }
        }
        report(TransferProgress(Stage.PROCESSING))
        return finish(tracks, quality, folder) { report(TransferProgress(Stage.PROCESSING, it)) }
            .also { work?.checkExternal() }
    }

    private suspend fun hls(url: String?, referer: String?): List<Piece>? =
        url?.let { Hls.media(http.text(it, referer), it).pieces }

    private suspend fun segmented(
        folder: File, referer: String?, tally: Tally, video: List<Piece>?, audio: List<Piece>?,
    ): Tracks = coroutineScope {
        fun start(name: String, source: List<Piece>?) = source?.let {
            val target = File(folder, name)
            async {
                pieces.fetch(it, referer, target) { done, total -> tally.update(name, done, total) }
                target
            }
        }
        val first = start("video", video)
        val second = start("audio", audio)
        Tracks(first?.await(), second?.await())
    }

    private suspend fun site(plan: Plan.Site, sized: Boolean, folder: File, tally: Tally, limit: Long?): Tracks = coroutineScope {
        val saved = ConcurrentHashMap<String, File>()
        val runner = ytDlp ?: throw EngineException(EngineError.NEEDS_FULL_EDITION)
        val work = currentCoroutineContext()[SpaceBudget.Work]
        val monitor = work?.let {
            launch {
                while (true) {
                    delay(200)
                    it.checkExternal()
                }
            }
        }
        val args = SiteExtractor.downloadArguments(plan, folder, limit)
        val result = try {
            runner.run(args) { line ->
                if (line.startsWith(SiteExtractor.PROGRESS)) {
                    val fields = line.removePrefix(SiteExtractor.PROGRESS).split('|', limit = 4)
                    fun bytes(index: Int) = fields.getOrNull(index)?.toDoubleOrNull()?.toLong()?.takeIf { it > 0 }
                    val done = bytes(0) ?: 0
                    // yt-dlp first guesses from a stream's tiny header, so a known size or more data is better.
                    tally.update(fields.last(), done, bytes(1) ?: bytes(2).takeIf { !sized && done >= TRUSTED_BYTES })
                } else if (line.startsWith(SiteExtractor.SAVED)) {
                    val fields = line.removePrefix(SiteExtractor.SAVED).split('|', limit = 2)
                    if (fields.size == 2) saved[fields[0]] = File(fields[1])
                }
            }
        } finally {
            monitor?.cancel()
        }
        work?.checkExternal()
        if (!result.succeeded) throw EngineException(SiteExtractor.errorOf(result.errors), "yt-dlp failed")
        // Only files produced in this job may be renamed or discarded during remuxing.
        val root = folder.canonicalFile
        val files = plan.formats.map { format ->
            saved[format]?.takeIf { it.isFile && it.canonicalFile.parentFile == root &&
                !java.nio.file.Files.isSymbolicLink(it.toPath()) }
                ?: throw EngineException(EngineError.UNKNOWN, "No output in the job folder")
        }
        Tracks(files.first(), files.getOrNull(1))
    }

    private suspend fun finish(tracks: Tracks, quality: Quality, folder: File, progress: (Float) -> Unit): File {
        if (tracks.video != null && tracks.audio != null) {
            return muxer.combine(tracks.video, tracks.audio, folder, progress).also {
                tracks.video.delete()
                tracks.audio.delete()
            }
        }
        val single = tracks.video ?: tracks.audio ?: throw EngineException(EngineError.UNKNOWN, "No output")
        if ((quality.plan as? Plan.File)?.extractAudio == true) {
            // Never hand back a video named .m4a if the server changed the file or remuxing failed.
            return muxer.combine(null, single, folder, progress).also {
                if (single.delete()) File(single.path + ".meta").delete()
            }
        }
        val container = MediaTypes.sniff(single.inputStream().use { input -> ByteArray(1024).let { it.copyOf(maxOf(0, input.read(it))) } })
        // Transport streams and fragments play in few gallery apps, so they are rewrapped into a plain file.
        val loose = container == "ts" || container == "mp4" && Mp4.isFragmented(single) || container == "aac" && quality.plan !is Plan.File
        if (loose) {
            try {
                return muxer.combine(tracks.video, tracks.audio, folder, progress).also { single.delete() }
            } catch (e: EngineException) {
                // The original still plays in most video players, which beats losing the download.
                if (e.error != EngineError.COMBINE_FAILED) throw e
            }
        }
        val extension = when {
            container == null -> quality.fileExtension
            container == "mp4" && tracks.video == null -> "m4a"
            container == "mp4" && quality.fileExtension in setOf("m4v", "mov") -> quality.fileExtension
            else -> container
        }
        val named = File(folder, "finished.$extension")
        if (!single.renameTo(named)) throw EngineException(EngineError.STORAGE, "Rename failed")
        return named
    }

    /** Joining tracks and copying to Downloads both briefly need room for a second copy. */
    private fun requireSpace(quality: Quality, folder: File) {
        onDisk(folder.parentFile) { if (!folder.isDirectory && !folder.mkdirs()) throw java.io.IOException("No folder") }
        val need = quality.workingBytes.takeIf { it > 0 } ?: return
        val have = folder.listFiles().orEmpty().sumOf { it.length() }
        if (need - have > folder.usableSpace) throw EngineException(EngineError.NO_SPACE)
    }

    private companion object {
        const val TRUSTED_BYTES = 256L * 1024
    }
}

/** Merges the parts of one download into a single progress stream, at most four times a second. */
internal class Tally(
    private val expected: Long?,
    private val count: Int,
    private val clock: () -> Long,
    private val emit: (TransferProgress) -> Unit,
) {
    private class Part(val start: Long, var done: Long, var total: Long?)

    private val parts = LinkedHashMap<String, Part>()
    private val samples = ArrayDeque<Pair<Long, Long>>()
    private var lastEmit: Long? = null

    @Synchronized
    fun update(name: String, done: Long, total: Long?) {
        val part = parts.getOrPut(name) { Part(done, done, total) }
        part.done = done
        part.total = total
        val now = clock()
        val finished = total != null && done >= total
        if (!finished && now - (lastEmit ?: (now - INTERVAL)) < INTERVAL) return
        lastEmit = now

        val sum = parts.values.sumOf { it.done }
        val whole = whole(sum)
        val speed = speed(now, parts.values.sumOf { maxOf(0, it.done - it.start) })
        emit(
            TransferProgress(
                stage = Stage.DOWNLOADING,
                fraction = whole?.let { (sum.toDouble() / it).toFloat().coerceIn(0f, 1f) },
                downloadedBytes = sum,
                totalBytes = whole,
                bytesPerSecond = speed,
                etaSeconds = if (whole != null && speed != null && speed > 0) (whole - sum) / speed else null,
            ),
        )
    }

    /** Parts that haven't started yet are covered by the estimate, or by a tenth when there is none. */
    private fun whole(sum: Long): Long? {
        val sized = parts.values.all { it.total != null }
        val known = parts.values.sumOf { it.total ?: it.done }
        if (sized && parts.size >= count) return maxOf(known, sum).takeIf { it > 0 }
        val guess = (if (sized) maxOf(expected ?: 0, known + known / 10) else expected) ?: return null
        // A guess that was too low must not look finished while data still arrives.
        return maxOf(guess, sum + sum / 50).takeIf { it > 0 }
    }

    private fun speed(now: Long, received: Long): Long? {
        samples += now to received
        while (samples.size > 2 && now - samples.first().first > WINDOW) samples.removeFirst()
        val (since, before) = samples.first()
        return if (now - since < INTERVAL) null else ((received - before) * 1000 / (now - since)).coerceAtLeast(0)
    }

    private companion object {
        const val INTERVAL = 250L
        const val WINDOW = 4_000L
    }
}
