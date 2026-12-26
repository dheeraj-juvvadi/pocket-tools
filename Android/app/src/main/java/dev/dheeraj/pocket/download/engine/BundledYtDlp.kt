package dev.dheeraj.pocket.download.engine

import android.content.Context
import java.io.File
import java.lang.reflect.InvocationTargetException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The yt-dlp packaged by the full edition through youtubedl-android. It is bound at runtime, so the lite
 * edition compiles and ships without it.
 */
internal class BundledYtDlp private constructor(private val context: Context) : YtDlp {
    private val starting = Mutex()
    private var library: Library? = null

    override suspend fun run(arguments: List<String>, onLine: (String) -> Unit): YtDlp.Result {
        val library = start()
        // Interrupting the thread makes the library stop the yt-dlp process.
        return runInterruptible(Dispatchers.IO) {
            library.execute(arguments, File(context.cacheDir, "yt-dlp"), onLine)
        }
    }

    /** Unpacks Python on first use, which takes a few seconds. */
    private suspend fun start(): Library = starting.withLock {
        library ?: runInterruptible(Dispatchers.IO) {
            discardOldYtDlp()
            try {
                Library(context.classLoader).also { it.initialize(context) }
            } catch (e: Exception) {
                if (e is InterruptedException) throw e
                val full = context.noBackupFilesDir.usableSpace < MIN_UNPACK_BYTES
                throw EngineException(if (full) EngineError.NO_SPACE else EngineError.UNKNOWN, "yt-dlp didn't start", e)
            }
        }.also { library = it }
    }

    /** The library copies yt-dlp out of the APK once and never again, so an app update has to clear the copy. */
    private fun discardOldYtDlp() {
        val version = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime.toString()
        val marker = File(context.noBackupFilesDir, "pocket-yt-dlp-version")
        if (marker.exists() && marker.readText() == version) return
        File(context.noBackupFilesDir, "youtubedl-android/yt-dlp").deleteRecursively()
        marker.writeText(version)
    }

    /** The parts of youtubedl-android 0.18.1 that the engine calls. */
    internal class Library(loader: ClassLoader) {
        private val type = loader.loadClass(NAME)
        private val requestType = loader.loadClass("${NAME}Request")
        private val responseType = loader.loadClass("${NAME}Response")
        private val newRequest = requestType.getConstructor(List::class.java)
        private val addOption = requestType.getMethod("addOption", String::class.java, String::class.java)
        private val addCommands = requestType.getMethod("addCommands", List::class.java)
        private val execute = type.getMethod(
            "execute", requestType, String::class.java, Boolean::class.javaPrimitiveType, Function3::class.java,
        )
        private val output = responseType.getMethod("getOut")
        private val errors = responseType.getMethod("getErr")
        private val instance = type.getMethod("getInstance").invoke(null)

        fun initialize(context: Context) {
            unwrapped { type.getMethod("init", Context::class.java).invoke(instance, context) }
        }

        fun execute(arguments: List<String>, cache: File, onLine: (String) -> Unit): YtDlp.Result {
            val request = newRequest.newInstance(emptyList<String>())
            // Solved player scripts are reused from here. Without it every YouTube link solves them again.
            addOption.invoke(request, "--cache-dir", cache.path)
            addCommands.invoke(request, arguments)
            val callback: (Float, Long, String) -> Unit = { _, _, line -> onLine(line) }
            return try {
                val response = unwrapped { execute.invoke(instance, request, null, false, callback) }
                YtDlp.Result(true, output.invoke(response) as String, errors.invoke(response) as String)
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                YtDlp.Result(false, "", e.message.orEmpty())
            }
        }

        private fun <T> unwrapped(call: () -> T): T = try {
            call()
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    companion object {
        private const val NAME = "com.yausername.youtubedl_android.YoutubeDL"
        private const val MIN_UNPACK_BYTES = 80L * 1024 * 1024

        /** Null in the lite edition, on an ABI the APK doesn't cover, or when native libraries weren't extracted. */
        fun create(context: Context): BundledYtDlp? {
            val packaged = try {
                Class.forName(NAME, false, context.classLoader)
                true
            } catch (_: ClassNotFoundException) {
                false
            }
            val runnable = File(context.applicationInfo.nativeLibraryDir, "libpython.so").exists()
            return if (packaged && runnable) BundledYtDlp(context) else null
        }
    }
}
