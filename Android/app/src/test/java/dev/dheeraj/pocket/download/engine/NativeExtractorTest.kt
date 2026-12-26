package dev.dheeraj.pocket.download.engine

import dev.dheeraj.pocket.download.engine.Quality.Kind
import java.net.ServerSocket
import java.net.UnknownHostException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

class NativeExtractorTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(30)
    private val server = FixtureServer()
    private val extractor = NativeExtractor(Http(), MuxSupport(36))

    @After fun stop() = server.close()

    @Test
    fun describesADirectFile() = runBlocking {
        val file = Media.mp4(width = 1280, height = 720, seconds = 90)
        server.file("/My_clip.mp4", "application/octet-stream", file)
        val item = extractor.inspect("${server.url}/My_clip.mp4").items.single()
        val quality = item.qualities.single { it.kind == Kind.VIDEO }
        assertEquals(quality, item.defaultQuality)
        val sound = item.qualities.single { it.kind == Kind.AUDIO }
        assertEquals("m4a", sound.fileExtension)
        assertEquals("AAC", sound.codec)
        assertNull(sound.bytes)
        assertEquals(file.size.toLong(), sound.downloadBytes)
        assertEquals(2L * file.size, sound.workingBytes)
        assertTrue((sound.plan as Plan.File).extractAudio)
        assertEquals("My clip", item.title)
        assertEquals(90.0, item.durationSeconds!!, 0.0)
        assertEquals(listOf("720p", "mp4", "H.264"), listOf(quality.label, quality.fileExtension, quality.codec))
        assertEquals(file.size.toLong(), quality.bytes)
        assertFalse(quality.estimated)
    }

    @Test
    fun readsAHeaderStoredAtTheEndOfTheFile() = runBlocking {
        server.file("/tail.mp4", "video/mp4", Media.mp4(width = 1080, height = 1920, size = 400_000, headerLast = true))
        val item = extractor.inspect("${server.url}/tail.mp4").items.single()
        assertEquals(listOf("1080p", "Audio"), item.qualities.map { it.label })
        val probe = requireNotNull(MovieProbe.forItem(item))
        val buffer = ByteArray(12)
        assertEquals(4, probe.read(4, buffer, 2, 4))
        assertEquals("ftyp", String(buffer, 2, 4))
        assertEquals(-1, probe.read(239_000, buffer, 0, 10))
        assertEquals(3, probe.read(probe.size - 3, buffer, 0, 12))
        assertEquals(-1, probe.read(probe.size, buffer, 0, 12))
        assertEquals(0, probe.read(0, buffer, 0, 0))
        assertEquals(2, server.hits("/tail.mp4"))
    }

    @Test
    fun doesNotOfferMissingAudioOrUnverifiedCodecs() = runBlocking {
        server.file("/silent.mp4", "video/mp4", Media.mp4(audio = null))
        server.file("/unfamiliar.mp4", "video/mp4", Media.mp4(audio = "fLaC"))
        for (name in listOf("silent", "unfamiliar")) {
            val quality = extractor.inspect("${server.url}/$name.mp4").items.single().qualities.single()
            assertEquals(Kind.VIDEO, quality.kind)
        }
    }

    @Test
    fun trustsTheBytesOverTheDeclaredType() = runBlocking {
        server.text("/video.mp4", "video/mp4", "<html><body>Please wait</body></html>")
        server.file("/sound", "video/mp4", Media.mp4(video = null, seconds = 1))
        server.on("/export") { FixtureServer.Reply(headers = mapOf("Content-Type" to "application/octet-stream", "Content-Disposition" to "attachment; filename*=UTF-8''My%20show.webm"), body = Media.webm()) }
        assertFails(EngineError.NO_MEDIA) { extractor.inspect("${server.url}/video.mp4") }
        val sound = extractor.inspect("${server.url}/sound").items.single().qualities.single()
        assertEquals(listOf(Kind.AUDIO, "m4a", "AAC"), listOf(sound.kind, sound.fileExtension, sound.codec))
        assertEquals("My show", extractor.inspect("${server.url}/export").title)
    }

    @Test
    fun letsTheUserPickFromAPageWithSeveralVideos() = runBlocking {
        server.file("/one-720.mp4", "video/mp4", Media.mp4(1280, 720)).file("/one-360.mp4", "video/mp4", Media.mp4(640, 360))
        server.file("/two.webm", "video/webm", Media.webm())
        server.text("/page", "text/html; charset=utf-8", "<title>Trip</title><video title='Day 1'><source src=one-360.mp4><source src=one-720.mp4><source src=gone.mp4></video><video src=two.webm></video>")
        val found = extractor.inspect("${server.url}/page")
        assertEquals("Trip", found.title)
        assertEquals(listOf("Day 1", "two"), found.items.map { it.title })
        assertEquals(listOf(1, 2), found.items.map { it.playlistIndex })
        assertTrue(found.items.all { it.qualities.isEmpty() })
        assertEquals(1, server.requests.size)

        val item = extractor.resolve(found.items[0])
        assertEquals(listOf("360p", "720p", "Audio"), item.qualities.map { it.label })
        assertEquals("720p", item.defaultQuality?.label)
        assertEquals("${server.url}/page", server.requests.last { it.path == "/one-720.mp4" }.headers["referer"])
    }

    @Test
    fun resolvesTheOnlyVideoOnAPageRightAway() = runBlocking {
        server.file("/v.mp4", "video/mp4", Media.mp4()).text("/page", "text/html", "<meta property=og:title content='The film'><video src=v.mp4></video>")
        val item = extractor.inspect("${server.url}/page").items.single()
        assertEquals("The film", item.title)
        assertNull(item.playlistIndex)
        assertEquals("1080p", item.qualities.single { it.kind == Kind.VIDEO }.label)
    }

    @Test
    fun looksInsideAnEmbeddedPlayer() = runBlocking {
        server.file("/v.mp4", "video/mp4", Media.mp4()).text("/embed", "text/html", "<video src=v.mp4></video>")
        server.text("/page", "text/html", "<title>Host page</title><iframe src=/embed></iframe>")
        assertEquals("Host page", extractor.inspect("${server.url}/page").items.single().title)
    }

    @Test
    fun offersStreamQualitiesWithEstimatedSizes() = runBlocking {
        server.text(
            "/hls/master.m3u8", "application/vnd.apple.mpegurl",
            """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="x",DEFAULT=YES,URI="sound.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=8000000,RESOLUTION=1920x1080,CODECS="avc1.640028,mp4a.40.2",AUDIO="a"
            high.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=9000000,RESOLUTION=1920x1080,CODECS="dvh1.05.06,ec-3",AUDIO="a"
            dolby.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360,CODECS="avc1.42c01e,mp4a.40.2",AUDIO="a"
            low.m3u8
            """.trimIndent(),
        )
        for (name in listOf("high", "dolby", "low", "sound")) server.text("/hls/$name.m3u8", "application/vnd.apple.mpegurl", "#EXTM3U\n#EXTINF:10,\n$name.ts\n#EXT-X-ENDLIST")
        val item = extractor.inspect("${server.url}/hls/master.m3u8").items.single()
        assertEquals(listOf("360p", "1080p", "Audio"), item.qualities.map { it.label })
        assertEquals(listOf(1_000_000L, 10_000_000L, null), item.qualities.map { it.bytes })
        assertTrue(item.qualities[0].estimated)
        assertEquals(Plan.Hls("${server.url}/hls/high.m3u8", "${server.url}/hls/sound.m3u8", null), item.qualities[1].plan)
        assertEquals(10.0, item.durationSeconds!!, 0.0)
    }

    @Test
    fun estimatesAPlainPlaylistFromOneSegment() = runBlocking {
        server.text("/live.m3u8", "text/plain", "#EXTM3U\n#EXTINF:2,\na.ts\n#EXTINF:4,\nb.ts\n#EXT-X-ENDLIST")
        server.file("/a.ts", "video/mp2t", Media.transportStream(10))
        val quality = extractor.inspect("${server.url}/live.m3u8").items.single().qualities.single()
        assertEquals("Original", quality.label)
        assertEquals(1880L * 3, quality.bytes)
        assertTrue(quality.estimated)
    }

    @Test
    fun pairsDashVideoWithSoundThatFitsItsContainer() = runBlocking {
        fun set(type: String, vararg tracks: String) = "<AdaptationSet contentType='$type'>${tracks.joinToString("") { "<Representation $it><BaseURL>x</BaseURL></Representation>" }}</AdaptationSet>"
        server.text(
            "/m.mpd", "application/dash+xml",
            "<MPD type='static' mediaPresentationDuration='PT8S'><Period>" +
                set("video", "id='h' bandwidth='1000000' width='1920' height='1080' codecs='avc1.640028'", "id='v' bandwidth='3000000' width='3840' height='2160' codecs='vp09.00.50.08'") +
                set("audio", "id='aac' bandwidth='128000' codecs='mp4a.40.2'", "id='opus' bandwidth='160000' codecs='opus'") + "</Period></MPD>",
        )
        val current = extractor.inspect("${server.url}/m.mpd").items.single().qualities
        assertEquals(listOf("1080p", "2160p", "Audio 128 kbps"), current.map { it.label })
        assertEquals(listOf("mp4", "webm", "m4a"), current.map { it.fileExtension })
        assertEquals(1_128_000L, current[0].bytes)
        val old = NativeExtractor(Http(), MuxSupport(26)).inspect("${server.url}/m.mpd").items.single().qualities
        assertEquals(listOf("1080p", "Audio 128 kbps"), old.map { it.label })
    }

    @Test
    fun explainsWhyALinkFailed() = runBlocking {
        for ((status, error) in mapOf(401 to EngineError.SIGN_IN_REQUIRED, 403 to EngineError.REFUSED, 404 to EngineError.NOT_FOUND, 429 to EngineError.RATE_LIMITED, 451 to EngineError.REGION_BLOCKED, 503 to EngineError.SITE_ERROR)) {
            server.on("/$status") { FixtureServer.Reply(status) }
            assertFails(error) { extractor.inspect("${server.url}/$status") }
        }
        server.text("/empty", "text/html", "<p>Nothing here</p>").text("/data", "application/json", "{}")
        assertFails(EngineError.NO_MEDIA) { extractor.inspect("${server.url}/empty") }
        assertFails(EngineError.NO_MEDIA) { extractor.inspect("${server.url}/data") }
        server.on("/loop") { FixtureServer.Reply(302, mapOf("Location" to "/loop")) }
        assertFails(EngineError.SITE_ERROR) { extractor.inspect("${server.url}/loop") }
    }

    @Test
    fun tellsOfflineApartFromAnUnreachableSite() = runBlocking {
        val closed = ServerSocket(0).use { "http://127.0.0.1:${it.localPort}/a.mp4" }
        assertFails(EngineError.CONNECTION) { extractor.inspect(closed) }
        assertFails(EngineError.OFFLINE) { NativeExtractor(Http(isOnline = { false }), MuxSupport(36)).inspect(closed) }
        assertEquals(EngineError.SITE_NOT_FOUND, Http().translate(UnknownHostException()).error)
    }

    @Test
    fun followsRedirectsWithoutCookiesOrDeviceDetails() = runBlocking {
        server.file("/final.mp4", "video/mp4", Media.mp4())
        server.on("/start") { FixtureServer.Reply(302, mapOf("Location" to "final.mp4", "Set-Cookie" to "id=1")) }
        extractor.inspect("${server.url}/start")
        for (request in server.requests) {
            assertNull(request.headers["cookie"])
            assertNull(request.headers["authorization"])
            assertEquals(Http.USER_AGENT, request.headers["user-agent"])
        }
    }

    @Test
    fun upgradesPlainHttpWhenAndroidBlocksIt() = runBlocking {
        val strict = NativeExtractor(Http(allowsCleartext = { false }), MuxSupport(36))
        // The fixture only speaks http, so reaching the TLS handshake proves the upgrade.
        server.file("/v.mp4", "video/mp4", Media.mp4())
        assertFails(EngineError.INSECURE) { strict.inspect("${server.url}/v.mp4") }
    }
}
