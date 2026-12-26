package dev.dheeraj.pocket.intelligence

import dev.dheeraj.pocket.extras.FoundCode
import dev.dheeraj.pocket.extras.QrMatrix
import dev.dheeraj.pocket.extras.QrPayload
import dev.dheeraj.pocket.extras.QrReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenshotInsightsTest {
    private fun suggestions(text: String = "", vararg qr: String): List<ScreenshotSuggestion> =
        ScreenshotInsights.suggest(text, qr.map { FoundCode(it, "QR code") })

    private fun List<ScreenshotSuggestion>.value(verb: ScreenshotVerb): String? =
        firstOrNull { it.verb == verb }?.value

    @Test fun readsRealQrWithNoOcrAndPreservesSignedUrl() {
        val url = "https://media.example.org/lesson.mp4?sig=QZ2%2BRd%2F%3D&expires=777"
        val (pixels, size) = requireNotNull(QrMatrix.of(url)).toPixels(492)
        val codes = QrReader.read(pixels, size, size)
        val actions = ScreenshotInsights.suggest("", codes)
        assertEquals(listOf(ScreenshotVerb.Download, ScreenshotVerb.Open, ScreenshotVerb.Link), actions.map { it.verb })
        assertTrue(actions.all { it.value == url })
        assertEquals("media.example.org", actions.first().detail)
    }

    @Test fun prefersMediaOverEarlierWebLinkAndDeduplicatesQrAndText() {
        val url = "https://www.youtube.com/watch?v=demoXYZ"
        val actions = suggestions("See https://example.org/info\nPlay here ($url).\n$url", url)
        assertEquals(url, actions.value(ScreenshotVerb.Download))
        assertEquals(url, actions.value(ScreenshotVerb.Open))
        assertEquals(actions.size, actions.distinctBy { it.verb.label }.size)
        assertEquals(ScreenshotVerb.Read, actions.last().verb)
    }

    @Test fun knownWatchPagesAndExplicitMediaReachThePicker() {
        for (link in listOf(
            "youtu.be/demo", "https://instagram.com/reel/abc/", "https://vimeo.com/12345",
            "https://cdn.example.org/file.MP3?format=source", "https://video.example.org/p/master.m3u8",
            "https://cdn.example.org/live/index.mpd#start", "http://example.org/a.webm"
        )) {
            assertTrue(link, suggestions(link).value(ScreenshotVerb.Download)?.startsWith("http") == true)
        }
    }

    @Test fun ordinaryPagesNeverTriggerMediaSuggestions() {
        for (url in listOf(
            "https://youtube.com/profile", "https://youtube.com.evil.example/watch?v=123",
            "https://example.org/page?url=video.mp4", "https://www.instagram.com/name/",
            "https://example.org/lesson.pdf", "https://example.org/cookbook"
        )) {
            val actions = suggestions(url)
            assertEquals(url, actions.value(ScreenshotVerb.Open))
            assertNull(actions.value(ScreenshotVerb.Download))
        }
    }

    @Test fun rejectsIntentsDeceptiveHostsAndNestedSchemesForQrAndText() {
        for (payload in listOf(
            "javascript:alert(1)", "intent://photo#Intent;scheme=https;end", "file:///storage/private.txt",
            "upi://pay?redirect=https://attacker.example/clip.mp4", "data:text/plain,https://example.org/",
            "https://user:pw@example.org/secret.mp4", "https://local\u202e.example.org/file.mp4",
            "https://nice.org\\@bad.example/video.mp4", "https://example.org:99999/file.mp4",
            "http://127.0.0.1/file.mp4", "http://router.local/secret", "https://localhost/", "https://[::1]/"
        )) {
            val actions = suggestions(payload, payload)
            assertNull(payload, actions.value(ScreenshotVerb.Open))
            assertNull(payload, actions.value(ScreenshotVerb.Download))
        }
    }

    @Test fun paymentAndContactQrOnlyOfferCopy() {
        val actions = suggestions("", "upi://pay?pa=art%40bank&am=12.59&cu=INR",
            "tel:+919876543210", "mailto:hello@example.org?body=Hi", "BOARDING-7214")
        assertEquals("art@bank", actions.value(ScreenshotVerb.Upi))
        assertEquals("+919876543210", actions.value(ScreenshotVerb.Phone))
        assertEquals("hello@example.org", actions.value(ScreenshotVerb.Email))
        assertEquals("BOARDING-7214", actions.value(ScreenshotVerb.Qr))
        assertTrue(actions.all { it.verb.label.startsWith("Copy") })
    }

    @Test fun aContactQrGeneratedByPocketCanBeReadWithoutOcr() {
        val card = QrPayload.contact("Asha Rao", "9876543210", "info@example.org", "Workshop")
        val actions = suggestions("", card)
        assertEquals("9876543210", actions.value(ScreenshotVerb.Phone))
        assertEquals("info@example.org", actions.value(ScreenshotVerb.Email))
        assertEquals(2, actions.size)
    }

    @Test fun sensitiveValuesStayOutOfChipPreviews() {
        val wifi = QrPayload.wifi("Office", "a;b:c\\d", QrPayload.WifiSecurity.Wpa, false)
        val actions = suggestions("Your verification code is 017345", wifi)
        assertEquals("017345", actions.value(ScreenshotVerb.Code))
        assertEquals("a;b:c\\d", actions.value(ScreenshotVerb.Wifi))
        assertTrue(actions.all { it.detail == null })
        assertEquals("PD70", suggestions("Promo code: PD70").value(ScreenshotVerb.Code))
        assertEquals("883041", suggestions("883041 is your OTP").value(ScreenshotVerb.Code))
    }

    @Test fun picksTheTotalAndDeadlineInsteadOfLineItemsAndInvoiceDate() {
        val actions = suggestions("""
            Order dated 15/12/2026
            Item ₹16.90
            Grand Total ₹1,23,456.78
            Payment due 7 January 2027
        """.trimIndent())
        assertEquals("₹1,23,456.78", actions.value(ScreenshotVerb.Amount))
        assertEquals("7 January 2027", actions.value(ScreenshotVerb.Date))
        assertNull(actions.value(ScreenshotVerb.Phone))
        assertEquals("2,450.00 INR", suggestions("Total 2,450.00 INR").value(ScreenshotVerb.Amount))
        assertEquals("€1.259,90", suggestions("€1.259,90").value(ScreenshotVerb.Amount))
    }

    @Test fun datesMustExistAndKeepTheirOriginalFormat() {
        for (valid in listOf("2024-02-29", "July 17, 2027", "16 Sep 2026", "18/09/2026", "09/18/2026")) {
            assertEquals(valid, suggestions(valid).value(ScreenshotVerb.Date))
        }
        for (invalid in listOf("2023-02-29", "32 April 2027", "31/04/2026", "13/13/2026", "30 marsupial 2027")) {
            assertNull(invalid, suggestions(invalid).value(ScreenshotVerb.Date))
        }
    }

    @Test fun recognisesAddressesAndLabelledContactDetails() {
        val actions = suggestions("Delivery address: 18 Church Street, Bengaluru 560001\nCall +91 98765 43210\nhelp@example.org")
        assertEquals("18 Church Street, Bengaluru 560001", actions.value(ScreenshotVerb.Address))
        assertEquals("+91 98765 43210", actions.value(ScreenshotVerb.Phone))
        assertEquals("help@example.org", actions.value(ScreenshotVerb.Email))
        assertNull(suggestions("Order ID 9812345678").value(ScreenshotVerb.Phone))
    }

    @Test fun ordinaryPhotosAndStatusBarsAreQuiet() {
        assertTrue(suggestions().isEmpty())
        assertTrue(suggestions("09:41\n5G\n87%\n…").isEmpty())
        val prose = suggestions("A postcard from the hills")
        assertEquals(listOf(ScreenshotVerb.Read), prose.map { it.verb })
        assertFalse(suggestions("www.example.org/guide").isEmpty())
    }

    @Test fun noisyInputIsBoundedAndDoesNotExposeHugeValues() {
        val noisy = "https://example.org/" + "a".repeat(64_000) + ".mp4"
        assertTrue(suggestions(noisy, noisy).isEmpty())
        val actions = suggestions("OTP: 0134\nDue 12 February 2027\nTotal ₹120.45\ninfo@example.org\nMobile 9876543210\nhttps://cdn.example.org/track.mp3")
        assertEquals(5, actions.size)
        assertEquals(ScreenshotVerb.Read, actions.last().verb)
    }
}
