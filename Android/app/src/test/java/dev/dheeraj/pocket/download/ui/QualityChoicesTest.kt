package dev.dheeraj.pocket.download.ui

import dev.dheeraj.pocket.download.engine.MediaItem
import dev.dheeraj.pocket.download.engine.Plan
import dev.dheeraj.pocket.download.engine.Quality
import dev.dheeraj.pocket.download.engine.Quality.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

private const val LINK = "https://media.example.org/movie.mp4"

internal fun video(height: Int?, bytes: Long? = null, rate: Int = 24, estimate: Boolean = false) =
    Quality(
        id = "video-$height-$rate", kind = Kind.VIDEO,
        label = if (height == null) "Original" else "${height}p" + (if (rate > 31) rate.toString() else ""),
        height = height, fps = rate.toDouble(), fileExtension = "mp4", codec = "H.264",
        bytes = bytes, estimated = estimate, plan = Plan.File(LINK, null)
    )

internal val sound = Quality(
    id = "audio", kind = Kind.AUDIO, label = "Audio 129 kbps", fileExtension = "m4a",
    bytes = 4_253_263, plan = Plan.File("https://media.example.org/sound.m4a", null)
)

internal fun film(vararg options: Quality, id: String = "film") = MediaItem(
    id = id, title = "CHARGE", source = "Blender Studio", url = LINK, qualities = options.toList()
)

class QualityChoicesTest {
    @Test fun decimalSizesRespectEstimatesAndMissingTracks() {
        assertEquals("44.1 MB", formatBytes(44_087_034))
        assertEquals("123 MB", formatBytes(122_834_332))
        assertEquals("1.39 GB", formatBytes(1_391_000_000))
        assertEquals("1 MB", formatBytes(999_999))
        assertEquals("~44 MB", MediaSize(44_087_034, true).label)
        assertEquals("About 4.3 MB", MediaSize(4_253_263, true).spoken)
        assertEquals("Size unknown", MediaSize(null, true).label)
        assertNull(combinedSize(listOf(sound, video(1080))).bytes)
        assertNull(combinedSize(listOf(video(720, Long.MAX_VALUE), sound)).bytes)
        assertEquals(MediaSize(6_253_263, true), combinedSize(listOf(sound, video(720, 2_000_000, estimate = true))))
        assertEquals("4:23", mediaTime(263.0))
        assertEquals("1:00:00", mediaTime(3599.7))
        assertNull(mediaTime(Double.NaN))
    }

    @Test fun realStopsRetainHighFrameRatesAndUsePreferencesOnlyWherePossible() {
        val normal = video(1080)
        val high = video(1080, rate = 60)
        val choices = qualityChoices(mapOf(0 to film(video(360), normal, high, video(2160), sound)))
        assertEquals(listOf("Audio", "360", "1080", "1080p·60", "4K"), choices.map { it.label })
        assertEquals(0, choices.preferredIndex(1080, true))
        assertEquals(1, choices.preferredIndex(240, false))
        assertEquals(1, choices.preferredIndex(720, false))
        assertEquals(3, choices.preferredIndex(1080, false))
        assertEquals(4, choices.preferredIndex(0, false))
        assertSame(normal, choices[2].picks.getValue(0).quality)
        assertSame(high, choices[3].picks.getValue(0).quality)
        assertEquals(2, choices.preferredIndex(0, true, choices[2].level))
    }

    @Test fun reportingUsesActualPerItemLimitsAndPreservesRepeatedEntries() {
        val small = video(720, 18_749_974)
        val large = video(1080, 44_087_034)
        val choices = qualityChoices(mapOf(0 to film(small), 3 to film(large), 4 to film(large)))
        val atHd = choices.first()
        val atFullHd = choices.last()
        assertEquals(listOf("720", "1080"), choices.map { it.label })
        assertEquals(mapOf(3 to "1080p min", 4 to "1080p min"), atHd.limits)
        assertEquals(mapOf(0 to "720p max"), atFullHd.limits)
        assertEquals("1 of 3 limited to 720p.", atFullHd.consequence(choices, 1080))
        assertSame(small, atFullHd.picks.getValue(0).quality)
        assertEquals(106_924_042L, atFullHd.size.bytes)
    }

    @Test fun neverInventsAnAudioStopAndHandlesOriginalOnlyAndMixedFiles() {
        val original = video(null)
        val only = qualityChoices(mapOf(0 to film(original)))
        assertEquals("Original", only.single().reading)
        assertEquals(0, only.preferredIndex(0, true))
        val mixed = qualityChoices(mapOf(0 to film(original), 1 to film(sound))).single()
        assertEquals("Mixed", mixed.reading)
        assertSame(original, mixed.picks.getValue(0).quality)
        assertSame(sound, mixed.picks.getValue(1).quality)
        assertNull(mixed.size.bytes)
        assertTrue(qualityChoices(mapOf(0 to film(), 1 to film(sound))).isEmpty())
    }

    @Test fun theSourceOriginalIsSelectableAlongsideLabelledResolutions() {
        val original = video(null)
        val choices = qualityChoices(mapOf(0 to film(original, video(720), video(1080), sound)))
        assertEquals(listOf("Audio", "Original", "720", "1080"), choices.map { it.label })
        assertSame(original, choices[1].picks.getValue(0).quality)
        assertEquals(2, choices.preferredIndex(720, true, QualityLevel(Kind.VIDEO, 900)))
    }

    @Test fun estimatesStayMarkedAndExactFilesIncludeTemporarySpace() {
        val estimate = qualityChoices(mapOf(0 to film(video(720, 18_749_974, estimate = true)))).single()
        val exact = qualityChoices(mapOf(0 to film(video(720, 18_749_974)))).single()
        assertEquals("~19 MB", estimate.size.label)
        assertEquals(18_749_974L, estimate.spaceRequired)
        assertEquals(37_499_948L, exact.spaceRequired)
    }

    @Test fun sizeComparisonIsBasedOnRealTracksWithMatchingRates() {
        val choices = qualityChoices(mapOf(0 to film(
            video(720, 18_749_974), video(1080, 44_087_034), video(2160, 122_834_332)
        )))
        assertEquals("Less than half the size of 1080p.", choices.first().consequence(choices, 1080))
        assertNull(choices[1].consequence(choices, 1080))
        assertEquals("Higher resolution than this screen.", choices.last().consequence(choices, 1080))
        val estimates = qualityChoices(mapOf(0 to film(video(720, 5_000_000, estimate = true), video(1080, 44_087_034))))
        assertNull(estimates.first().consequence(estimates, 1080))
    }
}
