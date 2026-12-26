package dev.dheeraj.pocket.download.engine

import android.app.NotificationManager
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.dheeraj.pocket.BuildConfig
import dev.dheeraj.pocket.download.ui.MediaArtwork
import java.io.File
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Covers what only a device has: its media code, HTTP client, parsers, MediaStore, service and notifications. */
@RunWith(AndroidJUnit4::class)
class EngineAndroidTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val folder = File(app.cacheDir, "engine-test-" + System.nanoTime()).apply { mkdirs() }
    private val notifications = app.getSystemService(NotificationManager::class.java)
    private val support = MuxSupport(Build.VERSION.SDK_INT)
    private val muxer = PlatformMuxer(support)
    private val server = LocalServer()
    private val usualTls = HttpsURLConnection.getDefaultSSLSocketFactory()

    @Before fun trustTheLocalServer() = HttpsURLConnection.setDefaultSSLSocketFactory(server.tls.socketFactory)

    @After fun cleanUp() {
        HttpsURLConnection.setDefaultSSLSocketFactory(usualTls)
        server.close()
        folder.deleteRecursively()
    }

    private class Track(val type: String, val times: List<Long>) {
        val samples = times.size
    }

    private fun file(name: String, bytes: ByteArray) = File(folder, name).apply { writeBytes(bytes) }

    private fun tracks(file: File): List<Track> {
        val extractor = MediaExtractor().apply { setDataSource(file.path) }
        val tracks = (0 until extractor.trackCount).map { index ->
            extractor.selectTrack(index)
            extractor.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val times = buildList {
                while (extractor.sampleTrackIndex >= 0) {
                    add(extractor.sampleTime)
                    extractor.advance()
                }
            }
            extractor.unselectTrack(index)
            Track(extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)!!, times)
        }
        extractor.release()
        return tracks
    }

    /** Plays the sound into memory and counts the loud samples. A damaged stream decodes to silence. */
    private fun loudSamples(file: File): Int {
        val extractor = MediaExtractor().apply { setDataSource(file.path) }
        val index = (0 until extractor.trackCount).first { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/") }
        val format = extractor.getTrackFormat(index)
        extractor.selectTrack(index)
        val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(format, null, null, 0)
        codec.start()
        val info = MediaCodec.BufferInfo()
        var sent = false
        var loud = 0
        while (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM == 0) {
            val input = if (sent) -1 else codec.dequeueInputBuffer(10_000)
            if (input >= 0) {
                val size = extractor.readSampleData(codec.getInputBuffer(input)!!, 0)
                sent = size < 0
                codec.queueInputBuffer(input, 0, maxOf(0, size), maxOf(0, extractor.sampleTime), if (sent) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                extractor.advance()
            }
            val output = codec.dequeueOutputBuffer(info, 10_000)
            if (output >= 0) {
                val sound = codec.getOutputBuffer(output)!!.order(ByteOrder.nativeOrder()).asShortBuffer()
                repeat(info.size / 2) { if (abs(sound.get(it).toInt()) > 1_000) loud++ }
                codec.releaseOutputBuffer(output, false)
            }
        }
        codec.release()
        extractor.release()
        return loud
    }

    private suspend fun fails(expected: EngineError, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: EngineException) {
            return assertEquals(expected, e.error)
        }
        fail("Expected $expected")
    }

    private suspend fun eventually(what: String, check: () -> Boolean) {
        withTimeoutOrNull(20_000) { while (!check()) delay(50) } ?: fail("Never happened: $what")
    }

    @Test fun rewrapsATransportStreamWithItsSound() = runBlocking<Unit> {
        val result = muxer.combine(file("both.ts", SampleMedia.both), null, folder) {}
        val (video, audio) = tracks(result)
        assertEquals("finished.mp4", result.name)
        assertEquals(listOf("video/avc", "audio/mp4a-latm"), listOf(video.type, audio.type))
        // Old Android versions drop the last packet of a stream. The rest must be there, one AAC frame to a sample.
        assertTrue("${video.samples} pictures", video.samples in 9..10)
        assertTrue("${audio.samples} AAC frames", audio.samples in 19..23)
        // Some versions stretch the first AAC frame to line both up, so this looks at a later one.
        val sound = audio.times[5] - 5 * 1024 * 1_000_000L / 22_050
        assertTrue("Sound at $sound, picture at ${video.times.min()}", abs(sound - video.times.min()) < 60_000)
        assertTrue("The sound survived", loudSamples(result) > 12_000)
    }

    @Test fun takesOnlyTheSoundFromAStream() = runBlocking<Unit> {
        val result = muxer.combine(null, file("both.ts", SampleMedia.both), folder) {}
        assertEquals("finished.m4a", result.name)
        assertEquals(listOf("audio/mp4a-latm"), tracks(result).map { it.type })
        assertTrue(loudSamples(result) > 12_000)
    }

    @Test fun joinsSeparateTracks() = runBlocking<Unit> {
        val mp4 = muxer.combine(file("v.mp4", SampleMedia.video), file("a.mp4", SampleMedia.audio), folder) {}
        assertEquals(listOf("video/avc" to 10, "audio/mp4a-latm" to 23), tracks(mp4).map { it.type to it.samples })
        assertTrue(loudSamples(mp4) > 12_000)
        val vp9 = file("v.webm", SampleMedia.vp9)
        val opus = file("a.webm", SampleMedia.opus)
        if (Build.VERSION.SDK_INT < 29) return@runBlocking fails(EngineError.COMBINE_FAILED) { muxer.combine(vp9, opus, folder) {} }
        val webm = muxer.combine(vp9, opus, folder) {}
        assertEquals("finished.webm", webm.name)
        assertEquals(listOf("video/x-vnd.on2.vp9", "audio/opus"), tracks(webm).map { it.type })
    }

    @Test fun refusesTracksThatShareNoContainer() = runBlocking<Unit> {
        fails(EngineError.COMBINE_FAILED) { muxer.combine(file("v.webm", SampleMedia.vp9), file("a.mp4", SampleMedia.audio), folder) {} }
        assertEquals(setOf("v.webm", "a.mp4"), folder.list()!!.toSet())
    }

    @Test fun showsAPosterThenSavesJustTheSoundFromADirectMovie() = runBlocking<Unit> {
        val bytes = InstrumentationRegistry.getInstrumentation().context.assets.open("colour-test.mp4").use { it.readBytes() }
        server.page("/direct.mp4", "video/mp4", bytes)
        val http = Http()
        val item = NativeExtractor(http, support).inspect("${server.url}/direct.mp4").items.single()
        if (Build.VERSION.SDK_INT >= 27) {
            val frame = requireNotNull(MediaArtwork.firstFrame(requireNotNull(MovieProbe.forItem(item))))
            try {
                assertTrue(frame.width in 8..920 && frame.height in 8..760)
                assertNotEquals(frame.getPixel(3, 3), frame.getPixel(frame.width - 4, 3))
            } finally {
                frame.recycle()
            }
        }
        val choice = item.qualities.single { it.kind == Quality.Kind.AUDIO }
        val transfer = Transfer(http, FileFetcher(http), PieceFetcher(http), null, muxer)
        val out = transfer.run(choice, folder) {}
        assertEquals("m4a", out.extension)
        val sound = tracks(out).single()
        assertEquals("audio/mp4a-latm", sound.type)
        assertTrue(sound.samples > 5)
        assertEquals(listOf(out.name), folder.list()!!.toList())
    }

    @Test fun readsPagesManifestsAndHistoryWithAndroidsParsers() = runBlocking<Unit> {
        val native = NativeExtractor(Http(), support)
        server.page("/v.mp4", "video/mp4", SampleMedia.video).page("/a.mp4", "audio/mp4", SampleMedia.audio)
        server.page(
            "/watch", "text/html; charset=utf-8",
            """<title>Two &amp; more</title><script type="application/ld+json">{"@type":"VideoObject","name":"One","contentUrl":"${server.url}/v.mp4","duration":"PT1M5S"}</script>
            <video src="/v.mp4"></video><a href='/two_720p.webm?x=1&amp;y=2'>Second &#x1F3AC; clip</a>""",
        )
        val page = native.inspect("${server.url}/watch")
        assertEquals("Two & more", page.title)
        assertEquals(listOf("One", "Second \uD83C\uDFAC clip"), page.items.map { it.title })
        assertEquals("64p", native.resolve(page.items[0]).qualities.single().label)

        server.page(
            "/m.mpd", "application/dash+xml",
            """<?xml version="1.0"?><MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT1S"><Period>
            <AdaptationSet contentType="video"><SegmentTemplate media="v.mp4?n=${'$'}Number%02d${'$'}" duration="1"/><Representation id="v" width="1280" height="720" bandwidth="800000" codecs="avc1.4d401f"/></AdaptationSet>
            <AdaptationSet contentType="audio"><Representation id="a" bandwidth="64000" codecs="mp4a.40.2"><BaseURL>a.mp4</BaseURL></Representation></AdaptationSet></Period></MPD>""",
        )
        assertEquals(listOf("720p" to 108_000L, "Audio 64 kbps" to 8_000L), native.inspect("${server.url}/m.mpd").items.single().qualities.map { it.label to it.bytes })
        assertEquals("${server.url}/v.mp4?n=01", Dash.parse(Http().text("${server.url}/m.mpd"), "${server.url}/m.mpd").tracks[0].pieces.single().url)
        fails(EngineError.UNSUPPORTED) { Dash.parse("<MPD><broken", server.url) }
        fails(EngineError.NOT_FOUND) { native.inspect("${server.url}/missing") }
        assertEquals(EngineError.REGION_BLOCKED, SiteExtractor.errorOf("ERROR: [x] 1: This video is not available in your country"))

        val record = DownloadRecord(
            "1", "A \"quoted\" / title", "s", "https://site.example/", null, Quality.Kind.VIDEO, "720p", "mp4",
            DownloadState.FAILED, error = EngineError.TIMEOUT, createdAt = 5, finishedAt = 6,
        )
        val stored = StoredDownload(record, DownloadRequest("https://site.example/", "i", 3, "q", Quality.Kind.VIDEO, 720))
        val store = HistoryStore(File(folder, "history.json"))
        store.save(listOf(stored))
        assertEquals(listOf(stored), store.load())
    }

    @Test fun continuesAfterTheConnectionDrops() = runBlocking<Unit> {
        val body = ByteArray(600_000) { (it * 31).toByte() }
        val drops = AtomicInteger(2)
        server.page("/film", "video/mp4", body) { drops.getAndDecrement() <= 0 }
        val target = File(folder, "film")
        FileFetcher(Http()) {}.fetch("${server.url}/film", null, target) { _, _ -> }
        assertArrayEquals(body, target.readBytes())
        val starts = server.requests.map { it.second ?: 0 }
        assertEquals(3, starts.size)
        assertTrue("Each attempt goes on from the last one: $starts", starts[0] == 0 && starts[1] > 0 && starts[2] > starts[1])
    }

    @Test fun neverReplacesASavedFile() = runBlocking<Unit> {
        readyEngine()
        val shelf = DownloadsShelf(app)
        val source = file("source", SampleMedia.video)
        val name = "Pocket test " + System.nanoTime()
        val saved = List(2) { shelf.save(source, name, "mp4") }
        try {
            assertNotEquals(saved[0].name, saved[1].name)
            for (one in saved) {
                val uri = Uri.parse(one.uri)
                assertArrayEquals(SampleMedia.video, app.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
                if (Build.VERSION.SDK_INT >= 29) {
                    val columns = arrayOf(MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.IS_PENDING)
                    app.contentResolver.query(uri, columns, null, null, null)!!.use {
                        assertTrue(it.moveToFirst())
                        assertEquals("Download/Pocket/" to 0, it.getString(0) to it.getInt(1))
                    }
                }
            }
        } finally {
            saved.forEach { shelf.discard(it) }
        }
        assertNull(app.contentResolver.query(Uri.parse(saved[0].uri), null, null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null })
    }

    /** The app's own engine, with the permissions a user would have granted. */
    private suspend fun readyEngine(): DownloadEngine {
        val engine = DownloadEngine.get(app)
        for (permission in engine.missingPermissions()) {
            val shell = InstrumentationRegistry.getInstrumentation().uiAutomation
            ParcelFileDescriptor.AutoCloseInputStream(shell.executeShellCommand("pm grant ${app.packageName} $permission")).use { it.readBytes() }
        }
        assertEquals(emptyList<String>(), engine.missingPermissions())
        engine.awaitHistory()
        return engine
    }

    private suspend fun DownloadEngine.ended(id: String): DownloadRecord =
        withTimeout(60_000) { downloads.first { list -> list.any { it.id == id && !it.state.isActive } } }.first { it.id == id }

    @Test fun savesAStreamAndTellsTheUser() = runBlocking<Unit> {
        val engine = readyEngine()
        server.page("/Harbour_walk.m3u8", "application/vnd.apple.mpegurl", "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\nboth.ts\n#EXT-X-ENDLIST")
        server.page("/both.ts", "video/mp2t", SampleMedia.both)
        val item = engine.inspect("Look at this: ${server.url}/Harbour_walk.m3u8").items.single()
        assertEquals("Harbour walk", item.title)
        val id = engine.enqueue(item, item.defaultQuality!!)
        try {
            val record = engine.ended(id)
            assertEquals("${record.error}", DownloadState.COMPLETED, record.state)
            val name = record.fileName!!
            assertTrue(name, name.matches(Regex("Harbour walk( \\(\\d+\\))?\\.mp4")))
            val copy = file("copy.mp4", app.contentResolver.openInputStream(Uri.parse(record.contentUri))!!.use { it.readBytes() })
            assertEquals(record.bytes, copy.length())
            assertEquals(listOf("video/avc", "audio/mp4a-latm"), tracks(copy).map { it.type })
            assertTrue(loudSamples(copy) > 12_000)
            assertEquals("video/mp4", engine.openIntent(id)!!.type)
            assertNotNull(engine.shareIntent(id))
            eventually("the finished notification") { notifications.activeNotifications.any { it.tag == id } }
            eventually("the ongoing one goes away") { notifications.activeNotifications.none { it.isOngoing } }

            DownloadsShelf(app).discard(Shelf.Saved(record.contentUri, name, 0))
            assertNull("The file is gone, so there is nothing to open", engine.openIntent(id))
        } finally {
            engine.remove(id)
        }
        eventually("its notification goes with it") { notifications.activeNotifications.none { it.tag == id } }
    }

    @Test fun cancelsFromTheNotificationWhileTheServerIsSilent() = runBlocking<Unit> {
        val engine = readyEngine()
        val silence = CountDownLatch(1)
        server.page("/Long_film.mp4", "video/mp4", SampleMedia.video + ByteArray(2_000_000)) { silence.await(); false }
        val item = engine.inspect("${server.url}/Long_film.mp4").items.single()
        val id = engine.enqueue(item, item.defaultQuality!!)
        try {
            eventually("some data arrives") { File(app.noBackupFilesDir, "downloads/$id/file").length() > 500_000 }
            eventually("the notification offers to cancel") { notifications.activeNotifications.any { it.isOngoing && it.notification.actions?.size == 1 } }
            notifications.activeNotifications.first { it.isOngoing }.notification.actions[0].actionIntent.send()
            assertEquals(DownloadState.CANCELLED, engine.ended(id).state)
            // Reading is still blocked, so this only works if cancelling closes the connection.
            eventually("the partial file is deleted") { !File(app.noBackupFilesDir, "downloads/$id").exists() }
            eventually("the notification goes away") { notifications.activeNotifications.none { it.isOngoing } }
        } finally {
            silence.countDown()
            engine.remove(id)
        }
    }

    @Test fun startsYtDlpInTheFullEditionOnly() = runBlocking<Unit> {
        val tool = BundledYtDlp.create(app)
        assertEquals(BuildConfig.FLAVOR == "full" && "arm64-v8a" in Build.SUPPORTED_ABIS, tool != null)
        assumeTrue(tool != null)
        assertTrue(tool!!.run(listOf("--ignore-config", "--version")).output.trim().matches(Regex("\\d{4}\\.\\d{2}\\.\\d{2}.*")))
        // Android's block on plain http doesn't reach Python, which wouldn't trust the test certificate.
        LocalServer(secure = false).use { plain ->
            plain.page("/walk.m3u8", "application/vnd.apple.mpegurl", "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\nboth.ts\n#EXT-X-ENDLIST").page("/both.ts", "video/mp2t", SampleMedia.both)
            val quality = SiteExtractor(tool, support).inspect("${plain.url}/walk.m3u8").items.single().qualities.single()
            val http = Http()
            val diagnostic = object : YtDlp {
                override suspend fun run(arguments: List<String>, onLine: (String) -> Unit): YtDlp.Result {
                    val result = tool.run(arguments, onLine)
                    assertTrue("Local HLS download failed for " + arguments + ": " + result.errors, result.succeeded)
                    return result
                }
            }
            val result = Transfer(http, FileFetcher(http), PieceFetcher(http), diagnostic, muxer).run(quality, File(folder, "site")) {}
            assertEquals("finished.mp4", result.name)
            assertTrue(loudSamples(result) > 12_000)
            fails(EngineError.NOT_FOUND) { SiteExtractor(tool, support).inspect("${plain.url}/missing") }
        }
    }
}
