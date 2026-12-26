package dev.dheeraj.pocket.ui

import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import dev.dheeraj.pocket.R

/** Small pre-rendered miniatures. The action around each image supplies its accessible name. */
@Composable
fun PocketArt(name: String, modifier: Modifier = Modifier) {
    val res = when (name) {
        "blade" -> R.drawable.toy_blade
        "waveform" -> R.drawable.toy_waveform
        "still" -> R.drawable.toy_still
        "silent" -> R.drawable.toy_silent
        "folio" -> R.drawable.toy_folio
        "separate" -> R.drawable.toy_separate
        "itinerary" -> R.drawable.toy_itinerary
        "clamp" -> R.drawable.toy_clamp
        "pdfphoto" -> R.drawable.toy_pdfphoto
        "booklock" -> R.drawable.toy_booklock
        "photosize" -> R.drawable.toy_photosize
        "noinfo" -> R.drawable.toy_noinfo
        "readcode" -> R.drawable.toy_readcode
        "pip" -> R.drawable.toy_pip
        "cherry" -> R.drawable.toy_cherry
        "iris" -> R.drawable.toy_iris
        "video" -> R.drawable.toy_video
        "scan" -> R.drawable.toy_scan
        "photo" -> R.drawable.toy_photo
        "audio" -> R.drawable.toy_audio
        "folder" -> R.drawable.toy_folder
        "link" -> R.drawable.toy_link
        "fig" -> R.drawable.toy_fig
        "peach" -> R.drawable.toy_peach
        "mango" -> R.drawable.toy_mango
        "plum" -> R.drawable.toy_plum
        "buzz" -> R.drawable.toy_buzz
        "sol" -> R.drawable.toy_sol
        "logo" -> R.drawable.toy_logo
        "pdf" -> R.drawable.toy_pdf
        "qr" -> R.drawable.toy_qr
        "text" -> R.drawable.toy_text
        "cloud" -> R.drawable.toy_cloud
        "resize" -> R.drawable.toy_resize
        "stitch" -> R.drawable.toy_stitch
        "sign" -> R.drawable.toy_sign
        "cover" -> R.drawable.toy_cover
        "swatch" -> R.drawable.toy_swatch
        "lining" -> R.drawable.toy_lining
        "pouch" -> R.drawable.toy_pouch
        "ember" -> R.drawable.toy_ember
        "shade" -> R.drawable.toy_shade
        else -> R.drawable.toy_pip
    }
    Image(painterResource(res), contentDescription = null, modifier = modifier)
}
