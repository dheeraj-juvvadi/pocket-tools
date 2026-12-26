package dev.dheeraj.pocket.storage

import dev.dheeraj.pocket.sync.Shot
import org.junit.Assert.*
import org.junit.Test

class CopyReceiptTest {
    @Test fun requiresExactGeneratorOutputAndPositiveReceipt() {
        val (hash, size) = Shot.hash("sample bytes".byteInputStream())
        for (format in listOf("jpg", "heic", "png", "webp")) {
            val shot = Shot(1, hash, size, 1_754_321_234_567L, format)
            val receipt = CopyReceipt("content://media/external/images/media/9", shot.name, shot.mime, hash, 1)
            assertTrue(receipt.generated())
            assertTrue(receipt.matches("sample bytes".byteInputStream(), size.toLong()))
            assertFalse(receipt.matches("sample byteS".byteInputStream(), size.toLong()))
            assertFalse(receipt.matches("sample bytes".byteInputStream(), size + 1L))
            assertFalse(receipt.copy(name = shot.name.replace(".", " (1).")).generated())
            assertFalse(receipt.copy(name = "Screenshot Sift 2026-02-31 12.00.00 abcdefgh.png").generated())
            assertFalse(receipt.copy(name = "Screenshot_Sift_1_unverified.png").generated())
            assertFalse(receipt.copy(mime = "image/gif").generated())
            assertFalse(receipt.copy(hash = Shot.hash("other bytes".byteInputStream()).first).generated())
            assertFalse(receipt.copy(copied = 0).generated())
        }
    }
}
