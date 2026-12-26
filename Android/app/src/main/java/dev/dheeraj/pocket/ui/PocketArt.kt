package dev.dheeraj.pocket.ui

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Build
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.painterResource
import dev.dheeraj.pocket.R
import dev.dheeraj.pocket.ToolCatalog
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Small pre-rendered miniatures. The action around each image supplies its accessible name. */
@Composable
fun PocketArt(name: String, modifier: Modifier = Modifier) {
    Image(painterResource(artResource(name)), contentDescription = null, modifier = modifier)
}

private fun artResource(name: String) = when (name) {
    "sift" -> R.drawable.toy_sift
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

/** These nodpi WEBPs have no theme variants. The activity ViewModel bounds their lifetime. */
internal class ToolArt(private val resources: Resources) {
    private val cache = object : LruCache<Int, Bitmap>(1024 * 1024) {
        override fun sizeOf(key: Int, value: Bitmap) = value.allocationByteCount
    }
    private val gate = Mutex()
    private val edge = (resources.displayMetrics.density * 48).roundToInt().coerceIn(64, 144)
    fun peek(name: String) = cache.get(artResource(name))
    val bytes get() = cache.size()

    private fun decode(name: String): Bitmap {
        val target = edge
        val id = artResource(name)
        if (Build.VERSION.SDK_INT >= 28) {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(resources, id)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                if (info.size.width > target) decoder.setTargetSize(target, target)
            }
        }
        val raw = requireNotNull(BitmapFactory.decodeResource(resources, id))
        if (raw.width <= target) return raw
        return Bitmap.createScaledBitmap(raw, target, target, true).also { if (it !== raw) raw.recycle() }
    }

    suspend fun load(name: String): Bitmap = withContext(Dispatchers.Default) {
        gate.withLock {
            currentCoroutineContext().ensureActive()
            peek(name) ?: decode(name).also { cache.put(artResource(name), it) }
        }
    }

    suspend fun warmTools(count: Int) {
        for (tool in ToolCatalog.all.take(count)) {
            if (peek(tool.art) == null) load(tool.art)
        }
    }
}

/** Keep the layout stable on a cold launch. Scrolling back reuses the existing texture. */
@Composable
internal fun ToolPicture(art: ToolArt, name: String, modifier: Modifier) {
    key(art, name) {
        val ready = remember(art, name) { art.peek(name) }
        val image = if (ready != null) ready else {
            val loaded by produceState<Bitmap?>(null, art, name) { value = art.load(name) }
            loaded
        }
        if (image == null) Spacer(modifier)
        else Image(remember(image) { image.asImageBitmap() }, contentDescription = null, modifier = modifier)
    }
}
