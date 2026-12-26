package dev.dheeraj.pocket.download.engine

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.security.NetworkSecurityPolicy
import dev.dheeraj.pocket.storage.PocketSpace
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/** Entry point for the app: reads links, runs downloads and keeps their history. See ENGINE.md. */
class DownloadEngine private constructor(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val network = DeviceNetwork(context)
    private val mux = MuxSupport(Build.VERSION.SDK_INT)
    private val http = Http(
        isOnline = { network.isOnline },
        allowsCleartext = { NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted(it) },
    )
    private val ytDlp = BundledYtDlp.create(context)
    private val extractor = LinkExtractor(NativeExtractor(http, mux), ytDlp?.let { SiteExtractor(it, mux) })
    internal val notifier = DownloadNotifier(context)
    private val queue = DownloadQueue(
        scope = scope,
        store = HistoryStore(File(context.noBackupFilesDir, "downloads.json")),
        extractor = extractor,
        transfer = Transfer(http, FileFetcher(http), PieceFetcher(http), ytDlp, PlatformMuxer(mux)),
        shelf = DownloadsShelf(context),
        network = network,
        root = File(context.noBackupFilesDir, "downloads"),
        onEnd = notifier::ended,
        space = PocketSpace.budget(context),
    )

    /** True when yt-dlp is packaged. Without it, only media files, streams and pages with plain media work. */
    val supportsSites: Boolean = ytDlp != null

    /** Queue and history, newest first. Kept across restarts. */
    val downloads: StateFlow<List<DownloadRecord>> = queue.downloads

    /** Reads the first link in [text]. A single item comes back with its qualities. */
    suspend fun inspect(text: String): MediaCollection = withContext(Dispatchers.Default) { extractor.inspect(Links.require(text)) }

    /** Fills in the qualities of one item from a page with several. */
    suspend fun resolve(item: MediaItem): MediaItem = withContext(Dispatchers.Default) { extractor.resolve(item) }

    /** Starts a download and returns its id. Repeating an unfinished download returns the existing one. */
    fun enqueue(item: MediaItem, quality: Quality): String = queue.enqueue(item, quality).also { DownloadService.start(context) }

    /** Stops a download and deletes its partial data. */
    fun cancel(id: String) = queue.cancel(id)

    /** Restarts a failed or cancelled download. A failed one continues where it stopped if the server allows it. */
    fun retry(id: String) {
        notifier.dismiss(id)
        queue.retry(id)
        DownloadService.start(context)
    }

    /** Forgets a download, stopping it first if needed. The saved file stays. */
    fun remove(id: String) {
        notifier.dismiss(id)
        queue.remove(id)
    }

    /** Forgets everything that isn't queued or running. Saved files stay. */
    fun clearFinished() {
        downloads.value.filter { !it.state.isActive }.forEach { notifier.dismiss(it.id) }
        queue.clearFinished()
    }

    /** An intent that plays the saved file, or null when it is gone. */
    suspend fun openIntent(id: String): Intent? = saved(id)?.let(notifier::viewIntent)

    /** An intent that shares the saved file, or null when it is gone. */
    suspend fun shareIntent(id: String): Intent? = saved(id)?.let { record ->
        val send = Intent(Intent.ACTION_SEND)
            .setType(MediaTypes.mimeOf(record.fileExtension))
            .putExtra(Intent.EXTRA_STREAM, Uri.parse(record.contentUri))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        Intent.createChooser(send, null)
    }

    /** Runtime permissions to request before the first download. */
    fun missingPermissions(): List<String> = buildList {
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        if (Build.VERSION.SDK_INT < 29) add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }.filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

    internal fun cancelAll() = queue.cancelAll()

    internal fun interrupt() = queue.interrupt()

    internal suspend fun awaitHistory() = queue.awaitHistory()

    private suspend fun saved(id: String): DownloadRecord? = withContext(Dispatchers.IO) {
        val record = downloads.value.firstOrNull { it.id == id && it.contentUri != null } ?: return@withContext null
        try {
            context.contentResolver.openFileDescriptor(Uri.parse(record.contentUri), "r")?.use { record }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    companion object {
        @Volatile
        private var instance: DownloadEngine? = null

        internal fun isActiveDownload(id: String): Boolean =
            instance?.downloads?.value?.any { it.id == id && it.state.isActive } == true

        /** The one engine of this process. Cheap enough to call from the main thread. */
        fun get(context: Context): DownloadEngine = instance ?: synchronized(this) {
            instance ?: DownloadEngine(context.applicationContext).also { instance = it }
        }

        /** The first web link in clipboard or share text, or null. */
        fun findLink(text: String): String? = Links.find(text)
    }
}
