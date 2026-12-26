package dev.dheeraj.pocket

import dev.dheeraj.pocket.ui.art
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolSearchTest {
    @Test fun everyTitleCanBeOpenedAndHasADistinctMiniature() {
        val all = ToolCatalog.all
        assertEquals(all, ToolSearch.find("").map { it.tool })
        assertEquals(all.size, all.map { it.art }.toSet().size)
        for (tool in all) {
            assertEquals(tool.title, tool.id, ToolSearch.find(tool.title).first().tool.id)
        }
    }

    @Test fun phrasesKeepTheDirectionOfTheOperation() {
        val expected = mapOf(
            "convert photos to pdf" to "images-to-pdf",
            "turn pdf pages into jpg" to "pdf-to-images",
            "take the audio from a recording" to "video-audio",
            "remove sound from my clip" to "video-mute",
            "download sound from youtube" to "audio",
            "video from a link" to "download",
            "remove location from my images" to "photo-clean",
            "copy text from a screenshot" to "text",
            "sync screenshots with my Mac" to "sift",
            "pair Sift" to "sift",
            "send my screenshots to macbook" to "sift",
            "stitch my screenshots together" to "stitch",
            "find the hex color" to "palette",
            "scan a qr code" to "qr-read",
            "make a QR code" to "qr-create",
            "combine PDFs" to "pdf-merge",
            "lock a PDF" to "pdf-password",
            "trim my video" to "video-trim",
            "make my photo under 75 KB" to "fit",
            "compress this pdf to 2 mb" to "pdf-compress",
            "resize to 1024x600" to "photo-compress",
        )
        for ((phrase, tool) in expected) {
            assertEquals(phrase, tool, ToolSearch.find(phrase).firstOrNull()?.tool?.id)
        }
        assertEquals("pdf-compress",ToolSearch.find("500kb","Documents").first().tool.id)
        assertTrue(ToolSearch.find("mute","Photos").isEmpty())
    }

    @Test fun decimalCapsAndExactPixelsSurviveTheHandoff() {
        val fit = ToolSearch.find("300 px by 400 px 0.075 MB total").first()
        assertEquals("fit", fit.tool.id)
        val settings = requireNotNull(fit.setup)
        assertEquals(75, settings.kb)
        assertTrue(settings.mb && settings.together && settings.exact)
        val spec = requireNotNull(settings.draft().spec())
        assertEquals(74_999, spec.maxBytes)
        assertEquals(300, spec.fixed?.w)
        assertEquals(400, spec.fixed?.h)
        assertFalse(spec.crop)
        val other = requireNotNull(ToolSearch.find("crop 413×531 under 0,12mb").first().setup)
        assertEquals(120, other.kb)
        assertTrue(other.crop)
        assertEquals(50_000, ToolSearch.find("50 megabytes together").first().setup?.draft(batch = true)?.kb)
    }

    @Test fun ambiguousOrInvalidAmountsNeverBecomeSettings() {
        for (text in listOf("1 MB or 200 KB", "0mb", "-10kb", "0.0001mb", "500kbps", "100.002 MB",
            "100001 kb","900000 x 400", "8000x8000","-300x500","55.3 KB")) {
            assertNull(text, ToolSearch.find(text).firstOrNull()?.setup)
        }
        assertTrue(ToolSearch.find("xxxxxzzz").isEmpty())
    }
}
