package dev.dheeraj.pocket.scan

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.dheeraj.pocket.ui.Header

@Composable
internal fun PairingScanner(
    onBack: () -> Unit,
    onCode: (String) -> Unit,
    onImage: () -> Unit,
    onPaste: () -> Unit,
    onPlayScan: (() -> Unit)? = null,
) {
    CameraScreen(CameraActions("Scan Sift code", onBack, onImage, onPaste, onPlayScan, onCode = onCode))
}

@Composable
internal fun PageCamera(
    pageNumber: Int,
    onBack: () -> Unit,
    automatic: Boolean,
    onPhoto: (ByteArray) -> Unit,
    onImage: () -> Unit,
    onFiles: () -> Unit,
    onSystemCamera: () -> Unit,
) {
    CameraScreen(CameraActions("Page $pageNumber", onBack, onImage, onFiles, onSystemCamera,
        onPhoto = onPhoto, automatic = automatic))
}

internal class CameraActions(
    val title: String,
    val back: () -> Unit,
    val image: () -> Unit,
    val alternative: () -> Unit,
    val external: (() -> Unit)?,
    val onCode: ((String) -> Unit)? = null,
    val onPhoto: ((ByteArray) -> Unit)? = null,
    val automatic: Boolean = false,
) {
    val pairing = onCode != null
}

private fun Context.hasCameraAccess() =
    checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

@Composable
private fun CameraScreen(actions: CameraActions) {
    BackHandler(onBack = actions.back)
    val context = LocalContext.current
    val activity = LocalActivity.current
    var allowed by remember { mutableStateOf(context.hasCameraAccess()) }
    var asked by rememberSaveable { mutableStateOf(false) }
    var requesting by rememberSaveable { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    var settingsMissing by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        requesting = false
        allowed = granted && context.hasCameraAccess()
    }

    fun ask() {
        if (requesting) return
        asked = true
        requesting = true
        failure = null
        runCatching { permission.launch(Manifest.permission.CAMERA) }.onFailure { requesting = false }
    }

    fun settings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
        runCatching { context.startActivity(intent) }.onFailure { settingsMissing = true }
    }

    LifecycleResumeEffect(Unit) {
        allowed = context.hasCameraAccess()
        if (!allowed && !asked) ask()
        onPauseOrDispose { }
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        when {
            allowed && failure == null -> LiveCamera(actions) {
                allowed = context.hasCameraAccess()
                failure = it
            }
            requesting || (!asked && !allowed && failure == null) -> Box(contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(28.dp).semantics { contentDescription = "Requesting camera access" })
            }
            else -> {
                val canAsk = activity?.shouldShowRequestPermissionRationale(Manifest.permission.CAMERA) == true
                CameraRecovery(actions, allowed, canAsk, failure, settingsMissing,
                    retry = { if (allowed) failure = null else ask() }, settings = ::settings)
            }
        }
    }
}

@Composable
internal fun CameraRecovery(
    actions: CameraActions, allowed: Boolean, canAsk: Boolean, failure: String?, settingsMissing: Boolean,
    retry: () -> Unit, settings: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val settingsFirst = !allowed && !canAsk && !settingsMissing
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Header(actions.title, actions.back)
        Column(
            Modifier.weight(1f).widthIn(max = 460.dp).fillMaxWidth()
                .verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)
        ) {
            Icon(Icons.Outlined.NoPhotography, null, Modifier.size(32.dp), tint = colors.onSurfaceVariant)
            Text(if (allowed) "Camera unavailable" else "Camera access is off",
                style = MaterialTheme.typography.headlineMedium)
            Text(when {
                settingsMissing -> "In Android Settings, open Apps, then Pocket, Permissions and Camera."
                allowed -> failure.orEmpty()
                settingsFirst -> "In Pocket’s settings, open Permissions and allow Camera."
                actions.pairing -> "Allow Pocket to read the QR code on your Mac, or choose an image or paste the code."
                else -> "Allow Pocket to photograph a page, or import one from Photos or Files."
            }, style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            Spacer(Modifier.height(4.dp))
            when {
                settingsFirst -> ScanButton("Open settings", Icons.Outlined.Settings, settings, primary = true)
                allowed -> ScanButton("Try again", Icons.Outlined.Refresh, retry, primary = true)
                else -> ScanButton("Allow camera", Icons.Outlined.CameraAlt, retry, primary = true)
            }
            if (!allowed && !settingsFirst && !settingsMissing) {
                TextButton(settings) { Text("Open settings") }
            }
            HorizontalDivider(Modifier.padding(vertical = 8.dp), color = colors.outlineVariant)
            CameraImports(actions)
            // Android blocks ACTION_IMAGE_CAPTURE when our declared permission is denied.
            if (allowed || actions.pairing) actions.external?.let { external ->
                TextButton(external) { Text(if (actions.pairing) "Use Google scanner" else "Use system camera") }
            }
        }
    }
}

@Composable
internal fun CameraImports(actions: CameraActions, stacked: Boolean = false) {
    val buttons: @Composable (Modifier) -> Unit = { modifier ->
        ScanButton(if (actions.pairing) "Image" else "Photos", Icons.Outlined.PhotoLibrary,
            actions.image, modifier)
        if (actions.pairing) ScanButton("Paste", Icons.Outlined.ContentPaste, actions.alternative, modifier)
        else ScanButton("Files", Icons.Outlined.FolderOpen, actions.alternative, modifier)
    }
    if (stacked) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { buttons(Modifier.fillMaxWidth()) }
    } else {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) { buttons(Modifier.weight(1f)) }
    }
}
