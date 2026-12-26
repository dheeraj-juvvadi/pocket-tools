package dev.dheeraj.pocket.download.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.text.format.Formatter
import dev.dheeraj.pocket.PocketFile
import dev.dheeraj.pocket.ui.viewerIntent
import kotlin.math.roundToInt

/** Builds the ongoing notification and posts one when a download ends. */
internal class DownloadNotifier(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    init {
        manager.createNotificationChannels(
            listOf(
                NotificationChannel(ONGOING, "Downloads in progress", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
                NotificationChannel(ENDED, "Finished downloads", NotificationManager.IMPORTANCE_DEFAULT),
            ),
        )
    }

    fun ongoing(active: List<DownloadRecord>): Notification {
        val single = active.singleOrNull()
        val fractions = active.mapNotNull { it.progress?.fraction }
        val builder = Notification.Builder(context, ONGOING)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(single?.title ?: if (active.isEmpty()) "Downloads" else "${active.size} downloads")
            .setContentText(single?.let(::status))
            .setContentIntent(openApp())
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, (fractions.sum() / maxOf(1, active.size) * 100).roundToInt(), fractions.isEmpty())
        if (Build.VERSION.SDK_INT >= 31) builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        if (active.isNotEmpty()) {
            builder.addAction(action(if (single != null) "Cancel" else "Cancel all", DownloadService.CANCEL, single?.id))
        }
        return builder.build()
    }

    fun ended(record: DownloadRecord) {
        val completed = record.state == DownloadState.COMPLETED
        val builder = Notification.Builder(context, ENDED)
            .setSmallIcon(if (completed) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error)
            .setContentTitle(record.title)
            .setContentText(if (completed) "Saved to Downloads/Pocket" else record.error?.message)
            .setAutoCancel(true)
            .setContentIntent(viewIntent(record)?.let {
                PendingIntent.getActivity(context, record.id.hashCode(), it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), FLAGS)
            } ?: openApp())
        if (!completed) builder.addAction(action("Retry", DownloadService.RETRY, record.id))
        manager.notify(record.id, ENDED_ID, builder.build())
    }

    fun dismiss(id: String) = manager.cancel(id, ENDED_ID)

    fun viewIntent(record: DownloadRecord): Intent? = record.contentUri?.let {
        val type = MediaTypes.mimeOf(record.fileExtension)
        val mime = when {
            record.kind == Quality.Kind.AUDIO && type == "video/webm" -> "audio/webm"
            record.kind == Quality.Kind.AUDIO && !type.startsWith("audio/") -> "audio/*"
            type == "application/octet-stream" -> "video/*"
            else -> type
        }
        context.viewerIntent(PocketFile(Uri.parse(it), record.fileName ?: record.title, mime, record.finishedAt ?: record.createdAt))
    }

    private fun status(record: DownloadRecord): String {
        val progress = record.progress
        val done = progress?.downloadedBytes
        return when {
            record.state == DownloadState.WAITING_FOR_NETWORK -> "Waiting for a connection"
            record.state == DownloadState.QUEUED -> "Waiting"
            progress?.stage == TransferProgress.Stage.PROCESSING -> "Finishing"
            done == null -> "Starting"
            progress.totalBytes == null -> size(done)
            else -> "${size(done)} of ${size(progress.totalBytes)}"
        }
    }

    private fun size(bytes: Long) = Formatter.formatShortFileSize(context, bytes)

    private fun openApp(): PendingIntent? =
        context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { PendingIntent.getActivity(context, 0, it, FLAGS) }

    private fun action(label: String, action: String, id: String?): Notification.Action {
        // The data makes each download's intent distinct, since extras alone don't.
        val intent = Intent(context, DownloadService::class.java).setAction(action).setData(id?.let { Uri.fromParts("download", it, null) })
        return Notification.Action.Builder(null, label, PendingIntent.getService(context, 0, intent, FLAGS)).build()
    }

    private companion object {
        const val ONGOING = "downloads.ongoing"
        const val ENDED = "downloads.ended"
        const val ENDED_ID = 2
        const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    }
}
