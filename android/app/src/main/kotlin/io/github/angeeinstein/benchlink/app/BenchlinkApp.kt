package io.github.angeeinstein.benchlink.app

import io.github.angeeinstein.benchlink.BuildConfig
import io.github.angeeinstein.benchlink.R
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.os.Build
import io.github.angeeinstein.benchlink.core.Config
import io.github.angeeinstein.benchlink.core.ConfigException
import io.github.angeeinstein.benchlink.core.Drivers
import io.github.angeeinstein.benchlink.core.DeviceLink
import io.github.angeeinstein.benchlink.core.Log
import io.github.angeeinstein.benchlink.core.PhoneDriver
import io.github.angeeinstein.benchlink.core.RigolDriver
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** State shared by the service, the screen and the ADB receiver (one process). */
object AgentState {
    @Volatile var links: List<DeviceLink> = emptyList()
    @Volatile var running = false
    @Volatile var problem: String? = null
    /** The app's screen is visible (Android 11+ gives a service camera access only if started then). */
    @Volatile var screenVisible = false
    /**
     * The while-in-use access the running service has (AgentService.TYPE_* bits: camera, location), from
     * a start while the app was visible (Android 11+). Compared with what is needed now, so access the
     * owner allows later is picked up too.
     */
    @Volatile var activeTypes = 0
    /**
     * The app asked Android to start the service and it has not handled that start yet. Stopping it
     * now would crash the app ("startForegroundService() did not then call startForeground()"), so
     * the app does not restart it again until then.
     */
    @Volatile var startPending = false

    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.ROOT)

    fun addLog(level: Log.Level, tag: String, msg: String) {
        val line = "${fmt.format(Date())} ${level.name.first()} ${tag.removePrefix("benchlink.")}: $msg"
        synchronized(lines) {
            lines.addLast(line)
            while (lines.size > 500) lines.removeFirst()
        }
    }

    fun log(n: Int = 500): List<String> = synchronized(lines) { lines.toList().takeLast(n) }

    /** The phone device's session recorder, while the agent runs and shares something to record. */
    fun sessions(): io.github.angeeinstein.benchlink.core.SessionDriver? =
        links.firstNotNullOfOrNull { (it.driver as? io.github.angeeinstein.benchlink.core.PhoneDriver)?.parts?.get("sessions") as? io.github.angeeinstein.benchlink.core.SessionDriver }

    /** Its picture series, while it shares a camera. */
    fun series(): io.github.angeeinstein.benchlink.core.SeriesDriver? =
        links.firstNotNullOfOrNull { (it.driver as? io.github.angeeinstein.benchlink.core.PhoneDriver)?.parts?.get("series") as? io.github.angeeinstein.benchlink.core.SeriesDriver }

    fun summary(): String {
        val l = links
        return when {
            !running -> problem ?: "stopped"
            l.isEmpty() -> problem ?: "starting"
            else -> l.joinToString("\n") { "${it.deviceId}: ${it.status}" }
        }
    }
}

/** The configuration (agent.toml in the app's private files) and whether the agent should run. */
object Settings {
    fun configFile(ctx: Context) = File(ctx.filesDir, "agent.toml")

    fun hasConfig(ctx: Context) = configFile(ctx).isFile

    /** The app runs on the instrument: a device without a host is this instrument (127.0.0.1). */
    const val THIS_INSTRUMENT = "127.0.0.1"

    /** The configuration file as imported, without the choices made in the app. */
    fun loadFile(ctx: Context): Config = Config.load(configFile(ctx), env = { null }, defaultHost = THIS_INSTRUMENT)

    /**
     * The configuration the agent runs: the file, with what the app's Phone tab chose. A phone shares
     * what is switched on in the app; a USB instrument switched off there is not started.
     */
    fun load(ctx: Context): Config {
        val cfg = loadFile(ctx)
        // the phone's Bluetooth switch is the privacy decision for its Bluetooth instruments too:
        // off, they do not run at all (docs/DEVICE_MODEL.md sections 3 and 4)
        val phones = cfg.devices.filter { it.driver == "phone" }
        val bluetoothOn = phones.isEmpty() || phones.any { "bluetooth" in share(ctx, it) }
        return cfg.copy(devices = cfg.devices.mapNotNull { d ->
            when {
                isBtInstrument(d) && !bluetoothOn -> null
                d.driver == "phone" -> withShare(d, share(ctx, d))
                d.driver == "serial" || d.driver == "usbtmc" -> usbOverrides(ctx, d)
                else -> d
            }
        })
    }

    // -- what a phone shares (the Phone tab's switches) ---------------------------------------------
    /**
     * What this phone device shares: as switched in the app; before the first switch, what its
     * configuration file lists (a file from before the app's switches), else nothing.
     */
    fun share(ctx: Context, d: io.github.angeeinstein.benchlink.core.DeviceConfig): Set<String> =
        prefs(ctx).getStringSet("share.${d.id}", null)?.toSet() ?: PhoneDriver.initialShare(d)

    /**
     * Forgets what the app chose for these devices (what a phone shares, its camera and rotation, a
     * USB instrument's settings):
     * a device connected anew, or to another benchlink, starts with nothing shared.
     */
    fun forgetChoices(ctx: Context, ids: Collection<String>? = null) {
        val p = prefs(ctx)
        val e = p.edit()
        for (k in p.all.keys) {
            val id = k.substringAfter('.', "")
            val choice = k.startsWith("share.") || k.startsWith("usb.") || k.startsWith("camera.") || k.startsWith("rotation.")
            if (choice && (ids == null || id in ids)) e.remove(k)
        }
        e.apply()
    }

    /** What the app chose for one device (what it shares, its camera and rotation) goes to another: this phone paired anew. */
    fun moveChoices(ctx: Context, from: String, to: String) {
        if (from == to) return
        val p = prefs(ctx)
        val e = p.edit()
        for ((k, v) in p.all) {
            val kind = k.substringBefore('.')
            if (kind !in setOf("share", "camera", "rotation") || k.substringAfter('.', "") != from) continue
            val nk = "$kind.$to"
            @Suppress("UNCHECKED_CAST")
            when (v) {
                is Set<*> -> e.putStringSet(nk, v as Set<String>)
                is String -> e.putString(nk, v)
                is Int -> e.putInt(nk, v)
            }
            e.remove(k)
        }
        e.apply()
    }

    fun setShare(ctx: Context, deviceId: String, on: Set<String>) {
        prefs(ctx).edit().putStringSet("share.$deviceId", on.intersect(PhoneDriver.SHARE_KEYS.toSet())).apply()
    }

    fun withShare(d: io.github.angeeinstein.benchlink.core.DeviceConfig, on: Set<String>) = PhoneDriver.withShare(d, on)

    // -- USB instruments (their switch and settings in the Phone tab) --------------------------------
    /** A USB instrument's settings changed in the app ({enabled, baud, scpi, usb, emergency_stop_commands}). */
    fun usb(ctx: Context, deviceId: String): JsonObject =
        prefs(ctx).getString("usb.$deviceId", null)?.let { try { Json.parseToJsonElement(it) as? JsonObject } catch (e: Exception) { null } } ?: JsonObject(emptyMap())

    fun setUsb(ctx: Context, deviceId: String, o: JsonObject) = prefs(ctx).edit().putString("usb.$deviceId", o.toString()).apply()

    /** The serial device with the app's settings; null when switched off in the app. */
    fun usbOverrides(ctx: Context, d: io.github.angeeinstein.benchlink.core.DeviceConfig): io.github.angeeinstein.benchlink.core.DeviceConfig? {
        val o = usb(ctx, d.id)
        if ((o["enabled"] as? kotlinx.serialization.json.JsonPrimitive)?.content == "false") return null
        val set = o.filterKeys { it in setOf("baud", "scpi", "usb", "emergency_stop_commands") }
        if (set.isEmpty()) return d
        val opts = d.raw["options"] as? JsonObject ?: JsonObject(emptyMap())
        return d.copy(raw = JsonObject(d.raw + ("options" to JsonObject(opts + set))))
    }

    /** Checks the text, then replaces the file atomically. Throws ConfigException. */
    /** Every change of the configuration file goes through here, one at a time (read, change, save: synchronized(Settings)). */
    @Synchronized
    fun save(ctx: Context, text: String): Config {
        val cfg = Config.parse(text, ctx.filesDir, env = { null }, defaultHost = THIS_INSTRUMENT)
        // the drivers too (known driver, host given, ...): a config the agent cannot run is refused
        // here, and the working one stays
        for (d in cfg.devices) {
            try {
                Drivers.create(d).manifest()
            } catch (e: ConfigException) {
                throw e
            } catch (e: Throwable) {
                throw ConfigException("device '${d.id}': ${e.message ?: e.javaClass.simpleName}")
            }
        }
        val tmp = File(ctx.filesDir, "agent.toml.tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(configFile(ctx))) throw java.io.IOException("cannot replace ${configFile(ctx)}")
        return cfg
    }

    /** A new configuration, over ADB (ConfigReceiver) or picked in the app: checked, saved, the agent restarted with it. */
    fun install(ctx: Context, text: String, afterSave: () -> Unit = {}): Config {
        val cfg = save(ctx, text)
        // only once the new configuration is checked and saved, and before the agent runs with it
        afterSave()
        setEnabled(ctx, true)
        AgentService.send(ctx, AgentService.ACTION_RESTART)
        return cfg
    }

    /**
     * Removes one device from the app's configuration (Settings, Remove), with what the app chose for
     * it; the others run on. The last one: the configuration is removed and the agent stops.
     * Its key stays valid at the hub until the device is deleted (or gets a new key) in the dashboard.
     */
    @Synchronized
    fun removeDevice(ctx: Context, id: String) {
        val rest = io.github.angeeinstein.benchlink.core.ConfigEdit.without(configFile(ctx).readText(), id)
        if (rest != null) {
            // switched off (Stop): it stays off, only the configuration changes
            if (enabled(ctx)) install(ctx, rest) { forgetChoices(ctx, listOf(id)) }
            else { save(ctx, rest); forgetChoices(ctx, listOf(id)) }
            return
        }
        AgentService.send(ctx, AgentService.ACTION_STOP)
        configFile(ctx).delete()
        forgetChoices(ctx, listOf(id))
    }

    /** What a configuration connects, in one line (shown before it replaces the current one). */
    fun describe(cfg: Config) = "hub ${cfg.hubUrl.substringAfter("://").substringBefore('/')}, " +
        "${cfg.devices.size} device(s): ${cfg.devices.joinToString(", ") { "${it.id} (${it.driver})" }}"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("benchlink", Context.MODE_PRIVATE)

    /** The web dashboard inside the app (Settings → App); off: its button opens the browser. */
    fun webDashboard(ctx: Context) = prefs(ctx).getBoolean("web_dashboard", true)

    fun setWebDashboard(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("web_dashboard", on).apply()

    /** Off after a stop in the app or over ADB: then neither boot nor the watchdog start it. */
    fun enabled(ctx: Context) = prefs(ctx).getBoolean("enabled", true)

    fun setEnabled(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("enabled", on).apply()

    /** The outcome of the last app update (Android's installer), shown by app_update. */
    fun lastUpdateResult(ctx: Context): String? = prefs(ctx).getString("last_update", null)

    fun setLastUpdateResult(ctx: Context, text: String) = prefs(ctx).edit().putString("last_update", text).apply()

    /** Camera devices: the camera and the rotation chosen in the app (win over the configuration). */
    fun camera(ctx: Context, deviceId: String): String? = prefs(ctx).getString("camera.$deviceId", null)

    fun setCamera(ctx: Context, deviceId: String, name: String?) = prefs(ctx).edit().putString("camera.$deviceId", name).apply()

    /** The time from row to row (s) a calibration found for a camera at one picture size ("0:1920x1440"). */
    fun rowTime(ctx: Context, camera: String): Double? = prefs(ctx).getString("rowtime.$camera", null)?.toDoubleOrNull()

    fun setRowTime(ctx: Context, camera: String, seconds: Double) = prefs(ctx).edit().putString("rowtime.$camera", seconds.toString()).apply()

    fun rotation(ctx: Context, deviceId: String): Int? = prefs(ctx).getInt("rotation.$deviceId", -1).takeIf { it >= 0 }

    fun setRotation(ctx: Context, deviceId: String, deg: Int) = prefs(ctx).edit().putInt("rotation.$deviceId", deg).apply()

    /** A device's phone features (camera, sensors, microphone) and their options: a phone device's, or an older single-feature device's. */
    private fun features(d: io.github.angeeinstein.benchlink.core.DeviceConfig) = PhoneDriver.featuresOf(d)

    private fun JsonObject.flag(name: String) = (this[name] as? kotlinx.serialization.json.JsonPrimitive)?.content

    /** Devices with a camera (empty on an instrument such as the scope). */
    fun cameraDevices(ctx: Context): List<String> = devicesWith(ctx) { "camera" in features(it) }

    /** Devices with sensors whose configuration allows the position (`location = true`). */
    fun locationDevices(ctx: Context): List<String> = devicesWith(ctx) { d -> features(d)["sensors"]?.flag("location") == "true" }

    /** Devices with the microphone (not the simulated one). */
    fun microphoneDevices(ctx: Context): List<String> = devicesWith(ctx) { d -> features(d)["microphone"]?.let { it.flag("backend") != "sim" } == true }

    /** Phone devices that share Bluetooth (not the simulated one). */
    fun bluetoothDevices(ctx: Context): List<String> = devicesWith(ctx) { d -> features(d)["bluetooth"]?.let { it.flag("backend") != "sim" } == true }

    /** The configuration's serial devices on a USB adapter (not the simulated one, not a Bluetooth one). */
    fun serialDevices(ctx: Context): List<String> = devicesWith(ctx) { d ->
        d.driver in USB_DRIVERS && !isBtInstrument(d) && ((d.raw["options"] as? JsonObject)?.get("backend") as? kotlinx.serialization.json.JsonPrimitive)?.content != "sim"
    }

    /** Devices that make this a phone (a phone feature or a USB serial adapter): the app shows phone settings for them. */
    fun phoneDevices(ctx: Context): List<String> = devicesWith(ctx) { it.driver == "phone" || features(it).isNotEmpty() || it.driver in USB_DRIVERS }

    /** Instruments at the phone's USB port: a USB serial adapter, or a USBTMC instrument. */
    val USB_DRIVERS = setOf("serial", "usbtmc")

    /** An instrument behind this phone (USB or Bluetooth), its own device in benchlink (docs/DEVICE_MODEL.md section 2). */
    fun isInstrument(d: io.github.angeeinstein.benchlink.core.DeviceConfig) = io.github.angeeinstein.benchlink.core.InstrumentLink.selectorOf(d) != null

    /** An instrument reached over the phone's Bluetooth (serial or LE). */
    fun isBtInstrument(d: io.github.angeeinstein.benchlink.core.DeviceConfig) = io.github.angeeinstein.benchlink.core.InstrumentLink.selectorOf(d)?.startsWith("bt:") == true

    private fun devicesWith(ctx: Context, f: (io.github.angeeinstein.benchlink.core.DeviceConfig) -> Boolean): List<String> = try {
        if (hasConfig(ctx)) load(ctx).devices.filter(f).map { it.id } else emptyList()
    } catch (e: ConfigException) {
        emptyList()
    }
}

/**
 * A crash of the app, kept so it can be read without ADB: written to a file as the app goes down,
 * shown once in the app's log at the next start and sent to the dashboard as a warning event
 * (app_crashed) of each device of this app.
 */
object CrashReport {
    private const val MAX_TRACE = 4000 // the hub keeps events up to 8 KB

    /** The report not sent to the hub yet; kept on disk until then (an offline start, a reboot). */
    @Volatile private var unsent: File? = null
    @Volatile private var pending: JsonObject? = null

    fun install(ctx: Context) {
        val crash = File(ctx.filesDir, "last_crash.txt")
        val waiting = File(ctx.filesDir, "crash_unsent.json")
        unsent = waiting
        try {
            if (crash.isFile) {
                val text = crash.readText()
                Log.e("benchlink", "the app crashed before this start:\n$text")
                val report = buildJsonObject {
                    put("message", "the benchlink app crashed and was restarted")
                    put("app", BuildConfig.VERSION_NAME)
                    put("android", Build.VERSION.RELEASE)
                    put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
                    put("crash", text.take(MAX_TRACE))
                }
                waiting.writeText(report.toString()) // the newest crash, until it reached the hub
                crash.delete()
            }
            if (waiting.isFile) pending = Json.parseToJsonElement(waiting.readText()) as? JsonObject
        } catch (e: Exception) {
            Log.w("benchlink", "could not read the last crash: $e")
        }
        val next = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            try {
                val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date())
                crash.writeText("$stamp, thread ${thread.name}, app ${BuildConfig.VERSION_NAME}:\n${e.stackTraceToString().take(MAX_TRACE * 2)}")
            } catch (_: Throwable) {
                // going down anyway: Android's own crash handling follows
            }
            next?.uncaughtException(thread, e)
        }
    }

    /**
     * Sends the earlier crash as soon as a device of the app is connected to the hub (called
     * regularly by the service); only then is the copy on disk removed.
     */
    fun report(links: List<DeviceLink>) {
        val data = pending ?: return
        if (links.none { it.connected }) return
        pending = null
        links.forEach { it.driver.emitEvent("app_crashed", data, level = "warning") }
        try {
            unsent?.delete()
        } catch (_: Exception) {
        }
    }
}

class BenchlinkApp : Application() {
    override fun onCreate() {
        super.onCreate()
        OldAndroidTrust.install(this) // before the first connection
        ActivityStore.install(this) // the Activity tab's list, kept over restarts
        // upload_arb reports (and checks) the permission bits of the file it wrote: the scope's app must read it
        RigolDriver.fileMode = { f -> android.system.Os.stat(f.path).st_mode and 0b111_111_111 }
        // camera devices use the phone's cameras
        Drivers.cameraSource = { dev -> PhoneCamera(this, dev.id) }
        // sensors devices use the phone's sensors
        Drivers.sensorSource = { dev -> PhoneSensors(this, dev) }
        // microphone devices use the phone's microphone
        Drivers.sessionStore = { io.github.angeeinstein.benchlink.core.SessionStore(java.io.File(filesDir, "sessions")) }
        Drivers.seriesStore = { io.github.angeeinstein.benchlink.core.SessionStore(java.io.File(filesDir, "series"), what = "series") }
        Drivers.audioSource = { _ -> PhoneMicrophone(this) }
        Drivers.audioSink = { _ -> PhoneAudioOut(this) }
        Drivers.bluetooth = { _ -> PhoneBluetooth(this) }
        // a Bluetooth serial device added as an instrument of its own (Bluetooth page, Add as instrument)
        Drivers.btSerial = { _, address -> BtSppTransport(this, address) }
        // serial devices use a USB serial adapter on the phone's USB port
        Drivers.serialPort = { _, settings -> UsbSerialTransport(this, settings) }
        Drivers.usbtmc = { dev -> UsbTmcBulk(this, ((dev.raw["options"] as? JsonObject)?.get("usb") as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()) }
        val previous = Log.sink
        Log.sink = { level, tag, msg ->
            val prio = when (level) {
                Log.Level.DEBUG -> android.util.Log.DEBUG
                Log.Level.INFO -> android.util.Log.INFO
                Log.Level.WARNING -> android.util.Log.WARN
                Log.Level.ERROR -> android.util.Log.ERROR
            }
            android.util.Log.println(prio, "benchlink", "$tag: $msg")
            AgentState.addLog(level, tag, msg)
        }
        check(previous !== Log.sink)
        CrashReport.install(this)
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = service<NotificationManager>(NOTIFICATION_SERVICE)
            nm?.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW))
            // Android 10+: the installer opens from a tap on this notification (an app in the background may not open it itself)
            nm?.createNotificationChannel(NotificationChannel(UPDATE_CHANNEL, getString(R.string.update_channel_name), NotificationManager.IMPORTANCE_HIGH))
        }
        // a new version runs: its "update ready" notification is done (a restart of the same version keeps
        // it: the owner may not have tapped it yet)
        AppUpdate.clearNotificationIfUpdated(this)
        scheduleWatchdog(this)
    }

    companion object {
        const val CHANNEL = "link"
        const val UPDATE_CHANNEL = "update"
        const val UPDATE_NOTIFICATION = 2
        private const val WATCHDOG_JOB = 1

        fun scheduleWatchdog(ctx: Context) {
            val js = ctx.service<JobScheduler>(Context.JOB_SCHEDULER_SERVICE) ?: return
            if (js.allPendingJobs.any { it.id == WATCHDOG_JOB }) return
            js.schedule(
                JobInfo.Builder(WATCHDOG_JOB, ComponentName(ctx, WatchdogJob::class.java))
                    .setPeriodic(15 * 60 * 1000L)
                    .setPersisted(true)
                    .build(),
            )
        }
    }
}

/** Work that must finish even when the screen that started it closes (pairing: a link works once). */
object AppScope {
    val io = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    /**
     * One change of who this phone is and what it shares at a time (pairing, Share with benchlink,
     * Stop sharing), with its requests to benchlink. Only in background coroutines: it may wait for the
     * network. The configuration file itself is guarded by synchronized(Settings), held only for a
     * read, a check and a save, so the screen never waits for the network.
     */
    val configOps = kotlinx.coroutines.sync.Mutex()
}
