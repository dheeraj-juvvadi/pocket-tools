package dev.dheeraj.pocket.download.engine

import dev.dheeraj.pocket.download.engine.Quality.Kind
import dev.dheeraj.pocket.download.engine.TransferProgress.Stage
import dev.dheeraj.pocket.storage.SpaceBudget
import dev.dheeraj.pocket.storage.SpaceFull
import java.io.File
import kotlinx.coroutines.withContext
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

class TransferTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(30)
    @get:Rule val folder = TemporaryFolder()
    private val server = FixtureServer()
    private val http = Http()
    private val pauses = CopyOnWriteArrayList<Long>()
    private val files = FileFetcher(http) { pauses += it }
    private val pieces = PieceFetcher(http, { pauses += it })
    private val target by lazy { File(folder.root, "file") }

    @After fun stop() = server.close()

    private suspend fun fetch(path: String) = files.fetch(server.url + path, null, target) { _, _ -> }

    private fun quality(plan: Plan, kind: Kind = Kind.VIDEO, extension: String = "mp4", bytes: Long? = null) =
        Quality("q", kind, "x", fileExtension = extension, bytes = bytes, plan = plan)

    private fun transfer(muxer: Muxer = FakeMuxer(), tool: YtDlp? = null) = Transfer(http, files, pieces, tool, muxer)

    @Test
    fun continuesAfterTheConnectionDrops() = runBlocking {
        val body = Media.noise(500_000)
        server.file("/a.bin", "video/mp4", body, dropFirst = 3)
        fetch("/a.bin")
        assertArrayEquals(body, target.readBytes())
        val ranges = server.requests.map { it.range?.first ?: 0 }
        assertEquals(4, ranges.size)
        assertEquals(ranges.sorted(), ranges)
        assertTrue("Each attempt continues", ranges[1] > 0)
        assertEquals("\"1\"", server.requests[1].headers["if-range"])
        assertEquals(listOf(1000L, 1000L, 1000L), pauses)
    }

    @Test
    fun startsOverWhenTheFileChanged() = runBlocking {
        val old = Media.noise(100_000, seed = 1)
        val new = Media.noise(120_000, seed = 2)
        var version = 0
        server.on("/a.bin") { request ->
            version++
            if (version == 1) FixtureServer.Reply(headers = mapOf("Content-Type" to "video/mp4", "ETag" to "\"old\""), body = old, cutAfter = 50_000)
            else {
                assertEquals("\"old\"", request.headers["if-range"])
                FixtureServer.Reply(headers = mapOf("Content-Type" to "video/mp4", "ETag" to "\"new\""), body = new)
            }
        }
        fetch("/a.bin")
        assertArrayEquals(new, target.readBytes())
    }

    @Test
    fun startsOverWhenTheRangeNoLongerFits() = runBlocking {
        val body = Media.noise(1_000)
        target.writeBytes(Media.noise(5_000))
        File(target.path + ".meta").writeText("9000\n\"1\"")
        server.file("/a.bin", "video/mp4", body)
        fetch("/a.bin")
        assertArrayEquals(body, target.readBytes())
    }

    @Test
    fun acceptsAServerWithoutRangesOrLength() = runBlocking {
        val body = Media.noise(90_000)
        server.on("/a.bin") { FixtureServer.Reply(headers = mapOf("Content-Type" to "video/mp4"), body = body, hideLength = true) }
        fetch("/a.bin")
        assertArrayEquals(body, target.readBytes())
        fetch("/a.bin")
        assertEquals("A finished file isn't fetched twice", 1, server.requests.size)
    }

    @Test
    fun givesUpAfterFiveAttemptsWithoutProgress() = runBlocking {
        server.on("/a.bin") { FixtureServer.Reply(503) }
        assertFails(EngineError.SITE_ERROR) { fetch("/a.bin") }
        assertEquals(5, server.requests.size)
        assertEquals(listOf(1000L, 2000L, 4000L, 8000L), pauses)
        assertFails(EngineError.NOT_FOUND) { fetch("/missing") }
        assertEquals(1, server.hits("/missing"))
    }

    @Test
    fun rejectsALoginPageServedInsteadOfTheFile() = runBlocking {
        server.text("/a.mp4", "text/html", "<html>Session expired</html>")
        assertFails(EngineError.REFUSED) { fetch("/a.mp4") }
        assertFalse(target.exists())
    }

    @Test
    fun joinsSegmentsInOrderAndRetriesTheBrokenOne() = runBlocking {
        val parts = List(7) { Media.transportStream(30 + it, seed = it) }
        parts.forEachIndexed { index, body -> server.file("/$index.ts", "video/mp2t", body, dropFirst = if (index == 3) 2 else 0) }
        val updates = CopyOnWriteArrayList<Pair<Long, Long?>>()
        pieces.fetch(parts.indices.map { Piece("${server.url}/$it.ts", seconds = 2.0) }, null, target) { done, total -> updates += done to total }
        val whole = parts.reduce { all, part -> all + part }
        assertArrayEquals(whole, target.readBytes())
        assertEquals(whole.size.toLong() to whole.size.toLong(), updates.last())
        assertTrue("Only the end looks finished", updates.dropLast(1).all { (done, total) -> total == null || done < total })
        assertEquals("Only the finished file and its notes remain", setOf("file", "file.meta"), folder.root.list()!!.toSet())
    }

    @Test
    fun continuesAStreamFromTheLastRecordedSegment() = runBlocking {
        val parts = List(5) { Media.transportStream(20, seed = it) }
        parts.forEachIndexed { index, body -> server.file("/$index.ts", "video/mp2t", body) }
        // The app died after appending a segment but before noting it down.
        target.writeBytes(parts[0] + parts[1] + parts[2].copyOf(100))
        File(target.path + ".meta").writeText("5 2 ${parts[0].size + parts[1].size}")
        pieces.fetch(parts.indices.map { Piece("${server.url}/$it.ts", seconds = 2.0) }, null, target) { _, _ -> }
        assertArrayEquals(parts.reduce { all, part -> all + part }, target.readBytes())
        assertEquals(listOf(0, 0, 1, 1, 1), parts.indices.map { server.hits("/$it.ts") })
    }

    @Test
    fun readsByteRangesEvenFromAServerThatIgnoresThem() = runBlocking {
        val body = Media.noise(300_000)
        val ranges = listOf(Piece("${server.url}/a", 0, 1_000), Piece("${server.url}/a", 1_000, 200_000, 1.0), Piece("${server.url}/a", 201_000, 99_000, 1.0))
        server.file("/a", "video/mp4", body)
        pieces.fetch(ranges, null, target) { _, _ -> }
        assertArrayEquals(body, target.readBytes())
        target.delete()
        server.on("/a") { FixtureServer.Reply(headers = mapOf("Content-Type" to "video/mp4"), body = body) }
        pieces.fetch(ranges, null, target) { _, _ -> }
        assertArrayEquals(body, target.readBytes())
    }

    @Test
    fun dropsTheTimestampTagFromRawAudioSegments() = runBlocking {
        val tag = "ID3".toByteArray() + byteArrayOf(4, 0, 0, 0, 0, 1, 2) + ByteArray(130)
        val sound = byteArrayOf(0xFF.toByte(), 0xF1.toByte()) + Media.noise(500)
        server.file("/0.aac", "audio/aac", tag + sound).file("/1.aac", "audio/aac", tag + sound)
        pieces.fetch(List(2) { Piece("${server.url}/$it.aac", seconds = 1.0) }, null, target) { _, _ -> }
        assertArrayEquals(sound + sound, target.readBytes())
    }

    @Test
    fun joinsSeparateVideoAndSound() = runBlocking {
        val video = Media.transportStream(50, seed = 1)
        val sound = Media.transportStream(5, seed = 2)
        server.file("/v.ts", "video/mp2t", video).file("/a.ts", "video/mp2t", sound)
        for (name in listOf("v", "a")) server.text("/$name.m3u8", "application/x-mpegurl", "#EXTM3U\n#EXTINF:4,\n$name.ts\n#EXT-X-ENDLIST")
        val muxer = FakeMuxer()
        val stages = CopyOnWriteArrayList<TransferProgress>()
        val done = transfer(muxer).run(quality(Plan.Hls("${server.url}/v.m3u8", "${server.url}/a.m3u8", null)), File(folder.root, "job")) { stages += it }
        assertArrayEquals(video, muxer.calls.single().first)
        assertArrayEquals(sound, muxer.calls.single().second)
        assertEquals("finished.mp4", done.name)
        assertEquals(Stage.PROCESSING, stages.last().stage)
        assertEquals(1f, stages.last { it.stage == Stage.DOWNLOADING }.fraction!!, 0f)
    }

    @Test
    fun rewrapsAStreamButKeepsTheOriginalWhenThePhoneCannot() = runBlocking {
        val body = Media.transportStream(50)
        server.file("/v.ts", "video/mp2t", body).text("/v.m3u8", "application/x-mpegurl", "#EXTM3U\n#EXTINF:4,\nv.ts\n#EXT-X-ENDLIST")
        val stream = quality(Plan.Hls("${server.url}/v.m3u8", null, null))
        assertEquals("finished.mp4", transfer().run(stream, File(folder.root, "one")) {}.name)
        val kept = transfer(FakeMuxer(fails = true)).run(stream, File(folder.root, "two")) {}
        assertEquals("finished.ts", kept.name)
        assertArrayEquals(body, kept.readBytes())
    }

    @Test
    fun leavesAnOrdinaryFileUntouched() = runBlocking {
        val body = Media.mp4()
        val muxer = FakeMuxer()
        server.file("/v.mp4", "video/mp4", body).file("/f.mp4", "video/mp4", Media.fragmented()).file("/s", "audio/mp4", Media.mp4(video = null))
        val plain = transfer(muxer).run(quality(Plan.File("${server.url}/v.mp4", null)), File(folder.root, "one")) {}
        assertArrayEquals(body, plain.readBytes())
        assertTrue(muxer.calls.isEmpty())
        assertEquals("finished.m4a", transfer(muxer).run(quality(Plan.File("${server.url}/s", null), Kind.AUDIO, "m4a"), File(folder.root, "two")) {}.name)
        transfer(muxer).run(quality(Plan.File("${server.url}/f.mp4", null)), File(folder.root, "three")) {}
        assertEquals("Fragments are rewrapped", 1, muxer.calls.size)
    }

    @Test
    fun runsYtDlpAndFollowsItsProgress() = runBlocking {
        val work = File(folder.root, "job")
        val tool = FakeYtDlp { arguments, onLine ->
            assertEquals(work.path, arguments[arguments.indexOf("--paths") + 1])
            val video = File(work, "137.mp4").apply { writeBytes(Media.fragmented(3_000)) }
            val sound = File(work, "140.m4a").apply { writeBytes(Media.fragmented(500)) }
            onLine("[debug] something else")
            onLine("pocket-progress|826|NA|4130.0|137")
            onLine("pocket-progress|900|900|NA|137")
            onLine("pocket-saved|137|${video.path}")
            onLine("pocket-progress|100|100|NA|140")
            onLine("pocket-saved|140|${sound.path}")
            YtDlp.Result(true, "", "")
        }
        val muxer = FakeMuxer()
        val updates = CopyOnWriteArrayList<TransferProgress>()
        val plan = Plan.Site("https://videos.example/1", null, listOf("137", "140"))
        val file = transfer(muxer, tool).run(quality(plan, bytes = 1_000), work) { updates += it }
        assertEquals("finished.mp4", file.name)
        assertEquals(1, muxer.calls.size)
        assertEquals("The header estimate is ignored", 0.826f, updates.first().fraction!!, 0.001f)
        assertEquals(1f, updates.last { it.stage == Stage.DOWNLOADING }.fraction!!, 0f)
        assertFails(EngineError.REFUSED) { transfer(muxer, FakeYtDlp.error("ERROR: HTTP Error 403: Forbidden")).run(quality(plan), work) {} }
        assertFails(EngineError.NEEDS_FULL_EDITION) { transfer(muxer).run(quality(plan), work) {} }
    }

    @Test
    fun unknownLengthIsStoppedBeforeWritingBeyondTheBudget() = runBlocking {
        server.on("/stream") { FixtureServer.Reply(headers = mapOf("Content-Type" to "video/mp4"),
            body = Media.noise(250_000), hideLength = true) }
        val work = folder.newFolder("cache", "job")
        val space = SpaceBudget(work.parentFile!!, folder.newFolder("data"), emptyList(), folder.newFolder("db"),
            System.currentTimeMillis(), target = 100_000, indexReserve = 0, buffer = 0)
        space.open(work).use { lease ->
            try {
                withContext(lease) { transfer().run(quality(Plan.File(server.url + "/stream", null)), work) {} }
                throw AssertionError("The transfer should have run out of temporary space")
            } catch (_: SpaceFull) {
                assertTrue(File(work, "file").length() in 1L..100_000L)
                assertEquals(1, server.hits("/stream"))
            }
        }
    }

    @Test
    fun siteDownloadsReceiveTheRemainingLimitAndCheckRealOutput() = runBlocking {
        val work = folder.newFolder("cache", "job")
        val space = SpaceBudget(work.parentFile!!, folder.newFolder("data"), emptyList(), folder.newFolder("db"),
            System.currentTimeMillis(), target = 10_000, indexReserve = 0, buffer = 0)
        val tool = FakeYtDlp { args, _ ->
            assertEquals("10000", args[args.indexOf("--max-filesize") + 1])
            File(work, "video.mp4").writeBytes(ByteArray(12_000))
            YtDlp.Result(true, "", "")
        }
        space.open(work).use { lease ->
            try {
                val plan = Plan.Site("https://videos.example/1", null, listOf("137"))
                withContext(lease) { transfer(tool = tool).run(quality(plan), work) {} }
                throw AssertionError("An oversized file should never reach the shelf")
            } catch (_: SpaceFull) {
                assertFalse(File(work, "finished.mp4").exists())
            }
        }
    }

    @Test
    fun refusesADownloadThatCannotFit() = runBlocking {
        val plan = Plan.File("${server.url}/huge.mp4", null)
        assertFails(EngineError.NO_SPACE) { transfer().run(quality(plan, bytes = Long.MAX_VALUE / 4), File(folder.root, "job")) {} }
        assertTrue(server.requests.isEmpty())
    }

    @Test
    fun cancellingClosesTheConnection() = runBlocking {
        val reached = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        server.on("/slow.mp4") { FixtureServer.Reply(headers = mapOf("Content-Type" to "video/mp4"), body = Media.noise(200_000), halfway = { reached.complete(Unit); release.await() }) }
        val job = launch(Dispatchers.Default) { fetch("/slow.mp4") }
        reached.await()
        job.cancel()
        // The JDK client only notices once data moves again. Android's closes the socket at once.
        release.countDown()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals(1, server.requests.size)
        assertTrue(target.length() < 200_000)
    }

    @Test
    fun reportsSpeedAndTimeLeftWithoutCountingResumedBytes() {
        var now = 0L
        val updates = mutableListOf<TransferProgress>()
        val tally = Tally(null, 1, { now }) { updates += it }
        tally.update("file", 5_000, 10_000)
        assertNull(updates.last().bytesPerSecond)
        assertEquals(0.5f, updates.last().fraction!!, 0f)
        now = 100
        tally.update("file", 5_100, 10_000)
        assertEquals("Updates are spaced out", 1, updates.size)
        now = 1_000
        tally.update("file", 6_000, 10_000)
        assertEquals(1_000L, updates.last().bytesPerSecond)
        assertEquals(4L, updates.last().etaSeconds)
        now = 2_000
        Tally(1_000, 2, { now }) { updates += it }.update("video", 3_000, null)
        assertEquals("A size that was guessed too low doesn't look finished", 0.98f, updates.last().fraction!!, 0.01f)
        val unknown = mutableListOf<TransferProgress>()
        Tally(null, 1, { 0 }) { unknown += it }.update("file", 10, null)
        assertNull(unknown.single().fraction)
    }
}
