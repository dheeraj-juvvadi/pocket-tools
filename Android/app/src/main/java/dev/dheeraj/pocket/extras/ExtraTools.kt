package dev.dheeraj.pocket.extras

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CallMerge
import androidx.compose.material.icons.outlined.CallSplit
import androidx.compose.material.icons.outlined.Compress
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.LocationOff
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.PhotoSizeSelectLarge
import androidx.compose.material.icons.outlined.PictureAsPdf
import androidx.compose.material.icons.outlined.QrCode2
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.ui.graphics.vector.ImageVector

enum class ExtraGroup(val title: String) { Pdf("PDF"), Photo("Photos"), Qr("QR codes") }

/** A tool as the rest of the app lists it. [id] is stable and safe to store. */
data class ExtraTool(
    val id: String,
    val title: String,
    val summary: String,
    val icon: ImageVector,
    val group: ExtraGroup,
    /** Extra words a person might search for. */
    val keywords: List<String>,
)

object ExtraTools {
    const val PDF_MERGE = "pdf-merge"
    const val PDF_SPLIT = "pdf-split"
    const val PDF_ORGANIZE = "pdf-organize"
    const val PDF_COMPRESS = "pdf-compress"
    const val PDF_TO_IMAGES = "pdf-to-images"
    const val IMAGES_TO_PDF = "images-to-pdf"
    const val PDF_PASSWORD = "pdf-password"
    const val PHOTO_COMPRESS = "photo-compress"
    const val PHOTO_CLEAN = "photo-clean"
    const val QR_CREATE = "qr-create"
    const val QR_READ = "qr-read"

    val all: List<ExtraTool> = listOf(
        ExtraTool(PDF_MERGE, "Merge PDFs", "Join files in any order", Icons.Outlined.CallMerge, ExtraGroup.Pdf,
            listOf("combine", "join", "append")),
        ExtraTool(PDF_SPLIT, "Split PDF", "Take out the pages you need", Icons.Outlined.CallSplit, ExtraGroup.Pdf,
            listOf("extract", "pages", "separate", "range")),
        ExtraTool(PDF_ORGANIZE, "Organise pages", "Reorder, rotate and remove", Icons.Outlined.GridView, ExtraGroup.Pdf,
            listOf("organize", "rotate", "delete", "sort", "move")),
        ExtraTool(PDF_COMPRESS, "Compress PDF", "Shrink it for email and forms", Icons.Outlined.Compress, ExtraGroup.Pdf,
            listOf("reduce", "size", "smaller", "kb", "mb")),
        ExtraTool(PDF_TO_IMAGES, "PDF to images", "Save pages as JPG or PNG", Icons.Outlined.Image, ExtraGroup.Pdf,
            listOf("jpg", "png", "convert", "export")),
        ExtraTool(IMAGES_TO_PDF, "Images to PDF", "One photo on each page", Icons.Outlined.PictureAsPdf, ExtraGroup.Pdf,
            listOf("jpg", "png", "convert", "photos")),
        ExtraTool(PDF_PASSWORD, "PDF password", "Add one, or remove one you know", Icons.Outlined.Lock, ExtraGroup.Pdf,
            listOf("lock", "unlock", "protect", "encrypt", "security")),
        ExtraTool(PHOTO_COMPRESS, "Shrink photos", "Set a size, shape or format", Icons.Outlined.PhotoSizeSelectLarge,
            ExtraGroup.Photo, listOf("compress", "resize", "convert", "kb", "jpg", "png", "webp", "heic", "crop")),
        ExtraTool(PHOTO_CLEAN, "Remove photo details", "Strip location, camera and date", Icons.Outlined.LocationOff,
            ExtraGroup.Photo, listOf("exif", "metadata", "privacy", "gps", "location")),
        ExtraTool(QR_CREATE, "Create QR code", "Link, Wi-Fi, contact or UPI", Icons.Outlined.QrCode2, ExtraGroup.Qr,
            listOf("generate", "make", "wifi", "upi", "payment", "vcard")),
        ExtraTool(QR_READ, "Read QR from image", "Open a code saved in a picture", Icons.Outlined.QrCodeScanner,
            ExtraGroup.Qr, listOf("scan", "decode", "barcode", "screenshot")),
    )

    fun find(id: String): ExtraTool? = all.firstOrNull { it.id == id }
}
