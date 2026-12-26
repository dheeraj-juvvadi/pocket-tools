package dev.dheeraj.pocket.video

import android.content.ContentValues
import android.graphics.BitmapFactory
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID

/** A three-second generated colour chart, 12 fps with three sync frames and one silent AAC track. */
@RunWith(AndroidJUnit4::class)
class VideoRoundTripTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val context = runner.targetContext
    private val resolver = context.contentResolver
    private val exporter = Exporter(context)

    private fun insertVideo(): Uri {
        val info = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "pocket-test-" + UUID.randomUUID() + ".mp4")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        return requireNotNull(resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, info))
    }

    private fun withClip(asset: String = "colour-test.mp4", test: suspend (VideoSource, Film, MutableList<File>) -> Unit) {
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        val uri = insertVideo()
        val files = mutableListOf<File>()
        try {
            runner.context.assets.open(asset).use { original ->
                resolver.openOutputStream(uri)!!.use { original.copyTo(it) }
            }
            val input = VideoSource(context, uri)
            val film = input.read(exporter::wrapper)
            assertEquals("video/avc", film.picture.mime)
            assertEquals("audio/mp4a-latm", film.sound?.mime)
            assertTrue(film.soundFits)
            if (asset == "colour-test.mp4") {
                assertEquals(224, film.width)
                assertEquals(128, film.height)
            }
            runBlocking { test(input, film, files) }
        } finally {
            files.forEach { it.delete() }
            resolver.delete(uri, null, null)
        }
    }

    private fun tracks(file: File): List<String> {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.path)
            return List(extractor.trackCount) { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty() }
        } finally { extractor.release() }
    }

    private fun samples(source: VideoSource): List<ByteArray> {
        val read = MediaExtractor()
        return try {
            source.open().use { fd ->
                read.setDataSource(fd)
                read.selectTrack((0 until read.trackCount).first { read.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == "video/avc" })
                val buffer = ByteBuffer.allocate(256 * 1024)
                buildList {
                    while (read.sampleTrackIndex != -1) {
                        buffer.clear()
                        val count = read.readSampleData(buffer, 0)
                        if (count <= 0) break
                        buffer.position(0)
                        add(ByteArray(count).also { buffer.get(it) })
                        read.advance()
                    }
                }
            }
        } finally { read.release() }
    }

    @Test fun exportedKeyframeRangeRetainsEveryEncodedFrameAndTheSource() = withClip { source, film, files ->
        val original = samples(source)
        assertEquals(36, original.size)
        FrameIndex(source, film).use { reader ->
            val run = reader.wholeRun(100) {}!!
            assertTrue(run.whole)
            assertArrayEquals(longArrayOf(0, 1_000_000, 2_000_000), run.times)
            assertNotNull(reader.windowAround(1_423_000) {})
        }
        val draft = exporter.copy(source,film,VideoTool.Trim,1_000_000,2_000_000) {}
        files.add(draft.file)
        assertTrue("audio stays with the trim", "audio/mp4a-latm" in tracks(draft.file))
        val uri = insertVideo()
        try {
            val saved = exporter.deliver(draft, uri, source) {}
            assertEquals(draft.file.length(), saved.bytes)
            val copy = VideoSource(context, uri)
            val written = samples(copy)
            assertEquals(12, written.size)
            for (i in written.indices) assertArrayEquals(original[i + 12], written[i])
            assertTrue(copy.read(exporter::wrapper).lengthUs in 950_000L..1_050_000L)
            var refused = false
            try { exporter.deliver(draft, source.uri, source) {} } catch (_: VideoProblem) { refused = true }
            assertTrue(refused)
            assertEquals(36, samples(source).size)
        } finally { resolver.delete(uri, null, null) }
    }

    @Test fun portraitRotationAndFiveSecondKeyframesSurviveATrim() = withClip("portrait-test.mp4") { source, film, files ->
        assertEquals(360, film.width)
        assertEquals(640, film.height)
        assertEquals(90, film.rotation)
        FrameIndex(source, film).use { reader ->
            assertArrayEquals(longArrayOf(0, 5_000_000), reader.wholeRun(24) {}!!.times)
            assertNotNull(reader.windowAround(4_270_000L) {})
        }
        val edge = stripDecodeEdge(film.width, film.height, 75, 148)
        val stills = Stills(source)
        try {
            val tile = requireNotNull(stills.near(3_500_000, edge, edge, exact = true))
            assertTrue("${tile.width} x ${tile.height}", tile.width >= 75 && tile.height >= 147 && tile.height > tile.width)
            tile.recycle()
        } finally { stills.close() }
        val frame = exporter.picture(source, 6_000_000)
        files += frame.file
        val photo = BitmapFactory.decodeFile(frame.file.path)
        assertEquals(360, photo.width)
        assertEquals(640, photo.height)
        photo.recycle()
        val draft = exporter.copy(source, film, VideoTool.Trim, 5_000_000, 8_000_000) {}
        files += draft.file
        val uri = insertVideo()
        try {
            exporter.deliver(draft, uri, source) {}
            val copy = VideoSource(context, uri)
            val output = copy.read(exporter::wrapper)
            assertEquals(film.rotation, output.rotation)
            assertEquals(film.width, output.width)
            assertEquals(film.height, output.height)
            val original = samples(source)
            val clipped = samples(copy)
            assertEquals(36, clipped.size)
            for (i in clipped.indices) assertArrayEquals(original[60 + i], clipped[i])
        } finally { resolver.delete(uri, null, null) }
    }

    @Test fun mutedAndAudioCopiesHaveOnlyTheRequestedStreams() = withClip { source, film, files ->
        val muted = exporter.copy(source,film,VideoTool.Mute,null,null) {}
        files += muted.file
        assertEquals(listOf("video/avc"), tracks(muted.file))
        val audio = exporter.copy(source,film,VideoTool.Audio,null,null) {}
        files += audio.file
        assertEquals(listOf("audio/mp4a-latm"), tracks(audio.file))
    }

    @Test fun frameToolDecodesTheSelectedFrameAtSourceSize() = withClip { source, film, files ->
        val first = exporter.picture(source, film.firstUs)
        files += first.file
        val last = exporter.picture(source, 2_800_000)
        files += last.file
        val a = BitmapFactory.decodeFile(first.file.path)
        val b = BitmapFactory.decodeFile(last.file.path)
        assertEquals(film.width,a.width)
        assertEquals(film.height,b.height)
        assertFalse(a.sameAs(b))
    }
}
