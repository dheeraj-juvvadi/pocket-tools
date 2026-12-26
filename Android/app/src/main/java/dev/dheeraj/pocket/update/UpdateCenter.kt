package dev.dheeraj.pocket.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import dev.dheeraj.pocket.BuildConfig
import java.io.File
import java.io.IOException
import java.net.URL
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal enum class UpdatePhase { Idle, Checking, Current, Available, Downloading, Verifying, Ready, Saved, Unsupported }

internal data class UpdateStatus(
    val phase: UpdatePhase = UpdatePhase.Idle,
    val latest: Release? = null,
    val progress: Int = 0,
    val problem: String? = null,
    val daily: Boolean = true,
) {
    val busy get() = phase in setOf(UpdatePhase.Checking,UpdatePhase.Downloading,UpdatePhase.Verifying)
    val pending get() = latest != null && phase != UpdatePhase.Unsupported
}

/** Only the signed index is checked automatically. The user exports an update
 * to Files. Android handles any subsequent installation independently. */
internal class UpdateCenter(private val app: Context, private val scope: CoroutineScope) {
    val configured = !BuildConfig.DEBUG && BuildConfig.UPDATE_ROOT.startsWith("https://") &&
        BuildConfig.UPDATE_READ.isNotEmpty() && BuildConfig.UPDATE_KEY.isNotEmpty()
    private val prefs = app.getSharedPreferences("pocket-updates",Context.MODE_PRIVATE)
    private val status = MutableStateFlow(UpdateStatus(daily = prefs.getBoolean("daily",true)))
    val state = status.asStateFlow()
    private val folder get() = File(app.cacheDir,"verified-update")
    private var task: Job? = null
    private val edition get() = if (app.packageName.endsWith(".lite")) "lite" else "full"

    init {
        if (configured) launch {
            val raw = prefs.getString("feed",null)
            val cached = raw?.let { runCatching { read(it) }.getOrNull() }
            val keep = cached?.takeIf { it.code > BuildConfig.VERSION_CODE }
            folder.listFiles()?.filter { it.name != keep?.fileName }?.forEach { it.delete() }
            if (keep != null) show(keep)
            if (status.value.daily && System.currentTimeMillis() - prefs.getLong("checked",0) !in
                0 until TimeUnit.HOURS.toMillis(24)) refresh(silent=true)
        }
    }

    fun daily(on: Boolean) {
        prefs.edit().putBoolean("daily",on).apply()
        status.update { it.copy(daily=on) }
    }

    private fun launch(work: suspend CoroutineScope.() -> Unit) {
        if (!configured || task?.isActive == true) return
        task = scope.launch(Dispatchers.IO,block=work)
    }

    fun check() = launch { refresh(false) }

    private fun read(raw: String) = Release.read(raw,BuildConfig.UPDATE_KEY,app.packageName)

    private fun show(latest: Release) {
        if (latest.code <= BuildConfig.VERSION_CODE) {
            status.update { it.copy(phase=UpdatePhase.Current,latest=null,problem=null) }
            return
        }
        val file = File(folder,latest.fileName)
        val next = when {
            !latest.supported(Build.VERSION.SDK_INT,Build.SUPPORTED_ABIS.toList()) -> UpdatePhase.Unsupported
            file.exists() && verified(latest,file) -> UpdatePhase.Ready
            else -> UpdatePhase.Available
        }
        status.update { it.copy(phase=next,latest=latest,problem=null) }
    }

    private suspend fun refresh(silent: Boolean) {
        val before = status.value
        if (!silent) status.update { it.copy(phase=UpdatePhase.Checking,problem=null) }
        try {
            val raw = fetch(edition + ".json") { connection ->
                require(connection.contentLengthLong in 1..Release.MAX_FEED.toLong())
                val bytes = ByteArray(connection.contentLength)
                java.io.DataInputStream(connection.inputStream).use { it.readFully(bytes) }
                String(bytes,Charsets.UTF_8)
            }
            currentCoroutineContext().ensureActive()
            val release = read(raw)
            require(release.code >= prefs.getLong("highest",0))
            prefs.edit().putString("feed",raw).putLong("checked",System.currentTimeMillis())
                .putLong("highest",release.code).apply()
            show(release)
        } catch (cancel: CancellationException) { throw cancel }
        catch (e: Exception) {
            if (!silent) status.update { before.copy(daily=it.daily,problem=if (e is IOException)
                "Couldn’t reach the update service. Try again." else "Couldn’t verify the update. Nothing was installed.") }
        }
    }

    fun download() {
        val release = status.value.latest ?: return
        if (status.value.phase != UpdatePhase.Available) return
        launch {
            val part = File(folder,"download.part")
            val final = File(folder,release.fileName)
            val owner = coroutineContext.job
            status.update { it.copy(phase=UpdatePhase.Downloading,progress=0,problem=null) }
            try {
                if (!folder.isDirectory && !folder.mkdirs()) throw IOException()
                if (folder.usableSpace < release.bytes * 2 + 16_777_216L) {
                    status.update { it.copy(phase=UpdatePhase.Available,problem="Free up some storage before updating.") }
                    return@launch
                }
                fetch(release.fileName) { connection ->
                    require(connection.contentLengthLong == release.bytes)
                    connection.inputStream.use { source ->
                        part.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var count = 0L
                            while (count < release.bytes) {
                                owner.ensureActive()
                                val n = source.read(buffer,0,minOf(buffer.size.toLong(),release.bytes-count).toInt())
                                if (n <= 0) throw IOException()
                                output.write(buffer,0,n)
                                count += n
                                val percent = (100L * count / release.bytes).toInt()
                                if (percent != status.value.progress) status.update { it.copy(progress=percent) }
                            }
                        }
                    }
                }
                status.update { it.copy(phase=UpdatePhase.Verifying) }
                require(release.verify(part) { owner.ensureActive() })
                owner.ensureActive()
                if (!part.renameTo(final)) throw IOException()
                require(matchesInstalled(app,release,final))
                owner.ensureActive()
                status.update { it.copy(phase=UpdatePhase.Ready) }
            } catch (cancel: CancellationException) {
                status.update { it.copy(phase=UpdatePhase.Available,progress=0) }
                throw cancel
            } catch (e: Exception) {
                final.delete()
                status.update { it.copy(phase=UpdatePhase.Available,problem=if (e is IOException)
                    "Download interrupted. Try again." else "This file didn’t pass verification. It was removed.") }
            } finally { part.delete() }
        }
    }

    fun cancel() {
        if (status.value.phase == UpdatePhase.Downloading) task?.cancel()
    }

    private fun verified(release: Release, file: File) = runCatching {
        release.verify(file) && matchesInstalled(app,release,file)
    }.getOrDefault(false)

    fun export(destination: Uri,expectedName: String) {
        val release = status.value.latest ?: return
        if (status.value.phase !in setOf(UpdatePhase.Ready,UpdatePhase.Saved) ||
            release.fileName != expectedName || destination.scheme != "content") return
        launch {
            val file = File(folder,release.fileName)
            status.update { it.copy(phase=UpdatePhase.Verifying,problem=null) }
            if (!verified(release,file)) {
                file.delete()
                status.update { it.copy(phase=UpdatePhase.Available,problem="The file changed. Download a verified copy again.") }
                return@launch
            }
            try {
                val resolver = app.contentResolver
                val worker = coroutineContext.job
                val output = resolver.openOutputStream(destination,"wt") ?: throw IOException()
                output.use { sink ->
                    file.inputStream().use { input ->
                        val buf = ByteArray(65536)
                        while (true) {
                            worker.ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            sink.write(buf,0,n)
                        }
                    }
                }
                val saved = resolver.openInputStream(destination)?.use { input ->
                    release.verifyStream(input) { worker.ensureActive() }
                } == true
                if (!saved) throw IOException()
                status.update { it.copy(phase=UpdatePhase.Saved) }
            } catch (cancel: CancellationException) {
                status.update { it.copy(phase=UpdatePhase.Ready) }
                throw cancel
            } catch (_: Exception) {
                status.update { it.copy(phase=UpdatePhase.Ready,
                    problem="Couldn’t verify the saved copy. Discard it and try saving to Downloads.") }
            }
        }
    }

    private fun <T> fetch(name: String, read: (HttpsURLConnection) -> T): T {
        val conn = URL(BuildConfig.UPDATE_ROOT + name + "?" + BuildConfig.UPDATE_READ).openConnection() as HttpsURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.connectTimeout = 10_000
            conn.readTimeout = 20_000
            conn.setRequestProperty("Accept-Encoding","identity")
            if (conn.responseCode != 200) throw IOException()
            return read(conn)
        } finally { conn.disconnect() }
    }

    companion object {
        @Suppress("DEPRECATION")
        internal fun matchesInstalled(app: Context, release: Release, archive: File): Boolean {
            val pm = app.packageManager
            val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
            val current = pm.getPackageInfo(app.packageName,flags)
            val candidate = pm.getPackageArchiveInfo(archive.path,flags) ?: return false
            fun signers(info: PackageInfo) = (if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners
                else info.signatures)?.toSet().orEmpty()
            val expected = signers(current)
            return candidate.packageName == app.packageName && candidate.packageName == release.app &&
                candidate.versionName == release.version && PackageInfoCompat.getLongVersionCode(candidate) == release.code &&
                release.code > PackageInfoCompat.getLongVersionCode(current) && expected.isNotEmpty() && expected == signers(candidate)
        }
    }
}
