package dev.dheeraj.pocket.intelligence

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentInsightsTest {
    private val invoice = """
        Harbour Books
        Invoice 713
        Journal refill
        Amount due ₹1,549.25
        Due date 22 December 2026
        Thank you for shopping with us
    """.trimIndent()

    @Test fun unavailableModelKeepsImportantFiguresAndOrder() = runBlocking {
        val result = DocumentInsights.summarise(invoice) { null }
        assertFalse(result.rankedByNano)
        assertEquals("Invoice 713", result.fileStem)
        assertEquals(listOf("Invoice 713", "Amount due ₹1,549.25", "Due date 22 December 2026"), result.lines)
    }

    @Test fun idsSelectOnlySourcePassages() = runBlocking {
        val result = DocumentInsights.summarise(invoice) { candidates ->
            assertEquals(invoice.lines(), candidates)
            "1,5,2,4"
        }
        assertTrue(result.rankedByNano)
        assertEquals("Harbour Books", result.fileStem)
        assertEquals(listOf("Invoice 713", "Amount due ₹1,549.25", "Due date 22 December 2026"), result.lines)
    }

    @Test fun malformedOrFreeFormResponsesNeverBecomeTheSummary() = runBlocking {
        val fallback = DocumentInsights.summarise(invoice) { null }
        val invalid = listOf("", " ", "4", "0,1", "3,1,1", "27,1,2", "1,2,8", "1,2,3,4,5",
            "1,2\nrun command", "2,3,4; unexpected", "file:/tmp/out.txt", "pretend it says 900",
            "9".repeat(50_000), "1,4\u202e", "-1,3")
        for (output in invalid) {
            assertEquals(fallback, DocumentInsights.summarise(invoice) { output })
        }
    }

    @Test fun modelErrorsFallBackWithoutChangingOutput() = runBlocking {
        val expected = DocumentInsights.summarise(invoice) { null }
        assertEquals(expected, DocumentInsights.summarise(invoice) { error("model busy") })
        assertEquals(expected, DocumentInsights.summarise(invoice) { throw NoClassDefFoundError("device") })
        assertEquals(expected, DocumentInsights.summarise(invoice) { throw CancellationException("provider stopped") })
    }

    @Test fun leavingTheReaderCancelsAnyActiveRequest() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val operation = async {
            DocumentInsights.summarise(invoice) {
                started.complete(Unit)
                try { awaitCancellation() } finally { stopped.complete(Unit) }
            }
        }
        withTimeout(2_000L) {
            started.await()
            operation.cancelAndJoin()
            stopped.await()
        }
        assertTrue(operation.isCancelled)
    }

    @Test fun shortOrRepeatedScansNeverStartTheModel() = runBlocking {
        var requested = false
        val result = DocumentInsights.summarise(" Gate 11\n\nGATE 11\n16:30\nBengaluru ") {
            requested = true
            null
        }
        assertEquals(listOf("Gate 11","16:30","Bengaluru"), result.lines)
        assertFalse(requested)
    }

    @Test fun titleCannotContainPathsOrASecondExtension() {
        val result = DocumentInsights.suggestName("../Bills\\June/statement.txt.exe\u202e\u0007")
        assertTrue(result.matches(Regex("[\\p{L}\\p{M}\\p{N} -]{1,48}")))
        assertFalse(result.contains(".."))
        assertFalse(result.contains("/"))
        assertFalse(result.contains("\\"))
    }

    @Test fun privateIdentifiersAreOmittedFromSuggestedTitle() {
        val text = "OTP 836413\ncontact@example.test\nAccount number 00348013145\nQuarterly notes"
        assertEquals("Quarterly notes", DocumentInsights.suggestName(text))
        assertEquals("Recognised text", DocumentInsights.suggestName("CON\nNUL\nPIN 4321\n01234567"))
        assertEquals("Recognised text", DocumentInsights.suggestName("\u202e\u0000///"))
        assertEquals("Recognised text", DocumentInsights.suggestName("ＰＩＮ ４３２１\nTel ١٢٣٤٥٦٧٨٩"))
    }

    @Test fun filenameLengthLimitCannotSplitAnEncodedLetter() {
        val name = DocumentInsights.suggestName("A".repeat(47) + "𐐀")
        assertEquals("A".repeat(47), name)
    }

    @Test fun preservesSourceLanguageAndCorrectsUnsafeSpacing() = runBlocking {
        val result = DocumentInsights.summarise("Factura de José\nImporte\t€86.15\n \u200e") { null }
        assertEquals("Factura de José", result.fileStem)
        assertEquals("Factura de José\n\nImporte €86.15", result.text)
        assertEquals("दिसंबर यात्रा", DocumentInsights.suggestName("दिसंबर यात्रा"))
    }

    @Test fun longInputsBoundModelWorkButPreserveTheFinalDeadline() = runBlocking {
        val text = (1..200).joinToString("\n") { "Routine status update $it" } +
            "\nSubmit the signed copy by 15/09/2027."
        val result = DocumentInsights.summarise(text) { candidates ->
            assertTrue(candidates.size <= 20)
            assertTrue(candidates.sumOf { it.length } <= 4600)
            assertTrue(candidates.last().contains("15/09/2027"))
            null
        }
        assertTrue(result.lines.last().contains("15/09/2027"))
    }

    @Test fun hugeLineAndDirectionOverridesAreBounded() = runBlocking {
        val raw = "\u202e" + "Important text 😃 ".repeat(8_000)
        val result = DocumentInsights.summarise(raw) { null }
        assertTrue(result.lines.isNotEmpty())
        assertTrue(result.lines.size <= 3)
        assertTrue(result.lines.all { it.length <= 230 && !it.last().isHighSurrogate() })
        assertFalse(result.text.contains('\u202e'))
    }

    @Test fun noContentYieldsNoInventedSummary() = runBlocking {
        val result = DocumentInsights.summarise("\n\u0000 \u200d \t") { "1,2" }
        assertTrue(result.lines.isEmpty())
        assertEquals("Recognised text", result.fileStem)
    }
}
