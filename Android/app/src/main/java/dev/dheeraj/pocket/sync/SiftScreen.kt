package dev.dheeraj.pocket.sync

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import dev.dheeraj.pocket.R
import dev.dheeraj.pocket.extras.QrReader
import dev.dheeraj.pocket.ui.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class SyncActions(
    val folder: () -> Unit,
    val scan: () -> Unit,
    val paste: () -> Unit,
    val image: () -> Unit,
    val sync: () -> Unit,
    val auto: (Boolean) -> Unit,
    val stop: () -> Unit,
    val forget: () -> Unit,
    val retry: (() -> Unit)? = null,
)

private class LocalTree : ActivityResultContracts.OpenDocumentTree() {
    override fun createIntent(context: Context, input: Uri?) =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY,true)
}

@Composable
internal fun SiftScreen(sync: SiftSync, back: () -> Unit, open: (Uri) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by sync.state.collectAsStateWithLifecycle()
    val haptics = LocalHapticFeedback.current
    var previous by remember { mutableIntStateOf(state.complete) }
    LaunchedEffect(state.complete) {
        if (state.complete != previous) {
            previous = state.complete
            haptics.performHapticFeedback(HapticFeedbackType.Confirm)
        }
    }
    fun pair(text: String?) {
        try {
            val code = Invitation.read(text.orEmpty())
            sync.problem(null)
            sync.start(code)
        } catch (error: SyncFailure) {
            haptics.performHapticFeedback(HapticFeedbackType.Reject)
            sync.problem(error.issue.text)
        }
    }
    val picker = rememberLauncherForActivityResult(LocalTree()) { uri -> if (uri != null) sync.select(uri) }
    val image = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val value = withContext(Dispatchers.Default) { runCatching { readPairingImage(context,uri) } }
            when {
                value.isFailure -> {
                    sync.problem("Can’t read that image. Choose a local copy of the QR code.")
                }
                value.getOrNull() == null -> sync.problem("No pairing code found. Choose an image showing the entire Sift QR code.")
                else -> pair(value.getOrNull())
            }
        }
    }
    val actions = SyncActions(
        folder = {
            runCatching { picker.launch(ScreenshotFolder.suggested) }
                .onFailure { sync.problem("Open the Android Files app to enable folder selection.") }
        },
        scan = {
            val message = "Scanner unavailable. Choose a picture of the QR code or paste the code from Sift."
            runCatching {
                val settings = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).enableAutoZoom().build()
                GmsBarcodeScanning.getClient(context,settings).startScan()
                    .addOnSuccessListener { pair(it.rawValue) }
                    .addOnFailureListener { sync.problem(message) }
            }.onFailure { sync.problem(message) }
        },
        paste = {
            val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip
            val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.take(513)?.toString()
            if (text.isNullOrBlank()) sync.problem("Copy the code from Sift first.") else pair(text)
        },
        image = { runCatching { image.launch(arrayOf("image/*")) }.onFailure { sync.problem("No image picker available.") } },
        sync = { sync.start() }, auto = sync::automatic, stop = sync::stop, forget = sync::forget,
        retry = if (sync.hasPending()) ({ sync.retryPending() }) else null,
    )
    SiftPage(state,actions,back,open)
}

internal fun readPairingImage(context: Context, uri: Uri): String? {
    require(uri.scheme == "content")
    val resolver = context.contentResolver
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it,null,bounds) }
    if (bounds.outWidth !in 1..65535 || bounds.outHeight !in 1..65535) return null
    val options = BitmapFactory.Options().apply { inSampleSize = 1 }
    while (maxOf(bounds.outWidth,bounds.outHeight) / options.inSampleSize > 1800) options.inSampleSize *= 2
    val bitmap = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it,null,options) } ?: return null
    return try {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels,0,bitmap.width,0,0,bitmap.width,bitmap.height)
        val luminance = com.google.zxing.RGBLuminanceSource(bitmap.width, bitmap.height, pixels)
        val binary = com.google.zxing.BinaryBitmap(com.google.zxing.common.HybridBinarizer(luminance))
        val raw = runCatching {
            com.google.zxing.qrcode.QRCodeReader().decode(binary, mapOf(com.google.zxing.DecodeHintType.TRY_HARDER to true)).text
        }.getOrNull()
        raw?.takeIf { it.startsWith("pocket-sift:") }
            ?: QrReader.read(pixels,bitmap.width,bitmap.height).map { it.text }.singleOrNull { it.startsWith("pocket-sift:") }
    } finally { bitmap.recycle() }
}

@Composable
internal fun SiftPage(state: SyncState, action: SyncActions, back: () -> Unit, open: (Uri) -> Unit) {
    val c = MaterialTheme.colorScheme
    val t = MaterialTheme.typography
    val paired = state.mac != null
    val hasFolder = !state.folder.isNullOrBlank()
    var confirm by remember { mutableStateOf(false) }
    val feedback = LocalHapticFeedback.current
    Column(Modifier.fillMaxSize()) {
        Header("Screenshot sync",back) {
            if (paired || hasFolder) {
                TextButton({ confirm = true }) { Text(if (paired) "Disconnect" else "Reset",color=c.onSurfaceVariant) }
            }
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())
            .padding(horizontal=20.dp).padding(bottom=16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.height(if (paired) 6.dp else 20.dp))
            SyncArt(state.busy,paired)
            Spacer(Modifier.height(if (paired) 8.dp else 16.dp))
            Text(state.mac ?: "Sift on your Mac",style=if (paired) t.headlineMedium else t.headlineLarge,textAlign=TextAlign.Center,
                maxLines=2,overflow=TextOverflow.Ellipsis)
            Spacer(Modifier.height(8.dp))
            val explanation = when {
                state.progress != null -> state.progress.label
                !hasFolder -> "Keep screenshots on both devices over the same Wi-Fi."
                !paired -> "In Sift on your Mac, open Pocket sync and choose Show pairing code."
                state.last > 0 -> "Last synced " + relativeTime(state.last)
                else -> "Ready for your first sync"
            }
            Text(explanation,style=if (paired) t.bodyMedium else t.bodyLarge,color=c.onSurfaceVariant,
                textAlign=TextAlign.Center, modifier=Modifier.widthIn(max=350.dp).padding(horizontal=4.dp))
            if (state.busy) {
                LinearProgressIndicator(Modifier.width(148.dp).padding(top=6.dp))
            }
            if (paired) {
                Row(Modifier.fillMaxWidth().padding(top=16.dp,bottom=14.dp),verticalAlignment=Alignment.CenterVertically) {
                    Counter("From Sift",state.received+(state.progress?.stats?.received ?: 0))
                    VerticalDivider(Modifier.height(36.dp),color=c.outlineVariant)
                    Counter("To Sift",state.sent+(state.progress?.stats?.sent ?: 0))
                }
            } else Spacer(Modifier.height(32.dp))
            HorizontalDivider(color=c.outlineVariant)
            if (hasFolder) {
                Row(Modifier.fillMaxWidth().heightIn(min=76.dp).clip(RoundedCornerShape(12.dp))
                    .clickable(enabled=!state.busy,role=Role.Button,onClick=action.folder).padding(vertical=10.dp),
                    verticalAlignment=Alignment.CenterVertically) {
                    Icon(Icons.Outlined.FolderOpen,null,Modifier.size(24.dp),tint=c.onSurfaceVariant)
                    Column(Modifier.weight(1f).padding(horizontal=12.dp)) {
                        Text("On this phone",style=t.titleSmall)
                        Text(state.folder.orEmpty(),style=t.bodyMedium,color=c.onSurfaceVariant,maxLines=2,overflow=TextOverflow.Ellipsis)
                    }
                    Icon(Icons.Outlined.ChevronRight,"Change folder",tint=c.outline)
                }
            } else {
                Guide("01","Choose your Screenshots folder","Look in Pictures or DCIM. Only images in this folder will sync.")
                Guide("02","Scan the code in Sift","On your Mac, open Pocket sync and choose Show pairing code.")
            }
            if (hasFolder) {
                Row(Modifier.fillMaxWidth().heightIn(min=76.dp),verticalAlignment=Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Sync,null,Modifier.size(24.dp),tint=c.onSurfaceVariant)
                    Column(Modifier.weight(1f).padding(horizontal=12.dp)) {
                        Text("Auto-sync",style=t.titleSmall)
                        Text("When Pocket opens and periodically on unmetered networks.",style=t.bodySmall,color=c.onSurfaceVariant)
                    }
                    Switch(state.automatic,{ enabled ->
                        feedback.performHapticFeedback(if (enabled) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff)
                        action.auto(enabled)
                    },modifier=Modifier.semantics { contentDescription = "Auto-sync" })
                }
            }
            HorizontalDivider(color=c.outlineVariant)
            Text(if (hasFolder && !paired) "Pairing sends the images above to Sift. Mac screenshots go to " + ScreenshotFolder.destination + "."
                else "Mac screenshots go to " + ScreenshotFolder.destination + ". Deleting a copy won’t delete the original.",
                Modifier.fillMaxWidth().padding(top=16.dp),style=t.bodySmall,color=c.onSurfaceVariant)
            if (state.skipped > 0 && !state.busy) {
                Text("Skipped " + state.skipped + " unavailable, unsupported or oversized files. The limit is 32 MiB per image.",
                    Modifier.fillMaxWidth().padding(top=12.dp),style=t.bodySmall,color=c.onSurfaceVariant)
            }
            if (state.files.isNotEmpty()) {
                Text("From your Mac",style=t.titleLarge,modifier=Modifier.fillMaxWidth().padding(top=18.dp,bottom=9.dp))
                LazyRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    items(state.files,key={ it.uri.toString() }) { file ->
                        FilePicture(file,Modifier.width(110.dp).height(75.dp).clip(RoundedCornerShape(12.dp))
                            .background(c.surfaceContainer)
                            .clickable(role=Role.Button) { open(file.uri) }
                            .semantics { contentDescription = "Open " + file.name })
                    }
                }
            }
        }
        Column(Modifier.padding(horizontal=20.dp).padding(top=6.dp,bottom=14.dp),horizontalAlignment=Alignment.CenterHorizontally) {
            if (state.problem != null) {
                Text(state.problem,style=t.bodyMedium,color=c.error,modifier=Modifier.fillMaxWidth().padding(bottom=10.dp))
            }
            if (!paired && hasFolder && !state.busy) {
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceEvenly) {
                    TextButton(action.paste) { Text("Paste code") }
                    TextButton(action.image) { Text("Use QR image") }
                }
                if (action.retry != null) TextButton(action.retry) { Text("Recover connection") }
            }
            when {
                state.busy -> OutlinedButton(action.stop,Modifier.fillMaxWidth().heightIn(min=52.dp)) { Text("Stop sync") }
                paired -> ToolButton("Sync now",Icons.Outlined.Sync,action.sync,Modifier.fillMaxWidth())
                hasFolder -> ToolButton("Scan Sift code",Icons.Outlined.QrCodeScanner,action.scan,Modifier.fillMaxWidth())
                else -> ToolButton("Choose folder",Icons.Outlined.FolderOpen,action.folder,Modifier.fillMaxWidth())
            }
        }
    }
    if (confirm) AlertDialog(onDismissRequest={ confirm = false },
        title={ Text(if (paired) "Disconnect from Sift?" else "Forget this folder?") },
        text={ Text("Pocket will stop syncing and release folder access. Existing screenshots stay on both devices.") },
        confirmButton={ TextButton({ confirm=false; action.forget() }) { Text(if (paired) "Disconnect" else "Reset") } },
        dismissButton={ TextButton({ confirm=false }) { Text("Cancel") } })
}

@Composable
private fun Guide(number: String,title: String,description: String) {
    Row(Modifier.fillMaxWidth().padding(vertical=14.dp)) {
        Text(number,style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.primary,
            modifier=Modifier.width(36.dp).padding(top=2.dp))
        Column {
            Text(title,style=MaterialTheme.typography.titleSmall)
            Text(description,style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant,
                modifier=Modifier.padding(top=4.dp))
        }
    }
}

@Composable
private fun RowScope.Counter(label: String, value: Int) {
    Column(Modifier.weight(1f),horizontalAlignment=Alignment.CenterHorizontally) {
        Text(value.toString(),style=MaterialTheme.typography.headlineMedium)
        Text(label,style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun SyncArt(busy: Boolean, paired: Boolean) {
    val resources = LocalContext.current.resources
    val crab by produceState<android.graphics.Bitmap?>(null,resources) {
        value = withContext(Dispatchers.Default) {
            BitmapFactory.decodeResource(resources,R.drawable.toy_sift,BitmapFactory.Options().apply { inSampleSize = 4 })
        }
    }
    val progress = remember { Animatable(0f) }
    LaunchedEffect(busy,paired) {
        progress.animateTo(when { busy -> 1f; paired -> 0.78f; else -> 0.55f },
            spring(dampingRatio=.75f,stiffness=150f))
    }
    val ink = MaterialTheme.colorScheme.outline
    BoxWithConstraints(Modifier.fillMaxWidth().height(if (paired) 112.dp else 146.dp),contentAlignment=Alignment.Center) {
        val size = minOf(maxWidth / 3.2f,maxHeight)
        Row(verticalAlignment=Alignment.CenterVertically) {
            PocketArt("logo",Modifier.size(size*.98f).graphicsLayer { rotationZ = -7f + progress.value * 3 })
            Box(Modifier.width(size*.76f),contentAlignment=Alignment.Center) {
                Canvas(Modifier.fillMaxWidth().height(3.dp)) {
                    drawLine(ink.copy(alpha=.55f),Offset(0f,center.y),Offset(this.size.width,center.y),1.5.dp.toPx(),
                        pathEffect=PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(),4.dp.toPx())))
                }
                PocketArt("link",Modifier.size(size*.46f).graphicsLayer {
                    translationX = (progress.value-.62f)*this.size.width*.67f
                    translationY = -5.dp.toPx()
                    rotationZ = (progress.value-.62f)*40
                }.background(MaterialTheme.colorScheme.background,RoundedCornerShape(22.dp)))
            }
            Box(Modifier.size(size*1.1f),contentAlignment=Alignment.Center) {
                crab?.let { Image(it.asImageBitmap(),null,Modifier.fillMaxSize().graphicsLayer { rotationZ = 8f - progress.value * 5 }) }
            }
        }
    }
}
