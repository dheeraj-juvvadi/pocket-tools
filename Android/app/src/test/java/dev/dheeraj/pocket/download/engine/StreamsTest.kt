package dev.dheeraj.pocket.download.engine

import java.nio.ByteBuffer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StreamsTest {
    private val page = "https://cdn.example/v/index.m3u8"

    @Test
    fun readsVariantsAndTheirSeparateSound() {
        val master = Hls.master(
            """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aac",NAME="Hindi",DEFAULT=NO,URI="hi.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aac",NAME="Telugu, original",DEFAULT=YES,URI="te.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="muxed",NAME="Inside the video",DEFAULT=YES
            #EXT-X-STREAM-INF:BANDWIDTH=5000000,AVERAGE-BANDWIDTH=4000000,RESOLUTION=1920x1080,FRAME-RATE=59.940,CODECS="avc1.640028,mp4a.40.2",AUDIO="aac"
            high.m3u8?t=1
            #EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=640x360,AUDIO="muxed"
            low.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=64000,CODECS="mp4a.40.5"
            sound.m3u8
            #EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=100,URI="frames.m3u8"
            """.trimIndent(),
            page,
        )
        assertEquals(listOf("high.m3u8?t=1", "low.m3u8", "sound.m3u8").map { "https://cdn.example/v/$it" }, master.variants.map { it.url })
        assertEquals(mapOf("aac" to "https://cdn.example/v/te.m3u8"), master.audio)
        val high = master.variants[0]
        assertEquals(4_000_000L, high.bandwidth)
        assertEquals(listOf(1920, 1080), listOf(high.width, high.height))
        assertEquals(listOf(Codec.H264, Codec.AAC), listOf(high.video, high.audio))
        assertEquals(listOf(false, false, true), master.variants.map { it.audioOnly })
    }

    @Test
    fun followsByteRangesAndTheHeaderSegment() {
        val media = Hls.media(
            """
            #EXTM3U
            #EXT-X-MAP:URI="all.mp4",BYTERANGE="700@0"
            #EXTINF:4.0,
            #EXT-X-BYTERANGE:1000@700
            all.mp4
            #EXTINF:4.5,
            #EXT-X-BYTERANGE:500
            all.mp4
            #EXT-X-GAP
            #EXTINF:4.0,
            missing.mp4
            #EXT-X-ENDLIST
            """.trimIndent(),
            page,
        )
        val file = "https://cdn.example/v/all.mp4"
        assertEquals(listOf(Piece(file, 0, 700), Piece(file, 700, 1000, 4.0), Piece(file, 1700, 500, 4.5)), media.pieces)
        assertEquals(8.5, media.seconds, 0.0)
    }

    @Test
    fun refusesProtectedLiveAndSplicedStreams() = runBlocking {
        fun media(vararg lines: String) = Hls.media((listOf("#EXTM3U") + lines).joinToString("\n"), page)
        val end = "#EXT-X-ENDLIST"
        assertFails(EngineError.PROTECTED) { media("#EXT-X-KEY:METHOD=AES-128,URI=\"key\"", "#EXTINF:4,", "a.ts", end) }
        assertFails(EngineError.PROTECTED) { media("#EXT-X-KEY:METHOD=SAMPLE-AES,KEYFORMAT=\"com.apple.streamingkeydelivery\"", "#EXTINF:4,", "a.ts", end) }
        assertFails(EngineError.LIVE) { media("#EXTINF:4,", "a.ts") }
        assertFails(EngineError.UNSUPPORTED) { media("#EXT-X-MAP:URI=\"1.mp4\"", "#EXTINF:4,", "a.m4s", "#EXT-X-MAP:URI=\"2.mp4\"", "#EXTINF:4,", "b.m4s", end) }
        assertFails(EngineError.NO_MEDIA) { media(end) }
        assertFails(EngineError.PROTECTED) { Hls.master("#EXTM3U\n#EXT-X-SESSION-KEY:METHOD=SAMPLE-AES\n#EXT-X-STREAM-INF:BANDWIDTH=1\na.m3u8", page) }
        assertEquals(1, media("#EXT-X-KEY:METHOD=NONE", "#EXTINF:4,", "a.ts", end).pieces.size)
    }

    private fun mpd(body: String, attributes: String = "type=\"static\" mediaPresentationDuration=\"PT10S\"") =
        Dash.parse("<?xml version=\"1.0\"?>\n<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" $attributes>$body</MPD>", "https://cdn.example/d/m.mpd")

    @Test
    fun expandsATimelineTemplate() {
        val manifest = mpd(
            """
            <Period><AdaptationSet contentType="video" frameRate="30000/1001">
              <SegmentTemplate timescale="1000" initialization="${'$'}RepresentationID${'$'}/init.mp4" media="${'$'}RepresentationID${'$'}/${'$'}Time${'$'}.m4s">
                <SegmentTimeline><S t="500" d="4000" r="1"/><S d="1500"/></SegmentTimeline></SegmentTemplate>
              <Representation id="v1" bandwidth="800000" width="1280" height="720" codecs="avc1.4d401f"/>
            </AdaptationSet><AdaptationSet mimeType="image/jpeg"><Representation id="thumbs"/></AdaptationSet></Period>
            """,
        )
        val track = manifest.tracks.single()
        assertEquals("0/v1", track.id)
        assertEquals(listOf("init.mp4", "500.m4s", "4500.m4s", "8500.m4s").map { "https://cdn.example/d/v1/$it" }, track.pieces.map { it.url })
        assertEquals(listOf(0.0, 4.0, 4.0, 1.5), track.pieces.map { it.seconds })
        assertEquals(29.97, track.fps!!, 0.01)
        assertEquals(Codec.H264, track.codec)
    }

    @Test
    fun expandsNumberedAndOpenEndedTemplates() {
        val numbered = mpd(
            """<Period><BaseURL>media/</BaseURL><AdaptationSet mimeType="audio/mp4"><Representation id="a" bandwidth="1" codecs="mp4a.40.2">
            <SegmentTemplate timescale="10" duration="40" startNumber="7" media="s-${'$'}Number%03d${'$'}-${'$'}Bandwidth${'$'}.m4s"/></Representation></AdaptationSet></Period>""",
        )
        assertEquals(listOf("s-007-1", "s-008-1", "s-009-1").map { "https://cdn.example/d/media/$it.m4s" }, numbered.tracks[0].pieces.map { it.url })
        val open = mpd(
            """<Period><AdaptationSet contentType="audio"><SegmentTemplate media="${'$'}Time${'$'}"><SegmentTimeline><S t="0" d="3" r="-1"/></SegmentTimeline></SegmentTemplate>
            <Representation id="a"/></AdaptationSet></Period>""",
        )
        assertEquals(4, open.tracks[0].pieces.size)
    }

    @Test
    fun readsSegmentListsAndWholeFiles() {
        val list = mpd(
            """<Period><AdaptationSet contentType="video"><Representation id="v"><BaseURL>one.mp4</BaseURL><SegmentList timescale="1" duration="5">
            <Initialization range="0-99"/><SegmentURL mediaRange="100-299"/><SegmentURL media="two.mp4"/></SegmentList></Representation></AdaptationSet></Period>""",
        )
        val base = "https://cdn.example/d"
        assertEquals(listOf(Piece("$base/one.mp4", 0, 100), Piece("$base/one.mp4", 100, 200, 5.0), Piece("$base/two.mp4", null, null, 5.0)), list.tracks[0].pieces)
        val whole = mpd("""<Period><AdaptationSet contentType="audio"><Representation id="a"><BaseURL>all.m4a</BaseURL><SegmentBase indexRange="1-2"/></Representation></AdaptationSet></Period>""")
        assertEquals("$base/all.m4a", whole.tracks[0].pieces.single().url)
    }

    @Test
    fun refusesManifestsItCannotSave() = runBlocking {
        val set = """<AdaptationSet contentType="video"><ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011"/><Representation id="v"><BaseURL>a.mp4</BaseURL></Representation></AdaptationSet>"""
        assertFails(EngineError.PROTECTED) { mpd("<Period>$set</Period>") }
        assertFails(EngineError.LIVE) { mpd("<Period/>", "type=\"dynamic\"") }
        assertFails(EngineError.UNSUPPORTED) { mpd("<Period/><Period/>") }
        assertFails(EngineError.NO_MEDIA) { mpd("<Period/>") }
        assertFails(EngineError.UNSUPPORTED) { Dash.parse("<MPD", page) }
        assertFails(EngineError.UNSUPPORTED) { Dash.parse("<!DOCTYPE MPD [<!ENTITY a \"b\">]><MPD>&a;</MPD>", page) }
        assertFails(EngineError.UNSUPPORTED) {
            mpd("""<Period><AdaptationSet contentType="video"><Representation id="v"><SegmentTemplate timescale="1000000" duration="1" media="a${'$'}Number${'$'}"/></Representation></AdaptationSet></Period>""")
        }
    }

    @Test
    fun keepsTracksOnOneClockInStep() {
        assertEquals(listOf(100L, 100L), PlatformMuxer.shifts(listOf(150, 100), sameSource = true))
        assertEquals(listOf(0L, 0L), PlatformMuxer.shifts(listOf(0, 80_000), sameSource = false))
        assertEquals(listOf(0L, 9_000_000L), PlatformMuxer.shifts(listOf(0, 9_000_000), sameSource = false))
        assertEquals(listOf(0L, 0L), PlatformMuxer.shifts(listOf(0, 9_000_000), sameSource = true))
        assertNull(MuxSupport(36).container(Codec.VP9, Codec.AAC))
        assertEquals("Nothing waits without reordering", 0L, PlatformMuxer.reorderDelay(listOf(0, 40_000, 80_000)))
        assertEquals("The last B-frame waits for the P-frame before it", 100_200L, PlatformMuxer.reorderDelay(listOf(0, 133_000, 66_000, 33_000, 100_000).map { it.toLong() }))
    }

    /** An AAC frame the way a transport stream carries it. */
    private fun adts(body: ByteArray, checksum: Boolean = false): ByteArray {
        val length = body.size + if (checksum) 9 else 7
        val head = intArrayOf(0xFF, if (checksum) 0xF0 else 0xF1, 0x5C, 0x40 or (length shr 11), length shr 3 and 0xFF, length and 7 shl 5 or 0x1F, 0xFC)
        return ByteArray(head.size) { head[it].toByte() } + ByteArray(length - body.size - 7) + body
    }

    @Test
    fun separatesAacFramesFromTheirHeaders() {
        val bodies = listOf(Media.noise(300), Media.noise(2_100, seed = 2), Media.noise(5, seed = 3))
        val sample = adts(bodies[0]) + adts(bodies[1], checksum = true) + adts(bodies[2])
        fun frames(bytes: ByteArray) = Adts.frames(ByteBuffer.wrap(bytes), bytes.size).map { bytes.copyOfRange(it.offset, it.offset + it.size).toList() }
        assertEquals(bodies.map { it.toList() }, frames(sample))
        assertEquals("A frame cut short is left out", bodies.take(2).map { it.toList() }, frames(sample.copyOf(sample.size - 1)))
        assertEquals("Plain AAC is passed on as it is", emptyList<List<Byte>>(), frames(byteArrayOf(0x21, 0x1B) + Media.noise(200)))
        assertEquals(emptyList<List<Byte>>(), frames(ByteArray(0)))
    }
}
