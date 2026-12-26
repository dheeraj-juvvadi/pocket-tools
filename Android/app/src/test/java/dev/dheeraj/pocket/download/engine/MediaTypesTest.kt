package dev.dheeraj.pocket.download.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaTypesTest {
    @Test
    fun recognisesContainersByTheirFirstBytes() {
        assertEquals("mp4", MediaTypes.sniff(Media.mp4()))
        assertEquals("webm", MediaTypes.sniff(Media.webm()))
        assertEquals("ts", MediaTypes.sniff(Media.transportStream(4)))
        assertEquals("mp3", MediaTypes.sniff("ID3....".toByteArray()))
        assertEquals("opus", MediaTypes.sniff("OggS....OpusHead".toByteArray()))
        assertEquals("flac", MediaTypes.sniff("fLaC".toByteArray()))
        assertEquals("aac", MediaTypes.sniff(byteArrayOf(0xFF.toByte(), 0xF1.toByte(), 0x50, 0x80.toByte())))
        assertNull(MediaTypes.sniff("<!doctype html>".toByteArray()))
        assertNull(MediaTypes.sniff(ByteArray(0)))
    }

    @Test
    fun readsCodecsFromEverySpelling() {
        assertEquals(Codec.H264, Codec.of("avc1.640028"))
        assertEquals(Codec.H264, Codec.of("video/avc"))
        assertEquals(Codec.HEVC, Codec.of("hvc1.1.6.L93"))
        assertEquals(Codec.AV1, Codec.of("av01.0.05M.08"))
        assertEquals(Codec.VP9, Codec.of("video/x-vnd.on2.vp9"))
        assertEquals(Codec.AAC, Codec.of("audio/mp4a-latm"))
        assertEquals(Codec.MP3, Codec.of("audio/mpeg"))
        assertEquals(Codec.OPUS, Codec.of("opus"))
        assertNull(Codec.of("none"))
        assertNull(Codec.of(null))
    }

    @Test
    fun onlyOffersPairsTheMuxerCanWrite() {
        val oldest = MuxSupport(26)
        val current = MuxSupport(36)
        assertEquals(Container.MP4, oldest.container(Codec.H264, Codec.AAC))
        assertEquals(Container.MP4, oldest.container(Codec.HEVC, null))
        assertEquals(Container.WEBM, oldest.container(Codec.VP9, Codec.VORBIS))
        assertNull(oldest.container(Codec.VP9, Codec.OPUS))
        assertNull(oldest.container(Codec.AV1, Codec.AAC))
        assertEquals(Container.WEBM, MuxSupport(29).container(Codec.VP9, Codec.OPUS))
        assertEquals(Container.MP4, MuxSupport(34).container(Codec.AV1, Codec.AAC))
        assertNull(current.container(Codec.VP9, Codec.AAC))
        assertNull(current.container(Codec.H264, Codec.OPUS))
        assertNull(current.container(Codec.H264, Codec.AC3))
    }

    @Test
    fun namesResolutionsTheWayPeopleDo() {
        assertEquals(1080, Resolution.lines(1920, 1080))
        assertEquals(1080, Resolution.lines(1080, 1920))
        assertEquals(1080, Resolution.lines(1920, 800))
        assertEquals(1080, Resolution.lines(1920, 1088))
        assertEquals(480, Resolution.lines(854, 480))
        assertEquals(720, Resolution.lines(null, 720))
        assertNull(Resolution.lines(null, null))
        assertEquals("1080p60", Resolution.label(1080, 59.94))
        assertEquals("720p", Resolution.label(720, 29.97))
    }

    @Test
    fun readsResolutionsOutOfLabelsButNotOutOfIds() {
        assertEquals(720, Resolution.fromName("holiday 720p"))
        assertEquals(1080, Resolution.fromLabel("HD 1080"))
        assertEquals(480, Resolution.fromLabel("480"))
        assertNull(Resolution.fromName("1234"))
        assertNull(Resolution.fromLabel("English"))
    }

    @Test
    fun keepsOneChoicePerResolutionAndPrefersPlayableOnes() {
        fun video(id: String, height: Int?, codec: Codec, fps: Double = 30.0) = Quality(
            id, Quality.Kind.VIDEO, "x", height, fps, "mp4", codec.label, plan = Plan.Hls("https://example.com/$id", null, null),
        )
        val sound = Quality("a", Quality.Kind.AUDIO, "Audio", fileExtension = "m4a", plan = Plan.File("https://example.com/a", null))
        val sorted = Qualities.arrange(
            listOf(sound, video("av1", 1080, Codec.AV1), video("avc", 1080, Codec.H264), video("fast", 1080, Codec.VP9, 60.0), video("small", 360, Codec.H264)),
        )
        assertEquals(listOf("small", "avc", "fast", "a"), sorted.map { it.id })
        val item = MediaItem("1", "t", "s", "u", qualities = sorted)
        assertEquals("fast", item.defaultQuality?.id)
        assertEquals("big", item.copy(qualities = listOf(video("big", 2160, Codec.VP9), sound)).defaultQuality?.id)
        assertEquals("a", item.copy(qualities = listOf(sound)).defaultQuality?.id)
    }

    @Test
    fun cleansFileNames() {
        assertEquals("a b c d", FileNames.clean("a/b:c?  d..."))
        assertEquals("Video", FileNames.clean(" ../ "))
        assertEquals("Video", FileNames.clean(""))
        assertEquals("exe.4pm", FileNames.clean("\u202Eexe.4pm"))
        assertEquals("నమస్తే 👨‍👩‍👧", FileNames.clean("నమస్తే 👨‍👩‍👧"))
        val long = FileNames.clean("🎬".repeat(200))
        assertTrue(long.toByteArray().size <= 180)
        assertTrue(long.codePoints().allMatch { it == 0x1F3AC })
    }
}
