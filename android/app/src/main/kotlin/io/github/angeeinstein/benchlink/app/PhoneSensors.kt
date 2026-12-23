package io.github.angeeinstein.benchlink.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import io.github.angeeinstein.benchlink.core.DeviceConfig
import io.github.angeeinstein.benchlink.core.SensorKind
import io.github.angeeinstein.benchlink.core.SensorsDriver
import io.github.angeeinstein.benchlink.core.SensorSource
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.coroutines.resume

/**
 * The phone's sensors for the sensors driver (Android's sensor API, from Android 5 on): acceleration,
 * rotation rate, magnetic field, light and air pressure where the phone has them, the battery, and the
 * position where the configuration allows it (`location = true`) and the owner allowed it in the app.
 * Readings come on a thread of their own; nothing is sampled while the agent is stopped.
 */
class PhoneSensors(private val ctx: Context, dev: DeviceConfig) : SensorSource {
    override val backend = "android"
    override val model = "${Build.MANUFACTURER} ${Build.MODEL}"
    private val sm = ctx.service<SensorManager>(Context.SENSOR_SERVICE)
    private val wantLocation = (dev.raw["options"] as? JsonObject)?.get("location")?.let { (it as? JsonPrimitive)?.content == "true" } == true
    private var thread: HandlerThread? = null
    private var listener: SensorEventListener? = null

    override fun available(): Set<SensorKind> = TYPES.filter { (_, type) -> sm?.getDefaultSensor(type) != null }.keys

    /** The fastest of this phone's motion sensors, as Android tells it. */
    override val maxRateHz: Double by lazy {
        listOf(Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_GYROSCOPE).mapNotNull { sm?.getDefaultSensor(it)?.fastestHz() }.maxOrNull() ?: SensorsDriver.MAX_RATE_HZ
    }

    private fun Sensor.fastestHz(): Double? = if (minDelay > 0) Math.round(1e7 / minDelay) / 10.0 else null

    override fun hardware(): JsonObject = buildJsonObject {
        for ((kind, type) in TYPES) {
            val s = sm?.getDefaultSensor(type) ?: continue
            put(kind.name.lowercase(), buildJsonObject {
                put("name", s.name); put("vendor", s.vendor)
                s.fastestHz()?.let { put("max_rate_hz", it) } // none: reports only when its value changes
                put("resolution", s.resolution); put("range", s.maximumRange)
            })
        }
    }

    override fun start(rateHz: Double, sink: (SensorKind, Long, FloatArray) -> Unit) = start(rateHz, false, sink)

    @Synchronized
    override fun start(rateHz: Double, busy: Boolean, sink: (SensorKind, Long, FloatArray) -> Unit) {
        val m = sm ?: return
        listener?.let { m.unregisterListener(it) }
        val t = thread ?: HandlerThread("benchlink-sensors").also { it.start(); thread = it }
        val kinds = TYPES.entries.associate { (k, v) -> v to k }
        val l = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                val k = kinds[e.sensor.type] ?: return
                sink(k, e.timestamp, e.values)
            }

            override fun onAccuracyChanged(s: Sensor?, accuracy: Int) {}
        }
        // Android takes the period as a hint and phones deliver less (a Galaxy S24: ~60 Hz asked for 100):
        // a recording asks for twice its rate (at most the sensors' fastest; above 200 Hz Android 12+
        // wants the high sampling rate permission, which the manifest has) and the driver keeps one reading per period on schedule
        val ask = if (rateHz > SensorsDriver.IDLE_RATE_HZ) minOf(rateHz * 2, maxRateHz) else rateHz
        val periodUs = (1_000_000 / ask.coerceIn(1.0, maxRateHz)).toInt()
        // light and air pressure change slowly: 5 readings a second are plenty, but for a recording or a
        // measurement the pressure (a height, a gust) comes at up to 25 a second. They come first: some sensor
        // drivers have one rate for all sensors, the one asked for last (Android 7.1's emulator), and that must
        // be the motion sensors'
        val slow = setOf(SensorKind.LIGHT, SensorKind.PRESSURE)
        for ((k, type) in TYPES.entries.sortedByDescending { it.key in slow }) {
            val s = m.getDefaultSensor(type) ?: continue
            val us = when { k !in slow -> periodUs; k == SensorKind.PRESSURE && busy -> maxOf((1e6 / SensorsDriver.PRESSURE_HZ).toInt(), s.minDelay); else -> 200_000 }
            m.registerListener(l, s, us, Handler(t.looper))
        }
        listener = l
    }

    @Synchronized
    override fun stop() {
        listener?.let { sm?.unregisterListener(it) }
        listener = null
        thread?.quitSafely()
        thread = null
    }

    override fun battery(): Pair<Double?, Double?> {
        val i = try {
            ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (e: Exception) {
            null
        } ?: return null to null
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val temp = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        return (if (level >= 0 && scale > 0) level * 100.0 / scale else null) to (if (temp != Int.MIN_VALUE) temp / 10.0 else null)
    }

    override val hasLocation: Boolean
        get() = wantLocation && ctx.service<LocationManager>(Context.LOCATION_SERVICE)?.allProviders?.any { it == LocationManager.GPS_PROVIDER || it == LocationManager.NETWORK_PROVIDER } == true

    @SuppressLint("MissingPermission") // checked right before, with a message saying how to allow it
    override suspend fun location(timeoutMs: Long): JsonObject =
        io.github.angeeinstein.benchlink.core.ActivityLog.shared.track("location") { locationNow(timeoutMs) }

    @SuppressLint("MissingPermission") // checked right before, with a message saying how to allow it
    private suspend fun locationNow(timeoutMs: Long): JsonObject {
        if (!hasLocationPermission(ctx)) {
            throw IOException("no permission for the position: open the benchlink app on the phone and allow it (Allow location)")
        }
        val lm = ctx.service<LocationManager>(Context.LOCATION_SERVICE) ?: throw IOException("this device has no location service")
        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).filter { lm.isProviderEnabled(it) }
        if (providers.isEmpty()) throw IOException("the position is switched off in Android's settings (Location)")
        // a fix from the last 30 s is good enough; else wait for a fresh one from any provider
        providers.mapNotNull { lm.getLastKnownLocation(it) }
            .filter { System.currentTimeMillis() - it.time < 30_000 }
            .minByOrNull { it.accuracy }?.let { return describe(it) }
        val fix = withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<Location> { cont ->
                val l = object : LocationListener {
                    override fun onLocationChanged(loc: Location) {
                        lm.removeUpdates(this)
                        if (cont.isActive) cont.resume(loc)
                    }

                    @Deprecated("only for Android before 10")
                    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                    override fun onProviderEnabled(provider: String) {}
                    override fun onProviderDisabled(provider: String) {}
                }
                for (p in providers) lm.requestLocationUpdates(p, 0L, 0f, l, Looper.getMainLooper())
                cont.invokeOnCancellation { lm.removeUpdates(l) }
            }
        } ?: throw IOException("no position within ${timeoutMs / 1000} s (indoors, GPS may need a window)")
        return describe(fix)
    }

    @SuppressLint("MissingPermission") // checked first
    override fun trackLocation(sink: (Long, JsonObject) -> Unit): AutoCloseable {
        if (!hasLocationPermission(ctx)) throw IOException("no permission for the position: open the benchlink app on the phone and allow it (Allow location)")
        val lm = ctx.service<LocationManager>(Context.LOCATION_SERVICE) ?: throw IOException("this device has no location service")
        // GPS where the phone has it; the network's coarser positions only without it, so the track does not jump
        val precise = ctx.hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
        val provider = listOfNotNull(LocationManager.GPS_PROVIDER.takeIf { precise }, LocationManager.NETWORK_PROVIDER).firstOrNull { it in lm.allProviders && lm.isProviderEnabled(it) }
            ?: throw IOException("the position is switched off in Android's settings (Location)")
        val l = object : LocationListener {
            override fun onLocationChanged(loc: Location) = sink(SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos, describe(loc))

            @Deprecated("only for Android before 10")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }
        lm.requestLocationUpdates(provider, 1000L, 0f, l, Looper.getMainLooper())
        return AutoCloseable { lm.removeUpdates(l) }
    }

    private fun describe(l: Location) = buildJsonObject {
        put("lat", l.latitude); put("lon", l.longitude)
        if (l.hasAccuracy()) put("accuracy_m", l.accuracy.toDouble())
        if (l.hasAltitude()) put("altitude_m", l.altitude)
        if (l.hasSpeed()) put("speed_m_s", l.speed.toDouble())
        put("provider", l.provider)
        put("time", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(l.time)))
    }

    companion object {
        private val TYPES = linkedMapOf(
            SensorKind.ACCEL to Sensor.TYPE_ACCELEROMETER,
            SensorKind.GYRO to Sensor.TYPE_GYROSCOPE,
            SensorKind.MAGNETIC to Sensor.TYPE_MAGNETIC_FIELD,
            SensorKind.LIGHT to Sensor.TYPE_LIGHT,
            SensorKind.PRESSURE to Sensor.TYPE_PRESSURE,
        )

        fun hasLocationPermission(ctx: Context) =
            ctx.hasPermission(Manifest.permission.ACCESS_FINE_LOCATION) || ctx.hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
    }
}
