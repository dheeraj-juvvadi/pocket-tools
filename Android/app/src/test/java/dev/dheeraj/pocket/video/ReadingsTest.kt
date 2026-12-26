package dev.dheeraj.pocket.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadingsTest {
    @Test
    fun times() {
        assertEquals("0:00.000", Clock.exact(0))
        assertEquals("0:12.480", Clock.exact(12_480_000))
        assertEquals("0:12.467", Clock.exact(12_466_667))
        assertEquals("1:00.000", Clock.exact(59_999_600))
        assertEquals("59:59.999", Clock.exact(3_599_999_000))
        assertEquals("1:02:34.120", Clock.exact(3_754_120_000))
        assertEquals("0:00.000", Clock.exact(-5))
        assertEquals("0:12.4", Clock.rough(12_480_000))
        assertEquals("1:00.0", Clock.rough(60_099_999))
        assertEquals("0:42", Clock.total(41_800_000))
        assertEquals("1:00:00", Clock.total(3_600_000_000))
    }

    @Test
    fun lengths() {
        assertEquals("0.5 s", Clock.length(500_000))
        assertEquals("12.6 s", Clock.length(12_633_000))
        assertEquals("1 min 0 s", Clock.length(59_960_000))
        assertEquals("4 min 12 s", Clock.length(252_000_000))
        assertEquals("1 h 2 min", Clock.length(3_754_000_000))
    }

    @Test
    fun spokenTimes() {
        assertEquals("0 seconds", Clock.spoken(0))
        assertEquals("1 second", Clock.spoken(1_000_000))
        assertEquals("12.48 seconds", Clock.spoken(12_480_000))
        assertEquals("1 minute 4.5 seconds", Clock.spoken(64_500_000))
        assertEquals("1 hour 2 minutes 34 seconds", Clock.spoken(3_754_000_000))
    }

    @Test
    fun sizes() {
        assertEquals("940 B", Bytes.format(940))
        assertEquals("82 KB", Bytes.format(81_900))
        assertEquals("1.0 MB", Bytes.format(999_600))
        assertEquals("9.9 MB", Bytes.format(9_940_000))
        assertEquals("10 MB", Bytes.format(9_960_000))
        assertEquals("214 MB", Bytes.format(214_400_000))
        assertEquals("1.0 GB", Bytes.format(999_600_000))
        assertEquals("4.3 GB", Bytes.format(4_310_000_000))
        assertEquals(25_000_000L, Bytes.share(100_000_000, 10_000_000, 40_000_000))
        assertNull(Bytes.share(null, 1, 2))
        assertNull(Bytes.share(100, 1, 0))
        assertEquals(960_000L, Bytes.at(192_000, 40_000_000))
        assertNull(Bytes.at(null, 1))
    }

    @Test
    fun namesFollowTheSource() {
        assertEquals("Marina sunset clip.mp4", Names.result(VideoTool.Trim, "Marina sunset.MOV", "mp4"))
        assertEquals("Marina sunset muted.webm", Names.result(VideoTool.Mute, "Marina sunset.webm", "webm"))
        assertEquals("Marina sunset.m4a", Names.result(VideoTool.Audio, "Marina sunset.3gp", "m4a"))
        assertEquals("Marina sunset at 0.12.480.jpg", Names.result(VideoTool.Frame, "Marina sunset.mp4", "jpg", 12_480_000))
        assertEquals("Interview 10.30", Names.base("Interview 10.30"))
        assertEquals("a b c", Names.base("a/b\\c.mp4"))
        assertEquals("Video", Names.base(null))
        assertEquals("Video", Names.base("...mp4"))
        assertEquals("rtl", Names.base("\u202Ertl.mp4"))
    }

    @Test
    fun longNamesFitEveryFileSystem() {
        val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67"
        assertEquals("Joined emoji stay joined", family, Names.base("$family.mp4"))
        for (name in listOf("x".repeat(400), "తిరుపతి ".repeat(40), family.repeat(40))) {
            val result = Names.result(VideoTool.Frame, name, "jpg", 3_754_120_000)
            assertTrue("${result.toByteArray().size}", result.toByteArray().size <= 230)
            assertEquals("No half characters", result, String(result.toByteArray()))
        }
    }

    @Test
    fun tracks() {
        val phone = listOf("video/dolby-vision", "audio/mp4a-latm", "video/hevc", "application/x-metadata")
        assertEquals(2, Tracks.video(phone))
        assertEquals(1, Tracks.audio(phone))
        assertEquals(0, Tracks.video(listOf("video/dolby-vision", "audio/ac3")))
        assertEquals(2, Tracks.audio(listOf("video/avc", "audio/ac3", "audio/mp4a-latm")))
        assertEquals(1, Tracks.audio(listOf("video/avc", "audio/ac3")))
        assertNull(Tracks.video(listOf("audio/mp4a-latm")))
        assertNull(Tracks.audio(listOf("video/avc")))
        assertEquals(Wrapper.WebM, Tracks.wrappers("video/x-vnd.on2.vp9").first())
        assertEquals(listOf(Wrapper.Mp4), Tracks.wrappers("video/avc"))
        assertEquals("44.1 kHz", Tracks.sampleRate(44_100))
        assertEquals("48 kHz", Tracks.sampleRate(48_000))
        assertEquals("H.264", Tracks.codec("video/avc"))
        assertEquals("THEORA", Tracks.codec("video/x-theora"))
    }

    @Test
    fun toolIds() {
        assertEquals(listOf("video-trim", "video-mute", "video-audio", "video-frame"), VideoTool.entries.map { it.id })
        assertEquals(VideoTool.Mute, VideoTool.of("video-mute"))
        assertNull(VideoTool.of("trim"))
    }
}
