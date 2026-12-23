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
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ExifInterface
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import android.annotation.TargetApi
import io.github.angeeinstein.benchlink.core.ByHand
import io.github.angeeinstein.benchlink.core.CamFrame
import io.github.angeeinstein.benchlink.core.CameraInfo
import io.github.angeeinstein.benchlink.core.CameraManual
import io.github.angeeinstein.benchlink.core.CameraPlan
import io.github.angeeinstein.benchlink.core.CameraTuning
import io.github.angeeinstein.benchlink.core.TuningFor
import io.github.angeeinstein.benchlink.core.CameraSource
import io.github.angeeinstein.benchlink.core.Crop
import io.github.angeeinstein.benchlink.core.DimLight
import io.github.angeeinstein.benchlink.core.DirectLens
import io.github.angeeinstein.benchlink.core.Flicker
import io.github.angeeinstein.benchlink.core.LabResult
import io.github.angeeinstein.benchlink.core.Lens
import io.github.angeeinstein.benchlink.core.Telephoto
import io.github.angeeinstein.benchlink.core.RowFrame
import io.github.angeeinstein.benchlink.core.RowFrames
import io.github.angeeinstein.benchlink.core.SheetLayout
import io.github.angeeinstein.benchlink.core.VideoMode
import io.github.angeeinstein.benchlink.core.VideoTaken
import io.github.angeeinstein.benchlink.core.LensSearch
import io.github.angeeinstein.benchlink.core.LongAsk
import io.github.angeeinstein.benchlink.core.LongLight
import io.github.angeeinstein.benchlink.core.LongPicture
import io.github.angeeinstein.benchlink.core.LongPlan
import io.github.angeeinstein.benchlink.core.Plane
import io.github.angeeinstein.benchlink.core.ToneCurve
import io.github.angeeinstein.benchlink.core.SearchFrom
import io.github.angeeinstein.benchlink.core.Settling
import io.github.angeeinstein.benchlink.core.Sharpness
import io.github.angeeinstein.benchlink.core.Shot
import io.github.angeeinstein.benchlink.core.Watched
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The phone's cameras for the camera driver (Android's camera API, from Android 7 on). Each picture
 * opens the camera, lets exposure settle with a few preview frames, takes one JPEG and closes the
 * camera again, so it is free for other apps in between and uses no power while idle.
 */
class PhoneCamera(internal val ctx: Context, internal val deviceId: String) : CameraSource {
    override val backend = "android"
    override val model = "${Build.MANUFACTURER} ${Build.MODEL}"
    override val chosenCamera: String? get() = Settings.camera(ctx, deviceId)
    override val chosenRotation: Int? get() = Settings.rotation(ctx, deviceId)
    internal val mgr = ctx.service<CameraManager>(Context.CAMERA_SERVICE)!!

    /** Named by where they face: back, front, back2, ..., external; details for get_info and the app. */
    override fun cameras(): List<CameraInfo> = list(ctx)

    override fun hardware(): JsonObject = buildJsonObject {
        val all = cameras()
        for (c in all) {
            // a telephoto lens is listed with its camera
            if (c.zoom != null) continue
            val ch = try { mgr.getCameraCharacteristics(c.id) } catch (e: Exception) { continue }
            put(c.name, facts(ch, all.filter { it.id == c.id && it.zoom != null }))
        }
    }

    /** [teles]: the telephoto lenses of this camera that are offered as cameras. */
    private fun facts(ch: CameraCharacteristics, teles: List<CameraInfo>): JsonObject = buildJsonObject {
        val caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet().orEmpty()
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        fun size(s: Size) = JsonPrimitive("${s.width}x${s.height}")
        put("level", when (ch.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
            0 -> "limited"; 1 -> "full"; 2 -> "legacy"; 3 -> "level 3"; 4 -> "external"; else -> "unknown"
        })
        put("manual_exposure", CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps)
        ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let { r ->
            putJsonArray("exposure_ms") { add(JsonPrimitive(r.lower / 1e6)); add(JsonPrimitive(r.upper / 1e6)) }
        }
        ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let { r ->
            putJsonArray("iso") { add(JsonPrimitive(r.lower)); add(JsonPrimitive(r.upper)) }
        }
        ch.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY)?.let { put("iso_max_analog", it) }
        put("manual_white_balance", CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING in caps)
        // dioptres (1/m); 0: a fixed focus
        ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)?.let { d ->
            put("manual_focus", d > 0)
            if (d > 0) put("nearest_focus_cm", Math.round(1000 / d) / 10.0)
        }
        put("raw", CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW in caps)
        map?.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width.toLong() * it.height }?.let { put("raw_size", size(it)) }
        ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.let { f -> putJsonArray("focal_length_mm") { f.forEach { add(JsonPrimitive(it)) } } }
        ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.let { s ->
            putJsonArray("sensor_mm") { add(JsonPrimitive(s.width)); add(JsonPrimitive(s.height)) }
        }
        ch.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)?.let { put("sensor_pixels", size(it)) }
        // whether a picture tells how long its rows are read out one after the other (LED flicker, fast movement)
        put("rolling_shutter_time", CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW in ch.availableCaptureResultKeys)
        // the frames' clock is the sensors' (otherwise only differences between frames count)
        put("clock_as_sensors", ch.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME)
        ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.let { rs -> putJsonArray("fps") { rs.forEach { add(JsonPrimitive("${it.lower}-${it.upper}")) } } }
        // empty: the phone keeps its high-speed video for its own camera app
        putJsonArray("high_speed_video") {
            if (map != null && REQUEST_HIGH_SPEED in caps) {
                for (s in map.highSpeedVideoSizes) {
                    val fps = try { map.getHighSpeedVideoFpsRangesFor(s).maxOfOrNull { it.upper } } catch (e: IllegalArgumentException) { null } ?: continue
                    add(buildJsonObject { put("size", size(s)); put("max_fps", fps) })
                }
            }
        }
        if (Build.VERSION.SDK_INT >= 30) ch.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { r ->
            putJsonArray("zoom") { add(JsonPrimitive(r.lower)); add(JsonPrimitive(r.upper)) }
        }
        if (Build.VERSION.SDK_INT >= 28) ch.physicalCameraIds.takeIf { it.isNotEmpty() }?.let { ids ->
            // the lenses behind one camera, which the phone switches between
            putJsonArray("lenses") {
                for (id in ids) {
                    val p = try { mgr.getCameraCharacteristics(id) } catch (e: Exception) { continue }
                    add(buildJsonObject {
                        put("android_id", id)
                        p.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()?.let { put("focal_length_mm", it) }
                        p.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)?.let { put("sensor_pixels", size(it)) }
                        p.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)?.takeIf { it > 0 }?.let { put("nearest_focus_cm", Math.round(1000 / it) / 10.0) }
                        teles.firstOrNull { it.lensId == id }?.let { put("camera", it.name) }
                    })
                }
            }
        }
    }

    override suspend fun take(camera: CameraInfo, maxW: Int, maxH: Int, quality: Int, warmupS: Double, rotation: Int): ByteArray =
        take(camera, maxW, maxH, quality, warmupS, rotation, false)

    /** For watching a display: part of the picture, fixed focus and exposure, several pictures, noticing a change. */
    override val features = setOf("crop", "focus", "exposure", "series", "watch", "frames", "sheet", "watch_series", "rows", "video", "lab", "long")

    override suspend fun take(camera: CameraInfo, maxW: Int, maxH: Int, quality: Int, warmupS: Double, rotation: Int, light: Boolean): ByteArray =
        take(camera, maxW, maxH, quality, warmupS, rotation, light, Shot())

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

    @Volatile private var lastExposed: JsonObject? = null
    override val exposed: JsonObject? get() = lastExposed

    override suspend fun take(camera: CameraInfo, maxW: Int, maxH: Int, quality: Int, warmupS: Double, rotation: Int, light: Boolean, shot: Shot): ByteArray = io.github.angeeinstein.benchlink.core.ActivityLog.shared.track("camera") { lock.withLock {
        if (!ctx.hasPermission(Manifest.permission.CAMERA)) {
            throw IOException(
                "no permission to use the camera: open the benchlink app on the phone and allow it (Camera section), " +
                    "or over ADB: adb shell pm grant ${ctx.packageName} android.permission.CAMERA",
            )
        }
        lastExposed = null
        // a camera that reports an error while the picture is set up, or whose camera service restarted
        // (Android restarts it when a camera driver crashes), gets a second try once the service is back
        // a light switched on with set_light stays on for the picture; Android switches the torch off while
        // the camera is open, so it is switched on again afterwards
        val lit = light || torch[camera.id] == true
        // a crop: the whole frame taken larger, so the part asked for still has about the size asked for
        val crop = shot.crop
        val (fw, fh) = if (crop == null) maxW to maxH else {
            val sc = crop.toSensor(sensorOrientation(camera) + rotation)
            minOf(4096, (maxW / maxOf(sc.w, 0.05)).toInt()) to minOf(4096, (maxH / maxOf(sc.h, 0.05)).toInt())
        }
        try {
            val (jpeg, turn) = try {
                takeOnce(camera, fw, fh, quality, warmupS, rotation, lit, shot)
            } catch (e: CameraFailed) {
                Log.w("benchlink.$deviceId", "camera ${camera.name}: ${e.message}; trying once more")
                delay(1000)
                waitForCameraService(10_000)
                try {
                    takeOnce(camera, fw, fh, quality, warmupS, rotation, lit, shot)
                } catch (e2: CameraFailed) {
                    throw IOException(e2.message, e2)
                }
            }
            process(jpeg, quality, crop, maxOf(maxW, maxH), turn)
        } finally {
            if (torch[camera.id] == true && Build.VERSION.SDK_INT >= 23) {
                try {
                    mgr.setTorchMode(camera.id, true)
                } catch (e: Exception) {
                    Log.w("benchlink.$deviceId", "camera ${camera.name}: the light could not be switched on again: $e")
                }
            }
        }
    } }

    /**
     * The picture with its pixels upright: many phones (a Galaxy S24) only write the turn into the
     * picture's EXIF orientation, which some viewers ignore, and the width and height then do not match
     * the picture as shown. Turned here and saved again (without EXIF); if that fails (too little memory
     * for a large picture), the picture as the camera gave it.
     */
    internal fun process(jpeg: ByteArray, quality: Int, crop: Crop?, maxSide: Int, turn: Float? = null): ByteArray {
        val deg = turn ?: try {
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
        if (deg == 0f && crop == null) return jpeg
        return try {
            val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return jpeg
            var pic = if (deg == 0f) bmp else Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(deg) }, true)
            if (pic !== bmp) bmp.recycle()
            if (crop == null && maxOf(pic.width, pic.height) > maxSide) {
                // the whole frame, no larger than asked for (the frame of a change)
                val scale = maxSide.toDouble() / maxOf(pic.width, pic.height)
                val small = Bitmap.createScaledBitmap(pic, maxOf(1, (pic.width * scale).toInt()), maxOf(1, (pic.height * scale).toInt()), true)
                if (small !== pic) pic.recycle()
                pic = small
            }
            if (crop != null) {
                // the part asked for, as shown (upright), then no larger than asked for
                val x = (crop.x * pic.width).toInt().coerceIn(0, pic.width - 1)
                val y = (crop.y * pic.height).toInt().coerceIn(0, pic.height - 1)
                val w = (crop.w * pic.width).toInt().coerceIn(1, pic.width - x)
                val h = (crop.h * pic.height).toInt().coerceIn(1, pic.height - y)
                val scale = minOf(1.0, maxSide.toDouble() / maxOf(w, h))
                val m = Matrix().apply { if (scale < 1.0) postScale(scale.toFloat(), scale.toFloat()) }
                val part = Bitmap.createBitmap(pic, x, y, w, h, m, true)
                if (part !== pic) pic.recycle()
                pic = part
            }
            val out = java.io.ByteArrayOutputStream(jpeg.size / 2 + 1024)
            pic.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(1, 100), out)
            pic.recycle()
            out.toByteArray()
        } catch (e: OutOfMemoryError) {
            // a frame of the running camera says nowhere that it lies on its side, and the part asked for would be missing
            if (turn != null && (turn != 0f || crop != null)) throw IOException("the picture is too large for the phone's memory: ask for a smaller one (width, height)")
            Log.w("benchlink.$deviceId", "the picture could not be turned upright or cropped (too large for the memory): sent as the camera gave it")
            jpeg
        }
    }

    override fun sheet(layout: SheetLayout, pictures: List<Pair<String, () -> ByteArray>>): ByteArray {
        val sheet = Bitmap.createBitmap(layout.width, layout.height, Bitmap.Config.RGB_565)
        val canvas = android.graphics.Canvas(sheet)
        canvas.drawColor(android.graphics.Color.WHITE)
        val smooth = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
        val text = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.BLACK; textSize = 18f }
        val w = layout.cellW - SheetLayout.GAP
        for ((i, p) in pictures.withIndex()) {
            val x = i % layout.columns * layout.cellW
            val y = i / layout.columns * layout.cellH
            val b = p.second()
            // decoded no larger than needed: a sheet is made of up to 60 pictures
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(b, 0, b.size, o)
            o.inJustDecodeBounds = false
            o.inSampleSize = 1
            while (o.outWidth / (o.inSampleSize * 2) >= w) o.inSampleSize *= 2
            BitmapFactory.decodeByteArray(b, 0, b.size, o)?.let { bmp ->
                // whole, whatever its shape (the phone's rotation changed meanwhile)
                val scale = minOf(w.toFloat() / bmp.width, layout.pictureH.toFloat() / bmp.height)
                canvas.drawBitmap(bmp, null, android.graphics.RectF(x.toFloat(), y.toFloat(), x + bmp.width * scale, y + bmp.height * scale), smooth)
                bmp.recycle()
            }
            text.textSize = 18f
            while (text.measureText(p.first) > w && text.textSize > 8f) text.textSize -= 1f
            canvas.drawText(p.first, x + 2f, y + layout.pictureH + 18f, text)
        }
        val out = java.io.ByteArrayOutputStream()
        sheet.compress(Bitmap.CompressFormat.JPEG, 85, out)
        sheet.recycle()
        return out.toByteArray()
    }

    private fun sensorOrientation(camera: CameraInfo) = try {
        mgr.getCameraCharacteristics(camera.id).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
    } catch (e: Exception) { 0 }

    /**
     * How a camera's pictures are taken: as the phone gives them ([lens] null; a telephoto lens by zoom, where the
     * phone decides whether to use it), or from the lens with Android's id [lens] itself.
     */
    private class Way(val ch: CameraCharacteristics, val lens: String? = null, val lensCh: CameraCharacteristics = ch, val search: Boolean = true, @Volatile var note: String? = null) {
        /** How the lens focuses: [note] says so where it took more than the camera's own way. */
        @Volatile var focus = Focus.CONTINUOUS
        /** Where the lens stands (dioptres) before a search. */
        @Volatile var from = 0f
        /** A search is asked for at once, without waiting for what the lens finds by itself. */
        @Volatile var atOnce = false
        /** After that search the lens focuses by itself again. */
        @Volatile var follows = false
        /** Its frames are looked at while it gets ready (a video's are not). */
        @Volatile var looks = true
        /** The camera's report on the frames before a video. */
        @Volatile var seen: CaptureResult? = null
        /** To be tried at a distance nearer than the lens says it can focus. */
        @Volatile var near = false
        /** How sharp the lens's newest frames were, and when that was looked at (nanoTime). */
        @Volatile var sharp: Sharpness? = null
        @Volatile var sharpAt = 0L
        /** How bright the brightest parts of its newest frames were ([DimLight]). */
        @Volatile var bright: Double? = null
        /** The part of its frames that is asked for, as the sensor sees it. */
        @Volatile var area: Crop? = null
        /** Whether what the pictures are for was stopped: then nothing of its start is waited for. */
        @Volatile var stop: () -> Boolean = { false }
        /** Set once the camera is open: what fails from now on can be the lens's fault. */
        @Volatile var state: DeviceState? = null
        /** Its frames are in use: too late to begin anew another way. */
        @Volatile var ready = false
        val map get() = lensCh.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
    }

    /** It was stopped while the camera still got ready. */
    private class Stopped : IOException("stopped while it started")

    /** Waits [ms] for this way's camera to get ready; fails at once when it is stopped. */
    private suspend fun Way.pause(ms: Long) {
        val until = System.nanoTime() + ms * 1_000_000
        while (true) {
            if (stop()) throw Stopped()
            val left = (until - System.nanoTime()) / 1_000_000
            if (left <= 0) return
            delay(minOf(50, left))
        }
    }

    /** By itself all the time; or standing at [Way.from]; or one search asked for ([START] on a single request), then held. */
    private enum class Focus { CONTINUOUS, STAND, START, HOLD }

    /** The lens itself delivers, but not sharp: too near for it, or too dark, or nothing to focus on. */
    private class NoFocus(how: String) : IOException("the lens found no focus ($how)") {
        /** The picture it gave all the same. */
        var spare: Spare? = null
    }
    private class Spare(val jpeg: ByteArray, val turn: Float, val exposed: JsonObject?)

    internal fun sharpnessOf(img: android.media.Image): Sharpness = Sharpness.of(small(img))

    private fun small(img: android.media.Image, area: Crop? = null): Sharpness.Small {
        val y = img.planes[0]
        val buf = y.buffer
        val x0 = ((area?.x ?: 0.0) * img.width).toInt().coerceIn(0, img.width - 1)
        val y0 = ((area?.y ?: 0.0) * img.height).toInt().coerceIn(0, img.height - 1)
        val w = ((area?.w ?: 1.0) * img.width).toInt().coerceIn(1, img.width - x0)
        val h = ((area?.h ?: 1.0) * img.height).toInt().coerceIn(1, img.height - y0)
        return Sharpness.shrink(w, h) { c, r -> buf.get((y0 + r) * y.rowStride + (x0 + c) * y.pixelStride).toInt() and 0xff }
    }

    private fun sharpnessOf(jpeg: ByteArray): Sharpness? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, o)
        o.inJustDecodeBounds = false
        o.inSampleSize = 1
        while (minOf(o.outWidth, o.outHeight) / (o.inSampleSize * 2) >= Sharpness.SIDE) o.inSampleSize *= 2
        val b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, o) ?: return null
        val px = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }
        val w = b.width
        val h = b.height
        b.recycle()
        return Sharpness.of(Sharpness.shrink(w, h) { x, y -> px[y * w + x].let { c -> ((c shr 16 and 0xff) * 299 + (c shr 8 and 0xff) * 587 + (c and 0xff) * 114) / 1000 } })
    }

    /** Looks at a frame while the camera gets ready, some five times a second (on the camera's thread): how bright, and of the lens itself how sharp it is. */
    private fun Way.look(img: android.media.Image) {
        if (ready || System.nanoTime() - sharpAt < 150_000_000L) return
        try {
            val s = small(img)
            bright = DimLight.brightest(area?.let { small(img, it) } ?: s)
            if (lens != null && tuning.blurBelow > 0) sharp = Sharpness.of(s)
        } catch (e: Throwable) {
            Log.w("benchlink.$deviceId", "a frame's sharpness is not known: $e")
        }
        sharpAt = System.nanoTime()
    }

    /** Whether the lens's frames are blurred, whatever it says itself. */
    private fun blurred(way: Way) = way.sharp?.blurred(tuning.blurBelow) == true

    /** What a distance nearer than the lens says it can focus adds to its camera's name: each is tried by itself. */
    private fun nearKey(shot: Shot) = ":near${shot.focusM}"

    /** The way to ask for [camera]'s own lens, or null: no telephoto lens, or one the phone does not describe well enough. */
    private fun directWay(camera: CameraInfo, ch: CameraCharacteristics): Way? {
        val id = camera.lensId ?: return null
        if (camera.zoom == null || Build.VERSION.SDK_INT < 30) return null
        val own = try { mgr.getCameraCharacteristics(id) } catch (e: Exception) { return null }
        // crops and turns are worked out for the camera
        val turned = own.get(CameraCharacteristics.SENSOR_ORIENTATION)?.let { it != ch.get(CameraCharacteristics.SENSOR_ORIENTATION) } == true
        return if (turned) null else Way(ch, id, own)
    }

    /**
     * Runs [body] with [camera]'s own lens where the phone gives it to apps and it [can] do what is needed for
     * [shot]; else, and where that fails before any frame was used, as the phone gives it (by zoom). [kind]: what is
     * asked of the lens, as a phone may allow one thing and refuse another. After a [stop] nothing is begun anew.
     */
    private suspend fun <T> viaLens(camera: CameraInfo, kind: String, shot: Shot, can: (Way) -> Boolean, stop: () -> Boolean = { false }, body: suspend (Way) -> T): T {
        val by: suspend (Way) -> T = { it.stop = stop; body(it) }
        val ch = mgr.getCameraCharacteristics(camera.id)
        val lens = directWay(camera, ch)
        val limits = tuning
        // nearer than the lens says it can focus: some can all the same, which the pictures tell; a video's are not looked at
        val near = lens != null && !reaches(lens, shot)
        if (near && (kind == "video" || !limits.near || limits.blurBelow <= 0)) return by(Way(ch, search = false, note = "the lens says it cannot focus as near as focus_m"))
        if (lens == null) return by(Way(ch, note = if (camera.zoom == null) null else "the phone does not offer this lens by itself"))
        // a very long exposure leaves no time for another way
        if ((shot.exposureMs ?: 0.0) > 5000) return by(Way(ch, note = "not asked directly: exposed for more than 5 s"))
        if (!can(lens)) return by(Way(ch, note = "the lens itself does not offer this size or frame rate"))
        val own: Way = lens
        own.near = near
        // frames that are watched can wait for the lens's own focus: they are looked at all the time
        own.atOnce = kind != "frames"
        own.follows = kind == "video"
        own.looks = kind != "video"
        if (limits.direct == "never") return by(Way(ch, note = "not asked directly (camera_tuning)"))
        if (limits.direct == "always") return by(own)
        return direct.first("${camera.key}:$kind" + if (near) nearKey(shot) else "", ::nowMs, shot.focusM != null && !near, { by(own) }, { e ->
            if (e is Stopped || own.state == null || own.ready || stop()) null else when {
                e is CameraFailed || own.state?.error != null -> DirectLens.Why.CAMERA
                e is NoFocus -> DirectLens.Why.UNFOCUSED
                else -> DirectLens.Why.REFUSED
            }
        }) { e, note ->
            if (e != null) {
                Log.w("benchlink.$deviceId", "camera ${camera.name}: its lens ${own.lens} did not work directly (${e.message}); by zoom instead")
                if (e is CameraFailed || own.state?.error != null) delay(1000)
                waitForCameraService(10_000)
            }
            // the phone does not use a lens for something nearer than it says
            by(Way(ch, search = !near, note = note))
        }
    }

    /** Whether the lens can focus as near as [shot] says. */
    private fun reaches(way: Way, shot: Shot): Boolean {
        val nearest = way.lensCh.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        return shot.focusM == null || nearest <= 0f || 1 / shot.focusM!! <= nearest * 1.05
    }

    /** Whether the lens films as [mode] says: the modes are the camera's. */
    private fun films(way: Way, mode: VideoMode): Boolean {
        val map = way.map ?: return false
        val size = map.getOutputSizes(android.media.MediaCodec::class.java)?.firstOrNull { it.width == mode.w && it.height == mode.h } ?: return false
        return !mode.highSpeed && map.getOutputMinFrameDuration(android.media.MediaCodec::class.java, size) <= 1.02e9 / mode.fps &&
            way.lensCh.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.none { it.upper >= mode.fps } != true
    }

    /** The zoom a telephoto camera is asked for now. */
    private fun zoomOf(camera: CameraInfo, way: Way): Double = camera.zoom!!.let { if (way.lens != null || !way.search) it else lenses.zoom(camera.key, it) }

    /**
     * Sees to it that the lens itself is sharp, or fails. A long lens can search on and on, or give up, or say in dim
     * light that it is sharp when it is not, above all for near things: so searches are asked for that start near
     * ([SearchFrom]), at once for a picture or a video, else where its own focus was not good; what one finds is held. [again] repeats the request, [once] sends it a single time;
     * [slowMs]: how long its exposure is.
     */
    private suspend fun ownFocus(camera: CameraInfo, way: Way, shot: Shot, newest: Newest, slowMs: Double, again: () -> Unit, once: () -> Unit) {
        // by zoom it was no sharper a short while ago
        if (way.lens == null) return
        // that was found with pictures: a video is not compared
        val asItIs = !way.follows && plain[camera.key + if (way.near) nearKey(shot) else ""]?.let { nowMs() < it } == true
        // a picture gets its search all the same, or it would be worse than the one before
        if (asItIs && (shot.focusM != null || !way.atOnce)) return
        try {
            focusOrFail(way, shot, newest, slowMs, again, once)
        } catch (e: NoFocus) {
            if (tuning.direct != "always" && !asItIs) throw e
            // asked twice for a picture: the first answer says more
            way.note = way.note ?: e.message
            // not to stay where the last search ended
            if (way.follows && way.focus != Focus.CONTINUOUS) follow(way, newest, again)
        }
    }

    private suspend fun focusOrFail(way: Way, shot: Shot, newest: Newest, slowMs: Double, again: () -> Unit, once: () -> Unit) {
        if (shot.focusM != null) {
            if (way.near && blurred(way)) throw NoFocus("blurred at focus_m, which is nearer than the lens says it can focus")
            return
        }
        val limits = tuning
        val modes = way.lensCh.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
        // a search needs many frames
        val can = way.focus == Focus.CONTINUOUS && CaptureRequest.CONTROL_AF_MODE_AUTO in modes && slowMs <= 200 && limits.searchMs > 0 && CaptureRequest.CONTROL_AF_MODE.name !in limits.keys
        val starts = if (can && limits.fromNear && CaptureRequest.CONTROL_AF_MODE_OFF in modes) SearchFrom.of(way.lensCh.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)?.toDouble()).let { if (limits.near) it else it.take(1) } else emptyList()
        var how = ""
        // a lens that does not tell how its focus is could not tell the end of a search either
        if (!way.atOnce || starts.isEmpty() || newest.result?.get(CaptureResult.CONTROL_AF_STATE) == null) {
            if (way.atOnce && way.focus == Focus.CONTINUOUS) rest(way, newest, System.nanoTime(), 500, limits.ownFocusMs)
            val r = newest.result ?: return
            if (!r.focusing && !r.unfocused && !blurred(way)) return
            how = "${if (r.focusing) "still searching" else if (r.unfocused) "it gave up" else "it says it is sharp, but the picture is blurred,"}${r.standsAt}"
            if (!can) throw NoFocus(how)
        }
        for ((i, from) in starts.ifEmpty { listOf(null) }.withIndex()) {
            // the second one is for what is very near, which it finds soon: the picture has to come in time
            val missed = search(way, newest, from, if (i == 0) limits.searchMs else minOf(limits.searchMs, 3500), limits.blurBelow > 0, again, once)
            if (missed == null) {
                if (how.isNotEmpty()) way.note = "focused in another search ($how before)"
                Log.i("benchlink.$deviceId", "lens ${way.lens}: focused${newest.result?.standsAt.orEmpty()}, searched from ${from?.let { metres(it.toFloat()) } ?: "where it stood"}${if (how.isEmpty()) "" else "; before: $how"}")
                // a video's focus is to follow what moves, from here on; where the lens then loses the thing it is held
                if (way.follows && !follow(way, newest, again)) {
                    val lost = search(way, newest, from, minOf(limits.searchMs, 3500), limits.blurBelow > 0, again, once)
                    if (lost != null) throw NoFocus("lost when the lens focused by itself; $lost")
                    way.note = "the focus is held: the lens lost it when it focused by itself"
                }
                return
            }
            how += (if (how.isEmpty()) "" else "; ") + (from?.let { "searched from ${metres(it.toFloat())}: " } ?: "asked to search again: ") + missed
        }
        throw NoFocus(how)
    }

    /** The lens focuses by itself again: whether it is still in focus then. */
    private suspend fun follow(way: Way, newest: Newest, again: () -> Unit): Boolean {
        way.focus = Focus.CONTINUOUS
        again()
        val start = System.nanoTime()
        // the frames on their way still tell of the search
        while (newest.result?.get(CaptureResult.CONTROL_AF_MODE).let { it == null || it == CaptureResult.CONTROL_AF_MODE_AUTO } && System.nanoTime() - start < 1_000_000_000L) way.pause(50)
        rest(way, newest, System.nanoTime(), 500, 1000)
        return newest.result?.let { it.focusing || it.unfocused } != true
    }

    /** One focus search, starting at [from] (dioptres; null: where the lens stands), and its focus held: null, or why the lens is not sharp now. */
    private suspend fun search(way: Way, newest: Newest, from: Double?, limitMs: Long, judged: Boolean, again: () -> Unit, once: () -> Unit): String? {
        if (from != null) {
            way.from = from.toFloat()
            way.focus = Focus.STAND
            again()
            val start = System.nanoTime()
            var there = 0L
            // until the lens stands there, and the brightness has settled, which the search needs; some report neither
            while (System.nanoTime() - start < 1_000_000_000L) {
                way.pause(50)
                val r = newest.result ?: continue
                if (r.get(CaptureResult.CONTROL_AF_MODE) != CaptureResult.CONTROL_AF_MODE_OFF || r.get(CaptureResult.LENS_STATE) == CaptureResult.LENS_STATE_MOVING) { there = 0; continue }
                if (there == 0L) there = System.nanoTime()
                if (System.nanoTime() - there >= 150_000_000L && r.get(CaptureResult.CONTROL_AE_STATE) != CaptureResult.CONTROL_AE_STATE_SEARCHING) break
            }
        }
        // the end of a search before this one is not that of this one
        var begun = newest.result?.searched == null
        way.focus = Focus.HOLD
        again()
        way.focus = Focus.START
        try { once() } finally { way.focus = Focus.HOLD }
        val start = System.nanoTime()
        while (System.nanoTime() - start < limitMs * 1_000_000) {
            if (newest.result?.searched == null) begun = true else if (begun) break
            way.pause(50)
        }
        val ms = (System.nanoTime() - start) / 1_000_000
        val end = newest.result
        // judged by frames taken since
        val found = System.nanoTime()
        while (way.looks && judged && way.sharpAt < found + 200_000_000L && System.nanoTime() - found < 1_000_000_000L) way.pause(50)
        // no end in time, but in focus as the frames show
        val seen = judged && way.sharpAt >= found && end?.searched == null && way.sharp?.sharp(tuning.blurBelow) == true
        if (!seen && (!begun || end?.searched != true)) return "${if (begun && end?.searched == false) "nothing found" else "no end (focus mode ${end?.get(CaptureResult.CONTROL_AF_MODE)}, state ${end?.get(CaptureResult.CONTROL_AF_STATE)})"} after $ms ms${end?.standsAt.orEmpty()}"
        return if (blurred(way)) "it says it is sharp${end?.standsAt.orEmpty()}, but the picture is blurred" else null
    }

    private fun metres(dioptres: Float) = "${Math.round(100 / dioptres) / 100.0} m"

    /** Where the lens stands, for a note on its focus. */
    private val CaptureResult.standsAt: String get() = get(CaptureResult.LENS_FOCUS_DISTANCE)?.takeIf { it > 0f }?.let { " at ${metres(it)}" }.orEmpty()

    private fun nowMs() = System.nanoTime() / 1_000_000

    /** The camera's telephoto lens where it is reached by zoom, and a fixed focus (metres) and exposure (EV) on a request, where this camera has them. */
    private fun applyShot(b: CaptureRequest.Builder, way: Way, camera: CameraInfo, shot: Shot) {
        val ch = way.ch
        // the lens itself needs the zoom too: focus and exposure are then worked out for what it sees
        if (camera.zoom != null && Build.VERSION.SDK_INT >= 30) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomOf(camera, way).toFloat())
        if (shot.focusM == null && way.focus != Focus.CONTINUOUS) {
            b.set(CaptureRequest.CONTROL_AF_MODE, if (way.focus == Focus.STAND) CaptureRequest.CONTROL_AF_MODE_OFF else CaptureRequest.CONTROL_AF_MODE_AUTO)
            if (way.focus == Focus.STAND) b.set(CaptureRequest.LENS_FOCUS_DISTANCE, way.from)
            if (way.focus == Focus.START) b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
        }
        shot.focusM?.let { m ->
            // 0 or none: a fixed-focus camera, nothing to set
            val nearest = way.lensCh.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            if (nearest > 0f) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, if (way.near) (1.0 / m).toFloat() else minOf((1.0 / m).toFloat(), nearest)) // dioptres
            }
        }
        shot.exposureEv?.let { ev ->
            val step = ch.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toDouble() ?: return@let
            val range = ch.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: return@let
            if (step > 0) b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, Math.round(ev / step).toInt().coerceIn(range.lower, range.upper))
        }
        shot.whiteBalance?.let { w -> BALANCES[w]?.let { b.set(CaptureRequest.CONTROL_AWB_MODE, it) } }
        if (way.lens != null) for ((k, v) in tuning.keys) CameraKeys.set(b, ch, k, v)
    }

    /** The exposure set by hand: after [applyShot] and [torchOn], which leave it to the camera. */
    private fun expose(b: CaptureRequest.Builder, h: ByHand) {
        val ns = (h.ms * 1e6).toLong()
        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, ns)
        b.set(CaptureRequest.SENSOR_SENSITIVITY, h.iso)
        // no shorter than the frame rate asked for; a longer exposure makes the frames as long
        val fps = b.get(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE)?.upper ?: 30
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(ns, 1_000_000_000L / fps))
    }

    /** Whether a frame was still exposed as before ([ms]): a new exposure can take some seconds to come. */
    private fun still(got: Double?, ms: Double?) = got != null && ms != null && got / ms in 0.8..1.25

    /** What the camera (or its lens [lens], asked for itself) chose or did for its newest frame. */
    private class Newest(private val lens: String? = null) : CameraCaptureSession.CaptureCallback() {
        @Volatile var result: CaptureResult? = null
        /** The same frame as the camera as a whole reports it. */
        @Volatile var whole: CaptureResult? = null
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, t: TotalCaptureResult) { t.from(lens)?.let { whole = t; result = it } }
    }

    /** [shot]'s exposure by hand (null: none asked for); [seen] is a frame the camera exposed by itself. */
    private fun byHand(shot: Shot, camera: CameraInfo, seen: CaptureResult?): ByHand? {
        // brightness the camera adds after the sensor (percent) counts as sensitivity
        val boost = if (Build.VERSION.SDK_INT >= 24) seen?.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100 else 100
        return ByHand.of(shot, camera.manual, seen?.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { it / 1e6 }, seen?.get(CaptureResult.SENSOR_SENSITIVITY)?.let { it * boost / 100.0 })
    }

    /** A picture that would come too dark: to be taken from the running camera instead ([takeFrame]). */
    private class Dim : IOException("too dark")

    /**
     * How to expose a picture of [size] longer than the camera does by itself ([seen]: its newest frame), where it would come
     * too dark, as far as the phone is still; null: as it is, also where the request says anything about the exposure.
     */
    private suspend fun longer(camera: CameraInfo, way: Way, size: Size, light: Boolean, shot: Shot, seen: CaptureResult?): ByHand? {
        val bright = way.bright ?: return null
        if (light || shot.byHand || shot.exposureEv != null || !camera.manual.exposure || bright >= DimLight.DARK) return null
        // the camera still gets brighter by itself
        if (seen == null || seen.get(CaptureResult.CONTROL_AE_STATE) == CaptureResult.CONTROL_AE_STATE_SEARCHING) return null
        val focal = way.lensCh.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val sensor = way.lensCh.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.let { maxOf(it.width, it.height) }
        val side = maxOf(size.width, size.height)
        // such a picture has to be turned by the app, for which an old Android may lack the memory
        if (Build.VERSION.SDK_INT < 26 && side > 3000) return null
        // by zoom the picture is of a part of the sensor
        val px = if (focal == null || sensor == null || sensor <= 0f) 0.0 else side * focal / sensor * (if (way.lens == null) camera.zoom ?: 1.0 else 1.0)
        val turning = turning()
        val still = DimLight.stillMs(turning, px, side)
        val boost = if (Build.VERSION.SDK_INT >= 24) seen.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100 else 100
        val h = DimLight.plan(bright, seen.exposure, seen.get(CaptureResult.SENSOR_SENSITIVITY)?.let { it * boost / 100.0 }, camera.manual, still)
        Log.i("benchlink.$deviceId", "camera ${camera.name}: dark (${bright.toInt()} of 255), turning ${turning ?: "?"} rad/s, so at most ${still.toInt()} ms: ${h?.let { "${it.ms} ms, ISO ${it.iso}" } ?: "as it is"}")
        return h
    }

    /** How fast the phone turns now (rad/s, the fastest within 0.3 s), or null where it does not tell. */
    private suspend fun turning(): Double? {
        val sm = ctx.service<android.hardware.SensorManager>(Context.SENSOR_SERVICE) ?: return null
        val gyro = sm.getDefaultSensor(android.hardware.Sensor.TYPE_GYROSCOPE) ?: return null
        val most = java.util.concurrent.atomic.AtomicReference<Double?>(null)
        val l = object : android.hardware.SensorEventListener {
            override fun onSensorChanged(e: android.hardware.SensorEvent) {
                val v = Math.sqrt(e.values.take(3).sumOf { it.toDouble() * it })
                synchronized(this) { most.set(maxOf(most.get() ?: 0.0, v)) }
            }

            override fun onAccuracyChanged(s: android.hardware.Sensor?, accuracy: Int) {}
        }
        if (!sm.registerListener(l, gyro, 10_000)) return null
        try {
            // some need a moment for their first value
            val start = System.nanoTime()
            while (most.get() == null && System.nanoTime() - start < 500_000_000L) delay(20)
            delay(300)
        } finally {
            sm.unregisterListener(l)
        }
        return most.get()
    }

    /** What a picture says that was taken as [h] by itself, where the camera would have exposed it for [autoMs]. */
    private fun JsonObject.longer(h: ByHand, autoMs: Double?): JsonObject = JsonObject(this - "warning" + if ("warning" in this) emptyMap() else
        mapOf("exposure_note" to JsonPrimitive("too dark for the camera's automatic exposure, so " + (if (autoMs != null && h.ms < 1.1 * autoMs) "more sensitive: more noise" else "exposed longer: what moves can be blurred") + " (exposure_ev 0 keeps the automatic one)")))

    /**
     * Whose lens took a picture that was to come from a telephoto lens: the phone enlarges another
     * lens's picture where the telephoto lens cannot focus that near or has too little light.
     */
    private fun lensUsed(t: CaptureResult, camera: CameraInfo): String? {
        if (camera.zoom == null || Build.VERSION.SDK_INT < 29) return null
        val id = t.lens ?: return null
        if (id == camera.lensId) return camera.name
        val all = cameras()
        return (all.firstOrNull { it.lensId == id } ?: all.firstOrNull { it.id == camera.id && it.zoom == null })?.name
    }

    /**
     * Once the camera delivers frames ([newest]): the zoom that brings [camera]'s own lens, if it is a telephoto one.
     * Whether the zoom was changed for it, so that exposure and white balance start anew. A lens asked for itself
     * has to deliver frames ([came]) with its own reports, and sharp ones, or this fails; [slowMs]: how long its exposure is.
     */
    private suspend fun reachLens(camera: CameraInfo, way: Way, shot: Shot, newest: Newest, came: () -> Boolean, slowMs: Double = 0.0, once: () -> Unit = {}, again: () -> Unit): Boolean {
        if (way.lens != null) {
            val start = System.nanoTime()
            while (newest.result == null || !came()) {
                if (System.nanoTime() - start > (2500 + 3 * slowMs) * 1e6) throw IOException(if (newest.result == null) "no frame of its own" else "a report, but no picture")
                way.pause(50)
            }
            if (!way.atOnce || shot.focusM != null) rest(way, newest, start, 500, tuning.ownFocusMs)
            ownFocus(camera, way, shot, newest, slowMs, again, once)
            Log.i("benchlink.$deviceId", "camera ${camera.name}: pictures directly from its lens ${way.lens}")
            return false
        }
        if (!way.search) return false
        val base = camera.zoom ?: return false
        if (Build.VERSION.SDK_INT < 30) return false
        val most = mgr.getCameraCharacteristics(camera.id).get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.upper?.toDouble() ?: return false
        var changed = false
        lenses.search(camera.key, base, most, nowMs(), { changed = true; again() }) { ms ->
            val until = System.nanoTime() + ms * 1_000_000
            while (newest.result?.lens != camera.lensId && System.nanoTime() < until) way.pause(50)
            // no frame yet: not in use; a frame without a lens: this phone does not tell
            val r = newest.result
            if (r == null) false else r.lens?.let { it == camera.lensId }
        }
        Log.i("benchlink.$deviceId", "camera ${camera.name}: zoom ${lenses.zoom(camera.key, base)}, lens ${newest.result?.lens} (its own: ${camera.lensId})")
        return changed
    }

    /** Until focus and lens have come to rest, [leastMs] after [start] (nanoTime) at the earliest and [extraMs] later at the latest. */
    private suspend fun rest(way: Way, newest: Newest, start: Long, leastMs: Long, extraMs: Long = Settling.EXTRA_MS) {
        val from = System.nanoTime()
        val s = Settling(maxOf(Settling.HOLD_MS, leastMs - (from - start) / 1_000_000), extraMs)
        while (!s.done((System.nanoTime() - from) / 1_000_000, newest.result?.focusing != false, newest.result?.lens)) way.pause(50)
    }

    /** The focus searches: a picture taken now may be blurred. */
    private val CaptureResult.focusing: Boolean get() = when (get(CaptureResult.CONTROL_AF_STATE)) {
        CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN, CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN -> true
        else -> false
    }

    /** The focus has given up. */
    private val CaptureResult.unfocused: Boolean get() = when (get(CaptureResult.CONTROL_AF_STATE)) {
        CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED, CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> true
        else -> false
    }

    private val CaptureResult.focused: Boolean get() = when (get(CaptureResult.CONTROL_AF_STATE)) {
        CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED, CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED -> true
        else -> false
    }

    /** How a focus search that was asked for ended: found or not; null: it has not ended. */
    private val CaptureResult.searched: Boolean? get() = if (get(CaptureResult.CONTROL_AF_MODE).let { it != null && it != CaptureResult.CONTROL_AF_MODE_AUTO }) null else when (get(CaptureResult.CONTROL_AF_STATE)) {
        CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED -> true
        CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> false
        else -> null
    }

    private val CaptureResult.lens: String? get() = if (Build.VERSION.SDK_INT >= 29) get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) else null

    /**
     * How a picture was exposed when the camera's report does not come in time (phones that make one picture
     * of several): what the picture itself says (EXIF), and the lens of the frame before it ([before]);
     * where that is not told, the lens with the picture's focal length.
     */
    private fun exposedAs(jpeg: ByteArray, before: CaptureResult?, camera: CameraInfo, way: Way): JsonObject? = buildJsonObject {
        var lens: String? = null
        if (Build.VERSION.SDK_INT >= 24) try {
            val exif = ExifInterface(java.io.ByteArrayInputStream(jpeg))
            exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0).takeIf { it > 0 }?.let { put("exposure_ms", Math.round(it * 1e6) / 1e3) }
            exif.getAttributeInt("ISOSpeedRatings", 0).takeIf { it > 0 }?.let { put("iso", it) }
            val focal = exif.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0.0)
            if (camera.zoom != null && focal > 0) lens = cameras().filter { it.id == camera.id }
                .firstOrNull { c -> ((c.details["focal_length_mm"] as? JsonArray)?.firstOrNull() as? JsonPrimitive)?.content?.toDoubleOrNull()?.let { Math.abs(it - focal) < 0.03 * it } == true }?.name
        } catch (e: Exception) {
            Log.w("benchlink.$deviceId", "the picture does not say how it was exposed: $e")
        }
        gotBy(camera, way, before?.let { lensUsed(it, camera) } ?: lens)
    }.takeIf { it.isNotEmpty() }

    /** How a picture was exposed, as the camera reports it (older phones report nothing). */
    private fun exposedAs(t: CaptureResult, h: ByHand?, camera: CameraInfo, way: Way): JsonObject = buildJsonObject {
        t.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { put("exposure_ms", Math.round(it / 1e3) / 1e3) }
        t.get(CaptureResult.SENSOR_SENSITIVITY)?.let { put("iso", it) }
        // dioptres; 0: far away
        t.get(CaptureResult.LENS_FOCUS_DISTANCE)?.takeIf { it > 0f }?.let { put("focus_m", Math.round(1000.0 / it) / 1000.0) }
        h?.offEv(t.exposure, t.get(CaptureResult.SENSOR_SENSITIVITY))?.takeIf { kotlin.math.abs(it) > 0.3 }?.let { put("brightness_ev", Math.round(it * 10) / 10.0) }
        h?.warning(t.exposure, t.get(CaptureResult.SENSOR_SENSITIVITY))?.let { put("warning", it) }
        gotBy(camera, way, lensUsed(t, camera))
    }

    /** For a telephoto camera: whose lens it was ([used]: as the phone reports it), how the app got it, the zoom, and why not directly. */
    private fun kotlinx.serialization.json.JsonObjectBuilder.gotBy(camera: CameraInfo, way: Way, used: String?) {
        if (camera.zoom == null) return
        (if (way.lens != null) camera.name else used)?.let { put("lens", it) }
        put("lens_by", if (way.lens != null) "direct" else "zoom")
        put("zoom", zoomOf(camera, way))
        if (way.lens != null) way.sharp?.let { put("sharpness", Math.round(it.value * 100) / 100.0) }
        way.note?.let { put("lens_note", it) }
        if (tuning != CameraTuning()) put("tuned", true)
    }

    /** The flash LED steadily on for this request (exposure set automatically, without the flash's own flash). */
    internal fun torchOn(b: CaptureRequest.Builder) {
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
    internal class DeviceState {
        @Volatile var error: String? = null
        /** Android closes a camera asynchronously: the next opening (a retry, another camera) waits for it. */
        val closed = CompletableDeferred<Unit>()
        /** Android answered the opening (opened, error or disconnected): it closes that camera later. */
        @Volatile var started = false
    }

    /** One picture and the turn that makes it upright (null: the picture's EXIF says it). */
    private suspend fun takeOnce(camera: CameraInfo, maxW: Int, maxH: Int, quality: Int, warmupS: Double, rotation: Int, light: Boolean, shot: Shot): Pair<ByteArray, Float?> {
        val start = nowMs()
        var missed: NoFocus? = null
        fun spare(s: Spare, more: String): Pair<ByteArray, Float?> {
            lastExposed = JsonObject(s.exposed.orEmpty() + ("lens_note" to JsonPrimitive("${missed?.message}$more")))
            return s.jpeg to s.turn
        }
        /** The camera's own picture, or one from the running camera where that would come too dark. */
        suspend fun plainly(way: Way): Pair<ByteArray, Float?> = try {
            takeStill(way, camera, maxW, maxH, quality, warmupS, rotation, light, shot, dims = true)
        } catch (d: Dim) {
            try {
                // the driver's time (30 s) has to do for another try
                withTimeoutOrNull(9_000) { takeFrame(way, camera, maxW, maxH, quality, 0.0, rotation, light, shot) } ?: throw IOException("not in time")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // a dark picture is better than none
                Log.w("benchlink.$deviceId", "camera ${camera.name}: not exposed longer: ${e.message}")
                if (e is CameraFailed) waitForCameraService(5_000)
                takeStill(way, camera, maxW, maxH, quality, 0.0, rotation, light, shot)
            }
        }
        val got = try {
            viaLens(camera, "picture", shot, { it.map?.getOutputSizes(ImageFormat.YUV_420_888)?.isNotEmpty() == true }) { way ->
                if (way.lens != null || shot.byHand && camera.manual.exposure) try {
                    takeFrame(way, camera, maxW, maxH, quality, warmupS, rotation, light, shot)
                } catch (e: NoFocus) { missed = e; throw e }
                else if (missed?.spare == null) plainly(way)
                // there is a picture already: the driver's time (30 s) must not end before it is handed over
                else withTimeoutOrNull(start + 25_000 - nowMs()) { plainly(way) }
                    ?: throw IOException("not in time")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val s = missed?.spare ?: throw e
            return spare(s, if (e === missed) "" else "; by zoom: ${e.message}")
        }
        // the sharper of the two: a plain wall never looks sharp, however well the lens sees it
        val s = missed?.spare ?: return got
        val own = sharpnessOf(s.jpeg)
        val other = sharpnessOf(got.first)
        if (own == null || other == null || !own.beats(other)) return got
        val near = directWay(camera, mgr.getCameraCharacteristics(camera.id))?.let { !reaches(it, shot) } == true
        val key = if (near) nearKey(shot) else ""
        direct.forget("${camera.key}:picture$key")
        plain[camera.key + key] = nowMs() + DirectLens.SHORT_MS
        return spare(s, "; by zoom it was no sharper")
    }

    /** The camera's own still picture; with [dims] one that would come too dark is not taken: [Dim]. */
    private suspend fun takeStill(way: Way, camera: CameraInfo, maxW: Int, maxH: Int, quality: Int, warmupS: Double, rotation: Int, light: Boolean, shot: Shot, dims: Boolean = false): Pair<ByteArray, Float?> {
        val ch = way.ch
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: throw IOException("camera ${camera.id} has no picture sizes")
        val size = pickSize(map.getOutputSizes(ImageFormat.JPEG).toList(), maxW, maxH) ?: throw IOException("camera ${camera.id} cannot take JPEG pictures")
        val preview = pickSize(map.getOutputSizes(ImageFormat.YUV_420_888).toList(), 640, 480) ?: size
        val sensor = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val thread = HandlerThread("benchlink-camera").apply { start() }
        val handler = Handler(thread.looper)
        val jpegReader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2)
        // preview frames only let exposure and white balance settle and tell how bright it is; they are dropped at once
        val previewReader = ImageReader.newInstance(preview.width, preview.height, ImageFormat.YUV_420_888, 2)
        // the listeners run on the camera thread, outside any try: a throw there (a frame arriving while
        // the readers are being closed) would end the whole app
        previewReader.setOnImageAvailableListener({ r ->
            try {
                r.acquireLatestImage()?.let { img -> try { if (dims) way.look(img) } finally { img.close() } }
            } catch (e: Exception) {
                // closed meanwhile: the frame is not needed
            }
        }, handler)
        way.area = shot.crop?.toSensor((sensor + rotation) % 360)
        Log.i("benchlink.$deviceId", "taking a picture: camera ${camera.name} (${camera.id}), ${size.width}x${size.height}")
        val state = DeviceState()
        return try {
            val device = open(camera.id, handler, state)
            way.state = state
            try {
                // a camera that fails while the session is set up may never answer: not forever
                val session = withTimeoutOrNull(10_000) { session(device, listOf(jpegReader.surface, previewReader.surface), handler) }
                    ?: throw CameraFailed(state.error ?: "the camera did not get ready within 10 s")
                try {
                    fun warm() = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(previewReader.surface)
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        applyShot(this, way, camera, shot)
                        if (light) torchOn(this)
                    }.build()
                    val newest = Newest()
                    val start = System.nanoTime()
                    session.setRepeatingRequest(warm(), newest, handler)
                    val least = (maxOf(0.3, warmupS) * 1000).toLong()
                    if (camera.zoom == null) delay(least)
                    else {
                        val changed = reachLens(camera, way, shot, newest, { true }) { session.setRepeatingRequest(warm(), newest, handler) }
                        rest(way, newest, if (changed) System.nanoTime() else start, least)
                    }
                    if (dims) longer(camera, way, size, light, shot, newest.result)?.let { throw Dim() }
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
                        applyShot(this, way, camera, shot)
                        if (light) torchOn(this)
                    }.build()
                    val report = CompletableDeferred<JsonObject>()
                    session.stopRepeating()
                    session.capture(still, object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, t: TotalCaptureResult) {
                            report.complete(exposedAs(t, null, camera, way))
                        }

                        override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                            picture.completeExceptionally(IOException("the camera could not take the picture (reason ${f.reason})"))
                        }
                    }, handler)
                    val jpeg = withTimeoutOrNull(15_000) { picture.await() }
                        ?: throw state.error?.let { CameraFailed(it) } ?: IOException("the camera gave no picture within 15 s")
                    // usually there before the picture
                    lastExposed = withTimeoutOrNull(500) { report.await() } ?: exposedAs(jpeg, newest.result, camera, way)
                    jpeg to null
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

    /**
     * A picture exposed by hand, or from a telephoto lens itself: a frame of the running camera, as for a video,
     * taken once the camera says that this very frame has the exposure asked for. Some phones (a Galaxy S24)
     * expose a single still picture as they like whatever its request says, but keep to it frame after frame;
     * and frames are what phones deliver from a single lens.
     */
    private suspend fun takeFrame(way: Way, camera: CameraInfo, maxW: Int, maxH: Int, quality: Int, warmupS: Double, rotation: Int, light: Boolean, shot: Shot): Pair<ByteArray, Float?> {
        val ch = way.ch
        val map = way.map ?: throw IOException("camera ${camera.id} has no picture sizes")
        val size = pickSize(map.getOutputSizes(ImageFormat.YUV_420_888).toList(), maxW, maxH) ?: throw IOException("camera ${camera.id} has no picture size")
        val turn = ((ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0) + rotation) % 360
        val thread = HandlerThread("benchlink-camera").apply { start() }
        val handler = Handler(thread.looper)
        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, HELD + 2)
        val picture = CompletableDeferred<Pair<ByteArray, CaptureResult?>>()
        // all of this only on the camera's thread: the newest frames, until their reports are there (which can
        // come some frames later), and the reports
        val held = ArrayDeque<android.media.Image>()
        val reports = LinkedHashMap<Long, CaptureResult>()
        // which frames will do; none before the camera has come to rest
        val asked = java.util.concurrent.atomic.AtomicReference<((CaptureResult) -> Boolean)?>(null)
        val came = java.util.concurrent.atomic.AtomicBoolean(false)
        val patience = java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE)
        val focusBy = java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE)
        // how many frames the camera took for the exposure by hand in another way of its own
        val odd = java.util.concurrent.atomic.AtomicInteger()
        val before = java.util.concurrent.atomic.AtomicReference<Double?>(null)
        fun give(img: android.media.Image, r: CaptureResult?) = try {
            picture.complete(frameJpeg(img, if (turn == 0 && shot.crop == null) quality.coerceIn(1, 100) else 95) to r)
        } catch (e: Throwable) {
            picture.completeExceptionally(IOException("the camera's picture could not be read: $e", e))
        }
        fun look() {
            val fits = asked.get()
            // a camera that never does as asked gives its picture all the same, with a warning
            val late = System.nanoTime() > patience.get() || odd.get() >= 8
            // the change to an exposure by hand can start the focus anew; not waited for long, as in a dark picture it finds nothing
            val rested = System.nanoTime() > focusBy.get()
            for (img in held.toList()) {
                val r = reports[img.timestamp] ?: continue
                if (fits != null && !picture.isCompleted && (late || (rested || !r.focusing) && fits(r))) give(img, r)
                img.close()
                held.remove(img)
            }
            // and one whose reports never fit its frames too
            if (System.nanoTime() - 1_000_000_000L > patience.get() && !picture.isCompleted && held.size == HELD) give(held.last(), null)
            if (picture.isCompleted) { held.forEach { it.close() }; held.clear() }
        }
        reader.setOnImageAvailableListener({ r ->
            try {
                if (held.size == HELD) held.removeFirst().close()
                val img = r.acquireLatestImage()
                if (img != null) { came.set(true); way.look(img); held.addLast(img); look() }
            } catch (e: IllegalStateException) {
                // a frame that arrives while the reader closes: not needed
            }
        }, handler)
        val follow = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, q: CaptureRequest, t: TotalCaptureResult) {
                val own = t.from(way.lens) ?: return
                // a lens may have a time of its own; its frames carry either
                for (at in setOf(t.get(CaptureResult.SENSOR_TIMESTAMP), own.get(CaptureResult.SENSOR_TIMESTAMP))) if (at != null) reports[at] = own
                while (reports.size > 20) reports.remove(reports.keys.first())
                (q.tag as? ByHand)?.let { h -> if (h.met(own.exposure, own.get(CaptureResult.SENSOR_SENSITIVITY)) || still(own.exposure, before.get())) odd.set(0) else odd.incrementAndGet() }
                try { look() } catch (e: IllegalStateException) {} // the reader closed meanwhile
            }
        }
        way.area = shot.crop?.toSensor(turn)
        Log.i("benchlink.$deviceId", "taking a picture from the running camera: ${camera.name} (${camera.id}${way.lens?.let { ", lens $it" } ?: ""}), ${size.width}x${size.height}")
        val state = DeviceState()
        return try {
            val device = open(camera.id, handler, state)
            way.state = state
            try {
                val session = session(device, reader.surface, handler, way)
                    ?: throw CameraFailed(state.error ?: "the camera did not get ready within 10 s")
                try {
                    fun request(hand: ByHand?) = device.createCaptureRequest(if (hand != null) CameraDevice.TEMPLATE_RECORD else template(shot)).apply {
                        addTarget(reader.surface)
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        applyShot(this, way, camera, shot)
                        if (light) torchOn(this)
                        if (hand != null) { set(CaptureRequest.CONTROL_AWB_LOCK, true); expose(this, hand); setTag(hand) }
                    }.build()
                    // focus, white balance and (for the half not given) the exposure settle by themselves first
                    val newest = Newest(way.lens)
                    val start = System.nanoTime()
                    session.setRepeatingRequest(request(null), newest, handler)
                    // without a focus its picture is taken all the same: perhaps by zoom it is no better
                    var missed: NoFocus? = null
                    try {
                        val changed = reachLens(camera, way, shot, newest, came::get, once = { session.capture(request(null), newest, handler) }) { session.setRepeatingRequest(request(null), newest, handler) }
                        rest(way, newest, if (changed) System.nanoTime() else start, (maxOf(0.7, warmupS) * 1000).toLong())
                        ownFocus(camera, way, shot, newest, 0.0, { session.setRepeatingRequest(request(null), newest, handler) }) { session.capture(request(null), newest, handler) }
                    } catch (e: NoFocus) {
                        if (shot.byHand) throw e
                        missed = e
                    }
                    val auto = newest.result
                    before.set(auto?.exposure)
                    val dim = longer(camera, way, size, light, shot, auto)
                    val hand = byHand(shot, camera, newest.result) ?: dim
                    if (hand == null && shot.byHand) throw IOException("camera ${camera.name} has no exposure by hand")
                    val ms = hand?.ms ?: 0.0
                    // within the driver's own limit (30 s and three times the exposure)
                    val waitMs = 3000 + (2 * ms).toLong()
                    patience.set(System.nanoTime() + waitMs * 1_000_000)
                    focusBy.set(System.nanoTime() + if (missed != null) 0 else (1000 + ms.toLong()) * 1_000_000)
                    asked.set { r -> hand == null || hand.met(r.exposure, r.get(CaptureResult.SENSOR_SENSITIVITY)) }
                    session.setRepeatingRequest(request(hand), follow, handler)
                    // a lens that does not deliver leaves time to take the picture by zoom
                    val limitMs = waitMs + if (way.lens != null) 3000 else 12_000
                    val (jpeg, r) = withTimeoutOrNull(limitMs) { picture.await() }
                        ?: throw state.error?.let { CameraFailed(it) } ?: missed ?: IOException("the camera gave no picture within ${limitMs / 1000} s")
                    lastExposed = r?.let { exposedAs(it, hand, camera, way) } ?: buildJsonObject { put("warning", "the camera did not say how it exposed the picture") }
                    if (dim != null) lastExposed = lastExposed?.longer(dim, auto?.exposure)
                    missed?.let { it.spare = Spare(jpeg, turn.toFloat(), lastExposed); throw it }
                    jpeg to turn.toFloat()
                } finally {
                    try { session.stopRepeating() } catch (e: Exception) {}
                    session.close()
                }
            } finally {
                device.close()
            }
        } catch (e: CameraAccessException) {
            state.error?.let { throw CameraFailed(it, e) }
            if (e.reason == CameraAccessException.CAMERA_DISCONNECTED) throw CameraFailed(accessText(e), e)
            throw IOException(accessText(e), e)
        } catch (e: IllegalStateException) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            throw CameraFailed(state.error ?: "the camera stopped while taking the picture (${e.message})", e)
        } finally {
            if (state.started) withContext(NonCancellable) { withTimeoutOrNull(3000) { state.closed.await() } }
            handler.post { try { held.forEach { it.close() } } catch (e: Exception) {}; held.clear(); reader.close() }
            thread.quitSafely()
        }
    }

    /** So many frames wait for their reports in [takeFrame]. */
    private val HELD = 3
    /** So often in a row a long exposure goes on after the camera was lost. */
    private val LONG_RETRIES = 20

    private val CaptureResult.exposure: Double? get() = get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { it / 1e6 }

    override suspend fun lab(camera: CameraInfo, rotation: Int, plan: CameraPlan): LabResult =
        io.github.angeeinstein.benchlink.core.ActivityLog.shared.track("camera") { lock.withLock { PhoneLab(this).run(camera, rotation, plan) } }

    override fun tune(new: CameraTuning?): TuningFor {
        if (new != null) {
            // a wrong name or value now, not at the next picture
            for (c in cameras().filter { it.zoom != null }) {
                val ch = mgr.getCameraCharacteristics(c.id)
                for ((k, v) in new.keys) CameraKeys.check(ch, k, v)
            }
            limits.set(new)
            direct.forgetAll()
            plain.clear()
        }
        return limits
    }

    /** The request an exposure by hand works with is a video's; else a preview's, as ever. */
    private fun template(shot: Shot) = if (shot.byHand) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW

    /**
     * Watches [shot]'s area: small preview frames (about five a second) become 32 × 24 brightness
     * grids of that area, read from the frame's brightness plane without decoding a picture. The
     * first second lets exposure settle; then exposure and white balance are held, so a change of
     * light in the area counts as a change.
     */
    override suspend fun watch(camera: CameraInfo, rotation: Int, shot: Shot, maxW: Int, maxH: Int, timeoutMs: Long, frame: (FloatArray) -> Boolean): Watched {
        val changed = CompletableDeferred<Boolean>()
        // set on the camera thread, read here afterwards
        val moment = java.util.concurrent.atomic.AtomicReference<ByteArray?>(null)
        var turn = 0
        Log.i("benchlink.$deviceId", "watching camera ${camera.name} for ${timeoutMs / 1000} s")
        // large enough that the frame of the change is worth returning as the picture
        val hit = watching(camera, rotation, shot, Size(1280, 720), false, { !changed.isCompleted && frame(it) }, { jpeg, t -> moment.set(jpeg); turn = t; changed.complete(true) }) {
            withTimeoutOrNull(timeoutMs) { changed.await() } ?: false
        }
        return Watched(hit, moment.get()?.let { process(it, 90, shot.crop, maxOf(maxW, maxH), turn.toFloat()) })
    }

    override suspend fun watchSeries(camera: CameraInfo, rotation: Int, shot: Shot, maxW: Int, maxH: Int, light: Boolean, shouldStop: () -> Boolean, frame: (FloatArray) -> Boolean, picture: (ByteArray) -> Unit) {
        // frames so large that the part asked for has about the size asked for, as far as every camera
        // delivers them all the time
        val turn = sensorOrientation(camera) + rotation
        val part = (shot.crop ?: Crop(0.0, 0.0, 1.0, 1.0)).toSensor(turn)
        val want = Size((maxW / maxOf(part.w, 0.05)).toInt().coerceIn(640, 1920), (maxH / maxOf(part.h, 0.05)).toInt().coerceIn(480, 1080))
        try {
            watching(camera, rotation, shot, want, light, frame, { jpeg, t -> if (jpeg != null) picture(process(jpeg, 85, shot.crop, maxOf(maxW, maxH), t.toFloat())) }, shouldStop) { error ->
                while (!shouldStop()) {
                    error()?.let { throw IOException(it) }
                    delay(100)
                }
            }
        } catch (e: IOException) {
            // stopped while it started: nothing was missed
            if (e !is Stopped && !shouldStop()) throw e
        }
    }

    /**
     * Opens the camera and gives [frame] about five brightness grids a second while [wait] runs (it can
     * ask for the camera's error); where [frame] answers true, that frame goes to [hit] as the sensor
     * sees it, with the turn that makes it upright (on the camera thread; null: no picture of it).
     */
    @SuppressLint("MissingPermission") // checked first
    private suspend fun <T> watching(camera: CameraInfo, rotation: Int, shot: Shot, want: Size, light: Boolean, frame: (FloatArray) -> Boolean, hit: (ByteArray?, Int) -> Unit, stop: () -> Boolean = { false }, wait: suspend (error: () -> String?) -> T): T = io.github.angeeinstein.benchlink.core.ActivityLog.shared.track("camera") { lock.withLock {
        if (!ctx.hasPermission(Manifest.permission.CAMERA)) throw IOException("no permission to use the camera: allow it in the benchlink app")
        viaLens(camera, "frames", shot, { it.map?.getOutputSizes(ImageFormat.YUV_420_888)?.isNotEmpty() == true }, stop) { way -> watchingBy(way, camera, rotation, shot, want, light, frame, hit, wait) }
    } }

    private suspend fun <T> watchingBy(way: Way, camera: CameraInfo, rotation: Int, shot: Shot, want: Size, light: Boolean, frame: (FloatArray) -> Boolean, hit: (ByteArray?, Int) -> Unit, wait: suspend (error: () -> String?) -> T): T {
        val ch = way.ch
        val map = way.map ?: throw IOException("camera ${camera.id} has no sizes")
        val size = pickSize(map.getOutputSizes(ImageFormat.YUV_420_888).toList(), want.width, want.height) ?: throw IOException("camera ${camera.id} has no preview size")
        val turn = ((ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0) + rotation) % 360
        val area = (shot.crop ?: Crop(0.0, 0.0, 1.0, 1.0)).toSensor(turn)
        val thread = HandlerThread("benchlink-watch").apply { start() }
        val handler = Handler(thread.looper)
        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
        val settleUntil = System.nanoTime() + 1_000_000_000L
        var lastFed = 0L
        // set on the caller's thread, read on the camera thread
        val locked = java.util.concurrent.atomic.AtomicBoolean(false)
        val came = java.util.concurrent.atomic.AtomicBoolean(false)
        reader.setOnImageAvailableListener({ r ->
            try {
                val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                came.set(true)
                try {
                    way.look(img)
                    val now = System.nanoTime()
                    if (now < settleUntil || !locked.get() || now - lastFed < 200_000_000L) return@setOnImageAvailableListener
                    lastFed = now
                    // that very frame becomes the picture (a blink is caught, not the moment after)
                    if (frame(gridOf(img, area).first)) hit(try { frameJpeg(img) } catch (e: Exception) { null }, turn)
                } finally {
                    img.close()
                }
            } catch (e: Exception) {
                // a frame that arrives while the reader closes: not needed
            }
        }, handler)
        val state = DeviceState()
        try {
            val device = open(camera.id, handler, state)
            way.state = state
            try {
                val session = session(device, reader.surface, handler, way)
                    ?: throw IOException(state.error ?: "the camera did not get ready within 10 s")
                try {
                    fun request(lock: Boolean, hand: ByHand?) = device.createCaptureRequest(template(shot)).apply {
                        addTarget(reader.surface)
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        applyShot(this, way, camera, shot)
                        // a light switched on with set_light stays on while watching (the camera switches the torch off when opened)
                        if (light || torch[camera.id] == true) torchOn(this)
                        if (lock) { set(CaptureRequest.CONTROL_AE_LOCK, true); set(CaptureRequest.CONTROL_AWB_LOCK, true) }
                        hand?.let { expose(this, it) }
                    }.build()
                    settle(session, handler, shot, camera, way, came::get) { lock, hand -> request(lock, hand) }
                    way.ready = true
                    locked.set(true)
                    return wait { state.error }
                } finally {
                    try { session.stopRepeating() } catch (e: Exception) {}
                    session.close()
                }
            } finally {
                device.close()
            }
        } catch (e: CameraAccessException) {
            throw IOException(state.error ?: accessText(e), e)
        } finally {
            if (state.started) withContext(NonCancellable) { withTimeoutOrNull(3000) { state.closed.await() } }
            reader.close()
            thread.quitSafely()
            // the light switched on with set_light: on again once the camera is closed (as after a picture)
            if (torch[camera.id] == true && Build.VERSION.SDK_INT >= 23) {
                try { mgr.setTorchMode(camera.id, true) } catch (e: Exception) { Log.w("benchlink.$deviceId", "camera ${camera.name}: the light could not be switched on again: $e") }
            }
        }
    }

    /**
     * Collects light: one long frame after the other from the running camera, put together by [LongLight]. The camera first
     * sets focus, white balance and brightness by itself, then these are held. How long it really exposes is taken from its
     * reports: where that is less than asked for, the frames are planned anew with what it does.
     */
    @SuppressLint("MissingPermission") // checked first
    override suspend fun longExposure(camera: CameraInfo, rotation: Int, shot: Shot, maxW: Int, maxH: Int, ask: LongAsk, shouldStop: () -> Boolean, note: (String) -> Unit, picture: (LongPicture) -> Unit) = io.github.angeeinstein.benchlink.core.ActivityLog.shared.track("camera") { lock.withLock {
        if (!ctx.hasPermission(Manifest.permission.CAMERA)) throw IOException("no permission to use the camera: allow it in the benchlink app")
        val s = Collected(camera, rotation, shot, maxW, maxH, ask, note, picture)
        var lost = 0
        var why = "complete"
        while (true) {
            val before = s.frames
            try {
                // on it goes with the same lens, or the pictures would not fit together
                val same = s.way
                if (same != null) longBy(Way(same.ch, same.lens, same.lensCh, search = same.search, note = same.note).also { it.stop = shouldStop; it.near = same.near }, s, shouldStop)
                else viaLens(camera, "long", shot.copy(exposureMs = null, iso = null), { it.map?.getOutputSizes(ImageFormat.YUV_420_888)?.isNotEmpty() == true }, shouldStop) { way -> longBy(way, s, shouldStop) }
                break
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (shouldStop()) break
                if (e is NoMemory) throw e
                Log.w("benchlink.$deviceId", "camera ${camera.name}: long exposure: $e")
                // perhaps it cannot stand what it does not say it can
                val states = camera.manual.exposureMs!!.endInclusive
                if (s.frames == 0 && s.longest > states && s.asked > states) { s.longest = states; if (s.shot.exposureMs != null) note("the camera does not expose longer than it states: $states ms each"); delay(1000); waitForCameraService(10_000); continue }
                lost = if (s.frames > before) 1 else lost + 1
                if (s.frames == 0 || lost > LONG_RETRIES) { if (s.frames == 0) throw e; why = "error: ${e.message}"; break }
                note("the camera was lost for a while: ${e.message}")
                val until = System.nanoTime() + 10_000_000_000L
                while (!shouldStop() && System.nanoTime() < until) delay(200)
                if (shouldStop()) break
                waitForCameraService(10_000)
                if (shouldStop()) break
            }
        }
        if (s.frames == 0) throw IOException("stopped before the first frame was complete")
        s.finish(why)
    } }

    /** The pictures do not fit into the phone's memory: trying again does not help. */
    private class NoMemory(e: Throwable) : IOException("too little memory for this size: ask for a smaller one (width, height)", e)

    /** A long exposure as it comes together, over several sessions where the camera is lost in between. */
    private inner class Collected(val camera: CameraInfo, val rotation: Int, val shot: Shot, maxW: Int, maxH: Int, val ask: LongAsk, val note: (String) -> Unit, private val picture: (LongPicture) -> Unit) {
        val want: Size
        private val maxSide = maxOf(maxW, maxH)
        private var light: LongLight? = null
        private var turn = 0
        private var givenAt = 0L
        /** How the newest frame was exposed. */
        private var hand = ByHand(0.0, 0, null)
        /** The first way that gave frames, how they were asked for and where the lens stood: kept when the camera was lost in between. */
        @Volatile var way: Way? = null
        @Volatile var plan: ByHand? = null
        @Volatile var focusAt: Float? = null
        /** What the camera was asked for last, in ms, and the longest worth asking for. */
        @Volatile var asked = 0.0
        @Volatile var longest = maxOf(LongPlan.LONGEST_MS, camera.manual.exposureMs!!.endInclusive)
        /** How long it collects already, in ms, without the time the camera was lost. */
        @Volatile var elapsed = 0.0
        /** Its last picture is given. */
        private var ended = false
        val frames get() = light?.frames ?: 0
        val lightMs get() = light?.lightMs ?: 0.0

        init {
            val part = (shot.crop ?: Crop(0.0, 0.0, 1.0, 1.0)).toSensor(sensorOrientation(camera) + rotation)
            var w = minOf(4096.0, maxW / maxOf(part.w, 0.05))
            var h = minOf(4096.0, maxH / maxOf(part.h, 0.05))
            // three numbers for each pixel, and the picture made of them
            val can = Runtime.getRuntime().maxMemory() * 0.4 / 20
            if (w * h > can) Math.sqrt(can / (w * h)).let { w *= it; h *= it }
            want = Size(maxOf(320, w.toInt()), maxOf(240, h.toInt()))
        }

        /** Adds a frame (on the camera's thread); [ms] and [iso]: how it was exposed. */
        @Synchronized fun add(img: android.media.Image, ms: Double, iso: Int, curve: FloatArray?, turned: Int) {
            if (ended) return
            val l = light?.takeIf { it.w == img.width / 2 * 2 && it.h == img.height / 2 * 2 } ?: LongLight(img.width / 2 * 2, img.height / 2 * 2, ask.combine, ToneCurve.light(curve)).also { light = it }
            val (y, u, v) = img.planes.map { Plane(it.buffer, it.rowStride, it.pixelStride) }
            l.add(y, u, v, ms)
            turn = turned
            hand = ByHand(ms, iso, null)
            if (givenAt != 0L && System.nanoTime() - givenAt < ask.everyS * 1e9) return
            givenAt = System.nanoTime()
            // without room for a picture now the light goes on being collected
            try { picture(make(l, 1, null)) } catch (e: NoMemory) { note("no pictures in between: too little memory") }
        }

        /** The last picture, [why] it ends; smaller where the memory is short, rather than none. */
        @Synchronized fun finish(why: String) {
            val l = light ?: return
            if (ended) return
            var every = 1
            while (true) try {
                val last = make(l, every, why)
                if (every > 1) note("the picture is smaller than asked for: too little memory")
                ended = true
                picture(last)
                return
            } catch (e: NoMemory) {
                every *= 2
                if (every > 4) throw e
            }
        }

        /** Begins anew: what was added was not what the camera said. */
        @Synchronized fun restart() { light = null; elapsed = 0.0; givenAt = 0L }

        private fun make(l: LongLight, every: Int, end: String?): LongPicture = try {
            val gain = l.gain()
            val out = java.io.ByteArrayOutputStream()
            val bmp = Bitmap.createBitmap(l.picture(gain, every), l.w / every, l.h / every, Bitmap.Config.ARGB_8888)
            bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
            bmp.recycle()
            LongPicture(process(out.toByteArray(), ask.quality, shot.crop, maxSide, turn.toFloat()), l.frames, l.lightMs / 1000, hand.ms, hand.iso, gain * hand.ms / 1000, end)
        } catch (e: OutOfMemoryError) {
            throw NoMemory(e)
        } catch (e: IOException) {
            throw NoMemory(e) // from process(), which has no other reason
        }
    }

    private suspend fun longBy(way: Way, s: Collected, shouldStop: () -> Boolean) {
        val camera = s.camera
        val ch = way.lensCh
        val map = way.map ?: throw IOException("camera ${camera.id} has no sizes")
        val size = pickSize(map.getOutputSizes(ImageFormat.YUV_420_888).toList(), s.want.width, s.want.height) ?: throw IOException("camera ${camera.id} has no picture size")
        val turn = ((way.ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0) + s.rotation) % 360
        way.area = s.shot.crop?.toSensor(turn)
        val auto = s.shot.copy(exposureMs = null, iso = null)
        val points = ch.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS) ?: 0
        val curve = if (points >= 16 && ch.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)?.contains(CameraCharacteristics.TONEMAP_MODE_CONTRAST_CURVE) == true) ToneCurve.points(minOf(points, 128)) else null
        // smoothing takes faint points for noise
        val smooth = ch.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.contains(CameraCharacteristics.NOISE_REDUCTION_MODE_OFF) == true
        val edges = ch.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)?.contains(CameraCharacteristics.EDGE_MODE_OFF) == true

        val thread = HandlerThread("benchlink-long").apply { start() }
        val handler = Handler(thread.looper)
        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, HELD + 2)
        val came = java.util.concurrent.atomic.AtomicBoolean(false)
        // on the camera's thread: the newest frames until their reports are there, and the reports
        val held = ArrayDeque<android.media.Image>()
        val reports = LinkedHashMap<Long, Pair<CaptureResult, Any?>>()
        val hand = java.util.concurrent.atomic.AtomicReference<ByHand?>(null)
        /** The frames of the newest request that were exposed otherwise than it says, and how. */
        val others = java.util.concurrent.atomic.AtomicInteger()
        val other = java.util.concurrent.atomic.AtomicReference<ByHand?>(null)
        val asItIs = java.util.concurrent.atomic.AtomicBoolean(false)
        val failed = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val first = java.util.concurrent.atomic.AtomicLong(0)
        val latest = java.util.concurrent.atomic.AtomicLong(0)
        // frames whose report never came, and whether they are taken all the same
        val lone = java.util.concurrent.atomic.AtomicInteger()
        val blind = java.util.concurrent.atomic.AtomicBoolean(false)
        // the newest frame added (its time, how long it was exposed), and where it cannot have been that long
        var lastAt = 0L
        var lastMs = 0.0
        val really = java.util.concurrent.atomic.AtomicReference<Double?>(null)
        fun take(img: android.media.Image, ms: Double, iso: Int) {
            // the next frame begins only when one has ended
            val gap = (img.timestamp - lastAt) / 1e6
            if (lastAt != 0L && gap > 0 && lastMs > 60 && gap < 0.7 * lastMs) { really.compareAndSet(null, gap); return }
            s.add(img, ms, iso, curve, turn)
            lastAt = img.timestamp
            lastMs = ms
            latest.set(System.nanoTime())
            first.compareAndSet(0, latest.get())
        }
        fun look() {
            val h = hand.get()
            for (img in held.toList()) {
                val (r, tag) = reports[img.timestamp] ?: continue
                try {
                    // those of an earlier request can still be on their way
                    if (h != null && tag === h && failed.get() == null) {
                        val ms = r.exposure ?: h.ms
                        val iso = r.get(CaptureResult.SENSOR_SENSITIVITY) ?: h.iso
                        if (asItIs.get() || h.met(ms, iso)) take(img, ms, iso)
                        else { other.set(ByHand(ms, iso, null)); others.incrementAndGet() }
                    }
                } catch (e: Throwable) {
                    failed.compareAndSet(null, if (e is OutOfMemoryError) NoMemory(e) else e)
                } finally {
                    img.close()
                    held.remove(img)
                }
            }
        }
        reader.setOnImageAvailableListener({ r ->
            try {
                if (held.size == HELD) held.removeFirst().let { old ->
                    if (hand.get() != null) lone.incrementAndGet()
                    val h = hand.get()
                    try { if (blind.get() && h != null && failed.get() == null) take(old, h.ms, h.iso) } catch (e: Throwable) { failed.compareAndSet(null, if (e is OutOfMemoryError) NoMemory(e) else e) } finally { old.close() }
                }
                val img = if (hand.get() == null) r.acquireLatestImage() else r.acquireNextImage()
                if (img != null) { came.set(true); way.look(img); held.addLast(img); look() }
            } catch (e: IllegalStateException) {
                // a frame that arrives while the reader closes: not needed
            }
        }, handler)
        val follow = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(c: CameraCaptureSession, q: CaptureRequest, t: TotalCaptureResult) {
                val own = t.from(way.lens) ?: return
                for (at in setOf(t.get(CaptureResult.SENSOR_TIMESTAMP), own.get(CaptureResult.SENSOR_TIMESTAMP))) if (at != null) reports[at] = own to q.tag
                while (reports.size > 20) reports.remove(reports.keys.first())
                try { look() } catch (e: IllegalStateException) {} // the reader closed meanwhile
            }
        }
        val state = DeviceState()
        var full = false
        try {
            val device = open(camera.id, handler, state)
            way.state = state
            try {
                val session = session(device, reader.surface, handler, way) ?: throw IOException(state.error ?: "the camera did not get ready within 10 s")
                try {
                    fun request(lock: Boolean, h: ByHand?) = device.createCaptureRequest(if (h != null) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(reader.surface)
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        applyShot(this, way, camera, auto)
                        if (lock) set(CaptureRequest.CONTROL_AWB_LOCK, true)
                        if (h != null) {
                            set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                            if (curve != null) {
                                set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
                                set(CaptureRequest.TONEMAP_CURVE, android.hardware.camera2.params.TonemapCurve(curve, curve, curve))
                            }
                            if (smooth) set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
                            if (edges) set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                            // the focus as it is now: in the dark it would search all the time
                            val at = s.focusAt
                            if (auto.focusM == null && at != null && (ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f) > 0f) {
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                                set(CaptureRequest.LENS_FOCUS_DISTANCE, at)
                            }
                            expose(this, h)
                            setTag(h)
                        }
                    }.build()
                    val newest = Newest(way.lens)
                    val start = System.nanoTime()
                    session.setRepeatingRequest(request(false, null), newest, handler)
                    val changed = if (s.way != null && way.lens != null) false else reachLens(camera, way, auto, newest, came::get, once = { session.capture(request(false, null), newest, handler) }) { session.setRepeatingRequest(request(false, null), newest, handler) }
                    rest(way, newest, if (changed) System.nanoTime() else start, 1500)
                    val seen = newest.result
                    if (s.way == null) s.focusAt = seen?.get(CaptureResult.LENS_FOCUS_DISTANCE)
                    way.ready = true
                    val boost = if (Build.VERSION.SDK_INT >= 24) seen?.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100 else 100
                    /** Asks for frames of at most [longest] ms. */
                    fun begin(longest: Double) {
                        val h = s.plan ?: LongPlan.frame(s.ask.totalS * 1000, seen?.exposure ?: 30.0, (seen?.get(CaptureResult.SENSOR_SENSITIVITY) ?: 400) * boost / 100.0, way.bright ?: 128.0, camera.manual, longest, s.shot.exposureMs, s.shot.iso)
                        s.asked = h.ms
                        others.set(0)
                        lone.set(0)
                        hand.set(h)
                        session.setRepeatingRequest(request(true, h), follow, handler)
                        Log.i("benchlink.$deviceId", "camera ${camera.name}: long exposure of ${s.ask.totalS} s, frames of ${h.ms} ms at ISO ${h.iso} (${size.width}x${size.height})")
                    }
                    begin(s.longest)
                    var begun = System.nanoTime()
                    val had = s.elapsed
                    while (!shouldStop()) {
                        delay(50)
                        state.error?.let { throw IOException(it) }
                        failed.get()?.let { throw if (it is IOException) it else IOException("the frames could not be added up: $it", it) }
                        val h = hand.get()!!
                        if (first.get() != 0L && s.way == null) { s.way = way; s.plan = h }
                        really.get()?.let { ms ->
                            // it says it exposed as long as asked, but the frames come faster
                            s.note("the camera exposes for ${Math.round(ms)} ms at most, whatever it says")
                            handler.post { lastAt = 0L }
                            hand.set(null)
                            s.restart()
                            s.way = null; s.plan = null
                            s.longest = ms
                            first.set(0)
                            begin(ms)
                            begun = System.nanoTime()
                            really.set(null)
                        }
                        val whole = s.ask.totalS * 1000
                        // all the light is there; or the time is over, where the camera leaves gaps between its frames
                        if (s.lightMs >= whole - h.ms / 2) { full = true; break }
                        val since = if (first.get() == 0L) -1.0 else (System.nanoTime() - first.get()) / 1e6
                        if (since >= 0) s.elapsed = had + since
                        if (since >= 0 && System.nanoTime() - latest.get() > (20_000 + 6 * h.ms) * 1e6) throw IOException("the camera gives no more frames")
                        if (since >= whole - had - h.ms / 2) { full = true; break }
                        val waited = (System.nanoTime() - begun) / 1e6
                        // some take a while until a new exposure comes
                        val stuck = others.get() >= 5 && waited > if (still(other.get()?.ms, seen?.exposure)) 5000 + 2 * h.ms else 3000.0
                        if (since < 0 && !asItIs.get() && stuck) {
                            // it does not do what was asked: planned with what it does, then taken as it comes
                            val o = other.get()!!
                            if (s.longest > o.ms * 1.3 && h.ms > o.ms * 1.3) {
                                if (s.shot.exposureMs != null) h.warning(o.ms, o.iso)?.let(s.note)
                                s.longest = o.ms
                                begin(o.ms)
                            } else {
                                h.warning(o.ms, o.iso)?.let(s.note)
                                asItIs.set(true)
                            }
                            begun = System.nanoTime()
                        } else if (since < 0 && !blind.get() && others.get() == 0 && lone.get() >= 3 && waited > 5000 + 3 * h.ms) {
                            s.note("the camera does not say how it exposed the frames")
                            blind.set(true)
                        } else if (since < 0 && waited > 20_000 + 6 * h.ms) throw IOException("the camera gave no frames exposed for ${Math.round(h.ms)} ms")
                    }
                } finally {
                    // nothing more is added
                    hand.set(null)
                    try { session.stopRepeating() } catch (e: Exception) {}
                    // handed over before the camera closes, which has to wait for the frame it still exposes
                    if (full || s.frames > 0 && shouldStop()) s.finish("complete")
                    try { session.abortCaptures() } catch (e: Exception) {}
                    session.close()
                }
            } finally {
                device.close()
            }
        } catch (e: CameraAccessException) {
            throw IOException(state.error ?: accessText(e), e)
        } catch (e: IllegalStateException) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            throw IOException(state.error ?: "the camera stopped (${e.message})", e)
        } finally {
            if (state.started) withContext(NonCancellable) { withTimeoutOrNull(3000) { state.closed.await() } }
            handler.post { try { held.forEach { it.close() } } catch (e: Exception) {}; held.clear(); reader.close() }
            thread.quitSafely()
        }
    }

    /**
     * Every frame of [shot]'s area for the measurement engine: small YUV frames at the camera's fastest
     * steady rate (whatever this one offers at that size), each as a brightness grid and the mean colour, with the
     * frame's own exposure time. Exposure and white balance are held after the first second; the
     * light stays on throughout where [light].
     */
    @SuppressLint("MissingPermission") // checked first
    override suspend fun frames(camera: CameraInfo, rotation: Int, shot: Shot, light: Boolean, shouldStop: () -> Boolean, frame: (CamFrame) -> Unit) = io.github.angeeinstein.benchlink.core.ActivityLog.shared.track("camera") { lock.withLock {
        if (!ctx.hasPermission(Manifest.permission.CAMERA)) throw IOException("no permission to use the camera: allow it in the benchlink app")
        try {
            viaLens(camera, "frames", shot, { it.map?.getOutputSizes(ImageFormat.YUV_420_888)?.isNotEmpty() == true }, shouldStop) { way -> framesBy(way, camera, rotation, shot, light, shouldStop, frame) }
        } catch (e: IOException) {
            // stopped while it started: nothing was missed
            if (e !is Stopped && !shouldStop()) throw e
        }
    } }

    private suspend fun framesBy(way: Way, camera: CameraInfo, rotation: Int, shot: Shot, light: Boolean, shouldStop: () -> Boolean, frame: (CamFrame) -> Unit) {
        val ch = way.ch
        val map = way.map ?: throw IOException("camera ${camera.id} has no sizes")
        // small frames: enough for an area's brightness, and the fastest to read
        val size = pickSize(map.getOutputSizes(ImageFormat.YUV_420_888).toList(), 640, 480) ?: throw IOException("camera ${camera.id} has no preview size")
        val turn = ((ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0) + rotation) % 360
        val area = (shot.crop ?: Crop(0.0, 0.0, 1.0, 1.0)).toSensor(turn)
        // the fastest steady frame rate this camera has at this size (a fixed range such as 30..30 keeps the
        // frames evenly spaced); faster ranges in the list belong to high-speed video, which works differently
        val shortest = map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, size)
        val fastest = if (shortest > 0) Math.round(1e9 / shortest).toInt() else 30
        val fps = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.let { ranges ->
            ranges.filter { it.upper <= fastest }.ifEmpty { ranges.toList() }.maxWithOrNull(compareBy<android.util.Range<Int>> { it.upper }.thenBy { it.lower })
        }
        val thread = HandlerThread("benchlink-frames").apply { start() }
        val handler = Handler(thread.looper)
        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 3)
        val failed = CompletableDeferred<Throwable>()
        // frames count from when the lens is chosen: the second the exposure takes (MeasureDriver) starts then
        val chosen = java.util.concurrent.atomic.AtomicBoolean(false)
        val came = java.util.concurrent.atomic.AtomicBoolean(false)
        reader.setOnImageAvailableListener({ r ->
            try {
                val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                came.set(true)
                try {
                    way.look(img)
                    if (chosen.get() && !shouldStop()) {
                        val (grid, u, v) = gridOf(img, area)
                        frame(CamFrame(img.timestamp, grid, u, v))
                    }
                } finally {
                    img.close()
                }
            } catch (e: IllegalStateException) {
                // a frame that arrives while the reader closes: not needed
            } catch (e: Exception) {
                failed.complete(e)
            }
        }, handler)
        Log.i("benchlink.$deviceId", "camera ${camera.name}: frames for a measurement (${size.width}x${size.height}, ${fps ?: "auto"} fps${if (light) ", light on" else ""})")
        val state = DeviceState()
        try {
            val device = open(camera.id, handler, state)
            way.state = state
            try {
                val session = session(device, reader.surface, handler, way)
                    ?: throw IOException(state.error ?: "the camera did not get ready within 10 s")
                try {
                    fun request(lock: Boolean, hand: ByHand?) = device.createCaptureRequest(template(shot)).apply {
                        addTarget(reader.surface)
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        if (fps != null) set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps)
                        applyShot(this, way, camera, shot)
                        if (light || torch[camera.id] == true) torchOn(this)
                        if (lock) { set(CaptureRequest.CONTROL_AE_LOCK, true); set(CaptureRequest.CONTROL_AWB_LOCK, true) }
                        hand?.let { expose(this, it) }
                    }.build()
                    settle(session, handler, shot, camera, way, came::get, { way.ready = true; chosen.set(true) }) { lock, hand -> request(lock, hand) }
                    while (!shouldStop()) {
                        if (failed.isCompleted) throw IOException("reading the frames failed: ${failed.getCompleted().message}")
                        state.error?.let { throw IOException(it) }
                        delay(50)
                    }
                } finally {
                    try { session.stopRepeating() } catch (e: Exception) {}
                    session.close()
                }
            } finally {
                device.close()
            }
        } catch (e: CameraAccessException) {
            throw IOException(state.error ?: accessText(e), e)
        } finally {
            if (state.started) withContext(NonCancellable) { withTimeoutOrNull(3000) { state.closed.await() } }
            reader.close()
            thread.quitSafely()
            if (torch[camera.id] == true && Build.VERSION.SDK_INT >= 23) {
                try { mgr.setTorchMode(camera.id, true) } catch (e: Exception) { Log.w("benchlink.$deviceId", "camera ${camera.name}: the light could not be switched on again: $e") }
            }
        }
    }

    /**
     * Frames for measuring a flickering light: the whole height of the sensor (its rows are the clock),
     * a brief exposure by hand, brightness as it is where the camera can (a straight tone curve), every
     * frame of another length. The light is looked at first, and the exposure halved while parts of it
     * are at full brightness (a pulsed LED is much brighter than its mean).
     */
    @SuppressLint("MissingPermission") // checked first
    override suspend fun rows(camera: CameraInfo, rotation: Int, shot: Shot, count: Int): RowFrames = io.github.angeeinstein.benchlink.core.ActivityLog.shared.track("camera") { lock.withLock {
        if (!ctx.hasPermission(Manifest.permission.CAMERA)) throw IOException("no permission to use the camera: allow it in the benchlink app")
        val times = camera.manual.exposureMs ?: throw IOException("camera ${camera.name} has no exposure by hand")
        val isos = camera.manual.iso ?: throw IOException("camera ${camera.name} has no exposure by hand")
        val ch = mgr.getCameraCharacteristics(camera.id)
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: throw IOException("camera ${camera.id} has no sizes")
        val sensor = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: throw IOException("camera ${camera.id} does not tell its sensor's size")
        val shape = sensor.width().toDouble() / sensor.height()
        val size = rowSize(ch) ?: throw IOException("camera ${camera.id} has no preview size")
        val area = (shot.crop ?: Crop(0.0, 0.0, 1.0, 1.0)).toSensor(((ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0) + rotation) % 360)
        val y0 = (area.y * size.height).toInt()
        val y1 = ((area.y + area.h) * size.height).toInt().coerceAtMost(size.height)
        if (y1 - y0 < 64) throw IOException("the area is too narrow for its stripes: choose a larger one")
        val straight = ch.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)?.contains(CameraCharacteristics.TONEMAP_MODE_CONTRAST_CURVE) == true
        val smooth = ch.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.contains(CameraCharacteristics.NOISE_REDUCTION_MODE_OFF) == true
        val leastMs = maxOf(map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, size) / 1e6, 1000.0 / 30)

        val thread = HandlerThread("benchlink-rows").apply { start() }
        val handler = Handler(thread.looper)
        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 4)
        val frames = kotlinx.coroutines.channels.Channel<RowFrame>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        // the looking at the light before: those frames only go by
        val wanted = java.util.concurrent.atomic.AtomicBoolean(false)
        reader.setOnImageAvailableListener({ r ->
            try {
                val img = r.acquireNextImage() ?: return@setOnImageAvailableListener
                try { if (wanted.get()) frames.trySend(rowsOf(img, area, y0, y1, straight)) } finally { img.close() }
            } catch (e: IllegalStateException) {
                // a frame that arrives while the reader closes: not needed
            }
        }, handler)
        val state = DeviceState()
        try {
            val device = open(camera.id, handler, state)
            try {
                val session = withTimeoutOrNull(10_000) { session(device, listOf(reader.surface), handler) }
                    ?: throw IOException(state.error ?: "the camera did not get ready within 10 s")
                try {
                    fun request(hand: ByHand?, frameMs: Double) = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                        addTarget(reader.surface)
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        if (torch[camera.id] == true) torchOn(this)
                        if (hand != null) {
                            set(CaptureRequest.CONTROL_AWB_LOCK, true)
                            set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                            if (straight) {
                                val line = floatArrayOf(0f, 0f, 1f, 1f)
                                set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
                                set(CaptureRequest.TONEMAP_CURVE, android.hardware.camera2.params.TonemapCurve(line, line, line))
                            }
                            if (smooth) set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
                            expose(this, hand)
                            set(CaptureRequest.SENSOR_FRAME_DURATION, (maxOf(frameMs, hand.ms) * 1e6).toLong())
                        }
                    }.build()
                    val newest = Newest()
                    session.setRepeatingRequest(request(null, 0.0), newest, handler)
                    delay(1000)
                    // the brightness (ms x ISO) the camera chose by itself; half of it leaves room for the pulses
                    val seen = newest.result
                    val chosen = (seen?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 10_000_000L) / 1e6 * (seen?.get(CaptureResult.SENSOR_SENSITIVITY) ?: 100)
                    val ms = (shot.exposureMs ?: maxOf(0.1, minOf(2.0, chosen / isos.last / 4))).coerceIn(times)
                    var hand = ByHand(ms, (chosen / 2 / ms).toLong().coerceIn(isos.first.toLong(), isos.last.toLong()).toInt(), null)

                    var again = false // whether this camera keeps to an exposure by hand only in repeated requests
                    /** [n] frames as [hand] says; those that did not come, or were exposed otherwise, are left out. */
                    suspend fun burst(n: Int): Pair<List<RowFrame>, CaptureResult?> {
                        val by = hand
                        val done = CompletableDeferred<Unit>()
                        val last = Newest()
                        val right = java.util.concurrent.ConcurrentHashMap<Long, Boolean>()
                        while (frames.tryReceive().isSuccess) {} // none of an earlier burst
                        wanted.set(true)
                        val follow = object : CameraCaptureSession.CaptureCallback() {
                            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, t: TotalCaptureResult) {
                                val ok = by.met(t.exposure, t.get(CaptureResult.SENSOR_SENSITIVITY))
                                if (ok || last.result == null) last.result = t
                                t.get(CaptureResult.SENSOR_TIMESTAMP)?.let { right[it] = ok }
                            }
                            override fun onCaptureSequenceCompleted(s: CameraCaptureSession, id: Int, frame: Long) { done.complete(Unit) }
                            override fun onCaptureSequenceAborted(s: CameraCaptureSession, id: Int) { done.complete(Unit) }
                        }
                        val requests = List(n) { request(hand, Flicker.frameMs(it, leastMs)) }
                        if (again) session.setRepeatingBurst(requests, follow, handler) else session.captureBurst(requests, follow, handler)
                        val out = ArrayList<RowFrame>()
                        fun good() = out.filter { right[it.tNanos] != false }
                        val until = System.nanoTime() + 8_000_000_000L
                        while (if (again) out.count { right[it.tNanos] == true } < n && System.nanoTime() < until else out.size < n) {
                            state.error?.let { throw IOException(it) }
                            // the last frames may still be on their way when the camera is done
                            out += withTimeoutOrNull(if (done.isCompleted) 300 else 1500) { frames.receive() } ?: if (done.isCompleted) break else continue
                        }
                        if (again) session.stopRepeating()
                        withTimeoutOrNull(1500) { done.await() }
                        wanted.set(false)
                        return good().take(n) to last.result
                    }

                    session.stopRepeating()
                    // frames still on their way have the automatic exposure
                    delay(300)
                    for (i in 0 until 7) {
                        var look = burst(3).first
                        if (look.isEmpty() && !again) { again = true; look = burst(3).first }
                        if (look.isEmpty()) throw IOException("this camera does not keep to an exposure by hand, so it cannot measure flicker")
                        val cut = look.lastOrNull()?.clipped ?: break
                        if (cut < 0.005f) break
                        val iso = hand.iso / 2
                        hand = if (iso >= isos.first) hand.copy(iso = iso) else if (shot.exposureMs == null && hand.ms / 2 >= times.start) hand.copy(ms = hand.ms / 2) else break
                    }
                    val (got, told) = burst(count)
                    // some cameras tell it without announcing it, others not at all: then a calibration does
                    val skew = told?.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW)?.takeIf { it > 0 }
                    val kept = if (skew == null) Settings.rowTime(ctx, rowKey(camera, size)) else null
                    // a picture wider than the sensor leaves out rows at its top and bottom
                    val shown = minOf(1.0, shape / (size.width.toDouble() / size.height))
                    Log.i("benchlink.$deviceId", "camera ${camera.name}: ${got.size} frames of rows (${size.width}x${size.height}, ${hand.ms} ms, ISO ${hand.iso}, rows in ${skew?.let { "${it / 1e6} ms" } ?: "a time it does not tell"})")
                    RowFrames(got, skew?.let { it / 1e9 * shown / size.height } ?: kept, told?.exposure ?: hand.ms, told?.get(CaptureResult.SENSOR_SENSITIVITY) ?: hand.iso, straight, kept != null)
                } finally {
                    session.close()
                }
            } finally {
                device.close()
            }
        } catch (e: CameraAccessException) {
            throw IOException(state.error ?: accessText(e), e)
        } catch (e: IllegalStateException) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            throw IOException(state.error ?: "the camera stopped while measuring (${e.message})", e)
        } finally {
            if (state.started) withContext(NonCancellable) { withTimeoutOrNull(3000) { state.closed.await() } }
            reader.close()
            thread.quitSafely()
            if (torch[camera.id] == true && Build.VERSION.SDK_INT >= 23) {
                try { mgr.setTorchMode(camera.id, true) } catch (e: Exception) { Log.w("benchlink.$deviceId", "camera ${camera.name}: the light could not be switched on again: $e") }
            }
        }
    } }

    /** The size of the frames for [rows]: the sensor's own shape shows all of its rows. */
    private fun rowSize(ch: CameraCharacteristics): Size? {
        val sensor = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return null
        val shape = sensor.width().toDouble() / sensor.height()
        val sizes = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.YUV_420_888)?.filter { it.width <= 2100 && it.height <= 1600 }.orEmpty()
        return sizes.filter { kotlin.math.abs(it.width.toDouble() / it.height / shape - 1) < 0.02 }.maxByOrNull { it.height } ?: sizes.maxByOrNull { it.height }
    }

    private fun rowKey(camera: CameraInfo, size: Size) = "${camera.id}:${size.width}x${size.height}"

    private fun rowKey(camera: CameraInfo): String? = try { rowSize(mgr.getCameraCharacteristics(camera.id))?.let { rowKey(camera, it) } } catch (e: Exception) { null }

    override fun keepRowTime(camera: CameraInfo, lineS: Double) = Settings.setRowTime(ctx, rowKey(camera) ?: throw IOException("camera ${camera.name} is not there"), lineS)

    override fun hasRowTime(camera: CameraInfo): Boolean = rowKey(camera)?.let { Settings.rowTime(ctx, it) } != null

    /**
     * Films with the phone's video encoder. High-speed video goes through a session of its own kind, where
     * the camera itself sets focus and exposure; at normal rates everything works as for a picture.
     */
    @SuppressLint("MissingPermission") // checked first
    override suspend fun video(camera: CameraInfo, rotation: Int, shot: Shot, mode: VideoMode, seconds: Double, light: Boolean, file: java.io.File, shouldStop: () -> Boolean): VideoTaken = io.github.angeeinstein.benchlink.core.ActivityLog.shared.track("camera") { lock.withLock {
        if (!ctx.hasPermission(Manifest.permission.CAMERA)) throw IOException("no permission to use the camera: allow it in the benchlink app")
        viaLens(camera, "video", shot, { films(it, mode) }, shouldStop) { way ->
            videoBy(way, camera, rotation, shot, mode, seconds, light, file, shouldStop)
        }
    } }

    private suspend fun videoBy(way: Way, camera: CameraInfo, rotation: Int, shot: Shot, mode: VideoMode, seconds: Double, light: Boolean, file: java.io.File, shouldStop: () -> Boolean): VideoTaken {
        val ch = way.ch
        val turn = ((ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0) + rotation) % 360
        val writer = VideoWriter(mode, turn, file)
        val thread = HandlerThread("benchlink-video").apply { start() }
        val handler = Handler(thread.looper)
        // the steady rate itself, else the nearest range that reaches it
        val fps = if (mode.highSpeed) android.util.Range(mode.fps, mode.fps)
        else ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.filter { it.upper == mode.fps }?.maxByOrNull { it.lower }
        Log.i("benchlink.$deviceId", "camera ${camera.name}: filming $seconds s (${mode.w}x${mode.h}, ${mode.fps} fps${if (mode.highSpeed) ", high speed" else ""}${if (light) ", light on" else ""})")
        val state = DeviceState()
        try {
            val device = open(camera.id, handler, state)
            way.state = state
            try {
                val session = withTimeoutOrNull(10_000) { if (mode.highSpeed) fastSession(device, writer.surface, handler) else session(device, writer.surface, handler, way) }
                    ?: throw IOException(state.error ?: "the camera did not get ready within 10 s")
                try {
                    fun request(lock: Boolean, hand: ByHand?) = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                        addTarget(writer.surface)
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        if (fps != null) set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps)
                        applyShot(this, way, camera, shot)
                        if (light || torch[camera.id] == true) torchOn(this)
                        if (lock) { set(CaptureRequest.CONTROL_AE_LOCK, true); set(CaptureRequest.CONTROL_AWB_LOCK, true) }
                        hand?.let { expose(this, it) }
                    }.build()
                    if (mode.highSpeed && Build.VERSION.SDK_INT >= 23) {
                        val fast = session as android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
                        fast.setRepeatingBurst(fast.createHighSpeedRequestList(request(false, null)), null, handler)
                        delay(1000) // exposure, white balance and focus settle
                    } else settle(session, handler, shot, camera, way, { true }) { lock, hand -> request(lock, hand) }
                    writer.begin(seconds)
                    var seen = 0
                    var since = System.nanoTime()
                    while (!writer.full && !shouldStop()) {
                        state.error?.let { throw IOException(it) }
                        writer.error?.let { throw IOException("the video could not be written: ${it.message}", it) }
                        if (writer.frames != seen) { seen = writer.frames; since = System.nanoTime(); way.ready = true }
                        else if (System.nanoTime() - since > 5_000_000_000L) throw IOException("the camera delivered no frames for the video at this size and rate")
                        delay(20)
                    }
                    try { session.stopRepeating() } catch (e: Exception) {}
                } finally {
                    session.close()
                }
            } finally {
                device.close()
            }
            val times = writer.finish()
            // the frames went straight into the video: looked at afterwards
            if (way.lens != null && tuning.blurBelow > 0) try {
                way.sharp = videoFrames(file, times, listOf(times.size / 2), null, 640).firstOrNull()?.let(::sharpnessOf)
                if (blurred(way)) way.note = "the video is blurred, though the lens said it is sharp: give focus_m, or more light"
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w("benchlink.$deviceId", "the video's sharpness is not known: $e")
            }
            val lens = buildJsonObject { gotBy(camera, way, way.seen?.let { lensUsed(it, camera) }) }.takeIf { it.isNotEmpty() }
            return if (turn % 180 == 0) VideoTaken(times, mode.w, mode.h, lens) else VideoTaken(times, mode.h, mode.w, lens)
        } catch (e: CameraAccessException) {
            throw IOException(state.error ?: accessText(e), e)
        } finally {
            if (state.started) withContext(NonCancellable) { withTimeoutOrNull(3000) { state.closed.await() } }
            writer.close()
            thread.quitSafely()
            if (torch[camera.id] == true && Build.VERSION.SDK_INT >= 23) {
                try { mgr.setTorchMode(camera.id, true) } catch (e: Exception) { Log.w("benchlink.$deviceId", "camera ${camera.name}: the light could not be switched on again: $e") }
            }
        }
    }

    @Suppress("DEPRECATION") // as session(): the form Android 6 has
    private suspend fun fastSession(device: CameraDevice, surface: Surface, handler: Handler): CameraCaptureSession {
        if (Build.VERSION.SDK_INT < 23) throw IOException("high-speed video needs Android 6")
        return suspendCancellableCoroutine { cont ->
            device.createConstrainedHighSpeedCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (cont.isActive) cont.resume(s) { s.close() } else s.close()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (cont.isActive) cont.resumeWithException(IOException("the camera refused this high-speed video"))
                }
            }, handler)
        }
    }

    override fun videoFrames(file: java.io.File, timesS: DoubleArray, n: List<Int>, crop: Crop?, maxSide: Int): List<ByteArray> {
        val turn = android.media.MediaMetadataRetriever().let { r ->
            try { r.setDataSource(file.path); r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toFloatOrNull() ?: 0f } finally { r.release() }
        }
        return VideoReader.frames(file, timesS, n) { img -> process(frameJpeg(img), 88, crop, maxSide, turn) }
    }

    /** The mean brightness of the rows [y0] until [y1] within [area]; [straight]: the values are brightness already, else about its 2.2nd root. */
    private fun rowsOf(img: android.media.Image, area: Crop, y0: Int, y1: Int, straight: Boolean): RowFrame {
        val p = img.planes[0]
        val buf = p.buffer
        val x0 = area.x * img.width
        val w = area.w * img.width
        val at = IntArray(ROW_POINTS) { (x0 + (it + 0.5) * w / ROW_POINTS).toInt().coerceIn(0, img.width - 1) * p.pixelStride }
        var full = 0
        val rows = FloatArray(y1 - y0) { r ->
            var sum = 0f
            val start = (y0 + r) * p.rowStride
            for (x in at) {
                val v = buf.get(start + x).toInt() and 0xff
                if (v >= 250) full++
                sum += if (straight) v / 255f else BRIGHTNESS[v]
            }
            sum / ROW_POINTS
        }
        return RowFrame(img.timestamp, rows, full.toFloat() / (rows.size * ROW_POINTS))
    }

    /** A second for exposure and white balance to settle, then they are held, or set by hand; the frames go on. */
    private suspend fun settle(session: CameraCaptureSession, handler: Handler, shot: Shot, camera: CameraInfo, way: Way, came: () -> Boolean, onLens: () -> Unit = {}, request: (lock: Boolean, hand: ByHand?) -> CaptureRequest) {
        lastExposed = null
        val newest = Newest(way.lens)
        // all of it by hand: from the first frame on
        val given = if (shot.exposureMs != null && shot.iso != null) byHand(shot, camera, null) else null
        session.setRepeatingRequest(request(false, given), newest, handler)
        reachLens(camera, way, shot, newest, came, given?.ms ?: 0.0, { session.capture(request(false, given), newest, handler) }) { session.setRepeatingRequest(request(false, given), newest, handler) }
        onLens()
        // the frames already on their way when an exposure by hand is set still have the old one
        val after = if (shot.byHand && given == null) 300L else 0L
        way.pause(1000 - after)
        val hand = given ?: byHand(shot, camera, newest.result)
        way.seen = newest.result
        val then = Newest(way.lens)
        session.setRepeatingRequest(request(true, hand), if (shot.byHand) then else null, handler)
        delay(after)
        if (hand != null) (then.result ?: newest.result.takeIf { given != null })?.let { lastExposed = exposedAs(it, hand, camera, way) }
    }

    /** The brightness grid of [area] (sensor frame) and its mean colour (U, V around 0) from a YUV frame. */
    private fun gridOf(img: android.media.Image, area: Crop): Triple<FloatArray, Float, Float> {
        val y = img.planes[0]; val up = img.planes[1]; val vp = img.planes[2]
        val buf = y.buffer
        val grid = FloatArray(GRID_W * GRID_H)
        val x0 = area.x * img.width; val y0 = area.y * img.height
        val cw = area.w * img.width / GRID_W; val chh = area.h * img.height / GRID_H
        var us = 0L; var vs = 0L; var cn = 0
        for (gy in 0 until GRID_H) for (gx in 0 until GRID_W) {
            var sum = 0
            var n = 0
            for ((dx, dy) in SAMPLES) {
                val px = (x0 + (gx + 0.5 + dx) * cw).toInt().coerceIn(0, img.width - 1)
                val py = (y0 + (gy + 0.5 + dy) * chh).toInt().coerceIn(0, img.height - 1)
                val i = py * y.rowStride + px * y.pixelStride
                if (i < buf.limit()) { sum += buf.get(i).toInt() and 0xff; n++ }
            }
            grid[gy * GRID_W + gx] = if (n == 0) 0f else sum / (255f * n)
            // the colour planes have half the resolution
            val cx = ((x0 + (gx + 0.5) * cw).toInt() / 2).coerceIn(0, img.width / 2 - 1)
            val cy = ((y0 + (gy + 0.5) * chh).toInt() / 2).coerceIn(0, img.height / 2 - 1)
            val ui = cy * up.rowStride + cx * up.pixelStride
            val vi = cy * vp.rowStride + cx * vp.pixelStride
            if (ui < up.buffer.limit() && vi < vp.buffer.limit()) {
                us += (up.buffer.get(ui).toInt() and 0xff) - 128
                vs += (vp.buffer.get(vi).toInt() and 0xff) - 128
                cn++
            }
        }
        return Triple(grid, if (cn == 0) 0f else us / (255f * cn), if (cn == 0) 0f else vs / (255f * cn))
    }

    /** A camera's or video's frame (YUV) as a JPEG, as the sensor sees it (not turned yet). */
    internal fun frameJpeg(img: android.media.Image, quality: Int = 90): ByteArray {
        // a video decoder's frame may have more lines than the picture (1088 for 1080)
        val part = img.cropRect
        val x0 = part.left / 2 * 2
        val y0 = part.top / 2 * 2
        val w = part.width() / 2 * 2
        val h = part.height() / 2 * 2
        val nv21 = ByteArray(w * h * 3 / 2)
        val (y, u, v) = Triple(img.planes[0], img.planes[1], img.planes[2])
        var o = 0
        for (r in 0 until h) for (c in 0 until w) nv21[o++] = y.buffer.get((y0 + r) * y.rowStride + (x0 + c) * y.pixelStride)
        for (r in 0 until h / 2) for (c in 0 until w / 2) {
            nv21[o++] = v.buffer.get((y0 / 2 + r) * v.rowStride + (x0 / 2 + c) * v.pixelStride)
            nv21[o++] = u.buffer.get((y0 / 2 + r) * u.rowStride + (x0 / 2 + c) * u.pixelStride)
        }
        val out = java.io.ByteArrayOutputStream()
        android.graphics.YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(android.graphics.Rect(0, 0, w, h), quality, out)
        return out.toByteArray()
    }

    @SuppressLint("MissingPermission")
    internal suspend fun open(id: String, handler: Handler, state: DeviceState): CameraDevice = suspendCancellableCoroutine { cont ->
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

    /** A session with one stream, from the camera or (as [way] says) from one of its lenses; null: it did not get ready in time. */
    private suspend fun session(device: CameraDevice, surface: Surface, handler: Handler, way: Way): CameraCaptureSession? {
        val lens = way.lens ?: return withTimeoutOrNull(10_000) { session(device, listOf(surface), handler) }
        return if (Build.VERSION.SDK_INT < 28) null else withTimeoutOrNull(4_000) { lensSession(device, surface, lens, handler) }
    }

    @TargetApi(28)
    private suspend fun lensSession(device: CameraDevice, surface: Surface, lens: String, handler: Handler): CameraCaptureSession = suspendCancellableCoroutine { cont ->
        val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(OutputConfiguration(surface).apply { setPhysicalCameraId(lens) }), { handler.post(it) }, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (cont.isActive) cont.resume(s) { s.close() } else s.close()
            }

            override fun onConfigureFailed(s: CameraCaptureSession) {
                if (cont.isActive) cont.resumeWithException(IOException("the phone refused it"))
            }
        })
        // some phones cannot tell beforehand: then it is tried
        val can = Build.VERSION.SDK_INT < 29 || try { device.isSessionConfigurationSupported(config) } catch (e: UnsupportedOperationException) { true }
        if (can) device.createCaptureSession(config) else cont.resumeWithException(IOException("the phone does not offer it"))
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
        private const val GRID_W = 32
        private const val GRID_H = 24
        private val SAMPLES = listOf(0.0 to 0.0, -0.25 to -0.25, 0.25 to 0.25, -0.25 to 0.25, 0.25 to -0.25)

        /** How many pixels of a row are looked at for its brightness. */
        private const val ROW_POINTS = 64
        /** Pixel values as brightness, for cameras that brighten dark parts for the eye. */
        private val BRIGHTNESS = FloatArray(256) { Math.pow(it / 255.0, 2.2).toFloat() }

        /** One picture at a time on the whole phone (the agent and the app's test picture). */
        internal val lock = Mutex()

        /** Lights switched on with set_light, by Android camera id (kept on across pictures). */
        internal val torch = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

        /** REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO (its constant came with Android 6). */
        private const val REQUEST_HIGH_SPEED = 9

        /** Android's fixed white balances, by the names capture has for them. */
        private val BALANCES = linkedMapOf(
            "incandescent" to CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT,
            "warm_fluorescent" to CaptureRequest.CONTROL_AWB_MODE_WARM_FLUORESCENT,
            "fluorescent" to CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT,
            "daylight" to CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT,
            "cloudy" to CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT,
            "shade" to CaptureRequest.CONTROL_AWB_MODE_SHADE,
            "twilight" to CaptureRequest.CONTROL_AWB_MODE_TWILIGHT,
        )

        /** What this camera lets one set by hand, as it reports itself. */
        private fun manual(ch: CameraCharacteristics): CameraManual {
            val sensor = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true
            val times = ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE).takeIf { sensor }
            val isos = ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE).takeIf { sensor }
            val modes = ch.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.toSet().orEmpty()
            return CameraManual(times?.let { it.lower / 1e6..it.upper / 1e6 }, isos?.let { it.lower..it.upper }, BALANCES.filterValues { it in modes }.keys.toList(),
                rowTime = CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW in ch.availableCaptureResultKeys, tryMs = LongPlan.LONGEST_MS)
        }

        /** How this camera films: Android's steady frame rates for apps, and its high-speed video where the phone gives it to apps. */
        private fun videoModes(ch: CameraCharacteristics): List<VideoMode> {
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return emptyList()
            val ranges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.filter { it.upper in 15..1000 }.orEmpty()
            val rates = ranges.filter { it.lower == it.upper }.map { it.upper }.ifEmpty { listOfNotNull(ranges.maxOfOrNull { it.upper }) }.distinct()
            val sizes = map.getOutputSizes(android.media.MediaCodec::class.java)?.filter { maxOf(it.width, it.height) <= 1920 && minOf(it.width, it.height) >= 240 }.orEmpty()
            val out = ArrayList<VideoMode>()
            for (fps in rates) for ((_, same) in sizes.groupBy { minOf(it.width, it.height) }) {
                val s = same.maxByOrNull { it.width.toLong() * it.height }!!
                val least = map.getOutputMinFrameDuration(android.media.MediaCodec::class.java, s)
                if (if (least > 0) least <= 1.02e9 / fps else fps <= 30) out += VideoMode(s.width, s.height, fps)
            }
            if (Build.VERSION.SDK_INT >= 23 && ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.contains(REQUEST_HIGH_SPEED) == true) {
                for (s in map.highSpeedVideoSizes) for (r in try { map.getHighSpeedVideoFpsRangesFor(s) } catch (e: IllegalArgumentException) { emptyArray() }) {
                    val m = VideoMode(s.width, s.height, r.upper, highSpeed = true)
                    // a steady rate is for filming, a range for a preview beside it
                    if (r.lower == r.upper && out.none { it.fps == m.fps && it.lines == m.lines }) out += m
                }
            }
            return out
        }

        /** Shared by all of the app's cameras: a lens found once is known. */
        private val lenses = LensSearch()
        private val direct = DirectLens { tuning.pauseMs }
        /** Until when (ms) a telephoto camera's own pictures are taken as they are, blurred or not: by zoom they were no sharper. */
        private val plain = java.util.concurrent.ConcurrentHashMap<String, Long>()
        /** The limits a telephoto lens is used with (camera_tuning changes them for a while). */
        private val limits = TuningFor { android.os.SystemClock.elapsedRealtime() }
        private val tuning get() = limits.now

        /** This report as [lens] itself gives it (null: the camera's). */
        @Suppress("DEPRECATION") // its successor came with Android 12
        private fun TotalCaptureResult.from(lens: String?): CaptureResult? = if (lens == null) this else if (Build.VERSION.SDK_INT >= 28) physicalCameraResults[lens] else null
        private val CameraInfo.key get() = "$id:$name"

        /** Android's id of the lens a telephoto camera stands for. */
        private val CameraInfo.lensId: String? get() = (details["lens_id"] as? JsonPrimitive)?.content

        private fun lens(id: String, ch: CameraCharacteristics): Lens? {
            val f = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
            val s = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
            return Lens(id, f.toDouble(), s.width.toDouble(), s.height.toDouble())
        }

        /**
         * The telephoto lenses behind the camera [c], as cameras of their own: Android gives apps many phones'
         * further lenses only through the main camera, by its zoom (from Android 11 on). High-speed video and
         * the time per row are the main lens's, so those are not offered.
         */
        private fun telephoto(mgr: CameraManager, c: CameraInfo, ch: CameraCharacteristics, listed: Set<String>): List<CameraInfo> {
            if (Build.VERSION.SDK_INT < 30) return emptyList()
            val most = ch.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.upper ?: return emptyList()
            val main = lens(c.id, ch) ?: return emptyList()
            val lenses = ch.physicalCameraIds.mapNotNull { id -> try { lens(id, mgr.getCameraCharacteristics(id)) } catch (e: Exception) { null } }
            return Telephoto.of(main, lenses, listed, most.toDouble()).map { t ->
                CameraInfo(c.id, "${c.name}_${t.label}", buildJsonObject {
                    for ((k, v) in c.details) put(k, v)
                    put("focal_length_mm", JsonArray(listOf(JsonPrimitive(t.lens.focalMm.toFloat()))))
                    put("lens_id", t.lens.id)
                    put("telephoto", t.zoom)
                }, c.manual.copy(rowTime = false), c.video.filter { !it.highSpeed }, t.zoom)
            }
        }

        /** Every camera, then the telephoto lenses behind them. */
        fun list(ctx: Context): List<CameraInfo> {
            val mgr = ctx.service<CameraManager>(Context.CAMERA_SERVICE) ?: return emptyList()
            val ids = try {
                mgr.cameraIdList.toList()
            } catch (e: Exception) {
                return emptyList()
            }
            val count = HashMap<String, Int>()
            val teles = ArrayList<CameraInfo>()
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
                }, manual(ch), videoModes(ch)).also { teles += telephoto(mgr, it, ch, ids.toSet()) }
            } + teles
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

        internal fun accessText(e: CameraAccessException) = when (e.reason) {
            CameraAccessException.CAMERA_DISABLED -> "the camera is disabled on this phone (a device policy, or Android 11+ while the app was not opened since the start: open the benchlink app once)"
            CameraAccessException.CAMERA_IN_USE, CameraAccessException.MAX_CAMERAS_IN_USE -> "the camera is in use by another app"
            CameraAccessException.CAMERA_DISCONNECTED -> "the camera service is not available (it may be restarting): ${e.message}"
            else -> "the camera is not available: ${e.message}"
        }
    }
}
