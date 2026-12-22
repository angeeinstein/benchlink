package io.github.angeeinstein.benchlink.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import io.github.angeeinstein.benchlink.core.ConfigException
import io.github.angeeinstein.benchlink.core.Log
import io.github.angeeinstein.benchlink.core.PairLink
import io.github.angeeinstein.benchlink.core.QrCode

/**
 * Scans the dashboard's pairing QR code: the camera's picture on the whole screen, each frame read on
 * the phone itself (QrCode). Only a benchlink pairing link ends it, given back as the result's data;
 * MainActivity then asks before it pairs. The camera is open only while this screen is shown.
 */
class ScanActivity : Activity() {
    private lateinit var ui: Ui
    private lateinit var preview: TextureView
    private lateinit var hint: TextView
    private lateinit var action: Button
    private var scanner: Scanner? = null
    private var shown = false
    /** Android's question was asked on this visit: not again by itself after a "no". */
    private var asked = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        asked = savedInstanceState?.getBoolean("asked") ?: false
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        ui = Ui(this)
        preview = TextureView(this)
        preview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) = startIfReady()
            override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) { scanner?.layOut() }
            override fun onSurfaceTextureDestroyed(t: SurfaceTexture): Boolean { stop(); return true }
            override fun onSurfaceTextureUpdated(t: SurfaceTexture) {}
        }
        val root = FrameLayout(this).apply { setBackgroundColor(BLACK) }
        root.addView(preview, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val side = minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels) * 6 / 10
        val frame = View(this).apply { background = ui.rounded(0, 18, stroke = WHITE) }
        root.addView(frame, FrameLayout.LayoutParams(side, side, Gravity.CENTER))
        hint = ui.text("", 15f, color = WHITE).apply {
            gravity = Gravity.CENTER
            background = ui.rounded(SHADE, 12)
            setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        root.addView(hint, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP).apply { setMargins(ui.dp(16), ui.dp(16), ui.dp(16), 0) })
        val bottom = ui.column()
        action = ui.button("Allow camera", primary = true) { retry() }
        action.visibility = View.GONE
        ui.add(bottom, action)
        ui.add(bottom, ui.button("Cancel") { finish() })
        root.addView(bottom, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM).apply { setMargins(ui.dp(16), 0, ui.dp(16), ui.dp(16)) })
        setContentView(root)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("asked", asked)
    }

    override fun onResume() {
        super.onResume()
        shown = true
        if (hasPermission(Manifest.permission.CAMERA)) startIfReady()
        else if (!asked && Build.VERSION.SDK_INT >= 23) {
            asked = true
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        } else {
            problem("The camera is not allowed for benchlink. Allow it, or scan the code with the phone's camera app instead.", "Allow camera")
        }
    }

    override fun onPause() {
        shown = false
        stop()
        super.onPause()
    }

    /** The button under a problem: Android's question again, its settings page once it no longer asks, or the camera once more. */
    private fun retry() {
        if (hasPermission(Manifest.permission.CAMERA)) { startIfReady(); return }
        if (Build.VERSION.SDK_INT >= 23 && shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
            return
        }
        try {
            startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        } catch (e: android.content.ActivityNotFoundException) {
            toast(this, "Open Android's settings → Apps → benchlink → Permissions.")
        }
    }

    private fun startIfReady() {
        if (!shown || scanner != null || !preview.isAvailable || !hasPermission(Manifest.permission.CAMERA)) return
        hint.text = HINT
        action.visibility = View.GONE
        val s = Scanner()
        scanner = s
        s.start()
    }

    private fun stop() {
        scanner?.stop()
        scanner = null
    }

    private fun problem(text: String, button: String) {
        hint.text = text
        action.text = button
        action.visibility = View.VISIBLE
    }

    /** A code was read (on the screen's thread): a pairing link ends the scan, anything else is named and it goes on. */
    private fun found(text: String) {
        val target = try {
            PairLink.parse(text)
        } catch (e: ConfigException) {
            hint.text = "Not usable: ${e.message}"
            return
        }
        if (target == null) {
            hint.text = "This is not a benchlink pairing code. In the dashboard: Devices, + Add device, Phone, tablet, scope or PC."
            return
        }
        stop()
        setResult(RESULT_OK, Intent().setData(Uri.parse(text.trim())))
        finish()
    }

    /** One opening of the camera. Everything of the camera runs on its own thread, also closing it. */
    private inner class Scanner {
        private val mgr = service<CameraManager>(Context.CAMERA_SERVICE)!!
        private val thread = HandlerThread("benchlink-scan").apply { start() }
        private val handler = Handler(thread.looper)
        @Volatile private var stopped = false
        // used on the camera's thread only
        private var opening = false
        private var device: CameraDevice? = null
        private var reader: ImageReader? = null
        private var surface: Surface? = null
        private var last: String? = null
        private var frames = 0
        // used on the screen's thread only
        private var size = Size(1280, 720)
        private var sensor = 90

        @SuppressLint("MissingPermission") // checked in startIfReady()
        fun start() {
            try {
                val id = pickCamera() ?: return fail("This device has no camera to scan with. Paste the pairing link instead.")
                val ch = mgr.getCameraCharacteristics(id)
                sensor = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                size = pickSize(ch) ?: return fail("This camera cannot be used to scan. Use the phone's camera app instead.")
                val texture = preview.surfaceTexture ?: return fail("The camera's picture cannot be shown.")
                layOut()
                val out = Surface(texture)
                val af = ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
                handler.post { open(id, out, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE in af) }
            } catch (e: Exception) {
                fail("The camera could not be opened: ${e.message ?: e.javaClass.simpleName}")
            }
        }

        /** Back camera first, else any. */
        private fun pickCamera(): String? {
            val ids = mgr.cameraIdList
            return ids.firstOrNull { mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
                ?: ids.firstOrNull()
        }

        /** The largest size up to 1280x960 that both the screen and the reader can have: enough to read a code, quick to look through. */
        private fun pickSize(ch: CameraCharacteristics): Size? {
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
            val shown = map.getOutputSizes(SurfaceTexture::class.java)?.toSet().orEmpty()
            val both = map.getOutputSizes(ImageFormat.YUV_420_888)?.filter { it in shown }.orEmpty()
            return both.filter { it.width <= 1280 && it.height <= 960 }.maxByOrNull { it.width.toLong() * it.height }
                ?: both.minByOrNull { it.width.toLong() * it.height }
        }

        @SuppressLint("MissingPermission")
        private fun open(id: String, out: Surface, autofocus: Boolean) {
            surface = out
            if (stopped) return close()
            val r = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
            reader = r
            r.setOnImageAvailableListener({ frame(it) }, handler)
            opening = true
            try {
                mgr.openCamera(id, object : CameraDevice.StateCallback() {
                    override fun onOpened(d: CameraDevice) {
                        opening = false
                        device = d
                        if (stopped) close() else session(d, out, r.surface, autofocus)
                    }
                    override fun onDisconnected(d: CameraDevice) = lost(d, "The camera was taken by something else.")
                    override fun onError(d: CameraDevice, error: Int) = lost(d, "The camera reported an error ($error).")
                }, handler)
            } catch (e: Exception) { // CameraAccessException (in use, switched off), SecurityException
                opening = false
                fail("The camera could not be opened: ${e.message ?: e.javaClass.simpleName}")
            }
        }

        private fun lost(d: CameraDevice, why: String) {
            opening = false
            device = d
            if (stopped) close() else fail(why)
        }

        private fun session(d: CameraDevice, out: Surface, read: Surface, autofocus: Boolean) {
            try {
                @Suppress("DEPRECATION") // the newer call needs Android 9
                d.createCaptureSession(listOf(out, read), object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (stopped) return
                        try {
                            s.setRepeatingRequest(d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(out)
                                addTarget(read)
                                if (autofocus) set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                            }.build(), null, handler)
                        } catch (e: Exception) {
                            if (!stopped) fail("The camera stopped: ${e.message ?: e.javaClass.simpleName}")
                        }
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) { if (!stopped) fail("The camera could not be set up for scanning.") }
                }, handler)
            } catch (e: Exception) {
                if (!stopped) fail("The camera stopped: ${e.message ?: e.javaClass.simpleName}")
            }
        }

        /** A frame, on the camera's thread: a throw here would end the app. */
        private fun frame(r: ImageReader) {
            try {
                val img = r.acquireLatestImage() ?: return
                val text = img.use {
                    if (stopped) return
                    val p = it.planes[0]
                    val luma = ByteArray(p.rowStride * it.height) // the last row may come without its padding
                    p.buffer.get(luma, 0, minOf(luma.size, p.buffer.remaining()))
                    QrCode.read(luma, p.rowStride, it.width, it.height)
                }
                if (frames++ == 0) Log.i("benchlink.scan", "scanning for a pairing code (${size.width}x${size.height})")
                if (text == null || text == last) return
                last = text // the same code is not looked at again and again
                runOnUiThread { if (!stopped) found(text) }
            } catch (e: Exception) {
                if (!stopped) Log.w("benchlink.scan", "a camera picture could not be read: $e")
            }
        }

        private fun fail(text: String) {
            Log.w("benchlink.scan", text)
            runOnUiThread {
                if (scanner !== this) return@runOnUiThread
                this@ScanActivity.stop()
                problem(text, "Try again")
            }
        }

        fun stop() {
            if (stopped) return
            stopped = true
            handler.post { if (!opening) close() } // still opening: closed when Android answers
        }

        private fun close() {
            try { device?.close() } catch (e: Exception) {}
            device = null
            reader?.close()
            reader = null
            surface?.release()
            surface = null
            thread.quitSafely()
        }

        /** The camera's picture fills the screen, undistorted and upright however the screen is turned. */
        fun layOut() {
            val vw = preview.width.toFloat()
            val vh = preview.height.toFloat()
            if (vw <= 0 || vh <= 0) return
            preview.surfaceTexture?.setDefaultBufferSize(size.width, size.height)
            @Suppress("DEPRECATION")
            val turned = 90 * windowManager.defaultDisplay.rotation
            // the picture as it is with the device held its natural way, then as the screen is turned
            val (pw, ph) = if (sensor % 180 != 0) size.height to size.width else size.width to size.height
            val (rw, rh) = if (turned % 180 != 0) ph to pw else pw to ph
            val scale = maxOf(vw / rw, vh / rh)
            preview.setTransform(Matrix().apply {
                setScale(pw / vw, ph / vh, vw / 2, vh / 2) // the view stretches the picture to its size: undone
                postRotate(-turned.toFloat(), vw / 2, vh / 2)
                postScale(scale, scale, vw / 2, vh / 2)
            })
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startIfReady() // else: onResume says so
    }

    private companion object {
        const val HINT = "Point the camera at the QR code in the dashboard: Devices, + Add device."
        const val BLACK = 0xff000000.toInt()
        const val WHITE = 0xffffffff.toInt()
        const val SHADE = 0xb3000000.toInt()
    }
}
