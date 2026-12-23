package io.github.angeeinstein.benchlink.app

import android.Manifest
import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import io.github.angeeinstein.benchlink.core.CameraInfo
import io.github.angeeinstein.benchlink.core.CameraPlan
import io.github.angeeinstein.benchlink.core.CameraSettings
import io.github.angeeinstein.benchlink.core.LabResult
import io.github.angeeinstein.benchlink.core.Log
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/** Android's camera settings by their names, with values from JSON. For testing (core/CameraLab.kt). */
internal object CameraKeys {
    /** The settings Android itself knows, with the type of each: a camera only tells its settings' names. */
    private val types: Map<String, java.lang.reflect.Type> by lazy {
        CaptureRequest::class.java.fields.filter { it.type == CaptureRequest.Key::class.java }.mapNotNull { f ->
            val type = (f.genericType as? java.lang.reflect.ParameterizedType)?.actualTypeArguments?.firstOrNull() ?: return@mapNotNull null
            (f.get(null) as? CaptureRequest.Key<*>)?.let { it.name to type }
        }.toMap()
    }

    private fun key(ch: CameraCharacteristics, name: String, lens: Boolean): CaptureRequest.Key<*> {
        val keys: List<CaptureRequest.Key<*>> = if (!lens) ch.availableCaptureRequestKeys else if (Build.VERSION.SDK_INT >= 28) ch.availablePhysicalCameraRequestKeys.orEmpty() else emptyList()
        return keys.firstOrNull { it.name == name } ?: throw IllegalArgumentException("this camera has no setting '$name'" + if (lens) " for a lens itself (it has: ${keys.joinToString(", ") { it.name }.ifEmpty { "none" }})" else "")
    }

    fun check(ch: CameraCharacteristics, name: String, v: JsonElement) {
        CameraSettings.check(name, v, maker = true) // whether the maker's own are allowed the driver knows
        require(values(ch, key(ch, name, false), v).isNotEmpty()) { "$name: $v does not fit" }
    }

    fun set(b: CaptureRequest.Builder, ch: CameraCharacteristics, name: String, v: JsonElement, lens: String? = null) {
        CameraSettings.check(name, v, maker = true) // whether the maker's own are allowed the driver knows
        @Suppress("UNCHECKED_CAST")
        val k = key(ch, name, lens != null) as CaptureRequest.Key<Any>
        for (x in values(ch, k, v)) try {
            if (lens == null) b.set(k, x) else if (Build.VERSION.SDK_INT >= 28) b.setPhysicalCameraKey(k, x, lens)
            return
        } catch (e: RuntimeException) {
            // another type, for a setting only the maker knows
        }
        throw IllegalArgumentException("$name: $v does not fit")
    }

    /** What [v] can mean for [k]: one value where Android knows the setting, else one after the other to try. */
    private fun values(ch: CameraCharacteristics, k: CaptureRequest.Key<*>, v: JsonElement): List<Any> {
        types[k.name]?.let { t -> return listOfNotNull(value(ch, t, v)) }
        val n = numbers(v) ?: return emptyList()
        val whole = n.all { it == Math.rint(it) }
        val one = if (n.size != 1 || v is JsonArray) emptyList() else if (whole) listOf(n[0].toInt(), n[0].toInt().toByte(), n[0].toFloat(), n[0].toLong()) else listOf(n[0].toFloat(), n[0])
        val ints = if (whole) listOf(IntArray(n.size) { n[it].toInt() }, ByteArray(n.size) { n[it].toInt().toByte() }, LongArray(n.size) { n[it].toLong() }) else emptyList()
        return one + ints + listOf(FloatArray(n.size) { n[it].toFloat() }, n.toDoubleArray())
    }

    private fun numbers(v: JsonElement): List<Double>? = when (v) {
        is JsonPrimitive -> (if (v.isString) null else v.doubleOrNull ?: v.booleanOrNull?.let { if (it) 1.0 else 0.0 })?.let { listOf(it) }
        is JsonArray -> v.map { (it as? JsonPrimitive)?.takeIf { p -> !p.isString }?.doubleOrNull ?: return null }
        else -> null
    }

    private fun value(ch: CameraCharacteristics, t: java.lang.reflect.Type, v: JsonElement): Any? {
        val name = t.toString()
        if (name.contains("MeteringRectangle")) {
            val list = (v as? JsonArray)?.let { if (it.firstOrNull() is JsonArray) it.toList() else listOf(it) } ?: return null
            return Array(list.size) { i ->
                val n = numbers(list[i])?.takeIf { it.size == 4 || it.size == 5 } ?: return null
                val r = area(ch, n) ?: return null
                MeteringRectangle(r, (n.getOrNull(4) ?: MeteringRectangle.METERING_WEIGHT_MAX.toDouble()).toInt().coerceIn(0, MeteringRectangle.METERING_WEIGHT_MAX))
            }
        }
        val n = numbers(v) ?: return null
        val a = n.singleOrNull()
        return when {
            name.endsWith("Rect") -> if (n.size == 4) area(ch, n) else null
            name.contains("Range") -> if (n.size == 2 && n[0] <= n[1]) (if (name.contains("Float")) Range(n[0].toFloat(), n[1].toFloat()) else Range(n[0].toInt(), n[1].toInt())) else null
            name.endsWith("util.Size") -> if (n.size == 2) Size(n[0].toInt(), n[1].toInt()) else null
            t == java.lang.Integer::class.java -> a?.toInt()
            t == java.lang.Long::class.java -> a?.toLong()
            t == java.lang.Float::class.java -> a?.toFloat()
            t == java.lang.Double::class.java -> a
            t == java.lang.Byte::class.java -> a?.toInt()?.toByte()
            t == java.lang.Boolean::class.java -> a?.let { it != 0.0 }
            t == IntArray::class.java -> IntArray(n.size) { n[it].toInt() }
            t == FloatArray::class.java -> FloatArray(n.size) { n[it].toFloat() }
            else -> null
        }
    }

    /** [x, y, w, h] on the sensor: in its pixels, or fractions of it. */
    private fun area(ch: CameraCharacteristics, n: List<Double>): Rect? {
        val all = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return null
        if (n.take(4).any { it < 0 }) return null
        val part = n.take(4).all { it <= 1 }
        val (fx, fy) = if (part) all.width().toDouble() to all.height().toDouble() else 1.0 to 1.0
        return Rect((n[0] * fx).toInt(), (n[1] * fy).toInt(), ((n[0] + n[2]) * fx).toInt(), ((n[1] + n[3]) * fy).toInt())
    }

    /** Any value the camera reports, as JSON; long lists only by their length. */
    fun json(v: Any?): JsonElement = when (v) {
        null -> JsonNull
        is Float -> if (v.isFinite()) JsonPrimitive(v.toString().toDouble()) else JsonPrimitive(v.toString())
        is Double -> if (v.isFinite()) JsonPrimitive(v) else JsonPrimitive(v.toString())
        is Number -> JsonPrimitive(v)
        is Boolean -> JsonPrimitive(v)
        is Range<*> -> JsonArray(listOf(json(v.lower), json(v.upper)))
        is MeteringRectangle -> JsonArray(listOf(v.x, v.y, v.width, v.height, v.meteringWeight).map { JsonPrimitive(it) })
        is Rect -> JsonArray(listOf(v.left, v.top, v.width(), v.height()).map { JsonPrimitive(it) })
        is Collection<*> -> if (v.size > MOST) JsonPrimitive("${v.size} values") else JsonArray(v.map(::json))
        else -> if (v.javaClass.isArray) {
            val n = java.lang.reflect.Array.getLength(v)
            if (n > MOST) JsonPrimitive("$n values") else JsonArray((0 until n).map { json(java.lang.reflect.Array.get(v, it)) })
        } else JsonPrimitive(v.toString().take(200))
    }

    private const val MOST = 48
}

/** Runs a [CameraPlan] on the phone's camera: one session, its settings step by step, with what the camera reported on the way. */
internal class PhoneLab(private val cam: PhoneCamera) {
    /** One stream of pictures: from [lens], or (empty) from the camera as a whole. */
    private inner class Stream(val lens: String, val reader: ImageReader, val turn: Int) {
        @Volatile var frames = 0
        @Volatile var sharp: Double? = null
        @Volatile var wanted: CompletableDeferred<Pair<ByteArray, Double>>? = null
        private var looked = 0L

        fun take(r: ImageReader) {
            val img = try { r.acquireLatestImage() } catch (e: IllegalStateException) { null } ?: return
            try {
                frames++
                val want = wanted
                val now = System.nanoTime()
                if (want == null && now - looked < 150_000_000L) return
                looked = now
                val s = cam.sharpnessOf(img).value
                sharp = s
                note(lens, "sharpness", JsonPrimitive(Math.round(s * 100) / 100.0))
                if (want != null) { want.complete(cam.frameJpeg(img) to s); wanted = null }
            } catch (e: Throwable) { // also too little memory: nothing may leave the camera's thread
                Log.w("benchlink.${cam.deviceId}", "camera test: a frame could not be used: $e")
                wanted?.completeExceptionally(IOException("the frame could not be used: $e"))
                wanted = null
            } finally {
                img.close()
            }
        }
    }

    private val t0 = System.nanoTime()
    private fun ms() = (System.nanoTime() - t0) / 1_000_000
    private val rows = ArrayList<JsonElement>()
    private val last = HashMap<String, JsonElement>()
    private var left = 0

    /** One line of the report where [v] changed: numbers by more than 3 %. */
    private fun note(from: String, name: String, v: JsonElement) = synchronized(rows) {
        val key = "$from $name"
        val was = last[key]
        if (was == v) return@synchronized
        val (a, b) = (was as? JsonPrimitive)?.doubleOrNull to (v as? JsonPrimitive)?.doubleOrNull
        if (a != null && b != null && (a != Math.rint(a) || b != Math.rint(b) || Math.abs(a) > 1000) && Math.abs(a - b) <= 0.03 * maxOf(Math.abs(a), Math.abs(b))) return@synchronized
        last[key] = v
        if (rows.size >= MAX_ROWS) left++ else rows.add(JsonArray(listOf(JsonPrimitive(ms()), JsonPrimitive(from.ifEmpty { "camera" }), JsonPrimitive(name), v)))
    }

    @SuppressLint("MissingPermission") // checked first
    suspend fun run(camera: CameraInfo, rotation: Int, plan: CameraPlan): LabResult {
        if (!cam.ctx.hasPermission(Manifest.permission.CAMERA)) throw IOException("no permission to use the camera: allow it in the benchlink app")
        val id = plan.open ?: camera.id
        if (plan.light && id != camera.id) throw IOException("light only with the camera itself, not with open")
        val physical = plan.lenses.filter { it.isNotEmpty() }
        if (physical.isNotEmpty() && Build.VERSION.SDK_INT < 28) throw IOException("a lens by itself needs Android 9")
        val ch = try { cam.mgr.getCameraCharacteristics(id) } catch (e: IllegalArgumentException) { throw IOException("the phone has no camera $id") }
        if (Build.VERSION.SDK_INT >= 28) physical.firstOrNull { it !in ch.physicalCameraIds }?.let { throw IOException("camera $id has no lens $it (it has: ${ch.physicalCameraIds.joinToString(", ").ifEmpty { "none" }})") }
        val facts = if (plan.facts) facts(id, ch, physical) else null
        if (plan.steps.isEmpty()) return LabResult(emptyList(), buildJsonObject { facts?.let { put("facts", it) } })

        val thread = HandlerThread("benchlink-lab").apply { start() }
        val handler = Handler(thread.looper)
        val streams = ArrayList<Stream>()
        val state = PhoneCamera.DeviceState()
        val pictures = ArrayList<ByteArray>()
        val shown = ArrayList<JsonElement>()
        val steps = ArrayList<JsonElement>()
        val failed = AtomicInteger()
        try {
            for (l in plan.lenses) {
                val own = if (l.isEmpty()) ch else cam.mgr.getCameraCharacteristics(l)
                val map = own.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: throw IOException("camera ${l.ifEmpty { id }} has no sizes")
                val size = PhoneCamera.pickSize(map.getOutputSizes(ImageFormat.YUV_420_888).orEmpty().toList(), plan.width, plan.height) ?: throw IOException("camera ${l.ifEmpty { id }} has no preview size")
                val s = Stream(l, ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 3), ((own.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0) + rotation) % 360)
                streams += s
                s.reader.setOnImageAvailableListener(s::take, handler)
            }
            val device = cam.open(id, handler, state)
            try {
                val session = withTimeoutOrNull(10_000) { session(device, streams, handler) } ?: throw IOException(state.error ?: "the camera did not get ready within 10 s")
                try {
                    note("", "ready", JsonPrimitive(true))
                    val set = LinkedHashMap<String, JsonElement>()
                    val setLens = LinkedHashMap<String, JsonElement>()
                    var newest: Triple<Int, TotalCaptureResult, CaptureResult?>? = null
                    val seen = Object()
                    val follow = (FOLLOWED + plan.log).distinct()
                    val report = object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, t: TotalCaptureResult) {
                            val own = physical.firstOrNull()?.let { lens(t, it) }
                            synchronized(seen) { newest = Triple(r.tag as? Int ?: 0, t, own) }
                            try { for ((from, res) in listOf("" to t as CaptureResult?) + physical.map { it to lens(t, it) }) for (k in res?.keys.orEmpty()) if (k.name in follow) note(from, k.name.removePrefix("android."), CameraKeys.json(res!!.get(k)))
                            } catch (e: Throwable) {
                                Log.w("benchlink.${cam.deviceId}", "camera test: a report could not be read: $e")
                            }
                        }
                        override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) { failed.incrementAndGet() }
                    }
                    fun request(step: Int, once: Map<String, JsonElement> = emptyMap()): CaptureRequest {
                        val template = when (plan.template) { "record" -> CameraDevice.TEMPLATE_RECORD; "still" -> CameraDevice.TEMPLATE_STILL_CAPTURE; else -> CameraDevice.TEMPLATE_PREVIEW }
                        val b = if (plan.usesLensSettings && Build.VERSION.SDK_INT >= 28) device.createCaptureRequest(template, physical.toSet()) else device.createCaptureRequest(template)
                        for (s in streams) b.addTarget(s.reader.surface)
                        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        (plan.zoom ?: camera.zoom?.takeIf { plan.open == null })?.let { if (Build.VERSION.SDK_INT >= 30) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, it.toFloat()) }
                        // the light first: an exposure by hand (aeMode 0) stays
                        if (plan.light) cam.torchOn(b)
                        for ((k, v) in set + once) CameraKeys.set(b, ch, k, v)
                        for (l in physical) for ((k, v) in setLens) CameraKeys.set(b, ch, k, v, l)
                        b.setTag(step)
                        return b.build()
                    }
                    for ((i, step) in plan.steps.withIndex()) {
                        state.error?.let { throw IOException(it) }
                        val n = i + 1
                        for (k in step.clear) { set.remove(k); setLens.remove(k) }
                        set += step.set
                        setLens += step.setLens
                        val start = System.nanoTime()
                        val at = ms()
                        note("", "step", JsonPrimitive(n))
                        try {
                            // the single request before the others of this step, so that all its reports come after it
                            if (step.once.isNotEmpty()) session.capture(request(n, step.once), report, handler)
                            session.setRepeatingRequest(request(n), report, handler)
                        } catch (e: IllegalArgumentException) {
                            throw IOException("step $n: ${e.message}")
                        }
                        var met: Boolean? = step.until?.let { false }
                        while (System.nanoTime() - start < step.forMs * 1_000_000 && met != true) {
                            delay(20)
                            state.error?.let { throw IOException(it) }
                            // only what was asked for in this step counts
                            step.until?.let { u -> synchronized(seen) { newest }?.takeIf { it.first == n }?.let { (_, whole, own) ->
                                val r = if (u.lens) own else whole
                                met = r?.keys?.firstOrNull { it.name == u.key }?.let { k -> (CameraKeys.json(r.get(k)) as? JsonPrimitive)?.content } in u.values
                            } }
                        }
                        val took = (System.nanoTime() - start) / 1_000_000
                        if (step.picture) for (s in streams) {
                            val want = CompletableDeferred<Pair<ByteArray, Double>>()
                            s.wanted = want
                            var why = "no frame within 3 s"
                            val got = try { withTimeoutOrNull(3000) { want.await() } } catch (e: IOException) { why = e.message!!; null }
                            s.wanted = null
                            shown += buildJsonObject {
                                put("step", n); put("from", s.lens.ifEmpty { "camera" }); put("at_ms", ms())
                                if (got == null) put("missing", why)
                                else { put("picture", pictures.size + 1); put("sharpness", Math.round(got.second * 1000) / 1000.0) }
                            }
                            if (got != null) pictures += withContext(kotlinx.coroutines.Dispatchers.Default) { cam.process(got.first, 85, null, plan.pictureSide, s.turn.toFloat()) }
                        }
                        val now = synchronized(seen) { newest }
                        steps += buildJsonObject {
                            put("step", n); put("at_ms", at); put("took_ms", took)
                            met?.let { put("met", it) }
                            if (step.all) {
                                put("camera", now?.second?.let(::all) ?: JsonNull)
                                for (l in physical) put(l, now?.second?.let { lens(it, l) }?.let(::all) ?: JsonNull)
                            }
                        }
                    }
                    try { session.stopRepeating() } catch (e: Exception) {}
                } finally {
                    session.close()
                }
            } finally {
                device.close()
            }
        } catch (e: CameraAccessException) {
            throw IOException(state.error ?: PhoneCamera.accessText(e), e)
        } finally {
            if (state.started) withContext(NonCancellable) { withTimeoutOrNull(3000) { state.closed.await() } }
            for (s in streams) s.reader.close()
            thread.quitSafely()
            // a light switched on with set_light: on again
            if (PhoneCamera.torch[camera.id] == true && Build.VERSION.SDK_INT >= 23) {
                try { cam.mgr.setTorchMode(camera.id, true) } catch (e: Exception) { Log.w("benchlink.${cam.deviceId}", "camera ${camera.name}: the light could not be switched on again: $e") }
            }
        }
        return LabResult(pictures, buildJsonObject {
            put("steps", JsonArray(steps))
            put("pictures", JsonArray(shown))
            put("streams", JsonArray(streams.map { s -> buildJsonObject { put("from", s.lens.ifEmpty { "camera" }); put("width", s.reader.width); put("height", s.reader.height); put("frames", s.frames) } }))
            put("columns", "ms, from, what, value")
            synchronized(rows) { put("timeline", JsonArray(rows.toList())); if (left > 0) put("left_out", left) }
            if (failed.get() > 0) put("failed_frames", failed.get())
            facts?.let { put("facts", it) }
        })
    }

    private fun lens(t: TotalCaptureResult, id: String): CaptureResult? = if (Build.VERSION.SDK_INT >= 28) t.physicalCameraResults[id] else null

    private fun all(r: CaptureResult) = JsonObject(r.keys.sortedBy { it.name }.associate { it.name to CameraKeys.json(r.get(it)) })

    private fun facts(id: String, ch: CameraCharacteristics, lenses: List<String>) = buildJsonObject {
        fun CameraCharacteristics.all() = JsonObject(keys.sortedBy { it.name }.associate { it.name to CameraKeys.json(get(it)) })
        put(id, ch.all())
        for (l in lenses) put(l, cam.mgr.getCameraCharacteristics(l).all())
        fun names(k: List<String>) = JsonPrimitive(k.sorted().joinToString(", "))
        put("settings", names(ch.availableCaptureRequestKeys.map { it.name }))
        put("reports", names(ch.availableCaptureResultKeys.map { it.name }))
        if (Build.VERSION.SDK_INT >= 28) put("lens_settings", names(ch.availablePhysicalCameraRequestKeys.orEmpty().map { it.name }))
    }

    private suspend fun session(device: CameraDevice, streams: List<Stream>, handler: Handler): CameraCaptureSession = suspendCancellableCoroutine { cont ->
        val on = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) { if (cont.isActive) cont.resume(s) { s.close() } else s.close() }
            override fun onConfigureFailed(s: CameraCaptureSession) { if (cont.isActive) cont.resumeWithException(IOException("the phone refused these streams")) }
        }
        if (Build.VERSION.SDK_INT >= 28) lensSession(device, streams, handler, on)
        else @Suppress("DEPRECATION") device.createCaptureSession(streams.map { it.reader.surface }, on, handler)
    }

    @TargetApi(28)
    private fun lensSession(device: CameraDevice, streams: List<Stream>, handler: Handler, on: CameraCaptureSession.StateCallback) =
        device.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, streams.map { s -> OutputConfiguration(s.reader.surface).apply { if (s.lens.isNotEmpty()) setPhysicalCameraId(s.lens) } }, { handler.post(it) }, on))

    companion object {
        private const val MAX_ROWS = 800
        private val FOLLOWED = listOf(
            "android.control.afMode", "android.control.afState", "android.control.aeState", "android.control.zoomRatio", "android.control.afSceneChange",
            "android.lens.state", "android.lens.focusDistance", "android.logicalMultiCamera.activePhysicalId", "android.sensor.exposureTime", "android.sensor.sensitivity",
        )
    }
}
