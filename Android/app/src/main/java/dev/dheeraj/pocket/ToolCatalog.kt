package dev.dheeraj.pocket

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material.icons.outlined.*
import androidx.compose.ui.graphics.vector.ImageVector
import dev.dheeraj.pocket.extras.ExtraTools
import dev.dheeraj.pocket.extras.ExtraGroup

data class PocketTool(
    val id: String,
    val title: String,
    val summary: String,
    val icon: ImageVector,
    val group: String,
    val keywords: String
) {
    private val corpus = "$title $summary $keywords $group".lowercase()
    fun matches(query: String): Boolean =
        query.trim().lowercase().split(' ').all { it in corpus }
}

object ToolCatalog {
    val all: List<PocketTool> by lazy {
        val core = listOf(
            PocketTool("download", "Download video", "Choose a video and its quality", Icons.Outlined.FileDownload, "Video", "save link web paste url"),
            PocketTool("audio", "Download audio", "Save sound from a link", Icons.Outlined.Headphones, "Video", "sound m4a music podcast save"),
            PocketTool("video-trim", "Trim video", "Keep part of a clip", Icons.Outlined.ContentCut, "Video", "cut split movie mp4"),
            PocketTool("video-audio", "Extract audio", "Save sound from a video file", Icons.Outlined.GraphicEq, "Video", "music m4a voice convert"),
            PocketTool("video-frame", "Save a frame", "Turn a moment into a photo", Icons.Outlined.PhotoCamera, "Video", "jpg jpeg still capture screenshot"),
            PocketTool("video-mute", "Mute video", "Remove the sound from a clip", Icons.AutoMirrored.Outlined.VolumeOff, "Video", "silent remove audio"),
            PocketTool("scan", "Scan pages", "Crop, clean and save a searchable PDF", Icons.Outlined.DocumentScanner, "Documents", "camera paper scanner text ocr"),
            PocketTool("fit", "Fit to size", "Fit one or more photos under a file limit", Icons.Outlined.AspectRatio, "Photos", "form reduce compress kb mb 50 100 200 jpeg dimensions batch group together total"),
            PocketTool("photo", "Edit a photo", "Adjust light, colour and framing", Icons.Outlined.Tune, "Photos", "editor filter crop rotate exposure grade contrast lightroom"),
            PocketTool("text", "Copy text", "Read printed text from an image", Icons.Outlined.TextFields, "Documents", "photo ocr scan words extract"),
            PocketTool("sift", "Photo & video sync", "Browse your Mac library and sync screenshots", Icons.Outlined.Sync, "Photos", "pair phone android macbook sync wifi transfer screenshot screenshots send receive share computer gallery library photos videos media camera roll"),
            PocketTool("palette", "Pick colours", "Sample a photo and copy hex codes", Icons.Outlined.Colorize, "Photos", "color sampler eyedropper rgb palette")
        )
        core + ExtraTools.all.map {
            PocketTool(it.id, it.title, it.summary, it.icon, when (it.group) {
                ExtraGroup.Pdf -> "Documents"
                ExtraGroup.Photo -> "Photos"
                ExtraGroup.Qr -> "QR codes"
            }, it.keywords.joinToString(" "))
        }
    }
    val groups = listOf("Video", "Documents", "Photos", "QR codes")
    fun find(id: String) = all.firstOrNull { it.id == id }
}
