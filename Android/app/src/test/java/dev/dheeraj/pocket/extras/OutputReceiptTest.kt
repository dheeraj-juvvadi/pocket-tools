package dev.dheeraj.pocket.extras

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OutputReceiptTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun roundTripsLargeSetsAndRefusesMissingBytes() {
        val root = temp.newFolder("out")
        val receipt = temp.newFile("receipt")
        val files = List(200) { i ->
            val file = File(root, "0/$i.jpg")
            file.parentFile!!.mkdirs()
            file.writeText("page $i")
            OutputFile(file, "Scan $i.jpg", "image/jpeg", "210 × 297", i, exactSize = true)
        }
        OutputReceipt.write(receipt, root, Output(files, 800_000, "200 pages"), shared = true)
        val (output, shared) = OutputReceipt.read(receipt, root)
        assertTrue(shared)
        assertEquals(800_000L, output.before)
        assertEquals("200 pages", output.note)
        assertEquals(files.map { it.name }, output.files.map { it.name })
        assertTrue(output.files.all { it.exactSize })
        assertEquals(199, output.files.last().page)
        files.last().file.writeText("partial")
        assertThrows(IllegalArgumentException::class.java) { OutputReceipt.read(receipt, root) }
    }

    @Test fun restoredResultsCannotPointOutsideTheirOwnWorkspace() {
        val root = temp.newFolder("out")
        val file = File(root, "result.jpg").apply { writeText("original") }
        val other = temp.newFile("second.jpg").apply { writeText("replaced") }
        val receipt = temp.newFile("receipt")
        val output = Output(listOf(OutputFile(file, file.name, "image/jpeg")))
        OutputReceipt.write(receipt, root, output, shared = false)
        assertTrue(file.delete())
        Files.createSymbolicLink(file.toPath(), other.toPath())
        assertThrows(IllegalArgumentException::class.java) { OutputReceipt.read(receipt, root) }
    }
}
