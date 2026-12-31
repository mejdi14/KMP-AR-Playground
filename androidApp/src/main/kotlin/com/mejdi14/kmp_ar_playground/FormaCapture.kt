package com.mejdi14.kmp_ar_playground

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max

private const val CAMERA_ERROR = "Camera unavailable. Close other camera apps and try again."

/** A single-use owner. The worker serializes session configuration, tracking and shutdown. */
internal class FormaCapture(
    private val context: Context,
    initialMode: FormaTrackingMode,
    private val requestDraw: () -> Unit,
    private val onError: (String) -> Unit,
) {
    // Identity distinguishes even a quick switch back to the same mode, across all three threads.
    class Selection(val mode: FormaTrackingMode, val afterMillis: Long)

    @Volatile var selection = Selection(initialMode, -1L)
        private set
    private val main = Handler(Looper.getMainLooper())
    private val worker = HandlerThread("Forma capture").apply { start() }
    private val handler = Handler(worker.looper)
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var active = selection
    private var tracker = formaTracker(initialMode, handheld = false)
    private var luma = ByteArray(0)
    private var clockOffset = Long.MAX_VALUE
    private var lastTime = -1L
    private var calibration: FormaCamera? = null
    private var pending: Frame? = null
    @Volatile private var closed = false
    @Volatile var displayDegrees = 0
    @Volatile var lastFrameAt = SystemClock.elapsedRealtime()
        private set

    class Frame(
        val image: Image,
        val camera: FormaCamera,
        val displayDegrees: Int,
        val timestampMillis: Long,
        val pose: FormaPose?,
        val selection: Selection,
    )

    fun select(mode: FormaTrackingMode) {
        selection = Selection(mode, SystemClock.elapsedRealtime())
        requestDraw()
    }

    fun start() {
        handler.post {
            guarded {
                val manager = checkNotNull(context.getSystemService(CameraManager::class.java))
                val id = manager.cameraIdList.firstOrNull {
                    manager.getCameraCharacteristics(it)[CameraCharacteristics.LENS_FACING] ==
                        CameraCharacteristics.LENS_FACING_BACK
                } ?: return@guarded onError("This viewer needs a rear camera.")
                val info = manager.getCameraCharacteristics(id)
                val sizes = checkNotNull(info[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP])
                    .getOutputSizes(ImageFormat.YUV_420_888)
                val size = sizes.minBy { abs(it.width - 1280) + abs(it.height - 720) }
                // One pending GL upload leaves two slots for acquireLatestImage to discard old buffers.
                val source = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 3)
                reader = source
                source.setOnImageAvailableListener({
                    guarded {
                        val current = selection
                        it.acquireLatestImage()?.let { frame -> track(frame, info, size, current) }
                    }
                }, handler)
                if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                    return@guarded onError("Allow camera access to scan the product photo.")
                }
                // A previous surface may still be waiting for its asynchronous open or close callback.
                check(ownership.tryAcquire(3, TimeUnit.SECONDS))
                try {
                    if (closed) {
                        ownership.release()
                        return@guarded
                    }
                    manager.openCamera(id, deviceCallbacks(info, source), main)
                } catch (failure: Exception) {
                    ownership.release()
                    throw failure
                }
            }
        }
    }

    // Main stays alive after the worker exits. A late open must still close its camera.
    private fun deviceCallbacks(info: CameraCharacteristics, source: ImageReader) =
        object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (closed) return camera.close()
                val accepted = handler.post {
                    if (closed) return@post camera.close()
                    device = camera
                    guarded { configure(camera, info, source) }
                }
                if (!accepted) camera.close()
            }

            override fun onDisconnected(camera: CameraDevice) = unavailable(camera)
            override fun onError(camera: CameraDevice, error: Int) = unavailable(camera)

            private fun unavailable(camera: CameraDevice) {
                camera.close()
                if (!closed) onError(CAMERA_ERROR)
            }

            override fun onClosed(camera: CameraDevice) = ownership.release()
        }

    @Suppress("DEPRECATION") // Handler-based sessions also support API 24–27.
    private fun configure(camera: CameraDevice, info: CameraCharacteristics, source: ImageReader) {
        val surface = source.surface
        val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(surface)
            val focus = info[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES].orEmptyModes()
            if (CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE in focus) {
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
            set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            if (Build.VERSION.SDK_INT >= 31 &&
                CaptureRequest.SCALER_ROTATE_AND_CROP_NONE in
                info[CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES].orEmptyModes()
            ) {
                set(CaptureRequest.SCALER_ROTATE_AND_CROP, CaptureRequest.SCALER_ROTATE_AND_CROP_NONE)
            }
        }.build()
        camera.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(configured: CameraCaptureSession) {
                if (closed) return configured.close()
                session = configured
                guarded { configured.setRepeatingRequest(request, null, handler) }
            }

            override fun onConfigureFailed(configured: CameraCaptureSession) {
                configured.close()
                if (!closed) onError(CAMERA_ERROR)
            }
        }, handler)
    }

    private fun track(image: Image, info: CameraCharacteristics, size: Size, current: Selection) {
        var retained = false
        try {
            val now = SystemClock.elapsedRealtime()
            lastFrameAt = now
            val sensorTime = image.timestamp / 1_000_000L
            // UNKNOWN clocks need a mapping to elapsedRealtime. Use the least observed delivery delay.
            clockOffset = if (info[CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE] ==
                CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
            ) 0L else minOf(clockOffset, now - sensorTime)
            val time = sensorTime + clockOffset
            if (time <= lastTime || time <= current.afterMillis || current !== selection) return
            lastTime = time

            if (active !== current) {
                tracker = formaTracker(current.mode, handheld = false)
                active = current
            }
            val display = displayDegrees
            val rotation = (checkNotNull(info[CameraCharacteristics.SENSOR_ORIENTATION]) - display + 360) % 360
            val camera = calibration?.takeIf { it.rotationDegrees == rotation } ?: run {
                tracker.reset()
                info.calibrate(size, rotation).also { calibration = it }
            }
            val plane = image.planes[0]
            val bytes = plane.buffer.duplicate()
            if (luma.size < bytes.remaining()) luma = ByteArray(bytes.remaining())
            bytes.get(luma, 0, bytes.remaining())
            val pose = tracker.track(luma, plane.rowStride, plane.pixelStride, 0, camera, time)
            synchronized(this) {
                if (closed || current !== selection) return
                pending?.image?.close()
                pending = Frame(image, camera, display, time, pose, current)
                retained = true
            }
            requestDraw()
        } finally {
            if (!retained) image.close()
        }
    }

    /** The reader cannot close while GLES is reading the planes. No Image escapes this callback. */
    @Synchronized
    fun consume(expected: Selection, upload: (Frame) -> Unit) {
        if (selection !== expected) return
        val frame = pending ?: return
        pending = null
        frame.image.use {
            if (!closed && frame.selection === expected && frame.displayDegrees == displayDegrees) upload(frame)
        }
    }

    fun close() {
        closed = true
        handler.postAtFrontOfQueue {
            release(session)
            release(device)
            synchronized(this) {
                release(pending?.image)
                pending = null
                release(reader)
            }
            tracker.reset()
            worker.quitSafely()
        }
    }

    private fun release(resource: AutoCloseable?) {
        try {
            resource?.close()
        } catch (failure: Exception) {
            Log.w("Forma", "Camera resource failed to close", failure)
        }
    }

    private inline fun guarded(block: () -> Unit) {
        if (closed) return
        try {
            block()
        } catch (failure: Exception) {
            Log.w("Forma", "Capture stopped", failure)
            if (!closed) onError(CAMERA_ERROR)
        }
    }

    private companion object {
        val ownership = Semaphore(1)
    }
}

private fun IntArray?.orEmptyModes() = this ?: intArrayOf()

/** Map the sensor's active rectangle through Camera2's centered stream crop to raw luma pixels. */
private fun CameraCharacteristics.calibrate(size: Size, rotation: Int): FormaCamera {
    val w = size.width
    val h = size.height
    val active = get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        ?: return FormaCamera.approximate(w, h, rotation)
    val scale = max(w.toDouble() / active.width(), h.toDouble() / active.height())
    val k = get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)
    if (k != null && k.size >= 4 && k[0] > 0 && k[1] > 0) {
        val pre = get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE) ?: active
        val cx = w * 0.5 + (k[2] + pre.left - active.exactCenterX()) * scale
        val cy = h * 0.5 + (k[3] + pre.top - active.exactCenterY()) * scale
        if (cx in 0.0..w.toDouble() && cy in 0.0..h.toDouble()) {
            return FormaCamera(w, h, k[0] * scale, k[1] * scale, cx, cy, rotation)
        }
    }
    val mm = get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
    val pixels = get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
    val focal = get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
    if (mm != null && pixels != null && focal != null && focal > 0 && mm.width > 0 && mm.height > 0) {
        val fx = focal * scale * pixels.width / mm.width
        val fy = focal * scale * pixels.height / mm.height
        return FormaCamera(w, h, fx, fy, w * 0.5, h * 0.5, rotation)
    }
    return FormaCamera.approximate(w, h, rotation)
}
