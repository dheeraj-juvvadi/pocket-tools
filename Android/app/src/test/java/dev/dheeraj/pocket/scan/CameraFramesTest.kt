package dev.dheeraj.pocket.scan

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraFramesTest {
    @Test fun documentsGetAMatchingPreviewAndPairingStaysAtPreviewSize() {
        val medium = FrameSize(1280, 960)
        val full = FrameSize(2560, 1920)
        val previews = listOf(FrameSize(640, 480), medium, FrameSize(1920, 1080), FrameSize(3840, 2160))
        val images = previews + full + FrameSize(8000, 6000)
        assertEquals(CameraFrames(medium, full), CameraFrames.choose(previews, images, pairing = false))
        assertEquals(CameraFrames(medium, medium), CameraFrames.choose(previews, images, pairing = true))
        val native = FrameSize(4032, 3024)
        assertEquals(native, CameraFrames.choose(previews, listOf(medium, native), pairing = false).output)
        val only = listOf(FrameSize(640, 480))
        assertEquals(CameraFrames(only.single(), only.single()), CameraFrames.choose(only, only, pairing = true))
    }

    @Test fun orientationMatchesThePreviewInEitherLandscapeAndBothPortraits() {
        val display = listOf(0, 90, 180, 270)
        assertEquals(listOf(90, 0, 270, 180), display.map { imageRotation(90, it, front = false) })
        assertEquals(listOf(270, 0, 90, 180), display.map { imageRotation(270, it, front = true) })
        val landscapeSensor = FrameSize(1280, 960)
        assertEquals(.75f, landscapeSensor.aspect(270), .001f)
        assertEquals(4f / 3f, landscapeSensor.aspect(180), .001f)
    }

    @Test fun pairingReadsPaddedSensorRowsAtRightAnglesAndInvertedContrast() {
        val text = "pocket-sift:2:" + "a".repeat(402)
        for (rotated in listOf(true, false)) for (inverted in listOf(true, false)) {
            assertEquals(text, read(text, rotated, inverted))
        }
    }

    @Test fun pairingIgnoresOrdinaryCodesOversizedPayloadsAndIncompleteFrames() {
        assertNull(read("https://example.org"))
        assertNull(read("pocket-sift:" + "a".repeat(768)))
        assertNull(PairingDecoder().read(ByteArray(128), 32, 32, 36))
        assertNull(PairingDecoder().read(ByteArray(1024), 32, 32, 30))
    }

    private fun read(text: String, rotate: Boolean = false, invert: Boolean = false): String? {
        val side = 512
        val stride = 544
        val qr = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, side, side)
        // Some camera buffers omit the final row's padding.
        val buffer = ByteArray((side - 1) * stride + side)
        for (y in 0 until side) for (x in 0 until side) {
            val dark = if (rotate) qr[y, side - x - 1] else qr[x, y]
            buffer[y * stride + x] = if (dark xor invert) 18 else 235.toByte()
        }
        return PairingDecoder().read(buffer, side, side, stride)
    }
}
