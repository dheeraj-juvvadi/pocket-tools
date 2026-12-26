package dev.dheeraj.pocket.extras

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QrTest {
    private fun roundTrip(text: String): FoundCode {
        val (pixels, side) = QrMatrix.of(text)!!.toPixels(600)
        return QrReader.read(pixels, side, side).single()
    }

    @Test fun textSurvivesRoundTrip() {
        for (text in listOf("https://example.com/a?b=c", "नमस्ते", "a".repeat(1200), "123")) {
            assertEquals(text, roundTrip(text).text)
        }
    }

    @Test fun wifiEscapesAndReadsBack() {
        val text = QrPayload.wifi("Café;5G", "p\\a:ss,\"w", QrPayload.WifiSecurity.Wpa, hidden = true)
        assertEquals("WIFI:T:WPA;S:Café\\;5G;P:p\\\\a\\:ss\\,\\\"w;H:true;;", text)
        assertEquals(CodeAction.Wifi("Café;5G", "p\\a:ss,\"w", "WPA"), roundTrip(text).action)
    }

    @Test fun payloads() {
        assertEquals("https://example.com", QrPayload.link(" example.com "))
        assertEquals("mailto:a@b.co", QrPayload.link("mailto:a@b.co"))
        assertEquals(
            "upi://pay?pa=shop@okbank&pn=Tea%20Stall&am=40.50&cu=INR&tn=2%20chai",
            QrPayload.upi("shop@okbank", "Tea Stall", "40.5", "2 chai"),
        )
        assertEquals("", QrPayload.upi("not an address", "", "", ""))
        assertEquals("", QrPayload.upi("shop@okbank", "", "0", ""))
        val card = QrPayload.contact("Asha Rao", "+91 98450 12345", "", "Rao, Sons")
        assertTrue("N:Rao;Asha;;;" in card && "ORG:Rao\\, Sons" in card && "EMAIL" !in card)
    }

    @Test fun onlyFamiliarSchemesOpen() {
        assertEquals(CodeAction.Open("https://a.in"), FoundCode("https://a.in", "QR code").action)
        assertEquals(CodeAction.None, FoundCode("intent://x#Intent;end", "QR code").action)
        assertEquals(CodeAction.None, FoundCode("javascript:alert(1)", "QR code").action)
    }

    @Test fun findsSeveralCodesAndInvertedOnes() {
        val (a, side) = QrMatrix.of("first")!!.toPixels(300)
        val (b, _) = QrMatrix.of("other")!!.toPixels(300)
        val both = IntArray(side * 2 * side) { val x = it % (side * 2); val y = it / (side * 2)
            if (x < side) a[y * side + x] else b[y * side + x - side] }
        assertEquals(setOf("first", "other"), QrReader.read(both, side * 2, side).map { it.text }.toSet())
        val inverted = IntArray(a.size) { a[it].inv() or (0xFF shl 24) }
        assertEquals("first", QrReader.read(inverted, side, side).single().text)
        assertTrue(QrReader.read(IntArray(90_000) { -1 }, 300, 300).isEmpty())
    }

    @Test fun tooLongIsRefused() {
        assertNotNull(QrMatrix.of("a".repeat(2900)))
        assertNull(QrMatrix.of("a".repeat(3000)))
    }

    @Test fun svgCoversTheSameModules() {
        val matrix = QrMatrix.of("svg")!!
        val runs = Regex("M(\\d+) (\\d+)h(\\d+)v1").findAll(matrix.toSvg()).sumOf { it.groupValues[3].toInt() }
        val dark = (0 until matrix.size).sumOf { y -> (0 until matrix.size).count { matrix[it, y] } }
        assertEquals(dark, runs)
    }
}
