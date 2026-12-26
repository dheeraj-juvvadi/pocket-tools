package dev.dheeraj.pocket.download.engine

import dev.dheeraj.pocket.download.engine.Quality.Kind
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The JSON follows what yt-dlp 2026.12.12 prints for the same kinds of media on a local server. */
class SiteExtractorTest {
    private val link = "https://videos.example/watch?v=1&si=tracking"
    private val formats = """[
        {"format_id":"sb0","ext":"mhtml","protocol":"mhtml","vcodec":"none","acodec":"none","width":48,"height":27},
        {"format_id":"139","ext":"m4a","protocol":"https","vcodec":"none","acodec":"mp4a.40.5","abr":48.8,"filesize":600000},
        {"format_id":"140","ext":"m4a","protocol":"https","vcodec":"none","acodec":"mp4a.40.2","abr":129.5,"filesize":1600000},
        {"format_id":"251","ext":"webm","protocol":"https","vcodec":"none","acodec":"opus","abr":133.1,"filesize":1700000},
        {"format_id":"18","ext":"mp4","protocol":"https","vcodec":"avc1.42001E","acodec":"mp4a.40.2","width":640,"height":360,"fps":30,"filesize_approx":5000000},
        {"format_id":"137","ext":"mp4","protocol":"https","vcodec":"avc1.640028","acodec":"none","width":1920,"height":1080,"fps":30,"filesize":40000000},
        {"format_id":"248","ext":"webm","protocol":"https","vcodec":"vp9","acodec":"none","width":1920,"height":1080,"fps":30,"filesize":20000000},
        {"format_id":"313","ext":"webm","protocol":"https","vcodec":"vp9","acodec":"none","width":3840,"height":2160,"fps":30,"tbr":12000.0},
        {"format_id":"401","ext":"mp4","protocol":"https","vcodec":"av01.0.12M.08","acodec":"none","width":3840,"height":2160,"fps":60,"filesize":70000000},
        {"format_id":"drm","ext":"mp4","protocol":"https","vcodec":"avc1.640028","acodec":"mp4a.40.2","width":7680,"height":4320,"has_drm":true},
        {"format_id":"rtmp","ext":"flv","protocol":"rtmp","vcodec":"h264","acodec":"aac","width":2560,"height":1440}]"""
    private val video = """{"_type":"video","id":"1","title":" A video ","channel":"Someone","webpage_url":"https://videos.example/watch?v=1",
        "duration":100,"thumbnail":"https://img.example/1.jpg","live_status":"not_live","formats":$formats}"""

    private fun extractor(tool: YtDlp, api: Int = 36) = SiteExtractor(tool, MuxSupport(api))

    @Test
    fun offersEveryResolutionThePhoneCanSave() = runBlocking {
        val item = extractor(FakeYtDlp.json(video)).inspect(link).items.single()
        assertEquals(listOf("A video", "Someone", "https://videos.example/watch?v=1"), listOf(item.title, item.source, item.url))
        assertEquals(listOf("360p", "1080p", "2160p", "2160p60", "Audio 129 kbps"), item.qualities.map { it.label })
        assertEquals(listOf("18", "137+140", "313+251", "401+140", "140"), item.qualities.map { it.id })
        assertEquals(listOf("mp4", "mp4", "webm", "mp4", "m4a"), item.qualities.map { it.fileExtension })
        assertEquals(listOf(5_000_000L, 41_600_000L, 151_700_000L, 71_600_000L, 1_600_000L), item.qualities.map { it.bytes })
        assertEquals(listOf(true, false, true, false, false), item.qualities.map { it.estimated })
        assertEquals(Plan.Site(link, null, listOf("137", "140")), item.qualities[1].plan)
        assertEquals("137+140", item.defaultQuality?.id)
        assertEquals(Kind.AUDIO, item.qualities.last().kind)
    }

    @Test
    fun hidesWhatAnOlderAndroidCannotJoin() = runBlocking {
        val labels = extractor(FakeYtDlp.json(video), api = 28).inspect(link).items.single().qualities.map { it.label }
        assertEquals(listOf("360p", "1080p", "Audio 129 kbps"), labels)
    }

    @Test
    fun listsPlaylistEntriesAndResolvesOnlyThePickedOne() = runBlocking {
        val playlist = """{"_type":"playlist","title":"Mix","entries":[
            {"_type":"url","ie_key":"X","id":"a","url":"https://videos.example/watch?v=a","title":"First","duration":5.0,"uploader":"Someone"},
            {"_type":"url","id":"p","url":"https://videos.example/watch?v=p","title":"[Private video]"},
            {"_type":"playlist","entries":[{"_type":"url","id":"b","url":"https://videos.example/watch?v=b","title":"Second"}]}]}"""
        val tool = FakeYtDlp { arguments, _ -> YtDlp.Result(true, if ("--flat-playlist" in arguments) playlist else video, "") }
        val found = extractor(tool).inspect("https://videos.example/list")
        assertEquals("Mix", found.title)
        assertEquals(listOf("First", "Second"), found.items.map { it.title })
        assertEquals(1, tool.commands.size)
        val item = extractor(tool).resolve(found.items[1])
        assertEquals("b", item.id)
        assertEquals(2, item.playlistIndex)
        assertEquals("https://videos.example/watch?v=b", tool.commands.last().last())
        assertEquals(5, item.qualities.size)
    }

    @Test
    fun keepsThePositionOfVideosEmbeddedInOnePage() = runBlocking {
        val page = """{"_type":"playlist","id":"multi","title":"Two clips","entries":[
            {"id":"multi-1","title":"Two clips (1)","url":"https://site.example/a.mp4","playlist_index":1,"webpage_url":"https://site.example/multi",
             "formats":[{"format_id":"360p","ext":"mp4","protocol":"http","vcodec":null,"acodec":null,"height":360},{"format_id":"720p","ext":"mp4","protocol":"http","height":720}]},
            {"id":"multi-2","title":"Two clips (2)","playlist_index":2,"formats":[
             {"format_id":"hls-snd","ext":"mp4","protocol":"m3u8_native","vcodec":"none","acodec":null},
             {"format_id":"hls-7759","ext":"mp4","protocol":"m3u8_native","vcodec":"avc1.42c01f","acodec":"none","width":1280,"height":720,"tbr":7759.699}]}]}"""
        val items = extractor(FakeYtDlp.json(page)).inspect("https://site.example/multi").items
        assertEquals(listOf("360p", "720p"), items[0].qualities.map { it.label })
        assertEquals(Plan.Site("https://site.example/multi", 2, listOf("hls-7759", "hls-snd")), items[1].qualities[0].plan)
        assertNull(items[1].qualities[0].bytes)
        val timed = extractor(FakeYtDlp.json(page.replace("\"playlist_index\":2", "\"playlist_index\":2,\"duration\":8"))).inspect("https://site.example/multi").items[1]
        assertEquals("The stream's bitrate gives the size although its sound has none", 7_759_699L, timed.qualities[0].bytes)
        assertTrue(timed.qualities[0].estimated)
    }

    @Test
    fun refusesLiveAndEmptyResults() = runBlocking {
        assertFails(EngineError.LIVE) { extractor(FakeYtDlp.json(video.replace("not_live", "is_live"))).inspect(link) }
        assertFails(EngineError.NO_MEDIA) { extractor(FakeYtDlp.json("""{"_type":"playlist","entries":[]}""")).inspect(link) }
        assertFails(EngineError.NO_MEDIA) { extractor(FakeYtDlp.json("null")).inspect(link) }
        assertFails(EngineError.NO_MEDIA) { extractor(FakeYtDlp.json("""{"id":"1","title":"x","formats":[]}""")).inspect(link) }
    }

    @Test
    fun turnsYtDlpErrorsIntoPlainReasons() {
        val messages = mapOf(
            "[generic] Unsupported URL: https://site.example/live/login" to EngineError.NO_MEDIA,
            "[x] 1: This video is DRM protected" to EngineError.PROTECTED,
            "[x] 1: This video is only available for registered users. Use --cookies" to EngineError.SIGN_IN_REQUIRED,
            "[youtube] 1: Sign in to confirm your age. This video may be inappropriate" to EngineError.SIGN_IN_REQUIRED,
            "[youtube] 1: Private video. Sign in if you've been granted access" to EngineError.SIGN_IN_REQUIRED,
            "[youtube] 1: Sign in to confirm you\u2019re not a bot. Use --cookies" to EngineError.REFUSED,
            "[x] 1: This video is not available from your location due to geo restriction" to EngineError.REGION_BLOCKED,
            "[youtube] 1: Video unavailable. The uploader has not made this video available in your country" to EngineError.REGION_BLOCKED,
            "[youtube] 1: Video unavailable" to EngineError.NOT_FOUND,
            "[youtube] 1: This live event will begin in 3 hours." to EngineError.LIVE,
            "[x] 1: The channel is not currently live" to EngineError.NO_MEDIA,
            "[generic] missing: Unable to download webpage: HTTP Error 404: Not Found (caused by <HTTPError 404: Not Found>)" to EngineError.NOT_FOUND,
            "unable to download video data: HTTP Error 403: Forbidden" to EngineError.REFUSED,
            "[x] Unable to download webpage: HTTP Error 429: Too Many Requests" to EngineError.RATE_LIMITED,
            "[x] Unable to download webpage: HTTP Error 502: Bad Gateway" to EngineError.SITE_ERROR,
            "[x] Unable to download webpage: The read operation timed out" to EngineError.TIMEOUT,
            "[x] Unable to download webpage: <urlopen error [Errno 7] No address associated with hostname>" to EngineError.SITE_NOT_FOUND,
            "[x] Unable to download webpage: [Errno 104] Connection reset by peer" to EngineError.CONNECTION,
            "unable to write data: [Errno 28] No space left on device" to EngineError.NO_SPACE,
            "[x] 1: Unable to extract player data; please report this issue on GitHub. Confirm you are on the latest version" to EngineError.SITE_CHANGED,
            "[generic] clip: Requested format is not available. Use --list-formats for a list of available formats" to EngineError.NOT_FOUND,
            "Something new" to EngineError.UNKNOWN,
        )
        for ((message, error) in messages) assertEquals(message, error, SiteExtractor.errorOf("[debug] noise\nERROR: $message\n"))
    }

    @Test
    fun neverAsksForAccountsCookiesOrProtectedMedia() {
        val arguments = SiteExtractor.downloadArguments(Plan.Site(link, 3, listOf("137", "140")), File("/data/work"))
        assertTrue(arguments.containsAll(listOf("--ignore-config", "--no-cookies", "--no-cookies-from-browser", "--no-remote-components")))
        assertEquals("never", arguments[arguments.indexOf("--xff") + 1])
        assertEquals("3", arguments[arguments.indexOf("--playlist-items") + 1])
        assertEquals("137,140", arguments[arguments.indexOf("--format") + 1])
        assertEquals(link, arguments.last())
        val forbidden = listOf("--cookies", "--cookies-from-browser", "--username", "--password", "--netrc", "--allow-unplayable-formats", "--update", "-U", "--exec", "--proxy")
        assertFalse(arguments.any { it in forbidden })
    }

    @Test
    fun fallsBackToThePageWhenYtDlpDoesNotKnowTheSite() = runBlocking {
        FixtureServer().use { server ->
            server.file("/v.mp4", "video/mp4", Media.mp4()).text("/page", "text/html", "<video src=v.mp4></video>").text("/none", "text/html", "<p>")
            val native = NativeExtractor(Http(), MuxSupport(36))
            val unknown = FakeYtDlp.error("ERROR: [generic] Unsupported URL: x")
            assertEquals("1080p", LinkExtractor(native, extractor(unknown)).inspect("${server.url}/page").items.single().qualities.single().label)
            assertFails(EngineError.PROTECTED) { LinkExtractor(native, extractor(FakeYtDlp.error("ERROR: This video is DRM protected"))).inspect("${server.url}/page") }
            assertFails(EngineError.NO_MEDIA) { LinkExtractor(native, extractor(unknown)).inspect("${server.url}/none") }
            assertFails(EngineError.NEEDS_FULL_EDITION) { LinkExtractor(native, null).inspect("${server.url}/none") }

            val direct = FakeYtDlp.json(video)
            LinkExtractor(native, extractor(direct)).inspect("${server.url}/v.mp4")
            assertTrue("A direct file must not start Python", direct.commands.isEmpty())
            server.on("/picky") { FixtureServer.Reply(403) }
            assertEquals("A video", LinkExtractor(native, extractor(direct)).inspect("${server.url}/picky").title)
        }
    }
}
