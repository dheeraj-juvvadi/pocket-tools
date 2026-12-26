package dev.dheeraj.pocket.download.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.StatFs
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.edit
import dev.dheeraj.pocket.download.engine.DownloadEngine
import dev.dheeraj.pocket.download.engine.MediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun rememberEngine(): DownloadEngine? {
    val app = LocalContext.current.applicationContext
    return produceState<DownloadEngine?>(null, app) {
        value = withContext(Dispatchers.IO) { DownloadEngine.get(app) }
    }.value
}

internal class AndroidPickerSource(private val engine: DownloadEngine, private val app: Context) : PickerSource {
    override suspend fun inspect(text: String) = engine.inspect(text)
    override suspend fun resolve(item: MediaItem) = engine.resolve(item)

    // Same volume and usable-space calculation used by the engine while assembling the file.
    override suspend fun availableBytes(): Long? = withContext(Dispatchers.IO) {
        try {
            StatFs(app.noBackupFilesDir.path).availableBytes
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    override suspend fun enqueue(pick: MediaPick) {
        withContext(Dispatchers.IO) { engine.enqueue(pick.item, pick.quality) }
    }
}

private const val NOTIFICATIONS_ASKED = "notificationsAsked"

/** Only pre-Android 10 storage access is mandatory. A declined alert leaves in-app progress available. */
@Composable
internal fun rememberTransferRequest(
    engine: DownloadEngine,
    onReady: (String) -> Unit,
    onDenied: () -> Unit,
): (String) -> Unit {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var waiting by rememberSaveable { mutableStateOf<String?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        val id = waiting ?: return@rememberLauncherForActivityResult
        waiting = null
        if (Build.VERSION.SDK_INT < 29 && grants[Manifest.permission.WRITE_EXTERNAL_STORAGE] != true) {
            onDenied()
        } else {
            onReady(id)
        }
    }
    return { id ->
        if (!checking && waiting == null) {
            checking = true
            scope.launch {
                try {
                    val missing = withContext(Dispatchers.IO) {
                        val permissions = engine.missingPermissions()
                        if (Build.VERSION.SDK_INT >= 33 && Manifest.permission.POST_NOTIFICATIONS in permissions) {
                            val preferences = app.getSharedPreferences("media_download", Context.MODE_PRIVATE)
                            if (preferences.getBoolean(NOTIFICATIONS_ASKED, false)) {
                                permissions - Manifest.permission.POST_NOTIFICATIONS
                            } else {
                                preferences.edit { putBoolean(NOTIFICATIONS_ASKED, true) }
                                permissions
                            }
                        } else permissions
                    }
                    if (missing.isEmpty()) {
                        onReady(id)
                    } else {
                        waiting = id
                        launcher.launch(missing.toTypedArray())
                    }
                } finally {
                    checking = false
                }
            }
        }
    }
}

internal fun Context.openStorageSettings() {
    try {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    } catch (_: ActivityNotFoundException) {
        startActivity(Intent(Settings.ACTION_SETTINGS))
    }
}
