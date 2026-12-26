package dev.dheeraj.pocket.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import dev.dheeraj.pocket.intelligence.TextCopy
import dev.dheeraj.pocket.intelligence.TextReader
import dev.dheeraj.pocket.scan.awaitScanResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

private fun Context.labBitmap(uri: Uri): Bitmap {
    // ImageDecoder applies EXIF orientation before handing the pixels to the recogniser.
    val limit = 2240
    if (Build.VERSION.SDK_INT >= 28) {
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver,uri)) { decoder, info, _ ->
            val scale = minOf(1.0, limit.toDouble() / max(info.size.width,info.size.height))
            decoder.setTargetSize(max(1,(info.size.width*scale).toInt()),max(1,(info.size.height*scale).toInt()))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    }
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true; inSampleSize = 1 }
    contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it,null,options) }
    options.inJustDecodeBounds = false
    while (max(options.outWidth,options.outHeight) / options.inSampleSize > limit) options.inSampleSize *= 2
    val bitmap = requireNotNull(contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it,null,options) })
    val exif = runCatching { contentResolver.openInputStream(uri)?.use { ExifInterface(it) } }.getOrNull()
    if (exif == null || (!exif.isFlipped && exif.rotationDegrees == 0)) return bitmap
    val m = Matrix().apply {
        if (exif.isFlipped) postScale(-1f,1f)
        postRotate(exif.rotationDegrees.toFloat())
    }
    return Bitmap.createBitmap(bitmap,0,0,bitmap.width,bitmap.height,m,true)
}

/** Retain just the requested copy across rotation while the document picker is open. */
internal class PendingTextCopy : ViewModel() {
    var value: TextCopy? = null
}

@Composable
fun ImageLab(textMode: Boolean, initial: Uri?, onBack: () -> Unit, onSaved: (Uri, String) -> Unit) {
    val c = MaterialTheme.colorScheme
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var source by rememberSaveable { mutableStateOf(initial?.toString()) }
    var bitmap by remember { mutableStateOf<Bitmap?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var text by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) { source = uri.toString(); attempt++ }
        else if (source == null) onBack()
    }
    val pending = if (textMode) viewModel<PendingTextCopy>() else null
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val requested = pending?.value
        pending?.value = null
        if (uri == null) return@rememberLauncherForActivityResult
        if (requested == null || uri.toString() == source) {
            Toast.makeText(ctx, "Choose a new text file and try saving again.", Toast.LENGTH_SHORT).show()
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            busy = true
            try {
                val fileName = withContext(Dispatchers.IO) {
                    requireNotNull(ctx.contentResolver.openOutputStream(uri, "wt"))
                        .bufferedWriter().use { it.write(requested.content) }
                    runCatching {
                        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                            ?.use { if (it.moveToFirst()) it.getString(0) else null }
                    }.getOrNull()?.takeIf { it.isNotBlank() } ?: requested.name
                }
                onSaved(uri, fileName)
                Toast.makeText(ctx, "Text saved", Toast.LENGTH_SHORT).show()
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) {
                Toast.makeText(ctx, "Couldn’t save the text. Try a different folder.", Toast.LENGTH_LONG).show()
            }
            finally { busy = false }
        }
    }
    var asked by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(source, attempt) {
        val selected = source
        if (selected == null) {
            if (!asked) { asked = true; picker.launch(arrayOf("image/*")) }
            return@LaunchedEffect
        }
        busy = true; bitmap = null; text = ""; error = null
        try {
            val image = withContext(Dispatchers.IO) { ctx.labBitmap(Uri.parse(selected)) }
            bitmap = image
            if (textMode) {
                val reader = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                try {
                    text = reader.process(InputImage.fromBitmap(image,0)).awaitScanResult().text.trim()
                    if (text.isBlank()) error = "No printed text found. Try a sharper or closer photo."
                } finally { reader.close() }
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) {
            error = if (bitmap == null) "Couldn’t open this image. Pick another photo."
            else if (dev.dheeraj.pocket.BuildConfig.FLAVOR == "full") "Couldn’t read the text. Try a sharper photo."
            else "Text recognition isn’t ready. For the first use, connect to the internet and try again."
        } finally { busy = false }
    }
    Column(Modifier.fillMaxSize()) {
        Header(if (textMode) "Copy text" else "Pick colours", onBack) {
            IconButton({ picker.launch(arrayOf("image/*")) }, enabled = !busy) {
                Icon(Icons.Outlined.AddPhotoAlternate,"Choose another photo")
            }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        val ready = bitmap
        if (textMode && ready != null && text.isNotBlank()) {
            TextReader(
                image = ready,
                original = text,
                saving = busy,
                copy = { ctx.copyText(it) },
                save = { copy ->
                    if (pending != null && pending.value == null) {
                        pending.value = copy
                        try {
                            export.launch(copy.name)
                        } catch (_: ActivityNotFoundException) {
                            pending.value = null
                            Toast.makeText(ctx, "No file picker available. You can still copy the text.", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            )
            return@Column
        }
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
            bitmap?.let { image ->
                if (textMode) {
                    Image(image.asImageBitmap(), "Selected image",
                        Modifier.fillMaxWidth().heightIn(max = 240.dp).clip(RoundedCornerShape(16.dp)))
                } else ColourSampler(image)
            }
            error?.let { message ->
                Text(message, color = c.onSurfaceVariant)
                TextButton({ if (source == null) picker.launch(arrayOf("image/*")) else attempt++ }) { Text("Try again") }
            }
        }
    }
}

private fun Context.copyText(value: String) {
    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Pocket", value))
    if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
}

@Composable
private fun ColourSampler(image: Bitmap) {
    var pos by remember(image) { mutableStateOf(Offset(.5f,.5f)) }
    val pixel = image.getPixel((pos.x * (image.width-1)).roundToInt(),(pos.y * (image.height-1)).roundToInt())
    val hex = String.format(Locale.ROOT,"#%06X",pixel and 0xffffff)
    val rgb = listOf(16,8,0).joinToString(", ") { ((pixel ushr it) and 255).toString() }
    val ctx = LocalContext.current
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val ratio = image.width / image.height.toFloat()
        val width = minOf(maxWidth, 410.dp * ratio)
        Box(Modifier.width(width).aspectRatio(ratio).clip(RoundedCornerShape(16.dp))
            .pointerInput(image) {
                detectTapGestures { p -> pos = Offset((p.x/size.width).coerceIn(0f,1f),(p.y/size.height).coerceIn(0f,1f)) }
            }.pointerInput(image) {
                detectDragGestures { change, _ ->
                    change.consume()
                    pos = Offset((change.position.x/size.width).coerceIn(0f,1f),(change.position.y/size.height).coerceIn(0f,1f))
                }
            }) {
            Image(image.asImageBitmap(), "Photo. Drag to choose a colour", Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
            Canvas(Modifier.matchParentSize()) {
                val center = Offset(pos.x*size.width,pos.y*size.height)
                drawCircle(Color.Black,12.dp.toPx(),center,style=Stroke(4.dp.toPx()))
                drawCircle(Color.White,12.dp.toPx(),center,style=Stroke(2.dp.toPx()))
                drawCircle(Color.White,1.dp.toPx(),center)
            }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp),verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(60.dp).background(Color(pixel),CircleShape).border(1.dp,Color.Gray.copy(.5f),CircleShape))
        Column(Modifier.weight(1f)) {
            Text(hex, style = MaterialTheme.typography.headlineMedium)
            Text("RGB  " + rgb, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        IconButton({ ctx.copyText(hex) }) { Icon(Icons.Outlined.ContentCopy,"Copy hex code") }
    }
    Text("Tap or drag on the photo to sample a colour.", style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    TextButton({ ctx.copyText(rgb) }) { Text("Copy RGB") }
}
