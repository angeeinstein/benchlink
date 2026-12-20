package io.github.angeeinstein.benchlink.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.media.ExifInterface
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import io.github.angeeinstein.benchlink.core.CameraInfo
import io.github.angeeinstein.benchlink.core.CameraSource
import io.github.angeeinstein.benchlink.core.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The phone's cameras for the camera driver (Android's camera API, from Android 7 on). Each picture
 * opens the camera, lets exposure settle with a few preview frames, takes one JPEG and closes the
 * camera again, so it is free for other apps in between and uses no power while idle.
 */
class PhoneCamera(private val ctx: Context, private val deviceId: String) : CameraSource {
    override val backend = "android"
    override val model = "${Build.MANUFACTURER} ${Build.MODEL} camera"
    override val chosenCamera: String? get() = Settings.camera(ctx, deviceId)
    override val chosenRotation: Int? get() = Settings.rotation(ctx, deviceId)
    private val mgr = ctx.service<CameraManager>(Context.CAMERA_SERVICE)!!

    /** Named by where they face: back, front, back2, ..., external; details for get_info and the app. */
    override fun cameras(): List<CameraInfo> = list(ctx)

    override suspend fun take(camera: CameraInfo, maxW: Int, maxH: Int, quality: Int, warmupS: Double, rotation: Int): ByteArray =
        take(camera, maxW, maxH, quality, warmupS, rotation, false)

    override fun isLightOn(camera: CameraInfo): Boolean = torch[camera.id] == true

    /** Android 6+: a camera with a flash LED can light the picture ([light]) and be switched on as a torch. */
    override fun hasLight(camera: CameraInfo): Boolean = Build.VERSION.SDK_INT >= 23 && try {
        mgr.getCameraCharacteristics(camera.id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
    } catch (e: Exception) {
        false
    }

    override suspend fun setLight(camera: CameraInfo, on: Boolean) {
        if (Build.VERSION.SDK_INT < 23) throw IOException("switching the light needs Android 6 or later")
        lock.withLock {
            try {
                mgr.setTorchMode(camera.id, on)
            } catch (e: CameraAccessException) {
                throw IOException(accessText(e), e)
            }
            torch[camera.id] = on
        }
    }

    override suspend fun take(camera: CameraInfo, maxW: Int, maxH: Int, quality: Int, warmupS: Double, rotation: Int, light: Boolean): ByteArray = lock.withLock {
        if (!ctx.hasPermission(Manifest.permission.CAMERA)) {
            throw IOException(
                "no permission to use the camera: open the benchlink app on the phone and allow it (Camera section), " +
                    "or over ADB: adb shell pm grant ${ctx.packageName} android.permission.CAMERA",
            )
        }
        // a camera that reports an error while the picture is set up, or whose camera service restarted
        // (Android restarts it when a camera driver crashes), gets a second try once the service is back
        // a light switched on with set_light stays on for the picture; Android switches the torch off while
        // the camera is open, so it is switched on again afterwards
        val lit = light || torch[camera.id] == true
        try {
            upright(try {
                takeOnce(camera, maxW, maxH, quality, warmupS, rotation, lit)
            } catch (e: CameraFailed) {
                Log.w("benchlink.$deviceId", "camera ${camera.name}: ${e.message}; trying once more")
                delay(1000)
                waitForCameraService(10_000)
                try {
                    takeOnce(camera, maxW, maxH, quality, warmupS, rotation, lit)
                } catch (e2: CameraFailed) {
                    throw IOException(e2.message, e2)
                }
            }, quality)
        } finally {
            if (torch[camera.id] == true && Build.VERSION.SDK_INT >= 23) {
                try {
                    mgr.setTorchMode(camera.id, true)
                } catch (e: Exception) {
                    Log.w("benchlink.$deviceId", "camera ${camera.name}: the light could not be switched on again: $e")
                }
            }
        }
    }

    /**
     * The picture with its pixels upright: many phones (a Galaxy S24) only write the turn into the
     * picture's EXIF orientation, which some viewers ignore, and the width and height then do not match
     * the picture as shown. Turned here and saved again (without EXIF); if that fails (too little memory
     * for a large picture), the picture as the camera gave it.
     */
    private fun upright(jpeg: ByteArray, quality: Int): ByteArray {
        val deg = try {
            // reading EXIF from memory needs Android 7; before that from a file
            val exif = if (Build.VERSION.SDK_INT >= 24) ExifInterface(java.io.ByteArrayInputStream(jpeg))
            else java.io.File(ctx.cacheDir, "capture-exif.jpg").let { f -> f.writeBytes(jpeg); ExifInterface(f.path).also { f.delete() } }
            when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        } catch (e: Exception) {
            0f
        }
        if (deg == 0f) return jpeg
        return try {
            val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return jpeg
            val turned = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(deg) }, true)
            if (turned !== bmp) bmp.recycle()
            val out = java.io.ByteArrayOutputStream(jpeg.size + jpeg.size / 4)
            turned.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(1, 100), out)
            turned.recycle()
            out.toByteArray()
        } catch (e: OutOfMemoryError) {
            Log.w("benchlink.$deviceId", "the picture could not be turned upright (too large for the memory): sent as the camera gave it")
            jpeg
        }
    }

    /** The flash LED steadily on for this request (exposure set automatically, without the flash's own flash). */
    private fun torchOn(b: CaptureRequest.Builder) {
        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
    }

    /** Waits (at most [ms]) until Android's camera service answers again after a restart. */
    private suspend fun waitForCameraService(ms: Long) {
        val until = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < until) {
            try {
                if (mgr.cameraIdList.isNotEmpty()) return
            } catch (e: Exception) {
                // still restarting
            }
            delay(500)
        }
    }

    /** The camera itself reported an error (onError / onDisconnected) while the picture was being taken. */
    private class CameraFailed(message: String, cause: Throwable? = null) : IOException(message, cause)

    /** What the camera reported after it was opened (its callbacks run on the camera thread). */
    private class DeviceState {
        @Volatile var error: String? = null
        /** Android closes a camera asynchronously: the next opening (a retry, another camera) waits for it. */
        val closed = CompletableDeferred<Unit>()
        /** Android answered the opening (opened, error or disconnected): it closes that camera later. */
        @Volatile var started = false
    }

    @SuppressLint("MissingPermission") // checked in take()
    private suspend fun takeOnce(camera: CameraInfo, maxW: Int, maxH: Int, quality: Int, warmupS: Double, rotation: Int, light: Boolean): ByteArray {
        val ch = mgr.getCameraCharacteristics(camera.id)
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: throw IOException("camera ${camera.id} has no picture sizes")
        val size = pickSize(map.getOutputSizes(ImageFormat.JPEG).toList(), maxW, maxH) ?: throw IOException("camera ${camera.id} cannot take JPEG pictures")
        val preview = pickSize(map.getOutputSizes(ImageFormat.YUV_420_888).toList(), 640, 480) ?: size
        val sensor = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val thread = HandlerThread("benchlink-camera").apply { start() }
        val handler = Handler(thread.looper)
        val jpegReader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2)
        // preview frames only let exposure and white balance settle; they are dropped at once
        val previewReader = ImageReader.newInstance(preview.width, preview.height, ImageFormat.YUV_420_888, 2)
        // the listeners run on the camera thread, outside any try: a throw there (a frame arriving while
        // the readers are being closed) would end the whole app
        previewReader.setOnImageAvailableListener({ r ->
            try {
                r.acquireLatestImage()?.close()
            } catch (e: Exception) {
                // closed meanwhile: the frame is not needed
            }
        }, handler)
        Log.i("benchlink.$deviceId", "taking a picture: camera ${camera.name} (${camera.id}), ${size.width}x${size.height}")
        val state = DeviceState()
        return try {
            val device = open(camera.id, handler, state)
            try {
                // a camera that fails while the session is set up may never answer: not forever
                val session = withTimeoutOrNull(10_000) { session(device, listOf(jpegReader.surface, previewReader.surface), handler) }
                    ?: throw CameraFailed(state.error ?: "the camera did not get ready within 10 s")
                try {
                    val warm = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(previewReader.surface)
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        if (light) torchOn(this)
                    }.build()
                    session.setRepeatingRequest(warm, null, handler)
                    delay((maxOf(0.3, warmupS) * 1000).toLong())
                    val picture = CompletableDeferred<ByteArray>()
                    jpegReader.setOnImageAvailableListener({ r ->
                        try {
                            val img = r.acquireNextImage() ?: return@setOnImageAvailableListener
                            try {
                                val buf = img.planes[0].buffer
                                picture.complete(ByteArray(buf.remaining()).also { buf.get(it) })
                            } finally {
                                img.close()
                            }
                        } catch (e: Exception) {
                            picture.completeExceptionally(IOException("the camera's picture could not be read: $e", e))
                        }
                    }, handler)
                    val still = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(jpegReader.surface)
                        set(CaptureRequest.JPEG_QUALITY, quality.coerceIn(1, 100).toByte())
                        set(CaptureRequest.JPEG_ORIENTATION, (sensor + rotation) % 360)
                        if (light) torchOn(this)
                    }.build()
                    session.stopRepeating()
                    session.capture(still, object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                            picture.completeExceptionally(IOException("the camera could not take the picture (reason ${f.reason})"))
                        }
                    }, handler)
                    withTimeoutOrNull(15_000) { picture.await() }
                        ?: throw state.error?.let { CameraFailed(it) } ?: IOException("the camera gave no picture within 15 s")
                } finally {
                    session.close()
                }
            } finally {
                device.close()
            }
        } catch (e: CameraAccessException) {
            state.error?.let { throw CameraFailed(it, e) }
            // the camera service is restarting: worth a second try once it is back
            if (e.reason == CameraAccessException.CAMERA_DISCONNECTED) throw CameraFailed(accessText(e), e)
            throw IOException(accessText(e), e)
        } catch (e: IllegalStateException) {
            // e.g. "CameraDevice was already closed": the camera failed after opening, say why
            throw CameraFailed(state.error ?: "the camera stopped while taking the picture (${e.message})", e)
        } finally {
            // the camera's own callbacks (on this thread) say when it is really closed
            if (state.started) withContext(NonCancellable) { withTimeoutOrNull(3000) { state.closed.await() } }
            jpegReader.close()
            previewReader.close()
            thread.quitSafely()
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun open(id: String, handler: Handler, state: DeviceState): CameraDevice = suspendCancellableCoroutine { cont ->
        mgr.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onClosed(d: CameraDevice) {
                state.closed.complete(Unit)
            }

            override fun onOpened(d: CameraDevice) {
                state.started = true
                // closed again if the caller was cancelled before it got the camera
                if (cont.isActive) cont.resume(d) { d.close() } else d.close()
            }

            override fun onDisconnected(d: CameraDevice) {
                state.started = true
                val why = "the camera is in use by another app, or was disconnected"
                state.error = why
                d.close()
                if (cont.isActive) cont.resumeWithException(CameraFailed(why)) // retried once (take)
            }

            override fun onError(d: CameraDevice, error: Int) {
                state.started = true
                val why = openErrorText(error)
                state.error = why
                Log.w("benchlink.$deviceId", "camera $id reported error $error: $why")
                d.close()
                if (cont.isActive) cont.resumeWithException(CameraFailed(why)) // retried once (take)
            }
        }, handler)
    }

    @Suppress("DEPRECATION") // the list-of-surfaces form is the one Android 7 has
    private suspend fun session(device: CameraDevice, surfaces: List<Surface>, handler: Handler): CameraCaptureSession =
        suspendCancellableCoroutine { cont ->
            device.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (cont.isActive) cont.resume(s) { s.close() } else s.close()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (cont.isActive) cont.resumeWithException(IOException("the camera refused this picture size"))
                }
            }, handler)
        }

    companion object {
        /** One picture at a time on the whole phone (the agent and the app's test picture). */
        private val lock = Mutex()

        /** Lights switched on with set_light, by Android camera id (kept on across pictures). */
        private val torch = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

        fun list(ctx: Context): List<CameraInfo> {
            val mgr = ctx.service<CameraManager>(Context.CAMERA_SERVICE) ?: return emptyList()
            val ids = try {
                mgr.cameraIdList.toList()
            } catch (e: Exception) {
                return emptyList()
            }
            val count = HashMap<String, Int>()
            return ids.mapNotNull { id ->
                val ch = try {
                    mgr.getCameraCharacteristics(id)
                } catch (e: Exception) {
                    return@mapNotNull null
                }
                val facing = when (ch.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_BACK -> "back"
                    CameraCharacteristics.LENS_FACING_FRONT -> "front"
                    else -> "external"
                }
                val n = (count[facing] ?: 0) + 1
                count[facing] = n
                val sizes = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
                val biggest = sizes.maxByOrNull { it.width.toLong() * it.height }
                val focal = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.toList().orEmpty()
                CameraInfo(id, if (n == 1) facing else "$facing$n", buildJsonObject {
                    put("android_id", id)
                    put("facing", facing)
                    biggest?.let { put("max_size", JsonArray(listOf(JsonPrimitive(it.width), JsonPrimitive(it.height)))) }
                    if (focal.isNotEmpty()) put("focal_length_mm", JsonArray(focal.map { JsonPrimitive(it) }))
                    put("light", ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true)
                })
            }
        }

        /** The largest size within maxW × maxH, else the smallest the camera has. */
        fun pickSize(sizes: List<Size>, maxW: Int, maxH: Int): Size? =
            sizes.filter { it.width <= maxW && it.height <= maxH }.maxByOrNull { it.width.toLong() * it.height }
                ?: sizes.minByOrNull { it.width.toLong() * it.height }

        private fun openErrorText(error: Int) = when (error) {
            CameraDevice.StateCallback.ERROR_CAMERA_IN_USE, CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "the camera is in use by another app"
            CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "the camera is disabled on this phone (a device policy, or Android 11+ while the app was not opened since the start: open the benchlink app once)"
            else -> "the camera failed to open (error $error)"
        }

        private fun accessText(e: CameraAccessException) = when (e.reason) {
            CameraAccessException.CAMERA_DISABLED -> "the camera is disabled on this phone (a device policy, or Android 11+ while the app was not opened since the start: open the benchlink app once)"
            CameraAccessException.CAMERA_IN_USE, CameraAccessException.MAX_CAMERAS_IN_USE -> "the camera is in use by another app"
            CameraAccessException.CAMERA_DISCONNECTED -> "the camera service is not available (it may be restarting): ${e.message}"
            else -> "the camera is not available: ${e.message}"
        }
    }
}
