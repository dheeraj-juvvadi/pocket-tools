package dev.dheeraj.pocket.scan

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

@Composable
fun ScannerScreen(
    onBack: () -> Unit,
    onSaved: (Uri, String) -> Unit,
    initialUris: List<Uri> = emptyList()
) {
    val model: ScannerModel = viewModel()
    val id = rememberSaveable { UUID.randomUUID().toString() }
    LaunchedEffect(id) { model.open(id, initialUris) }
    if (model.session != id) return

    val context = LocalContext.current
    val activity = LocalActivity.current
    val scope = rememberCoroutineScope()
    var panel by rememberSaveable { mutableStateOf(ScannerPanel.Review) }
    var opening by remember { mutableStateOf<Job?>(null) }
    var fallback by rememberSaveable { mutableStateOf(false) }
    var captureUri by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmed by rememberSaveable { mutableStateOf<String?>(null) }
    var launched by rememberSaveable { mutableStateOf<String?>(null) }
    var logged by rememberSaveable { mutableStateOf<String?>(null) }

    val chooseFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (model.session == id) model.importImages(uris, InputSource.Picker)
    }
    val chooseOne = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (model.session == id && uri != null) model.importImages(listOf(uri), InputSource.Picker)
    }
    val choosePhotos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
        if (model.session == id) model.importImages(uris, InputSource.Picker)
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        val uri = captureUri?.let(Uri::parse)
        captureUri = null
        if (model.session == id) {
            if (success && uri != null) model.importImages(listOf(uri), InputSource.SystemCamera)
            else {
                val storage = model.storage
                scope.launch(Dispatchers.IO) { storage.discardCamera() }
            }
        }
    }
    val auto = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { response ->
        if (response.resultCode == Activity.RESULT_OK && model.session == id) {
            val pages = runCatching {
                GmsDocumentScanningResult.fromActivityResultIntent(response.data)?.pages?.map { it.imageUri }
            }.getOrNull().orEmpty()
            if (pages.isNotEmpty()) model.importImages(pages, InputSource.DocumentScanner)
            else model.message = "The scanner returned no pages. Try Camera or Photos."
        } else if (response.data?.hasExtra(ActivityResultContracts.StartIntentSenderForResult.EXTRA_SEND_INTENT_EXCEPTION) == true) {
            fallback = true
        }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { target ->
        if (model.session == id) model.save(target)
    }

    fun exit() {
        model.close()
        onBack()
    }

    fun back() {
        when {
            opening != null -> opening?.cancel()
            model.work != null -> model.cancel()
            model.saved != null -> exit()
            panel != ScannerPanel.Review -> panel = ScannerPanel.Review
            model.book.pages.isNotEmpty() -> panel = ScannerPanel.Discard
            else -> exit()
        }
    }
    BackHandler { back() }
    val actions = CaptureActions(
        auto = {
            panel = ScannerPanel.Review
            if (activity == null) fallback = true
            else {
                val task = scope.launch {
                    try {
                        val options = GmsDocumentScannerOptions.Builder()
                            .setGalleryImportAllowed(true)
                            .setPageLimit(model.book.remaining.coerceAtLeast(1))
                            .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
                            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
                            .build()
                        val sender = withTimeoutOrNull(35_000) {
                            GmsDocumentScanning.getClient(options).getStartScanIntent(activity).awaitScanResult()
                        }
                        if (sender == null) fallback = true
                        else if (!activity.isFinishing && !activity.isDestroyed) {
                            auto.launch(IntentSenderRequest.Builder(sender).build())
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        fallback = true
                    } finally {
                        opening = null
                    }
                }
                if (task.isActive) opening = task
            }
        },
        camera = {
            panel = ScannerPanel.Review
            val storage = model.storage
            scope.launch {
                try {
                    val uri = withContext(Dispatchers.IO) { storage.discardCamera(); storage.cameraUri() }
                    captureUri = uri.toString()
                    camera.launch(uri)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    captureUri = null
                    model.message = "Couldn’t open the camera. Choose Photos to import a page."
                }
            }
        },
        gallery = {
            panel = ScannerPanel.Review
            try {
                val request = PickVisualMediaRequest.Builder()
                    .setMediaType(ActivityResultContracts.PickVisualMedia.ImageOnly)
                if (model.book.remaining <= 1) {
                    chooseOne.launch(request.build())
                } else {
                    choosePhotos.launch(request.setOrderedSelection(true).setMaxItems(model.book.remaining).build())
                }
            } catch (_: Exception) {
                model.message = "Couldn’t open Photos. Try importing images from Files."
            }
        },
        files = {
            panel = ScannerPanel.Review
            try {
                chooseFiles.launch(arrayOf("image/*"))
            } catch (_: Exception) {
                model.message = "Couldn’t open the file picker. Try sharing a photo to Pocket."
            }
        }
    )

    val book = model.book
    val storage = model.storage
    val page = book.current
    val done = { panel = ScannerPanel.Review }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth >= 760.dp || (maxWidth > maxHeight && maxWidth >= 520.dp)
            when {
                page == null -> EmptyScanner(actions, wide, ::back, model.canUndo, model::undo)
                panel == ScannerPanel.Crop -> CropEditor(model, page, wide, done)
                panel == ScannerPanel.Finish -> FinishEditor(model, page, wide, done)
                panel == ScannerPanel.Inspect -> InspectPage(model, page, done)
                else -> ScanReview(model, wide, ::back) { panel = it }
            }
        }
    }

    when (panel) {
        ScannerPanel.Add -> AddPageSheet(actions, done)
        ScannerPanel.Export -> ExportSheet(model.options, storage, book.pages, done) { settings ->
            done()
            model.prepare(settings)
        }
        ScannerPanel.Discard -> ScanConfirm(
            "Discard scan?", "The pages in this scan haven’t been saved.", "Discard", "Keep editing",
            onConfirm = ::exit, onDismiss = done, destructive = true
        )
        ScannerPanel.Remove -> ScanConfirm(
            "Remove page ${book.selected + 1}?", "You can undo this while editing.", "Remove", "Cancel",
            onConfirm = { done(); model.remove() }, onDismiss = done, destructive = true
        )
        else -> Unit
    }
    if (fallback) {
        ScanConfirm(
            "Auto scan unavailable",
            "Google Play services may need to download the scanner. You can use the camera now and adjust the edges in Pocket.",
            "Use camera", "Cancel", onConfirm = { fallback = false; actions.camera() }, onDismiss = { fallback = false }
        )
    }
    if (opening != null) ScanProgress(ScanWork("Opening scanner")) { opening?.cancel() }
    model.work?.let { ScanProgress(it, model::cancel) }
    model.message?.let { error -> ScanNotice(error) { model.message = null } }
    model.feedback?.let { text ->
        LaunchedEffect(text) {
            Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
            model.feedback = null
        }
    }
    model.recognized?.let { text ->
        TextResultSheet(text, book.selected + 1, { model.recognized = null }) {
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
            launchExternal(context, Intent.createChooser(send, "Share text"), model, "No app could share the selected text.")
        }
    }

    model.prepared?.let { pdf ->
        if (pdf.pagesWithoutText > 0 && pdf.id != confirmed) {
            val missing = if (pdf.pagesWithoutText == 1) "1 page" else "${pdf.pagesWithoutText} pages"
            ScanConfirm(
                "Some pages have no text",
                "No text was detected on $missing. All pages will still appear in the PDF.",
                "Save anyway", "Review", onConfirm = { confirmed = pdf.id }, onDismiss = { model.save(null) }
            )
        } else if (launched != pdf.id && model.work == null) {
            LaunchedEffect(pdf.id) {
                launched = pdf.id
                try {
                    save.launch(pdf.filename)
                } catch (_: Exception) {
                    model.save(null)
                    model.message = "Couldn’t open the save dialog. Check the Files app and try again."
                }
            }
        }
    }
    model.saved?.let { result ->
        val uri = Uri.parse(result.uri)
        LaunchedEffect(result.uri) {
            if (logged != result.uri) {
                logged = result.uri
                onSaved(uri, result.title)
            }
        }
        SavedSheet(result, storage, book.pages, ::exit, open = {
            val show = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/pdf")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            launchExternal(context, show, model)
        }, share = {
            val send = Intent(Intent.ACTION_SEND).setType("application/pdf")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply {
                    clipData = ClipData.newUri(context.contentResolver, result.title, uri)
                }
            launchExternal(context, Intent.createChooser(send, "Share PDF"), model)
        })
    }
}

private fun launchExternal(
    context: Context, intent: Intent, model: ScannerModel,
    failure: String = "No app could open this file. It’s still available in Files."
) {
    try {
        context.startActivity(intent)
    } catch (_: Exception) {
        model.message = failure
    }
}
