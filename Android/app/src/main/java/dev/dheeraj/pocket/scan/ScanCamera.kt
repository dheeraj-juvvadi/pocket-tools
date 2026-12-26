package dev.dheeraj.pocket.scan

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs

internal data class Viewfinder(val aspect: Float, val hasFlash: Boolean, val automatic: Boolean)

/** One foreground preview. All camera operations and image reads run on the same queue. */
internal class ScanCamera(
    private val context: Context,
    private val displayDegrees: Int,
    private val onReady: (Viewfinder) -> Unit,
    private val onFailure: (String) -> Unit,
    private val onPhoto: ((ByteArray) -> Unit)?,
    private val onCode: ((String) -> Unit)?,
    private val onGuide: ((PageGuide) -> Unit)?,
) {
    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("Pocket scanner").apply { start() }
    private val worker = Handler(thread.looper)
    private val pairing = onCode != null
    @Volatile private var closed = false
    private var opening = false
    private var finished = false
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var preview: Surface? = null
    private var reader: ImageReader? = null
    private var pageReader: ImageReader? = null
    private var tracker: PageTracker? = null
    private var rotation = 0
    private var focus = CaptureRequest.CONTROL_AF_MODE_OFF
    private var torch = false
    private var awaitingFocus = false
    private var capturing = false
    private var pendingFinder: Viewfinder? = null
    private val timeout = Runnable { fail("The camera took too long to respond. Close other camera apps and try again.") }

    private fun deliver(action: () -> Unit) {
        main.post { if (!closed) action() }
    }

    private fun attempt(action: () -> Unit) {
        if (closed || finished) return
        try {
            action()
        } catch (_: SecurityException) {
            fail("Allow camera access for Pocket in Settings.")
        } catch (error: CameraAccessException) {
            fail(if (error.reason == CameraAccessException.CAMERA_DISABLED)
                "Camera access is disabled. Check your phone’s privacy controls."
            else "Close other camera apps and try again.")
        } catch (_: Exception) {
            fail("Couldn’t start the camera. Try again or choose a photo.")
        }
    }

    fun open(texture: SurfaceTexture) {
        worker.post { attempt {
            worker.postDelayed(timeout, 8_000)
            val manager = checkNotNull(context.getSystemService(CameraManager::class.java))
            val cameras = manager.cameraIdList.mapNotNull { id ->
                runCatching { id to manager.getCameraCharacteristics(id) }.getOrNull()
            }
            val chosen = cameras.firstOrNull {
                it.second[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_BACK
            } ?: cameras.firstOrNull()
            if (chosen == null) {
                fail("No camera found on this device.")
                return@attempt
            }
            val (id, info) = chosen
            val streams = checkNotNull(info[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP])
            val format = if (pairing) ImageFormat.YUV_420_888 else ImageFormat.JPEG
            val frames = CameraFrames.choose(
                streams.getOutputSizes(SurfaceTexture::class.java).map { FrameSize(it.width, it.height) },
                streams.getOutputSizes(format).map { FrameSize(it.width, it.height) },
                pairing
            )
            val modes = info[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES] ?: intArrayOf()
            focus = listOf(
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO,
                CaptureRequest.CONTROL_AF_MODE_AUTO
            ).firstOrNull { it in modes } ?: CaptureRequest.CONTROL_AF_MODE_OFF
            val front = info[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_FRONT
            rotation = imageRotation(info[CameraCharacteristics.SENSOR_ORIENTATION] ?: 0, displayDegrees, front)
            texture.setDefaultBufferSize(frames.preview.width, frames.preview.height)
            preview = Surface(texture)
            reader = ImageReader.newInstance(frames.output.width, frames.output.height, format, 2).also {
                it.setOnImageAvailableListener({ source -> attempt { read(source) } }, worker)
            }
            if (onGuide != null) {
                // Match the preview's field of view. Never estimate a crop from a differently
                // letterboxed stream. Small YUV outputs keep the extra bandwidth low.
                val size = streams.getOutputSizes(ImageFormat.YUV_420_888).orEmpty()
                    .filter { it.width <= 1280 && abs(it.width.toFloat() / it.height - frames.preview.ratio) < .01f }
                    .minByOrNull { abs(it.width - 640) }
                if (size != null) {
                    tracker = PageTracker(rotation, front)
                    pageReader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2).also {
                        it.setOnImageAvailableListener({ source -> attempt {
                            if (source === pageReader) read(source)
                        } }, worker)
                    }
                }
            }
            val finder = Viewfinder(frames.preview.aspect(rotation), info[CameraCharacteristics.FLASH_INFO_AVAILABLE] == true,
                pageReader != null)
            if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                throw SecurityException()
            }
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    opening = false
                    device = camera
                    if (closed || finished) release() else attempt { configure(camera, finder) }
                }

                override fun onDisconnected(camera: CameraDevice) {
                    opening = false
                    camera.close()
                    fail("The camera disconnected. Try again.")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    opening = false
                    camera.close()
                    fail(when (error) {
                        ERROR_CAMERA_IN_USE, ERROR_MAX_CAMERAS_IN_USE -> "Another app is using the camera. Close it and try again."
                        ERROR_CAMERA_DISABLED -> "Camera access is disabled. Check your phone’s privacy controls."
                        else -> "The camera stopped responding. Try again."
                    })
                }
            }, worker)
            opening = true
        } }
    }

    @Suppress("DEPRECATION") // This overload also supports Android 8.
    private fun configure(camera: CameraDevice, finder: Viewfinder) {
        val outputs = listOfNotNull(checkNotNull(preview), checkNotNull(reader).surface, pageReader?.surface)
        val state = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(value: CameraCaptureSession) {
                if (closed || finished) return value.close()
                session = value
                attempt {
                    pendingFinder = finder
                    repeatPreview()
                    if (focus == CaptureRequest.CONTROL_AF_MODE_AUTO) triggerFocus()
                }
            }

            override fun onConfigureFailed(value: CameraCaptureSession) {
                value.close()
                attempt { retryWithoutAnalysis(camera, finder) }
            }
        }
        try {
            camera.createCaptureSession(outputs, state, worker)
        } catch (_: IllegalArgumentException) {
            retryWithoutAnalysis(camera, finder)
        }
    }

    /** Legacy devices may not support preview, JPEG and YUV simultaneously. Retry once,
     * retaining the live preview, focus, light and shutter on the same Pocket screen. */
    private fun retryWithoutAnalysis(camera: CameraDevice, finder: Viewfinder) {
        if (pageReader == null) {
            fail("This camera couldn’t start a preview. Try another way to scan.")
            return
        }
        pageReader?.close()
        pageReader = null
        tracker = null
        configure(camera, finder.copy(automatic = false))
    }

    private fun request(still: Boolean = false): CaptureRequest.Builder {
        val template = if (still) CameraDevice.TEMPLATE_STILL_CAPTURE else CameraDevice.TEMPLATE_PREVIEW
        return checkNotNull(device).createCaptureRequest(template).apply {
            if (!still) addTarget(checkNotNull(preview))
            if (!still) pageReader?.let { addTarget(it.surface) }
            if (still || pairing) addTarget(checkNotNull(reader).surface)
            set(CaptureRequest.CONTROL_AF_MODE, focus)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            if (torch) set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
            if (still) {
                set(CaptureRequest.JPEG_ORIENTATION, rotation)
                set(CaptureRequest.JPEG_QUALITY, 94.toByte())
            }
        }
    }

    private val previewEvents = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
            pendingFinder?.let { finder ->
                pendingFinder = null
                worker.removeCallbacks(timeout)
                if (!finished) deliver { onReady(finder) }
            }
            if (awaitingFocus) when (result[CaptureResult.CONTROL_AF_STATE]) {
                CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED,
                CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> attempt { takePhoto() }
            }
        }
    }

    private fun repeatPreview() {
        checkNotNull(session).setRepeatingRequest(request().build(), previewEvents, worker)
    }

    fun light(enabled: Boolean) {
        worker.post { attempt {
            if (capturing) return@attempt
            torch = enabled
            repeatPreview()
        } }
    }

    private fun triggerFocus() {
        val trigger = request().apply { set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START) }
        checkNotNull(session).capture(trigger.build(), null, worker)
    }

    fun capture() {
        worker.post { attempt {
            if (capturing || pairing) return@attempt
            capturing = true
            worker.removeCallbacks(timeout)
            worker.postDelayed(timeout, 8_000)
            awaitingFocus = true
            if (focus == CaptureRequest.CONTROL_AF_MODE_OFF) takePhoto() else {
                triggerFocus()
                // Some legacy cameras omit AF state or fail to lock on blank paper.
                worker.postDelayed({ attempt { takePhoto() } }, 700)
            }
        } }
    }

    private fun takePhoto() {
        if (!awaitingFocus) return
        awaitingFocus = false
        checkNotNull(session).capture(request(still = true).build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, failure: CaptureFailure) {
                fail("The camera couldn’t take a photo. Try again.")
            }
        }, worker)
    }

    private val decoder by lazy { PairingDecoder() }
    private val analysis = CoroutineScope(Dispatchers.Default)
    private var decoding: Job? = null
    private var luminance = ByteArray(0)
    private var nextRead = 0L

    private fun read(source: ImageReader) {
        val image = source.acquireLatestImage() ?: return
        if (source === reader && !pairing) {
            val photo = image.use {
                val buffer = it.planes[0].buffer
                ByteArray(buffer.remaining()).also { bytes -> buffer.get(bytes) }
            }
            deliver { onPhoto?.invoke(photo) }
            finished = true
            release()
            return
        }
        // Return the camera buffer before decoding. Never queue frames behind a slow read.
        val width = image.width
        val height = image.height
        val stride = image.use {
            val now = SystemClock.elapsedRealtime()
            if (capturing || pendingFinder != null || now < nextRead || decoding?.isActive == true) return
            nextRead = now + if (pairing) 220 else 150
            val plane = it.planes[0]
            val buffer = plane.buffer
            if (luminance.size != buffer.remaining()) luminance = ByteArray(buffer.remaining())
            buffer.get(luminance)
            plane.rowStride
        }
        val pageTracker = tracker
        val time = SystemClock.elapsedRealtime()
        decoding = analysis.launch {
            if (pageTracker != null) {
                val guide = pageTracker.read(luminance, width, height, stride, time)
                if (isActive) deliver { onGuide?.invoke(guide) }
                return@launch
            }
            val code = try {
                decoder.read(luminance, width, height, stride)
            } catch (_: RuntimeException) {
                null
            } ?: return@launch
            if (isActive) worker.post { attempt {
                deliver { onCode?.invoke(code) }
                finished = true
                release()
            } }
        }
    }

    private fun fail(reason: String) {
        if (!finished) deliver { onFailure(reason) }
        finished = true
        release()
    }

    fun close() {
        closed = true
        worker.post { release() }
    }

    private fun release() {
        analysis.cancel()
        worker.removeCallbacks(timeout)
        session?.close()
        session = null
        device?.close()
        device = null
        reader?.close()
        reader = null
        pageReader?.close()
        pageReader = null
        preview?.release()
        preview = null
        // An outstanding open still needs its callback to close the returned camera.
        if (closed && !opening) thread.quitSafely()
    }
}
