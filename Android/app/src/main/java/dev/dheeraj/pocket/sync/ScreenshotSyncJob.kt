package dev.dheeraj.pocket.sync

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import kotlinx.coroutines.*
import java.util.concurrent.TimeUnit

/** No daemon or wake lock. Photo changes can wake Pocket early. Android still controls timing
 * and batches work in the background. The periodic job also checks for new Mac screenshots. */
class ScreenshotSyncJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val tasks = mutableMapOf<Int,Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        val sync = SiftSync.get(applicationContext)
        val task = scope.launch(start=CoroutineStart.LAZY) {
            try { sync.run() }
            finally {
                if (isActive) {
                    tasks.remove(params.jobId)
                    jobFinished(params,false)
                    if (params.jobId == CHANGED) {
                        // A content trigger is one-shot. Re-arm after this execution has left the scheduler.
                        delay(500)
                        val prefs = getSharedPreferences("sift-sync",MODE_PRIVATE)
                        if (prefs.contains("mac") && prefs.getBoolean("auto",true)) {
                            val source = prefs.getString("tree",null)?.let { ScreenshotFolder(applicationContext, Uri.parse(it)) }
                            schedule(applicationContext,true,source?.children,refreshTrigger=true,
                                mobile=prefs.getBoolean("mobile",false))
                        }
                    }
                }
            }
        }
        tasks[params.jobId] = task
        task.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        tasks.remove(params.jobId)?.cancel()
        return false
    }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    companion object {
        internal const val PERIODIC = 31531
        internal const val CHANGED = 31532

        internal fun schedule(context: Context, active: Boolean, children: Uri?, refreshTrigger: Boolean = false,
                              mobile: Boolean = false): Boolean {
            val jobs = context.getSystemService(JobScheduler::class.java) ?: return false
            if (!active) {
                jobs.cancel(PERIODIC)
                jobs.cancel(CHANGED)
                return true
            }
            val component = ComponentName(context,ScreenshotSyncJob::class.java)
            val network = if (mobile) JobInfo.NETWORK_TYPE_ANY else JobInfo.NETWORK_TYPE_UNMETERED
            @Suppress("DEPRECATION")
            fun matches(id: Int) = jobs.getPendingJob(id)?.networkType == network
            fun job(id: Int) = JobInfo.Builder(id,component)
                .setRequiredNetworkType(network)
                .setRequiresStorageNotLow(true)
            val ok = runCatching {
                matches(PERIODIC) || jobs.schedule(job(PERIODIC)
                    .setPersisted(true).setPeriodic(TimeUnit.MINUTES.toMillis(15)).build()) == JobScheduler.RESULT_SUCCESS
            }.getOrDefault(false)
            // Some document providers don't publish change events. The periodic pass remains active.
            runCatching {
                if (refreshTrigger || !matches(CHANGED)) {
                    val watch = job(CHANGED).setTriggerContentUpdateDelay(3000).setTriggerContentMaxDelay(30_000)
                    val flag = JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS
                    if (children != null) watch.addTriggerContentUri(JobInfo.TriggerContentUri(children,flag))
                    watch.addTriggerContentUri(JobInfo.TriggerContentUri(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,flag))
                    watch.addTriggerContentUri(JobInfo.TriggerContentUri(PhoneMedia.movies,flag))
                    jobs.schedule(watch.build())
                }
            }
            return ok
        }
    }
}
