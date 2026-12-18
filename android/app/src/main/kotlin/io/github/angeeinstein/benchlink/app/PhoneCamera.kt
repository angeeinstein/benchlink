package io.github.angeeinstein.benchlink.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    private val mgr = ctx.getSystemService(CameraManager::class.java)

    /** Named by where they face: back, front, back2, ..., external; details for get_info and the app. */
    override fun cameras(): List<CameraInfo> = list(ctx)

    @SuppressLint("MissingPermission") // checked right before, with a message saying how to allow it
    override suspend fun take(camera: CameraInfo, maxW: Int, maxH: Int, quality: Int, warmupS: Double, rotation: Int): ByteArray = lock.withLock {
        if (ctx.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            throw IOException(
                "no permission to use the camera: open the benchlink app on the phone and allow it (Camera section), " +
                    "or over ADB: adb shell pm grant ${ctx.packageName} android.permission.CAMERA",
            )
        }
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
        try {
            val device = open(camera.id, handler)
            try {
                val session = session(device, listOf(jpegReader.surface, previewReader.surface), handler)
                try {
                    val warm = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(previewReader.surface)
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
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
                    }.build()
                    session.stopRepeating()
                    session.capture(still, object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                            picture.completeExceptionally(IOException("the camera could not take the picture (reason ${f.reason})"))
                        }
                    }, handler)
                    withTimeoutOrNull(15_000) { picture.await() } ?: throw IOException("the camera gave no picture within 15 s")
                } finally {
                    session.close()
                }
            } finally {
                device.close()
            }
        } catch (e: CameraAccessException) {
            throw IOException(accessText(e), e)
        } finally {
            jpegReader.close()
            previewReader.close()
            thread.quitSafely()
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun open(id: String, handler: Handler): CameraDevice = suspendCancellableCoroutine { cont ->
        mgr.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) {
                // closed again if the caller was cancelled before it got the camera
                if (cont.isActive) cont.resume(d) { d.close() } else d.close()
            }

            override fun onDisconnected(d: CameraDevice) {
                d.close()
                if (cont.isActive) cont.resumeWithException(IOException("the camera is in use by another app, or was disconnected"))
            }

            override fun onError(d: CameraDevice, error: Int) {
                d.close()
                if (cont.isActive) cont.resumeWithException(IOException(openErrorText(error)))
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

        fun list(ctx: Context): List<CameraInfo> {
            val mgr = ctx.getSystemService(CameraManager::class.java) ?: return emptyList()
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
            else -> "the camera is not available: ${e.message}"
        }
    }
}
